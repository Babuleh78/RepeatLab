"""Verify segment reports against two independent runs on a synthetic development panel."""

import json
import shutil
import sys
from decimal import Decimal
from pathlib import Path
from statistics import mean
from typing import NamedTuple

import pytest
from test_java_analytics import records
from test_java_analytics_report import WORKBOOK, cli, ingest
from test_java_cohorts import document, sha256
from test_java_development_dataset import APR, FEB, JAN, MAR, MAY, calendar, run_dataset
from test_java_purchase_baselines import build_input
from test_java_purchase_boosting import run_boosting
from test_java_purchase_calibration import JUN, calibrate


class Runs(NamedTuple):
    panel: Path
    boosting: Path
    calibration: Path


@pytest.fixture(scope="module")
def runs(tmp_path_factory: pytest.TempPathFactory) -> Runs:
    root = tmp_path_factory.mktemp("runs")
    rows = []
    for i in range(240):
        days = ["2020-12-31" if i < 120 else "2020-12-02"]
        if i < 120:
            days.extend(["2021-01-27", "2021-03-30"])
        if i < 100 or 120 <= i < 140:
            days.append("2021-02-05")
        if i < 60 or 140 <= i < 150:
            days.append(APR)
        if i < 84 or 150 <= i < 160:
            days.append(MAY)
        for day in days:
            price = "0.335" if i < 216 else "1.000"
            rows.append((f"S{i}-{day}", "P", "1", day, price, f"private-test-marker-{i}"))
    raw = ingest(root, rows)
    dates = calendar(
        root / "dates.json",
        observed_from="2020-07-01T00:00:00",
        observed_until="2021-07-01T00:00:00",
        snapshot_times=[JAN, FEB, MAR, APR, MAY, JUN],
        validation_times=[APR, MAY, JUN],
    )
    inputs = Runs(root / "panel", root / "boosting", root / "calibration")
    run_dataset(raw, dates, inputs.panel, expected_code=0)
    run_boosting(inputs.panel, inputs.boosting, 0)
    calibrate(inputs.panel, inputs.calibration, FEB, 0)
    return inputs


def segments(runs: Runs, output: Path, expected: int, reference: str = FEB) -> None:
    result = cli(
        "purchase-segments",
        "--input",
        runs.panel,
        "--boosting",
        runs.boosting,
        "--calibration",
        runs.calibration,
        "--reference-time",
        reference,
        "--python",
        sys.executable,
        "--output",
        output,
    )
    assert result.returncode == expected, result.stderr
    contents = result.stdout + result.stderr
    if output.exists():
        contents += "".join(p.read_text(encoding="utf-8") for p in output.iterdir())
    for marker in ("private-test-marker", WORKBOOK, output.parent.name):
        assert marker not in contents


def rejected(runs: Runs, output: Path, stage: str, reference: str = FEB) -> None:
    segments(runs, output, 1, reference)
    assert {p.name for p in output.iterdir()} == {"fatal.json"}
    assert document(output / "fatal.json")["stage"] == stage


