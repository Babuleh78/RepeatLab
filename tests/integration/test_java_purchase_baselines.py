"""Exercise the published Java command with synthetic development datasets."""

import json
import sys
from pathlib import Path

from test_java_analytics import records
from test_java_analytics_report import cli, ingest
from test_java_cohorts import document, sha256
from test_java_development_dataset import JAN, MAR, START, calendar, run_dataset


def build_input(parent: Path, future_customer: str) -> Path:
    parent.mkdir()
    raw = ingest(
        parent,
        [
            ("OPEN-A", "P", "1", START, "1", "demo-A"),
            ("OPEN-B", "P", "1", START, "1", "demo-B"),
            ("SECOND-A", "P", "1", JAN, "1", "demo-A"),
            ("RECENT-B", "P", "1", "2021-02-28", "1", "demo-B"),
            ("AFTER-CUTOFF", "P", "1", "2021-03-05", "1", future_customer),
            ("UNDATED", "P", "1", "bad-date", "1", "private-test-marker"),
        ],
    )
    dates = calendar(parent / "dates.json", snapshot_times=[JAN, MAR], validation_times=[MAR])
    panel = parent / "development"
    run_dataset(raw, dates, panel, expected_code=2)
    return panel


def evaluate(panel: Path, output: Path, expected_code: int) -> None:
    result = cli(
        "purchase-baselines", "--input", panel, "--python", sys.executable, "--output", output
    )
    assert result.returncode == expected_code, result.stderr
    assert "private-test-marker" not in result.stderr + result.stdout


def test_future_purchase_changes_evaluation_only(tmp_path: Path) -> None:
    outputs = []
    for customer in ("demo-A", "demo-B"):
        panel = build_input(tmp_path / customer, customer)
        output = panel.parent / "baselines"
        evaluate(panel, output, 2)
        outputs.append(output)
        assert {file.name for file in output.iterdir()} == {
            "manifest.json",
            "run.json",
            "predictions.jsonl",
            "metrics.json",
        }
        manifest = document(output / "manifest.json")
        assert manifest["input"]["manifest_sha256"] == sha256(panel / "manifest.json")
        assert manifest["artifacts"] == {
            name: sha256(output / name) for name in ("metrics.json", "predictions.jsonl")
        }
        assert manifest["data_status"] == "quarantined"
        assert manifest["engine"] == {"name": "scikit-learn", "version": "1.9.1"}
        evaluate(panel, output, 1)

    before, after = outputs
    assert (before / "predictions.jsonl").read_bytes() == (after / "predictions.jsonl").read_bytes()
    predictions = records(before / "predictions.jsonl")
    assert len(predictions) == 4
    assert {p["p_purchase"] for p in predictions if p["model_version"] == "B0"} == {0.5}
    ranks = {p["customer_id"]: p for p in predictions if p["model_version"] == "B1"}
    assert ranks["demo-B"]["score"] > ranks["demo-A"]["score"]
    assert all(p["p_purchase"] is None for p in ranks.values())
    assert [
        document(output / "metrics.json")["macro"]["B1"]["metrics"]["average_precision"]["mean"]
        for output in outputs
    ] == [0.5, 1.0]


def test_corrupt_and_rehashed_incomplete_memberships_fail_closed(tmp_path: Path) -> None:
    panel = build_input(tmp_path / "source", "demo-A")
    split = panel / "split_manifest.jsonl"
    split.write_bytes(b"".join(split.read_bytes().splitlines(keepends=True)[1:]))
    for valid_hash in (False, True):
        if valid_hash:
            marker = panel / "manifest.json"
            manifest = document(marker)
            manifest["artifacts"][split.name] = sha256(split)
            marker.write_text(json.dumps(manifest), encoding="utf-8")
        output = tmp_path / f"result-{valid_hash}"
        evaluate(panel, output, 1)
        assert {p.name for p in output.iterdir()} == {"fatal.json"}
        stage = "evaluation" if valid_hash else "development_validation"
        assert document(output / "fatal.json")["stage"] == stage
