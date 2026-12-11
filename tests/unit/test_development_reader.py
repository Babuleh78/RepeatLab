"""Semantic checks on synthetic development artifacts after the Java integrity check."""

import json
from pathlib import Path
from typing import Any

import pytest

from repeatlab._development import FEATURE_NAMES, read_development_dataset, read_model_folds

JAN = "2021-01-01T00:00:00"
FEB = "2021-02-01T00:00:00"
MAR = "2021-03-01T00:00:00"
WINDOWS = (7, 30, 90, 180)


def _example() -> dict[str, Any]:
    allowlist = ["recency_days"]
    for w in WINDOWS:
        allowlist.extend([f"order_count_{w}d", f"sales_amount_{w}d"])
    manifest = {
        "schema": "repeatlab-development-dataset",
        "schema_version": 1,
        "feature_version": "activity-v1",
        "policy_version": "event-time-v1",
        "status": "completed",
        "data_status": "ok",
        "lookback_days": 180,
        "horizon_days": 30,
        "feature_allowlist": allowlist,
        "calendar": {
            "schema_version": 1,
            "observed_from": "2020-12-01T00:00:00",
            "observed_until": "2021-03-03T00:00:00",
            "snapshot_times": [JAN, FEB, MAR],
            "validation_times": [FEB, MAR],
        },
    }
    snapshots = []
    features = []
    labels = []
    for time, end, complete, windows in (
        (JAN, "2021-01-31T00:00:00", True, [7, 30]),
        (FEB, "2021-03-03T00:00:00", True, [7, 30]),
        (MAR, "2021-03-31T00:00:00", False, [7, 30, 90]),
    ):
        feature: dict[str, Any] = {"snapshot_time": time, "customer_id": "S1", "recency_days": 7}
        for w in WINDOWS:
            feature[f"order_count_{w}d"] = None if w not in windows else int(w > 7)
            feature[f"sales_amount_{w}d"] = (
                None if w not in windows else "0.00" if w == 7 else "1.25"
            )
        features.append(feature)
        labels.append(
            {
                "snapshot_time": time,
                "customer_id": "S1",
                "label_end": end,
                "label": 1 if complete else None,
                "status": "complete" if complete else "censored",
            }
        )
        snapshots.append(
            {
                "snapshot_time": time,
                "label_end": end,
                "customers": 1,
                "complete_labels": int(complete),
                "censored_labels": int(not complete),
                "positive_labels": 1 if complete else None,
                "complete_windows_days": windows,
                "decimal_scale": 2,
                "undated_rows": 0,
                "dated_rows_without_invoice": 0,
                "quarantined_history_invoices": 0,
                "quarantined_target_invoices": 0,
            }
        )
    folds = [
        {"fold_id": FEB, "train_rows": 1, "validation_rows": 1, "immature_train_rows": 0},
        {"fold_id": MAR, "train_rows": 1, "validation_rows": 0, "immature_train_rows": 1},
    ]
    return {
        "manifest.json": manifest,
        "audit.json": {"schema_version": 1, "snapshots": snapshots, "folds": folds},
        "features.jsonl": features,
        "labels.jsonl": labels,
        "split_manifest.jsonl": [
            {
                "fold_id": fold,
                "snapshot_time": time,
                "role": role,
                "customer_id": "S1",
                "label_available_at": labels[idx]["label_end"],
            }
            for fold, time, role, idx in [
                (FEB, JAN, "train", 0),
                (FEB, FEB, "validation", 1),
                (MAR, JAN, "train", 0),
            ]
        ],
    }


def _write(path: Path, files: dict[str, Any]) -> None:
    for name, value in files.items():
        payload = (
            "".join(json.dumps(row) + "\n" for row in reversed(value))
            if name.endswith(".jsonl")
            else json.dumps(value)
        )
        (path / name).write_text(payload, encoding="utf-8")


def test_read_verified_folds(tmp_path: Path) -> None:
    _write(tmp_path, _example())
    first, censored = read_development_dataset(tmp_path).folds
    assert (first.cutoff, first.train_rows, first.train_positives) == (FEB, 1, 1)
    assert first.validation_features == {"S1": 7}
    assert first.validation_labels == {"S1": 1}
    assert (censored.train_rows, censored.train_positives) == (1, 1)
    assert censored.validation_features == censored.validation_labels == {}


