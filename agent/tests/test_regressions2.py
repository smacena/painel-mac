"""Regressões da auditoria rodada 2 (itens numerados nos testes)."""

import argparse
import asyncio
import io
import json
import logging
import os
import stat
import threading
import time
from unittest.mock import patch

import pytest
from fastapi.testclient import TestClient
from PIL import Image
from PIL.PngImagePlugin import PngInfo
from starlette.websockets import WebSocketDisconnect

from painelmac.__main__ import (
    SensitiveQueryFilter,
    _http_json,
    cmd_devices,
    cmd_pair,
    mask_sensitive,
    setup_logging,
    uvicorn_kwargs,
)
from painelmac.clipboard import (
    ClipboardMonitor,
    ClipboardStore,
    clean_png,
    looks_like_secret,
)
from painelmac.config import (
    Config,
    file_lock,
    load_config,
    modify_config,
    read_json,
    save_config,
)
from painelmac.demo import DemoCollector
from painelmac.devices import Device, DeviceStore, PairingManager
from painelmac.discovery import INSTANCE_SUFFIX, sanitize_service_name
from painelmac.history import History
from painelmac.models import HistoryPoint
from painelmac.security import RateLimiter
from painelmac.server import AgentState, ClipboardEventQueue, WsClient, create_app


def make_app(tmp_path, monkeypatch, clipboard=False, images=False, reader=None,
             demo=False):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_MDNS", "1")
    config = load_config()
    config.clipboard.enabled = clipboard
    config.clipboard.images.enabled = images
    return create_app(
        config=config, collector=DemoCollector(seed=11),
        clipboard_reader=reader, enable_mdns=False, demo=demo,
    )


def pair_token(client):
    code, _ = PairingManager().create_code()
    response = client.post("/api/v1/pair", json={"code": code, "device_name": "Teste"})
    assert response.status_code == 200, response.text
    return response.json()["token"]


class FakeReader:
    def __init__(self):
        self._count = 0
        self._types = []
        self._text = None
        self._image = None
        self.block_read = None  # threading.Event: read_text espera nele

    def copy_text(self, text, types=None):
        self._count += 1
        self._text = text
        self._types = types or ["public.utf8-plain-text"]

    def copy_image_and_text(self, data, text):
        self._count += 1
        self._image = (data, "png")
        self._text = text
        self._types = ["public.png", "public.utf8-plain-text"]

    def change_count(self):
        return self._count

    def types(self):
        return list(self._types)

    def read_text(self):
        if self.block_read is not None:
            self.block_read.wait(timeout=10)
        return self._text

    def read_image(self):
        return self._image

    def frontmost_app(self):
        return "Safari", "com.apple.Safari"

    def access_behavior(self):
        return "unknown"


# --------------------------------------------------------------- item 1
def test_uvicorn_ws_token_masked_in_log_record():
    record = logging.LogRecord(
        "uvicorn.error", logging.INFO, __file__, 1,
        '%s - "WebSocket %s" [accepted]',
        ("127.0.0.1:1234", "/api/v1/ws/stats?token=SEGREDO123&interval_ms=1000"),
        None,
    )
    assert SensitiveQueryFilter().filter(record) is True
    formatted = logging.Formatter("%(message)s").format(record)
    assert "SEGREDO123" not in formatted
    assert "token=***" in formatted
    assert "interval_ms=1000" in formatted  # log continua útil
    assert "abc" not in mask_sensitive("GET /x?code=abc&password=xyz Bearer abc12345678")
    kwargs = uvicorn_kwargs(Config())
    assert kwargs["access_log"] is False
    filters = kwargs["log_config"]["filters"]
    assert filters["mask_sensitive"]["()"].endswith("SensitiveQueryFilter")
    for handler in kwargs["log_config"]["handlers"].values():
        assert "mask_sensitive" in handler["filters"]


