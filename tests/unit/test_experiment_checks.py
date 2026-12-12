"""Reproduce the two saved comparisons and segment results without fitting anything."""

import json
import shutil
from pathlib import Path
from typing import Any

import pytest
from test_calibration import _panel
from test_development_reader import FEB
from test_segment_inputs import _save

from repeatlab import segments
from repeatlab._experiment_checks import checked_results

type _Runs = tuple[Path, Path, Path, Path]


def _runs(root: Path, targets: tuple[int, ...]) -> _Runs:
    for kind in ("boosting", "calibration"):
        directory = root / kind
        directory.mkdir()
        _save(directory, _panel(targets), calibrated=kind == "calibration")
    panel = root / "boosting/development"
    expanding, frozen = root / "boosting/evaluation", root / "calibration/evaluation"
    groups = root / "segments"
    groups.mkdir()
    (groups / "manifest.json").write_text(json.dumps({"reference_time": FEB}), encoding="utf-8")
    result = segments._metrics(panel, expanding, frozen, FEB)
    (groups / "segments.json").write_text(json.dumps(result), encoding="utf-8")
    return panel, expanding, frozen, groups


@pytest.fixture(scope="module")
def saved(tmp_path_factory: pytest.TempPathFactory) -> _Runs:
    return _runs(tmp_path_factory.mktemp("results"), (0, 1, 0, 1))


def test_journal_reproduces_original_reports_without_training(
    saved: _Runs, monkeypatch: pytest.MonkeyPatch
) -> None:
    def forbidden(*args: object, **kwargs: object) -> None:
        raise AssertionError("Training must not run when replaying metrics")

    monkeypatch.setattr("sklearn.ensemble.HistGradientBoostingClassifier.fit", forbidden)
    monkeypatch.setattr("sklearn.linear_model.LogisticRegression.fit", forbidden)
    _, expanding, frozen, groups = saved
    expected = (
        json.loads((expanding / "metrics.json").read_bytes()),
        json.loads((frozen / "metrics.json").read_bytes()),
        json.loads((groups / "segments.json").read_bytes()),
    )
    assert checked_results(*saved) == expected
    assert expected[0]["comparison"]["decision"] == "insufficient_data"
    assert expected[1]["comparison"]["decision"] == "insufficient_data"


def test_missing_calibrator_still_has_valid_results(tmp_path: Path) -> None:
    _, frozen, _ = checked_results(*_runs(tmp_path, (0, 0)))
    assert frozen["calibration"]["reason"] == "one_class_calibration"
    assert frozen["comparison"]["comparable_dates"] == []


@pytest.mark.parametrize(
    ("index", "field", "value"),
    [
        (1, "model_config.B2.logistic_regression.C", 1.0 + 1e-14),
        (1, "model_config.B3.openmp_threads", True),
        (1, "model_config.B3.features", ["private-column"]),
        (1, "paired_ap.B2-B1.mean", -0.91),
        (1, "comparison.minimum_mean_delta_ap", 0.005 + 1e-15),
        (1, "comparison.decision", "B3_candidate"),
        (1, "comparison.bootstrap.defined", 2001),
        (1, "comparison.bootstrap.confidence_level", 0.95 - 1e-15),
        (2, "model_config.B3_calibrated.input", "score"),
        (2, "calibration.intercept", 10.0),
        (2, "calibration.slope", 0.015),
        (2, "calibration.private-column", 1),
        (2, "comparison.decision", "calibrate_B3"),
        (2, "comparison.bootstrap.seed", 43),
        (2, "comparison.mean_brier_gain", 0.14),
        (2, "comparison.bootstrap.lower", 0.12),
        (3, "minimum_rows", 99),
        (3, "reference_time", "2021-01-02T00:00:00"),
        (3, "folds.0.groups.0.rows", 555),
        (3, "macro.0.prevalence.defined_folds", 2),
    ],
)
def test_changed_saved_values_are_rejected(
    saved: _Runs, tmp_path: Path, index: int, field: str, value: object
) -> None:
    runs = list(saved)
    runs[index] = shutil.copytree(saved[index], tmp_path / "private-directory")
    path = runs[index] / ("segments.json" if index == 3 else "metrics.json")
    contents: dict[str, Any] = json.loads(path.read_bytes())
    target: Any = contents
    *keys, name = field.split(".")
    for key in keys:
        target = target[int(key) if key.isdigit() else key]
    target[name] = value
    path.write_text(json.dumps(contents), encoding="utf-8")
    with pytest.raises(ValueError) as error:
        checked_results(*runs)
    assert "private" not in str(error.value)
