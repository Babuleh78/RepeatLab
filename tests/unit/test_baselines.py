import json
import math
from hashlib import sha256
from io import BytesIO
from pathlib import Path

import pytest

from repeatlab._development import DevelopmentDataset, Fold
from repeatlab.baselines import Metric, _macro, _predictions, _run_fold, write_baselines

CUTOFF = "2021-04-01T00:00:00"


def test_score_types_and_reference_metrics_with_tied_thresholds() -> None:
    fold = Fold(CUTOFF, 4, 1, {"D": 3, "B": 2, "A": 1, "C": 3}, dict(A=1, B=0, C=1, D=0))
    output = BytesIO()
    report = _run_fold(fold, output)
    rows = [json.loads(line) for line in output.getvalue().splitlines()]
    for row in rows:
        assert row["training_cutoff"] == row["snapshot_time"] == CUTOFF
        assert row["horizon_days"] == 30
        assert "label" not in row
        if row["model_version"] == "B0":
            assert row["score"] == row["p_purchase"] == 0.25
        else:
            assert row["p_purchase"] is None
            assert row["score"] == -fold.validation_features[row["customer_id"]]
    assert len(rows) == 8
    assert (report.validation_rows, report.validation_positives, report.prevalence) == (4, 2, 0.5)
    b0, b1 = report.models["B0"].metrics, report.models["B1"].metrics
    assert b0["average_precision"] == Metric(0.5)
    assert b0["roc_auc"] == Metric(0.5)
    assert b0["brier_score"] == Metric(0.3125)
    assert b0["log_loss"].value == pytest.approx(-(math.log(0.25) + math.log(0.75)) / 2)
    assert b1["average_precision"] == Metric(0.75)
    assert b1["roc_auc"] == Metric(0.625)
    assert b1["log_loss"] == b1["brier_score"] == Metric(None, "ranking_only")
    assert report.models["B0"].calibration_point == {
        "mean_prediction": 0.25,
        "event_rate": 0.5,
        "rows": 4,
    }
    assert report.models["B1"].calibration_point is None


def test_fractional_quotas_break_ties_by_hash_of_exact_customer_id() -> None:
    customers = ["00", "0", " 0", "é", "e\u0301", "客户", "🙂", *(str(i) for i in range(1, 15))]
    assert len(customers) == 21
    recency = dict.fromkeys(customers, 7)
    # First five SHA-256 digests in increasing order belong to 9, 8, 13, 10, é.
    labels = {c: int(c in {"9", "13", "é"}) for c in customers}
    for model in _run_fold(Fold(CUTOFF, 2, 1, recency, labels), BytesIO()).models.values():
        assert model.metrics["average_precision"].value == pytest.approx(3 / 21)
        assert model.metrics["roc_auc"] == Metric(0.5)
        assert [g.quota for g in model.top] == [2, 3, 5]
        assert [g.selected_count for g in model.top] == [2, 3, 5]
        assert [g.true_positives for g in model.top] == [1, 2, 3]
        assert [g.precision.value for g in model.top] == pytest.approx([0.5, 2 / 3, 0.6])
        assert [g.recall.value for g in model.top] == pytest.approx([1 / 3, 2 / 3, 1.0])


def test_empty_training_leaves_the_recency_rule_available() -> None:
    stream = BytesIO()
    models = _run_fold(Fold(CUTOFF, 0, 0, {"A": 1}, {"A": 1}), stream).models
    assert models["B0"].reason == "empty_training" and models["B0"].prediction_rows == 0
    assert models["B0"].top[0].quota == 1 and models["B0"].top[0].selected_count == 0
    assert models["B1"].status == "ok" and models["B1"].prediction_rows == 1
    assert json.loads(stream.getvalue())["model_version"] == "B1"
    assert models["B1"].metrics["average_precision"] == Metric(1)
    assert models["B1"].metrics["roc_auc"] == Metric(None, "one_class")
    assert _predictions("B1", {"A": 1}, 0.0) == _predictions("B1", {"A": 1}, 1.0)


