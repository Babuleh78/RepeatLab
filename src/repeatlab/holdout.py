"""Evaluate saved purchase forecasts against complete outcomes on three fixed dates."""

import sys
from dataclasses import asdict, dataclass, field
from datetime import timedelta
from importlib.metadata import version
from math import fsum
from pathlib import Path
from typing import Any

from repeatlab._artifacts import open_artifact
from repeatlab._development import _WINDOWS, _dates, _rows, _stamp
from repeatlab._paired_bootstrap import RankingDate, ap_interval
from repeatlab._resources import peak_rss_bytes
from repeatlab._segment_inputs import _document, _matches, _parse
from repeatlab.baselines import MODELS, FoldReport, Prediction, _evaluate, _json_line, _macro
from repeatlab.cleaning import _hash, _identifier, _integer, _object, _require, _text
from repeatlab.orders import _ArgumentParser, _CreatedFiles, _file_sha256
from repeatlab.purchase_models import _paired_ap, _reliability_bins

_MODELS = (*MODELS, "B3")
_METADATA = ("data_version", "history_coverage", "warnings")
_KEYS = {"customer_id", "snapshot_time"}
_PREDICTIONS = {
    *_KEYS,
    *_METADATA,
    "horizon_days",
    "model_version",
    "p_purchase",
    "b0_probability",
    "b1_score",
}
_LABELS = {*_KEYS, "label_end", "history_order_count", "label", "status"}


@dataclass(slots=True)
class _Snapshot:
    label_end: str
    customers: int
    metadata: dict[str, Any]
    predictions: dict[str, dict[str, Prediction]] = field(default_factory=dict)
    labels: dict[str, int] = field(default_factory=dict)


def _snapshots(manifest: dict[str, Any]) -> dict[str, _Snapshot]:
    dates = _dates(manifest["snapshot_times"])
    records = manifest["snapshots"]
    _require(type(records) is list and len(records) == len(dates) == 3, "invalid evaluation dates")
    snapshots = {}
    for date, record in zip(dates, records, strict=True):
        stamp = _stamp(date)
        _require(record["snapshot_time"] == stamp, "inconsistent snapshot date")
        _hash(record["data_version"])
        coverage = record["history_coverage"]
        warnings = record["warnings"]
        _require(
            type(coverage) is list
            and tuple(_integer(days) for days in coverage) == _WINDOWS[: len(coverage)]
            and type(warnings) is list
            and all(_text(warning) for warning in warnings),
            "invalid snapshot metadata",
        )
        snapshots[stamp] = _Snapshot(
            _stamp(date + timedelta(days=30)), _integer(record["customers"]), record
        )
    return snapshots


def _read_predictions(
    path: Path, snapshots: dict[str, _Snapshot], model_version: str, prevalence: float
) -> None:
    with open_artifact(path) as stream:
        for line in stream:
            row = _object(_parse(line), _PREDICTIONS)
            stamp = _text(row["snapshot_time"])
            _require(stamp in snapshots, "unexpected forecast date")
            snapshot = snapshots[stamp]
            customer = _identifier(row["customer_id"])
            _require(customer not in snapshot.predictions, "duplicate prediction")
            _require(
                row["model_version"] == model_version
                and _integer(row["horizon_days"]) == 30
                and all(_matches(row[key], snapshot.metadata[key]) for key in _METADATA),
                "inconsistent forecast metadata",
            )
            b0, b1, b3 = row["b0_probability"], row["b1_score"], row["p_purchase"]
            _require(
                type(b0) is float
                and b0 == prevalence
                and _integer(b1, -180) <= 0
                and type(b3) in (int, float)
                and 0 <= b3 <= 1,
                "invalid saved forecast",
            )
            snapshot.predictions[customer] = {
                "B0": Prediction(customer, b0, b0),
                "B1": Prediction(customer, b1, None),
                "B3": Prediction(customer, float(b3), float(b3)),
            }


def _read_labels(path: Path, snapshots: dict[str, _Snapshot]) -> None:
    for row in _rows(path, _LABELS):
        stamp = _text(row["snapshot_time"])
        _require(stamp in snapshots, "unexpected outcome date")
        snapshot = snapshots[stamp]
        customer = _identifier(row["customer_id"])
        _require(customer not in snapshot.labels, "duplicate outcome")
        label = _integer(row["label"])
        _require(
            row["status"] == "complete"
            and row["label_end"] == snapshot.label_end
            and _integer(row["history_order_count"]) > 0
            and label in (0, 1),
            "invalid or immature outcome",
        )
        snapshot.labels[customer] = label
    for snapshot in snapshots.values():
        _require(
            len(snapshot.labels) == snapshot.customers
            and snapshot.labels.keys() == snapshot.predictions.keys(),
            "forecast and outcome keys do not match the panel",
        )