# --------------------------------------------------------------- item 2
def test_ping_does_not_postpone_stats(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    state = AgentState(Config(), DemoCollector(seed=2), enable_mdns=False)
    state.record_sample(DemoCollector(seed=2).sample())
    sent = []

    class FakeWebSocket:
        async def send_json(self, message):
            sent.append(message["type"])

        async def close(self, code=1000, reason=""):
            pass

    client = WsClient(websocket=FakeWebSocket(), device_id="d_x", kind="stats",
                      interval_ms=60_000)
    client.last_stats_at = time.monotonic() - 61  # stats vencido
    client.last_message_at = time.monotonic() - 21  # ping vencido
    state.ws_clients.add(client)

    async def scenario():
        assert await state.send_ping_if_needed(client) is True
        state._broadcast_stats()
        await asyncio.sleep(0.2)

    asyncio.run(scenario())
    assert sent == ["ping", "stats"]  # ping não matou o stats de 60 s


# --------------------------------------------------------------- item 3
def test_clipboard_monitor_zombie_does_not_write():
    config = Config().clipboard
    config.enabled = True
    config.poll_ms = 10
    reader = FakeReader()
    store = ClipboardStore(config)
    monitor = ClipboardMonitor(reader, config, store)
    monitor.start()
    reader.block_read = threading.Event()
    reader.copy_text("não pode gravar após stop")
    time.sleep(0.3)  # poll_ms=10: já entrou na leitura bloqueada
    assert monitor.stop(timeout=0.1) is False  # zumbi: não finge que parou
    assert monitor.thread_alive
    thread = monitor._thread
    monitor.start()  # não cria segunda thread enquanto o zumbi vive
    assert monitor._thread is thread
    reader.block_read.set()
    thread.join(timeout=5)
    assert not thread.is_alive()
    assert store.count() == 0  # geração invalidada: nada gravado


# --------------------------------------------------------------- item 4
def test_health_not_blocked_by_external_flock(tmp_path, monkeypatch):
    import httpx

    app = make_app(tmp_path, monkeypatch)
    code, _ = PairingManager().create_code()

    async def scenario():
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(
            transport=transport, base_url="http://test"
        ) as client:
            with file_lock(tmp_path / "devices.json"):
                pair_task = asyncio.create_task(client.post(
                    "/api/v1/pair", json={"code": code, "device_name": "Teste"}
                ))
                await asyncio.sleep(0.3)  # pair esperando a trava no executor
                started = time.monotonic()
                health = await asyncio.wait_for(
                    client.get("/api/v1/health"), timeout=1.0
                )
                assert health.status_code == 200
                assert time.monotonic() - started < 1.0
            pair_response = await asyncio.wait_for(pair_task, timeout=5)
            assert pair_response.status_code == 200

    asyncio.run(scenario())


# --------------------------------------------------------------- item 5
def test_ws_drain_binary_flood_and_disconnect(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    state = AgentState(Config(), DemoCollector(seed=2), enable_mdns=False)

    class FakeWebSocket:
        def __init__(self, messages):
            self.messages = list(messages)
            self.closed = []

        async def receive(self):
            return self.messages.pop(0)

        async def close(self, code=1000, reason=""):
            self.closed.append(code)

    async def scenario():
        binary = FakeWebSocket([
            {"type": "websocket.receive", "bytes": b"\x00\x01"},
            {"type": "websocket.receive", "text": "oi"},
            {"type": "websocket.disconnect", "code": 1000},
        ])
        assert await state.drain_client_messages(binary) == "disconnect"
        flood = FakeWebSocket(
            [{"type": "websocket.receive", "text": "x"}] * 500
        )
        assert await state.drain_client_messages(flood) == "flood"
        assert flood.closed == [1008]

    asyncio.run(scenario())


# --------------------------------------------------------------- item 6
def test_clipboard_ws_no_delivery_after_revoke(tmp_path, monkeypatch):
    reader = FakeReader()
    app = make_app(tmp_path, monkeypatch, clipboard=True, reader=reader)
    with TestClient(app) as client:
        token = pair_token(client)
        device_id = DeviceStore().list_devices()[0].device_id
        with client.websocket_connect(f"/api/v1/ws/clipboard?token={token}") as ws:
            assert ws.receive_json() == {"type": "ping"}
            assert DeviceStore().revoke(device_id)
            app.state.painelmac.clipboard_store.add_text("depois da revogação")
            with pytest.raises(WebSocketDisconnect) as excinfo:
                ws.receive_json()
            assert excinfo.value.code == 4401


def test_clear_invalidates_queued_generation():
    config = Config().clipboard
    config.enabled = True
    store = ClipboardStore(config)
    events = []
    store.add_listener(lambda e, p, seq, gen: events.append((e, seq, gen)))
    store.add_text("antes")
    generation_before = store.generation
    store.clear()
    assert store.generation == generation_before + 1
    assert events[-1][0] == "clipboard_cleared"
    assert events[-1][2] == store.generation
    assert events[0][2] == generation_before  # evento velho: geração antiga


# --------------------------------------------------------------- item 7
@pytest.mark.parametrize("secret", [
    "hash: " + "0123456789abcdef" * 4,
    "Authorization: Bearer abc123def456ghi789",
    "password=hunter2",
    "config secret=abcdefgh1234 fim",
    "https://usuario:segredo123@exemplo.com/x",
    "https://exemplo.com/reset/abc123def456ghi789jkl",
    "https://exemplo.com/x?password=abc123",
])
def test_secret_bypasses_closed(secret):
    assert looks_like_secret(secret) is True


@pytest.mark.parametrize("normal", [
    "commit abcdef0123456789abcdef0123456789abcdef01 ok",
    "o bearer authentication explicado em aula",
    "https://exemplo.com:8080/caminho",
    "https://exemplo.com/reset/senha",
    "https://exemplo.com/x?token=curto",
    "a task-force chegou cedo",
])
def test_secret_negatives_reasonable(normal):
    assert looks_like_secret(normal) is False


def test_secret_jwt_not_quadratic():
    started = time.monotonic()
    assert looks_like_secret("eyJ" * 34000) is False  # ~102 KB
    assert time.monotonic() - started < 1.0


# --------------------------------------------------------------- item 8
def test_rate_limiter_amortized_prune_and_cap():
    limiter = RateLimiter(window_seconds=10.0, max_entries=10)
    limiter.record_failure("10.0.0.1", now=1000.0)
    limiter.record_failure("10.0.0.2", now=1030.0)
    # Sem varredura O(N) a cada chamada: entrada expirada segue até o sweep.
    assert "10.0.0.1" in limiter._failures
    limiter.record_failure("10.0.0.3", now=1061.0)  # sweep amortizado
    assert set(limiter._failures) == {"10.0.0.3"}
    capped = RateLimiter(max_entries=10)
    for index in range(50):
        capped.record_failure(f"192.168.0.{index}", now=2000.0 + index * 0.01)
    assert len(capped._failures) <= 10


# --------------------------------------------------------------- item 9
def test_processes_dedicated_executor_and_single_scan(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    state = AgentState(Config(), DemoCollector(seed=2), enable_mdns=False)
    assert state._processes_executor is not state._sample_executor
    assert state._processes_executor is not state._io_executor
    assert state._processes_executor._max_workers == 2
    assert state._sample_executor._max_workers == 1

    from painelmac import collector as collector_module
    from painelmac.collector import Collector

    collector = Collector()
    scans = []

    def fake_iter(_attrs):
        scans.append(1)
        time.sleep(0.05)
        return iter([])

    with patch.object(collector_module.psutil, "process_iter", fake_iter):
        threads = [
            threading.Thread(target=collector.processes) for _ in range(4)
        ]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
    assert len(scans) == 1  # trava + cache: uma varredura só


# --------------------------------------------------------------- item 10
def test_send_lock_wait_does_not_drop_good_client(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    state = AgentState(Config(), DemoCollector(seed=2), enable_mdns=False)
    closed = []

    class FakeWebSocket:
        async def send_json(self, message):
            pass

        async def close(self, code=1000, reason=""):
            closed.append(code)

    client = WsClient(websocket=FakeWebSocket(), device_id="d_x", kind="stats")
    state.ws_clients.add(client)

    async def scenario():
        await client.send_lock.acquire()
        try:
            with patch("painelmac.server.WS_LOCK_TIMEOUT", 0.1):
                assert await state._send_json(client, {"type": "stats"}) is True
        finally:
            client.send_lock.release()

    asyncio.run(scenario())
    assert client in state.ws_clients
    assert closed == []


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


# --------------------------------------------------------------- item 12
def test_tls_concurrent_ensure_rsa_regen_perms_hostname(tmp_path):
    from painelmac import tls

    results = []
    threads = [
        threading.Thread(target=lambda: results.append(tls.ensure_certificate(tmp_path)))
        for _ in range(4)
    ]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    assert len(set(results)) == 1  # um par só, sem desencontro
    os.chmod(tls.key_path(tmp_path), 0o644)
    os.chmod(tls.tls_dir(tmp_path), 0o755)
    assert tls.ensure_certificate(tmp_path) == results[0]
    assert stat.S_IMODE(tls.key_path(tmp_path).stat().st_mode) == 0o600
    assert stat.S_IMODE(tls.tls_dir(tmp_path).stat().st_mode) == 0o700

    # Par RSA válido é regenerado para EC P-256.
    from datetime import UTC, datetime, timedelta

    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    from cryptography.x509.oid import NameOID

    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "rsa.local")])
    cert = (
        x509.CertificateBuilder().subject_name(name).issuer_name(name)
        .public_key(key.public_key()).serial_number(x509.random_serial_number())
        .not_valid_before(datetime.now(UTC) - timedelta(days=1))
        .not_valid_after(datetime.now(UTC) + timedelta(days=30))
        .sign(key, hashes.SHA256())
    )
    tls.cert_path(tmp_path).write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    tls.key_path(tmp_path).write_bytes(key.private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ))
    regenerated = tls.ensure_certificate(tmp_path)
    assert regenerated != cert.fingerprint(hashes.SHA256()).hex().upper()

    assert tls.sanitize_hostname_label("Mac do Sandro!!!.local") == "mac-do-sandro"
    long_label = tls.sanitize_hostname_label("a" * 200)
    assert len(long_label) <= 57
    assert tls.sanitize_hostname_label("...") == "painel-mac"
    other = tmp_path / "outro"
    tls.generate_certificate(other, hostname="Host Muito Longo " + "x" * 100)
    assert tls.fingerprint(other)


