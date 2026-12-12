"""Exercise segment definitions independently from the evaluation file reader."""

import json
from hashlib import sha256
from pathlib import Path
from typing import Any

import pytest
from test_development_reader import FEB, JAN, MAR, WINDOWS, _example, _write

from repeatlab import segments
from repeatlab._development import Fold
from repeatlab.baselines import Prediction

_WHOLE = "1" + "0" * 35


def _panel(*, reference_rows: int = 11) -> dict[str, Any]:
    files = _example()
    files["manifest.json"]["calendar"].update(
        observed_from="2020-05-01T00:00:00", observed_until="2021-04-01T00:00:00"
    )
    snapshots = files["audit.json"]["snapshots"]
    files["features.jsonl"], files["labels.jsonl"], files["split_manifest.jsonl"] = [], [], []
    for snap, count, hits in zip(snapshots, (reference_rows, 200, 300), (0, 20, 150), strict=True):
        time = snap["snapshot_time"]
        snap.update(
            customers=count,
            complete_labels=count,
            positive_labels=hits,
            censored_labels=0,
            complete_windows_days=list(WINDOWS),
        )
        for i in range(count):
            key = {"snapshot_time": time, "customer_id": f"private-{i}"}
            total = f"{_WHOLE}.{i:02}" if time == JAN else f"{_WHOLE}.0{8 + i % 2}"
            row: dict[str, Any] = {**key, "recency_days": 1}
            for days in WINDOWS:
                row[f"order_count_{days}d"] = 2 if days == 180 and i % 2 else 1
                row[f"sales_amount_{days}d"] = "1.00" if days < 180 and i % 2 else total
            files["features.jsonl"].append(row)
            end = snap["label_end"]
            files["labels.jsonl"].append(
                dict(key, label=int(i < hits), status="complete", label_end=end)
            )
            for cutoff in (FEB, MAR):
                if time == JAN or time == cutoff:
                    files["split_manifest.jsonl"].append(
                        dict(
                            key,
                            fold_id=cutoff,
                            role="train" if time == JAN else "validation",
                            label_available_at=end,
                        )
                    )
    for fold, count in zip(files["audit.json"]["folds"], (200, 300), strict=True):
        fold.update(
            train_rows=reference_rows,
            validation_rows=count,
            immature_train_rows=200 if fold["fold_id"] == MAR else 0,
        )
    return files


def _scores(
    directory: Path,
    folds: tuple[Fold, ...],
    *,
    calibrated: bool,
    calibration_counts: tuple[int, int] | None = None,
) -> dict[str, dict[str, dict[str, Prediction]]]:
    if calibrated:
        assert calibration_counts is not None
        assert all(f.train_rows == f.train_positives == 0 for f in folds)
        assert calibration_counts in {(11, 0), (1, 1), (0, 0)}
    else:
        assert calibration_counts is None
    names = ("B3", "B3_calibrated") if calibrated else ("B0", "B1", "B2", "B3")
    result: dict[str, dict[str, dict[str, Prediction]]] = {}
    for fold in folds:
        result[fold.cutoff] = {}
        for name in names:
            score = 0.8 if calibrated else 0.2
            probability = 0.3 if name == "B3_calibrated" else score
            result[fold.cutoff][name] = {
                key: Prediction(key, score, None if name == "B1" else probability)
                for key in fold.validation_labels
                if not (fold.cutoff == MAR and name == "B2")
            }
    return result


def _args(tmp_path: Path, monkeypatch: pytest.MonkeyPatch, files: dict[str, Any]) -> list[str]:
    monkeypatch.setattr(segments, "read_evaluation", _scores)
    args = []
    for name in ("input", "boosting", "calibration", "output"):
        path = tmp_path / name
        path.mkdir()
        args.extend([f"--{name}", str(path)])
        if name == "input":
            _write(path, files)
        elif name != "output":
            fields = {"calibration_time": JAN} if name == "calibration" else {"name": name}
            (path / "manifest.json").write_text(json.dumps(fields), encoding="utf-8")
    return [*args, "--reference-time", JAN]