def _gain(fold: FoldReport, metric: str) -> float | None:
    baseline = fold.models["B0"].metrics[metric].value
    model = fold.models["B3"].metrics[metric].value
    return None if baseline is None or model is None else baseline - model


def _probability_gains(folds: list[FoldReport]) -> dict[str, object]:
    comparable, log_gains, brier_gains, entries = [], [], [], []
    for fold in folds:
        log_gain = _gain(fold, "log_loss")
        brier_gain = _gain(fold, "brier_score")
        if log_gain is not None and brier_gain is not None:
            comparable.append(fold.fold_id)
            log_gains.append(log_gain)
            brier_gains.append(brier_gain)
        entries.append(
            {
                "fold_id": fold.fold_id,
                "log_loss_gain": log_gain,
                "brier_gain": brier_gain,
                "reason": fold.models["B3"].reason,
            }
        )
    return {
        "candidate": "B3",
        "reference": "B0",
        "folds": entries,
        "mean_log_loss_gain": fsum(log_gains) / len(comparable) if comparable else None,
        "mean_brier_gain": fsum(brier_gains) / len(comparable) if comparable else None,
        "comparable_dates": comparable,
        "total_dates": len(folds),
    }


def _metrics(source: Path) -> dict[str, object]:
    manifest = _document(source / "manifest.json")
    model_version = _hash(manifest["model_version"])
    rows = _integer(manifest["training_rows"], 2)
    positives = _integer(manifest["training_positives"], 1)
    _require(positives < rows, "invalid training counts")
    snapshots = _snapshots(manifest)
    training_rate = float(positives) / float(rows)
    _read_predictions(source / "predictions.jsonl", snapshots, model_version, training_rate)
    _read_labels(source / "labels.jsonl", snapshots)

    folds, documents, pairs = [], [], []
    for stamp, snapshot in snapshots.items():
        labels = snapshot.labels
        customers = sorted(labels)
        scores = {
            name: [snapshot.predictions[customer][name] for customer in customers]
            for name in _MODELS
        }
        models = {name: _evaluate(name, scores[name], labels, None) for name in _MODELS}
        count = sum(labels.values())
        prevalence = count / len(labels) if labels else None
        fold = FoldReport(stamp, rows, positives, len(labels), count, prevalence, models)
        document = asdict(fold)
        document["models"]["B3"]["reliability_bins"] = [
            asdict(group) for group in _reliability_bins(scores["B3"], labels)
        ]
        documents.append(document)
        folds.append(fold)
        pairs.append(RankingDate(stamp, labels, scores["B1"], scores["B3"]))
    return {
        "schema": "repeatlab-holdout-metrics",
        "schema_version": 1,
        "sklearn_version": version("scikit-learn"),
        "model_version": model_version,
        "folds": documents,
        "macro": _macro(folds, _MODELS),
        "paired_ap": {"B3-B1": _paired_ap(folds, "B1", "B3")},
        "comparison": ap_interval(pairs).report("B1"),
        "probability_gains": _probability_gains(folds),
    }


def _write(source: Path, output: Path) -> None:
    _require(not output.resolve().is_relative_to(source.resolve()), "overlapping output")
    inputs = {
        name: _file_sha256(source / name)
        for name in ("manifest.json", "predictions.jsonl", "labels.jsonl")
    }
    metrics = _metrics(source)
    created = _CreatedFiles()
    try:
        with created.create(output / "metrics.json") as stream:
            stream.write(_json_line(metrics))
        created.write_json(
            output / "receipt.json",
            {
                "protocol_version": 1,
                "inputs": inputs,
                "artifacts": {"metrics.json": _file_sha256(output / "metrics.json")},
                "worker_peak_rss_bytes": peak_rss_bytes(),
            },
        )
    except BaseException:
        created.discard()
        raise


def main(arguments: list[str] | None = None) -> int:
    parser = _ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    options = parser.parse_args(arguments)
    try:
        _write(options.input, options.output)
    except (Exception, KeyboardInterrupt):
        print("Holdout input validation or evaluation failed", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
