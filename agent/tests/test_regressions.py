"""Regressões da auditoria rodada 1 (itens numerados nos docstrings)."""

import argparse
import asyncio
import io
import json
import os
import stat
import sys
import threading
import time
from types import SimpleNamespace
from unittest.mock import patch

import pytest
from fastapi.testclient import TestClient
from PIL import Image
from starlette.websockets import WebSocketDisconnect

from painelmac import clipboard as clipboard_module
from painelmac.__main__ import cmd_run, prepare_demo_env, setup_logging, uvicorn_kwargs
from painelmac.clipboard import (
    ClipboardMonitor,
    ClipboardStore,
    looks_like_secret,
    make_thumbnail,
)
from painelmac.config import (
    Config,
    file_lock,
    load_config,
    modify_config,
    save_config,
    write_private_json,
)
from painelmac.demo import DemoCollector
from painelmac.devices import DeviceStore, PairingManager
from painelmac.discovery import Discovery, sanitize_service_name
from painelmac.history import History
from painelmac.models import HistoryPoint
from painelmac.security import RateLimiter
from painelmac.server import AgentState, WsClient, create_app


def make_app(tmp_path, monkeypatch, clipboard=False, images=False, reader=None):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_MDNS", "1")
    config = load_config()
    config.clipboard.enabled = clipboard
    config.clipboard.images.enabled = images
    app = create_app(
        config=config, collector=DemoCollector(seed=11),
        clipboard_reader=reader, enable_mdns=False,
    )
    return app


def pair_token(client):
    code, _ = PairingManager().create_code()
    response = client.post(
        "/api/v1/pair", json={"code": code, "device_name": "Teste"}
    )
    assert response.status_code == 200, response.text
    return response.json()["token"]


class FakeReader:
    def __init__(self):
        self._count = 0
        self._types = []
        self._text = None
        self.fail = False
        self.change_during_read = False

    def copy_text(self, text, types=None):
        self._count += 1
        self._text = text
        self._types = types or ["public.utf8-plain-text"]

    def change_count(self):
        if self.fail:
            raise RuntimeError("indisponível")
        return self._count

    def types(self):
        return list(self._types)

    def read_text(self):
        if self.change_during_read:
            self._count += 1
            self._text = "conteúdo novo"
        return self._text

    def read_image(self):
        return None

    def frontmost_app(self):
        return "Safari", "com.apple.Safari"

    def access_behavior(self):
        return "unknown"


# --------------------------------------------------------------- item 1
def test_uvicorn_kwargs_no_access_log_no_proxy_headers():
    kwargs = uvicorn_kwargs(Config())
    assert kwargs["access_log"] is False  # token do WS não vai para o log
    assert kwargs["proxy_headers"] is False
    assert kwargs["ws_max_size"] == 64 * 1024


