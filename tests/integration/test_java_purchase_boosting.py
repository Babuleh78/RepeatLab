"""Verify the boosting experiment and its separate execution measurements."""

import sys
from pathlib import Path

from test_java_analytics import records
from test_java_analytics_report import cli
from test_java_cohorts import document, sha256
from test_java_purchase_baselines import build_input
from test_java_purchase_models import build_panel, run_models


def run_boosting(panel: Path, output: Path, code: int) -> None:
    result = cli(
        "purchase-boosting", "--input", panel, "--python", sys.executable, "--output", output
    )
    assert result.returncode == code, result.stderr
    assert "private-test-marker" not in result.stderr + result.stdout


def test_joint_results_match_previous_models_and_bind_resources_to_dates(tmp_path: Path) -> None:
    panel = build_panel(tmp_path / "source", "demo-A")
    prior, output = tmp_path / "models", tmp_path / "boosting"
    run_models(panel, prior, 0)
    run_boosting(panel, output, 0)
    assert {f.name for f in output.iterdir()} == {
        "predictions.jsonl",
        "metrics.json",
        "manifest.json",
        "run.json",
    }
    manifest = document(output / "manifest.json")
    assert manifest["schema"] == "repeatlab-purchase-boosting"
    assert manifest["models"] == ["B0", "B1", "B2", "B3"]
    assert manifest["input"]["manifest_sha256"] == sha256(panel / "manifest.json")
    assert manifest["artifacts"] == {
        n: sha256(output / n) for n in ("predictions.jsonl", "metrics.json")
    }
    rows = records(output / "predictions.jsonl")
    assert [row for row in rows if row["model_version"] != "B3"] == records(
        prior / "predictions.jsonl"
    )
    tree = [row for row in rows if row["model_version"] == "B3"]
    # Two training rows cannot split with a minimum leaf size of twenty.
    assert len(tree) == 2 and all(r["p_purchase"] == r["score"] == 0.5 for r in tree)
    metrics = document(output / "metrics.json")
    assert metrics["comparison"]["decision"] == "insufficient_data"
    assert metrics["paired_ap"]["B3-B2"]["defined_folds"] == 1
    previous = document(prior / "metrics.json")
    resources = document(output / "run.json")["resources"]
    assert resources["worker_peak_rss_bytes"] > 0
    for fold, ref, sample in zip(
        metrics["folds"], previous["folds"], resources["folds"], strict=True
    ):
        assert fold["fold_id"] == ref["fold_id"] == sample["fold_id"]
        assert {k: fold["models"][k] for k in ("B0", "B1", "B2")} == ref["models"]
        for model in ("B2", "B3"):
            duration = sample["fit_predict_seconds"][model]
            if fold["models"][model]["status"] == "ok":
                assert duration >= 0
            else:
                assert duration is None

    hashes = {f.name: sha256(f) for f in output.iterdir()}
    run_boosting(panel, output, 1)
    assert {f.name: sha256(f) for f in output.iterdir()} == hashes


def test_quarantine_and_damaged_input(tmp_path: Path) -> None:
    panel = build_input(tmp_path / "source", "demo-A")
    good = tmp_path / "good"
    run_boosting(panel, good, 2)
    assert document(good / "manifest.json")["data_status"] == "quarantined"
    with (panel / "features.jsonl").open("ab") as stream:
        stream.write(b"\n")
    bad = tmp_path / "bad"
    run_boosting(panel, bad, 1)
    assert {f.name for f in bad.iterdir()} == {"fatal.json"}
    assert document(bad / "fatal.json")["stage"] == "development_validation"
