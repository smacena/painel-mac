"""Servidor FastAPI: REST + WebSocket (seções 6.6, 7 e 7.10).

Coleta adaptativa: 1 s enquanto algum cliente WebSocket pedir atualizações
em menos de 5 s; 5 s nos demais casos, inclusive sem clientes.
"""

from __future__ import annotations

import asyncio
import logging
import time
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager, suppress
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from fastapi import FastAPI, Query, Request, WebSocket
from fastapi.exceptions import RequestValidationError
from fastapi.responses import FileResponse, JSONResponse, Response
from starlette.exceptions import HTTPException as StarletteHTTPException
from starlette.websockets import WebSocketDisconnect, WebSocketState

from . import API_VERSION, __version__
from .clipboard import (
    ClipboardMonitor,
    ClipboardStore,
    MacPasteboardReader,
    PasteboardReader,
)
from .collector import Collector, CollectorProtocol
from .config import Config, config_path, home_dir, load_config, mdns_disabled, read_json
from .devices import Device, DeviceLimitError, DeviceStore, PairingManager, sanitize_device_name
from .discovery import Discovery
from .history import History, compute_aggregate
from .models import (
    ClipboardItemFull,
    ClipboardListResponse,
    DeviceInfo,
    Features,
    HealthResponse,
    HistoryResponse,
    InfoResponse,
    PairRequest,
    PairResponse,
    ProcessesResponse,
    StatsResponse,
    iso_utc,
    iso_utc_seconds,
)
from .security import RateLimiter

logger = logging.getLogger("painelmac.server")

MAX_WS_CLIENTS = 5
WEB_DIR = Path(__file__).parent / "web"
CLEAR_REQUEST_FILE = "clipboard-clear.request"


class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str) -> None:
        super().__init__(message)
        self.status = status
        self.code = code
        self.message = message


def error_response(status: int, code: str, message: str) -> JSONResponse:
    return JSONResponse(
        status_code=status,
        content={"error": {"code": code, "message": message}},
        headers={"Cache-Control": "no-store"},
    )


def effective_interval(interval_ms_list: list[int], config: Config) -> float:
    """Coleta adaptativa (7.10): rápida só com cliente pedindo menos de 5 s."""
    if any(value < 5000 for value in interval_ms_list):
        return float(config.interval_seconds)
    return float(config.idle_interval_seconds)


@dataclass(eq=False)
class WsClient:
    websocket: WebSocket
    device_id: str
    kind: str  # stats | clipboard
    interval_ms: int = 1000
    last_sent_epoch: float = 0.0
    last_message_at: float = field(default_factory=time.monotonic)
    send_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    queue: asyncio.Queue | None = None


