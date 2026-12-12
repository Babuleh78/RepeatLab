"""Verify development rows and temporal memberships before exposing inputs to baselines."""

import json
import re
from bisect import bisect_right
from collections.abc import Iterator
from dataclasses import dataclass, field, replace
from datetime import datetime, timedelta
from itertools import accumulate
from pathlib import Path
from typing import Any, Never

from repeatlab._artifacts import open_artifact
from repeatlab.cleaning import _identifier, _integer, _object, _pairs, _require, _text

_WINDOWS = (7, 30, 90, 180)
FEATURE_NAMES = (
    "recency_days",
    *(f"{name}_{w}d" for w in _WINDOWS for name in ("order_count", "sales_amount")),
)
type FeatureVector = tuple[float | None, ...]
_KEY = {"snapshot_time", "customer_id"}
_QUALITY = (
    "undated_rows",
    "dated_rows_without_invoice",
    "quarantined_history_invoices",
    "quarantined_target_invoices",
)
_SNAPSHOT = {
    "snapshot_time",
    "label_end",
    "customers",
    "complete_labels",
    "censored_labels",
    "positive_labels",
    "complete_windows_days",
    "decimal_scale",
    *_QUALITY,
}
_AMOUNT = re.compile(r"(0|[1-9][0-9]*)(?:\.([0-9]+))?")


@dataclass(frozen=True, slots=True)
class Fold:
    cutoff: str
    train_rows: int
    train_positives: int
    validation_features: dict[str, int]
    validation_labels: dict[str, int]


@dataclass(frozen=True, slots=True)
class DevelopmentDataset:
    folds: tuple[Fold, ...]


@dataclass(frozen=True, slots=True)
class FitFold:
    baseline: Fold
    training: Iterator[tuple[FeatureVector, int]]
    validation: dict[str, FeatureVector]


@dataclass(frozen=True, slots=True)
class CalibrationSplit:
    calibration: FitFold
    label_end: str
    validation: tuple[tuple[Fold, dict[str, FeatureVector]], ...]


@dataclass(slots=True)
class _Snapshot:
    end: str
    complete: bool
    age_days: int
    windows: tuple[int, ...]
    scale: int
    audit: dict[str, Any]
    recency: dict[str, int] = field(default_factory=dict)
    labels: dict[str, int | None] = field(default_factory=dict)
    vectors: dict[str, FeatureVector] = field(default_factory=dict)
    positives: int = 0


def _json_int(value: str) -> int:
    _require(len(value) <= 19, "oversized integer")
    result = int(value)
    _require(0 <= result < 2**63, "out-of-range integer")
    return result


def _invalid_number(_: str) -> Never:
    raise ValueError("unexpected JSON number")


def _parse(payload: bytes) -> dict[str, Any]:
    node = json.loads(
        payload.decode("utf-8"),
        object_pairs_hook=_pairs,
        parse_int=_json_int,
        parse_float=_invalid_number,
        parse_constant=_invalid_number,
    )
    if not isinstance(node, dict):
        raise ValueError("expected JSON object")
    return node


def _document(path: Path) -> dict[str, Any]:
    with open_artifact(path) as stream:
        return _parse(stream.read())


def _rows(path: Path, keys: set[str]) -> Iterator[dict[str, Any]]:
    with open_artifact(path) as stream:
        for line in stream:
            yield _object(_parse(line), keys)


def _stamp(time: datetime) -> str:
    stamp = time.isoformat(timespec="microseconds")
    return stamp.rstrip("0").rstrip(".")


def _time(value: Any) -> datetime:
    time = datetime.fromisoformat(_text(value))
    _require(time.tzinfo is None and _stamp(time) == value, "invalid calendar time")
    return time


def _dates(value: Any) -> list[datetime]:
    _require(type(value) is list and bool(value), "invalid calendar dates")
    dates = [_time(v) for v in value]
    _require(dates == sorted(set(dates)), "invalid calendar order")
    return dates


def _indexed(
    value: Any, keys: set[str], key: str, expected: list[str]
) -> dict[str, dict[str, Any]]:
    _require(type(value) is list and len(value) == len(expected), "invalid audit dimensions")
    result = {}
    for row in value:
        node = _object(row, keys)
        stamp = _text(node[key])
        _require(stamp not in result, "duplicate audit date")
        result[stamp] = node
    _require(result.keys() == set(expected), "wrong audit dates")
    return result


