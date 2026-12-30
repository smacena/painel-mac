"""Testes da área de transferência (seções 5.5, 6.10, 8.7 e 13.1)."""

import asyncio
import io
import logging
import os
import threading
import time

import pytest
from conftest import make_app, pair_token
from fastapi.testclient import TestClient
from PIL import Image
from PIL.PngImagePlugin import PngInfo
from starlette.websockets import WebSocketDisconnect

from painelmac import clipboard as clipboard_module
from painelmac.clipboard import (
    ClipboardMonitor,
    ClipboardStore,
    clean_png,
    looks_like_secret,
    make_preview,
    make_thumbnail,
    process_image,
)
from painelmac.config import ClipboardConfig, Config, load_config
from painelmac.demo import DemoCollector
from painelmac.devices import DeviceStore, PairingManager
from painelmac.server import (
    AgentState,
    ClipboardEventQueue,
    WsClient,
    create_app,
)


class FakeReader:
    """Leitor falso da área de transferência (sem macOS)."""

    def __init__(self):
        self._count = 0
        self._types = []
        self._text = None
        self._image = None
        self.app_name = "Safari"
        self.bundle_id = "com.apple.Safari"
        self.behavior = "unknown"
        # Superconjunto dos leitores dos testes de regressão movidos:
        self.fail = False
        self.change_during_read = False
        self.block_read = None
        self.on_read_text = None

    @property
    def access(self):
        return self.behavior

    @access.setter
    def access(self, value):
        self.behavior = value

    def copy_text(self, text, types=None):
        self._count += 1
        self._text = text
        self._image = None
        self._types = types or ["public.utf8-plain-text"]

    def copy_image(self, data, image_format="png", types=None):
        self._count += 1
        self._image = (data, image_format)
        self._text = None
        self._types = types or [f"public.{image_format}"]

    def copy_image_and_text(self, data, text):
        self._count += 1
        self._image = (data, "png")
        self._text = text
        self._types = ["public.png", "public.utf8-plain-text"]

    def change_count(self):
        if self.fail:
            raise RuntimeError("indisponível")
        return self._count

    def types(self):
        return list(self._types)

    def read_text(self):
        if self.block_read is not None:
            self.block_read.wait(timeout=10)
        if self.on_read_text is not None:
            self.on_read_text()
        if self.change_during_read:
            self._count += 1
            self._text = "conteúdo novo"
        return self._text

    def read_image(self):
        return self._image

    def frontmost_app(self):
        return self.app_name, self.bundle_id

    def access_behavior(self):
        return self.behavior


def make_monitor(config=None):
    cfg = config or ClipboardConfig(enabled=True)
    reader = FakeReader()
    store = ClipboardStore(cfg)
    monitor = ClipboardMonitor(reader, cfg, store)
    monitor._last_change = 0
    return reader, store, monitor


def png_bytes(width=800, height=600, size=None, mode="RGB", text_meta=None):
    if size is not None:
        width, height = size
    buffer = io.BytesIO()
    info = None
    if text_meta:
        from PIL.PngImagePlugin import PngInfo

        info = PngInfo()
        info.add_text("Comment", text_meta)
    color = (10, 20, 30, 128) if mode == "RGBA" else (200, 30, 30)
    Image.new(mode, (width, height), color).save(buffer, format="PNG", pnginfo=info)
    return buffer.getvalue()


def tiff_bytes(width=100, height=50):
    buffer = io.BytesIO()
    Image.new("RGB", (width, height), (30, 30, 200)).save(buffer, format="TIFF")
    return buffer.getvalue()


# ---------------------------------------------------------------- filtros
def test_new_item_and_kinds():
    reader, store, monitor = make_monitor()
    reader.copy_text("Reunião amanhã às 14h")
    item = monitor.poll_once(now=1000.0)
    assert item is not None and item.kind == "text" and item.source_app == "Safari"
    reader.copy_text("https://exemplo.com/artigo")
    assert monitor.poll_once(now=1001.0).kind == "url"
    reader.copy_text("sandro@exemplo.com")
    assert monitor.poll_once(now=1002.0).kind == "email"
    assert store.count() == 3


def test_no_change_no_capture():
    reader, store, monitor = make_monitor()
    reader.copy_text("algo")
    assert monitor.poll_once(now=1000.0) is not None
    assert monitor.poll_once(now=1001.0) is None
    assert store.count() == 1


