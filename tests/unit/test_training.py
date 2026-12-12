"""Frozen numerical B3 export and replay on complete synthetic snapshots."""

import json
import math
import sys
from copy import deepcopy
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any

import pytest
from test_development_reader import WINDOWS, _example, _write

from repeatlab import training
from repeatlab._calibration_comparison import CalibrationDate, compare_calibration
from repeatlab._development import FEATURE_NAMES, read_final_training
from repeatlab._paired_bootstrap import PairedDate, compare_ap
from repeatlab.baselines import Prediction, _json_line
from repeatlab.boosting import _boosting_config
from repeatlab.calibration import _sigmoid_config
from repeatlab.experiments import _comparison, _selection
from repeatlab.orders import _file_sha256
from repeatlab.purchase_models import _logistic_config

_COMMIT = "e" * 40


def _panel(n: int = 13, *, extra_days: int = 0) -> dict[str, Any]:
    files = _example()
    manifest = files["manifest.json"]
    manifest.update(config_sha256="b" * 64, sql_sha256={"activity_features.sql": "c" * 64})
    start = datetime(2020, 12, 1)
    dates = [start + timedelta(days=30 * i) for i in range(1, n + 1)]
    checks = dates[-3:]
    manifest["calendar"].update(
        observed_until=(dates[-1] + timedelta(days=30 + extra_days)).isoformat(),
        snapshot_times=[d.isoformat() for d in dates],
        validation_times=[d.isoformat() for d in checks],
    )
    template = files["audit.json"]["snapshots"][0]
    audit: dict[str, Any] = {"schema_version": 1, "snapshots": [], "folds": []}
    files["audit.json"] = audit
    for name in ("features.jsonl", "labels.jsonl", "split_manifest.jsonl"):
        files[name] = []
    for i, date in enumerate(dates):
        time = date.isoformat()
        end = (date + timedelta(days=30)).isoformat()
        windows = [w for w in WINDOWS if w <= (date - start).days]
        audit["snapshots"].append(
            dict(
                template,
                snapshot_time=time,
                label_end=end,
                complete_windows_days=windows,
                customers=40,
                complete_labels=40,
                positive_labels=20,
            )
        )
        if date in checks:
            audit["folds"].append(
                dict(fold_id=time, train_rows=i * 40, validation_rows=40, immature_train_rows=0)
            )
        for j in range(40):
            key = {"customer_id": f"private-{j:02}", "snapshot_time": time}
            row: dict[str, Any] = {**key, "recency_days": j % 2}
            for w in WINDOWS:
                row[f"order_count_{w}d"] = 1 if w in windows else None
                row[f"sales_amount_{w}d"] = "1.25" if w in windows else None
            files["features.jsonl"].append(row)
            files["labels.jsonl"].append(dict(key, label=j % 2, status="complete", label_end=end))
            for cutoff in checks:
                if date <= cutoff:
                    files["split_manifest.jsonl"].append(
                        dict(
                            key,
                            fold_id=cutoff.isoformat(),
                            role="train" if date < cutoff else "validation",
                            label_available_at=end,
                        )
                    )
    return files