def test_empty_validation_has_no_scores_or_defined_metrics() -> None:
    stream = BytesIO()
    report = _run_fold(Fold(CUTOFF, 1, 1, {}, {}), stream)
    assert stream.getvalue() == b"" and report.prevalence is None
    for model in report.models.values():
        assert model.reason == "empty_validation"
        assert all(m == Metric(None, "empty_validation") for m in model.metrics.values())
        assert model.top[0].quota == model.top[0].selected_count == 0


def test_changing_validation_outcomes_leaves_predictions_identical() -> None:
    recency = {"A": 1, "B": 4}
    original, flipped = BytesIO(), BytesIO()
    before = _run_fold(Fold(CUTOFF, 2, 1, recency, {"A": 0, "B": 1}), original)
    after = _run_fold(Fold(CUTOFF, 2, 1, recency, {"A": 1, "B": 0}), flipped)
    assert original.getvalue() == flipped.getvalue()
    assert before.models["B1"].metrics["roc_auc"] == Metric(0)
    assert after.models["B1"].metrics["roc_auc"] == Metric(1)


def test_negative_only_validation_against_probability_one() -> None:
    models = _run_fold(Fold(CUTOFF, 2, 2, {"A": 0}, {"A": 0}), BytesIO()).models
    for model in models.values():
        assert model.metrics["average_precision"] == Metric(None, "no_positives")
        assert model.metrics["roc_auc"] == Metric(None, "one_class")
        assert model.top[0].precision == Metric(0)
        assert model.top[0].recall == Metric(None, "no_positives")
    assert models["B0"].metrics["brier_score"] == Metric(1)
    assert models["B0"].metrics["log_loss"].value == pytest.approx(52 * math.log(2))


def test_macro_gives_every_defined_date_one_vote() -> None:
    tiny = Fold(CUTOFF, 2, 1, {"a": 0}, {"a": 1})
    bigger = Fold("2021-05-01T00:00:00", 2, 1, dict(a=2, b=1, c=0), dict(a=1, b=0, c=0))
    empty = Fold("2021-06-01T00:00:00", 2, 1, {}, {})
    averages = _macro([_run_fold(f, BytesIO()) for f in (tiny, bigger, empty)])
    b0, b1 = averages["B0"], averages["B1"]
    assert isinstance(b0, dict) and isinstance(b1, dict)
    assert b0["metrics"]["average_precision"] == {
        "mean": pytest.approx(2 / 3),
        "defined_folds": 2,
        "total_folds": 3,
    }
    assert b0["metrics"]["roc_auc"] == {"mean": 0.5, "defined_folds": 1, "total_folds": 3}
    assert b1["metrics"]["log_loss"] == {"mean": None, "defined_folds": 0, "total_folds": 3}
    assert b1["top"][0]["precision"] == {"mean": 0.5, "defined_folds": 2, "total_folds": 3}


def test_receipt_authenticates_complete_outputs_and_failure_preserves_existing_file(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    source = tmp_path / "input"
    source.mkdir()
    (source / "manifest.json").write_bytes(b"synthetic manifest")
    fold = Fold(CUTOFF, 2, 1, {"synthetic": 1}, {"synthetic": 1})
    monkeypatch.setattr(
        "repeatlab.baselines.read_development_dataset", lambda _: DevelopmentDataset((fold,))
    )
    output = tmp_path / "results"
    output.mkdir()
    write_baselines(source, output)
    receipt = json.loads((output / "receipt.json").read_bytes())
    assert receipt == {
        "protocol_version": 1,
        "input_manifest_sha256": sha256(b"synthetic manifest").hexdigest(),
        "artifacts": {
            name: sha256((output / name).read_bytes()).hexdigest()
            for name in ("predictions.jsonl", "metrics.json")
        },
    }

    occupied = tmp_path / "occupied"
    occupied.mkdir()
    (occupied / "metrics.json").write_bytes(b"keep")
    with pytest.raises(FileExistsError):
        write_baselines(source, occupied)
    assert list(occupied.iterdir()) == [occupied / "metrics.json"]
    assert (occupied / "metrics.json").read_bytes() == b"keep"
