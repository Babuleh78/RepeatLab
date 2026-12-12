"""Reproduce the evidence behind the experiment journal from saved predictions."""

from importlib.metadata import version
from math import exp, log, log1p, ulp
from pathlib import Path
from typing import Any

from repeatlab._calibration_comparison import CalibrationDate, compare_calibration
from repeatlab._development import Fold, read_development_dataset
from repeatlab._paired_bootstrap import PairedDate, compare_ap
from repeatlab._segment_inputs import _document, _Evaluation, _matches, _read_reports
from repeatlab.baselines import MODELS, _json_line
from repeatlab.boosting import _boosting_config
from repeatlab.calibration import _sigmoid_config
from repeatlab.cleaning import _object, _require, _text
from repeatlab.purchase_models import _logistic_config, _paired_ap
from repeatlab.segments import _frozen_counts, _segment_metrics

_COMMON = {
    "schema",
    "schema_version",
    "sklearn_version",
    "model_config",
    "folds",
    "macro",
    "comparison",
}


def _check_config(metrics: dict[str, Any], expected: dict[str, object]) -> None:
    # Canonical JSON also normalizes the in-memory feature and window tuples to arrays.
    _require(
        metrics["sklearn_version"] == version("scikit-learn")
        and _json_line(metrics["model_config"]) == _json_line(expected),
        "Incompatible model settings",
    )


def _check_comparison(saved: dict[str, Any], result: dict[str, Any]) -> None:
    _require(
        _matches(saved, result)
        and saved["bootstrap"]["confidence_level"] == result["bootstrap"]["confidence_level"]
        and saved.get("minimum_mean_delta_ap") == result.get("minimum_mean_delta_ap"),
        "Inconsistent comparison",
    )


def _expanding(folds: tuple[Fold, ...], run: _Evaluation) -> None:
    metrics = _object(run.metrics, _COMMON | {"paired_ap"})
    _check_config(metrics, {"B2": _logistic_config(), "B3": _boosting_config()})
    expected = {
        **{f"B2-{baseline}": _paired_ap(run.reports, baseline) for baseline in MODELS},
        "B3-B2": _paired_ap(run.reports, "B2", "B3"),
    }
    _require(_matches(metrics["paired_ap"], expected), "Inconsistent AP differences")
    pairs = []
    for fold in folds:
        models = run.predictions[fold.cutoff]
        pairs.append(
            PairedDate(
                fold.cutoff,
                fold.validation_labels,
                list(models["B2"].values()),
                list(models["B3"].values()),
            )
        )
    _check_comparison(metrics["comparison"], compare_ap(pairs))


def _adjust(raw: float, slope: float, intercept: float) -> float:
    if raw <= 0 or raw >= 1:
        return 0.0 if raw <= 0 else 1.0
    margin = slope * (log(raw) - log1p(-raw)) + intercept
    factor = exp(-abs(margin))
    return (1.0 if margin >= 0 else factor) / (1 + factor)


def _frozen(folds: tuple[Fold, ...], run: _Evaluation) -> None:
    metrics = _object(run.metrics, _COMMON | {"calibration"})
    _check_config(metrics, {"B3": _boosting_config(), "B3_calibrated": _sigmoid_config()})
    record = _object(
        metrics["calibration"],
        {
            "snapshot_time",
            "label_end",
            "train_rows",
            "rows",
            "positives",
            "status",
            "reason",
            "slope",
            "intercept",
        },
    )
    pairs = []
    for fold in folds:
        models = run.predictions[fold.cutoff]
        adjusted = list(models["B3_calibrated"].values())
        for prediction in adjusted:
            # Only probabilities are stored. Bound the effect of rounding the raw
            # sigmoid before inversion. At saturation the original margin is lost.
            raw, probability = prediction.score, prediction.p_purchase
            if 0 < raw < 1:
                step = 4 * ulp(raw)
                low = _adjust(raw - step, record["slope"], record["intercept"])
                high = _adjust(raw + step, record["slope"], record["intercept"])
                _require(
                    probability is not None and low - 1e-12 <= probability <= high + 1e-12,
                    "Inconsistent calibration parameters",
                )
        pairs.append(
            CalibrationDate(
                fold.cutoff, fold.validation_labels, list(models["B3"].values()), adjusted
            )
        )
    _check_comparison(metrics["comparison"], compare_calibration(pairs))


def checked_results(
    source: Path, boosting: Path, calibration: Path, segments: Path
) -> tuple[dict[str, Any], dict[str, Any], dict[str, Any]]:
    """Verify all three reports with the same folds and a single read of each prediction file."""
    try:
        folds = read_development_dataset(source).folds
        fixed, counts = _frozen_counts(source, calibration, folds)
        expanding = _read_reports(boosting, folds, False, None)
        frozen = _read_reports(calibration, fixed, True, counts)
        _expanding(folds, expanding)
        _frozen(fixed, frozen)
        reference = _text(_document(segments / "manifest.json")["reference_time"])
        saved = _document(segments / "segments.json")
        panels = {"boosting": expanding.predictions, "calibration": frozen.predictions}
        expected = _segment_metrics(source, folds, reference, panels)
        _require(_matches(saved, expected), "Inconsistent segment results")
        return expanding.metrics, frozen.metrics, saved
    except (ValueError, KeyError, TypeError, IndexError, OSError, ArithmeticError, RecursionError):
        raise ValueError("Invalid experiment evidence") from None
