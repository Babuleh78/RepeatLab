"""Reconcile saved evaluations with development validation rows without fitting models."""

import json
from dataclasses import asdict, dataclass
from datetime import timedelta
from itertools import pairwise
from math import isclose, isfinite
from pathlib import Path
from typing import Any

from repeatlab._artifacts import open_artifact
from repeatlab._development import Fold, _invalid_number, _stamp, _time
from repeatlab.baselines import FoldReport, Prediction, _evaluate, _macro
from repeatlab.cleaning import _identifier, _integer, _object, _pairs, _require, _text
from repeatlab.purchase_models import _reliability_bins, _training_reason

type _Predictions = dict[str, dict[str, dict[str, Prediction]]]
_FIELDS = {
    "customer_id",
    "snapshot_time",
    "training_cutoff",
    "horizon_days",
    "model_version",
    "score",
    "p_purchase",
}


@dataclass(frozen=True)
class _Evaluation:
    predictions: _Predictions
    reports: list[FoldReport]
    metrics: dict[str, Any]


def _finite(value: str) -> float:
    number = float(value)
    _require(isfinite(number), "nonfinite number")
    return number


def _parse(payload: bytes) -> dict[str, Any]:
    node = json.loads(
        payload.decode("utf-8"),
        object_pairs_hook=_pairs,
        parse_constant=_invalid_number,
        parse_float=_finite,
    )
    if not isinstance(node, dict):
        raise ValueError("expected JSON object")
    return node


def _document(path: Path) -> dict[str, Any]:
    with open_artifact(path) as stream:
        return _parse(stream.read())


def _matches(actual: Any, expected: Any) -> bool:
    """Allow roundoff in recomputed metrics while keeping counts and types exact."""
    if type(actual) is not type(expected):
        return False
    if isinstance(expected, dict):
        return actual.keys() == expected.keys() and all(
            _matches(actual[key], value) for key, value in expected.items()
        )
    if isinstance(expected, list):
        return len(actual) == len(expected) and all(
            _matches(a, b) for a, b in zip(actual, expected, strict=True)
        )
    if isinstance(expected, float):
        return isclose(actual, expected, rel_tol=1e-12, abs_tol=1e-12)
    return bool(actual == expected)


def _calibration_reason(
    record: dict[str, Any], cutoff: str, fold: Fold, counts: tuple[int, int] | None
) -> str | None:
    end = _time(cutoff) + timedelta(days=30)
    rows, positives = _integer(record["rows"]), _integer(record["positives"])
    _require(
        record["snapshot_time"] == cutoff
        and record["label_end"] == _stamp(end)
        and end <= _time(fold.cutoff)
        and _integer(record["train_rows"]) == fold.train_rows
        and positives <= rows
        and counts == (rows, positives),
        "invalid calibration cohort",
    )
    reason = _training_reason(fold)
    if reason is None:
        if not rows:
            reason = "empty_calibration"
        elif positives in (0, rows):
            reason = "one_class_calibration"
        elif record["reason"] in ("constant_calibration_score", "nonpositive_slope"):
            reason = _text(record["reason"])
    slope, intercept = record["slope"], record["intercept"]
    _require(record["reason"] == reason, "invalid calibration reason")
    if reason is None:
        _require(
            record["status"] == "ok"
            and type(slope) is float
            and slope > 0
            and type(intercept) is float,
            "invalid sigmoid",
        )
    else:
        _require(
            record["status"] == "unavailable" and slope is None and intercept is None,
            "invalid unavailable calibration",
        )
    return reason


def _prediction(row: dict[str, Any], model: str, fold: Fold) -> Prediction:
    customer = _identifier(row["customer_id"])
    score, probability = row["score"], row["p_purchase"]
    _require(customer in fold.validation_labels, "not a validation customer")
    if model == "B1":
        _require(
            type(score) is int
            and score == -fold.validation_features[customer]
            and probability is None,
            "invalid recency score",
        )
    else:
        _require(
            type(score) is float
            and 0 <= score <= 1
            and type(probability) is float
            and 0 <= probability <= 1
            and (model == "B3_calibrated" or probability == score),
            "invalid purchase probability",
        )
        if model == "B0":
            _require(
                fold.train_rows > 0 and score == fold.train_positives / fold.train_rows,
                "invalid training prevalence",
            )
    return Prediction(customer, score, probability)


