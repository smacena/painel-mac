"""Regressões da auditoria rodada 3 (itens numerados nos testes)."""

import argparse
import asyncio
import io
import json
import logging
import os
import re
import threading
import time

import pytest
from fastapi.testclient import TestClient
from PIL import Image
from PIL.PngImagePlugin import PngInfo

import painelmac.clipboard as clipboard_module
from painelmac.__main__ import (
    SensitiveQueryFilter,
    cmd_run,
    mask_sensitive,
    parent_is_gone,
    parse_parent_pid,
    start_parent_watchdog,
    uvicorn_kwargs,
)
from painelmac.clipboard import (
    ClipboardMonitor,
    ClipboardStore,
    clean_png,
    looks_like_secret,
    make_thumbnail,
    process_image,
)
from painelmac.config import (
    ClipboardConfig,
    Config,
    load_config,
    modify_config,
    save_config,
)
from painelmac.demo import DemoCollector
from painelmac.devices import PairingManager
from painelmac.server import AgentState, BodyLimitAndSecurityHeaders, create_app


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
        self.access = "unknown"
        self.on_read_text = None

    def copy_text(self, text):
        self._count += 1
        self._text = text
        self._types = ["public.utf8-plain-text"]

    def copy_image(self, data):
        self._count += 1
        self._image = (data, "png")
        self._types = ["public.png"]

    def change_count(self):
        return self._count

    def types(self):
        return list(self._types)

    def read_text(self):
        if self.on_read_text is not None:
            self.on_read_text()
        return self._text

    def read_image(self):
        return self._image

    def frontmost_app(self):
        return "Safari", "com.apple.Safari"

    def access_behavior(self):
        return self.access


def png_bytes(size=(60, 40), mode="RGB", text_meta=None):
    buffer = io.BytesIO()
    info = None
    if text_meta:
        info = PngInfo()
        info.add_text("Comment", text_meta)
    Image.new(mode, size, (10, 20, 30, 128) if mode == "RGBA" else (10, 20, 30)).save(
        buffer, format="PNG", pnginfo=info
    )
    return buffer.getvalue()


# --------------------------------------------------------------- item 1
def test_mask_sensitive_percent_encoding_variants():
    variants = [
        "/api/v1/ws/stats?%74oken=SEGREDO123&interval_ms=1000",
        "/api/v1/ws/stats?token%3dSEGREDO123&interval_ms=1000",
        "/api/v1/ws/stats?%74oken%3DSEGREDO123&interval_ms=1000",
        "/api/v1/ws/stats?%2574oken=SEGREDO123&interval_ms=1000",  # dupla
        "/x?access_token=SEGREDO123&interval_ms=1000",
        "/x?access%5Ftoken=SEGREDO123&interval_ms=1000",
        "/x?refresh-token=SEGREDO123&interval_ms=1000",
        "/x?api%5Fkey=SEGREDO123&interval_ms=1000",
        "/x?client_secret=SEGREDO123&interval_ms=1000",
    ]
    for line in variants:
        masked = mask_sensitive(line)
        assert "SEGREDO123" not in masked, line
        assert "***" in masked, line
        assert "interval_ms=1000" in masked, line  # log continua útil
    # Não sensíveis intactos; Bearer e userinfo mascarados.
    assert mask_sensitive("port=8765 demo=False") == "port=8765 demo=False"
    assert "abc12345678" not in mask_sensitive("Bearer abc12345678")
    assert "senha123" not in mask_sensitive("https://usuario:senha123@host:8765/")
    # Registro de log do uvicorn com nome codificado.
    record = logging.LogRecord(
        "uvicorn.error", logging.INFO, __file__, 1,
        '%s - "WebSocket %s" [accepted]',
        ("127.0.0.1:1234", "/api/v1/ws/stats?%74oken=SEGREDO123"),
        None,
    )
    assert SensitiveQueryFilter().filter(record) is True
    assert "SEGREDO123" not in logging.Formatter("%(message)s").format(record)


