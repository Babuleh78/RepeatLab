"""One frozen fit, a disjoint calibration cohort, and strictly later evaluations."""

import json
import math
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any

import pytest
from test_development_reader import FEB, MAR, WINDOWS, _example, _write

from repeatlab import calibration, purchase_models

TRAIN = "2021-01-02T00:00:00"  # The 30-day horizon ends exactly at calibration.
IMMATURE = "2021-01-03T00:00:00"
VALIDATION = ("2021-03-03T00:00:00", "2021-04-02T00:00:00")


def _panel(
    targets: tuple[int, ...] = (0, 1, 0, 1), *, reverse: bool = False, count: int = 50
) -> dict[str, Any]:
    files = _example()
    calendar = files["manifest.json"]["calendar"]
    calendar.update(
        observed_until="2021-05-02T00:00:00",
        snapshot_times=[TRAIN, IMMATURE, FEB, *VALIDATION],
        validation_times=list(VALIDATION),
    )
    audit = files["audit.json"]
    template = audit["snapshots"][0]
    audit["snapshots"], audit["folds"] = [], []
    files["features.jsonl"], files["labels.jsonl"], files["split_manifest.jsonl"] = [], [], []
    for stamp, labels in (
        (TRAIN, tuple(i % 2 for i in range(count))),
        (IMMATURE, (1, 0) if reverse else (0, 1)),
        (FEB, targets),
        (VALIDATION[0], (1, 0) if reverse else (0, 1)),
        (VALIDATION[1], (0, 1)),
    ):
        end = (datetime.fromisoformat(stamp) + timedelta(days=30)).isoformat()
        windows = [7, 30, 90] if stamp in VALIDATION else [7, 30]
        audit["snapshots"].append(
            dict(
                template,
                snapshot_time=stamp,
                label_end=end,
                complete_windows_days=windows,
                customers=len(labels),
                complete_labels=len(labels),
                positive_labels=sum(labels),
            )
        )
        for index, label in enumerate(labels):
            key = {"snapshot_time": stamp, "customer_id": str(index)}
            row: dict[str, Any] = {**key, "recency_days": index % 2}
            for days in WINDOWS:
                row[f"order_count_{days}d"] = 1 if days in windows else None
                row[f"sales_amount_{days}d"] = "1.00" if days in windows else None
            files["features.jsonl"].append(row)
            files["labels.jsonl"].append(dict(key, label_end=end, status="complete", label=label))
            for fold in VALIDATION:
                if stamp == fold or end <= fold:
                    files["split_manifest.jsonl"].append(
                        dict(
                            key,
                            fold_id=fold,
                            role="validation" if stamp == fold else "train",
                            label_available_at=end,
                        )
                    )
    for i, fold in enumerate(VALIDATION):
        audit["folds"].append(
            dict(
                fold_id=fold,
                train_rows=count + 2 + len(targets) + 2 * i,
                validation_rows=2,
                immature_train_rows=0,
            )
        )
    return files


def _run(path: Path, files: dict[str, Any], time: str = FEB, code: int = 0) -> Path:
    path.mkdir()
    _write(path, files)
    output = path.with_name(path.name + "-results")
    output.mkdir()
    arguments = ["--input", str(path), "--output", str(output), "--calibration-time", time]
    assert calibration.main(arguments) == code
    return output


