"""Fit two purchase baselines and evaluate predictions on complete development folds."""

import json
import sys
from collections.abc import Callable, Iterable, Sequence
from dataclasses import asdict, dataclass
from hashlib import sha256
from importlib.metadata import version
from math import fsum
from pathlib import Path
from typing import BinaryIO

from sklearn.metrics import (  # type: ignore[import-untyped]
    average_precision_score,
    brier_score_loss,
    log_loss,
    roc_auc_score,
)

from repeatlab._development import Fold, read_development_dataset
from repeatlab.orders import _ArgumentParser, _CreatedFiles, _file_sha256

MODELS = ("B0", "B1")
QUOTAS = (5, 10, 20)
METRICS = ("average_precision", "roc_auc", "log_loss", "brier_score")


@dataclass(frozen=True, slots=True)
class Prediction:
    customer_id: str
    score: int | float
    p_purchase: float | None


@dataclass(frozen=True)
class Metric:
    value: float | None
    reason: str | None = None


@dataclass(frozen=True)
class TopGroup:
    percent: int
    quota: int
    selected_count: int
    true_positives: int | None
    precision: Metric
    recall: Metric


@dataclass(frozen=True)
class ModelReport:
    status: str
    reason: str | None
    prediction_rows: int
    metrics: dict[str, Metric]
    top: list[TopGroup]
    calibration_point: dict[str, int | float] | None = None


@dataclass(frozen=True)
class FoldReport:
    fold_id: str
    train_rows: int
    train_positives: int
    validation_rows: int
    validation_positives: int
    prevalence: float | None
    models: dict[str, ModelReport]


def _predictions(
    model: str, recency: dict[str, int], training_prevalence: float | None
) -> list[Prediction]:
    """Score only the validation features. The validation outcomes are unavailable here."""
    if model == "B0":
        if training_prevalence is None:
            return []
        return [
            Prediction(customer, training_prevalence, training_prevalence)
            for customer in sorted(recency)
        ]
    return [Prediction(customer, -recency[customer], None) for customer in sorted(recency)]


def _top_groups(
    predictions: list[Prediction],
    labels: dict[str, int],
    positives: int,
    unavailable: str | None,
) -> list[TopGroup]:
    # Ties are resolved only for quota membership. AP and AUC receive the original scores.
    ranked = sorted(
        predictions,
        key=lambda p: (-p.score, sha256(p.customer_id.encode("utf-8")).digest(), p.customer_id),
    )
    groups = []
    for percent in QUOTAS:
        quota = (len(labels) * percent + 99) // 100
        if unavailable is not None:
            missing = Metric(None, unavailable)
            groups.append(TopGroup(percent, quota, 0, None, missing, missing))
            continue
        hits = sum(labels[p.customer_id] for p in ranked[:quota])
        groups.append(
            TopGroup(
                percent,
                quota,
                quota,
                hits,
                Metric(hits / quota),
                Metric(hits / positives) if positives else Metric(None, "no_positives"),
            )
        )
    return groups


def _evaluate(
    model: str, predictions: list[Prediction], labels: dict[str, int], unavailable: str | None
) -> ModelReport:
    if not labels:
        unavailable = "empty_validation"
    positives = sum(labels.values())
    groups = _top_groups(predictions, labels, positives, unavailable)
    if unavailable is not None:
        return ModelReport(
            "unavailable", unavailable, 0, dict.fromkeys(METRICS, Metric(None, unavailable)), groups
        )

    y = [labels[p.customer_id] for p in predictions]
    scores = [p.score for p in predictions]
    ap = (
        Metric(float(average_precision_score(y, scores)))
        if positives
        else Metric(None, "no_positives")
    )
    auc = (
        Metric(float(roc_auc_score(y, scores)))
        if 0 < positives < len(y)
        else Metric(None, "one_class")
    )
    if model in ("B0", "B2", "B3", "B3_calibrated"):
        probabilities = [p.p_purchase for p in predictions]
        loss = Metric(float(log_loss(y, probabilities, labels=[0, 1])))
        brier = Metric(float(brier_score_loss(y, probabilities, pos_label=1)))
    else:
        loss = brier = Metric(None, "ranking_only")
    metrics = {"average_precision": ap, "roc_auc": auc, "log_loss": loss, "brier_score": brier}
    point = None
    if model == "B0":
        point = {"mean_prediction": scores[0], "event_rate": positives / len(y), "rows": len(y)}
    return ModelReport("ok", None, len(y), metrics, groups, point)