# --------------------------------------------------------------- item 2
def test_demo_prints_own_pairing_code_and_pairs(tmp_path, monkeypatch, capsys):
    real_home = tmp_path / "real"
    monkeypatch.setenv("PAINELMAC_HOME", str(real_home))
    monkeypatch.setenv("PAINELMAC_NO_MDNS", "1")
    save_config(Config(port=9999))
    captured = {}

    def fake_uvicorn_run(app, **kwargs):
        captured["app"] = app
        captured["kwargs"] = kwargs

    monkeypatch.setattr("uvicorn.run", fake_uvicorn_run)
    root = logging.getLogger()
    old_handlers = list(root.handlers)
    try:
        args = argparse.Namespace(port=8899, demo=True, demo_seed=42)
        assert cmd_run(args) == 0
    finally:
        for handler in root.handlers:
            handler.close()
        root.handlers = old_handlers
    out = capsys.readouterr().out
    match = re.search(r"Código de pareamento: ([A-Z2-9]{4}-[A-Z2-9]{4})", out)
    assert match, out
    assert "8899" in out  # endereço com a porta da demo
    assert "Home temporário da demonstração:" in out
    # Home real intacto: sem pairing.json, config sem mudança.
    assert not (real_home / "pairing.json").exists()
    assert json.loads((real_home / "config.json").read_text())["port"] == 9999
    # O código impresso pareia na demo (antes: 401) e é uso único.
    with TestClient(captured["app"]) as client:
        paired = client.post(
            "/api/v1/pair",
            json={"code": match.group(1), "device_name": "Aparelho demo"},
        )
        assert paired.status_code == 200, paired.text
        again = client.post(
            "/api/v1/pair",
            json={"code": match.group(1), "device_name": "Outro"},
        )
        assert again.status_code == 401


def test_pairing_code_custom_ttl(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    _code, expires = PairingManager().create_code(now=1000.0, ttl_seconds=3600)
    assert expires == 4600.0


# --------------------------------------------------------------- item 3
def test_uvicorn_kwargs_slowloris_limits():
    kwargs = uvicorn_kwargs(Config())
    assert kwargs["limit_concurrency"] == 64
    assert kwargs["timeout_graceful_shutdown"] == 5


def test_body_read_timeout_slowloris():
    sent = []
    called = []

    async def app(scope, receive, send):
        called.append(True)

    async def send(message):
        sent.append(message)

    async def scenario(receive):
        middleware = BodyLimitAndSecurityHeaders(app, body_timeout=0.05)
        await middleware({"type": "http", "path": "/api/v1/pair"}, receive, send)

    # Corpo parcial segurado: nunca completa.
    chunks = iter([{"type": "http.request", "body": b"{", "more_body": True}])

    async def stuck_receive():
        try:
            return next(chunks)
        except StopIteration:
            await asyncio.sleep(10)
            return {"type": "http.request", "body": b"", "more_body": False}

    asyncio.run(scenario(stuck_receive))
    assert called == []  # aplicação não foi chamada
    assert sent[0]["status"] == 408
    assert (b"connection", b"close") in sent[0]["headers"]
    assert json.loads(sent[1]["body"])["error"]["code"] == "request_timeout"

    # Gotejamento: cada pedaço rápido, total acima do prazo -> 408 também.
    sent.clear()

    async def trickle_receive():
        await asyncio.sleep(0.03)
        return {"type": "http.request", "body": b"x", "more_body": True}

    asyncio.run(scenario(trickle_receive))
    assert sent[0]["status"] == 408
    assert called == []

    # Corpo normal passa e é reproduzido para a aplicação.
    sent.clear()
    replayed = []

    async def ok_app(scope, receive, send):
        message = await receive()
        replayed.append(message["body"])

    async def ok_receive():
        return {"type": "http.request", "body": b"{}", "more_body": False}

    async def ok_scenario():
        middleware = BodyLimitAndSecurityHeaders(ok_app, body_timeout=1.0)
        await middleware({"type": "http", "path": "/api/v1/pair"}, ok_receive, send)

    asyncio.run(ok_scenario())
    assert replayed == [b"{}"]


# --------------------------------------------------------------- item 4
def test_collect_loop_wakes_on_apply_config_and_wake(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))

    class CountingCollector(DemoCollector):
        def __init__(self):
            super().__init__(seed=3)
            self.samples = 0

        def sample(self):
            self.samples += 1
            return super().sample()

    collector = CountingCollector()
    config = Config(idle_interval_seconds=300.0, interval_seconds=1.0)
    state = AgentState(config, collector, enable_mdns=False)

    async def wait_samples(target):
        for _ in range(200):
            if collector.samples >= target:
                return
            await asyncio.sleep(0.01)
        raise AssertionError(f"só {collector.samples} amostras")

    async def scenario():
        task = asyncio.create_task(state._collect_loop())
        try:
            await asyncio.sleep(0.05)
            assert collector.samples == 0  # dormindo no idle de 300 s
            await state.apply_config(
                Config(idle_interval_seconds=300.0, interval_seconds=1.0)
            )
            await wait_samples(1)  # reload acordou sem esperar 300 s
            state._wake_collector()
            await wait_samples(2)
        finally:
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task
            for executor in (state._sample_executor, state._processes_executor,
                             state._io_executor):
                executor.shutdown(wait=False)

    asyncio.run(scenario())


