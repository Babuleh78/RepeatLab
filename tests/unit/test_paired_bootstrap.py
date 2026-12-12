import math
from collections.abc import Sequence

import numpy as np
import pytest
from sklearn.metrics import average_precision_score  # type: ignore[import-untyped]

from repeatlab import _paired_bootstrap as bootstrap
from repeatlab._paired_bootstrap import PairedDate, compare_ap
from repeatlab.baselines import Prediction


def _predictions(customers: str, scores: Sequence[float]) -> list[Prediction]:
    return [Prediction(c, s, s) for c, s in zip(customers, scores, strict=True)]


def _date(
    fold_id: str, customers: str, positives: str, b2: Sequence[float], b3: Sequence[float]
) -> PairedDate:
    return PairedDate(
        fold_id,
        {c: int(c in positives) for c in customers},
        _predictions(customers, b2),
        _predictions(customers, b3),
    )


def test_paired_draws_match_explicit_replication_with_sklearn(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # Unequal date sizes, different memberships, opposite outcomes for B on two dates, and ties.
    folds = [
        _date("first", "ABCDE", "ABD", [0.2, 0.2, 0.7, 0.1, 0.8], [0.9, 0.6, 0.3, 0.7, 0.7]),
        _date("second", "BCDF", "CDF", [0.1, 0.9, 0.5, 0.1], [0.8, 0.4, 0.4, 0.5]),
        _date("third", "ACEF", "AEF", [0.6, 0.6, 0.2, 0.5], [0.9, 0.3, 0.3, 0.3]),
    ]
    monkeypatch.setattr(bootstrap, "_REPLICATES", 120)
    customers = sorted(set().union(*(fold.labels.keys() for fold in folds)))
    rng = np.random.default_rng(42)
    deltas = []
    for _ in range(120):
        sample = [customers[i] for i in rng.integers(len(customers), size=len(customers))]
        differences = []
        for fold in folds:
            keys = [c for c in sample if c in fold.labels]
            y = [fold.labels[c] for c in keys]
            if not any(y):
                break
            scores = [{p.customer_id: p.score for p in rows} for rows in (fold.b2, fold.b3)]
            reference, candidate = [
                average_precision_score(y, [s[c] for c in keys]) for s in scores
            ]
            differences.append(candidate - reference)
        else:
            deltas.append(sum(differences) / len(folds))
    result = compare_ap(folds)
    interval = result["bootstrap"]
    assert isinstance(interval, dict)
    assert interval["defined"] == len(deltas)
    assert interval["customers"] == len(customers)
    assert 114 <= len(deltas) < 120
    assert (interval["lower"], interval["upper"]) == pytest.approx(
        np.quantile(deltas, [0.025, 0.975], method="linear")
    )
    shuffled = [
        PairedDate(f.fold_id, dict(reversed(f.labels.items())), f.b2[::-1], f.b3[::-1])
        for f in reversed(folds)
    ]
    assert compare_ap(shuffled) == result


def test_candidate_requires_three_dates_and_a_reliable_interval() -> None:
    positives = "ABCDEF"
    customers = positives + "GHIJKL"
    good = [float(c in positives) for c in customers]
    poor = [1.0 - x for x in good]
    folds = [_date(str(i), customers, positives, poor, good) for i in range(3)]
    result = compare_ap(folds)
    assert result["decision"] == "B3_candidate"
    assert result["mean_delta_ap"] == pytest.approx(0.5)
    interval = result["bootstrap"]
    assert isinstance(interval, dict)
    assert interval["requested"] == 2000 and interval["minimum_defined"] == 1900
    assert interval["lower"] > 0
    assert compare_ap(folds[:2])["decision"] == "insufficient_data"
    sparse = [_date(str(i), "AB", "A", [0.8, 0.2], [0.1, 0.9]) for i in range(3)]
    sparse_result = compare_ap(sparse)
    assert sparse_result["decision"] == "insufficient_data"
    interval = sparse_result["bootstrap"]
    assert isinstance(interval, dict)
    assert interval["defined"] < 1900 and interval["lower"] is interval["upper"] is None


def test_all_positive_dates_and_unavailable_or_undefined_comparisons() -> None:
    tied = [_date(str(i), "AB", "AB", [1, 0], [1, 1]) for i in range(3)]
    result = compare_ap(tied)
    assert result["mean_delta_ap"] == 0.0
    assert result["decision"] == "keep_B2"
    unavailable = PairedDate("1", {"A": 1}, [], [])
    no_positives = _date("2", "A", "", [0.5], [1])
    empty = compare_ap([unavailable, no_positives])
    assert empty["decision"] == "insufficient_data" and empty["mean_delta_ap"] is None
    with pytest.raises(ValueError):
        compare_ap([PairedDate("bad", tied[0].labels, tied[0].b2, tied[0].b3[:1])])


def test_selection_boundaries() -> None:
    assert bootstrap._decision(3, 3, math.nextafter(0.005, 0), 0.0001)[0] == "B3_candidate"
    assert bootstrap._decision(3, 3, 0.00499, 0.0001)[0] == "keep_B2"
    assert bootstrap._decision(3, 3, 0.01, 0.0)[0] == "keep_B2"
    assert bootstrap._decision(3, 3, 0.01, -0.01)[0] == "keep_B2"
    assert bootstrap._decision(4, 3, 0.01, 0.001)[0] == "insufficient_data"
