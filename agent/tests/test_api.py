"""Testes da API (seção 13.1) com TestClient, PAINELMAC_HOME isolado."""

import pytest
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from painelmac.config import Config, load_config
from painelmac.demo import DemoCollector
from painelmac.devices import PairingManager
from painelmac.server import create_app


@pytest.fixture()
def env(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_MDNS", "1")
    config = load_config()
    config.machine_name = "Mac-de-Teste"
    app = create_app(config=config, collector=DemoCollector(seed=7), enable_mdns=False)
    with TestClient(app, base_url="http://127.0.0.1") as client:
        code, _ = PairingManager().create_code()
        response = client.post(
            "/api/v1/pair", json={"code": code, "device_name": "Aparelho de teste"}
        )
        assert response.status_code == 200
        token = response.json()["token"]
        yield client, token, app


def auth(token):
    return {"Authorization": f"Bearer {token}"}


def test_health_public(env):
    client, _token, _app = env
    response = client.get("/api/v1/health")
    assert response.status_code == 200
    body = response.json()
    assert body["status"] == "ok"
    assert body["name"] == "Mac-de-Teste"
    assert body["version"]
    assert response.headers["cache-control"] == "no-store"


def test_unauthorized_format(env):
    client, _token, _app = env
    for path in ("/api/v1/stats", "/api/v1/info", "/api/v1/history",
                 "/api/v1/processes", "/api/v1/devices", "/api/v1/clipboard"):
        response = client.get(path)
        assert response.status_code == 401, path
        assert response.json() == {
            "error": {"code": "unauthorized", "message": "Token inválido ou ausente."}
        }
    response = client.get("/api/v1/stats", headers=auth("token-errado"))
    assert response.status_code == 401


def test_pair_flow_and_single_use(env):
    client, _token, _app = env
    code, _ = PairingManager().create_code()
    ok = client.post("/api/v1/pair", json={"code": code.lower(), "device_name": "Fire HD 8"})
    assert ok.status_code == 200
    body = ok.json()
    assert len(body["token"]) == 43
    assert body["device_id"].startswith("d_")
    assert body["api_version"] == 1
    again = client.post("/api/v1/pair", json={"code": code, "device_name": "Outro"})
    assert again.status_code == 401
    assert again.json()["error"]["code"] == "invalid_code"


def test_info_stats_history_processes_shapes(env):
    client, token, _app = env
    info = client.get("/api/v1/info", headers=auth(token)).json()
    assert info["machine_name"] == "Mac-de-Teste"
    assert info["api_version"] == 1
    assert info["features"]["clipboard"] == "off"
    assert info["features"]["clipboard_images"] == "off"
    assert info["clipboard_access"] == "unknown"
    assert info["cores_logical"] == 8

    stats = client.get("/api/v1/stats", headers=auth(token)).json()
    assert stats["cpu"]["per_core"]
    assert stats["disks"][0]["mount"] == "/System/Volumes/Data"
    assert stats["disks"][0]["primary"] is True
    assert stats["battery"]["plugged"] is True
    assert stats["aggregate"] is None

    history = client.get(
        "/api/v1/history?seconds=300&max_points=120", headers=auth(token)
    ).json()
    assert "interval_seconds" in history
    assert isinstance(history["points"], list)

    processes = client.get(
        "/api/v1/processes?sort=memory&limit=5", headers=auth(token)
    ).json()
    assert len(processes["processes"]) <= 5
    assert processes["processes"][0]["pid"] > 0


def test_info_temperature_feature_false_on_arm64(env, monkeypatch):
    # N16: mesmo com enable_temperature ligado, arm64 informa false.
    client, token, app = env
    app.state.painelmac.config.enable_temperature = True
    monkeypatch.setattr(
        "painelmac.server.routes_metrics.temperature_supported",
        lambda: False,
    )
    info = client.get("/api/v1/info", headers=auth(token)).json()
    assert info["features"]["temperature"] is False
    monkeypatch.setattr(
        "painelmac.server.routes_metrics.temperature_supported",
        lambda: True,
    )
    info = client.get("/api/v1/info", headers=auth(token)).json()
    assert info["features"]["temperature"] is True


def test_validation_422_format(env):
    client, token, _app = env
    for path in ("/api/v1/history?seconds=5", "/api/v1/history?max_points=9999",
                 "/api/v1/processes?sort=banana", "/api/v1/processes?limit=0",
                 "/api/v1/stats?aggregate_seconds=2",
                 "/api/v1/stats?aggregate_seconds=999"):
        response = client.get(path, headers=auth(token))
        assert response.status_code == 422, path
        assert response.json()["error"]["code"] == "validation_error"


def test_devices_list_and_revoke_closes_ws(env):
    client, token, _app = env
    devices = client.get("/api/v1/devices", headers=auth(token)).json()
    assert len(devices) == 1
    assert devices[0]["is_current"] is True
    device_id = devices[0]["device_id"]
    with client.websocket_connect(f"ws://127.0.0.1/api/v1/ws/stats?token={token}") as ws:
        first = ws.receive_json()
        assert first["type"] == "stats"
        removed = client.delete(f"/api/v1/devices/{device_id}", headers=auth(token))
        assert removed.status_code == 204
        with pytest.raises(WebSocketDisconnect) as excinfo:
            ws.receive_json()
        assert excinfo.value.code == 4401
    assert client.get("/api/v1/stats", headers=auth(token)).status_code == 401


def test_websocket_valid_and_invalid_token(env):
    client, token, _app = env
    with client.websocket_connect(f"ws://127.0.0.1/api/v1/ws/stats?token={token}") as ws:
        message = ws.receive_json()
        assert message["type"] == "stats"
        assert "cpu" in message["data"]
    with client.websocket_connect("ws://127.0.0.1/api/v1/ws/stats?token=errado") as ws:
        with pytest.raises(WebSocketDisconnect) as excinfo:
            ws.receive_json()
        assert excinfo.value.code == 4401


def test_websocket_invalid_interval_4400(env):
    client, token, _app = env
    for bad in ("500", "60001", "abc"):
        with client.websocket_connect(
            f"ws://127.0.0.1/api/v1/ws/stats?token={token}&interval_ms={bad}"
        ) as ws:
            with pytest.raises(WebSocketDisconnect) as excinfo:
                ws.receive_json()
            assert excinfo.value.code == 4400


def test_static_panel_served(env):
    client, _token, _app = env
    index = client.get("/")
    assert index.status_code == 200
    assert "Painel Mac" in index.text
    assert client.get("/app.js").status_code == 200
    assert client.get("/style.css").status_code == 200
    assert "cdn" not in index.text.lower()


def test_rate_limit_returns_429(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    config = Config(machine_name="Mac-Limite")
    app = create_app(config=config, collector=DemoCollector(seed=3), enable_mdns=False)
    with TestClient(app, base_url="http://127.0.0.1") as client:
        for _ in range(10):
            client.get("/api/v1/stats", headers=auth("errado"))
        response = client.get("/api/v1/stats", headers=auth("errado"))
        assert response.status_code == 429
        assert response.json()["error"]["code"] == "rate_limited"


def test_docs_and_openapi_disabled(env):
    """Item 13 da auditoria: /docs, /redoc e /openapi.json desligados.

    O contrato público vive em docs/API.md.
    """
    client, _token, _app = env
    for path in ("/docs", "/redoc", "/openapi.json"):
        response = client.get(path)
        assert response.status_code == 404, path
        assert response.json()["error"]["code"] == "not_found"


# ------------------------------------------------------- auditoria A2/A9
def test_valid_token_never_gets_429(env):
    """A2: bloqueio por IP pune token inválido, nunca o válido."""
    client, token, _app = env
    statuses = [
        client.get("/api/v1/stats", headers=auth("errado")).status_code
        for _ in range(12)
    ]
    assert statuses[:10] == [401] * 10
    assert statuses[10:] == [429, 429]
    assert client.get("/api/v1/stats", headers=auth(token)).status_code == 200
    # Inválido continua bloqueado; válido continua entrando.
    assert client.get("/api/v1/stats", headers=auth("errado")).status_code == 429
    assert client.get("/api/v1/stats").status_code == 429
    assert client.get("/api/v1/stats", headers=auth(token)).status_code == 200


def test_pair_from_blocked_ip_gets_429(env):
    """A2: /pair mantém is_blocked no início, mesmo com código certo."""
    client, token, _app = env
    for _ in range(12):
        client.get("/api/v1/stats", headers=auth("errado"))
    code, _ = PairingManager().create_code()
    response = client.post(
        "/api/v1/pair", json={"code": code, "device_name": "Outro aparelho"}
    )
    assert response.status_code == 429
    assert response.json()["error"]["code"] == "rate_limited"
    assert client.get("/api/v1/stats", headers=auth(token)).status_code == 200


def test_websocket_valid_token_never_gets_4429(env):
    """A2 no WebSocket: válido entra bloqueado; inválido fecha 4429."""
    client, token, _app = env
    for _ in range(12):
        client.get("/api/v1/stats", headers=auth("errado"))
    with client.websocket_connect(
        f"ws://127.0.0.1/api/v1/ws/stats?token={token}"
    ) as ws:
        assert ws.receive_json()["type"] == "stats"
    with client.websocket_connect(
        "ws://127.0.0.1/api/v1/ws/stats?token=errado"
    ) as ws:
        with pytest.raises(WebSocketDisconnect) as excinfo:
            ws.receive_json()
        assert excinfo.value.code == 4429


@pytest.mark.parametrize(
    "host",
    [
        "192.0.2.10",
        "192.0.2.10:8765",
        "[::1]:8765",
        "localhost",
        "localhost:8765",
        "meu-mac.local",
        "meu-mac.local:8765",
        "mac.exemplo.ts.net",
        "Mac-de-Teste",  # nome da máquina configurado (fixture env)
        "mac-de-teste:1234",
    ],
)
def test_host_allowed(env, host):
    client, _token, _app = env
    response = client.get("/api/v1/health", headers={"host": host})
    assert response.status_code == 200, host


@pytest.mark.parametrize(
    "host",
    [
        "evil.example.com",
        "testserver",
        "mac.local.evil.example.com",
        "ts.net",
        "local",
        "evil.example.com:abc",
        "host com espaco",
        "usuario@evil.example.com",
    ],
)
def test_host_rejected_with_400(env, host):
    """A9: Host estranho -> 400 no formato padrão, inclusive no health."""
    client, _token, _app = env
    response = client.get("/api/v1/health", headers={"host": host})
    assert response.status_code == 400, host
    assert response.json() == {
        "error": {"code": "invalid_host", "message": "Host não permitido."}
    }
    assert client.get("/", headers={"host": host}).status_code == 400


def test_websocket_host_rejected(env):
    client, token, _app = env
    # Fecha antes do accept: a exceção sai já na conexão.
    with pytest.raises(WebSocketDisconnect) as excinfo, client.websocket_connect(
        f"ws://evil.example.com/api/v1/ws/stats?token={token}"
    ):
        pass
    assert excinfo.value.code == 4400
