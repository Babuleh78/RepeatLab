"""Exercise prediction freezing and delayed evaluation through the packaged Java CLI."""

import hashlib
import json
import shutil
import sys
from pathlib import Path
from statistics import mean

import pytest
import test_java_purchase_train as training
from test_java_activity_features import activity
from test_java_analytics import records
from test_java_analytics_report import WORKBOOK, cli, ingest
from test_java_cohorts import document, sha256
from test_java_development_dataset import LABEL_FIELDS, keyed
from test_java_ingestion import ROOT

from repeatlab.cleaning import _canonical

trained = training.trained
START = "2023-01-01T00:00:00"
SEP, OCT, NOV, DEC = (f"2023-{month:02d}-01T00:00:00" for month in range(9, 13))
DATES = (SEP, OCT, NOV)
A, B, NEW = (f"{training.MARKER}-{name}" for name in ("a", "b", "new"))
HISTORY = [
    ("OPEN-A", "P", "1", "2023-08-31", "2", A),
    ("OPEN-B", "P", "1", "2023-08-30", "1", B),
]
EVENTS = [
    *HISTORY,
    ("AT-START", "P", "1", SEP, "1", A),
    ("FIRST", "P", "1", "2023-09-30", "2", NEW),
    ("AT-END", "P", "1", OCT, "3", B),
    ("FINAL", "P", "1", NOV, "2", A),
    ("OUTSIDE", "P", "1", DEC, "2", B),
]


def _hashes(directory: Path) -> dict[str, str]:
    return {path.name: sha256(path) for path in directory.iterdir()}


def _run(command: str, raw: Path, output: Path, expected: int, *args: str | Path) -> None:
    result = cli(
        command, "--input", raw, "--config", raw.parent / "config.json", *args, "--output", output
    )
    diagnostics = result.stdout + result.stderr
    assert result.returncode == expected, diagnostics
    for path in output.iterdir():
        if path.name not in {"predictions.jsonl", "labels.jsonl"}:
            diagnostics += path.read_text(encoding="utf-8")
    for marker in (training.MARKER, WORKBOOK, raw.parent.name, output.parent.name):
        assert marker not in diagnostics
    hashes = _hashes(output)
    if expected == 1:
        assert set(hashes) == {"fatal.json"}
        assert document(output / "fatal.json")["status"] == "failed"
        return
    files = (
        {"predictions.jsonl"}
        if command == "purchase-freeze"
        else {"labels.jsonl", "metrics.json", "report.html"}
    )
    assert set(hashes) == files | {"manifest.json", "run.json"}
    manifest = document(output / "manifest.json")
    assert manifest["artifacts"] == {name: hashes[name] for name in files}
    assert manifest["data_status"] == ("quarantined" if expected == 2 else "ok")


def _freeze(
    model: Path,
    raw: Path,
    output: Path,
    expected: int,
    *,
    dates: tuple[str, ...] = DATES,
    calendar: Path | None = None,
    version: str | None = None,
) -> None:
    if calendar is None:
        calendar = output.parent / "calendar.json"
        calendar.write_text(
            json.dumps({"schema_version": 1, "observed_from": START, "snapshot_times": dates}),
            encoding="utf-8",
        )
    _run(
        "purchase-freeze",
        raw,
        output,
        expected,
        "--calendar",
        calendar,
        "--model",
        model,
        "--model-version",
        version or sha256(model / "model.json"),
    )


def _evaluate(
    raw: Path,
    frozen: Path,
    output: Path,
    expected: int,
    *,
    until: str = DEC,
    version: str | None = None,
) -> None:
    before = _hashes(frozen)
    _run(
        "purchase-holdout",
        raw,
        output,
        expected,
        "--frozen",
        frozen,
        "--frozen-version",
        version or before["manifest.json"],
        "--observed-until",
        until,
        "--python",
        sys.executable,
    )
    assert _hashes(frozen) == before


@pytest.fixture(scope="module")
def raw(tmp_path_factory: pytest.TempPathFactory) -> Path:
    return ingest(tmp_path_factory.mktemp("holdout-source"), EVENTS)


