"""Evaluate one frozen boosting model before and after temporal sigmoid calibration."""

import sys
import warnings
from dataclasses import asdict, dataclass
from functools import partial
from importlib.metadata import version
from pathlib import Path
from time import perf_counter
from typing import BinaryIO

import numpy as np
from numpy.typing import NDArray
from sklearn.exceptions import ConvergenceWarning  # type: ignore[import-untyped]
from sklearn.linear_model import LogisticRegression  # type: ignore[import-untyped]

from repeatlab._calibration_comparison import CalibrationDate, compare_calibration
from repeatlab._development import FeatureVector, read_calibration_split
from repeatlab._resources import peak_rss_bytes
from repeatlab.baselines import FoldReport, Prediction, _macro, _write_evaluation
from repeatlab.boosting import FittedBoosting, _boosting_config, _boosting_runtime, _fit_boosting
from repeatlab.orders import _ArgumentParser
from repeatlab.purchase_models import (
    _LOGISTIC,
    FoldMatrices,
    NumericalFitError,
    _fold_matrices,
    _probability_rows,
    _record_model,
    _training_reason,
)

_MODELS = ("B3", "B3_calibrated")


def _sigmoid_config() -> dict[str, object]:
    return {
        "model": "B3_calibrated",
        "input": "B3.decision_function",
        "score": "B3.p_purchase",
        "positive_slope_required": True,
        "logistic_regression": _LOGISTIC,
    }


@dataclass
class _Timings:
    base_fit_seconds: float | None = None
    calibration_fit_seconds: float | None = None
    predict_seconds: float | None = None


def _margins(base: FittedBoosting, features: NDArray[np.float64]) -> NDArray[np.float64]:
    values = np.asarray(base.model.decision_function(features), dtype=np.float64)
    if not np.isfinite(values).all():
        raise NumericalFitError("Invalid boosting margin")
    return values.reshape(-1, 1)


def _fit_sigmoid(
    base: FittedBoosting, data: FoldMatrices, labels: dict[str, int], timings: _Timings
) -> tuple[LogisticRegression | None, str | None]:
    if not labels:
        return None, "empty_calibration"
    if sum(labels.values()) in (0, len(labels)):
        return None, "one_class_calibration"
    started = perf_counter()
    margins = _margins(base, base.project(data.x_valid))
    if margins.min() == margins.max():
        return None, "constant_calibration_score"
    model = LogisticRegression(**_LOGISTIC)
    try:
        with warnings.catch_warnings():
            warnings.simplefilter("error", ConvergenceWarning)
            model.fit(margins, [labels[key] for key in data.customers])
    except ConvergenceWarning:
        raise NumericalFitError("Sigmoid fit failed") from None
    timings.calibration_fit_seconds = perf_counter() - started
    if not np.isfinite(model.coef_).all() or not np.isfinite(model.intercept_).all():
        raise NumericalFitError("Invalid sigmoid parameters")
    if model.coef_[0, 0] <= 0:
        return None, "nonpositive_slope"
    return model, None


def _predict(
    base: FittedBoosting,
    sigmoid: LogisticRegression | None,
    features: dict[str, FeatureVector],
) -> tuple[list[Prediction], list[Prediction]]:
    if not features:
        return [], []
    customers = tuple(features)
    values = base.project(np.array(list(features.values()), dtype=np.float64))
    scores = base.model.predict_proba(values)[:, 1]
    raw = _probability_rows(customers, scores)
    if sigmoid is None:
        return raw, []
    probabilities = sigmoid.predict_proba(_margins(base, values))[:, 1]
    # Keep the raw ranking even if extreme sigmoid probabilities round to the same float.
    return raw, _probability_rows(customers, probabilities, scores=scores)


def _calibration_metrics(
    source: Path, stream: BinaryIO, *, calibration_time: str, timings: _Timings
) -> dict[str, object]:
    split = read_calibration_split(source, calibration_time)
    fit = split.calibration
    cohort = fit.baseline
    base_reason = _training_reason(cohort)
    reason = base_reason
    base = sigmoid = None
    if base_reason is None:
        data = _fold_matrices(fit.training, cohort.train_rows, fit.validation)
        with _boosting_runtime():
            started = perf_counter()
            base = _fit_boosting(data)
            timings.base_fit_seconds = perf_counter() - started
            sigmoid, reason = _fit_sigmoid(base, data, cohort.validation_labels, timings)
        del data
        timings.predict_seconds = 0.0

    reports = []
    documents = []
    pairs = []
    for fold, vectors in split.validation:
        raw: list[Prediction] = []
        adjusted: list[Prediction] = []
        if base is not None:
            with _boosting_runtime():
                started = perf_counter()
                raw, adjusted = _predict(base, sigmoid, vectors)
                assert timings.predict_seconds is not None
                timings.predict_seconds += perf_counter() - started
        models = {}
        bins = {}
        for name, predictions, unavailable in (
            ("B3", raw, base_reason),
            ("B3_calibrated", adjusted, reason),
        ):
            models[name], bins[name] = _record_model(
                name, predictions, fold, unavailable, stream, training_cutoff=calibration_time
            )
        labels = fold.validation_labels
        positives = sum(labels.values())
        report = FoldReport(
            fold.cutoff,
            fold.train_rows,
            fold.train_positives,
            len(labels),
            positives,
            positives / len(labels) if labels else None,
            models,
        )
        reports.append(report)
        document = asdict(report)
        for name, groups in bins.items():
            document["models"][name]["reliability_bins"] = [asdict(group) for group in groups]
        documents.append(document)
        pairs.append(CalibrationDate(fold.cutoff, labels, raw, adjusted))
    return {
        "schema": "repeatlab-calibration-metrics",
        "schema_version": 1,
        "sklearn_version": version("scikit-learn"),
        "model_config": {
            "B3": _boosting_config(),
            "B3_calibrated": _sigmoid_config(),
        },
        "calibration": {
            "snapshot_time": calibration_time,
            "label_end": split.label_end,
            "train_rows": cohort.train_rows,
            "rows": len(cohort.validation_labels),
            "positives": sum(cohort.validation_labels.values()),
            "status": "ok" if sigmoid is not None else "unavailable",
            "reason": reason,
            "slope": float(sigmoid.coef_[0, 0]) if sigmoid is not None else None,
            "intercept": float(sigmoid.intercept_[0]) if sigmoid is not None else None,
        },
        "folds": documents,
        "macro": _macro(reports, _MODELS),
        "comparison": compare_calibration(pairs),
    }


def main(arguments: list[str] | None = None) -> int:
    parser = _ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--calibration-time", required=True)
    options = parser.parse_args(arguments)
    timings = _Timings()
    try:
        _write_evaluation(
            options.input,
            options.output,
            partial(
                _calibration_metrics, calibration_time=options.calibration_time, timings=timings
            ),
            resources=lambda: {
                "schema_version": 1,
                "worker_peak_rss_bytes": peak_rss_bytes(),
                **asdict(timings),
            },
        )
    except NumericalFitError:
        print("Calibration fit or scoring failed the numeric checks", file=sys.stderr)
        return 3
    except (Exception, KeyboardInterrupt):
        print("Calibration input validation or evaluation failed", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
