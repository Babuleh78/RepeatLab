"""Verify multi-date features, labels and fold membership through the packaged CLI."""

import json
import shutil
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any

import pytest
from test_java_activity_features import activity
from test_java_analytics import records
from test_java_analytics_report import cli, ingest
from test_java_cohorts import document, sha256

START = "2020-12-01T00:00:00"
END = "2021-05-10T00:00:00"
JAN, FEB, MAR, APR, MAY = (f"2021-{month:02d}-01T00:00:00" for month in range(1, 6))
SNAPSHOTS = [JAN, FEB, MAR, APR, MAY]
VALIDATIONS = [MAR, APR, MAY]
LABEL_FIELDS = {"customer_id", "snapshot_time", "label_end", "status", "label"}
DATA_FILES = {"features.jsonl", "labels.jsonl", "split_manifest.jsonl", "audit.json"}


def calendar(path: Path, **changes: object) -> Path:
    config = {
        "schema_version": 1,
        "observed_from": START,
        "observed_until": END,
        "snapshot_times": SNAPSHOTS,
        "validation_times": VALIDATIONS,
        **changes,
    }
    path.write_text(json.dumps(config), encoding="utf-8")
    return path


def run_dataset(raw: Path, dates: Path, output: Path, *, expected_code: int) -> str:
    result = cli(
        "development-dataset",
        "--input",
        raw,
        "--config",
        raw.parent / "config.json",
        "--calendar",
        dates,
        "--output",
        output,
    )
    assert result.returncode == expected_code, result.stderr
    return result.stdout + result.stderr


@pytest.fixture(scope="module")
def ledger(tmp_path_factory: pytest.TempPathFactory) -> Path:
    return ingest(
        tmp_path_factory.mktemp("source"),
        [
            ("OPEN-A", "P", "2", START, "0.335", "00042"),
            ("OPEN-B", "P", "1", "2020-12-31T23:59:59.9999999", "2", "B"),
            ("ANON", "P", "1", "2020-12-30", "1", ""),
            ("FEE", "SERVICE", "1", "2020-12-30", "99", "service-only"),
            ("BASKET", "P", "2", JAN, "0.335", "00042"),
            ("BASKET", "P", "2", JAN, "0.335", "00042"),
            ("CANCELLED", "P", "-2", "2021-01-03", "1", "B"),
            ("LATE-LINK", "P", "1", "2021-01-20", "3", "X"),
            ("B-NEXT", "P", "1", "2021-01-31", "1", "B"),
            ("AT-MARCH", "P", "1", MAR, "4", "00042"),
            ("MARCH-B", "P", "1", "2021-03-02", "1", "B"),
            ("LATE-LINK", "P", "1", "2021-03-15", "1", "X"),
            ("VISIBLE-MAY", "P", "1", "2021-05-02", "1", "00042"),
        ],
    )


def keyed(rows: list[dict[str, Any]]) -> dict[tuple[str, str], dict[str, Any]]:
    result = {(row["snapshot_time"], row["customer_id"]): row for row in rows}
    assert len(result) == len(rows)
    return result


def test_panel_matches_single_dates_and_expanding_folds(ledger: Path, tmp_path: Path) -> None:
    dates = calendar(tmp_path / "calendar.json")
    output = tmp_path / "panel"
    run_dataset(ledger, dates, output, expected_code=2)
    assert {p.name for p in output.iterdir()} == DATA_FILES | {"manifest.json", "run.json"}
    features = keyed(records(output / "features.jsonl"))
    labels = keyed(records(output / "labels.jsonl"))
    assert labels.keys() == features.keys()
    assert all(set(row) == LABEL_FIELDS for row in labels.values())

    reference_features: list[dict[str, Any]] = []
    reference_labels: list[dict[str, Any]] = []
    for day in SNAPSHOTS:
        feature_dir = tmp_path / f"features-{day[:10]}"
        result = activity(ledger.parent, feature_dir, start=START, cutoff=day)
        assert result.returncode in (0, 2), result.stderr
        reference_features.extend(records(feature_dir / "activity_features.jsonl"))
        label_dir = tmp_path / f"labels-{day[:10]}"
        result = cli(
            "snapshot",
            "--input",
            ledger,
            "--config",
            ledger.parent / "config.json",
            "--snapshot-time",
            day,
            "--observed-until",
            END,
            "--output",
            label_dir,
        )
        assert result.returncode in (0, 2), result.stderr
        reference_labels.extend(
            {name: row[name] for name in LABEL_FIELDS}
            for row in records(label_dir / "snapshots.jsonl")
        )
    assert features == keyed(reference_features)
    assert labels == keyed(reference_labels)
    assert labels[JAN, "00042"]["label"] == 1
    assert labels[JAN, "B"]["label"] == 0  # January 31 is the excluded end.
    assert labels[FEB, "B"]["label"] == 1  # Outcome on March 2, unknown on March 1.
    assert labels[MAR, "X"]["label"] == 0
    assert (APR, "X") not in labels
    assert labels[MAY, "00042"]["label"] is None
    assert labels[MAY, "00042"]["status"] == "censored"
    assert {customer for _, customer in labels} == {"00042", "B", "X"}

    # February's outcome matures March 3. April's matures exactly at the May cutoff.
    training_dates = {MAR: [JAN], APR: [JAN, FEB, MAR], MAY: [JAN, FEB, MAR, APR]}
    expected_members = set()
    for fold in VALIDATIONS:
        for day, customer in labels:
            if day in training_dates[fold]:
                role = "train"
            elif day == fold and fold != MAY:
                role = "validation"
            else:
                continue
            available_at = (datetime.fromisoformat(day) + timedelta(days=30)).isoformat()
            expected_members.add((fold, role, day, customer, available_at))
    splits = records(output / "split_manifest.jsonl")
    members = {
        (r["fold_id"], r["role"], r["snapshot_time"], r["customer_id"], r["label_available_at"])
        for r in splits
    }
    assert len(members) == len(splits)
    assert members == expected_members
    assert all("label" not in row for row in splits)

    audit = document(output / "audit.json")
    snapshot_audits = {row["snapshot_time"]: row for row in audit["snapshots"]}
    assert list(snapshot_audits) == SNAPSHOTS
    for day, summary in snapshot_audits.items():
        rows = [r for (date, _), r in labels.items() if date == day]
        assert summary["customers"] == len(rows)
        assert summary["complete_labels"] == sum(r["status"] == "complete" for r in rows)
        assert summary["censored_labels"] == sum(r["status"] == "censored" for r in rows)
        positives = None if day == MAY else sum(r["label"] == 1 for r in rows)
        assert summary["positive_labels"] == positives
    folds = {row["fold_id"]: row for row in audit["folds"]}
    assert list(folds) == VALIDATIONS
    for fold, summary in folds.items():
        for role in ("train", "validation"):
            assert summary[f"{role}_rows"] == sum(f == fold and r == role for f, r, *_ in members)
        assert summary["immature_train_rows"] == sum(
            day < fold and day not in training_dates[fold] for day, _ in labels
        )

    manifest = document(output / "manifest.json")
    assert manifest["artifacts"] == {name: sha256(output / name) for name in DATA_FILES}
    assert set(manifest["feature_allowlist"]) == set(reference_features[0]) - {
        "customer_id",
        "snapshot_time",
    }
    repeat = tmp_path / "repeat"
    run_dataset(ledger, dates, repeat, expected_code=2)
    for name in DATA_FILES | {"manifest.json"}:
        assert (output / name).read_bytes() == (repeat / name).read_bytes()
    before = {p.name: sha256(p) for p in output.iterdir()}
    run_dataset(ledger, dates, output, expected_code=1)
    assert {p.name: sha256(p) for p in output.iterdir()} == before


