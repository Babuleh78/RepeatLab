import json
from datetime import datetime, timedelta
from hashlib import sha256
from math import log
from pathlib import Path
from typing import Any

import pytest

from repeatlab import _paired_bootstrap as bootstrap
from repeatlab.holdout import main

_DATES = ["2022-09-01T00:00:00", "2022-10-01T00:00:00", "2022-11-01T00:00:00"]
_VERSION = "a" * 64
type Row = dict[str, Any]


def _inputs(sizes: tuple[int, int, int] = (12, 10, 8)) -> tuple[Row, list[Row], list[Row]]:
    snapshots = []
    predictions = []
    labels = []
    for i, (stamp, size) in enumerate(zip(_DATES, sizes, strict=True)):
        metadata = {
            "snapshot_time": stamp,
            "data_version": str(i) * 64,
            "history_coverage": [7, 30, 90, 180],
            "warnings": ["quarantined_training"],
        }
        snapshots.append({**metadata, "customers": size})
        for j in range(size):
            customer = f"synthetic-{j}"
            positive = (i + j) % 2
            predictions.append(
                {
                    **metadata,
                    "customer_id": customer,
                    "horizon_days": 30,
                    "model_version": _VERSION,
                    "p_purchase": 0.8 if positive else 0.2,
                    "b0_probability": 0.25,
                    "b1_score": -10,
                }
            )
            labels.append(
                {
                    "customer_id": customer,
                    "snapshot_time": stamp,
                    "label_end": (datetime.fromisoformat(stamp) + timedelta(days=30)).isoformat(),
                    "history_order_count": 1,
                    "label": positive,
                    "status": "complete",
                }
            )
    manifest = {
        "snapshot_times": _DATES.copy(),
        "snapshots": snapshots,
        "training_rows": 20,
        "training_positives": 5,
        "model_version": _VERSION,
    }
    return manifest, predictions, labels