def test_training_counts_include_labels_maturing_exactly_at_cutoff(tmp_path: Path) -> None:
    files = _example()
    cutoff = "2021-03-03T00:00:00"
    calendar = files["manifest.json"]["calendar"]
    calendar["snapshot_times"].append(cutoff)
    calendar["validation_times"].append(cutoff)
    audit = files["audit.json"]
    files["labels.jsonl"][1]["label"] = 0
    audit["snapshots"][1]["positive_labels"] = 0
    audit["snapshots"].append(
        {
            **audit["snapshots"][2],
            "snapshot_time": cutoff,
            "label_end": "2021-04-02T00:00:00",
            "customers": 0,
            "censored_labels": 0,
            "decimal_scale": 0,
        }
    )
    audit["folds"].append(
        {
            "fold_id": cutoff,
            "train_rows": 2,
            "validation_rows": 0,
            "immature_train_rows": 1,
        }
    )
    first, second = files["split_manifest.jsonl"][:2]
    files["split_manifest.jsonl"].extend(
        [
            {**first, "fold_id": cutoff},
            {**second, "role": "train", "fold_id": cutoff},
        ]
    )
    _write(tmp_path, files)
    folds = read_development_dataset(tmp_path).folds
    assert [(fold.train_rows, fold.train_positives) for fold in folds] == [(1, 1), (1, 1), (2, 1)]
    assert [[label for _, label in fold.training] for fold in read_model_folds(tmp_path)] == [
        [1],
        [1],
        [1, 0],
    ]


def test_model_rows_preserve_units_missingness_and_key_order(tmp_path: Path) -> None:
    files = _example()
    files["audit.json"]["snapshots"][0]["decimal_scale"] = 3
    files["features.jsonl"][0].update(sales_amount_7d="0.000", sales_amount_30d="1.250")
    # Add a second buyer with a different label. Reverse each artifact independently on disk.
    for row in list(files["features.jsonl"][:2]):
        amount = "3.015" if row["snapshot_time"] == JAN else "3.02"
        files["features.jsonl"].append({**row, "customer_id": "S0", "sales_amount_30d": amount})
    for row in list(files["labels.jsonl"][:2]):
        files["labels.jsonl"].insert(0, {**row, "customer_id": "S0", "label": 0})
    files["split_manifest.jsonl"] += [
        {**row, "customer_id": "S0"} for row in files["split_manifest.jsonl"]
    ]
    for snap in files["audit.json"]["snapshots"][:2]:
        snap.update(customers=2, complete_labels=2)
    files["audit.json"]["folds"][0].update(train_rows=2, validation_rows=2)
    files["audit.json"]["folds"][1].update(train_rows=2, immature_train_rows=2)
    _write(tmp_path, files)

    baseline = read_development_dataset(tmp_path)
    first, censored = read_model_folds(tmp_path)
    assert baseline.folds == (first.baseline, censored.baseline)
    assert tuple(files["manifest.json"]["feature_allowlist"]) == FEATURE_NAMES
    train = list(first.training)
    assert train == [
        ((7, 0, 0, 1, 3.015, None, None, None, None), 0),
        ((7, 0, 0, 1, 1.25, None, None, None, None), 1),
    ]
    assert list(first.validation) == ["S0", "S1"]
    assert first.validation["S0"] == (7, 0, 0, 1, 3.02, None, None, None, None)
    assert list(censored.training) == train
    assert censored.validation == {}


def test_invalid_last_fold_rejected_before_first_model_is_exposed(tmp_path: Path) -> None:
    files = _example()
    files["audit.json"]["folds"][-1]["train_rows"] += 1
    _write(tmp_path, files)
    with pytest.raises(ValueError, match="^Invalid development dataset$"):
        next(read_model_folds(tmp_path))