def _snapshots(
    manifest: dict[str, Any], audit: dict[str, Any]
) -> tuple[dict[str, _Snapshot], list[str]]:
    _require(
        manifest["schema"] == "repeatlab-development-dataset"
        and _integer(manifest["schema_version"]) == 1
        and manifest["status"] == "completed"
        and manifest["feature_version"] == "activity-v1"
        and manifest["policy_version"] == "event-time-v1"
        and _integer(manifest["lookback_days"]) == 180
        and _integer(manifest["horizon_days"]) == 30
        and manifest["feature_allowlist"] == list(FEATURE_NAMES),
        "invalid development contract",
    )
    calendar = _object(
        manifest["calendar"],
        {"schema_version", "observed_from", "observed_until", "snapshot_times", "validation_times"},
    )
    _require(
        _integer(calendar["schema_version"]) == _integer(audit["schema_version"]) == 1,
        "invalid calendar or audit version",
    )
    start, stop = _time(calendar["observed_from"]), _time(calendar["observed_until"])
    dates = _dates(calendar["snapshot_times"])
    cutoffs = _dates(calendar["validation_times"])
    _require(
        start < stop and start <= dates[0] and dates[-1] <= stop and set(cutoffs) <= set(dates),
        "invalid observation bounds",
    )
    records = _indexed(audit["snapshots"], _SNAPSHOT, "snapshot_time", [_stamp(t) for t in dates])
    snapshots = {}
    errors = False
    previous: dict[str, Any] | None = None
    for time in dates:
        stamp = _stamp(time)
        record = records[stamp]
        end = time + timedelta(days=30)
        age = (time - start).days
        windows = tuple(w for w in _WINDOWS if w <= age)
        scale = _integer(record["decimal_scale"])
        _require(scale <= 38 and record["label_end"] == _stamp(end), "invalid snapshot audit")
        coverage = record["complete_windows_days"]
        _require(
            type(coverage) is list and tuple(_integer(w) for w in coverage) == windows,
            "invalid window coverage",
        )
        quality = [_integer(record[name]) for name in _QUALITY]
        errors |= any(quality)
        if previous is not None:
            _require(
                record["undated_rows"] == previous["undated_rows"]
                and record["dated_rows_without_invoice"] >= previous["dated_rows_without_invoice"]
                and record["quarantined_history_invoices"]
                >= previous["quarantined_history_invoices"],
                "inconsistent historical quality counts",
            )
        if time == start:
            _require(
                _integer(record["customers"]) == record["quarantined_history_invoices"] == 0,
                "activity before observation began",
            )
        snapshots[stamp] = _Snapshot(_stamp(end), end <= stop, age, windows, scale, record)
        previous = record
    _require(manifest["data_status"] == ("quarantined" if errors else "ok"), "invalid data status")
    return snapshots, [_stamp(t) for t in cutoffs]


def _coefficient(value: Any, scale: int) -> int:
    _require(isinstance(value, str) and len(value) <= 40, "invalid sales amount")
    match = _AMOUNT.fullmatch(value)
    if match is None:
        raise ValueError("invalid sales amount")
    whole, fraction = match[1], match[2] or ""
    _require(
        len(fraction) == scale and len(whole.lstrip("0")) + scale <= 38,
        "invalid sales amount precision",
    )
    return int(whole + fraction)


def _feature(row: dict[str, Any], snap: _Snapshot) -> int:
    recency = _integer(row["recency_days"])
    _require(recency <= min(snap.age_days, 180), "invalid recency")
    last_count, last_amount = 0, 0
    for days in _WINDOWS:
        count, amount = row[f"order_count_{days}d"], row[f"sales_amount_{days}d"]
        if days not in snap.windows:
            _require(count is None and amount is None, "values in incomplete window")
            continue
        count, amount = _integer(count), _coefficient(amount, snap.scale)
        _require(
            count >= last_count
            and amount >= last_amount
            and (count == last_count) == (amount == last_amount),
            "inconsistent cumulative activity",
        )
        if recency < days or days == 180:
            _require(count > 0, "missing observed purchase")
        elif recency > days:
            _require(count == 0, "unexpected observed purchase")
        last_count, last_amount = count, amount
    return recency


