"""Train the chosen boosting model and independently check Java-only scoring."""

import json
import shutil
import sys
from collections.abc import Iterable
from pathlib import Path
from typing import Any, NamedTuple

import numpy as np
import pytest
from sklearn.ensemble import HistGradientBoostingClassifier  # type: ignore[import-untyped]
from test_java_activity_features import FEATURES, activity
from test_java_analytics import records
from test_java_analytics_report import WORKBOOK, cli, ingest
from test_java_cohorts import document, sha256
from test_java_development_dataset import calendar, run_dataset
from test_java_purchase_boosting import run_boosting
from test_java_purchase_calibration import calibrate
from test_java_purchase_experiments import _run as journal
from test_java_purchase_segments import Runs, segments
from threadpoolctl import threadpool_limits  # type: ignore[import-untyped]

CUTOFF = "2023-01-31T00:00:00"
FREEZE = "2023-03-01T00:00:00"
COMMIT = "abcd" * 10
MARKER = "private-test-marker"


def _evidence(
    root: Path,
    *,
    weak_year: int,
    extra_rows: Iterable[tuple[str, str, str, str, str, str]] = (),
    commit: str = COMMIT,
) -> tuple[Path, Path]:
    # Separate annual cohorts avoid history overlap. Only the middle price group
    # returns often. A weak signal in the calibration cohort flattens the sigmoid.
    rows = []
    dates = []
    for year in range(2019, 2024):
        dates.append(f"{year}-01-01T00:00:00")
        returns = (12, 15, 12) if year == weak_year else (3, 27, 3)
        for price, hits in enumerate(returns, 1):
            for i in range(30):
                invoice = f"A{year}-{price}-{i}"
                buyer = f"{MARKER}-{invoice}"
                rows.append((invoice, "P", "1", f"{year - 1}-12-31", str(price), buyer))
                if i < hits:
                    rows.append((invoice + "B", "P", "1", f"{year}-01-05", str(price), buyer))
    rows.extend(extra_rows)
    raw = ingest(root, rows)
    config = calendar(
        root / "dates.json",
        observed_from="2018-01-01T00:00:00",
        observed_until=CUTOFF,
        snapshot_times=dates,
        validation_times=dates[-3:],
    )
    runs = Runs(root / "panel", root / "boosting", root / "calibration")
    run_dataset(raw, config, runs.panel, expected_code=0)
    run_boosting(runs.panel, runs.boosting, 0)
    calibrate(runs.panel, runs.calibration, dates[1], 0)
    groups = root / "groups"
    segments(runs, groups, 0, dates[1])
    log = root / "experiments"
    journal(
        {
            "input": runs.panel,
            "boosting": runs.boosting,
            "calibration": runs.calibration,
            "segments": groups,
        },
        log,
        0,
        commit,
    )
    return runs.panel, log


class Trained(NamedTuple):
    panel: Path
    journal: Path
    model: Path
    source: Path
    snapshot: Path


def _check(output: Path, code: int, expected: int, diagnostics: str) -> None:
    assert code == expected, diagnostics
    if output.exists():
        for artifact in output.iterdir():
            if artifact.name != "predictions.jsonl":
                diagnostics += artifact.read_text(encoding="utf-8")
    for marker in (MARKER, WORKBOOK, output.parent.name):
        assert marker not in diagnostics
    if expected == 1:
        assert {file.name for file in output.iterdir()} == {"fatal.json"}
        assert document(output / "fatal.json")["status"] == "failed"


def _train(
    panel: Path,
    log: Path,
    output: Path,
    expected: int,
    freeze: str = FREEZE,
    *,
    commit: str = COMMIT,
) -> None:
    result = cli(
        "purchase-train",
        "--input",
        panel,
        "--experiments",
        log,
        "--freeze-time",
        freeze,
        "--git-commit",
        commit,
        "--python",
        sys.executable,
        "--output",
        output,
    )
    _check(output, result.returncode, expected, result.stdout + result.stderr)


def _score(
    model: Path, snapshot: Path, output: Path, expected: int, version: str | None = None
) -> None:
    result = cli(
        "purchase-score",
        "--model",
        model,
        "--model-version",
        version or sha256(model / "model.json"),
        "--input",
        snapshot,
        "--output",
        output,
    )
    _check(output, result.returncode, expected, result.stdout + result.stderr)


