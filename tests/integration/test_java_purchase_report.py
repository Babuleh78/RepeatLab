"""Run a synthetic workbook through the packaged commands and check the final report."""

import argparse
import json
import os
import shutil
import subprocess
from pathlib import Path
from statistics import mean

import pytest
from test_java_analytics import records
from test_java_analytics_report import WORKBOOK, cli, report
from test_java_cohorts import document, sha256
from test_java_ingestion import ROOT
from test_java_purchase_holdout import DATES, DEC, EVENTS, OCT, SEP, A, _evaluate, _freeze, _hashes
from test_java_purchase_train import COMMIT, MARKER, _evidence, _train

type Options = dict[str, Path | str]


def _prepare(root: Path, commit: str, *, boundary_error: bool) -> None:
    root.mkdir()
    # September, October and November have respectively 1/2, 2/3 and 1/3 repeat buyers.
    events = [*EVENTS, ("SECOND-RETURN", "P", "1", OCT, "2", A)]
    if boundary_error:
        # A zero quantity exactly at the exclusive end affects only a later evaluation.
        events.append(("BROKEN", "P", "0", DEC, "1", A))
    panel, journal = _evidence(root, weak_year=2020, extra_rows=events, commit=commit)
    dates = document(root / "dates.json")
    raw, model, frozen = root / "raw", root / "model", root / "frozen"
    analytics = report(
        raw,
        root / "analytics",
        start=dates["observed_from"],
        end=dates["observed_until"],
        source="synthetic",
        retrieved="2023-12-01",
    )
    assert analytics.returncode == 0, analytics.stderr
    _train(panel, journal, model, 0, commit=commit)
    calendar = root / "calendar.json"
    calendar.write_text(
        json.dumps(
            {"schema_version": 1, "observed_from": dates["observed_from"], "snapshot_times": DATES}
        ),
        encoding="utf-8",
    )
    _freeze(model, raw, frozen, 0, calendar=calendar)
    pin = sha256(frozen / "manifest.json")
    (root / "frozen.sha256").write_text(pin + "\n", encoding="ascii")
    _evaluate(raw, frozen, root / "holdout", 0, version=pin)


def _options(root: Path) -> Options:
    return {
        "analytics": root / "analytics",
        "input": root / "panel",
        "boosting": root / "boosting",
        "calibration": root / "calibration",
        "segments": root / "groups",
        "experiments": root / "experiments",
        "model": root / "model",
        "frozen": root / "frozen",
        "frozen-version": (root / "frozen.sha256").read_text(encoding="ascii").strip(),
        "holdout": root / "holdout",
    }


def _run(options: Options, output: Path, expected: int) -> None:
    before = _hashes(output) if output.exists() else None
    args = [arg for name, value in options.items() for arg in (f"--{name}", value)]
    result = cli("purchase-report", *args, "--output", output)
    diagnostics = result.stdout + result.stderr
    assert result.returncode == expected, diagnostics
    if output.exists():
        diagnostics += "".join(p.read_text(encoding="utf-8") for p in output.iterdir())
    for marker in (MARKER, WORKBOOK, "synthetic-inputs", "SECOND-RETURN", "A2019-1-0"):
        assert marker not in diagnostics
    if before is not None:
        assert _hashes(output) == before
    elif expected == 64:
        assert not output.exists()
    elif expected == 1:
        assert set(_hashes(output)) == {"fatal.json"}
        assert document(output / "fatal.json")["status"] == "failed"
    else:
        assert set(_hashes(output)) == {"report.json", "report.html", "manifest.json", "run.json"}
        status = "quarantined" if expected == 2 else "ok"
        assert document(output / "manifest.json")["data_status"] == status
        assert document(output / "report.json")["data_status"] == status


def _example(destination: Path, commit: str, *, boundary_error: bool = False) -> Path:
    destination.mkdir(parents=True)
    root = destination / "synthetic-inputs"
    _prepare(root, commit, boundary_error=boundary_error)
    _run(_options(root), destination / "report", 0)
    return root


@pytest.fixture(scope="module")
def example(tmp_path_factory: pytest.TempPathFactory) -> Path:
    return _example(tmp_path_factory.mktemp("demo") / "example", COMMIT, boundary_error=True)


def test_manifests_bind_each_source_and_the_separate_pin(example: Path) -> None:
    output = example.parent / "report"
    manifest = document(output / "manifest.json")
    assert manifest["schema"] == "repeatlab-purchase-report-manifest"
    assert manifest["status"] == "completed" and manifest["source_kind"] == "synthetic"
    assert document(output / "run.json")["status"] == "execution_finished"
    options = _options(example)
    assert (
        manifest["frozen_version"]
        == options.pop("frozen-version")
        == sha256(example / "frozen/manifest.json")
    )
    assert manifest["model_version"] == sha256(example / "model/model.json")
    assert manifest["inputs"].keys() == options.keys()
    for name, folder in options.items():
        source = manifest["inputs"][name]
        assert source["manifest_sha256"] == sha256(Path(folder) / "manifest.json")
        assert source["run_sha256"] == sha256(Path(folder) / "run.json")
    assert manifest["artifacts"] == {n: sha256(output / n) for n in ("report.html", "report.json")}


