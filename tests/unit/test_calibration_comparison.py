from collections.abc import Sequence
from dataclasses import replace

import numpy as np
import pytest
from sklearn.metrics import brier_score_loss, log_loss  # type: ignore[import-untyped]

from repeatlab import _calibration_comparison as comparison
from repeatlab._calibration_comparison import CalibrationDate, compare_calibration
from repeatlab.baselines import Prediction


def _date(
    fold_id: str, customers: str, positives: str, raw: Sequence[float], calibrated: Sequence[float]
) -> CalibrationDate:
    # Both variants retain the same ranking score.
    return CalibrationDate(
        fold_id,
        {c: int(c in positives) for c in customers},
        [Prediction(c, p, p) for c, p in zip(customers, raw, strict=True)],
        [Prediction(c, p, q) for c, p, q in zip(customers, raw, calibrated, strict=True)],
    )


def test_gains_and_paired_interval_match_explicit_customer_replication(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    folds = [
        _date("first", "ABD", "", [0, 0.6, 1], [0.1, 0.4, 0.9]),
        _date("second", "BCDF", "CDF", [0.2, 0, 1, 0.4], [0.2, 0.1, 0.9, 0.3]),
        _date(
            "third",
            "ABCDEF",
            "ABEF",
            [0.1, 0.2, 0.9, 0.9, 0.4, 0.7],
            [0.15, 0.2, 0.8, 0.8, 0.3, 0.5],
        ),
    ]
    monkeypatch.setattr(comparison, "_REPLICATES", 120)
    result = compare_calibration(folds)
    reports = result["folds"]
    assert isinstance(reports, list)
    log_gains, brier_gains = [], []
    for fold, report in zip(folds, reports, strict=True):
        y = list(fold.labels.values())
        raw, calibrated = [[p.p_purchase for p in rows] for rows in (fold.raw, fold.calibrated)]
        log_gains.append(log_loss(y, raw, labels=[0, 1]) - log_loss(y, calibrated, labels=[0, 1]))
        brier_gains.append(
            brier_score_loss(y, raw, pos_label=1) - brier_score_loss(y, calibrated, pos_label=1)
        )
        assert report["fold_id"] == fold.fold_id and report["reason"] is None
        assert report["log_loss_gain"] == pytest.approx(log_gains[-1], abs=1e-14)
        assert report["brier_gain"] == pytest.approx(brier_gains[-1], abs=1e-14)
    assert result["mean_log_loss_gain"] == pytest.approx(sum(log_gains) / 3)
    assert result["mean_brier_gain"] == pytest.approx(sum(brier_gains) / 3)

    rng = np.random.default_rng(42)
    gains = []
    for _ in range(120):
        sample = ["ABCDEF"[i] for i in rng.integers(6, size=6)]
        by_date = []
        for fold in folds:
            keys = [c for c in sample if c in fold.labels]
            if not keys:
                break
            y = [fold.labels[c] for c in keys]
            losses = []
            for rows in (fold.raw, fold.calibrated):
                probabilities = {p.customer_id: p.p_purchase for p in rows}
                losses.append(log_loss(y, [probabilities[c] for c in keys], labels=[0, 1]))
            by_date.append(losses[0] - losses[1])
        else:
            gains.append(sum(by_date) / 3)
    interval = result["bootstrap"]
    assert isinstance(interval, dict)
    assert interval["customers"] == 6 and interval["defined"] == len(gains) == 119
    assert interval["undefined"] == 1 and interval["undefined_reason"] == "empty_resampled_date"
    assert (interval["lower"], interval["upper"]) == pytest.approx(
        np.quantile(gains, [0.025, 0.975], method="linear"), abs=1e-14
    )
    shuffled = [
        replace(f, labels=dict(reversed(f.labels.items())), raw=f.raw[::-1])
        for f in reversed(folds)
    ]
    assert compare_calibration(shuffled) == result


def test_single_class_dates_are_comparable_and_missing_dates_prevent_selection() -> None:
    folds = [_date(str(i), "AB", "AB", [0.5, 0.5], [0.75, 0.75]) for i in range(3)]
    result = compare_calibration(folds)
    assert result["candidate"] == "B3_calibrated" and result["reference"] == "B3"
    assert result["decision"] == "calibrate_B3"
    interval = result["bootstrap"]
    assert isinstance(interval, dict)
    assert interval["requested"] == interval["defined"] == 2000
    assert interval["minimum_defined"] == 1900 and interval["seed"] == 42
    assert interval["lower"] > 0
    assert compare_calibration(folds[:2])["decision"] == "insufficient_data"
    unavailable = replace(folds[-1], calibrated=[])
    partial = compare_calibration([*folds[:2], unavailable])
    assert partial["decision"] == "insufficient_data"
    assert partial["comparable_dates"] == ["0", "1"]
    reports = partial["folds"]
    assert isinstance(reports, list)
    assert reports[-1]["reason"] == "missing_predictions"
    assert reports[-1]["log_loss_gain"] is reports[-1]["brier_gain"] is None
    empty = compare_calibration([CalibrationDate("empty", {}, [], []), unavailable])
    assert empty["decision"] == "insufficient_data"
    assert empty["mean_log_loss_gain"] is empty["mean_brier_gain"] is None


def test_too_few_draws_contain_all_dates() -> None:
    folds = [_date(c, c, "", [0.8], [0.1]) for c in "ABC"]
    result = compare_calibration(folds)
    assert result["decision"] == "insufficient_data"
    assert result["reason"] == "too_few_defined_replicates"
    interval = result["bootstrap"]
    assert isinstance(interval, dict)
    assert interval["defined"] < 1900 and interval["lower"] is interval["upper"] is None


def test_strict_log_loss_and_non_strict_brier_boundaries() -> None:
    assert comparison._decision(3, 3, 0.01, 0.001, 0.0)[0] == "calibrate_B3"
    assert comparison._decision(3, 3, 0.01, 0.001, -1e-15)[0] == "keep_B3"
    assert comparison._decision(3, 3, 0.01, 0.0, 0.1)[0] == "keep_B3"
    assert comparison._decision(3, 3, 0.0, 0.001, 0.1)[0] == "keep_B3"
    assert comparison._decision(4, 3, 0.01, 0.001, 0.1)[0] == "insufficient_data"


def test_log_loss_improvement_does_not_override_worse_brier_or_zero_lower_bound() -> None:
    # One very confident mistake dominates log loss but fixing it costs more on the other dates.
    folds = [
        _date("first", "A", "", [0.99999], [0.8]),
        _date("second", "A", "", [0.1], [0.7]),
        _date("third", "A", "", [0.1], [0.7]),
    ]
    result = compare_calibration(folds)
    interval = result["bootstrap"]
    assert isinstance(interval, dict) and interval["lower"] > 0
    assert result["decision"] == "keep_B3" and result["reason"] == "brier_score_worsened"

    # With no change for A, draws containing only A must be included as zero improvements.
    tied = [_date(str(i), "AB", "", [0.5, 0.8], [0.5, 0.6]) for i in range(3)]
    result = compare_calibration(tied)
    interval = result["bootstrap"]
    assert isinstance(interval, dict) and interval["lower"] == 0.0
    assert result["decision"] == "keep_B3" and result["reason"] == "lower_bound_not_positive"


def test_invalid_fold_and_customer_keys_or_labels_fail_closed() -> None:
    fold = _date("one", "AB", "B", [0.1, 0.2], [0.2, 0.4])
    with pytest.raises(ValueError, match="Duplicate"):
        compare_calibration([fold, fold])
    for invalid in (
        replace(fold, raw=fold.raw[:1], calibrated=[]),
        replace(fold, calibrated=[fold.calibrated[0]] * 2),
        replace(fold, labels={"A": 0, "C": 1}),
        replace(fold, labels={"A": 2, "B": 1}),
    ):
        with pytest.raises(ValueError):
            compare_calibration([invalid])


@pytest.mark.parametrize("p", [None, np.nan, np.inf, -0.01, 1.01])
def test_invalid_probabilities_are_rejected_before_clipping(p: float | None) -> None:
    fold = _date("one", "A", "", [0.4], [0.25])
    with pytest.raises(ValueError):
        compare_calibration([replace(fold, calibrated=[Prediction("A", 0.4, p)])])
