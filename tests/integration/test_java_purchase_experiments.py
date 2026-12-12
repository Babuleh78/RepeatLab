"""Check the experiment journal using only synthetic inputs and the packaged CLI."""

import json
import shutil
import sys
from pathlib import Path

import pytest
import test_java_purchase_segments as segment_tests
from test_java_analytics_report import WORKBOOK, cli
from test_java_cohorts import document, sha256
from test_java_development_dataset import APR, FEB, JAN, MAR, MAY, calendar, run_dataset
from test_java_purchase_baselines import build_input
from test_java_purchase_boosting import run_boosting
from test_java_purchase_calibration import calibrate
from test_java_purchase_segments import Runs, segments

runs = segment_tests.runs
COMMIT = "abcd" * 10
type Sources = dict[str, Path]


def _sources(inputs: Runs, target: Path, code: int = 0, reference: str = FEB) -> Sources:
    segments(inputs, target, code, reference)
    return {
        "input": inputs.panel,
        "boosting": inputs.boosting,
        "calibration": inputs.calibration,
        "segments": target,
    }


@pytest.fixture(scope="module")
def sources(runs: Runs, tmp_path_factory: pytest.TempPathFactory) -> Sources:
    return _sources(runs, tmp_path_factory.mktemp("reports") / "segments")


def _run(sources: Sources, output: Path, expected: int, commit: str = COMMIT) -> None:
    result = cli(
        "purchase-experiments",
        "--input",
        sources["input"],
        "--boosting",
        sources["boosting"],
        "--calibration",
        sources["calibration"],
        "--segments",
        sources["segments"],
        "--python",
        sys.executable,
        "--git-commit",
        commit,
        "--output",
        output,
    )
    assert result.returncode == expected, result.stderr
    contents = result.stdout + result.stderr
    if output.exists():
        contents += "".join(p.read_text(encoding="utf-8") for p in output.iterdir())
    for marker in ("private-test-marker", WORKBOOK, output.parent.name, "demo-A", "demo-B"):
        assert marker not in contents


def _reject(sources: Sources, output: Path) -> None:
    _run(sources, output, 1)
    assert {p.name for p in output.iterdir()} == {"fatal.json"}
    assert document(output / "fatal.json")["status"] == "failed"


def test_journal_keeps_provenance_and_withholds_selection_without_june_ap(
    sources: Sources, tmp_path: Path
) -> None:
    output = tmp_path / "output"
    _run(sources, output, 0)
    hashes = {p.name: sha256(p) for p in output.iterdir()}
    assert set(hashes) == {"manifest.json", "run.json", "experiments.json", "report.html"}
    manifest = document(output / "manifest.json")
    assert manifest["schema"] == "repeatlab-purchase-experiments"
    assert manifest["artifacts"] == {n: hashes[n] for n in ("experiments.json", "report.html")}
    assert document(output / "run.json")["status"] == "execution_finished"
    report = document(output / "experiments.json")
    assert report["schema"] == "repeatlab-purchase-experiments-log"
    assert report["schema_version"] == 1 and report["generator_commit"] == COMMIT
    assert report["sources"].keys() == sources.keys()
    for name, folder in sources.items():
        source = report["sources"][name]
        original = document(folder / "run.json")
        assert source["git_commit"] is None
        for field in ("started_at", "finished_at"):
            assert source[field] == original[field]
        for field, file in (("manifest_sha256", "manifest.json"), ("run_sha256", "run.json")):
            assert source[field] == manifest[name][field] == sha256(folder / file)

    decisions = {e["id"]: e["decision"] for e in report["experiments"]}
    assert decisions.keys() == {"ranking", "calibration", "segments"}
    assert decisions["ranking"] == "insufficient_data"
    selection = report["selection"]
    assert selection["model"] is selection["parameters"] is None
    assert selection["reason"]
    html = (output / "report.html").read_text(encoding="utf-8")
    assert "<table" in html and all(model in html for model in ("B0", "B1", "B2", "B3"))
    assert "<script" not in html and "https:" not in html
    _run(sources, output, 1)
    assert hashes == {p.name: sha256(p) for p in output.iterdir()}


def test_three_comparable_dates_select_the_calibrated_model(runs: Runs, tmp_path: Path) -> None:
    # March 4 follows the end of the February calibration horizon.
    first_date = "2021-03-04T00:00:00"
    dates = calendar(
        tmp_path / "dates.json",
        observed_from="2020-07-01T00:00:00",
        observed_until="2021-07-01T00:00:00",
        snapshot_times=[JAN, FEB, MAR, first_date, APR, MAY],
        validation_times=[first_date, APR, MAY],
    )
    inputs = Runs(tmp_path / "panel", tmp_path / "boosting", tmp_path / "calibration")
    run_dataset(runs.panel.parent / "raw", dates, inputs.panel, expected_code=0)
    run_boosting(inputs.panel, inputs.boosting, 0)
    calibrate(inputs.panel, inputs.calibration, FEB, 0)
    ranking = document(inputs.boosting / "metrics.json")
    calibration = document(inputs.calibration / "metrics.json")
    assert ranking["comparison"]["decision"] == "B3_candidate"
    assert calibration["comparison"]["decision"] == "calibrate_B3"
    output = tmp_path / "output"
    _run(_sources(inputs, tmp_path / "segments"), output, 0)
    selection = document(output / "experiments.json")["selection"]
    assert selection["model"] == "B3_calibrated"
    assert selection["parameters"] == calibration["model_config"]