# --------------------------------------------------------------- item 2/3
def test_reload_updates_monitor_and_closes_clipboard_ws(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    config = Config()
    config.clipboard.enabled = True
    reader = FakeReader()
    state = AgentState(config, DemoCollector(seed=1), clipboard_reader=reader,
                       enable_mdns=False)
    state.start_clipboard_monitor()
    assert state.clipboard_monitor is not None

    closed = []

    class FakeWebSocket:
        async def close(self, code=1000, reason=""):
            closed.append(code)

    client = WsClient(websocket=FakeWebSocket(), device_id="d_x", kind="clipboard",
                      queue=asyncio.Queue(maxsize=10))
    state.ws_clients.add(client)

    new_config = Config()
    new_config.clipboard.enabled = True
    new_config.clipboard.poll_ms = 1234
    new_config.clipboard.images.enabled = True
    new_config.clipboard.ignored_apps = ["com.exemplo.app"]
    new_config.clipboard.max_items = 99
    asyncio.run(state.apply_config(new_config))
    monitor = state.clipboard_monitor
    assert monitor is not None
    assert monitor.config.poll_ms == 1234
    assert monitor.config.images.enabled is True
    assert monitor.config.ignored_apps == ["com.exemplo.app"]
    assert monitor.config.max_items == 99
    assert state.clipboard_store.config is monitor.config
    assert closed == []

    off = Config()  # clipboard desligado
    asyncio.run(state.apply_config(off))
    assert closed == [4409]
    assert state.clipboard_monitor is None
    assert client not in state.ws_clients


def test_ws_clipboard_closes_when_feature_turns_off(tmp_path, monkeypatch):
    reader = FakeReader()
    app = make_app(tmp_path, monkeypatch, clipboard=True, reader=reader)
    with TestClient(app) as client:
        token = pair_token(client)
        with client.websocket_connect(f"/api/v1/ws/clipboard?token={token}") as ws:
            assert ws.receive_json() == {"type": "ping"}
            app.state.painelmac.config.clipboard.enabled = False
            with pytest.raises(WebSocketDisconnect) as excinfo:
                ws.receive_json()
            assert excinfo.value.code == 4409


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


def test_devices_concurrent_adds_no_lost_update(tmp_path):
    def add(index):
        DeviceStore(base=tmp_path).add_device(f"Aparelho {index}")

    threads = [threading.Thread(target=add, args=(i,)) for i in range(8)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    devices = DeviceStore(base=tmp_path).list_devices()
    assert len(devices) == 8
    assert len({d.device_id for d in devices}) == 8
    assert all(len(d.device_id) == len("d_") + 12 for d in devices)  # item 24


# --------------------------------------------------------------- item 6/12
def test_broadcast_slow_client_times_out_others_receive(tmp_path, monkeypatch):
    """Rodada 2 item 10: broadcast é fire-and-forget por cliente."""
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    state = AgentState(Config(), DemoCollector(seed=2), enable_mdns=False)
    state.record_sample(DemoCollector(seed=2).sample())

    class SlowWebSocket:
        async def send_json(self, message):
            await asyncio.sleep(30)

        async def close(self, code=1000, reason=""):
            pass

    class FastWebSocket:
        def __init__(self):
            self.messages = []

        async def send_json(self, message):
            self.messages.append(message)

        async def close(self, code=1000, reason=""):
            pass

    slow = WsClient(websocket=SlowWebSocket(), device_id="d_slow", kind="stats",
                    last_message_at=0.0)
    fast_ws = FastWebSocket()
    fast = WsClient(websocket=fast_ws, device_id="d_fast", kind="stats",
                    last_message_at=0.0)
    state.ws_clients.update({slow, fast})

    async def scenario():
        with patch("painelmac.server.WS_SEND_TIMEOUT", 0.2):
            started = time.monotonic()
            state._broadcast_stats()  # não aguarda ninguém
            assert time.monotonic() - started < 0.5
            await asyncio.sleep(0.6)

    asyncio.run(scenario())
    assert slow not in state.ws_clients
    assert fast in state.ws_clients
    assert fast_ws.messages and fast_ws.messages[0]["type"] == "stats"


def test_clipboard_queue_full_drops_client(tmp_path, monkeypatch):
    """Rodada 2 item 17: fila cheia descarta evento velho, não o cliente;
    só descartes seguidos demais derrubam o cliente lento."""
    from painelmac.server import CLIPBOARD_QUEUE_MAX_DROPS, ClipboardEventQueue

    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    state = AgentState(Config(), DemoCollector(seed=2), enable_mdns=False)

    class FakeWebSocket:
        async def close(self, code=1000, reason=""):
            pass

    async def scenario():
        queue = ClipboardEventQueue(maxsize=1)
        queue.put(("clipboard_item", None, 1, 0))
        client = WsClient(websocket=FakeWebSocket(), device_id="d_x",
                          kind="clipboard", queue=queue)
        state.ws_clients.add(client)
        state._enqueue_clipboard_event(client, ("clipboard_item", None, 2, 0))
        assert client in state.ws_clients  # evento velho caiu, cliente fica
        assert [item[2] for item in queue.items] == [2]
        for seq in range(3, 3 + CLIPBOARD_QUEUE_MAX_DROPS):
            state._enqueue_clipboard_event(client, ("clipboard_item", None, seq, 0))
        assert client not in state.ws_clients  # lento de verdade: derruba
        await asyncio.sleep(0)

    asyncio.run(scenario())


def test_payload_limit_and_security_headers(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    with TestClient(app) as client:
        big = client.post(
            "/api/v1/pair",
            content=b"x" * (64 * 1024 + 1),
            headers={"Content-Type": "application/json"},
        )
        assert big.status_code == 413
        assert big.json()["error"]["code"] == "payload_too_large"
        for path in ("/", "/api/v1/health"):
            response = client.get(path)
            assert response.headers["x-content-type-options"] == "nosniff"
            assert response.headers["referrer-policy"] == "no-referrer"
            csp = response.headers["content-security-policy"]
            assert "default-src 'self'" in csp
            assert "frame-ancestors 'none'" in csp


# --------------------------------------------------------------- item 7/9/14
def test_clipboard_race_change_during_read_discards():
    config = Config().clipboard
    config.enabled = True
    reader = FakeReader()
    store = ClipboardStore(config)
    monitor = ClipboardMonitor(reader, config, store)
    monitor._last_change = 0
    reader.copy_text("conteúdo velho")
    reader.change_during_read = True
    assert monitor.poll_once(now=1000.0) is None
    assert store.count() == 0
    reader.change_during_read = False
    item = monitor.poll_once(now=1001.0)
    assert item is not None and item.text == "conteúdo novo"


def test_clipboard_file_url_blocks_text_too():
    config = Config().clipboard
    config.enabled = True
    reader = FakeReader()
    store = ClipboardStore(config)
    monitor = ClipboardMonitor(reader, config, store)
    monitor._last_change = 0
    reader.copy_text("/Users/sandro/arquivo.txt",
                     types=["public.utf8-plain-text", "public.file-url"])
    assert monitor.poll_once(now=1000.0) is None
    assert store.count() == 0


def test_clipboard_unavailable_transient_recovers():
    config = Config().clipboard
    config.enabled = True
    reader = FakeReader()
    store = ClipboardStore(config)
    monitor = ClipboardMonitor(reader, config, store)
    monitor._last_change = 0
    reader.copy_text("texto bom")
    reader.fail = True
    with pytest.raises(RuntimeError):
        monitor.poll_once(now=1000.0)
    assert monitor.unavailable is True
    assert monitor._last_change == 0  # não avançou na falha
    reader.fail = False
    item = monitor.poll_once(now=1001.0)
    assert item is not None
    assert monitor.unavailable is False


# --------------------------------------------------------------- item 8
@pytest.mark.parametrize("secret", [
    "minha chave é sk-abcdefgh12345678 ok",
    "token: ghp_abcdefghij1234567890",
    "veja https://exemplo.com/cb?token=abcdefghijklmnop1234",
    "https://exemplo.com/x?api_key=ABCDEFGHIJKLMNOP1234&lang=pt",
    "https://exemplo.com/x?secret=abcdefghijklmnop",
])
def test_secret_search_embedded_and_url_query(secret):
    assert looks_like_secret(secret) is True


@pytest.mark.parametrize("normal", [
    "Reunião amanhã às 14h, sala 3",
    "https://exemplo.com/um/artigo-bem-longo-com-slug",
    "https://exemplo.com/busca?q=token&page=2",
    "https://exemplo.com/x?token=curto",
    "sandro@exemplo.com.br",
    "a task-force chegou cedo",
])
def test_secret_negatives_still_pass(normal):
    assert looks_like_secret(normal) is False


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


def test_run_invalid_port_not_persisted(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    args = argparse.Namespace(port=70000, demo=False, demo_seed=42)
    assert cmd_run(args) == 2
    assert not (tmp_path / "config.json").exists()


# --------------------------------------------------------------- item 11
def test_demo_env_isolated(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    save_config(Config(port=9999))
    previous = os.environ.get("PAINELMAC_HOME")
    try:
        demo_home = prepare_demo_env()
        assert demo_home != tmp_path
        config = load_config()
        assert config.port == 8765  # não leu a config real
        assert config.clipboard.enabled is False
        assert DeviceStore().list_devices() == []
    finally:
        if previous is None:
            os.environ.pop("PAINELMAC_HOME", None)
        else:
            os.environ["PAINELMAC_HOME"] = previous


# --------------------------------------------------------------- item 15
def test_image_pixel_cap_before_decode(monkeypatch):
    buffer = io.BytesIO()
    Image.new("RGB", (100, 100), (10, 20, 30)).save(buffer, format="PNG")
    monkeypatch.setattr(clipboard_module, "MAX_IMAGE_PIXELS", 1000)
    with pytest.raises(ValueError):
        make_thumbnail(buffer.getvalue())


# --------------------------------------------------------------- item 16
def test_expired_item_thumbnail_image_404(tmp_path, monkeypatch):
    reader = FakeReader()
    app = make_app(tmp_path, monkeypatch, clipboard=True, images=True, reader=reader)
    with TestClient(app) as client:
        token = pair_token(client)
        headers = {"Authorization": f"Bearer {token}"}
        store = app.state.painelmac.clipboard_store
        old_text = store.add_text("velho", now=time.time() - 25 * 3600)
        assert client.get(f"/api/v1/clipboard/{old_text.id}",
                          headers=headers).status_code == 404
        buffer = io.BytesIO()
        Image.new("RGB", (50, 50)).save(buffer, format="PNG")
        png = buffer.getvalue()
        old_image = store.add_image(
            png, 50, 50, b"thumb", now=time.time() - 7 * 3600
        )
        for suffix in ("thumbnail", "image"):
            response = client.get(
                f"/api/v1/clipboard/{old_image.id}/{suffix}", headers=headers
            )
            assert response.status_code == 404, suffix


# --------------------------------------------------------------- item 17
def test_device_limit_checked_before_consuming_code(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    store = DeviceStore()
    devices = [store.add_device(f"Aparelho {i}")[0] for i in range(10)]
    with TestClient(app) as client:
        code, _ = PairingManager().create_code()
        full = client.post("/api/v1/pair",
                           json={"code": code, "device_name": "Novo"})
        assert full.status_code == 409
        assert full.json()["error"]["code"] == "device_limit"
        # O código NÃO foi consumido: revogando um, o mesmo código funciona.
        assert store.revoke(devices[0].device_id)
        ok = client.post("/api/v1/pair",
                         json={"code": code, "device_name": "Novo"})
        assert ok.status_code == 200


def test_add_device_save_failure_no_ghost(tmp_path, monkeypatch):
    store = DeviceStore(base=tmp_path)
    store.add_device("Um")
    with patch("painelmac.devices.write_private_json",
               side_effect=OSError("disco cheio")), pytest.raises(OSError):
        store.add_device("Fantasma")
    assert [d.name for d in store.list_devices()] == ["Um"]


# --------------------------------------------------------------- item 18
def test_temperature_sudo_n_cache_and_silent_failure(monkeypatch):
    from painelmac.collector import Collector

    monkeypatch.setattr(sys, "platform", "darwin")
    collector = Collector(enable_temperature=True)
    calls = []

    def fake_run(command, **kwargs):
        calls.append(command)
        return SimpleNamespace(stdout="CPU die temperature: 55.25 C\n")

    with patch("painelmac.collector.subprocess.run", side_effect=fake_run):
        collector._refresh_temperature()
    assert calls == [["sudo", "-n", "/usr/bin/powermetrics",
                      "--samplers", "smc", "-n", "1"]]
    assert collector._temperature() == 55.2  # cache, sem nova chamada
    assert len(calls) == 1

    def failing_run(command, **kwargs):
        raise OSError("sem sudo")

    with patch("painelmac.collector.subprocess.run", side_effect=failing_run):
        collector._refresh_temperature()
    assert collector._temperature_cache[1] is None


# --------------------------------------------------------------- item 20
def test_setup_logging_permissions_and_no_console(tmp_path, monkeypatch):
    import logging

    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_CONSOLE_LOG", "1")
    root = logging.getLogger()
    previous = root.handlers
    try:
        path = setup_logging()
        assert len(root.handlers) == 1  # só arquivo, sem duplicar console
        assert stat.S_IMODE(path.parent.stat().st_mode) == 0o700
        assert stat.S_IMODE(path.stat().st_mode) == 0o600
    finally:
        for handler in root.handlers:
            handler.close()
        root.handlers = previous


# --------------------------------------------------------------- item 21
def test_rate_limiter_prunes_old_entries():
    limiter = RateLimiter()
    for index in range(5):
        limiter.record_failure(f"10.0.0.{index}", now=1000.0)
    limiter.record_failure("10.0.0.99", now=1000.0 + 3600)
    assert set(limiter._failures) == {"10.0.0.99"}


# --------------------------------------------------------------- item 22
def test_tls_corrupt_or_mismatched_regenerates(tmp_path):
    from painelmac import tls

    first = tls.ensure_certificate(tmp_path)
    assert tls.ensure_certificate(tmp_path) == first
    tls.cert_path(tmp_path).write_bytes(b"lixo")
    assert tls.fingerprint(tmp_path) is None
    second = tls.ensure_certificate(tmp_path)
    assert second != first
    other = tmp_path / "outro"
    other.mkdir()
    tls.generate_certificate(other)
    tls.key_path(tmp_path).write_bytes(tls.key_path(other).read_bytes())
    third = tls.ensure_certificate(tmp_path)
    assert third != second
    assert tls.fingerprint(tmp_path) == third


# --------------------------------------------------------------- item 23
def test_history_slice_time_buckets_variable_density():
    history = History(history_seconds=3600)
    # 60 amostras a 5 s (ocioso) e depois 60 a 1 s (ativo).
    for index in range(60):
        history.add_point(
            HistoryPoint(ts="2026-12-20T15:00:00Z", cpu=10.0, mem=50.0,
                         swap=0.0, disk=0.0, net_up=0.0, net_down=0.0),
            epoch=1000.0 + index * 5,
        )
    for index in range(60):
        history.add_point(
            HistoryPoint(ts="2026-12-20T15:00:00Z", cpu=90.0, mem=50.0,
                         swap=0.0, disk=0.0, net_up=0.0, net_down=0.0),
            epoch=1300.0 + index,
        )
    interval, points = history.slice(360, max_points=36, now=1359.0)
    assert len(points) <= 36
    # Baldes por tempo: largura 10 s; intervalo real próximo disso, e os
    # pontos iniciais (ociosos) não são esmagados pelos densos.
    assert 8.0 <= interval <= 12.0
    assert points[0].cpu == 10.0
    assert points[-1].cpu == 90.0


# --------------------------------------------------------------- item 24
def test_discovery_sanitizes_name_and_closes_on_failure():
    assert sanitize_service_name("Mac.do Sandro\n") == "Macdo Sandro"
    assert sanitize_service_name("...") == "Painel Mac"
    assert Discovery("Mac.do Sandro", 8765).machine_name == "Macdo Sandro"

    closed = []

    class FakeZeroconf:
        def register_service(self, info):
            raise RuntimeError("falhou")

        def close(self):
            closed.append(True)

    fake_module = SimpleNamespace(
        ServiceInfo=lambda *args, **kwargs: SimpleNamespace(),
        Zeroconf=FakeZeroconf,
    )
    with patch.dict(sys.modules, {"zeroconf": fake_module}):
        assert Discovery("Mac", 8765).start() is False
    assert closed == [True]