def test_duplicate_moves_to_top_with_new_id():
    reader, store, monitor = make_monitor()
    reader.copy_text("primeiro")
    first = monitor.poll_once(now=1000.0)
    reader.copy_text("segundo")
    monitor.poll_once(now=1001.0)
    reader.copy_text("primeiro")
    again = monitor.poll_once(now=1002.0)
    assert again.id > first.id
    items = store.list_items()
    assert [i.preview for i in items] == ["primeiro", "segundo"]
    assert store.count() == 2


def test_fifo_max_items_and_size_limit():
    cfg = ClipboardConfig(enabled=True, max_items=10, max_item_kb=1)
    reader, store, monitor = make_monitor(cfg)
    for index in range(12):
        reader.copy_text(f"item numero {index} com texto comum")
        monitor.poll_once(now=1000.0 + index)
    assert store.count() == 10
    previews = [i.preview for i in store.list_items(limit=50)]
    assert not any("numero 0 " in p or "numero 1 " in p for p in previews)
    reader.copy_text("x" * 2048)
    assert monitor.poll_once(now=2000.0) is None


def test_expiration_with_simulated_clock():
    cfg = ClipboardConfig(enabled=True, expire_hours=1)
    reader, store, monitor = make_monitor(cfg)
    reader.copy_text("vai expirar")
    monitor.poll_once(now=1000.0)
    assert store.expire(now=1000.0 + 3599) == 0
    assert store.expire(now=1000.0 + 3601) == 1
    assert store.count() == 0


@pytest.mark.parametrize(
    "privacy_type",
    [
        "org.nspasteboard.ConcealedType",
        "org.nspasteboard.TransientType",
        "org.nspasteboard.AutoGeneratedType",
    ],
)
def test_privacy_types_ignored(privacy_type):
    reader, store, monitor = make_monitor()
    reader.copy_text("conteudo qualquer", types=["public.utf8-plain-text", privacy_type])
    assert monitor.poll_once(now=1000.0) is None
    assert store.count() == 0


def test_ignored_app_and_empty_text():
    reader, store, monitor = make_monitor()
    reader.bundle_id = "com.1password.1password"
    reader.copy_text("copiado do gerenciador")
    assert monitor.poll_once(now=1000.0) is None
    reader.bundle_id = "com.apple.Safari"
    reader.copy_text("   \n  ")
    assert monitor.poll_once(now=1001.0) is None
    assert store.count() == 0


@pytest.mark.parametrize(
    "secret",
    [
        "ghp_1234567890abcdefghij",
        "gho_1234567890abcdefghij",
        "github_pat_11ABCDEFG0aBcDeFgHiJk",
        "sk-proj1234567890abcdefghij",
        "AKIAIOSFODNN7EXAMPLE",
        "xoxb-1234567890-abcdefghij",
        "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.assinatura123",
        "-----BEGIN RSA PRIVATE KEY-----",
        "aB3dE5gH7jK9mN1pQ3rS5t",
        "Xk9#mQ2$vL8pR4nW7zB3d",
    ],
)
def test_secret_like_positives(secret):
    assert looks_like_secret(secret) is True
    reader, store, monitor = make_monitor()
    reader.copy_text(secret)
    assert monitor.poll_once(now=1000.0) is None
    assert store.count() == 0


@pytest.mark.parametrize(
    "normal",
    [
        "Reunião amanhã às 14h, sala 3",
        "https://exemplo.com/um/artigo-bem-longo-com-slug",
        "sandro@exemplo.com.br",
        "comprar leite, ovos e pão",
        "O relatório ficou pronto, pode revisar quando der",
    ],
)
def test_secret_like_negatives(normal):
    assert looks_like_secret(normal) is False
    reader, store, monitor = make_monitor()
    reader.copy_text(normal)
    assert monitor.poll_once(now=1000.0) is not None


def test_preview_and_truncated():
    reader, store, monitor = make_monitor()
    long_text = "linha um\n" + "a" * 300
    reader.copy_text(long_text)
    monitor.poll_once(now=1000.0)
    item = store.list_items()[0]
    assert item.truncated is True
    assert len(item.preview) == 200
    assert "\n" not in item.preview
    reader.copy_text("curto")
    monitor.poll_once(now=1001.0)
    short = store.list_items()[0]
    assert short.truncated is False and short.preview == "curto"


