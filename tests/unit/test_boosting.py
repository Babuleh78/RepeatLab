import json
from dataclasses import replace
from hashlib import sha256
from pathlib import Path

import numpy as np
import pytest

from repeatlab import boosting
from repeatlab._development import FeatureVector, FitFold, Fold
from repeatlab.boosting import _boosting_predictions
from repeatlab.purchase_models import _fold_matrices


def _row(count: float | None) -> FeatureVector:
    return (1, 1, 1, 1, 1, 1, 1, count, count)


def _mixed_training() -> list[tuple[FeatureVector, int]]:
    return [
        *[(_row(None), 1)] * 25,
        *[(_row(0), 0)] * 25,
        *[(_row(2), 1)] * 25,
    ]


def test_native_missing_values_and_observed_zero_survive_shared_matrix() -> None:
    training = _mixed_training()
    observed = {"missing": _row(None), "zero": _row(0), "two": _row(2)}
    data = _fold_matrices(iter(training), len(training), observed)
    original = data.x_train.copy()
    predictions = _boosting_predictions(data)
    np.testing.assert_array_equal(data.x_train, original)
    assert np.isnan(data.x_train[0, -1]) and data.x_train[25, -1] == 0.0
    assert predictions[0].score > 0.9
    assert predictions[1].score < 0.1
    assert predictions[2].score > 0.9
    extended = _fold_matrices(iter(training), len(training), {**observed, "later": _row(1e20)})
    assert _boosting_predictions(extended)[:3] == predictions
    assert all(p.p_purchase == p.score for p in predictions)


def test_no_valid_tree_split_still_returns_a_probability() -> None:
    training = [(_row(2), int(i == 1)) for i in range(4)]
    data = _fold_matrices(iter(training), len(training), {"a": _row(None), "b": _row(1e30)})
    assert [p.score for p in _boosting_predictions(data)] == pytest.approx([0.25, 0.25])


def test_boosting_ignores_windows_with_no_observed_training_values() -> None:
    def features(recency: int, long_window: float | None) -> FeatureVector:
        return (recency, 1, 1, 2, 2, long_window, long_window, long_window, long_window)

    training = [(features(i % 2 + 1, None), i % 2) for i in range(60)]
    data = _fold_matrices(training, 60, {"a": features(1, 0), "b": features(2, 1e30)})
    reference = replace(data, x_train=data.x_train[:, :5], x_valid=data.x_valid[:, :5])
    expected = _boosting_predictions(reference)
    assert expected[0].score < 0.1 and expected[1].score > 0.9
    assert _boosting_predictions(data) == expected
    changed = _fold_matrices(training, 60, {"a": features(1, 1e35), "b": features(2, None)})
    assert _boosting_predictions(changed) == expected
    assert np.isnan(data.x_train[:, 5:]).all()


def test_resource_receipt_and_future_label_isolation(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    source = tmp_path / "source"
    source.mkdir()
    (source / "manifest.json").write_bytes(b"synthetic panel")
    training = _mixed_training()
    features = {"a": _row(0), "b": _row(2)}
    outputs = []
    for i, labels in enumerate(({"a": 0, "b": 1}, {"a": 1, "b": 0})):
        output = tmp_path / f"output-{i}"
        output.mkdir()
        fold = Fold("2021-03-01T00:00:00", len(training), 50, {"a": 1, "b": 1}, labels)
        fit = FitFold(fold, iter(training), features)
        monkeypatch.setattr(boosting, "read_model_folds", lambda _, snapshot=fit: iter([snapshot]))
        assert boosting.main(["--input", str(source), "--output", str(output)]) == 0
        outputs.append(output)
        receipt = json.loads((output / "receipt.json").read_bytes())
        assert receipt["artifacts"] == {
            name: sha256((output / name).read_bytes()).hexdigest()
            for name in ("predictions.jsonl", "metrics.json", "resources.json")
        }
        usage = json.loads((output / "resources.json").read_bytes())
        assert usage["worker_peak_rss_bytes"] > 0
        assert set(usage["folds"][0]["fit_predict_seconds"]) == {"B2", "B3"}
        assert all(s >= 0 for s in usage["folds"][0]["fit_predict_seconds"].values())
    before, after = outputs
    assert (before / "predictions.jsonl").read_bytes() == (after / "predictions.jsonl").read_bytes()
    for output, ap in ((before, 1), (after, 0.5)):
        b3 = json.loads((output / "metrics.json").read_bytes())["folds"][0]["models"]["B3"]
        assert b3["metrics"]["average_precision"]["value"] == ap
        assert b3["metrics"]["log_loss"]["value"] > 0
        assert b3["metrics"]["brier_score"]["value"] > 0
        assert sum(group["rows"] for group in b3["reliability_bins"]) == 2


@pytest.mark.parametrize(
    ("targets", "reason"), [([], "empty_training"), ([1, 1], "one_class_training")]
)
def test_unavailable_models_skip_fit_and_record_null_times(
    targets: list[int], reason: str, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    source, output = tmp_path / "source", tmp_path / "output"
    source.mkdir()
    output.mkdir()
    (source / "manifest.json").write_bytes(b"synthetic panel")
    fold = Fold("2021-03-01T00:00:00", len(targets), sum(targets), {"a": 1}, {"a": 0})
    fit = FitFold(fold, iter([(_row(1), target) for target in targets]), {"a": _row(1)})
    monkeypatch.setattr(boosting, "read_model_folds", lambda _: iter([fit]))
    assert boosting.main(["--input", str(source), "--output", str(output)]) == 0
    usage = json.loads((output / "resources.json").read_bytes())
    assert usage["folds"][0]["fit_predict_seconds"] == {"B2": None, "B3": None}
    results = json.loads((output / "metrics.json").read_bytes())["folds"][0]["models"]
    assert results["B1"]["status"] == "ok"
    assert results["B3"]["reason"] == results["B2"]["reason"] == reason


def test_resource_publication_failure_rolls_back_predictions_and_metrics(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    source, output = tmp_path / "source", tmp_path / "output"
    source.mkdir()
    output.mkdir()
    (source / "manifest.json").write_bytes(b"synthetic panel")
    existing = output / "resources.json"
    existing.write_bytes(b"keep existing")
    fold = FitFold(Fold("2021-03-01T00:00:00", 0, 0, {}, {}), iter(()), {})
    monkeypatch.setattr(boosting, "read_model_folds", lambda _: iter([fold]))
    assert boosting.main(["--input", str(source), "--output", str(output)]) == 1
    assert list(output.iterdir()) == [existing]
    assert existing.read_bytes() == b"keep existing"
