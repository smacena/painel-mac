"""Testes do pacote painelmac.server (estado, middlewares, WebSockets)."""

import asyncio
import json
import threading
import time
from unittest.mock import patch

import pytest
from conftest import FakeReader, make_app, pair_token
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from painelmac.config import Config, file_lock
from painelmac.demo import DemoCollector
from painelmac.devices import PairingManager
from painelmac.server import (
    AgentState,
    BodyLimitAndSecurityHeaders,
    WsClient,
)

# ------------------------------------------- regressões das auditorias
# (movidas de test_regressions*.py, reagrupadas por módulo — A14)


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
        with patch("painelmac.server.state.WS_SEND_TIMEOUT", 0.2):
            started = time.monotonic()
            state._broadcast_stats()  # não aguarda ninguém
            assert time.monotonic() - started < 0.5
            await asyncio.sleep(0.6)

    asyncio.run(scenario())
    assert slow not in state.ws_clients
    assert fast in state.ws_clients
    assert fast_ws.messages and fast_ws.messages[0]["type"] == "stats"


def test_payload_limit_and_security_headers(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    with TestClient(app, base_url="http://127.0.0.1") as client:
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


# --------------------------------------------------------------- item 4
def test_health_not_blocked_by_external_flock(tmp_path, monkeypatch):
    import httpx

    app = make_app(tmp_path, monkeypatch)
    code, _ = PairingManager().create_code()

    async def scenario():
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(
            transport=transport, base_url="http://127.0.0.1"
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
            with patch("painelmac.server.state.WS_LOCK_TIMEOUT", 0.1):
                assert await state._send_json(client, {"type": "stats"}) is True
        finally:
            client.send_lock.release()

    asyncio.run(scenario())
    assert client in state.ws_clients
    assert closed == []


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


def test_ws_limit_per_device(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    with TestClient(app, base_url="http://127.0.0.1") as client:
        token = pair_token(client)
        url = f"ws://127.0.0.1/api/v1/ws/stats?token={token}"
        with client.websocket_connect(url) as ws1, \
                client.websocket_connect(url) as ws2, \
                client.websocket_connect(url) as ws3:
            for ws in (ws1, ws2, ws3):
                assert ws.receive_json()["type"] == "stats"
            with client.websocket_connect(url) as ws4:
                with pytest.raises(WebSocketDisconnect) as excinfo:
                    ws4.receive_json()
                assert excinfo.value.code == 1013  # 4ª do mesmo dispositivo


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
    with TestClient(app, base_url="http://127.0.0.1") as client:
        token = pair_token(client)
        with client.websocket_connect(f"ws://127.0.0.1/api/v1/ws/stats?token={token}") as ws:
            assert ws.receive_json()["type"] == "stats"
    assert wakes  # conexão nova acorda a coleta


# --------------------------------------------------------------- item 8
def test_static_files_no_cache(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    with TestClient(app, base_url="http://127.0.0.1") as client:
        for path in ("/", "/app.js", "/style.css"):
            response = client.get(path)
            assert response.status_code == 200, path
            assert response.headers["cache-control"] == "no-cache", path
            assert "etag" in response.headers, path