# --------------------------------------------------------------- N8
def test_preview_truncated_whenever_preview_differs_from_text():
    # Texto curto com quebras: a prévia achata, então truncated=True —
    # app antigo que cola a prévia só com truncated=False não perde
    # as quebras de linha (endereço, código, comando de terminal).
    assert make_preview("linha 1\nlinha 2") == ("linha 1 linha 2", True)
    assert make_preview("a\r\nb\rc") == ("a b c", True)
    assert make_preview("termina\n") == ("termina ", True)
    # Sem quebra e dentro do limite: prévia É o texto (tabulação fica).
    assert make_preview("coluna1\tcoluna2") == ("coluna1\tcoluna2", False)
    assert make_preview("x" * 200) == ("x" * 200, False)
    preview, truncated = make_preview("x" * 201)
    assert preview == "x" * 200 and truncated is True

    reader, store, monitor = make_monitor()
    reader.copy_text("linha 1\nlinha 2\nlinha 3\tcom tab")
    monitor.poll_once(now=1000.0)
    item = store.list_items()[0]
    assert item.truncated is True
    assert "\n" not in item.preview
    # O texto completo continua byte a byte igual ao original.
    assert store.get(item.id).text == "linha 1\nlinha 2\nlinha 3\tcom tab"


def test_content_never_logged(caplog):
    reader, _store, monitor = make_monitor()
    secret_text = "texto bem particular que nao pode ir para o log"
    with caplog.at_level(logging.DEBUG):
        reader.copy_text(secret_text)
        monitor.poll_once(now=1000.0)
        reader.copy_text("ghp_1234567890abcdefghij")
        monitor.poll_once(now=1001.0)
    assert secret_text not in caplog.text
    assert "ghp_" not in caplog.text


# ---------------------------------------------------------------- imagens
def images_config(**kwargs):
    cfg = ClipboardConfig(enabled=True)
    cfg.images.enabled = True
    for key, value in kwargs.items():
        setattr(cfg.images, key, value)
    return cfg


def test_image_png_thumbnail_and_meta():
    reader, store, monitor = make_monitor(images_config())
    reader.copy_image(png_bytes(800, 600), "png")
    item = monitor.poll_once(now=1000.0)
    assert item is not None and item.kind == "image"
    listed = store.list_items()[0]
    assert listed.preview == "" and listed.truncated is False
    assert listed.image.width == 800 and listed.image.height == 600
    assert listed.image.mime == "image/png"
    with Image.open(io.BytesIO(item.thumb_bytes)) as thumb:
        assert max(thumb.size) <= 256
        assert thumb.format == "JPEG"


def test_image_tiff_converted_to_png():
    reader, _store, monitor = make_monitor(images_config())
    reader.copy_image(tiff_bytes(), "tiff")
    item = monitor.poll_once(now=1000.0)
    assert item is not None
    with Image.open(io.BytesIO(item.image_bytes)) as converted:
        assert converted.format == "PNG"
        assert converted.size == (100, 50)


def test_image_file_icon_ignored():
    reader, store, monitor = make_monitor(images_config())
    reader.copy_image(
        png_bytes(64, 64), "png", types=["public.png", "public.file-url"]
    )
    assert monitor.poll_once(now=1000.0) is None
    assert store.count() == 0


def test_image_limits_size_count_expiry():
    cfg = images_config(max_image_mb=1, max_images=2, expire_hours=1)
    reader, store, monitor = make_monitor(cfg)
    big = png_bytes(2000, 2000)
    if len(big) <= 1024 * 1024:  # garante passar do limite com ruído
        import os
        import random

        rng = random.Random(1)
        image = Image.frombytes("RGB", (1200, 1200), os.urandom(1200 * 1200 * 3))
        buffer = io.BytesIO()
        image.save(buffer, format="PNG")
        big = buffer.getvalue()
        assert rng  # seed documentada
    reader.copy_image(big, "png")
    assert monitor.poll_once(now=1000.0) is None
    for index in range(3):
        reader.copy_image(png_bytes(50 + index, 40), "png")
        assert monitor.poll_once(now=1001.0 + index) is not None
    assert store.count() == 2  # FIFO das imagens
    assert store.expire(now=1003.0 + 3601) == 2


def test_images_ignored_when_subresource_off():
    cfg = ClipboardConfig(enabled=True)  # imagens desligadas
    reader, store, monitor = make_monitor(cfg)
    reader.copy_image(png_bytes(64, 64), "png")
    assert monitor.poll_once(now=1000.0) is None
    assert store.count() == 0