def test_quarantine_propagates_even_without_training(tmp_path: Path) -> None:
    panel = build_input(tmp_path / "source", "demo-A")
    inputs = Runs(panel, tmp_path / "boosting", tmp_path / "calibration")
    run_boosting(panel, inputs.boosting, 2)
    calibrate(panel, inputs.calibration, JAN, 2)
    output = tmp_path / "output"
    _run(_sources(inputs, tmp_path / "segments", 2, JAN), output, 2)
    assert document(output / "manifest.json")["data_status"] == "quarantined"
    assert document(output / "experiments.json")["selection"]["model"] is None


@pytest.mark.parametrize("family", ["boosting", "calibration"])
def test_forged_comparison_with_all_updated_links_is_rejected(
    sources: Sources, tmp_path: Path, family: str
) -> None:
    changed = shutil.copytree(sources[family], tmp_path / family)
    path = changed / "metrics.json"
    metrics = document(path)
    if family == "boosting":
        metrics["comparison"].update(decision="B3_candidate", reason="criteria_met")
    else:
        metrics["comparison"]["bootstrap"]["lower"] -= 0.1
    path.write_text(json.dumps(metrics), encoding="utf-8")
    marker = changed / "manifest.json"
    manifest = document(marker)
    manifest["artifacts"][path.name] = sha256(path)
    marker.write_text(json.dumps(manifest), encoding="utf-8")
    groups = shutil.copytree(sources["segments"], tmp_path / "segments")
    links = document(groups / "manifest.json")
    links[family] = {"artifacts": manifest["artifacts"], "manifest_sha256": sha256(marker)}
    (groups / "manifest.json").write_text(json.dumps(links), encoding="utf-8")
    _reject({**sources, family: changed, "segments": groups}, tmp_path / "bad")


def test_segment_summary_must_match_both_saved_runs(sources: Sources, tmp_path: Path) -> None:
    changed = shutil.copytree(sources["segments"], tmp_path / "segments")
    inputs = {**sources, "segments": changed}
    marker = changed / "manifest.json"
    manifest = document(marker)
    manifest["boosting"]["manifest_sha256"] = sha256(sources["calibration"] / "manifest.json")
    marker.write_text(json.dumps(manifest), encoding="utf-8")
    _reject(inputs, tmp_path / "mixed")

    manifest = document(sources["segments"] / "manifest.json")
    path = changed / "segments.json"
    report = document(path)
    multiple = next(g for g in report["macro"] if g["segment"] == "multiple")
    multiple["boosting"]["B0"]["metrics"]["average_precision"]["mean"] = 0.9
    path.write_text(json.dumps(report), encoding="utf-8")
    manifest["artifacts"][path.name] = sha256(path)
    marker.write_text(json.dumps(manifest), encoding="utf-8")
    _reject(inputs, tmp_path / "tampered")


@pytest.mark.parametrize("family", ["boosting", "calibration"])
def test_invalid_resource_measurements_are_rejected(
    sources: Sources, tmp_path: Path, family: str
) -> None:
    changed = shutil.copytree(sources[family], tmp_path / family)
    path = changed / "run.json"
    run = document(path)
    if family == "boosting":
        run["resources"]["folds"][0]["fold_id"] = MAY
    else:
        run["resources"]["predict_seconds"] = -1
    path.write_text(json.dumps(run), encoding="utf-8")
    _reject({**sources, family: changed}, tmp_path / "invalid")


def test_malformed_generator_commit_is_rejected(sources: Sources, tmp_path: Path) -> None:
    output = tmp_path / "bad"
    _run(sources, output, 64, "private-test-marker")
    assert not output.exists()


def test_linked_source_log_is_rejected_even_for_identical_content(
    sources: Sources, tmp_path: Path
) -> None:
    original = sources["segments"]
    changed = shutil.copytree(
        original, tmp_path / "segments", ignore=shutil.ignore_patterns("run.json")
    )
    try:
        (changed / "run.json").symlink_to(original / "run.json")
    except OSError as error:
        if getattr(error, "winerror", None) in (5, 1314):
            pytest.skip("creating symlinks requires host permission")
        raise
    _reject({**sources, "segments": changed}, tmp_path / "linked")