def _read_observations(
    source: Path, snapshots: dict[str, _Snapshot], model_dates: set[str]
) -> None:
    for row in _rows(source / "features.jsonl", _KEY | set(FEATURE_NAMES)):
        time = _text(row["snapshot_time"])
        snap = snapshots[time]
        customer = _identifier(row["customer_id"])
        _require(customer not in snap.recency, "duplicate feature key")
        snap.recency[customer] = _feature(row, snap)
        if time in model_dates:
            # Convert validated decimal strings in their original monetary units.
            snap.vectors[customer] = tuple(
                None if row[name] is None else float(row[name]) for name in FEATURE_NAMES
            )
    for row in _rows(source / "labels.jsonl", _KEY | {"label_end", "status", "label"}):
        snap = snapshots[_text(row["snapshot_time"])]
        customer = _identifier(row["customer_id"])
        _require(customer in snap.recency and customer not in snap.labels, "invalid label key")
        _require(row["label_end"] == snap.end, "invalid label availability")
        value = row["label"]
        if snap.complete:
            _require(row["status"] == "complete" and _integer(value) <= 1, "invalid mature label")
            snap.positives += value
        else:
            _require(row["status"] == "censored" and value is None, "invalid censored label")
        snap.labels[customer] = value
    for snap in snapshots.values():
        count = len(snap.recency)
        _require(len(snap.labels) == count, "missing label")
        audit = snap.audit
        _require(
            _integer(audit["customers"]) == count
            and _integer(audit["complete_labels"]) == (count if snap.complete else 0)
            and _integer(audit["censored_labels"]) == (0 if snap.complete else count)
            and (
                _integer(audit["positive_labels"]) == snap.positives
                if snap.complete
                else audit["positive_labels"] is None
            ),
            "inconsistent snapshot counts",
        )


def _verify_assignments(
    source: Path, snapshots: dict[str, _Snapshot], cutoffs: list[str]
) -> dict[str, int]:
    # One shared customer index per snapshot and one byte per eligible fold membership.
    # This accepts shuffled rows without retaining every repeated ID and timestamp string.
    positions = {
        time: {customer: index for index, customer in enumerate(snap.labels)}
        for time, snap in snapshots.items()
    }
    seen: dict[str, dict[str, bytearray]] = {cutoff: {} for cutoff in cutoffs}
    totals = dict.fromkeys(cutoffs, 0)
    for row in _rows(
        source / "split_manifest.jsonl", _KEY | {"fold_id", "role", "label_available_at"}
    ):
        cutoff, time, customer = (
            _text(row["fold_id"]),
            _text(row["snapshot_time"]),
            _identifier(row["customer_id"]),
        )
        groups = seen[cutoff]
        snap = snapshots[time]
        index = positions[time][customer]
        _require(
            snap.complete and row["label_available_at"] == snap.end,
            "invalid split key",
        )
        _require(
            (row["role"] == "validation" and time == cutoff)
            or (row["role"] == "train" and snap.end <= cutoff),
            "ineligible split role",
        )
        if time not in groups:
            groups[time] = bytearray(len(snap.labels))
        keys = groups[time]
        _require(keys[index] == 0, "duplicate split assignment")
        keys[index] = 1
        totals[cutoff] += 1
    return totals


def _read(
    source: Path, model_rows: bool, refit: bool
) -> tuple[dict[str, _Snapshot], list[tuple[Fold, int]]]:
    manifest = _document(source / "manifest.json")
    audit = _object(_document(source / "audit.json"), {"schema_version", "snapshots", "folds"})
    snapshots, cutoffs = _snapshots(manifest, audit)
    model_dates: set[str] = set()
    if refit:
        _require(all(snap.complete for snap in snapshots.values()), "Incomplete training horizon")
        model_dates.update(snapshots)
    elif model_rows:
        model_dates.update(t for t in cutoffs if snapshots[t].complete)
        model_dates.update(t for t, snap in snapshots.items() if snap.end <= cutoffs[-1])
    _read_observations(source, snapshots, model_dates)
    actual = _verify_assignments(source, snapshots, cutoffs)
    records = _indexed(
        audit["folds"],
        {"fold_id", "train_rows", "validation_rows", "immature_train_rows"},
        "fold_id",
        cutoffs,
    )
    # Every label becomes available exactly 30 days after its snapshot. Ends therefore
    # follow calendar order and the eligible training snapshots form a prefix at each cutoff.
    ends = [snap.end for snap in snapshots.values()]
    rows = list(accumulate((len(snap.labels) for snap in snapshots.values()), initial=0))
    positives = list(accumulate((snap.positives for snap in snapshots.values()), initial=0))
    folds = []
    for i, (cutoff, snap) in enumerate(snapshots.items()):
        if cutoff not in records:
            continue
        mature = bisect_right(ends, cutoff)
        train_rows = rows[mature]
        immature = rows[i] - train_rows
        features = dict(sorted(snap.recency.items())) if snap.complete else {}
        labels = {
            customer: label for customer in features if (label := snap.labels[customer]) is not None
        }
        record = records[cutoff]
        _require(
            actual[cutoff] == train_rows + len(labels)
            and _integer(record["train_rows"]) == train_rows
            and _integer(record["validation_rows"]) == len(labels)
            and _integer(record["immature_train_rows"]) == immature,
            "inconsistent fold counts or missing assignments",
        )
        fold = Fold(cutoff, train_rows, positives[mature], features, labels)
        folds.append((fold, mature))
    return snapshots, folds


