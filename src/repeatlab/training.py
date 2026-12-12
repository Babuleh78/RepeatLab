"""Fit and export the journal's uncalibrated numerical B3 candidate exactly once."""

import math
import re
import sys
from importlib.metadata import version
from itertools import batched
from pathlib import Path
from time import perf_counter
from typing import Any, BinaryIO

import numpy as np

from repeatlab import _calibration_comparison as calibration
from repeatlab import _paired_bootstrap as ranking
from repeatlab._development import (
    FEATURE_NAMES,
    FinalTraining,
    Fold,
    _rows,
    _time,
    read_final_training,
)
from repeatlab._experiment_checks import _check_config
from repeatlab._resources import peak_rss_bytes
from repeatlab._segment_inputs import _calibration_reason, _document, _matches
from repeatlab.baselines import _json_line
from repeatlab.boosting import FittedBoosting, _boosting_config, _boosting_runtime, _fit_boosting
from repeatlab.calibration import _sigmoid_config
from repeatlab.cleaning import _integer, _object, _require, _text
from repeatlab.experiments import _comparison, _selection
from repeatlab.orders import _ArgumentParser, _CreatedFiles, _file_sha256
from repeatlab.purchase_models import _fold_matrices, _logistic_config, _training_reason
from repeatlab.segments import _frozen_folds

type _Doc = dict[str, Any]
_SKLEARN = "1.9.1"


def _number(value: object) -> float:
    if type(value) is not float or not math.isfinite(value):
        raise ValueError("Invalid comparison number")
    return value


def _check_folds(report: _Doc, folds: tuple[Fold, ...]) -> None:
    for saved, fold in zip(report["folds"], folds, strict=True):
        rows = len(fold.validation_labels)
        hits = sum(fold.validation_labels.values())
        _require(
            _training_reason(fold) is None
            and hits > 0
            and saved["fold_id"] == fold.cutoff
            and _integer(saved["train_rows"]) == fold.train_rows
            and _integer(saved["train_positives"]) == fold.train_positives
            and _integer(saved["validation_rows"]) == rows
            and _integer(saved["validation_positives"]) == hits
            and _matches(saved["prevalence"], hits / rows),
            "Inconsistent experiment fold",
        )
        for model in saved["models"].values():
            _require(
                model["status"] == "ok"
                and model["reason"] is None
                and _integer(model["prediction_rows"]) == rows,
                "Incomplete experiment predictions",
            )


