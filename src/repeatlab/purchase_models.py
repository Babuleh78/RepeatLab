"""Fit the development-fold logistic model and evaluate it alongside the two baselines."""

import sys
import warnings
from bisect import bisect_right
from collections.abc import Iterable, Sequence
from dataclasses import asdict, dataclass, replace
from importlib.metadata import version
from math import fsum
from pathlib import Path
from typing import BinaryIO

import numpy as np
from numpy.typing import NDArray
from sklearn.compose import ColumnTransformer  # type: ignore[import-untyped]
from sklearn.exceptions import ConvergenceWarning  # type: ignore[import-untyped]
from sklearn.impute import MissingIndicator, SimpleImputer  # type: ignore[import-untyped]
from sklearn.linear_model import LogisticRegression  # type: ignore[import-untyped]
from sklearn.pipeline import make_pipeline  # type: ignore[import-untyped]
from sklearn.preprocessing import StandardScaler  # type: ignore[import-untyped]

from repeatlab._development import FEATURE_NAMES, FeatureVector, FitFold, Fold, read_model_folds
from repeatlab.baselines import (
    MODELS,
    FoldReport,
    ModelReport,
    Prediction,
    _evaluate,
    _macro,
    _run_fold,
    _write_evaluation,
    _write_predictions,
)
from repeatlab.orders import _ArgumentParser

_MODELS = (*MODELS, "B2")
_WINDOWS = (7, 30, 90, 180)
_BOUNDARIES = tuple(i / 10 for i in range(1, 10))
_LOGISTIC = {
    "solver": "lbfgs",
    "C": 1.0,
    "l1_ratio": 0.0,
    "class_weight": None,
    "fit_intercept": True,
    "tol": 1e-8,
    "max_iter": 1000,
}


class NumericalFitError(ValueError):
    """The estimator failed the numeric checks required for publication."""


@dataclass(frozen=True)
class FoldMatrices:
    x_train: NDArray[np.float64]
    y_train: NDArray[np.int8]
    x_valid: NDArray[np.float64]
    customers: tuple[str, ...]


def _fold_matrices(
    training: Iterable[tuple[FeatureVector, int]],
    train_rows: int,
    validation: dict[str, FeatureVector],
) -> FoldMatrices:
    # Materialize only this fold. The validation outcomes never enter fit or predict.
    x_train = np.empty((train_rows, len(FEATURE_NAMES)), dtype=np.float64)
    y_train = np.empty(train_rows, dtype=np.int8)
    for i, (values, outcome) in zip(range(train_rows), training, strict=True):
        x_train[i] = values
        y_train[i] = outcome
    customers = tuple(validation)
    x_valid = np.array([validation[customer] for customer in customers], dtype=np.float64)
    return FoldMatrices(x_train, y_train, x_valid, customers)


def _probability_rows(
    customers: tuple[str, ...],
    probabilities: NDArray[np.float64],
    *,
    scores: NDArray[np.float64] | None = None,
) -> list[Prediction]:
    if not np.all(np.isfinite(probabilities) & (probabilities >= 0) & (probabilities <= 1)):
        raise NumericalFitError("Invalid predicted probabilities")
    if scores is None:
        scores = probabilities
    return [
        Prediction(customer, float(score), float(p))
        for customer, score, p in zip(customers, scores, probabilities, strict=True)
    ]


def _logistic_predictions(data: FoldMatrices) -> list[Prediction]:
    observed = np.flatnonzero(~np.isnan(data.x_train).all(axis=0))
    count_columns = [FEATURE_NAMES.index(f"order_count_{days}d") for days in _WINDOWS]
    preprocess = ColumnTransformer(
        [
            ("values", make_pipeline(SimpleImputer(strategy="median"), StandardScaler()), observed),
            ("incomplete", MissingIndicator(features="all", sparse=False), count_columns),
        ]
    )
    model = make_pipeline(preprocess, LogisticRegression(**_LOGISTIC))
    try:
        with warnings.catch_warnings(), np.errstate(over="raise", invalid="raise", divide="raise"):
            warnings.simplefilter("error", ConvergenceWarning)
            model.fit(data.x_train, data.y_train)
            probabilities = model.predict_proba(data.x_valid)[:, 1]
    except (ConvergenceWarning, ArithmeticError, np.linalg.LinAlgError):
        raise NumericalFitError("Logistic fit or scoring failed") from None
    return _probability_rows(data.customers, probabilities)


def _fit_probabilities(
    training: Iterable[tuple[FeatureVector, int]],
    train_rows: int,
    validation: dict[str, FeatureVector],
) -> list[Prediction]:
    return _logistic_predictions(_fold_matrices(training, train_rows, validation))


