"""Assemble the development experiment journal from verified, immutable run copies."""

import re
import sys
from datetime import datetime
from hashlib import sha256
from pathlib import Path
from typing import Any

from repeatlab._experiment_checks import checked_results
from repeatlab._segment_inputs import _document
from repeatlab.baselines import _json_line
from repeatlab.cleaning import _integer, _object, _require, _text
from repeatlab.orders import _ArgumentParser, _CreatedFiles, _file_sha256

type _Doc = dict[str, Any]
_NAMES = ("input", "boosting", "calibration", "segments")


def _instant(value: object) -> tuple[datetime, int]:
    # The Java runs record UTC instants to nanosecond precision.
    match = re.fullmatch(
        r"([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2})(?:\.([0-9]{1,9}))?Z",
        _text(value),
    )
    if match is None:
        raise ValueError("Invalid run timestamp")
    return datetime.fromisoformat(match[1]), int((match[2] or "").ljust(9, "0"))


def _seconds(value: object, measured: bool) -> None:
    # _document already rejects nonfinite numbers.
    if measured:
        _require(type(value) is float and value >= 0, "Invalid elapsed seconds")
    else:
        _require(value is None, "Unexpected timing for an unavailable model")


def _resources(name: str, data: _Doc, metrics: _Doc) -> None:
    keys = {"schema_version", "worker_peak_rss_bytes"}
    _require(_integer(data["schema_version"]) == 1, "Invalid resource version")
    _require(_integer(data["worker_peak_rss_bytes"], 1) < 2**63, "Invalid memory usage")
    if name == "boosting":
        _object(data, keys | {"folds"})
        _require(type(data["folds"]) is list, "Invalid resource folds")
        for record, fold in zip(data["folds"], metrics["folds"], strict=True):
            _object(record, {"fold_id", "fit_predict_seconds"})
            _require(record["fold_id"] == fold["fold_id"], "Resource date mismatch")
            timings = _object(record["fit_predict_seconds"], {"B2", "B3"})
            for model, seconds in timings.items():
                _seconds(seconds, fold["models"][model]["status"] == "ok")
    else:
        _object(data, keys | {"base_fit_seconds", "calibration_fit_seconds", "predict_seconds"})
        reason = metrics["calibration"]["reason"]
        fitted = reason not in ("empty_training", "one_class_training")
        _seconds(data["base_fit_seconds"], fitted)
        _seconds(data["predict_seconds"], fitted)
        _seconds(data["calibration_fit_seconds"], reason in (None, "nonpositive_slope"))


def _source(name: str, path: Path, metrics: _Doc | None) -> _Doc:
    run = _document(path / "run.json")
    keys = {"schema_version", "status", "started_at", "finished_at"}
    if name != "input":
        keys.add("java_version")
        _require(bool(_text(run["java_version"]).strip()), "Missing runtime version")
    if metrics is not None:
        keys.add("resources")
        _resources(name, run["resources"], metrics)
    _object(run, keys)
    _require(
        _integer(run["schema_version"]) == 1
        and run["status"] == "execution_finished"
        and _instant(run["started_at"]) <= _instant(run["finished_at"]),
        "Invalid source run",
    )
    manifest_hash = _file_sha256(path / "manifest.json")
    run_hash = _file_sha256(path / "run.json")
    return {
        "run_id": sha256((manifest_hash + run_hash).encode("ascii")).hexdigest(),
        "manifest_sha256": manifest_hash,
        "run_sha256": run_hash,
        "git_commit": None,
        "started_at": run["started_at"],
        "finished_at": run["finished_at"],
        "resources": run.get("resources"),
    }


def _selection(ranking: _Doc, calibration: _Doc) -> _Doc:
    comparison = ranking["comparison"]["decision"]
    correction = calibration["comparison"]["decision"]
    model = None
    if comparison == "insufficient_data":
        reason = "insufficient_ranking_data"
    elif comparison == "keep_B2":
        model, reason = "B2", "keep_B2"
    elif comparison == "B3_candidate":
        if correction == "insufficient_data":
            reason = "insufficient_calibration_data"
        elif correction == "keep_B3":
            model, reason = "B3", "keep_B3"
        elif correction == "calibrate_B3":
            model, reason = "B3_calibrated", "calibrate_B3"
        else:
            raise ValueError("Unexpected calibration decision")
    else:
        raise ValueError("Unexpected ranking decision")
    # Retain the recipe, never the coefficients fitted to the earlier calibration cohort.
    parameters = None
    if model is not None:
        parameters = (
            calibration["model_config"]
            if model == "B3_calibrated"
            else ranking["model_config"][model]
        )
    return {"model": model, "reason": reason, "parameters": parameters}