class AgentState:
    """Estado compartilhado do agente."""

    def __init__(
        self,
        config: Config,
        collector: CollectorProtocol,
        clipboard_reader: PasteboardReader | None = None,
        enable_mdns: bool | None = None,
    ) -> None:
        self.config = config
        self.collector = collector
        self.history = History(history_seconds=config.history_seconds)
        self.devices = DeviceStore()
        self.pairing = PairingManager()
        self.rate_limiter = RateLimiter()
        self.clipboard_store = ClipboardStore(config.clipboard)
        self.clipboard_reader = clipboard_reader
        self.clipboard_monitor: ClipboardMonitor | None = None
        self.clipboard_unavailable = False
        self.enable_mdns = (not mdns_disabled()) if enable_mdns is None else enable_mdns
        self.discovery: Discovery | None = None
        self.latest: StatsResponse | None = None
        self.latest_epoch: float = 0.0
        self.ws_clients: set[WsClient] = set()
        self._collect_task: asyncio.Task | None = None
        self._config_mtime: float | None = self._mtime(config_path())
        self._loop: asyncio.AbstractEventLoop | None = None
        self.clipboard_store.add_listener(self._on_clipboard_event)

    @staticmethod
    def _mtime(path: Path) -> float | None:
        try:
            return path.stat().st_mtime
        except OSError:
            return None

    # -- amostra ---------------------------------------------------------
    def ensure_sample(self) -> StatsResponse:
        if self.latest is None:
            self.record_sample(self.collector.sample())
        assert self.latest is not None
        return self.latest

    def record_sample(self, sample: StatsResponse) -> None:
        self.latest = sample
        self.latest_epoch = time.time()
        self.history.add(sample, epoch=self.latest_epoch)

    # -- área de transferência ------------------------------------------
    def clipboard_feature(self) -> str:
        if not self.config.clipboard.enabled:
            return "off"
        if self.clipboard_unavailable or (
            self.clipboard_monitor is not None and self.clipboard_monitor.unavailable
        ):
            return "unavailable"
        return "on"

    def clipboard_images_feature(self) -> str:
        if not self.config.clipboard.enabled or not self.config.clipboard.images.enabled:
            return "off"
        if self.clipboard_feature() == "unavailable":
            return "unavailable"
        return "on"

    def clipboard_access(self) -> str:
        if self.clipboard_monitor is not None:
            return self.clipboard_monitor.access_behavior()
        if self.clipboard_reader is not None:
            try:
                return self.clipboard_reader.access_behavior() or "unknown"
            except Exception:
                return "unknown"
        return "unknown"

    def start_clipboard_monitor(self) -> None:
        if not self.config.clipboard.enabled or self.clipboard_monitor is not None:
            return
        reader = self.clipboard_reader
        if reader is None:
            try:
                reader = MacPasteboardReader()
            except Exception:
                self.clipboard_unavailable = True
                logger.warning(
                    "Histórico da área de transferência indisponível neste sistema."
                )
                return
            self.clipboard_reader = reader
        self.clipboard_store.config = self.config.clipboard
        monitor = ClipboardMonitor(reader, self.config.clipboard, self.clipboard_store)
        self.clipboard_monitor = monitor
        monitor.start()
        if monitor.unavailable:
            self.clipboard_unavailable = True

    def stop_clipboard_monitor(self) -> None:
        if self.clipboard_monitor is not None:
            self.clipboard_monitor.stop()
            self.clipboard_monitor = None

    def _on_clipboard_event(self, event: str, payload: Any) -> None:
        if self._loop is None:
            return
        for client in list(self.ws_clients):
            if client.kind == "clipboard" and client.queue is not None:
                self._loop.call_soon_threadsafe(client.queue.put_nowait, (event, payload))

    # -- ciclo de vida ----------------------------------------------------
    async def start(self) -> None:
        self._loop = asyncio.get_running_loop()
        loop = self._loop
        sample = await loop.run_in_executor(None, self.collector.sample)
        self.record_sample(sample)
        self.start_clipboard_monitor()
        if self.enable_mdns:
            self.discovery = Discovery(self.config.machine_name, self.config.port)
            await loop.run_in_executor(None, self.discovery.start)
        self._collect_task = asyncio.create_task(self._collect_loop())

    async def stop(self) -> None:
        if self._collect_task is not None:
            self._collect_task.cancel()
            with suppress(asyncio.CancelledError):
                await self._collect_task
            self._collect_task = None
        for client in list(self.ws_clients):
            with suppress(Exception):
                await client.websocket.close(code=1001)
        self.ws_clients.clear()
        self.stop_clipboard_monitor()
        if self.discovery is not None:
            self.discovery.stop()
            self.discovery = None

    async def _collect_loop(self) -> None:
        loop = asyncio.get_running_loop()
        while True:
            intervals = [c.interval_ms for c in self.ws_clients if c.kind == "stats"]
            await asyncio.sleep(effective_interval(intervals, self.config))
            try:
                sample = await loop.run_in_executor(None, self.collector.sample)
                self.record_sample(sample)
                await self._broadcast_stats()
                await self._close_revoked_clients()
                self._poll_local_commands()
            except asyncio.CancelledError:
                raise
            except Exception:
                logger.exception("Falha na coleta de métricas.")

    def _poll_local_commands(self) -> None:
        """Comandos locais da CLI: limpar clipboard e recarregar configuração.

        ``painelmac clipboard clear`` grava um arquivo de pedido (sem token,
        só quem tem acesso local à pasta 0700 consegue); ligar/desligar o
        histórico pela CLI é aplicado aqui sem reiniciar o serviço.
        """
        request_file = home_dir() / CLEAR_REQUEST_FILE
        if request_file.exists():
            request_file.unlink(missing_ok=True)
            self.clipboard_store.clear()
            logger.info("Histórico da área de transferência apagado por comando local.")
        mtime = self._mtime(config_path())
        if mtime != self._config_mtime:
            self._config_mtime = mtime
            fresh = read_json(config_path(), None)
            if isinstance(fresh, dict):
                new_config = Config.from_dict(fresh)
                was_enabled = self.config.clipboard.enabled
                was_images = self.config.clipboard.images.enabled
                self.config.clipboard = new_config.clipboard
                self.config.enable_temperature = new_config.enable_temperature
                self.clipboard_store.config = self.config.clipboard
                if was_enabled and not new_config.clipboard.enabled:
                    self.stop_clipboard_monitor()
                    self.clipboard_store.clear()
                elif not was_enabled and new_config.clipboard.enabled:
                    self.clipboard_unavailable = False
                    self.start_clipboard_monitor()
                if was_images and not new_config.clipboard.images.enabled:
                    self.clipboard_store.delete_images()

    async def _close_revoked_clients(self) -> None:
        for client in list(self.ws_clients):
            if not self.devices.exists(client.device_id):
                self.ws_clients.discard(client)
                with suppress(Exception):
                    await client.websocket.close(code=4401, reason="invalid_token")

    async def _broadcast_stats(self) -> None:
        now = time.monotonic()
        for client in list(self.ws_clients):
            if client.kind != "stats":
                continue
            if (now - client.last_message_at) * 1000 < client.interval_ms:
                continue
            await self._send_stats(client)

    async def _send_stats(self, client: WsClient) -> bool:
        sample = self.ensure_sample()
        entries = self.history.points_since(client.last_sent_epoch)
        seconds = max(0.0, self.latest_epoch - client.last_sent_epoch)
        aggregate = compute_aggregate(entries, seconds) if client.last_sent_epoch else None
        payload = sample.model_copy(update={"aggregate": aggregate})
        message = {"type": "stats", "data": payload.model_dump(mode="json")}
        try:
            async with client.send_lock:
                await client.websocket.send_json(message)
        except Exception:
            self.ws_clients.discard(client)
            return False
        client.last_sent_epoch = self.latest_epoch
        client.last_message_at = time.monotonic()
        return True

    async def send_ping_if_needed(self, client: WsClient) -> bool:
        if time.monotonic() - client.last_message_at < 20:
            return True
        try:
            async with client.send_lock:
                await client.websocket.send_json({"type": "ping"})
        except Exception:
            self.ws_clients.discard(client)
            return False
        client.last_message_at = time.monotonic()
        return True


