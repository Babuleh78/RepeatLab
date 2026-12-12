"""Compare histogram gradient boosting with purchase baselines on mature development folds."""

import sys
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import asdict, dataclass, replace
from functools import partial
from importlib.metadata import version
from pathlib import Path
from time import perf_counter
from typing import BinaryIO

import numpy as np
from numpy.typing import NDArray
from sklearn.ensemble import HistGradientBoostingClassifier  # type: ignore[import-untyped]
from threadpoolctl import threadpool_limits  # type: ignore[import-untyped]

from repeatlab._development import FEATURE_NAMES, read_model_folds
from repeatlab._paired_bootstrap import PairedDate, compare_ap
from repeatlab._resources import peak_rss_bytes
from repeatlab.baselines import MODELS, FoldReport, Prediction, _macro, _run_fold, _write_evaluation
from repeatlab.orders import _ArgumentParser
from repeatlab.purchase_models import (
    FoldMatrices,
    NumericalFitError,
    _fold_matrices,
    _logistic_config,
    _logistic_predictions,
    _paired_ap,
    _probability_rows,
    _record_model,
    _training_unavailable,
)

_MODELS = (*MODELS, "B2", "B3")
_BOOSTING = {
    "loss": "log_loss",
    "learning_rate": 0.1,
    "max_iter": 100,
    "max_leaf_nodes": 15,
    "min_samples_leaf": 20,
    "l2_regularization": 0.0,
    "max_bins": 255,
    "early_stopping": False,
    "categorical_features": None,
    "class_weight": None,
    "random_state": 42,
}


def _boosting_config() -> dict[str, object]:
    return {
        "model": "B3",
        "features": FEATURE_NAMES,
        "dtype": "float64",
        "missing_values": "native_nan",
        "all_missing": "drop_training_column",
        "openmp_threads": 1,
        "hist_gradient_boosting": _BOOSTING,
    }


@contextmanager
def _boosting_runtime() -> Iterator[None]:
    try:
        with (
            threadpool_limits(limits=1, user_api="openmp"),
            np.errstate(over="raise", invalid="raise", divide="raise"),
        ):
            yield
    except (ArithmeticError, np.linalg.LinAlgError):
        raise NumericalFitError("Boosting fit or scoring failed") from None


@dataclass(frozen=True)
class FittedBoosting:
    model: HistGradientBoostingClassifier
    observed: NDArray[np.bool_]

    def project(self, values: NDArray[np.float64]) -> NDArray[np.float64]:
        return values if self.observed.all() else values[:, self.observed]


def _fit_boosting(data: FoldMatrices) -> FittedBoosting:
    # Binning requires an observed training value to define a feature's thresholds.
    observed = ~np.isnan(data.x_train).all(axis=0)
    fitted = FittedBoosting(HistGradientBoostingClassifier(**_BOOSTING), observed)
    fitted.model.fit(fitted.project(data.x_train), data.y_train)
    return fitted


def _boosting_predictions(data: FoldMatrices) -> list[Prediction]:
    with _boosting_runtime():
        fitted = _fit_boosting(data)
        probabilities = fitted.model.predict_proba(fitted.project(data.x_valid))[:, 1]
    return _probability_rows(data.customers, probabilities)


def _boosting_metrics(
    source: Path, stream: BinaryIO, timings: list[dict[str, object]]
) -> dict[str, object]:
    folds: list[FoldReport] = []
    documents = []
    pairs = []
    for fit in read_model_folds(source):
        fold = fit.baseline
        report = _run_fold(fold, stream)
        unavailable = _training_unavailable(fold)
        data = (
            None if unavailable else _fold_matrices(fit.training, fold.train_rows, fit.validation)
        )
        seconds: dict[str, float | None] = {}
        scores: dict[str, list[Prediction]] = {}
        fitted = {}
        bins = {}
        for name, predict in (("B2", _logistic_predictions), ("B3", _boosting_predictions)):
            if data is None:
                scores[name] = []
                seconds[name] = None
            else:
                started = perf_counter()
                scores[name] = predict(data)
                seconds[name] = perf_counter() - started
            fitted[name], bins[name] = _record_model(name, scores[name], fold, unavailable, stream)
        del data
        timings.append({"fold_id": fold.cutoff, "fit_predict_seconds": seconds})
        report = replace(report, models={**report.models, **fitted})
        folds.append(report)
        document = asdict(report)
        for name, groups in bins.items():
            document["models"][name]["reliability_bins"] = [asdict(group) for group in groups]
        documents.append(document)
        pairs.append(PairedDate(fold.cutoff, fold.validation_labels, scores["B2"], scores["B3"]))
    return {
        "schema": "repeatlab-boosting-metrics",
        "schema_version": 1,
        "sklearn_version": version("scikit-learn"),
        "model_config": {
            "B2": _logistic_config(),
            "B3": _boosting_config(),
        },
        "folds": documents,
        "macro": _macro(folds, _MODELS),
        "paired_ap": {
            **{f"B2-{baseline}": _paired_ap(folds, baseline) for baseline in MODELS},
            "B3-B2": _paired_ap(folds, "B2", "B3"),
        },
        "comparison": compare_ap(pairs),
    }


def main(arguments: list[str] | None = None) -> int:
    parser = _ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    options = parser.parse_args(arguments)
    timings: list[dict[str, object]] = []
    try:
        _write_evaluation(
            options.input,
            options.output,
            partial(_boosting_metrics, timings=timings),
            resources=lambda: {
                "schema_version": 1,
                "worker_peak_rss_bytes": peak_rss_bytes(),
                "folds": timings,
            },
        )
    except NumericalFitError:
        print("Model fit or scoring failed the numeric checks", file=sys.stderr)
        return 3
    except (Exception, KeyboardInterrupt):
        print("Purchase model input validation or evaluation failed", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
