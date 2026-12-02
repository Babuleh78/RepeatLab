"""Verify point-in-time activity features through the packaged Java command."""

import hashlib
import subprocess
from decimal import Decimal
from pathlib import Path
from typing import Any
from zipfile import ZipFile

import pytest
from test_java_analytics import records
from test_java_cleaning import run_clean
from test_java_cohorts import document, sha256
from test_java_ingestion import JAR, java_command

START = "2019-12-01T00:00:00"
CUTOFF = "2020-07-01T00:00:00"
RECENT = "2020-06-30T00:00:00.0000001"
FEATURES = "activity_features.jsonl"
WINDOWS = (7, 30, 90, 180)


def activity(
    source: Path, output: Path, *, start: str = START, cutoff: str = CUTOFF
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [
            java_command(),
            "-jar",
            str(JAR),
            "activity-features",
            "--input",
            str(source / "raw"),
            "--config",
            str(source / "config.json"),
            "--observed-from",
            start,
            "--snapshot-time",
            cutoff,
            "--output",
            str(output),
        ],
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=60,
        check=False,
    )


def assert_windows(row: dict[str, Any], expected: list[tuple[int, str] | None]) -> None:
    for days, metrics in zip(WINDOWS, expected, strict=True):
        count, sales = row[f"order_count_{days}d"], row[f"sales_amount_{days}d"]
        if metrics is None:
            assert count is None and sales is None
        else:
            assert type(count) is int and count == metrics[0]
            assert isinstance(sales, str) and Decimal(sales) == Decimal(metrics[1])


def test_exact_windows_count_invoices_and_preserve_feature_bytes(tmp_path: Path) -> None:
    source = tmp_path / "source"
    history = [
        ("BASKET", "P", "2", RECENT, "0.335", "00042"),
        ("BASKET", "P", "2", RECENT, "0.335", "00042"),
        ("BASKET", "SERVICE", "1", RECENT, "1E+100", "00042"),
        ("SAME-TIME", "Q", "1", RECENT, "5", "00042"),
        ("LEFT-7", "R", "1", "2020-06-24", "1.01", "00042"),
        ("BEFORE-7", "R", "1", "2020-06-23T23:59:59.9999999", "2", "00042"),
        ("LEFT-30", "R", "1", "2020-06-01", "3", "00042"),
        ("LEFT-90", "R", "1", "2020-04-02", "4", "00042"),
        ("LEFT-180", "R", "1", "2020-01-03", "5", "00042"),
        ("ONCE", "R", "1", "2020-01-03", "7", "B"),
        ("OLDER", "R", "1", "2020-01-02T23:59:59.9999999", "1E+100", "OLD"),
        ("ANON", "R", "1", RECENT, "1E+100", ""),
        ("CBASKET", "P", "-2", RECENT, "1E+100", "00042"),
    ]
    run_clean(source, history)
    first, repeat = tmp_path / "first", tmp_path / "repeat"
    for output in (first, repeat):
        result = activity(source, output)
        assert result.returncode == 0, result.stderr

    alice, bob = records(first / FEATURES)
    assert [row["customer_id"] for row in (alice, bob)] == ["00042", "B"]
    assert alice["snapshot_time"] == bob["snapshot_time"] == CUTOFF
    assert alice["recency_days"] == 0 and bob["recency_days"] == 180
    assert_windows(alice, [(3, "7.35"), (5, "12.35"), (6, "16.35"), (7, "21.35")])
    assert_windows(bob, [(0, "0"), (0, "0"), (0, "0"), (1, "7")])

    manifest = document(first / "manifest.json")
    assert (manifest["schema"], manifest["schema_version"]) == ("repeatlab-activity-features", 1)
    assert (manifest["policy_version"], manifest["status"]) == ("event-time-v1", "completed")
    assert manifest["counts"]["customers"] == 2
    assert manifest["complete_windows_days"] == list(WINDOWS)
    assert manifest["input"]["manifest_sha256"] == sha256(source / "raw" / "manifest.json")
    assert manifest["artifacts"][FEATURES] == sha256(first / FEATURES)
    names = {"recency_days"} | {
        f"{metric}_{n}d" for metric in ("order_count", "sales_amount") for n in WINDOWS
    }
    assert set(manifest["feature_allowlist"]) == names
    assert len(manifest["feature_allowlist"]) == len(names)
    assert set(alice) == set(bob) == names | {"customer_id", "snapshot_time"}
    with ZipFile(JAR) as jar:
        assert manifest["sql_sha256"] == {
            "activity_features.sql": hashlib.sha256(
                jar.read("sql/activity_features.sql")
            ).hexdigest()
        }
    for name in (*manifest["artifacts"], "manifest.json"):
        assert (first / name).read_bytes() == (repeat / name).read_bytes()

    future = [
        ("BASKET", "R", "1", CUTOFF, "1E+100", "X"),
        ("NEVER-BEFORE", "P", "1", CUTOFF, "1E+100", "FUTURE"),
        ("CNEW", "P", "-1", "2020-07-02", "1E+100", "B"),
    ]
    extended, after = tmp_path / "extended", tmp_path / "after"
    run_clean(extended, list(reversed(history + future)))
    result = activity(extended, after)
    assert result.returncode == 0, result.stderr
    assert (after / FEATURES).read_bytes() == (first / FEATURES).read_bytes()