def _log(files: dict[str, Any]) -> dict[str, Any]:
    dates = files["manifest.json"]["calendar"]["validation_times"]
    snapshots = files["audit.json"]["snapshots"]
    cohort = snapshots[1]
    labels = {f"private-{i:02}": i % 2 for i in range(40)}
    base = [Prediction(key, 0.5, 0.5) for key in labels]
    raw = [Prediction(k, 0.9 if v else 0.1, 0.9 if v else 0.1) for k, v in labels.items()]
    corrected = [
        Prediction(k, p.score, 0.6 if v else 0.4)
        for (k, v), p in zip(labels.items(), raw, strict=True)
    ]
    ranking = compare_ap([PairedDate(t, labels, base, raw) for t in dates])
    correction = compare_calibration([CalibrationDate(t, labels, raw, corrected) for t in dates])

    def result(fixed: bool) -> dict[str, Any]:
        folds: list[dict[str, Any]] = []
        for t in dates:
            cutoff = cohort["snapshot_time"] if fixed else t
            training = [s for s in snapshots if s["label_end"] <= cutoff]
            details = {}
            for name, ap, p in (("B2", 0.5, 0.5), ("B3", 1.0, 0.9), ("B3_calibrated", 1.0, 0.6)):
                if name == ("B2" if fixed else "B3_calibrated"):
                    continue
                details[name] = {
                    "status": "ok",
                    "reason": None,
                    "prediction_rows": 40,
                    "metrics": {
                        "average_precision": {"value": ap},
                        "log_loss": {"value": -math.log(p)},
                        "brier_score": {"value": (1 - p) ** 2},
                    },
                }
            folds.append(
                {
                    "fold_id": t,
                    "models": details,
                    "train_rows": sum(s["complete_labels"] for s in training),
                    "train_positives": sum(s["positive_labels"] for s in training),
                    "validation_rows": 40,
                    "validation_positives": 20,
                    "prevalence": 0.5,
                }
            )
        return {
            "sklearn_version": "1.9.1",
            "model_config": {
                "B3": _boosting_config(),
                **({"B3_calibrated": _sigmoid_config()} if fixed else {"B2": _logistic_config()}),
            },
            "folds": folds,
            "macro": {
                name: {
                    "metrics": {
                        metric: {
                            "mean": value["value"],
                            "defined_folds": len(dates),
                            "total_folds": len(dates),
                        }
                        for metric, value in data["metrics"].items()
                    }
                }
                for name, data in folds[0]["models"].items()
            },
            "comparison": correction if fixed else ranking,
        }

    first, second = result(False), result(True)
    first["paired_ap"] = {
        "B3-B2": {
            "mean": 0.5,
            "defined_folds": len(dates),
            "total_folds": len(dates),
            "folds": [{"fold_id": date, "delta": 0.5, "reason": None} for date in dates],
        }
    }
    second["calibration"] = {
        "status": "ok",
        "reason": None,
        "snapshot_time": cohort["snapshot_time"],
        "label_end": cohort["label_end"],
        "train_rows": 40,
        "rows": cohort["complete_labels"],
        "positives": cohort["positive_labels"],
        "slope": 1.0,
        "intercept": 0.0,
    }
    return {
        "schema": "repeatlab-purchase-experiments-log",
        "schema_version": 1,
        "task_version": "purchase-experiments-v1",
        "feature_version": "activity-v1",
        "feature_allowlist": list(FEATURE_NAMES),
        "horizon_days": 30,
        "data_status": "ok",
        "experiments": [
            _comparison("ranking", first),
            _comparison("calibration", second),
            {"id": "segments", "result": {"reference_time": cohort["snapshot_time"]}},
        ],
        "selection": _selection(first, second),
    }


@pytest.fixture(scope="module")
def template() -> dict[str, Any]:
    stub: dict[str, Any] = json.loads(_json_line(_log(_panel())))
    return stub


def _paths(root: Path, files: dict[str, Any], record: dict[str, Any]) -> list[str]:
    source, log, output = (root / name for name in ("data", "experiments", "output"))
    for directory in (source, log, output):
        directory.mkdir()
    _write(source, files)
    digest = _file_sha256(source / "manifest.json")
    record.update(data_hash=digest, sources={"input": {"manifest_sha256": digest}})
    (log / "experiments.json").write_bytes(_json_line(record))
    (log / "manifest.json").write_bytes(b"{}")
    return [
        "--input",
        str(source),
        "--experiments",
        str(log),
        "--output",
        str(output),
        "--git-commit",
        _COMMIT,
        "--freeze-time",
        files["manifest.json"]["calendar"]["observed_until"],
    ]


def _predict(model: dict[str, Any], row: dict[str, Any]) -> float:
    margin = model["baseline"]
    for tree in model["trees"]:
        node = tree[0]
        while "value" not in node:
            x = row[FEATURE_NAMES[node["feature"]]]
            left = node["missing_left"] if x is None else float(x) <= node["threshold"]
            node = tree[node["left"] if left else node["right"]]
        margin += node["value"]
    return 1 / (1 + math.exp(-margin))


