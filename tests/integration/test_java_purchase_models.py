"""Verify the model comparison through the packaged Java command."""

import json
import sys
from pathlib import Path

from test_java_analytics import records
from test_java_analytics_report import cli, ingest
from test_java_cohorts import document, sha256
from test_java_development_dataset import JAN, MAR, calendar, run_dataset
from test_java_purchase_baselines import build_input, evaluate


def build_panel(parent: Path, future_customer: str) -> Path:
    parent.mkdir()
    raw = ingest(
        parent,
        [
            ("OPEN-A", "P", "2", "2020-12-30", "1.25", "demo-A"),
            ("OPEN-B", "P", "1", "2020-12-02", "1.00", "demo-B"),
            ("SECOND-A", "P", "2", JAN, "1.25", "demo-A"),
            ("RECENT-B", "P", "1", "2021-02-28", "1.00", "demo-B"),
            ("NEXT", "P", "1", "2021-03-05", "1.00", future_customer),
        ],
    )
    dates = calendar(parent / "dates.json", snapshot_times=[JAN, MAR], validation_times=[JAN, MAR])
    panel = parent / "development"
    run_dataset(raw, dates, panel, expected_code=0)
    return panel


def run_models(panel: Path, output: Path, code: int) -> None:
    result = cli(
        "purchase-models", "--input", panel, "--python", sys.executable, "--output", output
    )
    assert result.returncode == code, result.stderr
    assert "private-test-marker" not in result.stdout + result.stderr


def test_comparison_reproduces_baselines_and_isolates_future_outcomes(tmp_path: Path) -> None:
    outputs = []
    for customer in ("demo-A", "new-buyer"):
        panel = build_panel(tmp_path / customer, customer)
        output = panel.parent / "models"
        run_models(panel, output, 0)
        outputs.append(output)
        assert {file.name for file in output.iterdir()} == {
            "manifest.json",
            "run.json",
            "predictions.jsonl",
            "metrics.json",
        }
        marker = document(output / "manifest.json")
        assert marker["schema"] == "repeatlab-purchase-models"
        assert marker["models"] == ["B0", "B1", "B2"]
        assert marker["input"]["manifest_sha256"] == sha256(panel / "manifest.json")
        assert marker["artifacts"] == {
            name: sha256(output / name) for name in ("metrics.json", "predictions.jsonl")
        }
        rows = records(output / "predictions.jsonl")
        predicted = [row for row in rows if row["model_version"] == "B2"]
        assert len(predicted) == 2 and {p["snapshot_time"] for p in predicted} == {MAR}
        assert len({p["score"] for p in predicted}) == 2
        assert all(0 <= p["p_purchase"] == p["score"] <= 1 for p in predicted)
        reference = panel.parent / "baselines"
        evaluate(panel, reference, 0)
        assert [p for p in rows if p["model_version"] != "B2"] == records(
            reference / "predictions.jsonl"
        )
        folds = document(output / "metrics.json")["folds"]
        assert folds[0]["models"]["B2"]["reason"] == "empty_training"
        for ref, actual in zip(document(reference / "metrics.json")["folds"], folds, strict=True):
            assert {k: actual["models"][k] for k in ("B0", "B1")} == ref["models"]
        run_models(panel, output, 1)

    before, after = outputs
    assert (before / "predictions.jsonl").read_bytes() == (after / "predictions.jsonl").read_bytes()
    assert [
        document(out / "metrics.json")["paired_ap"]["B2-B1"]["defined_folds"] for out in outputs
    ] == [1, 0]


def test_inherited_quarantine_and_rehashed_extra_feature(tmp_path: Path) -> None:
    panel = build_input(tmp_path / "source", "demo-A")
    good = tmp_path / "good"
    run_models(panel, good, 2)
    assert document(good / "manifest.json")["data_status"] == "quarantined"

    features = panel / "features.jsonl"
    rows = records(features)
    rows[0]["future_purchase"] = 1
    features.write_text("".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8")
    manifest = document(panel / "manifest.json")
    manifest["artifacts"][features.name] = sha256(features)
    (panel / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
    bad = tmp_path / "bad"
    run_models(panel, bad, 1)
    assert {file.name for file in bad.iterdir()} == {"fatal.json"}
    assert document(bad / "fatal.json")["stage"] == "evaluation"
