"""Check candidate routing, run metadata and deterministic publication."""

import json
from pathlib import Path
from typing import Any

import pytest

from repeatlab import experiments as journal


@pytest.mark.parametrize(
    ("ranking", "correction", "selected"),
    [
        ("insufficient_data", "calibrate_B3", None),
        ("insufficient_data", "keep_B3", None),
        ("keep_B2", "calibrate_B3", "B2"),
        ("keep_B2", "insufficient_data", "B2"),
        ("B3_candidate", "keep_B3", "B3"),
        ("B3_candidate", "calibrate_B3", "B3_calibrated"),
        ("B3_candidate", "insufficient_data", None),
    ],
)
def test_selection_routes_only_applicable_evidence(
    ranking: str, correction: str, selected: str | None
) -> None:
    models = {"B2": {"model": "B2"}, "B3": {"model": "B3"}}
    fixed = {"B3": models["B3"], "B3_calibrated": {"model": "B3_calibrated"}}
    chosen = journal._selection(
        {"comparison": {"decision": ranking}, "model_config": models},
        {"comparison": {"decision": correction}, "model_config": fixed},
    )
    assert chosen["model"] == selected and chosen["reason"]
    assert chosen["parameters"] == (
        fixed if selected == "B3_calibrated" else models[selected] if selected else None
    )


def _run() -> dict[str, Any]:
    return {
        "schema_version": 1,
        "started_at": "2021-01-01T12:00:00.123456701Z",
        "finished_at": "2021-01-01T12:00:00.123456702Z",
        "status": "execution_finished",
    }


@pytest.mark.parametrize(
    "change",
    [
        {"schema_version": True},
        {"finished_at": "2021-01-01T12:00:00.123456700Z"},
        {"started_at": "2021-02-29T12:00:00Z"},
        {"started_at": "2021-01-01T11:00:00Z-private"},
        {"started_at": "2021-01-01 11:00:00"},
        {"status": "failed"},
        {"git_commit": "private"},
    ],
)
def test_unknown_commit_is_not_inferred_from_untrusted_metadata(
    tmp_path: Path, change: dict[str, Any]
) -> None:
    run = tmp_path / "run.json"
    run.write_text(json.dumps(_run()), encoding="utf-8")
    (tmp_path / "manifest.json").write_bytes(b"{}")
    first = journal._source("input", tmp_path, None)
    assert first["git_commit"] is None
    assert first["started_at"] == _run()["started_at"]
    assert first["run_id"] == journal._source("input", tmp_path, None)["run_id"]
    run.write_text(json.dumps({**_run(), **change}), encoding="utf-8")
    with pytest.raises(ValueError):
        journal._source("input", tmp_path, None)


@pytest.mark.parametrize("bad", [True, -1.0, None, float("inf"), "secret", 1])
def test_fit_measurements_are_finite_and_tied_to_dates(tmp_path: Path, bad: Any) -> None:
    stamp = "2021-03-01T00:00:00"
    seconds: dict[str, Any] = {"B2": 1.0, "B3": 0.0}
    resources = {
        "schema_version": 1,
        "worker_peak_rss_bytes": 1000,
        "folds": [{"fold_id": stamp, "fit_predict_seconds": seconds}],
    }
    models = {k: {"status": "ok"} for k in seconds}
    metrics = {"folds": [{"fold_id": stamp, "models": models}]}
    path = tmp_path / "run.json"
    (tmp_path / "manifest.json").write_bytes(b"{}")
    run = {**_run(), "resources": resources, "java_version": "25"}
    path.write_text(json.dumps(run), encoding="utf-8")
    assert journal._source("boosting", tmp_path, metrics)["resources"] == resources
    seconds["B3"] = bad
    path.write_text(json.dumps(run), encoding="utf-8")
    with pytest.raises(ValueError):
        journal._source("boosting", tmp_path, metrics)


@pytest.mark.parametrize(
    ("reason", "base", "fit"),
    [
        (None, 0.1, 0.2),
        ("nonpositive_slope", 0.1, 0.2),
        ("empty_training", None, None),
        ("one_class_training", None, None),
        ("one_class_calibration", 0.1, None),
        ("constant_calibration_score", 0.1, None),
    ],
)
def test_distinguish_skipped_and_rejected_sigmoid_fit(
    tmp_path: Path, reason: str | None, base: float | None, fit: float | None
) -> None:
    metrics = {"calibration": {"reason": reason}}
    resources = {
        "schema_version": 1,
        "worker_peak_rss_bytes": 1024,
        "base_fit_seconds": base,
        "calibration_fit_seconds": fit,
        "predict_seconds": base,
    }
    run = {**_run(), "resources": resources, "java_version": "25"}
    path = tmp_path / "run.json"
    (tmp_path / "manifest.json").write_bytes(b"{}")
    path.write_text(json.dumps(run), encoding="utf-8")
    assert journal._source("calibration", tmp_path, metrics)["resources"] == resources
    resources["calibration_fit_seconds"] = 1.0 if fit is None else None
    path.write_text(json.dumps(run), encoding="utf-8")
    with pytest.raises(ValueError):
        journal._source("calibration", tmp_path, metrics)


def test_failed_publication_keeps_original_receipt(tmp_path: Path) -> None:
    receipt = tmp_path / "receipt.json"
    receipt.write_bytes(b"original")
    with pytest.raises(FileExistsError):
        journal._publish(tmp_path, {"sources": {}, "generator_commit": "e" * 40})
    assert receipt.read_bytes() == b"original"
    assert not (tmp_path / "experiments.json").exists()
