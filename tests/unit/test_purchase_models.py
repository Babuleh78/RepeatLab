import json
import math
from io import BytesIO
from pathlib import Path

import pytest

from repeatlab import purchase_models
from repeatlab._development import FitFold, Fold
from repeatlab.baselines import Prediction
from repeatlab.purchase_models import (
    _fit_probabilities,
    _paired_ap,
    _reliability_bins,
    _run_model_fold,
)


def _row(recency: int, count: float | None = 1.0) -> tuple[float | None, ...]:
    return (recency, 1, 1, 1, 1, 1, 1, count, count)


def test_fits_only_mature_values_and_ignores_columns_absent_in_training() -> None:
    training = [(_row(1, None), 0), (_row(1, None), 0), (_row(3, None), 1), (_row(3, None), 1)]
    predictions = _fit_probabilities(iter(training), 4, {"a": _row(1), "b": _row(3)})
    repeated = _fit_probabilities(
        iter(training), 4, {"a": _row(1, 1e30), "b": _row(3, 5e20), "c": _row(100)}
    )
    assert predictions == repeated[:2]
    low, high = (row.score for row in predictions)
    assert 0 < low < 0.5 < high < 1
    assert all(row.p_purchase == row.score for row in predictions)
    # Four balanced samples at standardized -1 and +1 give w = 4/(1 + exp(w)).
    assert low == pytest.approx(1 - high)
    assert math.log(high / (1 - high)) == pytest.approx(4 * (1 - high), abs=1e-6)


def test_missing_history_and_observed_zero_receive_distinct_probabilities() -> None:
    training = [(_row(1, None), 1), (_row(1, None), 1), (_row(1, 0), 0), (_row(1, 0), 0)]
    missing, zero = _fit_probabilities(iter(training), 4, {"a": _row(1, None), "b": _row(1, 0)})
    assert missing.score > 0.5 > zero.score
    # Only the unscaled binary indicator differs. The intercept is unpenalized.
    beta = 2 * math.log(missing.score / (1 - missing.score))
    assert beta == pytest.approx(2 * (1 - missing.score), abs=1e-6)


def test_reliability_bin_edges_and_empty_bins() -> None:
    probabilities = [0.0, math.nextafter(0.1, 0), 0.1, 0.9, 1.0]
    predictions = [Prediction(str(i), p, p) for i, p in enumerate(probabilities)]
    labels = {"0": 0, "1": 1, "2": 1, "3": 0, "4": 1}
    bins = _reliability_bins(predictions, labels)
    assert len(bins) == 10
    assert [b.rows for b in bins] == [2, 1, 0, 0, 0, 0, 0, 0, 0, 2]
    assert bins[9].event_rate == bins[0].event_rate == 0.5
    assert bins[9].mean_prediction == pytest.approx(0.95)
    assert bins[1].mean_prediction == 0.1
    assert bins[5].mean_prediction is bins[5].event_rate is None


def _fold(classes: list[int], outcomes: dict[str, int], month: int = 6) -> FitFold:
    customers = {c: 7 - i for i, c in enumerate(outcomes)}
    return FitFold(
        Fold(f"2021-{month:02d}-01T00:00:00", len(classes), sum(classes), customers, outcomes),
        iter([(_row(i), target) for i, target in enumerate(classes)]),
        {c: _row(r) for c, r in customers.items()},
    )


def test_changing_future_labels_only_changes_evaluation() -> None:
    stream, flipped = BytesIO(), BytesIO()
    initial, _ = _run_model_fold(_fold([0, 0, 1, 1], {"a": 0, "b": 1}), stream)
    reversed_report, _ = _run_model_fold(_fold([0, 0, 1, 1], {"a": 1, "b": 0}), flipped)
    assert stream.getvalue() == flipped.getvalue()
    b2 = [json.loads(row) for row in stream.getvalue().splitlines() if b'"B2"' in row]
    assert len(b2) == 2 and b2[0]["p_purchase"] > b2[1]["p_purchase"]
    assert initial.models["B2"].metrics["average_precision"].value == 0.5
    assert reversed_report.models["B2"].metrics["average_precision"].value == 1
    p_a, p_b = (p["p_purchase"] for p in b2)
    assert initial.models["B2"].metrics["log_loss"].value == pytest.approx(
        -(math.log1p(-p_a) + math.log(p_b)) / 2
    )
    assert initial.models["B2"].metrics["brier_score"].value == pytest.approx(
        (p_a**2 + (1 - p_b) ** 2) / 2
    )


@pytest.mark.parametrize(
    ("classes", "reason"), [([], "empty_training"), ([1, 1], "one_class_training")]
)
def test_unavailable_b2_keeps_earlier_baselines_and_paired_dates(
    classes: list[int], reason: str
) -> None:
    stream = BytesIO()
    missing, bins = _run_model_fold(_fold(classes, {"a": 1, "b": 0}, month=5), stream)
    assert missing.models["B2"].reason == reason
    assert b'"B2"' not in stream.getvalue()
    assert missing.models["B1"].status == "ok" and not any(b.rows for b in bins)
    assert missing.models["B0"].status == ("ok" if classes else "unavailable")
    valid, _ = _run_model_fold(_fold([0, 0, 1, 1], {"a": 1, "b": 0}), stream)
    # B2 puts a first, B1 puts b first. The comparison uses the one common date.
    paired = _paired_ap([missing, valid], "B1")
    assert (paired["mean"], paired["defined_folds"], paired["total_folds"]) == (0.5, 1, 2)


def test_nonconvergence_aborts_publication(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    source = tmp_path / "source"
    source.mkdir()
    (source / "manifest.json").write_bytes(b"synthetic panel")
    output = tmp_path / "output"
    output.mkdir()
    fit = _fold([0, 0, 1, 1], {"synthetic-customer": 1})
    monkeypatch.setattr(purchase_models, "read_model_folds", lambda _: iter([fit]))
    monkeypatch.setitem(purchase_models._LOGISTIC, "max_iter", 1)
    assert purchase_models.main(["--input", str(source), "--output", str(output)]) == 3
    assert not list(output.iterdir())
    assert "synthetic-customer" not in capsys.readouterr().err
