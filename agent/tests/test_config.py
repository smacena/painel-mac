"""Testes de configuração e arquivos locais (config.py)."""

import asyncio
import json
import logging
import stat
import threading
import time

import pytest

from painelmac.config import (
    Config,
    file_lock,
    load_config,
    modify_config,
    read_json,
    save_config,
    write_private_json,
)
from painelmac.demo import DemoCollector
from painelmac.devices import Device, PairingManager
from painelmac.server import AgentState

# ------------------------------------------- regressões das auditorias
# (movidas de test_regressions*.py, reagrupadas por módulo — A14)


# --------------------------------------------------------------- item 4/5
def test_write_private_json_concurrent_unique_tmp(tmp_path):
    path = tmp_path / "devices.json"
    errors = []

    def writer(value):
        try:
            for _ in range(30):
                write_private_json(path, {"value": value})
        except Exception as exc:  # noqa: BLE001
            errors.append(exc)

    threads = [threading.Thread(target=writer, args=(i,)) for i in range(6)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    assert errors == []
    assert json.loads(path.read_text())["value"] in range(6)
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
    assert not list(tmp_path.glob("*.tmp"))


def test_file_lock_blocks_other_thread_and_is_reentrant(tmp_path):
    target = tmp_path / "config.json"
    entered = threading.Event()
    release = threading.Event()
    order = []

    def holder():
        with file_lock(target):
            with file_lock(target):  # reentrante na mesma thread
                order.append("holder-in")
            entered.set()
            release.wait(timeout=30)
        order.append("holder-out")

    def waiter():
        entered.wait(timeout=30)
        with file_lock(target):
            order.append("waiter-in")

    first = threading.Thread(target=holder)
    second = threading.Thread(target=waiter)
    first.start()
    second.start()
    assert entered.wait(timeout=30)
    time.sleep(0.2)
    assert order == ["holder-in"]  # waiter ainda bloqueado na trava
    release.set()
    first.join(timeout=30)
    second.join(timeout=30)
    assert order == ["holder-in", "holder-out", "waiter-in"]


def test_modify_config_concurrent_no_lost_update(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    save_config(Config(history_seconds=3600))

    def bump():
        for _ in range(10):
            modify_config(
                lambda cfg: setattr(cfg, "history_seconds", cfg.history_seconds + 1)
            )

    threads = [threading.Thread(target=bump) for _ in range(4)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    assert load_config().history_seconds == 3640


# --------------------------------------------------------------- item 10
def test_config_bool_only_bool_and_clamps():
    config = Config.from_dict({
        "port": 70000,
        "interval_seconds": float("inf"),
        "idle_interval_seconds": "cinco",
        "history_seconds": 10,
        "enable_temperature": "false",
        "clipboard": {
            "enabled": "false",
            "ignore_secret_like": 1,
            "poll_ms": 99999,
            "images": {"enabled": "true", "max_images": "dez"},
        },
        "tls": {"enabled": "false"},
    })
    assert config.port == 8765
    assert config.interval_seconds == 1.0
    assert config.idle_interval_seconds == 5.0
    assert config.history_seconds == 60
    assert config.enable_temperature is False
    assert config.clipboard.enabled is False
    assert config.clipboard.ignore_secret_like is True
    assert config.clipboard.poll_ms == 5000
    assert config.clipboard.images.enabled is False
    assert config.clipboard.images.max_images == 10
    assert config.tls.enabled is False
    # Tipos errados em qualquer nível não derrubam.
    assert Config.from_dict("lixo").port == 8765
    assert Config.from_dict({"clipboard": [1, 2]}).clipboard.enabled is False
    assert Config.from_dict({"port": True}).port == 8765


def test_config_invalid_json_preserved_in_bak(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    (tmp_path / "config.json").write_text("{invalido", encoding="utf-8")
    config = load_config()
    assert config.port == 8765
    assert (tmp_path / "config.json.bak").read_text() == "{invalido"
    assert json.loads((tmp_path / "config.json").read_text())["port"] == 8765


# --------------------------------------------------------------- item 11
def test_config_reload_hash_partial_trim_and_unapplicable(tmp_path, monkeypatch, caplog):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    config = load_config()
    config.clipboard.enabled = True
    config.clipboard.max_items = 50
    state = AgentState(config, DemoCollector(seed=2), enable_mdns=False)
    for index in range(5):
        state.clipboard_store.add_text(f"item {index}")
    path = tmp_path / "config.json"

    async def scenario():
        # JSON parcial não consome a mudança nem derruba o vigente.
        path.write_text('{"machine_name": "Novo', encoding="utf-8")
        await state._poll_local_commands()
        assert state.config.machine_name != "Novo Nome"
        fresh = Config(machine_name="Novo Nome", port=9999, history_seconds=600)
        fresh.clipboard.enabled = True
        fresh.clipboard.max_items = 10  # mínimo do clamp; trim via expire abaixo
        fresh.clipboard.expire_hours = 1.0
        path.write_text(json.dumps(fresh.to_dict()), encoding="utf-8")
        with caplog.at_level(logging.WARNING, logger="painelmac.server"):
            await state._poll_local_commands()
        assert state.config.machine_name == "Novo Nome"  # aplicado
        assert state.config.history_seconds == 600  # resize aplicado
        assert state.history.history_seconds == 600
        assert state.config.port != 9999  # porta não fingida
        assert "só vale ao reiniciar" in caplog.text

    asyncio.run(scenario())

    # Trim imediato ao encolher max_items no reload.
    state.config.clipboard.max_items = 50
    new = Config()
    new.clipboard.enabled = True
    new.clipboard.max_items = 10
    for index in range(15):
        state.clipboard_store.add_text(f"extra {index}")
    assert state.clipboard_store.count() == 20
    asyncio.run(state.apply_config(new))
    assert state.clipboard_store.count() == 10


# --------------------------------------------------------------- item 14
def test_local_json_fuzz(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    nested = tmp_path / "nested.json"
    nested.write_text("[" * 5000 + "]" * 5000, encoding="utf-8")
    assert read_json(nested, "padrao") == "padrao"  # RecursionError contido
    huge = tmp_path / "huge.json"
    huge.write_bytes(b'{"a": "' + b"x" * (2 * 1024 * 1024) + b'"}')
    assert read_json(huge, None) is None  # teto de tamanho
    nan_file = tmp_path / "nan.json"
    nan_file.write_text('{"expires_at": NaN}', encoding="utf-8")
    assert read_json(nan_file, None) is None

    pairing = PairingManager(base=tmp_path)
    (tmp_path / "pairing.json").write_text(
        json.dumps({"code_hash": "x", "expires_at": float("inf"), "attempts": 0}),
        encoding="utf-8",
    )
    assert pairing.has_active_code() is False
    assert pairing.verify_and_consume("ABCD2345") is False
    code, _ = pairing.create_code()
    data = json.loads((tmp_path / "pairing.json").read_text())
    data["attempts"] = 2.7  # float não quebra nem zera o contador
    (tmp_path / "pairing.json").write_text(json.dumps(data), encoding="utf-8")
    assert pairing.verify_and_consume("ZZZZZZZZ") is False
    data = json.loads((tmp_path / "pairing.json").read_text())
    assert data["attempts"] == 3
    assert pairing.verify_and_consume(code) is True

    device = Device.from_dict({
        "device_id": "d_abc", "name": "N" * 5000, "token_hash": "a" * 64,
        "created_at": float("nan"), "last_seen": float("inf"),
    })
    assert device is not None
    assert len(device.name) <= 40
    assert device.created_at == 0.0 and device.last_seen is None
    assert Device.from_dict({"device_id": "d_x", "token_hash": "curto"}) is None


# --------------------------------------------------------------- item 15
def test_file_lock_symlink_and_fail_closed(tmp_path, caplog):
    real = tmp_path / "real"
    real.mkdir()
    alias = tmp_path / "alias"
    alias.symlink_to(real, target_is_directory=True)
    # Mesmo arquivo via symlink: reentrante, sem deadlock consigo mesmo.
    with file_lock(real / "config.json"), file_lock(alias / "config.json"):
        pass
    blocked = tmp_path / "bloqueado.json"
    (tmp_path / "bloqueado.json.lock").mkdir()  # lock impossível de abrir
    with caplog.at_level(logging.ERROR, logger="painelmac.config"), \
            pytest.raises(OSError), file_lock(blocked):
        pass
    assert "abortando" in caplog.text


# --------------------------------------------------------------- item 16
def test_modify_config_preserves_unknown_and_env(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_PORT", "9999")
    path = tmp_path / "config.json"
    path.write_text(json.dumps({
        "port": 8765, "chave_futura": {"x": 1},
        "clipboard": {"enabled": False, "opcao_nova": True},
    }), encoding="utf-8")
    returned = modify_config(lambda cfg: setattr(cfg.clipboard, "enabled", True))
    assert returned.port == 9999  # override vale em memória
    on_disk = json.loads(path.read_text())
    assert on_disk["port"] == 8765  # override NÃO persistido
    assert on_disk["chave_futura"] == {"x": 1}  # desconhecida preservada
    assert on_disk["clipboard"]["opcao_nova"] is True
    assert on_disk["clipboard"]["enabled"] is True
    save_config(load_config())  # save com override em memória também não vaza
    assert json.loads(path.read_text())["port"] == 8765


# --------------------------------------------------------------- item 9
def test_surrogates_in_config_do_not_explode(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    (tmp_path / "config.json").write_bytes(
        b'{"machine_name": "Mac \\ud800 Teste", "port": 8765,'
        b' "clipboard": {"ignored_apps": ["com.exemplo.\\ud800"]},'
        b' "desconhecida": {"x": "\\ud800"}}'
    )
    config = load_config()
    assert "\ud800" not in config.machine_name
    updated = modify_config(lambda cfg: setattr(cfg, "port", 8899))
    assert updated.port == 8899
    raw = (tmp_path / "config.json").read_bytes()
    raw.decode("utf-8")  # não explode
    assert b"\\ud800" not in raw
    assert json.loads(raw)["port"] == 8899