def test_all_mature_snapshots_including_last_and_export(
    tmp_path: Path, template: dict[str, Any]
) -> None:
    files = _panel()
    args = _paths(tmp_path, files, deepcopy(template))
    assert training.main(args) == 0
    output = tmp_path / "output"
    model = json.loads((output / "model.json").read_bytes())
    assert b"private-" not in (output / "model.json").read_bytes()
    assert model["training_rows"] == 520 and model["training_snapshots"] == 13
    assert model["training_positives"] == 260
    assert model["training_cutoff"] == model["freeze_time"] == args[-1]
    assert len(model["trees"]) == 100 and model["observed_features"] == list(FEATURE_NAMES)
    assert model["parameters"] == template["selection"]["parameters"]
    receipt = json.loads((output / "receipt.json").read_bytes())
    assert receipt["artifacts"] == {
        key: _file_sha256(output / key) for key in ("model.json", "parity.jsonl")
    }
    assert receipt["fit_seconds"] >= 0 and receipt["worker_peak_rss_bytes"] > 0
    rows = (output / "parity.jsonl").read_bytes().splitlines()
    for data, raw in zip(reversed(files["features.jsonl"]), rows, strict=True):
        expected = json.loads(raw)
        assert expected == {
            "customer_id": data["customer_id"],
            "snapshot_time": data["snapshot_time"],
            "p_purchase": pytest.approx(_predict(model, data), abs=1e-14),
        }


def test_full_reader_uses_all_rows_even_after_last_check(tmp_path: Path) -> None:
    files = _panel()
    calendar = files["manifest.json"]["calendar"]
    calendar["validation_times"].pop()
    files["audit.json"]["folds"].pop()
    files["split_manifest.jsonl"] = [
        r for r in files["split_manifest.jsonl"] if r["fold_id"] in calendar["validation_times"]
    ]
    _write(tmp_path, files)
    rows = read_final_training(tmp_path)
    assert [label for _, label in rows.training] == [0, 1] * 260