def test_same_fit_and_ranking_with_independent_probability_metrics(tmp_path: Path) -> None:
    output = _run(tmp_path / "first", _panel())
    changed = _run(tmp_path / "altered", _panel(reverse=True))
    data = (output / "predictions.jsonl").read_bytes()
    assert data == (changed / "predictions.jsonl").read_bytes()
    rows = [json.loads(row) for row in data.splitlines()]
    assert len(rows) == 8
    assert {r["snapshot_time"] for r in rows} == set(VALIDATION)
    assert all(r["training_cutoff"] == FEB and "label" not in r for r in rows)
    metrics = json.loads((output / "metrics.json").read_bytes())
    cal = metrics["calibration"]
    assert cal["train_rows"] == 50 and cal["rows"] == 4 and cal["positives"] == 2
    assert cal["label_end"] == VALIDATION[0] and cal["slope"] > 0
    for fold in metrics["folds"]:
        assert fold["train_rows"] == 50 and fold["train_positives"] == 25
        raw, adjusted = fold["models"]["B3"], fold["models"]["B3_calibrated"]
        assert adjusted["top"] == raw["top"]
        assert adjusted["metrics"]["average_precision"] == raw["metrics"]["average_precision"]
        predictions = [r for r in rows if r["snapshot_time"] == fold["fold_id"]]
        baseline, calibrated = predictions[:2], predictions[2:]
        for before, after in zip(baseline, calibrated, strict=True):
            assert before["customer_id"] == after["customer_id"]
            assert before["p_purchase"] == before["score"] == after["score"]
            odds = before["score"] / (1 - before["score"])
            expected = 1 / (1 + math.exp(-cal["intercept"] - cal["slope"] * math.log(odds)))
            assert after["p_purchase"] == pytest.approx(expected)
        p, q = (r["p_purchase"] for r in calibrated)
        assert adjusted["metrics"]["brier_score"]["value"] == pytest.approx(
            (p**2 + (1 - q) ** 2) / 2
        )
        assert adjusted["metrics"]["log_loss"]["value"] == pytest.approx(
            -(math.log1p(-p) + math.log(q)) / 2
        )
        assert sum(group["rows"] for group in adjusted["reliability_bins"]) == 2
    usage = json.loads((output / "resources.json").read_bytes())
    assert usage["worker_peak_rss_bytes"] > 0
    assert all(
        usage[key] >= 0
        for key in ("base_fit_seconds", "calibration_fit_seconds", "predict_seconds")
    )


@pytest.mark.parametrize(
    ("targets", "count", "reason"),
    [
        ((), 50, "empty_calibration"),
        ((1, 1), 50, "one_class_calibration"),
        ((1, 0), 50, "nonpositive_slope"),
        ((0, 1), 2, "constant_calibration_score"),
        ((0, 1), 1, "one_class_training"),
        ((0, 1), 0, "empty_training"),
    ],
)
def test_unavailable_sigmoid_preserves_raw_model_when_possible(
    tmp_path: Path, targets: tuple[int, ...], count: int, reason: str
) -> None:
    output = _run(tmp_path / "input", _panel(targets, count=count))
    metrics = json.loads((output / "metrics.json").read_bytes())
    assert metrics["calibration"]["reason"] == reason
    raw_available = count >= 2
    for fold in metrics["folds"]:
        models = fold["models"]
        assert (models["B3"]["status"] == "ok") is raw_available
        assert models["B3_calibrated"]["reason"] == reason
        bins = models["B3_calibrated"]["reliability_bins"]
        assert len(bins) == 10 and not any(b["rows"] for b in bins)
    rows = (output / "predictions.jsonl").read_bytes().splitlines()
    assert len(rows) == (4 if raw_available else 0)
    assert all(json.loads(row)["model_version"] == "B3" for row in rows)
    usage = json.loads((output / "resources.json").read_bytes())
    assert (usage["base_fit_seconds"] is not None) is raw_available
    assert (usage["predict_seconds"] is not None) is raw_available


@pytest.mark.parametrize("time", [MAR, FEB, VALIDATION[0]])
def test_calendar_requires_present_and_mature_calibration(tmp_path: Path, time: str) -> None:
    # March 1st is only 28 days after February 1st. March 3rd is absent.
    files = _example()
    files["manifest.json"]["calendar"]["validation_times"] = [MAR]
    files["audit.json"]["folds"] = files["audit.json"]["folds"][1:]
    files["split_manifest.jsonl"] = files["split_manifest.jsonl"][2:]
    output = _run(tmp_path / "input", files, time=time, code=1)
    assert not list(output.iterdir())


def test_numerical_failure_aborts_publication(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setitem(purchase_models._LOGISTIC, "max_iter", 1)
    output = _run(tmp_path / "input", _panel(), code=3)
    assert not list(output.iterdir())