# --------------------------------------------------------------- item 13
def test_log_rotation_born_private(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_CONSOLE_LOG", "1")
    root = logging.getLogger()
    previous = root.handlers
    try:
        path = setup_logging()
        handler = root.handlers[0]
        assert any(isinstance(f, SensitiveQueryFilter) for f in handler.filters)
        logging.getLogger("teste").info("linha")
        handler.flush()
        handler.doRollover()
        assert stat.S_IMODE(path.stat().st_mode) == 0o600
        rotated = path.with_name(path.name + ".1")
        assert rotated.exists()
        assert stat.S_IMODE(rotated.stat().st_mode) == 0o600
    finally:
        for handler in root.handlers:
            handler.close()
        root.handlers = previous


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


def test_http_json_bounded_and_dict_only(monkeypatch):
    class FakeResponse:
        def __init__(self, body):
            self.body = body

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def read(self, amount=-1):
            return self.body[:amount] if amount >= 0 else self.body

    for body, expected in [
        (b'{"ok": true}', {"ok": True}),
        (b"[1, 2, 3]", None),
        (b"x" * (128 * 1024), None),
        (b"[" * 5000 + b"]" * 5000, None),
    ]:
        monkeypatch.setattr(
            "painelmac.__main__.urllib.request.urlopen",
            lambda *a, _body=body, **k: FakeResponse(_body),
        )
        assert _http_json("http://127.0.0.1:8765/api/v1/health") == expected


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


# --------------------------------------------------------------- item 17
def test_clipboard_event_sequence_and_coalescing():
    config = Config().clipboard
    config.enabled = True
    store = ClipboardStore(config)
    events = []
    store.add_listener(lambda e, p, seq, gen: events.append((e, p, seq)))
    first = store.add_text("um")
    store.add_text("dois")
    store.delete(first.id)
    seqs = [seq for _e, _p, seq in events]
    assert seqs == sorted(seqs) and len(set(seqs)) == len(seqs)

    queue = ClipboardEventQueue(maxsize=10)
    queue.put(("clipboard_item", None, 1, 0))
    queue.put(("clipboard_removed", {"id": 1}, 2, 0))
    queue.put(("clipboard_removed", {"id": 1}, 3, 0))  # duplicado coalesce
    assert len(queue) == 2
    queue.put(("clipboard_cleared", None, 4, 1))  # cleared substitui pendentes
    assert [item[0] for item in queue.items] == ["clipboard_cleared"]


# --------------------------------------------------------------- item 18
def test_history_slice_uses_real_span():
    history = History(history_seconds=3600)
    for index in range(121):  # 60 s de dados a 0,5 s
        history.add_point(
            HistoryPoint(ts="2026-12-20T15:00:00Z", cpu=float(index), mem=50.0,
                         swap=0.0, disk=0.0, net_up=0.0, net_down=0.0),
            epoch=1000.0 + index * 0.5,
        )
    interval, points = history.slice(3600, max_points=60, now=1060.0)
    assert len(points) >= 55  # janela maior que os dados não esmaga
    assert interval == pytest.approx(1.0, abs=0.2)


# --------------------------------------------------------------- item 19
def test_demo_reload_never_enables_clipboard_or_tls(tmp_path, monkeypatch):
    reader = FakeReader()
    app = make_app(tmp_path, monkeypatch, clipboard=True, reader=reader, demo=True)
    state = app.state.painelmac
    assert state.demo is True
    assert state.clipboard_feature() == "off"
    new = Config()
    new.clipboard.enabled = True
    new.clipboard.images.enabled = True
    new.tls.enabled = True
    asyncio.run(state.apply_config(new))
    assert state.config.clipboard.enabled is False
    assert state.config.tls.enabled is False
    assert state.clipboard_monitor is None
    state.start_clipboard_monitor()
    assert state.clipboard_monitor is None


# --------------------------------------------------------------- item 20
def test_pair_full_counts_rate_limit(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    store = DeviceStore()
    for index in range(10):
        store.add_device(f"Aparelho {index}")
    with TestClient(app) as client:
        code, _ = PairingManager().create_code()
        response = client.post("/api/v1/pair",
                               json={"code": code, "device_name": "Novo"})
        assert response.status_code == 409
    limiter = app.state.painelmac.rate_limiter
    assert sum(len(f) for f in limiter._failures.values()) == 1


def test_ws_limit_per_device(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    with TestClient(app) as client:
        token = pair_token(client)
        url = f"/api/v1/ws/stats?token={token}"
        with client.websocket_connect(url) as ws1, \
                client.websocket_connect(url) as ws2, \
                client.websocket_connect(url) as ws3:
            for ws in (ws1, ws2, ws3):
                assert ws.receive_json()["type"] == "stats"
            with client.websocket_connect(url) as ws4:
                with pytest.raises(WebSocketDisconnect) as excinfo:
                    ws4.receive_json()
                assert excinfo.value.code == 1013  # 4ª do mesmo dispositivo


def test_big_image_keeps_accompanying_text_and_png_clean():
    config = Config().clipboard
    config.enabled = True
    config.images.enabled = True
    config.images.max_image_mb = 0.0001  # imagem "grande" para o limite
    reader = FakeReader()
    store = ClipboardStore(config)
    monitor = ClipboardMonitor(reader, config, store)
    monitor._last_change = 0
    buffer = io.BytesIO()
    Image.new("RGB", (200, 200), (10, 20, 30)).save(buffer, format="PNG")
    reader.copy_image_and_text(buffer.getvalue(), "texto acompanhante")
    item = monitor.poll_once(now=1000.0)
    assert item is not None and item.text == "texto acompanhante"

    info = PngInfo()
    info.add_text("Comment", "metadado-secreto")
    buffer = io.BytesIO()
    Image.new("RGB", (50, 50)).save(buffer, format="PNG", pnginfo=info)
    assert b"metadado-secreto" in buffer.getvalue()
    cleaned = clean_png(buffer.getvalue())
    assert b"metadado-secreto" not in cleaned
    with Image.open(io.BytesIO(cleaned)) as image:
        assert image.format == "PNG" and image.size == (50, 50)


def test_mdns_label_max_63_bytes():
    name = sanitize_service_name("áéíóú" * 20)
    assert len((name + INSTANCE_SUFFIX).encode("utf-8")) <= 63


def test_temperature_thread_failure_releases_flag(monkeypatch):
    import sys

    from painelmac import collector as collector_module
    from painelmac.collector import Collector

    monkeypatch.setattr(sys, "platform", "darwin")
    collector = Collector(enable_temperature=True)
    collector._temperature_refreshing = True

    def boom(*args, **kwargs):
        raise RuntimeError("inesperado")

    with patch.object(collector_module.subprocess, "run", boom):
        collector._refresh_temperature()
    assert collector._temperature_refreshing is False
    assert collector._temperature_cache[1] is None


def test_devices_cache_detects_inplace_rewrite(tmp_path):
    store = DeviceStore(base=tmp_path)
    device, _token = store.add_device("Um")
    assert store.exists(device.device_id)
    path = tmp_path / "devices.json"
    stat_before = path.stat()
    raw = path.read_bytes().replace(b'"Um"', b'"Do"')  # mesmo tamanho
    assert len(raw) == stat_before.st_size
    with path.open("r+b") as handle:  # mesmo inode
        handle.write(raw)
    os.utime(path, ns=(stat_before.st_atime_ns, stat_before.st_mtime_ns))
    assert store.list_devices()[0].name == "Do"  # hash detecta a troca


def test_clear_request_directory_and_stale(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    config = Config()
    config.clipboard.enabled = True
    state = AgentState(config, DemoCollector(seed=2), enable_mdns=False)
    state.clipboard_store.add_text("fica")
    request = tmp_path / "clipboard-clear.request"
    request.mkdir()
    asyncio.run(state._poll_local_commands())  # diretório não quebra
    assert state.clipboard_store.count() == 1
    request.rmdir()
    request.write_text("", encoding="utf-8")
    old = time.time() - 3600
    os.utime(request, (old, old))
    asyncio.run(state._poll_local_commands())  # pedido velho expira
    assert state.clipboard_store.count() == 1
    assert not request.exists()
    request.write_text("", encoding="utf-8")
    asyncio.run(state._poll_local_commands())  # pedido fresco limpa
    assert state.clipboard_store.count() == 0


def test_devices_all_without_revoke_is_usage_error(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    args = argparse.Namespace(action=None, device_id=None, all=True)
    assert cmd_devices(args) == 2
    args = argparse.Namespace(action="revoke", device_id="d_x", all=True)
    assert cmd_devices(args) == 2


def test_cmd_pair_validates_tls_before_creating_code(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    config = load_config()
    config.tls.enabled = True
    save_config(config)

    def boom():
        assert not (tmp_path / "pairing.json").exists()  # código ainda não nasceu
        raise RuntimeError("tls quebrado")

    monkeypatch.setattr("painelmac.tls.ensure_certificate", boom)
    assert cmd_pair(argparse.Namespace()) == 1
    assert not (tmp_path / "pairing.json").exists()