def test_exact_threshold_ties_separate_models_and_equal_date_macro(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    args = _args(tmp_path, monkeypatch, _panel())
    assert segments.main(args) == 0
    directory = tmp_path / "output"
    payload = (directory / "segments.json").read_bytes()
    assert b"private-" not in payload
    data = json.loads(payload)
    assert data["reference_rows"] == 11 and data["large_threshold"] == f"{_WHOLE}.09"
    first, second = data["folds"]
    assert first["validation_rows"] == 200 and second["validation_rows"] == 300
    groups = {(g["dimension"], g["segment"]): g for g in first["groups"]}
    assert len(groups) == 9
    for dimension in ("orders", "activity", "spend"):
        assert groups[dimension, "unknown"]["rows"] == 0
        assert sum(g["rows"] for (d, _), g in groups.items() if d == dimension) == 200
    for key in (("orders", "multiple"), ("activity", "earlier"), ("spend", "large")):
        group = groups[key]
        assert group["rows"] == 100 and group["positives"] == 10 and group["status"] == "ok"
        assert group["boosting"]["B1"]["mean_probability"] is None
        assert group["boosting"]["B3"]["mean_probability"] == pytest.approx(0.2)
        assert group["calibration"]["B3"]["mean_probability"] == pytest.approx(0.8)
        assert group["calibration"]["B3_calibrated"]["mean_probability"] == pytest.approx(0.3)
        top = group["boosting"]["B3"]["top"]
        assert [q["quota"] for q in top] == [5, 10, 20]
        ranked = sorted(range(1, 200, 2), key=lambda i: sha256(f"private-{i}".encode()).digest())
        assert top[1]["true_positives"] == sum(i < 20 for i in ranked[:10])

    large = next(g for g in data["macro"] if g["segment"] == "large")
    assert large["prevalence"]["mean"] == pytest.approx(0.3)
    assert large["boosting"]["B3"]["metrics"]["average_precision"]["mean"] == pytest.approx(0.3)
    assert large["boosting"]["B2"]["metrics"]["log_loss"]["defined_folds"] == 1
    assert large["boosting"]["B1"]["mean_probability"]["defined_folds"] == 0
    assert large["calibration"]["B3"]["mean_probability"]["mean"] == pytest.approx(0.8)
    receipt = json.loads((directory / "receipt.json").read_bytes())
    assert receipt["artifacts"] == {"segments.json": sha256(payload).hexdigest()}
    for name in ("input", "boosting", "calibration"):
        expected = sha256((tmp_path / name / "manifest.json").read_bytes()).hexdigest()
        assert receipt[name + "_manifest_sha256"] == expected


@pytest.mark.parametrize("empty", [False, True])
def test_incomplete_windows_empty_reference_and_censored_outcomes(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, empty: bool
) -> None:
    files = _panel(reference_rows=0) if empty else _example()
    assert segments.main(_args(tmp_path, monkeypatch, files)) == 0
    data = json.loads((tmp_path / "output" / "segments.json").read_bytes())
    assert data["large_threshold"] is None and data["reference_rows"] == 0
    first, second = data["folds"]
    for group in first["groups"]:
        if group["segment"] == "unknown" and (group["dimension"] == "spend" or not empty):
            assert group["rows"] == first["validation_rows"]
            assert group["status"] == "insufficient_data"
            assert group["boosting"] == group["calibration"] == {}
    if not empty:
        assert second["validation_rows"] == 0 and not any(g["rows"] for g in second["groups"])


@pytest.mark.parametrize(
    ("rows", "hits", "reason"),
    [(99, 50, "too_few_rows"), (100, 9, "too_few_positives"), (100, 91, "too_few_negatives")],
)
def test_small_groups_suppress_scores(rows: int, hits: int, reason: str) -> None:
    assert segments._small_group(rows, hits) == reason
    assert segments._small_group(100, 10) is None
    assert segments._small_group(100, 90) is None


def test_order_count_and_depth_are_independent(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    files = _panel()
    for row in files["features.jsonl"]:
        if row["snapshot_time"] != FEB:
            continue
        if row["customer_id"] == "private-0":
            # One order exactly 180 days ago belongs only to the earlier half.
            row["recency_days"] = 180
            for days in (7, 30, 90):
                row[f"order_count_{days}d"] = 0
                row[f"sales_amount_{days}d"] = "0.00"
        elif row["customer_id"] == "private-21":
            # Both orders fall in the recent half. The left boundary at 90 days is inclusive.
            row["order_count_90d"] = 2
            row["sales_amount_90d"] = row["sales_amount_180d"]
    assert segments.main(_args(tmp_path, monkeypatch, files)) == 0
    data = json.loads((tmp_path / "output" / "segments.json").read_bytes())
    groups = {g["segment"]: g for g in data["folds"][0]["groups"]}
    assert groups["one"]["positives"] == groups["multiple"]["positives"] == 10
    assert groups["earlier"]["positives"] == 11
    assert groups["recent_only"]["positives"] == 9
    assert groups["recent_only"]["reason"] == "too_few_positives"
    assert groups["recent_only"]["boosting"] == groups["recent_only"]["calibration"] == {}
    recent = next(g for g in data["macro"] if g["segment"] == "recent_only")
    assert recent["prevalence"] == {"mean": 0.5, "defined_folds": 1, "total_folds": 2}
    assert recent["calibration"]["B3"]["metrics"]["log_loss"]["defined_folds"] == 1


@pytest.mark.parametrize("reference", [FEB, MAR, "2020-12-15T00:00:00"])
def test_reference_must_precede_validation_and_be_present(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, reference: str
) -> None:
    args = _args(tmp_path, monkeypatch, _example())
    args[-1] = reference
    assert segments.main(args) == 1
    assert not list((tmp_path / "output").iterdir())


@pytest.mark.parametrize("cutoff", [FEB, "2020-12-01T00:00:00"])
def test_frozen_calibration_must_be_present_and_mature(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, cutoff: str
) -> None:
    args = _args(tmp_path, monkeypatch, _example())
    (tmp_path / "calibration" / "manifest.json").write_text(
        json.dumps({"calibration_time": cutoff}), encoding="utf-8"
    )
    assert segments.main(args) == 1
    assert not list((tmp_path / "output").iterdir())


def test_existing_receipt_rolls_back_only_new_files(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    args = _args(tmp_path, monkeypatch, _example())
    output = tmp_path / "output"
    marker = output / "receipt.json"
    marker.write_bytes(b"existing")
    assert segments.main(args) == 1
    assert list(output.iterdir()) == [marker] and marker.read_bytes() == b"existing"