@pytest.mark.parametrize(
    ("name", "index", "changes"),
    [
        ("features.jsonl", 0, {"label": 0}),
        ("features.jsonl", 0, {"recency_days": True}),
        ("features.jsonl", 0, {"sales_amount_30d": "1.234"}),
        ("features.jsonl", 0, {"order_count_90d": 0}),
        ("features.jsonl", 0, {"customer_id": "S2"}),
        ("labels.jsonl", 2, {"label": 1}),
        ("labels.jsonl", 1, {"label": False}),
        ("split_manifest.jsonl", 0, {"snapshot_time": FEB}),
        ("split_manifest.jsonl", 1, {"role": "train"}),
        ("split_manifest.jsonl", 2, {"label_available_at": MAR}),
    ],
)
def test_invalid_semantics(tmp_path: Path, name: str, index: int, changes: dict[str, Any]) -> None:
    files = _example()
    files[name][index].update(changes)
    _write(tmp_path, files)
    with pytest.raises(ValueError):
        read_development_dataset(tmp_path)


@pytest.mark.parametrize("filename", ["features.jsonl", "labels.jsonl", "split_manifest.jsonl"])
@pytest.mark.parametrize("duplicate", [True, False])
def test_duplicate_or_omitted_key(tmp_path: Path, filename: str, duplicate: bool) -> None:
    files = _example()
    rows = files[filename]
    if duplicate:
        rows.append(rows[0])
    else:
        rows.pop(0)
    _write(tmp_path, files)
    with pytest.raises(ValueError):
        read_development_dataset(tmp_path)


def test_empty_dates_keep_all_calendar_folds(tmp_path: Path) -> None:
    files = _example()
    for name in ("features.jsonl", "labels.jsonl", "split_manifest.jsonl"):
        files[name] = []
    for snap in files["audit.json"]["snapshots"]:
        for field in ("customers", "complete_labels", "censored_labels", "decimal_scale"):
            snap[field] = 0
        if snap["positive_labels"] is not None:
            snap["positive_labels"] = 0
    for fold in files["audit.json"]["folds"]:
        for field in ("train_rows", "validation_rows", "immature_train_rows"):
            fold[field] = 0
    _write(tmp_path, files)
    folds = read_development_dataset(tmp_path).folds
    assert [f.cutoff for f in folds] == [FEB, MAR]
    assert all(
        f.train_rows == f.train_positives == 0
        and not f.validation_features
        and not f.validation_labels
        for f in folds
    )


@pytest.mark.parametrize(
    ("section", "field", "value"),
    [
        ("snapshots", "complete_windows_days", [True, 30]),
        ("snapshots", "positive_labels", 0),
        ("snapshots", "customers", 2),
        ("snapshots", "undated_rows", 1),
        ("snapshots", "decimal_scale", True),
        ("folds", "train_rows", True),
        ("folds", "immature_train_rows", 1),
    ],
)
def test_audit_matches_calendar_and_observations(
    tmp_path: Path, section: str, field: str, value: object
) -> None:
    files = _example()
    files["audit.json"][section][0][field] = value
    _write(tmp_path, files)
    with pytest.raises(ValueError):
        read_development_dataset(tmp_path)


@pytest.mark.parametrize(
    "malformed",
    [b"NaN", b"0.5", b"{}{}", b"\xff"],
)
def test_strict_json_with_safe_errors(tmp_path: Path, malformed: bytes) -> None:
    _write(tmp_path, _example())
    with (tmp_path / "labels.jsonl").open("ab") as stream:
        stream.write(malformed)
    with pytest.raises(ValueError, match="^Invalid development dataset$"):
        read_development_dataset(tmp_path)


def test_duplicate_known_json_field_rejected(tmp_path: Path) -> None:
    _write(tmp_path, _example())
    path = tmp_path / "labels.jsonl"
    payload = path.read_bytes().replace(
        b'"customer_id": "S1"', b'"customer_id": "S2", "customer_id": "S1"'
    )
    path.write_bytes(payload)
    with pytest.raises(ValueError, match="^Invalid development dataset$"):
        read_development_dataset(tmp_path)


def test_immature_training_key_rejected_even_with_matching_counts(tmp_path: Path) -> None:
    files = _example()
    assigned = files["split_manifest.jsonl"][2]
    assigned["snapshot_time"] = FEB
    assigned["label_available_at"] = files["labels.jsonl"][1]["label_end"]
    _write(tmp_path, files)
    with pytest.raises(ValueError):
        read_development_dataset(tmp_path)