@dataclass(frozen=True)
class ReliabilityBin:
    lower: float
    upper: float
    rows: int
    positives: int
    mean_prediction: float | None
    event_rate: float | None


def _reliability_bins(
    predictions: Sequence[Prediction], labels: dict[str, int]
) -> list[ReliabilityBin]:
    probabilities: list[list[float]] = [[] for _ in range(10)]
    positives = [0] * 10
    for prediction in predictions:
        probability = prediction.p_purchase
        if probability is None:
            raise ValueError("A probability is required for calibration")
        index = bisect_right(_BOUNDARIES, probability)
        probabilities[index].append(probability)
        positives[index] += labels[prediction.customer_id]
    bins = []
    for index, values in enumerate(probabilities):
        count = len(values)
        bins.append(
            ReliabilityBin(
                index / 10,
                (index + 1) / 10,
                count,
                positives[index],
                fsum(values) / count if count else None,
                positives[index] / count if count else None,
            )
        )
    return bins


def _training_unavailable(fold: Fold) -> str | None:
    if not fold.validation_features:
        return "empty_validation"
    return _training_reason(fold)


def _training_reason(fold: Fold) -> str | None:
    if not fold.train_rows:
        return "empty_training"
    if fold.train_positives in (0, fold.train_rows):
        return "one_class_training"
    return None


def _record_model(
    model: str,
    predictions: list[Prediction],
    fold: Fold,
    unavailable: str | None,
    stream: BinaryIO,
    *,
    training_cutoff: str | None = None,
) -> tuple[ModelReport, list[ReliabilityBin]]:
    _write_predictions(stream, predictions, fold.cutoff, model, training_cutoff=training_cutoff)
    return _evaluate(model, predictions, fold.validation_labels, unavailable), _reliability_bins(
        predictions, fold.validation_labels
    )


def _run_model_fold(fit: FitFold, stream: BinaryIO) -> tuple[FoldReport, list[ReliabilityBin]]:
    fold = fit.baseline
    report = _run_fold(fold, stream)
    unavailable = _training_unavailable(fold)
    predictions = (
        [] if unavailable else _fit_probabilities(fit.training, fold.train_rows, fit.validation)
    )
    model, bins = _record_model("B2", predictions, fold, unavailable, stream)
    return replace(report, models={**report.models, "B2": model}), bins


def _paired_ap(folds: Sequence[FoldReport], reference: str, model: str = "B2") -> dict[str, object]:
    entries = []
    differences = []
    for fold in folds:
        candidate = fold.models[model].metrics["average_precision"]
        baseline = fold.models[reference].metrics["average_precision"]
        delta = None
        if candidate.value is not None and baseline.value is not None:
            delta = candidate.value - baseline.value
            differences.append(delta)
        entries.append(
            {"fold_id": fold.fold_id, "delta": delta, "reason": candidate.reason or baseline.reason}
        )
    return {
        "folds": entries,
        "defined_folds": len(differences),
        "total_folds": len(folds),
        "mean": fsum(differences) / len(differences) if differences else None,
    }


def _logistic_config() -> dict[str, object]:
    return {
        "model": "B2",
        "features": FEATURE_NAMES,
        "dtype": "float64",
        "imputation": "training_median",
        "all_missing": "drop_training_column",
        "scaling": "training_standard_scaler",
        "unscaled_missing_window_days": _WINDOWS,
        "logistic_regression": _LOGISTIC,
    }


def _model_metrics(source: Path, stream: BinaryIO) -> dict[str, object]:
    folds = []
    documents = []
    for fit in read_model_folds(source):
        report, bins = _run_model_fold(fit, stream)
        folds.append(report)
        document = asdict(report)
        document["models"]["B2"]["reliability_bins"] = [asdict(group) for group in bins]
        documents.append(document)
    return {
        "schema": "repeatlab-purchase-model-metrics",
        "schema_version": 1,
        "sklearn_version": version("scikit-learn"),
        "model_config": _logistic_config(),
        "folds": documents,
        "macro": _macro(folds, _MODELS),
        "paired_ap": {f"B2-{baseline}": _paired_ap(folds, baseline) for baseline in MODELS},
    }


def main(arguments: list[str] | None = None) -> int:
    parser = _ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    options = parser.parse_args(arguments)
    try:
        _write_evaluation(options.input, options.output, _model_metrics)
    except NumericalFitError:
        print("Logistic fit or scoring failed the numeric checks", file=sys.stderr)
        return 3
    except (Exception, KeyboardInterrupt):
        print("Purchase model input validation or evaluation failed", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
