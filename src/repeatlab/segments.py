"""Measure saved purchase forecasts in customer segments fixed before evaluation."""

import sys
from collections.abc import Sequence
from dataclasses import asdict, dataclass, replace
from decimal import Decimal
from math import fsum
from pathlib import Path
from typing import Any

from repeatlab._development import FEATURE_NAMES, Fold, _document, _rows, read_development_dataset
from repeatlab._segment_inputs import read_evaluation
from repeatlab.baselines import (
    METRICS,
    QUOTAS,
    Metric,
    ModelReport,
    Prediction,
    _evaluate,
    _json_line,
    _mean,
)
from repeatlab.orders import _ArgumentParser, _CreatedFiles, _file_sha256

_MIN_ROWS = 100
_MIN_CLASS = 10
_DIMENSIONS = {
    "orders": ("one", "multiple", "unknown"),
    "activity": ("recent_only", "earlier", "unknown"),
    "spend": ("regular", "large", "unknown"),
}
type _Forecasts = dict[str, dict[str, Prediction]]


@dataclass(frozen=True, slots=True)
class _Activity:
    orders: int | None
    recent_orders: int | None
    amount: Decimal | None


def _activity(
    source: Path, folds: tuple[Fold, ...], reference: str
) -> tuple[dict[str, dict[str, _Activity]], int, Decimal | None]:
    calendar = _document(source / "manifest.json")["calendar"]
    if reference not in calendar["snapshot_times"] or reference >= folds[0].cutoff:
        raise ValueError("Reference snapshot must precede evaluation")
    labels = {fold.cutoff: fold.validation_labels for fold in folds}
    activity: dict[str, dict[str, _Activity]] = {time: {} for time in labels}
    amounts: list[Decimal] = []
    # Read the validated decimal strings directly. Model vectors have already lost precision.
    for row in _rows(source / "features.jsonl", {"customer_id", "snapshot_time", *FEATURE_NAMES}):
        time, customer = row["snapshot_time"], row["customer_id"]
        amount = row["sales_amount_180d"]
        if time == reference and amount is not None:
            amounts.append(Decimal(amount))
        if time in labels and customer in labels[time]:
            activity[time][customer] = _Activity(
                row["order_count_180d"],
                row["order_count_90d"],
                Decimal(amount) if amount is not None else None,
            )
    amounts.sort()
    # Nearest rank is one-based. Equal values on the boundary remain in the same segment.
    rank = (9 * len(amounts) + 9) // 10
    return activity, len(amounts), amounts[rank - 1] if amounts else None


def _partition(
    labels: dict[str, int], activity: dict[str, _Activity], threshold: Decimal | None
) -> dict[tuple[str, str], dict[str, int]]:
    groups: dict[tuple[str, str], dict[str, int]] = {
        (dimension, name): {} for dimension, names in _DIMENSIONS.items() for name in names
    }
    for customer, outcome in labels.items():
        row = activity[customer]
        orders = history = spend = "unknown"
        if row.orders is not None:
            orders = "one" if row.orders == 1 else "multiple"
            history = "recent_only" if row.orders == row.recent_orders else "earlier"
        if threshold is not None and row.amount is not None:
            spend = "large" if row.amount >= threshold else "regular"
        groups["orders", orders][customer] = outcome
        groups["activity", history][customer] = outcome
        groups["spend", spend][customer] = outcome
    return groups


def _small_group(rows: int, positives: int) -> str | None:
    if rows < _MIN_ROWS:
        return "too_few_rows"
    if positives < _MIN_CLASS:
        return "too_few_positives"
    if rows - positives < _MIN_CLASS:
        return "too_few_negatives"
    return None


@dataclass(frozen=True)
class _Measurement:
    report: ModelReport
    mean_probability: float | None

    def document(self) -> dict[str, Any]:
        return {**asdict(self.report), "mean_probability": self.mean_probability}


def _measure(labels: dict[str, int], forecasts: _Forecasts) -> dict[str, _Measurement]:
    measurements = {}
    for name, scores in forecasts.items():
        predictions = [scores[key] for key in labels] if scores else []
        report = _evaluate(name, predictions, labels, None if scores else "model_unavailable")
        probabilities = [p.p_purchase for p in predictions if p.p_purchase is not None]
        average = fsum(probabilities) / len(probabilities) if probabilities else None
        measurements[name] = _Measurement(report, average)
    return measurements


def _model_macro(measurements: list[_Measurement], total: int) -> dict[str, object]:
    return {
        "metrics": {
            key: _mean((m.report.metrics[key] for m in measurements), total) for key in METRICS
        },
        "top": [
            {
                "percent": percent,
                "precision": _mean((m.report.top[i].precision for m in measurements), total),
                "recall": _mean((m.report.top[i].recall for m in measurements), total),
            }
            for i, percent in enumerate(QUOTAS)
        ],
        "mean_probability": _mean((Metric(m.mean_probability) for m in measurements), total),
    }


def _frozen_counts(
    source: Path, calibration: Path, folds: tuple[Fold, ...]
) -> tuple[tuple[Fold, ...], tuple[int, int]]:
    cutoff = _document(calibration / "manifest.json")["calibration_time"]
    snapshots = _document(source / "audit.json")["snapshots"]
    return _frozen_folds(snapshots, cutoff, folds)


