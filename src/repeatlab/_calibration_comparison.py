"""Compare frozen B3 probabilities before and after calibration on the same customers."""

from collections.abc import Collection, Sequence
from dataclasses import dataclass
from math import ceil, fsum

import numpy as np
from numpy.typing import NDArray
from sklearn.metrics import brier_score_loss, log_loss  # type: ignore[import-untyped]

from repeatlab.baselines import Prediction

_REPLICATES = 2000
_SEED = 42
_REQUIRED_DATES = 3


@dataclass(frozen=True)
class CalibrationDate:
    fold_id: str
    labels: dict[str, int]
    raw: Sequence[Prediction]
    calibrated: Sequence[Prediction]


@dataclass(frozen=True)
class _Pair:
    customers: NDArray[np.intp]
    row_log_gains: NDArray[np.float64]
    log_gain: float
    brier_gain: float


def _probabilities(rows: Sequence[Prediction], customers: list[str]) -> NDArray[np.float64] | None:
    if not rows:
        return None
    by_id = {row.customer_id: row.p_purchase for row in rows}
    if len(rows) != len(customers) or by_id.keys() != set(customers):
        raise ValueError("Inconsistent calibration comparison keys")
    values = np.array([by_id[c] for c in customers], dtype=np.float64)
    if not np.all((values >= 0) & (values <= 1)):
        raise ValueError("Invalid calibration probability")
    return values


def _log_losses(y: NDArray[np.int8], probabilities: NDArray[np.float64]) -> NDArray[np.float64]:
    # Match sklearn's clipping of the observed class probability, including exact 0 and 1.
    observed = np.where(y, probabilities, 1 - probabilities)
    eps = np.finfo(np.float64).eps
    return -np.log(np.clip(observed, eps, 1 - eps))


def _prepare(fold: CalibrationDate, indexes: dict[str, int]) -> _Pair | None:
    keys = sorted(fold.labels)
    if any(label not in (0, 1) for label in fold.labels.values()):
        raise ValueError("Invalid calibration comparison label")
    raw = _probabilities(fold.raw, keys)
    calibrated = _probabilities(fold.calibrated, keys)
    if raw is None or calibrated is None:
        return None
    y = np.array([fold.labels[c] for c in keys], dtype=np.int8)
    return _Pair(
        np.array([indexes[c] for c in keys], dtype=np.intp),
        _log_losses(y, raw) - _log_losses(y, calibrated),
        float(log_loss(y, raw, labels=[0, 1]) - log_loss(y, calibrated, labels=[0, 1])),
        float(brier_score_loss(y, raw, pos_label=1) - brier_score_loss(y, calibrated, pos_label=1)),
    )


def _replicates(pairs: Collection[_Pair], n: int) -> list[float]:
    if not pairs:
        return []
    rng = np.random.default_rng(_SEED)
    gains = []
    for _ in range(_REPLICATES):
        # A buyer's multiplicity applies to both predictions and every date they occur on.
        weights = np.bincount(rng.integers(n, size=n), minlength=n)
        by_date = []
        for pair in pairs:
            counts = weights[pair.customers]
            size = counts.sum()
            if not size:
                break
            by_date.append(float(np.sum(counts * pair.row_log_gains) / size))
        else:
            gains.append(fsum(by_date) / len(pairs))
    return gains


def _decision(
    total_dates: int,
    comparable_dates: int,
    log_gain: float | None,
    lower: float | None,
    brier_gain: float | None,
) -> tuple[str, str]:
    if (
        total_dates != _REQUIRED_DATES
        or comparable_dates != total_dates
        or log_gain is None
        or brier_gain is None
    ):
        return "insufficient_data", "requires_three_comparable_dates"
    if lower is None:
        return "insufficient_data", "too_few_defined_replicates"
    if log_gain <= 0:
        return "keep_B3", "log_loss_gain_not_positive"
    if lower <= 0:
        return "keep_B3", "lower_bound_not_positive"
    if brier_gain < 0:
        return "keep_B3", "brier_score_worsened"
    return "calibrate_B3", "criteria_met"


def compare_calibration(dates: Sequence[CalibrationDate]) -> dict[str, object]:
    """Give each comparable date equal weight. Positive gains favor calibration."""
    if len({fold.fold_id for fold in dates}) != len(dates):
        raise ValueError("Duplicate comparison date")
    customers = sorted({c for fold in dates if fold.raw and fold.calibrated for c in fold.labels})
    indexes = {customer: i for i, customer in enumerate(customers)}
    pairs = {}
    reports = []
    for fold in sorted(dates, key=lambda fold: fold.fold_id):
        pair = _prepare(fold, indexes)
        if pair is None:
            reason = "missing_predictions" if fold.labels else "empty_validation"
        else:
            reason = None
            pairs[fold.fold_id] = pair
        reports.append(
            {
                "fold_id": fold.fold_id,
                "log_loss_gain": pair.log_gain if pair else None,
                "brier_gain": pair.brier_gain if pair else None,
                "reason": reason,
            }
        )

    mean_log = fsum(p.log_gain for p in pairs.values()) / len(pairs) if pairs else None
    mean_brier = fsum(p.brier_gain for p in pairs.values()) / len(pairs) if pairs else None
    replicates = _replicates(pairs.values(), len(customers))
    minimum_defined = ceil(0.95 * _REPLICATES)
    lower = upper = None
    if len(replicates) >= minimum_defined:
        low, high = np.quantile(replicates, [0.025, 0.975], method="linear")
        lower, upper = float(low), float(high)
    decision, reason = _decision(len(dates), len(pairs), mean_log, lower, mean_brier)
    undefined_reason = None
    if not pairs:
        undefined_reason = "no_comparable_dates"
    elif len(replicates) < _REPLICATES:
        undefined_reason = "empty_resampled_date"
    return {
        "candidate": "B3_calibrated",
        "reference": "B3",
        "folds": reports,
        "mean_log_loss_gain": mean_log,
        "mean_brier_gain": mean_brier,
        "comparable_dates": list(pairs),
        "total_dates": len(dates),
        "required_dates": _REQUIRED_DATES,
        "decision": decision,
        "reason": reason,
        "bootstrap": {
            "metric": "mean_log_loss_gain",
            "unit": "customer",
            "method": "paired_percentile",
            "seed": _SEED,
            "confidence_level": 0.95,
            "requested": _REPLICATES,
            "defined": len(replicates),
            "minimum_defined": minimum_defined,
            "undefined": _REPLICATES - len(replicates),
            "undefined_reason": undefined_reason,
            "customers": len(customers),
            "lower": lower,
            "upper": upper,
        },
    }