def test_short_observation_reports_unknown_sales_and_counts(tmp_path: Path) -> None:
    source, output = tmp_path / "source", tmp_path / "features"
    run_clean(
        source,
        [
            ("EARLIEST", "P", "1", "2020-01-01", "1E+100", "B"),
            ("LAST", "P", "3", "2020-01-19T23:55:00", "0.335", "A"),
            ("NO-DATE", "P", "1", "no timestamp", "1", "Z"),
        ],
    )
    result = activity(source, output, start="2020-01-01T00:00:00", cutoff="2020-01-20T00:05:00")
    assert result.returncode == 2, result.stderr
    manifest = document(output / "manifest.json")
    assert manifest["complete_windows_days"] == [7]
    assert manifest["counts"]["undated_rows"] == 1
    alice, bob = records(output / FEATURES)
    assert (alice["customer_id"], alice["recency_days"]) == ("A", 0)
    assert (bob["customer_id"], bob["recency_days"]) == ("B", 19)
    assert_windows(alice, [(1, "1.005"), None, None, None])
    assert_windows(bob, [(0, "0"), None, None, None])


def test_conflicts_before_the_window_still_quarantine_recent_invoice(tmp_path: Path) -> None:
    source, output = tmp_path / "source", tmp_path / "features"
    run_clean(
        source,
        [
            ("TWICE", "P", "1", START, "1", "A"),
            ("TWICE", "Q", "1", RECENT, "1E+100", "A"),
            ("ONLY-SERVICE", "SERVICE", "1", RECENT, "1E+100", "S"),
        ],
    )
    result = activity(source, output)
    assert result.returncode == 2, result.stderr
    assert (output / FEATURES).read_bytes() == b""
    manifest = document(output / "manifest.json")
    assert manifest["counts"]["customers"] == 0
    assert manifest["counts"]["quarantined_history_invoices"] == 1


def test_empty_history_and_inconsistent_coverage(tmp_path: Path) -> None:
    source = tmp_path / "source"
    run_clean(source, [("AT-CUTOFF", "P", "1", CUTOFF, "7", "A")])
    empty = tmp_path / "empty"
    result = activity(source, empty, start=CUTOFF)
    assert result.returncode == 0, result.stderr
    assert (empty / FEATURES).read_bytes() == b""
    assert document(empty / "manifest.json")["complete_windows_days"] == []

    for last, seven_days_complete in (
        ("2020-07-07T23:59:59.999999", False),
        ("2020-07-08T00:00:00", True),
    ):
        output = tmp_path / ("full-week" if seven_days_complete else "short-week")
        result = activity(source, output, start=CUTOFF, cutoff=last)
        assert result.returncode == 0, result.stderr
        assert document(output / "manifest.json")["complete_windows_days"] == (
            [7] if seven_days_complete else []
        )
        (row,) = records(output / FEATURES)
        assert row["customer_id"] == "A" and row["recency_days"] == (
            7 if seven_days_complete else 6
        )
        assert_windows(row, [(1, "7") if seven_days_complete else None, None, None, None])

    failure = tmp_path / "out-of-coverage"
    result = activity(source, failure, start="2020-07-02T00:00:00", cutoff="2020-07-20T00:00:00")
    assert result.returncode == 1
    assert (failure / "fatal.json").is_file()
    assert not (failure / "manifest.json").exists()
    invalid = tmp_path / "invalid"
    assert activity(source, invalid, start="2020-07-02T00:00:00").returncode == 64
    assert not invalid.exists()


@pytest.mark.parametrize("price", ["6E+37", "1E-39"], ids=["group-overflow", "scale-overflow"])
def test_unrepresentable_amount_leaves_only_failure_diagnostics(tmp_path: Path, price: str) -> None:
    source, output = tmp_path / "source", tmp_path / "failed"
    run_clean(source, [(key, "P", "1", RECENT, price, "A") for key in ("FIRST", "SECOND")])
    source_hash = sha256(source / "raw" / "raw_transactions.jsonl")
    result = activity(source, output)
    assert result.returncode == 1
    assert {path.name for path in output.iterdir()} == {"fatal.json"}
    assert sha256(source / "raw" / "raw_transactions.jsonl") == source_hash


def test_decimal_range_applies_to_the_finished_order(tmp_path: Path) -> None:
    source, output = tmp_path / "source", tmp_path / "features"
    run_clean(
        source,
        [("TINY", "P", "1", RECENT, price, "A") for price in ("1E-39", "9E-39")],
    )
    result = activity(source, output)
    assert result.returncode == 0, result.stderr
    (row,) = records(output / FEATURES)
    assert_windows(row, [(1, "1E-38")] * len(WINDOWS))


def test_order_precision_limit_applies_before_publication(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    source = tmp_path / "source"
    run_clean(source, [("BASKET", "P", "1", RECENT, price, "A") for price in ("10000", "0.01")])
    monkeypatch.setenv("REPEATLAB_MAX_ORDER_AMOUNT_DIGITS", "5")
    failed = tmp_path / "small-limit"
    assert activity(source, failed).returncode == 1
    assert {path.name for path in failed.iterdir()} == {"fatal.json"}
    assert "REPEATLAB_MAX_ORDER_AMOUNT_DIGITS" in document(failed / "fatal.json")["message"]
    monkeypatch.setenv("REPEATLAB_MAX_ORDER_AMOUNT_DIGITS", "7")
    output = tmp_path / "fits"
    assert activity(source, output).returncode == 0
    (row,) = records(output / FEATURES)
    assert_windows(row, [(1, "10000.01")] * len(WINDOWS))
