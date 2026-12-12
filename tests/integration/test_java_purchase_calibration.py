"""Verify the frozen B3 pair, its calibration period and the published reliability plot."""

import sys
from pathlib import Path

from test_java_analytics import records
from test_java_analytics_report import cli, ingest
from test_java_cohorts import document, sha256
from test_java_development_dataset import APR, FEB, JAN, MAR, MAY, calendar, run_dataset
from test_java_purchase_baselines import build_input

JUN = "2021-06-01T00:00:00"


def calibrate(panel: Path, output: Path, time: str, expected: int) -> None:
    result = cli(
        "purchase-calibration",
        "--calibration-time",
        time,
        "--python",
        sys.executable,
        "--input",
        panel,
        "--output",
        output,
    )
    assert result.returncode == expected, result.stderr
    assert "private-test-marker" not in result.stderr + result.stdout


def test_frozen_predictions_and_reliability_plot(tmp_path: Path) -> None:
    rows = []
    for i in range(60):
        days = ["2020-12-31" if i < 30 else "2020-12-02"]
        if i < 30:
            days.extend(["2021-01-27", "2021-03-30"])
        if i < 24 or 30 <= i < 36:
            days.append("2021-02-05")
        for day in days:
            rows.append((f"S{i}-{day}", "P", "1", day, "1", f"private-test-marker-{i}"))
    raw = ingest(tmp_path, rows)
    dates = calendar(
        tmp_path / "calendar.json",
        observed_until="2021-07-01T00:00:00",
        snapshot_times=[JAN, FEB, MAR, APR, MAY, JUN],
        validation_times=[APR, MAY, JUN],
    )
    panel, output = tmp_path / "panel", tmp_path / "result"
    run_dataset(raw, dates, panel, expected_code=0)
    calibrate(panel, output, FEB, 0)
    marker = document(output / "manifest.json")
    assert marker["schema"] == "repeatlab-purchase-calibration"
    assert marker["calibration_time"] == FEB
    assert marker["models"] == ["B3", "B3_calibrated"]
    assert marker["input"]["manifest_sha256"] == sha256(panel / "manifest.json")
    assert marker["artifacts"] == {
        name: sha256(output / name)
        for name in ("metrics.json", "predictions.jsonl", "calibration.html")
    }
    metrics = document(output / "metrics.json")
    assert metrics["calibration"]["train_rows"] == metrics["calibration"]["rows"] == 60
    assert metrics["calibration"]["slope"] > 0
    assert metrics["comparison"]["bootstrap"]["defined"] == 2000
    predictions = records(output / "predictions.jsonl")
    assert {row["training_cutoff"] for row in predictions} == {FEB}
    pairs = {(r["snapshot_time"], r["customer_id"], r["model_version"]): r for r in predictions}
    assert len(pairs) == len(predictions)
    assert {key[0] for key in pairs} == {APR, MAY, JUN}
    assert all(
        pairs[time, buyer, "B3"]["score"] == pairs[time, buyer, "B3_calibrated"]["score"]
        for time, buyer, _ in pairs
    )
    assert any(r["score"] != r["p_purchase"] for r in predictions)
    graph = (output / "calibration.html").read_text(encoding="utf-8")
    assert graph.count("<svg") == 3 and "private-test-marker" not in graph
    assert "<script" not in graph and "https:" not in graph
    resources = document(output / "run.json")["resources"]
    assert resources["worker_peak_rss_bytes"] > 0
    assert all(
        resources[k] >= 0
        for k in ("base_fit_seconds", "calibration_fit_seconds", "predict_seconds")
    )
    previous = {file.name: sha256(file) for file in output.iterdir()}
    calibrate(panel, output, FEB, 1)
    assert {file.name: sha256(file) for file in output.iterdir()} == previous


def test_invalid_calendar_and_missing_training(tmp_path: Path) -> None:
    panel = build_input(tmp_path / "input", "demo-A")
    calibrate(panel, tmp_path / "invalid", "2021-02-30T00:00:00", 64)
    for name, time in (("overlap", MAR), ("absent", FEB)):
        rejected = tmp_path / name
        calibrate(panel, rejected, time, 1)
        assert {file.name for file in rejected.iterdir()} == {"fatal.json"}
        assert document(rejected / "fatal.json")["stage"] == "development_validation"

    output = tmp_path / "empty"
    calibrate(panel, output, JAN, 2)
    assert document(output / "manifest.json")["data_status"] == "quarantined"
    metrics = document(output / "metrics.json")
    assert metrics["comparison"]["decision"] == "insufficient_data"
    assert metrics["calibration"]["reason"] == "empty_training"
    assert not (output / "predictions.jsonl").read_bytes()
    assert "<circle" not in (output / "calibration.html").read_text(encoding="utf-8")
    with (panel / "features.jsonl").open("ab") as stream:
        stream.write(b"\n")
    invalid = tmp_path / "damaged"
    calibrate(panel, invalid, JAN, 1)
    assert {file.name for file in invalid.iterdir()} == {"fatal.json"}