def test_local_quotas_and_distinct_b3_runs(runs: Runs, tmp_path: Path) -> None:
    output = tmp_path / "report"
    segments(runs, output, 0)
    hashes = {p.name: sha256(p) for p in output.iterdir()}
    assert set(hashes) == {"manifest.json", "run.json", "segments.json", "report.html"}
    manifest = document(output / "manifest.json")
    assert manifest["schema"] == "repeatlab-purchase-segments"
    assert manifest["data_status"] == "ok"
    for key, source in zip(("input", "boosting", "calibration"), runs, strict=True):
        assert manifest[key]["manifest_sha256"] == sha256(source / "manifest.json")
    assert manifest["artifacts"] == {n: hashes[n] for n in ("segments.json", "report.html")}
    assert document(output / "run.json")["status"] == "execution_finished"
    html = (output / "report.html").read_text(encoding="utf-8")
    assert "<table" in html and "B3_calibrated" in html
    assert "<script" not in html and "https:" not in html

    report = document(output / "segments.json")
    assert report["schema"] == "repeatlab-segment-metrics" and report["schema_version"] == 1
    assert report["reference_time"] == FEB and report["reference_rows"] == 240
    # February has 96 low totals, 120 tied at rank 216 and 24 larger totals.
    assert isinstance(report["large_threshold"], str)
    assert Decimal(report["large_threshold"]) == Decimal("0.670")
    assert (report["minimum_rows"], report["minimum_class"]) == (100, 10)
    april, may, june = report["folds"]
    assert [
        (f["fold_id"], f["validation_rows"], f["validation_positives"]) for f in report["folds"]
    ] == [(APR, 240, 70), (MAY, 240, 94), (JUN, 160, 0)]
    for fold in report["folds"]:
        assert len(fold["groups"]) == 9
        for dimension in ("orders", "activity", "spend"):
            groups = [g for g in fold["groups"] if g["dimension"] == dimension]
            assert sum(g["rows"] for g in groups) == fold["validation_rows"]
            assert sum(g["positives"] for g in groups) == fold["validation_positives"]
    by_name = {g["segment"]: g for g in april["groups"]}
    assert by_name["large"]["rows"] == 164
    assert by_name["earlier"]["rows"] == 240
    assert next(g for g in june["groups"] if g["segment"] == "recent_only")["rows"] == 20
    one = by_name["one"]
    assert (one["rows"], one["positives"], one["status"]) == (100, 10, "ok")
    assert set(one["boosting"]) == {"B0", "B1", "B2", "B3"}
    assert set(one["calibration"]) == {"B3", "B3_calibrated"}
    assert one["boosting"]["B1"]["mean_probability"] is None
    assert one["boosting"]["B0"]["metrics"]["average_precision"]["value"] == pytest.approx(0.1)
    repeat = by_name["multiple"]
    assert (repeat["rows"], repeat["positives"]) == (140, 60)
    for family, source in (("boosting", runs.boosting), ("calibration", runs.calibration)):
        predictions = records(source / "predictions.jsonl")
        for name, model in repeat[family].items():
            assert model["prediction_rows"] == 140
            assert [top["quota"] for top in model["top"]] == [7, 14, 28]
            if name == "B1":
                continue
            probabilities = [
                p["p_purchase"]
                for p in predictions
                if p["snapshot_time"] == APR
                and p["model_version"] == name
                and int(p["customer_id"].split("-")[-1]) < 140
            ]
            assert model["mean_probability"] == pytest.approx(mean(probabilities))
    assert repeat["boosting"]["B3"]["mean_probability"] != pytest.approx(
        repeat["calibration"]["B3"]["mean_probability"]
    )

    small = next(g for g in may["groups"] if g["segment"] == "one")
    assert (small["rows"], small["positives"]) == (90, 10)
    assert small["status"] == "insufficient_data" and small["reason"] == "too_few_rows"
    assert small["boosting"] == small["calibration"] == {}
    empty_class = next(g for g in june["groups"] if g["segment"] == "multiple")
    assert empty_class["reason"] == "too_few_positives"
    assert empty_class["boosting"] == empty_class["calibration"] == {}
    multiple = next(g for g in report["macro"] if g["segment"] == "multiple")
    assert multiple["boosting"]["B0"]["metrics"]["average_precision"] == {
        "mean": pytest.approx((60 / 140 + 84 / 150) / 2),
        "defined_folds": 2,
        "total_folds": 3,
    }
    segments(runs, output, 1)
    assert {p.name: sha256(p) for p in output.iterdir()} == hashes


@pytest.mark.parametrize("family", ["boosting", "calibration"])
def test_rehashed_predictions_fail_closed(runs: Runs, tmp_path: Path, family: str) -> None:
    source = runs.boosting if family == "boosting" else runs.calibration
    altered = shutil.copytree(source, tmp_path / "altered")
    inputs = runs._replace(**{family: altered})
    predictions = altered / "predictions.jsonl"
    rows = records(predictions)
    if family == "boosting":
        first, second = [r for r in rows if r["model_version"] == "B3"][:2]
        second["customer_id"] = first["customer_id"]
    else:
        row = next(r for r in rows if r["model_version"] == "B3_calibrated")
        row["p_purchase"] = 0.417
    predictions.write_bytes(b"".join((json.dumps(r, sort_keys=True) + "\n").encode() for r in rows))
    rejected(inputs, tmp_path / "bad-hash", "evaluation_validation")
    marker = altered / "manifest.json"
    manifest = document(marker)
    manifest["artifacts"][predictions.name] = sha256(predictions)
    marker.write_text(json.dumps(manifest), encoding="utf-8")
    rejected(inputs, tmp_path / "rehashed", "evaluation")


def test_other_panel_with_identical_observations_is_rejected(runs: Runs, tmp_path: Path) -> None:
    root = runs.panel.parent
    config = document(root / "dates.json")
    config["observed_from"] = "2020-07-02T00:00:00"
    dates = calendar(tmp_path / "dates.json", **config)
    panel = tmp_path / "other"
    run_dataset(root / "raw", dates, panel, expected_code=0)
    assert sha256(panel / "features.jsonl") == sha256(runs.panel / "features.jsonl")
    other = tmp_path / "calibration"
    calibrate(panel, other, FEB, 0)
    rejected(runs._replace(calibration=other), tmp_path / "failed", "evaluation_validation")


def test_reference_time_and_quarantined_short_history(tmp_path: Path) -> None:
    panel = build_input(tmp_path / "source", "demo-A")
    inputs = Runs(panel, tmp_path / "boosting", tmp_path / "calibration")
    run_boosting(panel, inputs.boosting, 2)
    calibrate(panel, inputs.calibration, JAN, 2)
    segments(inputs, tmp_path / "invalid", 64, "2021-02-30T00:00:00")
    for time in (FEB, MAR):
        rejected(inputs, tmp_path / time[:10], "development_validation", time)

    output = tmp_path / "result"
    segments(inputs, output, 2, JAN)
    assert document(output / "manifest.json")["data_status"] == "quarantined"
    report = document(output / "segments.json")
    assert report["large_threshold"] is None and report["reference_rows"] == 0
    (fold,) = report["folds"]
    nonempty = [g for g in fold["groups"] if g["rows"]]
    assert len(nonempty) == 3
    for group in nonempty:
        assert group["segment"] == "unknown" and group["rows"] == 2
        assert group["status"] == "insufficient_data" and group["reason"]
        assert group["boosting"] == group["calibration"] == {}