# --------------------------------------------------------------- N10
def test_image_and_text_together_record_both_text_on_top():
    # Planilha copia imagem + texto das células: os dois entram, o
    # texto por último (topo da lista, id maior).
    reader, store, monitor = make_monitor(images_config())
    reader.copy_image_and_text(png_bytes(120, 80), "nome\tvalor\nproduto\t42")
    item = monitor.poll_once(now=1000.0)
    assert store.count() == 2
    listed = store.list_items()
    assert [entry.kind for entry in listed] == ["text", "image"]
    assert item is not None and item.kind == "text"
    assert item.id == listed[0].id > listed[1].id
    assert store.get(listed[0].id).text == "nome\tvalor\nproduto\t42"


def test_image_and_secret_text_discard_both():
    # Texto-segredo descarta também a imagem (pode mostrar o segredo)
    # e conta uma vez só no contador de ignorados.
    reader, store, monitor = make_monitor(images_config())
    fake_secret = "ghp_" + "1234567890" + "abcdefghij"
    reader.copy_image_and_text(png_bytes(120, 80), fake_secret)
    assert monitor.poll_once(now=1000.0) is None
    assert store.count() == 0
    assert monitor.ignored_secret_count == 1


def test_image_with_empty_or_oversize_text_records_image_only():
    cfg = images_config()
    cfg.max_item_kb = 1
    reader, store, monitor = make_monitor(cfg)
    reader.copy_image_and_text(png_bytes(60, 40), "   \n  ")
    item = monitor.poll_once(now=1000.0)
    assert item is not None and item.kind == "image"
    assert store.count() == 1
    # Texto acima do limite cai sozinho; a imagem continua entrando.
    reader.copy_image_and_text(png_bytes(61, 40), "texto comum " * 200)
    item = monitor.poll_once(now=1001.0)
    assert item is not None and item.kind == "image"
    assert store.count() == 2
    assert all(entry.kind == "image" for entry in store.list_items())


def test_text_with_invalid_image_records_text_only():
    reader, store, monitor = make_monitor(images_config())
    reader.copy_image_and_text(b"isto nao e um png", "texto da planilha")
    item = monitor.poll_once(now=1000.0)
    assert item is not None and item.kind == "text"
    assert store.count() == 1