def _frozen_folds(
    snapshots: Sequence[dict[str, Any]], cutoff: str, folds: tuple[Fold, ...]
) -> tuple[tuple[Fold, ...], tuple[int, int]]:
    """Use only the labels available when the frozen model was fitted."""
    cohort = next((snap for snap in snapshots if snap["snapshot_time"] == cutoff), None)
    if cohort is None or cohort["label_end"] > folds[0].cutoff:
        raise ValueError("Missing or immature calibration snapshot")
    training = [snap for snap in snapshots if snap["label_end"] <= cutoff]
    rows = sum(snap["complete_labels"] for snap in training)
    positives = sum(snap["positive_labels"] for snap in training)
    fixed = tuple(replace(f, train_rows=rows, train_positives=positives) for f in folds)
    return fixed, (cohort["complete_labels"], cohort["positive_labels"])


def _metrics(source: Path, boosting: Path, calibration: Path, reference: str) -> dict[str, object]:
    folds = read_development_dataset(source).folds
    fixed, counts = _frozen_counts(source, calibration, folds)
    panels = {
        "boosting": read_evaluation(boosting, folds, calibrated=False),
        "calibration": read_evaluation(
            calibration, fixed, calibrated=True, calibration_counts=counts
        ),
    }
    return _segment_metrics(source, folds, reference, panels)


def _segment_metrics(
    source: Path,
    folds: tuple[Fold, ...],
    reference: str,
    panels: dict[str, dict[str, _Forecasts]],
) -> dict[str, object]:
    activity, count, threshold = _activity(source, folds, reference)
    by_date: list[dict[str, Any]] = []
    for fold in folds:
        labels = fold.validation_labels
        by_date.append(
            {
                "fold_id": fold.cutoff,
                "validation_rows": len(labels),
                "validation_positives": sum(labels.values()),
                "groups": [],
            }
        )
    partitions = [
        _partition(fold.validation_labels, activity[fold.cutoff], threshold) for fold in folds
    ]
    macro = []
    for dimension, segment in partitions[0]:
        key = {"dimension": dimension, "segment": segment}
        prevalence = []
        series: dict[str, dict[str, list[_Measurement]]] = {
            family: {name: [] for name in panel[folds[0].cutoff]}
            for family, panel in panels.items()
        }
        for date, partition in zip(by_date, partitions, strict=True):
            labels = partition[dimension, segment]
            size, positives = len(labels), sum(labels.values())
            reason = _small_group(size, positives)
            if segment == "unknown" and size:
                reason = (
                    "missing_reference"
                    if dimension == "spend" and not count
                    else "incomplete_window"
                )
            group: dict[str, Any] = {
                **key,
                "rows": size,
                "positives": positives,
                "status": "insufficient_data" if reason else "ok",
                "reason": reason,
                "boosting": {},
                "calibration": {},
            }
            if reason is None:
                prevalence.append(Metric(positives / size))
                for family, panel in panels.items():
                    for name, result in _measure(labels, panel[date["fold_id"]]).items():
                        group[family][name] = result.document()
                        series[family][name].append(result)
            date["groups"].append(group)
        macro.append(
            {
                **key,
                "prevalence": _mean(prevalence, len(folds)),
                **{
                    family: {
                        name: _model_macro(values, len(folds)) for name, values in models.items()
                    }
                    for family, models in series.items()
                },
            }
        )
    return {
        "schema": "repeatlab-segment-metrics",
        "schema_version": 1,
        "reference_time": reference,
        "reference_rows": count,
        "large_threshold": format(threshold, "f") if threshold is not None else None,
        "minimum_rows": _MIN_ROWS,
        "minimum_class": _MIN_CLASS,
        "folds": by_date,
        "macro": macro,
    }


def _write(source: Path, boosting: Path, calibration: Path, reference: str, output: Path) -> None:
    inputs = {"input": source, "boosting": boosting, "calibration": calibration}
    if any(output.resolve().is_relative_to(path.resolve()) for path in inputs.values()):
        raise ValueError("Output overlaps an input")
    hashes = {
        f"{name}_manifest_sha256": _file_sha256(path / "manifest.json")
        for name, path in inputs.items()
    }
    metrics = _metrics(source, boosting, calibration, reference)
    created = _CreatedFiles()
    try:
        with created.create(output / "segments.json") as stream:
            stream.write(_json_line(metrics))
        for name, path in inputs.items():
            if hashes[f"{name}_manifest_sha256"] != _file_sha256(path / "manifest.json"):
                raise ValueError("Input manifest changed")
        created.write_json(
            output / "receipt.json",
            {
                "protocol_version": 1,
                **hashes,
                "artifacts": {"segments.json": _file_sha256(output / "segments.json")},
            },
        )
    except BaseException:
        created.discard()
        raise


def main(arguments: list[str] | None = None) -> int:
    parser = _ArgumentParser(description=__doc__, allow_abbrev=False)
    for name in ("input", "boosting", "calibration", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--reference-time", required=True)
    options = parser.parse_args(arguments)
    try:
        _write(
            options.input,
            options.boosting,
            options.calibration,
            options.reference_time,
            options.output,
        )
    except (Exception, KeyboardInterrupt):
        print("Segment input validation or evaluation failed", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