@pytest.fixture(scope="module")
def frozen(trained: training.Trained, raw: Path, tmp_path_factory: pytest.TempPathFactory) -> Path:
    output = tmp_path_factory.mktemp("forecast") / "frozen"
    before = _hashes(trained.model)
    _freeze(trained.model, raw, output, 0)
    assert _hashes(trained.model) == before
    return output


def _constant_model(template: Path, model: Path, config: Path) -> None:
    # Reuse the synthetic export schema only. Zero margins give p = 0.5 on every date.
    model.mkdir()
    payload = document(template / "model.json")
    manifest = document(template / "manifest.json")
    for metadata in (payload, manifest):
        metadata.update(
            training_cutoff="2011-07-01T00:00:00",
            freeze_time="2011-08-01T00:00:00",
            config_sha256=hashlib.sha256(_canonical(document(config))).hexdigest(),
        )
    payload.update(baseline=0.0, trees=[[{"value": 0.0}] for _ in payload["trees"]])
    path = model / "model.json"
    path.write_text(json.dumps(payload), encoding="utf-8")
    manifest["model_version"] = manifest["artifacts"]["model.json"] = sha256(path)
    (model / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")


def test_shipped_calendar_requires_all_three_complete_outcomes(
    trained: training.Trained, tmp_path: Path
) -> None:
    sep, oct_, nov, dec = (f"2011-{month:02d}-01T00:00:00" for month in range(9, 13))
    dates = [sep, oct_, nov]
    early = "2011-11-30T23:59:59.999999"
    raw = ingest(
        tmp_path,
        [
            ("OPEN-A", "P", "1", "2011-08-31", "1", A),
            ("OPEN-B", "P", "1", "2011-08-31", "1", B),
            ("SEPTEMBER", "P", "1", sep, "1", A),
            ("OCTOBER", "P", "1", oct_, "1", B),
            ("OCT-END", "P", "1", "2011-10-31", "1", A),
            ("LAST", "P", "1", early, "1", A),
            ("OUTSIDE", "P", "1", dec, "1", B),
        ],
    )
    config = shutil.copyfile(ROOT / "configs/cleaning.json", tmp_path / "config.json")
    model, batch, output = tmp_path / "model", tmp_path / "batch", tmp_path / "evaluation"
    _constant_model(trained.model, model, config)
    _freeze(model, raw, batch, 0, calendar=ROOT / "configs/holdout-calendar.json")
    pin = sha256(batch / "manifest.json")
    manifest = document(batch / "manifest.json")
    assert manifest["observed_from"] == "2009-12-01T00:00:00"
    assert manifest["snapshot_times"] == dates
    predictions = keyed(records(batch / "predictions.jsonl"))
    assert {key: row["b1_score"] for key, row in predictions.items()} == {
        (sep, A): -1,
        (sep, B): -1,
        (oct_, A): -30,
        (oct_, B): -31,
        (nov, A): -1,
        (nov, B): -31,
    }
    for row in predictions.values():
        assert row["history_coverage"] == [7, 30, 90, 180] and row["p_purchase"] == 0.5

    _evaluate(raw, batch, tmp_path / "early", 1, until=early, version=pin)
    _evaluate(raw, batch, output, 0, until=dec, version=pin)
    result = document(output / "manifest.json")
    assert result["frozen_version"] == pin and result["observed_until"] == dec
    assert result["predictions_sha256"] == sha256(batch / "predictions.jsonl")
    labels = keyed(records(output / "labels.jsonl"))
    assert labels.keys() == predictions.keys()
    ends = {sep: oct_, oct_: "2011-10-31T00:00:00", nov: dec}
    for key, row in labels.items():
        assert row["status"] == "complete" and row["label_end"] == ends[key[0]]
        assert row["label"] == int(key in {(sep, A), (oct_, B), (nov, A)})
    metrics = document(output / "metrics.json")
    ranking, gains = metrics["comparison"], metrics["probability_gains"]
    assert ranking["comparable_dates"] == gains["comparable_dates"] == dates
    assert (ranking["candidate"], ranking["reference"]) == ("B3", "B1")
    assert (gains["candidate"], gains["reference"]) == ("B3", "B0")
    # B1 ranks the buyer first only in November. B3 always ties at 0.5.
    assert ranking["mean_delta_ap"] == pytest.approx(-1 / 6)
    assert gains["mean_brier_gain"] == pytest.approx((171 / 450 - 0.5) ** 2)


def test_freeze_respects_history_and_matches_single_date_scoring(
    trained: training.Trained, raw: Path, frozen: Path, tmp_path: Path
) -> None:
    predictions = keyed(records(frozen / "predictions.jsonl"))
    assert {key: p["b1_score"] for key, p in predictions.items()} == {
        (SEP, A): -1,
        (SEP, B): -2,
        (OCT, A): -30,
        (OCT, B): -32,
        (OCT, NEW): -1,
        (NOV, A): -61,
        (NOV, B): -31,
        (NOV, NEW): -32,
    }
    version = sha256(trained.model / "model.json")
    for row in predictions.values():
        assert set(row) == {
            "customer_id",
            "snapshot_time",
            "horizon_days",
            "model_version",
            "data_version",
            "history_coverage",
            "warnings",
            "p_purchase",
            "b0_probability",
            "b1_score",
        }
        assert row["model_version"] == version and row["horizon_days"] == 30
        assert row["history_coverage"] == [7, 30, 90, 180] and row["warnings"] == []
        assert row["b0_probability"] == 171 / 450
        assert type(row["b1_score"]) is int and 0 <= row["p_purchase"] <= 1

    snapshot, scores = tmp_path / "activity", tmp_path / "scores"
    result = activity(raw.parent, snapshot, start=START, cutoff=OCT)
    assert result.returncode == 0, result.stderr
    training._score(trained.model, snapshot, scores, 0)
    assert keyed(records(scores / "predictions.jsonl")) == {
        key: {k: v for k, v in p.items() if k not in {"b0_probability", "b1_score"}}
        for key, p in predictions.items()
        if key[0] == OCT
    }


def test_first_snapshot_can_equal_the_model_freeze_time(
    trained: training.Trained, tmp_path: Path
) -> None:
    output = tmp_path / "boundary"
    dates = (training.FREEZE, "2023-04-01T00:00:00", "2023-05-01T00:00:00")
    _freeze(trained.model, trained.source / "raw", output, 0, dates=dates)
    rows = keyed(records(output / "predictions.jsonl"))
    first = [row for (time, _), row in rows.items() if time == training.FREEZE]
    assert len(first) == 3
    assert (training.FREEZE, training.MARKER + "-future") not in rows
    assert (dates[1], training.MARKER + "-future") in rows
    for row in first:
        assert row["history_coverage"] == [7, 30]
        assert row["warnings"] == ["incomplete_history"]


def test_mature_dates_join_once_and_have_equal_weight(
    raw: Path, frozen: Path, tmp_path: Path
) -> None:
    output = tmp_path / "evaluation"
    _evaluate(raw, frozen, output, 0)
    predictions = keyed(records(frozen / "predictions.jsonl"))
    labels = keyed(records(output / "labels.jsonl"))
    assert labels.keys() == predictions.keys()
    ends = {SEP: OCT, OCT: "2023-10-31T00:00:00", NOV: DEC}
    repeated = {(OCT, A), (NOV, A), (NOV, B)}
    for (date, buyer), label in labels.items():
        assert set(label) == LABEL_FIELDS | {"history_order_count"}
        assert label["status"] == "complete"
        assert label["history_order_count"] == (2 if (date, buyer) in repeated else 1)
        assert label["label_end"] == ends[date]
        assert label["label"] == int((date, buyer) in {(SEP, A), (OCT, B), (NOV, A)})

    metrics = document(output / "metrics.json")
    assert (metrics["schema"], metrics["schema_version"]) == ("repeatlab-holdout-metrics", 1)
    assert metrics["model_version"] == predictions[SEP, A]["model_version"]
    assert set(metrics["macro"]) == {"B0", "B1", "B3"}
    for fold, date, size in zip(metrics["folds"], DATES, (2, 3, 3), strict=True):
        assert fold["fold_id"] == date
        assert (fold["train_rows"], fold["train_positives"]) == (450, 171)
        assert (fold["validation_rows"], fold["validation_positives"]) == (size, 1)
        assert set(fold["models"]) == {"B0", "B1", "B3"}
        brier = mean(
            (predictions[key]["p_purchase"] - row["label"]) ** 2
            for key, row in labels.items()
            if key[0] == date
        )
        assert fold["models"]["B3"]["metrics"]["brier_score"]["value"] == pytest.approx(brier)
    assert metrics["macro"]["B1"]["metrics"]["average_precision"]["mean"] == pytest.approx(
        mean([1, 1 / 3, 1 / 3])
    )
    comparison = metrics["comparison"]
    assert (comparison["candidate"], comparison["reference"]) == ("B3", "B1")
    html = (output / "report.html").read_text(encoding="utf-8")
    assert "<table" in html and all(name in html for name in ("B0", "B1", "B3"))
    assert html.count("<svg") == 3 and "<script" not in html
    assert all(stamp in html for stamp in DATES)


def test_quarantine_and_no_future_orders_preserve_september_scores(
    trained: training.Trained, frozen: Path, tmp_path: Path
) -> None:
    raw = ingest(tmp_path, [*HISTORY, ("UNDATED", "P", "1", "invalid", "2", NEW)])
    output = tmp_path / "quarantined"
    _freeze(trained.model, raw, output, 2)
    baseline = keyed(records(frozen / "predictions.jsonl"))
    predictions = keyed(records(output / "predictions.jsonl"))
    assert set(predictions) == {(day, buyer) for day in DATES for buyer in (A, B)}
    assert all(row["warnings"] == ["quarantined_history"] for row in predictions.values())
    for buyer in (A, B):
        assert predictions[SEP, buyer]["p_purchase"] == baseline[SEP, buyer]["p_purchase"]
    _evaluate(raw, output, tmp_path / "evaluation", 2)


@pytest.mark.parametrize(
    "dates",
    [
        ("2023-02-28T23:59:59", OCT, NOV),
        (SEP, OCT),
        (SEP, SEP, NOV),
        (OCT, SEP, NOV),
    ],
    ids=["before-freeze", "too-few", "duplicate", "out-of-order"],
)
def test_invalid_calendar_cannot_publish_predictions(
    trained: training.Trained, raw: Path, tmp_path: Path, dates: tuple[str, ...]
) -> None:
    _freeze(trained.model, raw, tmp_path / "rejected", 1, dates=dates)


def test_incomplete_final_horizon_leaves_no_partial_report(
    raw: Path, frozen: Path, tmp_path: Path
) -> None:
    _evaluate(raw, frozen, tmp_path / "early", 1, until="2023-11-30T23:59:59.999999")


def test_both_versions_and_prediction_bytes_are_checked(
    trained: training.Trained, raw: Path, frozen: Path, tmp_path: Path
) -> None:
    _freeze(trained.model, raw, tmp_path / "wrong-model", 1, version="0" * 64)
    _evaluate(raw, frozen, tmp_path / "wrong-freeze", 1, version="0" * 64)
    changed = shutil.copytree(frozen, tmp_path / "modified")
    path = changed / "predictions.jsonl"
    rows = records(path)
    rows[0]["p_purchase"] = 0.125
    path.write_text("".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8")
    _evaluate(raw, changed, tmp_path / "tampered", 1)


def test_new_raw_version_cannot_replace_the_original_outcomes(frozen: Path, tmp_path: Path) -> None:
    raw = ingest(tmp_path, [*EVENTS, ("LATE", "P", "1", "2023-11-30", "1", NEW)])
    _evaluate(raw, frozen, tmp_path / "replaced", 1)


def test_empty_dates_are_reported_without_inventing_probabilities(
    trained: training.Trained, tmp_path: Path
) -> None:
    raw = ingest(tmp_path, [("OLD", "P", "1", START, "1", A)])
    batch, output = tmp_path / "empty", tmp_path / "evaluation"
    _freeze(trained.model, raw, batch, 0)
    _evaluate(raw, batch, output, 0)
    assert (batch / "predictions.jsonl").read_bytes() == b""
    assert (output / "labels.jsonl").read_bytes() == b""
    metrics = document(output / "metrics.json")
    assert metrics["comparison"]["mean_delta_ap"] is None
    assert metrics["comparison"]["comparable_dates"] == []
    assert metrics["macro"]["B3"]["metrics"]["log_loss"]["defined_folds"] == 0
    assert (output / "report.html").read_text(encoding="utf-8").count("<svg") == 3