def _evidence(entry: _Doc, folds: tuple[Fold, ...], customers: int, *, fixed: bool) -> _Doc:
    dates = [fold.cutoff for fold in folds]
    report: _Doc = entry["result"]
    comparison = report["comparison"]
    bootstrap = comparison["bootstrap"]
    policy = calibration if fixed else ranking
    requested = policy._REPLICATES
    defined = _integer(bootstrap["defined"])
    minimum = math.ceil(requested * 0.95)
    _require(
        len(dates) == policy._REQUIRED_DATES
        and _integer(comparison["required_dates"])
        == _integer(comparison["total_dates"])
        == len(dates)
        and comparison["comparable_dates"] == dates
        and _integer(bootstrap["seed"]) == policy._SEED
        and _integer(bootstrap["requested"]) == requested
        and _integer(bootstrap["minimum_defined"]) == minimum
        and minimum <= defined <= requested
        and _integer(bootstrap["undefined"]) == requested - defined
        and bootstrap["confidence_level"] == 0.95
        and bootstrap["unit"] == "customer"
        and bootstrap["method"] == "paired_percentile"
        and _integer(bootstrap["customers"]) == customers
        and _number(bootstrap["lower"]) <= _number(bootstrap["upper"]),
        "Invalid paired comparison",
    )
    right = "B3_calibrated" if fixed else "B2"
    _require(
        comparison["candidate"] == ("B3_calibrated" if fixed else "B3")
        and comparison["reference"] == ("B3" if fixed else "B2")
        and _matches(entry, _comparison("calibration" if fixed else "ranking", report)),
        "Incompatible experiment",
    )

    def difference(fold: _Doc, metric: str) -> float:
        models = fold["models"]
        a = _number(models["B3"]["metrics"][metric]["value"])
        b = _number(models[right]["metrics"][metric]["value"])
        _require(
            min(a, b) >= 0 and (metric == "log_loss" or max(a, b) <= 1), "Metric outside range"
        )
        return a - b

    def mean(metric: str) -> float:
        for name in ("B3", right):
            macro = report["macro"][name]["metrics"][metric]
            values = [f["models"][name]["metrics"][metric]["value"] for f in report["folds"]]
            _require(
                _matches(
                    macro,
                    {
                        "mean": math.fsum(values) / len(dates),
                        "defined_folds": len(dates),
                        "total_folds": len(dates),
                    },
                ),
                "Mismatched macro",
            )
        return math.fsum(difference(fold, metric) for fold in report["folds"]) / len(dates)

    _check_folds(report, folds)
    if fixed:
        _check_config(report, {"B3": _boosting_config(), "B3_calibrated": _sigmoid_config()})
        log_gain = _number(comparison["mean_log_loss_gain"])
        brier_gain = _number(comparison["mean_brier_gain"])
        _require(
            bootstrap["metric"] == "mean_log_loss_gain"
            and _matches(log_gain, mean("log_loss"))
            and _matches(brier_gain, mean("brier_score"))
            and _matches(
                comparison["folds"],
                [
                    {
                        "fold_id": f["fold_id"],
                        "log_loss_gain": difference(f, "log_loss"),
                        "brier_gain": difference(f, "brier_score"),
                        "reason": None,
                    }
                    for f in report["folds"]
                ],
            ),
            "Inconsistent calibration gain",
        )
        decision, reason = calibration._decision(
            len(dates), len(dates), log_gain, bootstrap["lower"], brier_gain
        )
    else:
        _check_config(report, {"B2": _logistic_config(), "B3": _boosting_config()})
        gain = _number(comparison["mean_delta_ap"])
        _require(
            comparison["minimum_mean_delta_ap"] == ranking._GAIN
            and _matches(gain, mean("average_precision"))
            and _matches(
                report["paired_ap"]["B3-B2"],
                {
                    "mean": gain,
                    "defined_folds": len(dates),
                    "total_folds": len(dates),
                    "folds": [
                        {
                            "fold_id": f["fold_id"],
                            "delta": difference(f, "average_precision"),
                            "reason": None,
                        }
                        for f in report["folds"]
                    ],
                },
            ),
            "Inconsistent ranking gain",
        )
        decision, reason = ranking._decision(len(dates), len(dates), gain, bootstrap["lower"])
    _require(
        decision == ("keep_B3" if fixed else "B3_candidate")
        and decision == comparison["decision"]
        and reason == comparison["reason"],
        "Experiment does not select uncalibrated B3",
    )
    return report


def _verify_journal(log: _Doc, metadata: _Doc, input_hash: str, panel: FinalTraining) -> None:
    _require(
        log["schema"] == "repeatlab-purchase-experiments-log"
        and _integer(log["schema_version"]) == 1
        and log["task_version"] == "purchase-experiments-v1"
        and input_hash == log["data_hash"] == log["sources"]["input"]["manifest_sha256"]
        and all(
            log[key] == metadata[key]
            for key in ("feature_version", "feature_allowlist", "data_status", "horizon_days")
        ),
        "Mismatched experiment input",
    )
    first, second, segments = log["experiments"]
    record = second["result"]["calibration"]
    cutoff = _text(record["snapshot_time"])
    fixed, counts = _frozen_folds(panel.audit, cutoff, panel.folds)
    _require(
        _calibration_reason(record, cutoff, fixed[0], counts) is None,
        "Unavailable calibration",
    )
    customers = len({key for fold in panel.folds for key in fold.validation_labels})
    expanding = _evidence(first, panel.folds, customers, fixed=False)
    frozen = _evidence(second, fixed, customers, fixed=True)
    reference = _text(segments["result"]["reference_time"])
    _require(
        segments["id"] == "segments"
        and reference in metadata["calendar"]["snapshot_times"]
        and reference < panel.folds[0].cutoff
        and _json_line(log["selection"]) == _json_line(_selection(expanding, frozen)),
        "Mismatched model selection",
    )


def _trees(fitted: FittedBoosting, columns: list[int]) -> list[list[_Doc]]:
    # These numeric arrays belong to the pinned sklearn implementation. Leaves already
    # include shrinkage, and feature_idx refers to the projected training matrix.
    model = fitted.model
    trees = []
    for (predictor,) in model._predictors:
        nodes: list[_Doc] = []
        for node in predictor.nodes:
            if node["is_leaf"]:
                nodes.append({"value": float(node["value"])})
            else:
                _require(not node["is_categorical"], "Unexpected categorical split")
                threshold = float(node["num_threshold"])
                # sklearn encodes a missing-only split as +inf. The largest finite
                # float sends every observed value left without emitting invalid JSON.
                nodes.append(
                    {
                        "feature": columns[int(node["feature_idx"])],
                        "threshold": sys.float_info.max if threshold == math.inf else threshold,
                        "missing_left": bool(node["missing_go_to_left"]),
                        "left": int(node["left"]),
                        "right": int(node["right"]),
                    }
                )
        trees.append(nodes)
    return trees