@pytest.mark.parametrize(
    "changes",
    [
        {"snapshot_times": [JAN, JAN, MAR]},
        {"validation_times": ["2021-03-02T00:00:00"]},
        {"observed_until": APR},
    ],
    ids=["duplicate-snapshot", "absent-validation-date", "snapshot-outside-coverage"],
)
def test_invalid_calendar_is_not_published(
    ledger: Path, tmp_path: Path, changes: dict[str, object]
) -> None:
    dates = calendar(tmp_path / "dates.json", **changes)
    output = tmp_path / "invalid"
    run_dataset(ledger, dates, output, expected_code=1)
    assert {p.name for p in output.iterdir()} == {"fatal.json"}


def test_raw_checksum_failure_discards_unpublished_outputs(ledger: Path, tmp_path: Path) -> None:
    raw = shutil.copytree(ledger, tmp_path / "raw")
    shutil.copyfile(ledger.parent / "config.json", tmp_path / "config.json")
    with (raw / "raw_transactions.jsonl").open("ab") as stream:
        stream.write(b"\n")
    dates = calendar(tmp_path / "calendar.json")
    output = tmp_path / "failed"
    run_dataset(raw, dates, output, expected_code=1)
    assert {p.name for p in output.iterdir()} == {"fatal.json"}


def test_failure_at_later_snapshot_rolls_back_dataset(tmp_path: Path) -> None:
    invoice, buyer = "sensitive-invoice-marker", "sensitive-buyer-marker"
    raw = ingest(
        tmp_path,
        [
            ("OPEN", "P", "1", "2020-12-20", "2", buyer),
            (invoice, "P", "1", "2021-01-30", "1E-39", buyer),
        ],
    )
    dates = calendar(tmp_path / "calendar.json", snapshot_times=[JAN], validation_times=[JAN])
    first = tmp_path / "one-date"
    run_dataset(raw, dates, first, expected_code=0)
    assert len(records(first / "features.jsonl")) == 1
    existing = {p.name: sha256(p) for p in first.iterdir()}
    source = {p.name: sha256(p) for p in raw.iterdir()}

    calendar(dates, snapshot_times=[JAN, FEB], validation_times=[FEB])
    output = tmp_path / "failed"
    diagnostics = run_dataset(raw, dates, output, expected_code=1)
    assert {p.name for p in output.iterdir()} == {"fatal.json"}
    diagnostics += (output / "fatal.json").read_text(encoding="utf-8")
    for marker in (invoice, buyer, tmp_path.name):
        assert marker not in diagnostics
    assert {p.name: sha256(p) for p in first.iterdir()} == existing
    assert {p.name: sha256(p) for p in raw.iterdir()} == source


def test_empty_audience_preserves_snapshot_and_fold_counts(tmp_path: Path) -> None:
    raw = ingest(tmp_path, [("ANON", "P", "1", START, "1", "")])
    dates = calendar(tmp_path / "dates.json", snapshot_times=[JAN, FEB], validation_times=[FEB])
    output = tmp_path / "empty"
    run_dataset(raw, dates, output, expected_code=0)
    for file in ("features.jsonl", "labels.jsonl", "split_manifest.jsonl"):
        assert (output / file).read_bytes() == b""
    audit = document(output / "audit.json")
    assert [
        (r["snapshot_time"], r["customers"], r["positive_labels"]) for r in audit["snapshots"]
    ] == [
        (JAN, 0, 0),
        (FEB, 0, 0),
    ]
    (fold,) = audit["folds"]
    assert (fold["fold_id"], fold["train_rows"], fold["validation_rows"]) == (FEB, 0, 0)