def test_only_aggregate_results_and_measured_resources_are_reported(example: Path) -> None:
    output = example.parent / "report"
    data = document(output / "report.json")
    assert (data["schema"], data["schema_version"]) == ("repeatlab-purchase-report", 1)
    assert data["source_kind"] == "synthetic"
    html = (output / "report.html").read_text(encoding="utf-8")
    assert "Синтетический пример" in html and "<table" in html
    assert "<script" not in html and "https:" not in html
    assert all(stamp[:10] in html for stamp in DATES)
    assert data["data_card"]["counts"]["sale_orders"] == 621
    assert data["training"]["model"] == "B3" and not data["training"]["calibrated"]
    assert data["training"]["training_rows"] == 450
    assert data["training"]["training_positives"] == 171
    log = document(example / "experiments/experiments.json")
    assert {e["id"]: e["decision"] for e in data["experiments"]} == {
        e["id"]: e["decision"] for e in log["experiments"]
    }
    assert len(data["segments"]["groups"]) == 27
    resources = {r["stage"]: r for r in data["resources"]}
    assert resources.keys() == _options(example).keys() - {"frozen-version"}
    cost = document(example / "model/run.json")["resources"]
    assert resources["model"]["fit_seconds"] == cost["fit_seconds"]
    assert resources["model"]["worker_peak_rss_bytes"] == cost["worker_peak_rss_bytes"]

    for section, stage in (
        ("development", "boosting"),
        ("calibration", "calibration"),
        ("holdout", "holdout"),
    ):
        metrics = document(example / stage / "metrics.json")
        for model, result in metrics["macro"].items():
            for key in ("average_precision", "brier_score", "roc_auc", "log_loss"):
                assert data[section]["macro"][model][key] == result["metrics"][key]["mean"]


def test_holdout_dates_match_predictions_and_saved_evaluation(example: Path) -> None:
    result = document(example.parent / "report/report.json")["holdout"]
    metrics = document(example / "holdout/metrics.json")
    scores = records(example / "frozen/predictions.jsonl")
    for date, n, hits, fold, saved in zip(
        DATES, (2, 3, 3), (1, 2, 1), result["folds"], metrics["folds"], strict=True
    ):
        assert fold["fold_id"] == date == saved["fold_id"]
        assert (fold["validation_rows"], fold["validation_positives"]) == (n, hits)
        assert fold["prevalence"] == pytest.approx(hits / n)
        predicted = mean(row["p_purchase"] for row in scores if row["snapshot_time"] == date)
        assert fold["history_coverage"] == [7, 30, 90, 180]
        assert fold["warnings"] == []
        assert fold["mean_prediction"] == pytest.approx(predicted)
        assert fold["prediction_minus_prevalence"] == pytest.approx(predicted - hits / n)
        assert (
            fold["models"]["B3"]["average_precision"]
            == (saved["models"]["B3"]["metrics"]["average_precision"]["value"])
        )
    assert result["comparison"]["mean_delta_ap"] == pytest.approx(-1 / 36)
    assert result["comparison"]["lower"] is result["comparison"]["upper"] is None
    for key in ("mean_log_loss_gain", "mean_brier_gain"):
        assert result["probability_gains"][key] == metrics["probability_gains"][key]


def test_repeated_reporting_preserves_all_inputs_and_existing_output(
    example: Path, tmp_path: Path
) -> None:
    def snapshot() -> dict[Path, str]:
        return {p: sha256(p) for p in example.rglob("*") if p.is_file()}

    before = snapshot()
    output = tmp_path / "new"
    _run(_options(example), output, 0)
    for name in ("report.html", "report.json", "manifest.json"):
        assert sha256(output / name) == sha256(example.parent / "report" / name)
    _run(_options(example), output, 1)
    assert snapshot() == before


def test_quarantine_only_in_the_last_outcome_is_visible(example: Path, tmp_path: Path) -> None:
    calendar = tmp_path / "calendar.json"
    dates = document(example / "calendar.json")
    dates["snapshot_times"] = [SEP, OCT, DEC]
    calendar.write_text(json.dumps(dates), encoding="utf-8")
    raw, frozen, holdout = example / "raw", tmp_path / "frozen", tmp_path / "holdout"
    _freeze(example / "model", raw, frozen, 0, calendar=calendar)
    pin = sha256(frozen / "manifest.json")
    _evaluate(raw, frozen, holdout, 2, version=pin, until="2023-12-31T00:00:00")
    options = _options(example)
    options.update({"frozen": frozen, "frozen-version": pin, "holdout": holdout})
    _run(options, tmp_path / "report", 2)
    folds = document(tmp_path / "report/report.json")["holdout"]["folds"]
    assert [f["quarantined_target_invoices"] for f in folds] == [0, 0, 1]


