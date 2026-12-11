"""Paired customer-cluster percentile interval for the equal-date AP difference."""

from collections.abc import Sequence
from dataclasses import dataclass
from math import ceil, fsum, isclose

import numpy as np
from numpy.typing import NDArray

from repeatlab.baselines import Prediction

_REPLICATES = 2000
_SEED = 42
_GAIN = 0.005
_REQUIRED_DATES = 3


@dataclass(frozen=True)
class PairedDate:
    fold_id: str
    labels: dict[str, int]
    b2: Sequence[Prediction]
    b3: Sequence[Prediction]


@dataclass(frozen=True)
class _Ranking:
    customers: NDArray[np.intp]
    labels: NDArray[np.int8]
    group_starts: NDArray[np.intp]

    @classmethod
    def prepare(
        cls, predictions: Sequence[Prediction], labels: dict[str, int], indexes: dict[str, int]
    ) -> "_Ranking":
        rows = sorted(predictions, key=lambda row: row.score, reverse=True)
        scores = np.array([row.score for row in rows], dtype=np.float64)
        if not np.isfinite(scores).all():
            raise ValueError("Invalid paired model score")
        # Each distinct score contributes one precision value, even when a tie spans many buyers.
        return cls(
            np.array([indexes[row.customer_id] for row in rows], dtype=np.intp),
            np.array([labels[row.customer_id] for row in rows], dtype=np.int8),
            np.r_[0, np.flatnonzero(scores[1:] != scores[:-1]) + 1],
        )

    def ap(self, weights: NDArray[np.intp], positives: int) -> float:
        counts = weights[self.customers]
        selected = np.add.reduceat(counts, self.group_starts).cumsum()
        hits = np.add.reduceat(counts * self.labels, self.group_starts)
        # Only positive recall increments contribute. This also skips absent score groups.
        active = hits > 0
        precision = hits.cumsum()[active] / selected[active]
        return float(np.sum(hits[active] * precision) / positives)


@dataclass(frozen=True)
class _Pair:
    b2: _Ranking
    b3: _Ranking
    positive_customers: NDArray[np.intp]

    def difference(self, weights: NDArray[np.intp]) -> float | None:
        positives = int(weights[self.positive_customers].sum())
        if not positives:
            return None
        return self.b3.ap(weights, positives) - self.b2.ap(weights, positives)


def _comparable(fold: PairedDate) -> bool:
    for rows in (fold.b2, fold.b3):
        if rows and (
            len(rows) != len(fold.labels) or {p.customer_id for p in rows} != fold.labels.keys()
        ):
            raise ValueError("Inconsistent paired model keys")
    return bool(fold.b2 and fold.b3 and any(fold.labels.values()))


def _mean_delta(pairs: Sequence[_Pair], weights: NDArray[np.intp]) -> float | None:
    differences = []
    for pair in pairs:
        difference = pair.difference(weights)
        if difference is None:
            return None
        differences.append(difference)
    return fsum(differences) / len(pairs) if pairs else None


def _decision(
    total_dates: int, comparable_dates: int, mean: float | None, lower: float | None
) -> tuple[str, str]:
    if total_dates != _REQUIRED_DATES or comparable_dates != total_dates or mean is None:
        return "insufficient_data", "requires_three_comparable_dates"
    if lower is None:
        return "insufficient_data", "too_few_defined_replicates"
    # AP differences subtract two float64 values in [0, 1]; tolerate their rounding at equality.
    if mean < _GAIN and not isclose(mean, _GAIN, abs_tol=1e-15, rel_tol=0.0):
        return "keep_B2", "gain_below_minimum"
    if lower <= 0:
        return "keep_B2", "lower_bound_not_positive"
    return "B3_candidate", "criteria_met"


def compare_ap(dates: Sequence[PairedDate]) -> dict[str, object]:
    """Keep the original comparable dates fixed in every draw and resample whole customers."""
    if len({fold.fold_id for fold in dates}) != len(dates):
        raise ValueError("Duplicate comparison date")
    folds = sorted((fold for fold in dates if _comparable(fold)), key=lambda fold: fold.fold_id)
    customers = sorted({customer for fold in folds for customer in fold.labels})
    indexes = {customer: i for i, customer in enumerate(customers)}
    pairs = [
        _Pair(
            _Ranking.prepare(fold.b2, fold.labels, indexes),
            _Ranking.prepare(fold.b3, fold.labels, indexes),
            np.array([indexes[c] for c, label in fold.labels.items() if label], dtype=np.intp),
        )
        for fold in folds
    ]
    n = len(customers)
    observed = _mean_delta(pairs, np.ones(n, dtype=np.intp))
    replicates = []
    if pairs:
        rng = np.random.default_rng(_SEED)
        for _ in range(_REPLICATES):
            weights = np.bincount(rng.integers(n, size=n), minlength=n)
            delta = _mean_delta(pairs, weights)
            if delta is not None:
                replicates.append(delta)
    minimum_defined = ceil(0.95 * _REPLICATES)
    lower = upper = None
    if len(replicates) >= minimum_defined:
        low, high = np.quantile(replicates, [0.025, 0.975], method="linear")
        lower, upper = float(low), float(high)
    decision, reason = _decision(len(dates), len(folds), observed, lower)
    undefined_reason = None
    if not pairs:
        undefined_reason = "no_comparable_dates"
    elif len(replicates) < _REPLICATES:
        undefined_reason = "no_positive_weight_on_a_date"
    return {
        "candidate": "B3",
        "reference": "B2",
        "mean_delta_ap": observed,
        "comparable_dates": [fold.fold_id for fold in folds],
        "total_dates": len(dates),
        "required_dates": _REQUIRED_DATES,
        "minimum_mean_delta_ap": _GAIN,
        "decision": decision,
        "reason": reason,
        "bootstrap": {
            "unit": "customer",
            "method": "paired_percentile",
            "seed": _SEED,
            "confidence_level": 0.95,
            "requested": _REPLICATES,
            "defined": len(replicates),
            "minimum_defined": minimum_defined,
            "undefined": _REPLICATES - len(replicates),
            "undefined_reason": undefined_reason,
            "customers": n,
            "lower": lower,
            "upper": upper,
        },
    }