def test_ws_stats_connection_wakes_collector(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    state = app.state.painelmac
    wakes = []
    monkeypatch.setattr(state, "_wake_collector", lambda: wakes.append(1))
    with TestClient(app) as client:
        token = pair_token(client)
        with client.websocket_connect(f"/api/v1/ws/stats?token={token}") as ws:
            assert ws.receive_json()["type"] == "stats"
    assert wakes  # conexão nova acorda a coleta


# --------------------------------------------------------------- item 5
def test_store_generation_token_blocks_stale_capture():
    config = ClipboardConfig(enabled=True)
    config.images.enabled = True
    store = ClipboardStore(config)
    # Clear durante a captura: texto não grava.
    token = store.capture_token()
    store.clear()
    assert store.add_text("velho", expected=token) is None
    assert store.count() == 0
    # Desligar imagens (delete_images) durante a conversão: não grava.
    token = store.capture_token()
    store.delete_images()
    assert store.add_image(b"png", 1, 1, b"thumb", expected=token) is None
    assert store.count() == 0
    # Feature desligada na hora da gravação (checada sob a trava).
    config.images.enabled = False
    assert store.add_image(
        b"png", 1, 1, b"thumb", expected=store.capture_token()
    ) is None
    config.enabled = False
    assert store.add_text("x", expected=store.capture_token()) is None
    # Token vigente + feature ligada grava normalmente.
    config.enabled = True
    config.images.enabled = True
    assert store.add_text("novo", expected=store.capture_token()) is not None
    assert store.add_image(
        b"png", 1, 1, b"thumb", expected=store.capture_token()
    ) is not None
    assert store.count() == 2


def test_monitor_clear_during_read_does_not_store():
    config = ClipboardConfig(enabled=True)
    store = ClipboardStore(config)
    reader = FakeReader()
    monitor = ClipboardMonitor(reader, config, store)
    reader.copy_text("copiado antes do clear")
    reader.on_read_text = store.clear  # clear no meio da leitura
    assert monitor.poll_once() is None
    assert store.count() == 0


def test_monitor_images_off_during_conversion_does_not_store(monkeypatch):
    config = ClipboardConfig(enabled=True)
    config.images.enabled = True
    store = ClipboardStore(config)
    reader = FakeReader()
    monitor = ClipboardMonitor(reader, config, store)
    reader.copy_image(png_bytes())
    real_process = clipboard_module.process_image

    def process_then_disable(data):
        result = real_process(data)
        config.images.enabled = False  # desligou durante a conversão
        store.delete_images()
        return result

    monkeypatch.setattr(clipboard_module, "process_image", process_then_disable)
    assert monitor.poll_once() is None
    assert store.count() == 0


# --------------------------------------------------------------- item 6
def test_process_image_single_decode_large_and_clean():
    data = png_bytes(size=(3000, 2000), text_meta="metadado-secreto")
    png, width, height, thumb = process_image(data)
    assert (width, height) == (3000, 2000)
    assert b"metadado-secreto" not in png
    with Image.open(io.BytesIO(png)) as cleaned:
        assert cleaned.info == {}
        assert cleaned.mode == "RGB"
    with Image.open(io.BytesIO(thumb)) as thumb_image:
        assert thumb_image.format == "JPEG"
        assert max(thumb_image.size) <= 256
    # Alfa preservado no PNG, miniatura JPEG RGB.
    png, _w, _h, thumb = process_image(png_bytes(mode="RGBA"))
    with Image.open(io.BytesIO(png)) as cleaned:
        assert cleaned.mode == "RGBA"
    with Image.open(io.BytesIO(thumb)) as thumb_image:
        assert thumb_image.mode == "RGB"
    # Funções antigas seguem funcionando e limpando metadados.
    assert b"metadado-secreto" not in clean_png(data)
    thumb, width, height = make_thumbnail(data)
    assert (width, height) == (3000, 2000)


def test_image_pixel_cap_20mp():
    assert clipboard_module.MAX_IMAGE_PIXELS == 20_000_000

    class FakeImage:
        def __init__(self, size):
            self.size = size

    # Screenshot retina 5K passa; 6K fica de fora (documentado no código).
    clipboard_module._check_pixel_cap(FakeImage((5120, 2880)))
    with pytest.raises(ValueError):
        clipboard_module._check_pixel_cap(FakeImage((6016, 3384)))


# --------------------------------------------------------------- item 7
def test_looks_like_secret_scans_whole_text():
    filler = "palavra comum de um texto longo e benigno. " * 8000  # ~360 KB
    assert len(filler) > 262_144
    assert looks_like_secret(filler) is False
    secret_at_end = filler + " chave sk-1234567890abcdefghij"
    assert looks_like_secret(secret_at_end) is True
    started = time.monotonic()
    assert looks_like_secret(filler * 3) is False  # ~1 MB
    assert time.monotonic() - started < 5.0


# --------------------------------------------------------------- item 8
def test_static_files_no_cache(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    with TestClient(app) as client:
        for path in ("/", "/app.js", "/style.css"):
            response = client.get(path)
            assert response.status_code == 200, path
            assert response.headers["cache-control"] == "no-cache", path
            assert "etag" in response.headers, path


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


def test_surrogates_in_pairing_do_not_500(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    with TestClient(app) as client:
        # Código/nome com surrogate: rejeitado limpo (401/422), nunca 500.
        for payload in (
            b'{"code": "\\ud800abc", "device_name": "Teste"}',
            b'{"code": "ABCD-EFGH", "device_name": "Fire \\ud800 HD"}',
            b'{"code": "ABCD-EFGH", "device_name": "\\ud800"}',
        ):
            response = client.post(
                "/api/v1/pair", content=payload,
                headers={"Content-Type": "application/json"},
            )
            assert response.status_code in (401, 422), response.text
        # Pareamento normal segue funcionando depois.
        assert pair_token(client)
    # devices.json com surrogate no nome: lê, lista e grava sem explodir.
    from painelmac.devices import DeviceStore
    from painelmac.security import hash_token

    (tmp_path / "devices.json").write_bytes(
        b'[{"device_id": "d_x", "name": "Fire \\ud800", "token_hash": "'
        + hash_token("token").encode()
        + b'", "created_at": "2026-01-01T00:00:00Z", "last_seen": null}]'
    )
    store = DeviceStore()
    devices = store.list_devices()
    assert len(devices) == 1 and "\ud800" not in devices[0].name
    store.add_device("Novo aparelho")
    (tmp_path / "devices.json").read_bytes().decode("utf-8")


def test_always_deny_rechecked_and_religated(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    config = load_config()
    config.clipboard.enabled = True
    reader = FakeReader()
    reader.access = "alwaysDeny"
    state = AgentState(config, DemoCollector(seed=5),
                       clipboard_reader=reader, enable_mdns=False)
    try:
        state.start_clipboard_monitor()
        assert state.clipboard_monitor is not None
        assert state.clipboard_monitor.unavailable is True
        assert not state.clipboard_monitor.thread_alive
        assert state.clipboard_feature() == "unavailable"
        # Usuário libera a permissão no macOS: poll local religa.
        reader.access = "alwaysAllow"
        state._next_deny_recheck = 0.0
        asyncio.run(state._poll_local_commands())
        assert state.clipboard_monitor.thread_alive
        assert state.clipboard_monitor.unavailable is False
        assert state.clipboard_feature() == "on"
    finally:
        state.stop_clipboard_monitor()
        for executor in (state._sample_executor, state._processes_executor,
                         state._io_executor):
            executor.shutdown(wait=False)


# -------------------------------------------------------------- item 10
def test_parent_pid_parsing_and_gone_logic(monkeypatch):
    monkeypatch.delenv("PAINELMAC_PARENT_PID", raising=False)
    assert parse_parent_pid(None) is None
    assert parse_parent_pid("") is None
    assert parse_parent_pid("abc") is None
    assert parse_parent_pid("1") is None
    assert parse_parent_pid(str(os.getpid())) is None
    assert parse_parent_pid("4242") == 4242
    assert start_parent_watchdog() is None  # sem env: comportamento atual

    def alive_kill(pid, sig):
        return None

    def dead_kill(pid, sig):
        raise ProcessLookupError

    def denied_kill(pid, sig):
        raise PermissionError

    # Pai vivo e ainda é o ppid: não sai.
    assert parent_is_gone(4242, getppid=lambda: 4242, kill=alive_kill) is False
    # Reparentado: sai mesmo se o PID antigo parecer vivo (reuso).
    assert parent_is_gone(4242, getppid=lambda: 1, kill=alive_kill) is True
    # Pai sumiu: sai.
    assert parent_is_gone(4242, getppid=lambda: 4242, kill=dead_kill) is True
    # Erro ambíguo não mata o agente.
    assert parent_is_gone(4242, getppid=lambda: 4242, kill=denied_kill) is False
    # Inválido/próprio PID nunca mata.
    assert parent_is_gone(1, getppid=lambda: 999, kill=dead_kill) is False
    assert parent_is_gone(
        4242, getppid=lambda: 999, kill=dead_kill, own_pid=4242
    ) is False
    # Lançamento via wrapper: ppid inicial != PID do app não é morte;
    # ppid mudar depois, ou o PID do app sumir, é.
    assert parent_is_gone(
        4242, getppid=lambda: 5555, kill=alive_kill, initial_ppid=5555
    ) is False
    assert parent_is_gone(
        4242, getppid=lambda: 1, kill=alive_kill, initial_ppid=5555
    ) is True
    assert parent_is_gone(
        4242, getppid=lambda: 5555, kill=dead_kill, initial_ppid=5555
    ) is True


def test_parent_watchdog_fires_on_gone():
    fired = threading.Event()
    ppids = iter([4242, 1, 1, 1])  # filho direto, depois reparentado
    thread = start_parent_watchdog(
        4242,
        interval_seconds=0.01,
        on_gone=fired.set,
        getppid=lambda: next(ppids, 1),
        kill=lambda pid, sig: None,
    )
    assert thread is not None
    assert fired.wait(timeout=2.0)
    thread.join(timeout=2.0)
    assert not thread.is_alive()