def _run(
    path: Path, manifest: Row, predictions: list[Row], labels: list[Row], *, valid: bool = True
) -> Row:
    source, output = path / "input", path / "output"
    source.mkdir(parents=True)
    output.mkdir()
    (source / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
    for name, rows in (("predictions", predictions), ("labels", labels)):
        (source / f"{name}.jsonl").write_text(
            "".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8"
        )
    code = main(["--input", str(source), "--output", str(output)])
    if not valid:
        assert code == 1
        assert not list(output.iterdir())
        return {}
    assert code == 0
    assert {file.name for file in output.iterdir()} == {"metrics.json", "receipt.json"}
    raw = (output / "metrics.json").read_bytes()
    receipt = json.loads((output / "receipt.json").read_bytes())
    assert receipt["worker_peak_rss_bytes"] > 0
    assert receipt == {
        "protocol_version": 1,
        "inputs": {
            name: sha256((source / name).read_bytes()).hexdigest()
            for name in ("manifest.json", "predictions.jsonl", "labels.jsonl")
        },
        "artifacts": {"metrics.json": sha256(raw).hexdigest()},
        "worker_peak_rss_bytes": receipt["worker_peak_rss_bytes"],
    }
    assert b"synthetic-" not in raw
    metrics: Row = json.loads(raw)
    return metrics


def test_frozen_predictions_are_evaluated_once_per_key_without_selection(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    def no_selection(*args: object) -> None:
        pytest.fail("The final evaluation must never select a model")

    monkeypatch.setattr(bootstrap, "_decision", no_selection)
    manifest, predictions, labels = _inputs()
    report = _run(tmp_path, manifest, predictions[::-1], labels)
    assert report == _run(tmp_path / "again", manifest, predictions, labels[::-1])
    assert report["schema"] == "repeatlab-holdout-metrics"
    assert report["model_version"] == _VERSION
    assert [fold["validation_rows"] for fold in report["folds"]] == [12, 10, 8]
    first = report["folds"][0]
    assert first["prevalence"] == 0.5
    b0, b1, b3 = (first["models"][key] for key in ("B0", "B1", "B3"))
    assert b0["calibration_point"] == {"rows": 12, "mean_prediction": 0.25, "event_rate": 0.5}
    assert b1["metrics"]["average_precision"]["value"] == 0.5
    assert b1["metrics"]["log_loss"] == {"value": None, "reason": "ranking_only"}
    assert b3["metrics"]["roc_auc"]["value"] == 1
    assert [row["quota"] for row in b3["top"]] == [1, 2, 3]
    assert b3["top"][2]["recall"]["value"] == 0.5
    bins = b3["reliability_bins"]
    assert len(bins) == 10 and bins[2]["rows"] == bins[8]["positives"] == 6
    comparison = report["comparison"]
    assert comparison["reference"] == "B1" and comparison["candidate"] == "B3"
    assert comparison["mean_delta_ap"] == report["paired_ap"]["B3-B1"]["mean"] == 0.5
    assert "decision" not in comparison and "minimum_mean_delta_ap" not in comparison
    interval = comparison["bootstrap"]
    assert interval["requested"] == 2000 and interval["customers"] == 12
    assert 1900 <= interval["defined"] <= 2000
    assert interval["lower"] <= 0.5 <= interval["upper"]
    gains = report["probability_gains"]
    assert gains["reference"] == "B0" and gains["candidate"] == "B3"
    assert gains["mean_log_loss_gain"] == pytest.approx(log(0.8) - log(0.25 * 0.75) / 2)
    assert gains["mean_brier_gain"] == pytest.approx(0.3125 - 0.04)


def test_date_means_and_undefined_metrics_with_empty_or_single_class_dates(tmp_path: Path) -> None:
    manifest, predictions, labels = _inputs((0, 1, 5))
    for row in labels:
        row["label"] = int(row["snapshot_time"] == _DATES[1])
    for row in predictions:
        row["p_purchase"] = 1.0
    report = _run(tmp_path, manifest, predictions, labels)
    empty, positive, negative = report["folds"]
    assert empty["prevalence"] is None
    assert empty["models"]["B3"]["reason"] == "empty_validation"
    assert positive["models"]["B3"]["metrics"]["roc_auc"]["reason"] == "one_class"
    assert negative["models"]["B3"]["metrics"]["average_precision"]["reason"] == "no_positives"
    assert report["macro"]["B3"]["metrics"]["brier_score"] == {
        "mean": 0.5,
        "defined_folds": 2,
        "total_folds": 3,
    }
    assert report["probability_gains"]["comparable_dates"] == _DATES[1:]
    assert report["probability_gains"]["mean_brier_gain"] == pytest.approx(-0.1875)
    assert report["comparison"]["comparable_dates"] == [_DATES[1]]


@pytest.mark.parametrize(
    ("target", "field", "value"),
    [
        ("manifest", "snapshot_times", _DATES[::-1]),
        ("manifest", "snapshot_times", [_DATES[0]] * 3),
        ("manifest", "training_rows", True),
        ("manifest", "training_positives", 0),
        ("manifest", "model_version", "b" * 64),
        ("snapshot", "customers", 11),
        ("prediction", "customer_id", "synthetic-other"),
        ("prediction", "snapshot_time", _DATES[1]),
        ("prediction", "horizon_days", 31),
        ("prediction", "data_version", "e" * 64),
        ("prediction", "history_coverage", [7]),
        ("prediction", "warnings", []),
        ("prediction", "b0_probability", 0.5),
        ("prediction", "b1_score", False),
        ("prediction", "b1_score", -1.5),
        ("prediction", "b1_score", -181),
        ("prediction", "b1_score", 1),
        ("prediction", "p_purchase", True),
        ("prediction", "p_purchase", float("nan")),
        ("prediction", "p_purchase", 1.1),
        ("prediction", "label", 1),
        ("label", "label_end", "2022-10-01T00:00:01"),
        ("label", "customer_id", "synthetic-other"),
        ("label", "history_order_count", 0),
        ("label", "label", None),
        ("label", "label", False),
        ("label", "label", 2),
        ("label", "status", "censored"),
        ("label", "snapshot_time", _DATES[1]),
    ],
)
def test_inconsistent_rows_fail_before_publication(
    tmp_path: Path, target: str, field: str, value: object
) -> None:
    manifest, predictions, labels = _inputs()
    inputs = {
        "manifest": manifest,
        "snapshot": manifest["snapshots"][0],
        "prediction": predictions[0],
        "label": labels[0],
    }
    inputs[target][field] = value
    _run(tmp_path, manifest, predictions, labels, valid=False)


@pytest.mark.parametrize("target", ["labels", "predictions"])
def test_duplicate_keys_cannot_replace_missing_customers(tmp_path: Path, target: str) -> None:
    manifest, predictions, labels = _inputs()
    rows = labels if target == "labels" else predictions
    rows[0] = rows[1]
    _run(tmp_path, manifest, predictions, labels, valid=False)


def test_empty_dates_keep_undefined_values_and_a_failed_rerun_preserves_receipt(
    tmp_path: Path,
) -> None:
    report = _run(tmp_path, *_inputs((0, 0, 0)))
    assert report["comparison"]["bootstrap"]["undefined_reason"] == "no_comparable_dates"
    assert report["comparison"]["mean_delta_ap"] is None
    assert report["probability_gains"]["mean_log_loss_gain"] is None
    assert report["probability_gains"]["mean_brier_gain"] is None
    other = tmp_path / "existing"
    other.mkdir()
    receipt = other / "receipt.json"
    receipt.write_bytes(b"existing")
    assert main(["--input", str(tmp_path / "input"), "--output", str(other)]) == 1
    assert list(other.iterdir()) == [receipt]
    assert receipt.read_bytes() == b"existing"