def _comparison(name: str, result: _Doc) -> _Doc:
    ranking = name == "ranking"
    evidence = result["comparison"]
    outcome = evidence["decision"]
    decision = "keep" if outcome in ("B3_candidate", "calibrate_B3") else "reject"
    return {
        "id": name,
        "source": "boosting" if ranking else "calibration",
        "hypothesis": (
            "Boosting improves average precision over logistic regression."
            if ranking
            else "A fixed increasing sigmoid improves log loss without worsening Brier score."
        ),
        "changed_component": "estimator" if ranking else "probability_calibration",
        "schedule": "expanding" if ranking else "frozen",
        "primary_metric": "average_precision" if ranking else "log_loss",
        "secondary_metrics": (
            ["roc_auc", "log_loss", "brier_score", "precision_at_q", "recall_at_q"]
            if ranking
            else ["brier_score"]
        ),
        "seed": evidence["bootstrap"]["seed"],
        "decision": "insufficient_data" if outcome == "insufficient_data" else decision,
        "limitations": "Paired intervals cover observed development dates only.",
        "result": result,
    }


def _diagnostic(segments: _Doc) -> _Doc:
    groups = [
        {
            "fold_id": fold["fold_id"],
            "dimension": group["dimension"],
            "segment": group["segment"],
            "rows": group["rows"],
            "positives": group["positives"],
            "reason": group["reason"],
            "average_precision": {
                name: data["metrics"]["average_precision"]["value"]
                for name, data in group["boosting"].items()
            },
            "mean_probability": {
                name: data["mean_probability"] for name, data in group["calibration"].items()
            },
        }
        for fold in segments["folds"]
        for group in fold["groups"]
        if group["rows"]
    ]
    usable = any(group["reason"] is None for group in groups)
    return {
        "id": "segments",
        "source": "segments",
        "hypothesis": "Forecast quality varies across customer histories.",
        "changed_component": "evaluation_group",
        "primary_metric": "average_precision",
        "secondary_metrics": ["mean_probability", "observed_rate"],
        "decision": "keep" if usable else "insufficient_data",
        "limitations": "Descriptive slices only. Groups overlap across dimensions.",
        "result": {
            "reference_time": segments["reference_time"],
            "large_threshold": segments["large_threshold"],
            "groups": groups,
        },
    }


def _journal(paths: dict[str, Path], commit: str) -> _Doc:
    _require(re.fullmatch("[0-9a-f]{40}", commit) is not None, "Invalid generator commit")
    source = paths["input"]
    metadata = _document(source / "manifest.json")
    ranking, calibration, segments = checked_results(
        source, paths["boosting"], paths["calibration"], paths["segments"]
    )
    resources = {"boosting": ranking, "calibration": calibration}
    sources = {key: _source(key, path, resources.get(key)) for key, path in paths.items()}
    return {
        "schema": "repeatlab-purchase-experiments-log",
        "schema_version": 1,
        "task_version": "purchase-experiments-v1",
        "generator_commit": commit,
        "data_hash": sources["input"]["manifest_sha256"],
        "data_status": metadata["data_status"],
        "feature_version": metadata["feature_version"],
        "feature_allowlist": metadata["feature_allowlist"],
        "horizon_days": metadata["horizon_days"],
        "sources": sources,
        "experiments": [
            _comparison("ranking", ranking),
            _comparison("calibration", calibration),
            _diagnostic(segments),
        ],
        "selection": _selection(ranking, calibration),
    }


def _publish(output: Path, log: _Doc) -> None:
    created = _CreatedFiles()
    try:
        path = output / "experiments.json"
        with created.create(path) as stream:
            stream.write(_json_line(log))
        receipt = {
            "protocol_version": 1,
            "sources": {
                name: {key: record[key] for key in ("manifest_sha256", "run_sha256")}
                for name, record in log["sources"].items()
            },
            "generator_commit": log["generator_commit"],
            "artifacts": {"experiments.json": _file_sha256(path)},
        }
        created.write_json(output / "receipt.json", receipt)
    except BaseException:
        created.discard()
        raise


def main(arguments: list[str] | None = None) -> int:
    parser = _ArgumentParser(description=__doc__, allow_abbrev=False)
    for name in (*_NAMES, "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--git-commit", required=True)
    options = parser.parse_args(arguments)
    try:
        paths = {name: getattr(options, name) for name in _NAMES}
        output = options.output.resolve()
        if any(output.is_relative_to(path.resolve()) for path in paths.values()):
            raise ValueError("Output overlaps an input")
        _publish(output, _journal(paths, options.git_commit))
    except (Exception, KeyboardInterrupt):
        print("Experiment verification or publication failed", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