def _verify_fold(
    fold: Fold,
    models: dict[str, dict[str, Prediction]],
    calibration_reason: str | None,
    saved: dict[str, Any],
) -> FoldReport:
    labels = fold.validation_labels
    reports = {}
    bins = {}
    for model, rows in models.items():
        reason = _training_reason(fold)
        if model == "B1" or (model == "B0" and fold.train_rows):
            reason = None
        elif model == "B3_calibrated":
            reason = calibration_reason
        _require(
            not rows if reason else rows.keys() == labels.keys(),
            "predictions do not match validation keys",
        )
        if model == "B3_calibrated":
            _require(
                all(p.score == models["B3"][key].score for key, p in rows.items()),
                "inconsistent frozen ranking",
            )
        # Match the original evaluation order even for shuffled JSONL.
        models[model] = dict(sorted(rows.items()))
        predictions = list(models[model].values())
        reports[model] = _evaluate(model, predictions, labels, reason)
        if model not in ("B0", "B1"):
            bins[model] = [asdict(b) for b in _reliability_bins(predictions, labels)]
    positives = sum(labels.values())
    report = FoldReport(
        fold.cutoff,
        fold.train_rows,
        fold.train_positives,
        len(labels),
        positives,
        positives / len(labels) if labels else None,
        reports,
    )
    expected = asdict(report)
    for name, groups in bins.items():
        expected["models"][name]["reliability_bins"] = groups
    _require(_matches(saved, expected), "inconsistent fold metrics")
    return report


def _read_reports(
    directory: Path,
    folds: tuple[Fold, ...],
    calibrated: bool,
    calibration_counts: tuple[int, int] | None,
) -> _Evaluation:
    manifest = _document(directory / "manifest.json")
    metrics = _document(directory / "metrics.json")
    kind = "calibration" if calibrated else "boosting"
    models = ("B3", "B3_calibrated") if calibrated else ("B0", "B1", "B2", "B3")
    _require(
        manifest["schema"] == f"repeatlab-purchase-{kind}"
        and manifest["status"] == "completed"
        and manifest["models"] == list(models)
        and _integer(manifest["horizon_days"]) == 30
        and metrics["schema"] == f"repeatlab-{kind}-metrics"
        and _integer(metrics["schema_version"]) == _integer(manifest["schema_version"]) == 1
        and type(metrics["folds"]) is list,
        "invalid evaluation contract",
    )
    cutoff = reason = None
    if calibrated:
        cutoff = _text(manifest["calibration_time"])
        reason = _calibration_reason(metrics["calibration"], cutoff, folds[0], calibration_counts)
    by_date = {fold.cutoff: fold for fold in folds}
    result: _Predictions = {fold.cutoff: {m: {} for m in models} for fold in folds}
    with open_artifact(directory / "predictions.jsonl") as stream:
        for line in stream:
            row = _object(_parse(line), _FIELDS)
            date, model = _text(row["snapshot_time"]), _text(row["model_version"])
            customers = result[date][model]
            _require(
                _integer(row["horizon_days"]) == 30 and row["training_cutoff"] == (cutoff or date),
                "invalid prediction window",
            )
            prediction = _prediction(row, model, by_date[date])
            _require(prediction.customer_id not in customers, "duplicate prediction")
            customers[prediction.customer_id] = prediction
    reports = [
        _verify_fold(fold, result[fold.cutoff], reason, saved)
        for fold, saved in zip(folds, metrics["folds"], strict=True)
    ]
    _require(_matches(metrics["macro"], _macro(reports, models)), "inconsistent macro metrics")
    if calibrated:
        # A single increasing sigmoid applies across dates. Sort equal raw scores by
        # probability because different margins can round to the same raw score.
        pairs = sorted(
            (p.score, p.p_purchase)
            for group in result.values()
            for p in group["B3_calibrated"].values()
            if p.p_purchase is not None
        )
        _require(
            all(low[1] <= high[1] for low, high in pairwise(pairs)),
            "inconsistent sigmoid ordering",
        )
    return _Evaluation(result, reports, metrics)


def read_evaluation(
    directory: Path,
    folds: tuple[Fold, ...],
    *,
    calibrated: bool,
    calibration_counts: tuple[int, int] | None = None,
) -> _Predictions:
    """Read verified artifacts using the matching expanding or frozen training counts."""
    try:
        return _read_reports(directory, folds, calibrated, calibration_counts).predictions
    except (ValueError, KeyError, TypeError, IndexError, OSError, OverflowError, RecursionError):
        raise ValueError("Invalid saved purchase evaluation") from None
