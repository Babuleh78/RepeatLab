"""Reconcile saved predictions with complete development rows and per-date metrics."""

import json
from copy import deepcopy
from pathlib import Path
from typing import Any

import pytest
from test_calibration import VALIDATION, _panel
from test_development_reader import FEB, MAR, _example, _write

from repeatlab import boosting, calibration
from repeatlab._development import Fold, read_calibration_split, read_development_dataset
from repeatlab._segment_inputs import read_evaluation
from repeatlab.baselines import Prediction

type _Saved = tuple[bool, tuple[Fold, ...], dict[str, Any]]


def _save(path: Path, panel: dict[str, Any], *, calibrated: bool) -> tuple[Fold, ...]:
    source = path / "development"
    source.mkdir()
    _write(source, panel)
    output = path / "evaluation"
    output.mkdir()
    args = ["--input", str(source), "--output", str(output)]
    kind = "calibration" if calibrated else "boosting"
    manifest: dict[str, Any] = {
        "schema": f"repeatlab-purchase-{kind}",
        "schema_version": 1,
        "policy_version": f"purchase-{kind}-v1",
        "status": "completed",
        "horizon_days": 30,
        "models": ["B3", "B3_calibrated"] if calibrated else ["B0", "B1", "B2", "B3"],
    }
    if calibrated:
        manifest["calibration_time"] = FEB
        assert calibration.main([*args, "--calibration-time", FEB]) == 0
    else:
        assert boosting.main(args) == 0
    (output / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
    if calibrated:
        return tuple(fold for fold, _ in read_calibration_split(source, FEB).validation)
    return read_development_dataset(source).folds


@pytest.fixture(scope="module", params=[False, True], ids=["boosting", "calibration"])
def evaluations(request: pytest.FixtureRequest, tmp_path_factory: pytest.TempPathFactory) -> _Saved:
    root = tmp_path_factory.mktemp("panel")
    folds = _save(root, _panel(), calibrated=request.param)
    output = root / "evaluation"
    rows = (output / "predictions.jsonl").read_bytes().splitlines()
    return (
        request.param,
        folds,
        {
            "manifest.json": json.loads((output / "manifest.json").read_bytes()),
            "metrics.json": json.loads((output / "metrics.json").read_bytes()),
            "predictions.jsonl": [json.loads(row) for row in rows],
        },
    )


@pytest.fixture
def saved(evaluations: _Saved) -> _Saved:
    return deepcopy(evaluations)


def _read(directory: Path, saved: _Saved) -> dict[str, dict[str, dict[str, Prediction]]]:
    calibrated, folds, _ = saved
    if calibrated:
        return read_evaluation(directory, folds, calibrated=True, calibration_counts=(4, 2))
    return read_evaluation(directory, folds, calibrated=False)


def test_shuffled_predictions_join_by_date_model_and_customer(
    tmp_path: Path, saved: _Saved
) -> None:
    calibrated, _, files = saved
    _write(tmp_path, files)  # Reverses all prediction rows.
    result = _read(tmp_path, saved)
    assert tuple(result) == VALIDATION
    for models in result.values():
        assert list(models) == files["manifest.json"]["models"]
        assert all(list(rows) == ["0", "1"] for rows in models.values())
        assert models["B3"]["1"].score > models["B3"]["0"].score
        if calibrated:
            assert models["B3_calibrated"]["1"].score == models["B3"]["1"].score
            assert models["B3_calibrated"]["1"].p_purchase != models["B3"]["1"].p_purchase
        else:
            assert models["B0"]["0"] == Prediction("0", 0.5, 0.5)
            assert models["B1"]["1"] == Prediction("1", -1, None)


def _reject(directory: Path, saved: _Saved) -> None:
    _write(directory, saved[2])
    with pytest.raises(ValueError) as error:
        _read(directory, saved)
    assert "private" not in str(error.value)
    assert str(directory) not in str(error.value)


@pytest.mark.parametrize(
    "changes",
    [
        {"customer_id": "private-customer"},
        {"customer_id": 0},
        {"customer_id": "1"},  # Same number of rows but a duplicate customer.
        {"snapshot_time": FEB},
        {"training_cutoff": VALIDATION[1]},
        {"model_version": "B4"},
        {"horizon_days": 30.0},
        {"horizon_days": 31},
        {"score": "0.5"},
        {"score": False, "p_purchase": False},
        {"score": -0.1, "p_purchase": -0.1},
        {"score": 1.1, "p_purchase": 1.1},
        {"p_purchase": float("inf")},
        {"score": float("nan")},
        {"p_purchase": None},
        {"score": 0.3},
        {"score": 0.4, "p_purchase": 0.4},
        {"label": 0},
    ],
)
def test_invalid_prediction_rejected(
    tmp_path: Path, saved: _Saved, changes: dict[str, Any]
) -> None:
    rows = saved[2]["predictions.jsonl"]
    next(r for r in rows if r["model_version"] == "B3").update(changes)
    _reject(tmp_path, saved)


@pytest.mark.parametrize("duplicate", [True, False])
def test_prediction_keys_required_exactly_once(
    tmp_path: Path, saved: _Saved, duplicate: bool
) -> None:
    rows = saved[2]["predictions.jsonl"]
    if duplicate:
        rows.append(rows[0])
    else:
        rows.pop()
    _reject(tmp_path, saved)


def test_model_specific_scores_are_checked_even_if_rank_is_unchanged(
    tmp_path: Path, saved: _Saved
) -> None:
    calibrated, _, files = saved
    model = "B3_calibrated" if calibrated else "B1"
    row = next(r for r in files["predictions.jsonl"] if r["model_version"] == model)
    row["score"] = row["score"] / 2 if calibrated else 1
    _reject(tmp_path, saved)


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("fold_id", FEB),
        ("train_rows", 2),
        ("train_positives", 1),
        ("validation_rows", 2.0),
        ("validation_positives", True),
        ("prevalence", 0.2),
    ],
)
def test_fold_counts_must_match(tmp_path: Path, saved: _Saved, field: str, value: object) -> None:
    saved[2]["metrics.json"]["folds"][1][field] = value
    _reject(tmp_path, saved)