# ------------------------------------------------------------------- rotas
@pytest.fixture()
def clip_env(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_MDNS", "1")
    config = load_config()
    config.clipboard.enabled = True
    config.clipboard.images.enabled = True
    reader = FakeReader()
    app = create_app(
        config=config, collector=DemoCollector(seed=9),
        clipboard_reader=reader, enable_mdns=False,
    )
    with TestClient(app, base_url="http://127.0.0.1") as client:
        code, _ = PairingManager().create_code()
        token = client.post(
            "/api/v1/pair", json={"code": code, "device_name": "Teste"}
        ).json()["token"]
        yield client, {"Authorization": f"Bearer {token}"}, token, app, reader


def test_routes_409_when_disabled(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    config = load_config()  # clipboard desligado por padrão
    app = create_app(config=config, collector=DemoCollector(seed=9), enable_mdns=False)
    with TestClient(app, base_url="http://127.0.0.1") as client:
        code, _ = PairingManager().create_code()
        token = client.post(
            "/api/v1/pair", json={"code": code, "device_name": "Teste"}
        ).json()["token"]
        headers = {"Authorization": f"Bearer {token}"}
        response = client.get("/api/v1/clipboard", headers=headers)
        assert response.status_code == 409
        assert response.json()["error"]["code"] == "clipboard_disabled"
        assert client.delete("/api/v1/clipboard", headers=headers).status_code == 409
        with client.websocket_connect(f"ws://127.0.0.1/api/v1/ws/clipboard?token={token}") as ws:
            with pytest.raises(WebSocketDisconnect) as excinfo:
                ws.receive_json()
            assert excinfo.value.code == 4409


def test_routes_list_get_since_delete(clip_env):
    client, headers, _token, app, _reader = clip_env
    store = app.state.painelmac.clipboard_store
    store.add_text("primeiro item", source_app="Notas")
    second = store.add_text("https://exemplo.com", source_app="Safari")

    listed = client.get("/api/v1/clipboard", headers=headers).json()
    assert listed["enabled"] is True
    assert [i["id"] for i in listed["items"]] == [second.id, second.id - 1]

    since = client.get(
        f"/api/v1/clipboard?since_id={second.id - 1}", headers=headers
    ).json()
    assert [i["id"] for i in since["items"]] == [second.id]

    full = client.get(f"/api/v1/clipboard/{second.id}", headers=headers).json()
    assert full["text"] == "https://exemplo.com"
    assert full["kind"] == "url"

    missing = client.get("/api/v1/clipboard/99999", headers=headers)
    assert missing.status_code == 404
    assert missing.json()["error"]["code"] == "not_found"

    assert client.delete(f"/api/v1/clipboard/{second.id}", headers=headers).status_code == 204
    assert client.get(f"/api/v1/clipboard/{second.id}", headers=headers).status_code == 404
    assert client.delete("/api/v1/clipboard", headers=headers).status_code == 204
    assert client.get("/api/v1/clipboard", headers=headers).json()["items"] == []


def test_image_routes_and_409(clip_env):
    client, headers, _token, app, _reader = clip_env
    store = app.state.painelmac.clipboard_store
    text_item = store.add_text("so texto")
    reader = FakeReader()
    monitor = ClipboardMonitor(reader, app.state.painelmac.config.clipboard, store)
    monitor._last_change = 0
    reader.copy_image(png_bytes(300, 200), "png")
    image_item = monitor.poll_once()

    thumb = client.get(f"/api/v1/clipboard/{image_item.id}/thumbnail", headers=headers)
    assert thumb.status_code == 200
    assert thumb.headers["content-type"] == "image/jpeg"
    assert thumb.headers["cache-control"] == "no-store"
    full = client.get(f"/api/v1/clipboard/{image_item.id}/image", headers=headers)
    assert full.status_code == 200
    assert full.headers["content-type"] == "image/png"
    assert int(full.headers["content-length"]) == len(full.content)

    assert client.get(
        f"/api/v1/clipboard/{text_item.id}/thumbnail", headers=headers
    ).status_code == 404
    assert client.get("/api/v1/clipboard/99999/image", headers=headers).status_code == 404

    app.state.painelmac.config.clipboard.images.enabled = False
    disabled = client.get(f"/api/v1/clipboard/{image_item.id}/image", headers=headers)
    assert disabled.status_code == 409
    assert disabled.json()["error"]["code"] == "images_disabled"


def test_websocket_events(clip_env):
    client, headers, token, app, _reader = clip_env
    store = app.state.painelmac.clipboard_store
    with client.websocket_connect(f"ws://127.0.0.1/api/v1/ws/clipboard?token={token}") as ws:
        assert ws.receive_json() == {"type": "ping"}  # ping inicial de registro
        item = store.add_text("evento novo", source_app="Notas")
        message = ws.receive_json()
        assert message["type"] == "clipboard_item"
        assert message["data"]["id"] == item.id
        assert message["data"]["preview"] == "evento novo"
        client.delete(f"/api/v1/clipboard/{item.id}", headers=headers)
        message = ws.receive_json()
        assert message == {"type": "clipboard_removed", "data": {"id": item.id}}
        store.add_text("outro")
        assert ws.receive_json()["type"] == "clipboard_item"
        client.delete("/api/v1/clipboard", headers=headers)
        assert ws.receive_json() == {"type": "clipboard_cleared"}


def test_info_features_and_access(clip_env):
    client, headers, _token, _app, reader = clip_env
    reader.behavior = "alwaysAllow"
    info = client.get("/api/v1/info", headers=headers).json()
    assert info["features"]["clipboard"] == "on"
    assert info["features"]["clipboard_images"] == "on"
    assert info["clipboard_access"] == "alwaysAllow"


# ------------------------------------------- regressões das auditorias
# (movidas de test_regressions*.py, reagrupadas por módulo — A14)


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
    with TestClient(app, base_url="http://127.0.0.1") as client:
        token = pair_token(client)
        with client.websocket_connect(f"ws://127.0.0.1/api/v1/ws/clipboard?token={token}") as ws:
            assert ws.receive_json() == {"type": "ping"}
            app.state.painelmac.config.clipboard.enabled = False
            with pytest.raises(WebSocketDisconnect) as excinfo:
                ws.receive_json()
            assert excinfo.value.code == 4409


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
    with TestClient(app, base_url="http://127.0.0.1") as client:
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


# --------------------------------------------------------------- item 6
def test_clipboard_ws_no_delivery_after_revoke(tmp_path, monkeypatch):
    reader = FakeReader()
    app = make_app(tmp_path, monkeypatch, clipboard=True, reader=reader)
    with TestClient(app, base_url="http://127.0.0.1") as client:
        token = pair_token(client)
        device_id = DeviceStore().list_devices()[0].device_id
        with client.websocket_connect(f"ws://127.0.0.1/api/v1/ws/clipboard?token={token}") as ws:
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