def create_app(
    config: Config | None = None,
    collector: CollectorProtocol | None = None,
    clipboard_reader: PasteboardReader | None = None,
    enable_mdns: bool | None = None,
) -> FastAPI:
    cfg = config if config is not None else load_config()
    if collector is None:
        collector = Collector(enable_temperature=cfg.enable_temperature)
    state = AgentState(cfg, collector, clipboard_reader, enable_mdns)

    @asynccontextmanager
    async def lifespan(_app: FastAPI) -> AsyncIterator[None]:
        await state.start()
        try:
            yield
        finally:
            await state.stop()

    app = FastAPI(title="Painel Mac", version=__version__, lifespan=lifespan)
    app.state.painelmac = state

    @app.middleware("http")
    async def no_store(request: Request, call_next: Any) -> Response:
        response: Response = await call_next(request)
        if request.url.path.startswith("/api/"):
            response.headers["Cache-Control"] = "no-store"
        return response

    @app.exception_handler(ApiError)
    async def api_error_handler(_request: Request, exc: ApiError) -> JSONResponse:
        return error_response(exc.status, exc.code, exc.message)

    @app.exception_handler(RequestValidationError)
    async def validation_handler(
        _request: Request, _exc: RequestValidationError
    ) -> JSONResponse:
        return error_response(422, "validation_error", "Parâmetros inválidos.")

    @app.exception_handler(StarletteHTTPException)
    async def http_error_handler(
        _request: Request, exc: StarletteHTTPException
    ) -> JSONResponse:
        codes = {401: "unauthorized", 404: "not_found", 405: "not_found",
                 422: "validation_error", 429: "rate_limited"}
        code = codes.get(exc.status_code, "internal_error")
        message = "Recurso não encontrado." if exc.status_code == 404 else "Erro na requisição."
        return error_response(exc.status_code, code, message)

    @app.exception_handler(Exception)
    async def internal_error_handler(_request: Request, exc: Exception) -> JSONResponse:
        logger.exception("Erro interno: %s", type(exc).__name__)
        return error_response(500, "internal_error", "Erro interno do agente.")

    def client_ip(request: Request) -> str:
        return request.client.host if request.client else "desconhecido"

    def require_device(request: Request) -> Device:
        ip = client_ip(request)
        if state.rate_limiter.is_blocked(ip):
            raise ApiError(429, "rate_limited", "Muitas tentativas. Aguarde alguns minutos.")
        header = request.headers.get("authorization", "")
        token = header[7:].strip() if header.lower().startswith("bearer ") else ""
        device = state.devices.authenticate(token) if token else None
        if device is None:
            state.rate_limiter.record_failure(ip)
            raise ApiError(401, "unauthorized", "Token inválido ou ausente.")
        state.rate_limiter.record_success(ip)
        return device

    def require_clipboard() -> None:
        feature = state.clipboard_feature()
        if feature == "off":
            raise ApiError(
                409, "clipboard_disabled",
                "Histórico da área de transferência desativado no Mac.",
            )
        if feature == "unavailable":
            raise ApiError(
                409, "clipboard_unavailable",
                "Histórico da área de transferência indisponível no Mac.",
            )

    # -- rotas públicas ---------------------------------------------------
    @app.get("/api/v1/health", response_model=HealthResponse)
    async def health() -> HealthResponse:
        return HealthResponse(version=__version__, name=state.config.machine_name)

    @app.post("/api/v1/pair", response_model=PairResponse)
    async def pair(payload: PairRequest, request: Request) -> PairResponse:
        ip = client_ip(request)
        if state.rate_limiter.is_blocked(ip):
            raise ApiError(429, "rate_limited", "Muitas tentativas. Aguarde alguns minutos.")
        name = sanitize_device_name(payload.device_name)
        if not name:
            raise ApiError(422, "validation_error", "Nome do dispositivo inválido.")
        if not state.pairing.verify_and_consume(payload.code):
            state.rate_limiter.record_failure(ip)
            raise ApiError(401, "invalid_code", "Código inválido, expirado ou já usado.")
        try:
            device, token = state.devices.add_device(name)
        except DeviceLimitError as exc:
            raise ApiError(409, "device_limit", str(exc)) from exc
        state.rate_limiter.record_success(ip)
        logger.info("Novo dispositivo pareado: %s.", device.name)
        return PairResponse(
            token=token,
            device_id=device.device_id,
            machine_name=state.config.machine_name,
            api_version=API_VERSION,
        )

    # -- rotas autenticadas ------------------------------------------------
    @app.get("/api/v1/info", response_model=InfoResponse)
    async def info(request: Request) -> InfoResponse:
        require_device(request)
        static = state.collector.static_info()
        return InfoResponse(
            machine_name=state.config.machine_name,
            os=str(static.get("os", "")),
            arch=str(static.get("arch", "")),
            chip=str(static.get("chip", "")),
            model=str(static.get("model", "")),
            cores_physical=int(static.get("cores_physical", 1)),
            cores_logical=int(static.get("cores_logical", 1)),
            memory_total=int(static.get("memory_total", 0)),
            agent_version=__version__,
            api_version=API_VERSION,
            interval_seconds=float(state.config.interval_seconds),
            features=Features(
                temperature=bool(state.config.enable_temperature),
                battery=bool(static.get("battery", False)),
                clipboard=state.clipboard_feature(),
                clipboard_images=state.clipboard_images_feature(),
            ),
            clipboard_access=state.clipboard_access(),
        )

    @app.get("/api/v1/stats", response_model=StatsResponse)
    async def stats(
        request: Request,
        aggregate_seconds: float | None = Query(default=None, ge=5, le=300),
    ) -> StatsResponse:
        require_device(request)
        sample = state.ensure_sample()
        aggregate = None
        if aggregate_seconds is not None:
            aggregate = compute_aggregate(
                state.history.window(aggregate_seconds), aggregate_seconds
            )
        return sample.model_copy(update={"aggregate": aggregate})

    @app.get("/api/v1/history", response_model=HistoryResponse)
    async def history(
        request: Request,
        seconds: int = Query(default=300, ge=10, le=3600),
        max_points: int = Query(default=120, ge=10, le=600),
    ) -> HistoryResponse:
        require_device(request)
        state.ensure_sample()
        interval, points = state.history.slice(seconds, max_points)
        return HistoryResponse(interval_seconds=interval, points=points)

    @app.get("/api/v1/processes", response_model=ProcessesResponse)
    async def processes(
        request: Request,
        sort: str = Query(default="cpu", pattern="^(cpu|memory)$"),
        limit: int = Query(default=15, ge=1, le=50),
    ) -> ProcessesResponse:
        require_device(request)
        return ProcessesResponse(
            timestamp=iso_utc(time.time()),
            processes=state.collector.processes(sort=sort, limit=limit),
        )

    @app.get("/api/v1/devices", response_model=list[DeviceInfo])
    async def list_devices(request: Request) -> list[DeviceInfo]:
        current = require_device(request)
        return [
            DeviceInfo(
                device_id=device.device_id,
                name=device.name,
                created_at=iso_utc_seconds(device.created_at),
                last_seen=iso_utc_seconds(device.last_seen) if device.last_seen else None,
                is_current=device.device_id == current.device_id,
            )
            for device in state.devices.list_devices()
        ]

    @app.delete("/api/v1/devices/{device_id}", status_code=204)
    async def delete_device(device_id: str, request: Request) -> Response:
        require_device(request)
        if not state.devices.revoke(device_id):
            raise ApiError(404, "not_found", "Dispositivo não encontrado.")
        for client in list(state.ws_clients):
            if client.device_id == device_id:
                state.ws_clients.discard(client)
                with suppress(Exception):
                    await client.websocket.close(code=4401, reason="invalid_token")
        return Response(status_code=204)

    # -- área de transferência ---------------------------------------------
    @app.get("/api/v1/clipboard", response_model=ClipboardListResponse)
    async def clipboard_list(
        request: Request,
        limit: int = Query(default=50, ge=1, le=200),
        since_id: int = Query(default=0, ge=0),
    ) -> ClipboardListResponse:
        require_device(request)
        require_clipboard()
        state.clipboard_store.expire()
        return ClipboardListResponse(
            enabled=True, items=state.clipboard_store.list_items(limit, since_id)
        )

    @app.get("/api/v1/clipboard/{item_id}", response_model=ClipboardItemFull)
    async def clipboard_item(item_id: int, request: Request) -> ClipboardItemFull:
        require_device(request)
        require_clipboard()
        item = state.clipboard_store.get(item_id)
        if item is None:
            raise ApiError(404, "not_found", "Item não encontrado.")
        return item.to_full_item()

    @app.get("/api/v1/clipboard/{item_id}/thumbnail")
    async def clipboard_thumbnail(item_id: int, request: Request) -> Response:
        require_device(request)
        require_clipboard()
        if state.clipboard_images_feature() != "on":
            raise ApiError(409, "images_disabled", "Imagens da área de transferência desativadas.")
        item = state.clipboard_store.get(item_id)
        if item is None or item.kind != "image" or item.thumb_bytes is None:
            raise ApiError(404, "not_found", "Item não encontrado.")
        return Response(
            content=item.thumb_bytes,
            media_type="image/jpeg",
            headers={
                "Content-Length": str(len(item.thumb_bytes)),
                "Cache-Control": "no-store",
            },
        )

    @app.get("/api/v1/clipboard/{item_id}/image")
    async def clipboard_image(item_id: int, request: Request) -> Response:
        require_device(request)
        require_clipboard()
        if state.clipboard_images_feature() != "on":
            raise ApiError(409, "images_disabled", "Imagens da área de transferência desativadas.")
        item = state.clipboard_store.get(item_id)
        if item is None or item.kind != "image" or item.image_bytes is None:
            raise ApiError(404, "not_found", "Item não encontrado.")
        return Response(
            content=item.image_bytes,
            media_type="image/png",
            headers={
                "Content-Length": str(len(item.image_bytes)),
                "Cache-Control": "no-store",
            },
        )

    @app.delete("/api/v1/clipboard/{item_id}", status_code=204)
    async def clipboard_delete(item_id: int, request: Request) -> Response:
        require_device(request)
        require_clipboard()
        if not state.clipboard_store.delete(item_id):
            raise ApiError(404, "not_found", "Item não encontrado.")
        return Response(status_code=204)

    @app.delete("/api/v1/clipboard", status_code=204)
    async def clipboard_clear(request: Request) -> Response:
        require_device(request)
        require_clipboard()
        state.clipboard_store.clear()
        return Response(status_code=204)

    # -- WebSockets ----------------------------------------------------------
    async def ws_authenticate(websocket: WebSocket) -> Device | None:
        ip = websocket.client.host if websocket.client else "desconhecido"
        if state.rate_limiter.is_blocked(ip):
            await websocket.close(code=4429, reason="rate_limited")
            return None
        token = websocket.query_params.get("token", "")
        device = state.devices.authenticate(token) if token else None
        if device is None:
            state.rate_limiter.record_failure(ip)
            await websocket.close(code=4401, reason="invalid_token")
            return None
        state.rate_limiter.record_success(ip)
        return device

    @app.websocket("/api/v1/ws/stats")
    async def ws_stats(websocket: WebSocket) -> None:
        await websocket.accept()
        raw_interval = websocket.query_params.get("interval_ms", "1000")
        try:
            interval_ms = int(raw_interval)
        except ValueError:
            interval_ms = -1
        if interval_ms < 1000 or interval_ms > 60000:
            await websocket.close(code=4400, reason="invalid_interval")
            return
        device = await ws_authenticate(websocket)
        if device is None:
            return
        if len(state.ws_clients) >= MAX_WS_CLIENTS:
            await websocket.close(code=1013, reason="too_many_connections")
            return
        if state._loop is None:
            state._loop = asyncio.get_running_loop()
        client = WsClient(
            websocket=websocket, device_id=device.device_id,
            kind="stats", interval_ms=interval_ms,
        )
        state.ws_clients.add(client)
        try:
            await state._send_stats(client)
            while websocket.client_state == WebSocketState.CONNECTED:
                with suppress(TimeoutError):
                    await asyncio.wait_for(websocket.receive_text(), timeout=1.0)
                if not state.devices.exists(device.device_id):
                    await websocket.close(code=4401, reason="invalid_token")
                    break
                if not await state.send_ping_if_needed(client):
                    break
        except WebSocketDisconnect:
            pass
        finally:
            state.ws_clients.discard(client)

    @app.websocket("/api/v1/ws/clipboard")
    async def ws_clipboard(websocket: WebSocket) -> None:
        await websocket.accept()
        device = await ws_authenticate(websocket)
        if device is None:
            return
        if state.clipboard_feature() != "on":
            await websocket.close(code=4409, reason="clipboard_disabled")
            return
        if len(state.ws_clients) >= MAX_WS_CLIENTS:
            await websocket.close(code=1013, reason="too_many_connections")
            return
        if state._loop is None:
            state._loop = asyncio.get_running_loop()
        queue: asyncio.Queue = asyncio.Queue()
        client = WsClient(
            websocket=websocket, device_id=device.device_id,
            kind="clipboard", queue=queue,
        )
        state.ws_clients.add(client)
        try:
            # Ping inicial: sinaliza que o cliente já está registrado para
            # eventos (o cliente pode ignorar pings, seção 7.9).
            await websocket.send_json({"type": "ping"})
            client.last_message_at = time.monotonic()
            while websocket.client_state == WebSocketState.CONNECTED:
                try:
                    event, payload = await asyncio.wait_for(queue.get(), timeout=1.0)
                except TimeoutError:
                    if not state.devices.exists(device.device_id):
                        await websocket.close(code=4401, reason="invalid_token")
                        break
                    if not await state.send_ping_if_needed(client):
                        break
                    continue
                if event == "clipboard_item":
                    message = {"type": event, "data": payload.model_dump(mode="json")}
                elif event == "clipboard_removed":
                    message = {"type": event, "data": payload}
                else:
                    message = {"type": event}
                async with client.send_lock:
                    await websocket.send_json(message)
                client.last_message_at = time.monotonic()
        except WebSocketDisconnect:
            pass
        finally:
            state.ws_clients.discard(client)

    # -- painel web estático --------------------------------------------------
    @app.get("/", include_in_schema=False)
    async def index() -> FileResponse:
        return FileResponse(WEB_DIR / "index.html", media_type="text/html")

    @app.get("/app.js", include_in_schema=False)
    async def app_js() -> FileResponse:
        return FileResponse(WEB_DIR / "app.js", media_type="application/javascript")

    @app.get("/style.css", include_in_schema=False)
    async def style_css() -> FileResponse:
        return FileResponse(WEB_DIR / "style.css", media_type="text/css")

    return app