def test_reject_censored_or_single_class(tmp_path: Path) -> None:
    _write(tmp_path, _example())
    with pytest.raises(ValueError):
        read_final_training(tmp_path)
    files = _panel()
    for label in files["labels.jsonl"]:
        label["label"] = 0
    for snap in files["audit.json"]["snapshots"]:
        snap["positive_labels"] = 0
    _write(tmp_path, files)
    with pytest.raises(ValueError):
        read_final_training(tmp_path)


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("selection.model", "B2"),
        ("selection.reason", "calibrate_B3"),
        ("selection.parameters.hist_gradient_boosting.learning_rate", 0.100001),
        ("experiments.0.result.comparison.minimum_mean_delta_ap", 0.0001),
        ("experiments.0.result.comparison.mean_delta_ap", 0.004),
        ("experiments.0.result.comparison.bootstrap.lower", 0.0),
        ("experiments.1.result.comparison.decision", "calibrate_B3"),
        ("experiments.1.result.comparison.bootstrap.defined", 1899),
        ("experiments.1.result.comparison.bootstrap.seed", False),
        ("experiments.1.result.comparison.mean_brier_gain", 0.1),
        ("experiments.1.result.calibration.status", "unavailable"),
        ("experiments.1.result.calibration.label_end", "2021-03-02T00:00:00"),
        ("experiments.1.result.calibration.train_rows", 80),
        ("experiments.1.result.calibration.rows", 41),
        ("experiments.1.result.calibration.positives", 19),
        ("experiments.1.result.comparison.bootstrap.customers", 120),
        ("experiments.0.result.folds.1.train_rows", 40),
        ("experiments.0.result.folds.1.train_positives", 20),
        ("experiments.0.result.folds.1.validation_rows", 0),
        ("experiments.1.result.folds.2.train_rows", 80),
        ("experiments.1.result.folds.2.train_positives", 19),
        ("experiments.1.result.folds.2.validation_positives", 0),
        ("experiments.1.result.folds.2.prevalence", 0.1),
        ("experiments.0.result.folds.0.models.B2.prediction_rows", 0),
        ("experiments.1.result.folds.0.models.B3_calibrated.status", "unavailable"),
        ("experiments.2.result.reference_time", "2023-01-01T00:00:00"),
        ("experiments.1.result.macro.B3.metrics.log_loss.mean", 0.001),
        ("experiments.0.result.paired_ap.B3-B2.mean", 0.001),
        ("experiments.0.result.folds.0.models.B2.metrics.average_precision.value", 0.96),
        ("feature_allowlist.0", "private-label"),
        ("data_hash", "a" * 64),
    ],
)
def test_reject_inconsistent_selection_before_fit(
    tmp_path: Path,
    template: dict[str, Any],
    field: str,
    value: object,
    capsys: pytest.CaptureFixture[str],
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    args = _paths(tmp_path, _panel(), deepcopy(template))
    path = tmp_path / "experiments" / "experiments.json"
    document = json.loads(path.read_bytes())
    parent = document
    *keys, key = field.split(".")
    for step in keys:
        parent = parent[int(step) if step.isdigit() else step]
    parent[int(key) if key.isdigit() else key] = value
    path.write_bytes(_json_line(document))
    monkeypatch.setattr(training, "_fit_boosting", lambda *a: pytest.fail("Unexpected training"))
    assert training.main(args) == 1
    assert not list((tmp_path / "output").iterdir())
    err = capsys.readouterr().err
    assert "private" not in err and str(tmp_path) not in err


@pytest.mark.parametrize("cutoff", ["2021-01-31", "2021-10-27", "2023-01-01"])
def test_reject_calibration_outside_calendar_or_maturing_too_late(
    tmp_path: Path, template: dict[str, Any], monkeypatch: pytest.MonkeyPatch, cutoff: str
) -> None:
    files = _panel()
    journal = deepcopy(template)
    report = journal["experiments"][1]["result"]
    start = datetime.fromisoformat(cutoff)
    # Keep both the horizon and the frozen model's training counts plausible.
    mature = [s for s in files["audit.json"]["snapshots"] if s["label_end"] <= start.isoformat()]
    rows = len(mature) * 40
    report["calibration"].update(
        snapshot_time=start.isoformat(),
        label_end=(start + timedelta(days=30)).isoformat(),
        train_rows=rows,
    )
    for fold in report["folds"]:
        fold.update(train_rows=rows, train_positives=rows // 2)
    args = _paths(tmp_path, files, journal)
    monkeypatch.setattr(training, "_fit_boosting", lambda *a: pytest.fail("Unexpected training"))
    assert training.main(args) == 1
    assert not list((tmp_path / "output").iterdir())


def test_cutoff_is_observation_end_not_last_maturity(
    tmp_path: Path,
    template: dict[str, Any],
) -> None:
    files = _panel(extra_days=2)
    args = _paths(tmp_path, files, deepcopy(template))
    assert training.main([*args[:-1], "2021-01-01T00:00:00"]) == 1
    assert training.main(args) == 0
    model = json.loads((tmp_path / "output/model.json").read_bytes())
    assert model["training_cutoff"] == args[-1]
    assert model["data_status"] == "ok"
    assert model["training_cutoff"] != files["audit.json"]["snapshots"][-1]["label_end"]


def test_split_on_missingness_and_projection(tmp_path: Path) -> None:
    files = _panel(n=5)
    # Force a missing-only split on 90-day history. No row has 180 days of coverage.
    for row in files["features.jsonl"]:
        row["recency_days"] = 1
    for target in files["labels.jsonl"]:
        index = files["manifest.json"]["calendar"]["snapshot_times"].index(target["snapshot_time"])
        if index < 2:
            target["label"] = int(target["customer_id"] == "private-01")
    for audit in files["audit.json"]["snapshots"][:2]:
        audit["positive_labels"] = 1
    record = json.loads(_json_line(_log(files)))
    args = _paths(tmp_path, files, record)
    assert training.main(args) == 0
    model = json.loads((tmp_path / "output/model.json").read_bytes())
    assert model["observed_features"] == list(FEATURE_NAMES[:-2])
    root = model["trees"][0][0]
    assert root["threshold"] == sys.float_info.max and not root["missing_left"]
    for row, raw in zip(
        reversed(files["features.jsonl"]),
        (tmp_path / "output/parity.jsonl").read_bytes().splitlines(),
        strict=True,
    ):
        assert _predict(model, row) == pytest.approx(json.loads(raw)["p_purchase"], abs=1e-14)


def test_failed_publication_keeps_original(tmp_path: Path, template: dict[str, Any]) -> None:
    args = _paths(tmp_path, _panel(), deepcopy(template))
    receipt = tmp_path / "output/receipt.json"
    receipt.write_bytes(b"existing")
    assert training.main(args) == 1
    assert list(receipt.parent.iterdir()) == [receipt]
    assert receipt.read_bytes() == b"existing"
