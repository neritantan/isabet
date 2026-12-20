import hashlib
import json
from datetime import UTC, datetime

import pytest
from isabet_cloud_api.models import LATEST_KEY, LatestError, latest_errors
from isabet_cloud_api.upload import UploadError, upload

NOW = datetime(2026, 12, 20, 10, 0, 0, tzinfo=UTC)


def make_folder(tmp_path, name="uc", version="0.1.0", formats=("onnx",), corrupt=None):
    folder = tmp_path / f"{name}-{version}"
    folder.mkdir()
    files, shas = {}, {}
    for fmt in formats:
        fname = f"{name}.{fmt}"
        data = f"fake {fmt} bytes {version}".encode()
        (folder / fname).write_bytes(data)
        files[fmt] = fname
        shas[fmt] = hashlib.sha256(data).hexdigest()
    if corrupt:
        (folder / files[corrupt]).write_bytes(b"changed after the card was made")
    card = {
        "schema_version": 1,
        "model": name,
        "model_no": 2,
        "version": version,
        "files": files,
        "sha256": shas,
        "mindspore_lite_version": "2.7.0",
        "input": {
            "shape": [1, 3, 320, 320],
            "dtype": "float32",
            "layout": "NCHW",
            "color": "RGB",
            "range": [0, 1],
            "resize": "letterbox",
        },
        "output": {
            "format": "xyxy_score_class",
            "classes": ["tip"],
            "coords": "input_pixels",
        },
        "postprocess": {"score_min": 0.25, "nms_iou": 0.5},
    }
    (folder / "model_card.json").write_text(json.dumps(card))
    return folder


def run(folder, storage, **kw):
    lines = []
    latest = upload(folder, storage, now=lambda: NOW, out=lines.append, **kw)
    return latest, lines


def test_upload_files_card_and_latest(tmp_path, storage):
    folder = make_folder(tmp_path, formats=("onnx", "ms"))
    latest, lines = run(folder, storage)
    assert set(storage.objects) == {
        "models/uc/0.1.0/uc.onnx",
        "models/uc/0.1.0/uc.ms",
        "models/uc/0.1.0/model_card.json",
        LATEST_KEY,
    }
    assert (
        storage.objects["models/uc/0.1.0/uc.onnx"] == (folder / "uc.onnx").read_bytes()
    )
    stored = json.loads(storage.objects[LATEST_KEY])
    assert stored == latest
    assert latest_errors(stored) == []
    assert stored["models"]["uc"]["uploaded_at"] == "2026-12-20T10:00:00Z"
    assert lines[-1] == "done"


def test_dry_run_writes_nothing(tmp_path, storage):
    latest, lines = run(make_folder(tmp_path), storage, dry_run=True)
    assert storage.objects == {}
    assert latest["models"]["uc"]["version"] == "0.1.0"
    assert all(line.startswith("[dry run]") for line in lines)


def test_sha_mismatch_refused(tmp_path, storage):
    with pytest.raises(UploadError, match="sha256 mismatch"):
        run(make_folder(tmp_path, corrupt="onnx"), storage)
    assert storage.objects == {}


def test_model_info_without_card(tmp_path, storage):
    folder = tmp_path / "uc"
    folder.mkdir()
    (folder / "model_info.json").write_text("{}")
    with pytest.raises(UploadError, match="model_info.json.*make model-card"):
        run(folder, storage)


def test_no_card(tmp_path, storage):
    with pytest.raises(UploadError, match="no model_card.json"):
        run(tmp_path, storage)


def test_invalid_card(tmp_path, storage):
    folder = make_folder(tmp_path)
    card = json.loads((folder / "model_card.json").read_text())
    del card["input"]
    (folder / "model_card.json").write_text(json.dumps(card))
    with pytest.raises(UploadError, match="invalid"):
        run(folder, storage)


def test_missing_file(tmp_path, storage):
    folder = make_folder(tmp_path)
    (folder / "uc.onnx").unlink()
    with pytest.raises(UploadError, match="not found"):
        run(folder, storage)


def test_keeps_other_models_and_updates_version(tmp_path, storage):
    storage.put(
        LATEST_KEY,
        json.dumps(
            {
                "schema_version": 1,
                "models": {
                    "sise": {
                        "version": "1.0.0",
                        "card": "models/sise/1.0.0/model_card.json",
                        "files": {"onnx": "models/sise/1.0.0/sise.onnx"},
                        "sha256": {"onnx": "c" * 64},
                        "uploaded_at": "2026-12-01T00:00:00Z",
                    }
                },
            }
        ).encode(),
    )
    (tmp_path / "a").mkdir()
    (tmp_path / "b").mkdir()
    run(make_folder(tmp_path / "a", version="0.1.0"), storage)
    run(make_folder(tmp_path / "b", version="0.2.0"), storage)
    stored = json.loads(storage.objects[LATEST_KEY])
    assert set(stored["models"]) == {"sise", "uc"}
    assert stored["models"]["uc"]["version"] == "0.2.0"
    assert "models/uc/0.1.0/uc.onnx" in storage.objects  # old versions stay


def test_existing_version_never_overwritten(tmp_path, storage):
    storage.put("models/uc/0.1.0/uc.onnx", b"published before")
    with pytest.raises(UploadError, match="already holds"):
        run(make_folder(tmp_path), storage)
    assert storage.objects["models/uc/0.1.0/uc.onnx"] == b"published before"


def test_downgrade_needs_flag(tmp_path, storage):
    (tmp_path / "a").mkdir()
    (tmp_path / "b").mkdir()
    run(make_folder(tmp_path / "a", version="0.3.0"), storage)
    older = make_folder(tmp_path / "b", version="0.2.0")
    with pytest.raises(UploadError, match="not newer"):
        run(older, storage)
    run(older, storage, allow_downgrade=True)
    assert json.loads(storage.objects[LATEST_KEY])["models"]["uc"]["version"] == "0.2.0"


def test_malformed_latest_stops(tmp_path, storage):
    storage.put(LATEST_KEY, b"{broken")
    with pytest.raises(LatestError):
        run(make_folder(tmp_path), storage)
    assert list(storage.objects) == [LATEST_KEY]