@pytest.mark.parametrize(
    "change", ["missing", "pin", "run", "predictions", "segments", "workbook", "metrics"]
)
def test_invalid_or_incompatible_inputs_leave_only_a_diagnostic(
    example: Path, tmp_path: Path, change: str
) -> None:
    options = _options(example)
    if change == "missing":
        options["calibration"] = tmp_path / "missing"
    elif change == "pin":
        options["frozen-version"] = "0" * 64
    elif change in ("run", "predictions", "segments"):
        folder, name = {
            "run": ("boosting", "run.json"),
            "predictions": ("frozen", "predictions.jsonl"),
            "segments": ("segments", "segments.json"),
        }[change]
        copy = shutil.copytree(Path(options[folder]), tmp_path / folder)
        with (copy / name).open("ab") as stream:
            stream.write(b"\n")
        options[folder] = copy
    else:
        folder = "analytics" if change == "workbook" else "holdout"
        copy = shutil.copytree(example / folder, tmp_path / folder)
        marker = copy / "manifest.json"
        manifest = document(marker)
        if change == "workbook":
            manifest["input"]["manifest_sha256"] = "0" * 64
        else:
            path = copy / "metrics.json"
            metrics = document(path)
            metrics["comparison"]["mean_delta_ap"] = 0.25
            path.write_text(json.dumps(metrics), encoding="utf-8")
            manifest["artifacts"][path.name] = sha256(path)
        marker.write_text(json.dumps(manifest), encoding="utf-8")
        options[folder] = copy
    _run(options, tmp_path / "rejected", 1)


@pytest.mark.parametrize("change", ["empty", "customer", "label", "window", "constant_ap"])
def test_rehashed_outcomes_must_match_the_frozen_batch(
    example: Path, tmp_path: Path, change: str
) -> None:
    holdout = shutil.copytree(example / "holdout", tmp_path / "holdout")
    if change == "constant_ap":
        artifact = holdout / "metrics.json"
        stats = document(artifact)
        folds = stats["folds"]
        folds[0]["models"]["B0"]["metrics"]["average_precision"]["value"] = 0.25
        stats["macro"]["B0"]["metrics"]["average_precision"]["mean"] = mean(
            fold["models"]["B0"]["metrics"]["average_precision"]["value"] for fold in folds
        )
        artifact.write_text(json.dumps(stats), encoding="utf-8")
    else:
        artifact = holdout / "labels.jsonl"
        labels = records(artifact)
        if change == "empty":
            labels.clear()
        elif change == "customer":
            labels[0]["customer_id"] = MARKER + "-unmatched"
        elif change == "label":
            labels[0]["label"] = 1 - labels[0]["label"]
        else:
            labels[0]["label_end"] = DEC
        artifact.write_text("".join(json.dumps(row) + "\n" for row in labels), encoding="utf-8")
    marker = holdout / "manifest.json"
    manifest = document(marker)
    manifest["artifacts"][artifact.name] = sha256(artifact)
    marker.write_text(json.dumps(manifest), encoding="utf-8")
    _run({**_options(example), "holdout": holdout}, tmp_path / "rejected", 1)


def test_missing_stage_argument_is_a_usage_error(example: Path, tmp_path: Path) -> None:
    options = _options(example)
    del options["segments"]
    _run(options, tmp_path / "unused", 64)


@pytest.mark.parametrize("kind", ["directory", "link", "fifo"])
def test_report_members_must_be_regular_files(example: Path, tmp_path: Path, kind: str) -> None:
    holdout = shutil.copytree(example / "holdout", tmp_path / "holdout")
    path = holdout / "labels.jsonl"
    original = path.rename(tmp_path / path.name)
    if kind == "directory":
        path.mkdir()
    elif kind == "link":
        try:
            path.symlink_to(original)
        except OSError:
            pytest.skip("creating symlinks requires host permission")
    else:
        make_fifo = getattr(os, "mkfifo", None)
        if make_fifo is None:
            pytest.skip("POSIX named pipe")
        make_fifo(path)
    _run({**_options(example), "holdout": holdout}, tmp_path / "rejected", 1)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    destination: Path = parser.parse_args().output
    if destination.exists():
        parser.error("--output must be a new directory")
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    _example(destination, commit)
    print(destination / "report/report.html")