def _json_line(value: object) -> bytes:
    return (json.dumps(value, ensure_ascii=False, sort_keys=True, allow_nan=False) + "\n").encode()


def _write_predictions(
    writer: BinaryIO,
    predictions: list[Prediction],
    cutoff: str,
    model: str,
    *,
    training_cutoff: str | None = None,
) -> None:
    for prediction in predictions:
        writer.write(
            _json_line(
                {
                    "customer_id": prediction.customer_id,
                    "snapshot_time": cutoff,
                    "horizon_days": 30,
                    "training_cutoff": training_cutoff or cutoff,
                    "model_version": model,
                    "score": prediction.score,
                    "p_purchase": prediction.p_purchase,
                }
            )
        )


def _run_fold(fold: Fold, writer: BinaryIO) -> FoldReport:
    prevalence = fold.train_positives / fold.train_rows if fold.train_rows else None
    models = {}
    for model in MODELS:
        predictions = _predictions(model, fold.validation_features, prevalence)
        _write_predictions(writer, predictions, fold.cutoff, model)
        unavailable = "empty_training" if model == "B0" and fold.train_rows == 0 else None
        models[model] = _evaluate(model, predictions, fold.validation_labels, unavailable)
    rows = len(fold.validation_labels)
    observed = sum(fold.validation_labels.values())
    return FoldReport(
        fold.cutoff,
        fold.train_rows,
        fold.train_positives,
        rows,
        observed,
        observed / rows if rows else None,
        models,
    )


def _mean(values: Iterable[Metric], total: int) -> dict[str, float | int | None]:
    valid = [item.value for item in values if item.value is not None]
    return {
        "mean": fsum(valid) / len(valid) if valid else None,
        "defined_folds": len(valid),
        "total_folds": total,
    }


def _macro(folds: Sequence[FoldReport], models: Sequence[str] = MODELS) -> dict[str, object]:
    macro: dict[str, object] = {}
    for model in models:
        reports = [f.models[model] for f in folds]
        metrics = {key: _mean((r.metrics[key] for r in reports), len(folds)) for key in METRICS}
        top = [
            {
                "percent": percent,
                "precision": _mean((r.top[i].precision for r in reports), len(folds)),
                "recall": _mean((r.top[i].recall for r in reports), len(folds)),
            }
            for i, percent in enumerate(QUOTAS)
        ]
        macro[model] = {"metrics": metrics, "top": top}
    return macro


def _write_evaluation(
    source: Path,
    output: Path,
    evaluate: Callable[[Path, BinaryIO], dict[str, object]],
    *,
    resources: Callable[[], dict[str, object]] | None = None,
) -> None:
    if output.resolve().is_relative_to(source.resolve()):
        raise ValueError("Output overlaps the input dataset")
    manifest_hash = _file_sha256(source / "manifest.json")
    created = _CreatedFiles()
    try:
        with created.create(output / "predictions.jsonl") as stream:
            metrics = evaluate(source, stream)
        with created.create(output / "metrics.json") as stream:
            stream.write(_json_line(metrics))
        artifacts = ["predictions.jsonl", "metrics.json"]
        if resources is not None:
            with created.create(output / "resources.json") as stream:
                stream.write(_json_line(resources()))
            artifacts.append("resources.json")
        if manifest_hash != _file_sha256(source / "manifest.json"):
            raise ValueError("Input manifest changed")
        created.write_json(
            output / "receipt.json",
            {
                "protocol_version": 1,
                "input_manifest_sha256": manifest_hash,
                "artifacts": {name: _file_sha256(output / name) for name in artifacts},
            },
        )
    except BaseException:
        created.discard()
        raise


def _baseline_metrics(source: Path, stream: BinaryIO) -> dict[str, object]:
    dataset = read_development_dataset(source)
    folds = [_run_fold(fold, stream) for fold in dataset.folds]
    return {
        "schema": "repeatlab-baseline-metrics",
        "schema_version": 1,
        "sklearn_version": version("scikit-learn"),
        "folds": [asdict(f) for f in folds],
        "macro": _macro(folds),
    }


def write_baselines(source: Path, output: Path) -> None:
    _write_evaluation(source, output, _baseline_metrics)


def main(arguments: list[str] | None = None) -> int:
    parser = _ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    options = parser.parse_args(arguments)
    try:
        write_baselines(options.input, options.output)
    except (Exception, KeyboardInterrupt):
        print("Baseline input validation or evaluation failed", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