@pytest.fixture(scope="module")
def trained(tmp_path_factory: pytest.TempPathFactory) -> Trained:
    root = tmp_path_factory.mktemp("chosen")
    panel, log = _evidence(root, weak_year=2020)
    assert document(log / "experiments.json")["selection"]["model"] == "B3"
    model = root / "model"
    _train(panel, log, model, 0)
    source = tmp_path_factory.mktemp("activity")
    ingest(
        source,
        [
            ("NEW1", "P", "1", "2023-02-28", "1", MARKER + "-1"),
            ("NEW2", "P", "1", "2023-02-28", "2", MARKER + "-2"),
            ("NEW3", "P", "1", "2023-02-28", "3", MARKER + "-3"),
            ("FUTURE", "P", "1", FREEZE, "2", MARKER + "-future"),
        ],
    )
    snapshot = root / "snapshot"
    result = activity(source, snapshot, start="2022-01-01T00:00:00", cutoff=FREEZE)
    assert result.returncode == 0, result.stderr
    return Trained(panel, log, model, source, snapshot)


def test_refit_includes_the_last_mature_snapshot_and_never_publishes_rows(trained: Trained) -> None:
    output = trained.model
    assert {file.name for file in output.iterdir()} == {"manifest.json", "model.json", "run.json"}
    manifest = document(output / "manifest.json")
    assert manifest["schema"] == "repeatlab-purchase-model"
    assert manifest["model_version"] == sha256(output / "model.json")
    assert manifest["artifacts"] == {"model.json": manifest["model_version"]}
    model = document(output / "model.json")
    assert model["model"] == "B3"
    assert model["training_cutoff"] == CUTOFF and model["freeze_time"] == FREEZE
    assert model["training_snapshots"] == 5
    assert model["training_rows"] == 450 and model["training_positives"] == 171
    assert model["generator_commit"] == COMMIT
    assert model["input_manifest_sha256"] == sha256(trained.panel / "manifest.json")
    assert model["experiments_manifest_sha256"] == sha256(trained.journal / "manifest.json")
    parameters = document(trained.journal / "experiments.json")["selection"]["parameters"]
    assert model["parameters"] == parameters
    assert len(model["trees"]) == parameters["hist_gradient_boosting"]["max_iter"]


def _reference(trained: Trained, snapshot: Path) -> dict[str, float]:
    # Rebuild the estimator without using the exported trees or the training worker.
    params = document(trained.journal / "experiments.json")["selection"]["parameters"]
    features = records(trained.panel / "features.jsonl")
    labels = {
        (r["snapshot_time"], r["customer_id"]): r["label"]
        for r in records(trained.panel / "labels.jsonl")
    }
    actual = records(snapshot / FEATURES)

    def matrix(rows: list[dict[str, Any]]) -> np.ndarray[Any, Any]:
        return np.array([[r[key] for key in params["features"]] for r in rows], dtype=np.float64)

    estimator = HistGradientBoostingClassifier(**params["hist_gradient_boosting"])
    y = [labels[row["snapshot_time"], row["customer_id"]] for row in features]
    with threadpool_limits(limits=1, user_api="openmp"):
        estimator.fit(matrix(features), y)
        probabilities = estimator.predict_proba(matrix(actual))[:, 1]
    return {r["customer_id"]: float(p) for r, p in zip(actual, probabilities, strict=True)}


@pytest.mark.parametrize("short", [False, True])
def test_java_scores_match_sklearn_on_new_buyers(
    trained: Trained, tmp_path: Path, short: bool
) -> None:
    snapshot = trained.snapshot
    if short:
        snapshot = tmp_path / "short"
        result = activity(trained.source, snapshot, start="2022-12-01T00:00:00", cutoff=FREEZE)
        assert result.returncode == 0, result.stderr
    output = tmp_path / "scores"
    _score(trained.model, snapshot, output, 0)
    assert {file.name for file in output.iterdir()} == {
        "manifest.json",
        "predictions.jsonl",
        "run.json",
    }
    manifest = document(output / "manifest.json")
    assert manifest["schema"] == "repeatlab-purchase-scores"
    assert manifest["artifacts"] == {"predictions.jsonl": sha256(output / "predictions.jsonl")}
    rows = records(output / "predictions.jsonl")
    reference = _reference(trained, snapshot)
    assert len(rows) == 3
    assert {r["customer_id"] for r in rows} == {f"{MARKER}-{i}" for i in range(1, 4)}
    for row in rows:
        key = row["customer_id"]
        assert row == {
            "customer_id": key,
            "snapshot_time": FREEZE,
            "horizon_days": 30,
            "p_purchase": pytest.approx(reference[key], abs=1e-12, rel=0),
            "model_version": sha256(trained.model / "model.json"),
            "data_version": sha256(snapshot / "manifest.json"),
            "history_coverage": [7, 30, 90] if short else [7, 30, 90, 180],
            "warnings": ["incomplete_history"] if short else [],
        }


