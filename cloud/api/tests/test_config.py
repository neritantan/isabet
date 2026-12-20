import hashlib

import pytest
from isabet_cloud_api import config
from isabet_cloud_api.main import main

H = hashlib.sha256(b"k").hexdigest()
ENV = {
    "OBS_AK": "a",
    "OBS_SK": "s",
    "OBS_ENDPOINT": "https://obs.invalid",
    "OBS_BUCKET": "b",
    "OBS_REGION": "r",
    "ISABET_API_KEYS_SHA256": f"{H}, {H.upper()}",
    "LISTEN": "127.0.0.1:8000",
}


def test_load():
    s = config.load(ENV)
    assert s.host == "127.0.0.1" and s.port == 8000
    assert s.api_key_hashes == (bytes.fromhex(H),) * 2


@pytest.mark.parametrize("var", [*config.OBS_VARS, "ISABET_API_KEYS_SHA256", "LISTEN"])
def test_missing_var_fails(var):
    env = {k: v for k, v in ENV.items() if k != var}
    with pytest.raises(config.ConfigError, match=var):
        config.load(env)


@pytest.mark.parametrize("raw", ["", "abc", f"{H},", "my-plain-api-key"])
def test_bad_hashes(raw):
    with pytest.raises(config.ConfigError) as e:
        config.parse_key_hashes(raw)
    assert raw == "" or raw not in str(e.value)  # never echoes the value


@pytest.mark.parametrize("raw", ["8000", "127.0.0.1", "127.0.0.1:x", "127.0.0.1:0"])
def test_bad_listen(raw):
    with pytest.raises(config.ConfigError):
        config.parse_listen(raw)


def test_main_fails_at_start(monkeypatch, capsys):
    for k in ENV:
        monkeypatch.delenv(k, raising=False)
    assert main() == 2
    assert "not set" in capsys.readouterr().err


def test_settings_repr_hides_obs():
    assert "OBS_SK" not in repr(config.load(ENV))


def test_upload_tool_needs_obs_env(monkeypatch, tmp_path, capsys):
    import importlib.util
    from pathlib import Path

    path = Path(__file__).parents[1] / "tools" / "upload_model.py"
    spec = importlib.util.spec_from_file_location("upload_model", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    for k in config.OBS_VARS:
        monkeypatch.delenv(k, raising=False)
    assert mod.main([str(tmp_path), "--dry-run"]) == 2
    assert "obs.env" in capsys.readouterr().err