@pytest.mark.parametrize(
    "change",
    [
        {"prediction_rows": 1},
        {"status": "unavailable"},
        {"reason": "one_class_training"},
        {"reliability_bins": []},
        {"top": []},
        {"metrics": {}},
    ],
)
def test_saved_report_must_describe_the_predictions(
    tmp_path: Path, saved: _Saved, change: dict[str, Any]
) -> None:
    saved[2]["metrics.json"]["folds"][0]["models"]["B3"].update(change)
    _reject(tmp_path, saved)


def test_same_number_of_labels_but_wrong_customers_rejected(tmp_path: Path, saved: _Saved) -> None:
    saved[1][0].validation_labels.update({"0": 1, "1": 0})
    _reject(tmp_path, saved)


def test_macro_tolerates_roundoff_but_rejects_a_different_loss(
    tmp_path: Path, saved: _Saved
) -> None:
    loss = saved[2]["metrics.json"]["macro"]["B3"]["metrics"]["log_loss"]
    loss["mean"] += 1e-15
    _write(tmp_path, saved[2])
    assert _read(tmp_path, saved)[VALIDATION[0]]["B3"]
    loss["mean"] += 0.1
    _reject(tmp_path, saved)


def test_duplicate_json_key_with_private_value_is_not_exposed(
    tmp_path: Path, saved: _Saved
) -> None:
    _write(tmp_path, saved[2])
    path = tmp_path / "predictions.jsonl"
    path.write_bytes(path.read_bytes().replace(b"{", b'{"score": "private", ', 1))
    with pytest.raises(ValueError) as error:
        _read(tmp_path, saved)
    assert "private" not in str(error.value)


def test_empty_validation_and_one_class_training_do_not_create_predictions(tmp_path: Path) -> None:
    folds = _save(tmp_path, _example(), calibrated=False)
    directory = tmp_path / "evaluation"
    result = read_evaluation(directory, folds, calibrated=False)
    assert result[FEB]["B0"] == {"S1": Prediction("S1", 1.0, 1.0)}
    assert result[FEB]["B1"] == {"S1": Prediction("S1", -7, None)}
    assert result[FEB]["B2"] == result[FEB]["B3"] == {}
    assert result[MAR] == {"B0": {}, "B1": {}, "B2": {}, "B3": {}}
    path = directory / "predictions.jsonl"
    with path.open("ab") as stream:
        stream.write(path.read_bytes().splitlines()[0].replace(b"B0", b"B3"))
    with pytest.raises(ValueError):
        read_evaluation(directory, folds, calibrated=False)


@pytest.mark.parametrize(
    ("targets", "count"), [((), 50), ((1, 1), 50), ((1, 0), 50), ((0, 1), 2), ((0, 1), 0)]
)
def test_unavailable_calibration_preserves_frozen_b3_when_fitted(
    tmp_path: Path, targets: tuple[int, ...], count: int
) -> None:
    folds = _save(tmp_path, _panel(targets, count=count), calibrated=True)
    directory = tmp_path / "evaluation"
    result = read_evaluation(
        directory, folds, calibrated=True, calibration_counts=(len(targets), sum(targets))
    )
    for pair in result.values():
        assert pair["B3"].keys() == ({"0", "1"} if count else set())
        assert pair["B3_calibrated"] == {}
    with pytest.raises(ValueError):
        read_evaluation(directory, folds, calibrated=True, calibration_counts=(3, 0))


def test_frozen_sigmoid_cannot_reverse_probabilities_even_with_identical_metrics(
    tmp_path: Path,
) -> None:
    panel = _panel()
    for row in panel["labels.jsonl"]:
        if row["snapshot_time"] == VALIDATION[0]:
            row["label"] = 0
    panel["audit.json"]["snapshots"][-2]["positive_labels"] = 0
    folds = _save(tmp_path, panel, calibrated=True)
    directory = tmp_path / "evaluation"
    path = directory / "predictions.jsonl"
    rows = [json.loads(row) for row in path.read_bytes().splitlines()]
    low, high = [
        r
        for r in rows
        if r["model_version"] == "B3_calibrated" and r["snapshot_time"] == VALIDATION[0]
    ]
    assert low["p_purchase"] < high["p_purchase"]
    low["p_purchase"], high["p_purchase"] = high["p_purchase"], low["p_purchase"]
    _write(directory, {"predictions.jsonl": rows})
    with pytest.raises(ValueError):
        read_evaluation(directory, folds, calibrated=True, calibration_counts=(4, 2))