def test_train_refuses_a_journal_selecting_the_calibrated_candidate(tmp_path: Path) -> None:
    panel, log = _evidence(tmp_path, weak_year=2019)
    assert document(log / "experiments.json")["selection"]["model"] == "B3_calibrated"
    _train(panel, log, tmp_path / "rejected", 1)


@pytest.mark.parametrize("change", ["parameter", "late_calibration", "empty_validation"])
def test_train_rejects_rehashed_evidence(trained: Trained, tmp_path: Path, change: str) -> None:
    log = shutil.copytree(trained.journal, tmp_path / "journal")
    path = log / "experiments.json"
    evidence = document(path)
    ranking, calibration, _ = evidence["experiments"]
    if change == "late_calibration":
        calibration["result"]["calibration"].update(
            snapshot_time="2023-01-01T00:00:00", label_end=CUTOFF
        )
    elif change == "empty_validation":
        ranking["result"]["folds"][0].update(validation_rows=0, validation_positives=0)
    else:
        evidence["selection"]["parameters"]["hist_gradient_boosting"]["max_iter"] += 1
    path.write_text(json.dumps(evidence), encoding="utf-8")
    marker = log / "manifest.json"
    manifest = document(marker)
    manifest["artifacts"][path.name] = sha256(path)
    marker.write_text(json.dumps(manifest), encoding="utf-8")
    _train(trained.panel, log, tmp_path / "rejected", 1)


def test_score_flags_quarantined_history(trained: Trained, tmp_path: Path) -> None:
    ingest(
        tmp_path,
        [
            ("GOOD", "P", "1", "2023-02-28", "1", MARKER + "-ok"),
            ("UNDATED", "P", "1", "invalid", "2", MARKER + "-unknown"),
        ],
    )
    snapshot = tmp_path / "snapshot"
    result = activity(tmp_path, snapshot, start="2022-01-01T00:00:00", cutoff=FREEZE)
    assert result.returncode == 2, result.stderr
    output = tmp_path / "predicted"
    _score(trained.model, snapshot, output, 2)
    assert document(output / "manifest.json")["data_status"] == "quarantined"
    (row,) = records(output / "predictions.jsonl")
    assert row["customer_id"] == MARKER + "-ok"
    assert row["warnings"] == ["quarantined_history"]


def test_training_and_prediction_boundaries(trained: Trained, tmp_path: Path) -> None:
    _train(trained.panel, trained.journal, tmp_path / "early", 1, "2023-01-30T23:59:59")
    before = tmp_path / "before"
    result = activity(
        trained.source, before, start="2022-01-01T00:00:00", cutoff="2023-02-28T23:59:59"
    )
    assert result.returncode == 0, result.stderr
    _score(trained.model, before, tmp_path / "past", 1)


def test_score_requires_the_pinned_version_and_untouched_model(
    trained: Trained, tmp_path: Path
) -> None:
    _score(trained.model, trained.snapshot, tmp_path / "wrong", 1, "0" * 64)
    changed = shutil.copytree(trained.model, tmp_path / "model")
    path = changed / "model.json"
    model = document(path)
    model["baseline"] += 1
    path.write_text(json.dumps(model), encoding="utf-8")
    _score(changed, trained.snapshot, tmp_path / "altered", 1)


@pytest.mark.parametrize("field", ["config_sha256", "sql_sha256", "feature_allowlist", "duplicate"])
def test_score_rejects_an_incompatible_snapshot(
    trained: Trained, tmp_path: Path, field: str
) -> None:
    snapshot = shutil.copytree(trained.snapshot, tmp_path / "snapshot")
    marker = snapshot / "manifest.json"
    manifest = document(marker)
    if field == "duplicate":
        data = snapshot / FEATURES
        lines = data.read_bytes().splitlines(keepends=True)
        lines[-1] = lines[0]
        data.write_bytes(b"".join(lines))
        manifest["artifacts"][FEATURES] = sha256(data)
    elif field == "config_sha256":
        manifest[field] = "0" * 64
    elif field == "sql_sha256":
        manifest[field]["activity_features.sql"] = "0" * 64
    else:
        manifest[field].append("label")
    marker.write_text(json.dumps(manifest), encoding="utf-8")
    _score(trained.model, snapshot, tmp_path / "rejected", 1)