def _verified(
    source: Path, *, model_rows: bool, refit: bool = False
) -> tuple[dict[str, _Snapshot], list[tuple[Fold, int]]]:
    try:
        snapshots, windows = _read(source, model_rows, refit)
        if model_rows:
            for snap in snapshots.values():
                snap.vectors = dict(sorted(snap.vectors.items()))
        return snapshots, windows
    except (ValueError, KeyError, OSError, OverflowError, RecursionError):
        # Parser and filesystem exceptions can carry customer values or operator paths.
        raise ValueError("Invalid development dataset") from None


def read_development_dataset(source: Path) -> DevelopmentDataset:
    """Read baseline inputs without materializing the training feature table."""
    _, windows = _verified(source, model_rows=False)
    return DevelopmentDataset(tuple(fold for fold, _mature in windows))


def _training(snapshots: tuple[_Snapshot, ...]) -> Iterator[tuple[FeatureVector, int]]:
    for snap in snapshots:
        for customer, vector in snap.vectors.items():
            label = snap.labels[customer]
            assert label is not None  # The entire snapshot's horizon ended by the cutoff.
            yield vector, label


def read_model_folds(source: Path) -> Iterator[FitFold]:
    """Verify all assignments, then expose one mature training prefix at a time."""
    snapshots, windows = _verified(source, model_rows=True)
    ordered = tuple(snapshots.values())
    for fold, mature in windows:
        yield FitFold(fold, _training(ordered[:mature]), snapshots[fold.cutoff].vectors.copy())


def read_calibration_split(source: Path, calibration_time: str) -> CalibrationSplit:
    """Freeze the training prefix at the calibration snapshot for all later evaluations."""
    snapshots, windows = _verified(source, model_rows=True)
    cohort = snapshots.get(calibration_time)
    if cohort is None or cohort.end > windows[0][0].cutoff:
        raise ValueError("Calibration must mature before the first evaluation")
    training = tuple(snap for snap in snapshots.values() if snap.end <= calibration_time)
    train_rows = sum(len(snap.labels) for snap in training)
    positives = sum(snap.positives for snap in training)
    calibration = Fold(
        calibration_time,
        train_rows,
        positives,
        cohort.recency,
        {key: value for key, value in cohort.labels.items() if value is not None},
    )
    validation = tuple(
        (
            replace(fold, train_rows=train_rows, train_positives=positives),
            snapshots[fold.cutoff].vectors,
        )
        for fold, _ in windows
    )
    return CalibrationSplit(
        FitFold(calibration, _training(training), cohort.vectors), cohort.end, validation
    )


@dataclass(frozen=True, slots=True)
class FinalTraining:
    training: Iterator[tuple[FeatureVector, int]]
    rows: int
    positives: int
    snapshots: int
    audit: tuple[dict[str, Any], ...]
    folds: tuple[Fold, ...]


def read_final_training(source: Path) -> FinalTraining:
    """Refit once across the whole verified panel, including the last validation date."""
    snapshots, windows = _verified(source, model_rows=True, refit=True)
    ordered = tuple(snapshots.values())
    rows = sum(len(snap.labels) for snap in ordered)
    positives = sum(snap.positives for snap in ordered)
    _require(0 < positives < rows, "Both classes are required for refitting")
    return FinalTraining(
        _training(ordered),
        rows,
        positives,
        len(ordered),
        tuple(snap.audit for snap in ordered),
        tuple(fold for fold, _ in windows),
    )