def _parity(source: Path, fitted: FittedBoosting, stream: BinaryIO) -> None:
    # Preserve file order for streaming comparison in Java, independent of fit order.
    rows = _rows(source / "features.jsonl", {"snapshot_time", "customer_id", *FEATURE_NAMES})
    for batch in batched(rows, 4096):
        x = np.array([[row[key] for key in FEATURE_NAMES] for row in batch], dtype=np.float64)
        probabilities = fitted.model.predict_proba(fitted.project(x))[:, 1]
        for row, p in zip(batch, probabilities, strict=True):
            _require(0 <= p <= 1, "Invalid probability")
            stream.write(
                _json_line(
                    {
                        "customer_id": row["customer_id"],
                        "snapshot_time": row["snapshot_time"],
                        "p_purchase": float(p),
                    }
                )
            )


def _write(source: Path, journal: Path, freeze: str, commit: str, output: Path) -> None:
    if any(output.resolve().is_relative_to(p.resolve()) for p in (source, journal)):
        raise ValueError("Output overlaps training input")
    input_hash = _file_sha256(source / "manifest.json")
    journal_hash = _file_sha256(journal / "manifest.json")
    metadata = _document(source / "manifest.json")
    cutoff = metadata["calendar"]["observed_until"]
    sql = _object(metadata["sql_sha256"], {"activity_features.sql"})
    for digest in (sql["activity_features.sql"], metadata["config_sha256"]):
        _require(re.fullmatch("[0-9a-f]{64}", _text(digest)) is not None, "Invalid source hash")
    _require(
        version("scikit-learn") == _SKLEARN
        and re.fullmatch("[0-9a-f]{40}", commit) is not None
        and _time(cutoff) <= _time(freeze),
        "Incompatible runtime or training bounds",
    )
    panel = read_final_training(source)
    _verify_journal(_document(journal / "experiments.json"), metadata, input_hash, panel)
    data = _fold_matrices(panel.training, panel.rows, {})
    created = _CreatedFiles()
    try:
        with _boosting_runtime():
            started = perf_counter()
            fitted = _fit_boosting(data)
            elapsed = perf_counter() - started
            del data
            with created.create(output / "parity.jsonl") as stream:
                _parity(source, fitted, stream)
        columns = [int(i) for i in np.flatnonzero(fitted.observed)]
        payload = {
            "schema": "repeatlab-purchase-b3",
            "schema_version": 1,
            "model": "B3",
            "sklearn_version": _SKLEARN,
            "generator_commit": commit,
            "training_cutoff": cutoff,
            "freeze_time": freeze,
            "input_manifest_sha256": input_hash,
            "experiments_manifest_sha256": journal_hash,
            "training_snapshots": panel.snapshots,
            "training_rows": panel.rows,
            "training_positives": panel.positives,
            "parameters": _boosting_config(),
            "observed_features": [FEATURE_NAMES[i] for i in columns],
            "baseline": float(fitted.model._baseline_prediction[0, 0]),
            "trees": _trees(fitted, columns),
            **{
                name: metadata[name]
                for name in (
                    "data_status",
                    "horizon_days",
                    "feature_version",
                    "feature_allowlist",
                    "config_sha256",
                    "sql_sha256",
                )
            },
        }
        with created.create(output / "model.json") as stream:
            stream.write(_json_line(payload))
        _require(
            input_hash == _file_sha256(source / "manifest.json")
            and journal_hash == _file_sha256(journal / "manifest.json"),
            "Input changed",
        )
        with created.create(output / "receipt.json") as stream:
            stream.write(
                _json_line(
                    {
                        "protocol_version": 1,
                        "input_manifest_sha256": input_hash,
                        "experiments_manifest_sha256": journal_hash,
                        "artifacts": {
                            name: _file_sha256(output / name)
                            for name in ("model.json", "parity.jsonl")
                        },
                        "fit_seconds": elapsed,
                        "worker_peak_rss_bytes": peak_rss_bytes(),
                    }
                )
            )
    except BaseException:
        created.discard()
        raise


def main(arguments: list[str] | None = None) -> int:
    parser = _ArgumentParser(description=__doc__, allow_abbrev=False)
    for name in ("input", "experiments", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--freeze-time", required=True)
    parser.add_argument("--git-commit", required=True)
    options = parser.parse_args(arguments)
    try:
        _write(
            options.input,
            options.experiments,
            options.freeze_time,
            options.git_commit,
            options.output,
        )
    except (Exception, KeyboardInterrupt):
        print("Invalid training input or B3 fitting failed", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
