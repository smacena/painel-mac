"""Servidor FastAPI: REST + WebSocket (seções 6.6, 7 e 7.10).

Coleta adaptativa: 1 s enquanto algum cliente WebSocket pedir atualizações
em menos de 5 s; 5 s nos demais casos, inclusive sem clientes.
"""

from __future__ import annotations

import asyncio
import functools
import hashlib
import json
import logging
import time
from collections import deque
from collections.abc import AsyncIterator
from concurrent.futures import ThreadPoolExecutor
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
from .config import (
    Config,
    apply_env_overrides,
    config_path,
    home_dir,
    load_config,
    mdns_disabled,
    parse_json_bytes,
)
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
MAX_WS_CLIENTS_PER_DEVICE = 3
MAX_BODY_BYTES = 64 * 1024
BODY_READ_TIMEOUT_SECONDS = 10.0  # slowloris: corpo inteiro em até 10 s
CLIPBOARD_DENY_RECHECK_SECONDS = 30.0  # recheque do alwaysDeny sem thread
WS_SEND_TIMEOUT = 3.0
WS_LOCK_TIMEOUT = 5.0
WS_CLOSE_TIMEOUT = 2.0
WS_MAX_MESSAGES = 60  # mensagens do cliente por janela (flood)
WS_MESSAGE_WINDOW = 5.0
CLIPBOARD_QUEUE_MAXSIZE = 100
CLIPBOARD_QUEUE_MAX_DROPS = 100  # descartes seguidos = cliente lento demais
LOCAL_POLL_SECONDS = 1.0
CLEAR_REQUEST_MAX_AGE = 300.0
# CSP restritiva compatível com o painel web (scripts/estilos próprios,
# imagens de clipboard via blob:, WebSocket na mesma origem).
CONTENT_SECURITY_POLICY = (
    "default-src 'self'; script-src 'self'; style-src 'self'; "
    "img-src 'self' blob: data:; connect-src 'self' ws: wss:; "
    "object-src 'none'; base-uri 'none'; frame-ancestors 'none'; "
    "form-action 'self'"
)
SECURITY_HEADERS = {
    "Content-Security-Policy": CONTENT_SECURITY_POLICY,
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "X-Frame-Options": "DENY",
}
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


class BodyLimitAndSecurityHeaders:
    """Middleware ASGI: corpo máximo de 64 KB + headers de segurança.

    O corpo é contado durante a leitura (vale também para chunked, sem
    Content-Length); acima do limite responde 413 no formato de erro da
    API sem chamar a aplicação. A leitura inteira tem prazo
    (``body_timeout``): corpo parcial segurado (slowloris) recebe 408 e
    a conexão é fechada, em vez de segurar a requisição — e o shutdown
    gracioso — indefinidamente.
    """

    def __init__(
        self,
        app: Any,
        max_bytes: int = MAX_BODY_BYTES,
        body_timeout: float = BODY_READ_TIMEOUT_SECONDS,
    ) -> None:
        self.app = app
        self.max_bytes = max_bytes
        self.body_timeout = body_timeout

    async def _send_error(self, send: Any, status: int, code: str,
                          message: str) -> None:
        payload = json.dumps(
            {"error": {"code": code, "message": message}}
        ).encode("utf-8")
        headers = [
            (b"content-type", b"application/json"),
            (b"content-length", str(len(payload)).encode()),
            (b"cache-control", b"no-store"),
            (b"connection", b"close"),
        ] + [
            (name.lower().encode(), value.encode())
            for name, value in SECURITY_HEADERS.items()
        ]
        await send({"type": "http.response.start", "status": status,
                    "headers": headers})
        await send({"type": "http.response.body", "body": payload})

    async def __call__(self, scope: dict, receive: Any, send: Any) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        body = b""
        more = True
        deadline = asyncio.get_running_loop().time() + self.body_timeout
        while more:
            remaining = deadline - asyncio.get_running_loop().time()
            if remaining <= 0:
                await self._send_error(
                    send, 408, "request_timeout",
                    "Tempo esgotado ao receber o corpo da requisição.",
                )
                return
            try:
                message = await asyncio.wait_for(receive(), timeout=remaining)
            except TimeoutError:
                await self._send_error(
                    send, 408, "request_timeout",
                    "Tempo esgotado ao receber o corpo da requisição.",
                )
                return
            if message["type"] == "http.disconnect":
                return
            body += message.get("body", b"")
            if len(body) > self.max_bytes:
                await self._send_error(
                    send, 413, "payload_too_large",
                    "Corpo da requisição muito grande.",
                )
                return
            more = message.get("more_body", False)
        replayed = False

        async def replay_receive() -> dict:
            nonlocal replayed
            if not replayed:
                replayed = True
                return {"type": "http.request", "body": body, "more_body": False}
            return await receive()

        async def send_with_headers(message: dict) -> None:
            if message["type"] == "http.response.start":
                headers = list(message.get("headers", []))
                present = {name.lower() for name, _ in headers}
                for name, value in SECURITY_HEADERS.items():
                    if name.lower().encode() not in present:
                        headers.append((name.lower().encode(), value.encode()))
                if scope.get("path", "").startswith("/api/") and b"cache-control" not in present:
                    headers.append((b"cache-control", b"no-store"))
                message = {**message, "headers": headers}
            await send(message)

        await self.app(scope, replay_receive, send_with_headers)


def effective_interval(interval_ms_list: list[int], config: Config) -> float:
    """Coleta adaptativa (7.10): rápida só com cliente pedindo menos de 5 s."""
    if any(value < 5000 for value in interval_ms_list):
        return float(config.interval_seconds)
    return float(config.idle_interval_seconds)


class ClipboardEventQueue:
    """Fila de eventos com coalescência e descarte do mais velho.

    ``clipboard_cleared`` substitui tudo que estava pendente; ``removed``
    duplicado não entra duas vezes. Fila cheia descarta o evento velho
    (não o cliente) — quem decide derrubar cliente lento é o contador de
    descartes seguidos no ``AgentState``.
    """

    def __init__(self, maxsize: int = CLIPBOARD_QUEUE_MAXSIZE) -> None:
        self.maxsize = maxsize
        self.items: deque[tuple] = deque()
        self._event = asyncio.Event()

    def __len__(self) -> int:
        return len(self.items)

    def purge(self) -> None:
        self.items.clear()

    def put(self, item: tuple) -> bool:
        """Enfileira; devolve False se precisou descartar o mais velho."""
        event, payload = item[0], item[1]
        if event == "clipboard_cleared":
            self.items.clear()
        elif event == "clipboard_removed" and any(
            queued[0] == "clipboard_removed" and queued[1] == payload
            for queued in self.items
        ):
            return True  # já pendente: coalesce
        dropped = False
        while len(self.items) >= self.maxsize:
            # Prefere descartar removed/cleared velho a um item novo.
            victim = next(
                (q for q in self.items if q[0] != "clipboard_item"), self.items[0]
            )
            self.items.remove(victim)
            dropped = True
        self.items.append(item)
        self._event.set()
        return not dropped

    async def get(self) -> tuple:
        while not self.items:
            self._event.clear()
            await self._event.wait()
        item = self.items.popleft()
        if not self.items:
            self._event.clear()
        return item


@dataclass(eq=False)
class WsClient:
    websocket: WebSocket
    device_id: str
    kind: str  # stats | clipboard
    interval_ms: int = 1000
    last_sent_epoch: float = 0.0
    last_message_at: float = field(default_factory=time.monotonic)
    # Último stats enviado: separado do ping, senão ping a cada 20 s
    # adiava para sempre o stats de quem pede interval > 20 s.
    last_stats_at: float = 0.0
    send_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    queue: ClipboardEventQueue | None = None
    queue_drops: int = 0
    send_in_flight: bool = False


class AgentState:
    """Estado compartilhado do agente."""

    def __init__(
        self,
        config: Config,
        collector: CollectorProtocol,
        clipboard_reader: PasteboardReader | None = None,
        enable_mdns: bool | None = None,
        demo: bool = False,
    ) -> None:
        self.demo = demo
        if demo:
            # Demonstração nunca lê clipboard real nem usa TLS, nem após
            # reload de configuração.
            config.clipboard.enabled = False
            config.clipboard.images.enabled = False
            config.tls.enabled = False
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
        self._poll_task: asyncio.Task | None = None
        # Acorda a coleta fora do sono (cliente WS novo / reload): sem
        # isto, cliente novo esperava o idle inteiro (até 300 s).
        self._collect_wake: asyncio.Event | None = None
        self._next_deny_recheck = 0.0
        self._background_tasks: set[asyncio.Task] = set()
        self._config_hash: str | None = self._file_hash(config_path())
        self._bad_config_hash: str | None = None
        self._clear_request_warned: float | None = None
        self._loop: asyncio.AbstractEventLoop | None = None
        # Executores dedicados: coleta nunca fica atrás de /processes nem
        # de flock de pareamento/autenticação (que pode esperar outro
        # processo) — e nada disso bloqueia o event loop (health).
        self._sample_executor = ThreadPoolExecutor(
            max_workers=1, thread_name_prefix="painelmac-sample"
        )
        self._processes_executor = ThreadPoolExecutor(
            max_workers=2, thread_name_prefix="painelmac-processes"
        )
        self._io_executor = ThreadPoolExecutor(
            max_workers=4, thread_name_prefix="painelmac-io"
        )
        self.clipboard_store.add_listener(self._on_clipboard_event)

    @staticmethod
    def _file_hash(path: Path) -> str | None:
        try:
            with path.open("rb") as handle:
                return hashlib.sha256(handle.read(1024 * 1024 + 1)).hexdigest()
        except OSError:
            return None

    async def _run_io(self, func: Any, *args: Any) -> Any:
        loop = asyncio.get_running_loop()
        return await loop.run_in_executor(
            self._io_executor, functools.partial(func, *args)
        )

    def _spawn(self, coro: Any) -> asyncio.Task:
        """Task fire-and-forget rastreada (sem vazar nem sumir no GC)."""
        task = asyncio.create_task(coro)
        self._background_tasks.add(task)
        task.add_done_callback(self._background_tasks.discard)
        return task

    # -- amostra ---------------------------------------------------------
    def ensure_sample(self) -> StatsResponse:
        if self.latest is None:
            self.record_sample(self.collector.sample())
        assert self.latest is not None
        return self.latest

    async def ensure_sample_async(self) -> StatsResponse:
        """Como ``ensure_sample``, mas coleta fora do event loop se preciso."""
        if self.latest is None:
            loop = asyncio.get_running_loop()
            sample = await loop.run_in_executor(
                self._sample_executor, self.collector.sample
            )
            if self.latest is None:
                self.record_sample(sample)
        assert self.latest is not None
        return self.latest

    def record_sample(self, sample: StatsResponse) -> None:
        self.latest = sample
        self.latest_epoch = time.time()
        self.history.add(sample, epoch=self.latest_epoch)

    # -- área de transferência ------------------------------------------
    def clipboard_feature(self) -> str:
        if self.demo or not self.config.clipboard.enabled:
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
        if self.demo or not self.config.clipboard.enabled:
            return
        if self.clipboard_monitor is not None:
            if self.clipboard_monitor.thread_alive:
                return  # antigo ainda vivo (zumbi invalidado): não duplica
            if not self.clipboard_monitor.is_stopped:
                # Sem thread e sem stop: nasceu em alwaysDeny. Recheca a
                # permissão — se o usuário liberou no macOS, religa o
                # mesmo monitor (start reseta o changeCount: cópias do
                # período negado não são capturadas retroativamente).
                if self.clipboard_monitor.access_behavior() == "alwaysDeny":
                    return
                self.clipboard_monitor.update_config(self.config.clipboard)
                self.clipboard_monitor.start()
                self.clipboard_unavailable = self.clipboard_monitor.unavailable
                return
            self.clipboard_monitor = None  # parou de verdade: pode recriar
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
        self.clipboard_unavailable = monitor.unavailable

    def stop_clipboard_monitor(self) -> None:
        if self.clipboard_monitor is not None and self.clipboard_monitor.stop():
            self.clipboard_monitor = None
            # Zumbi: mantém a referência para não criar outro enquanto vive;
            # a geração invalidada impede gravação após o stop.

    def _on_clipboard_event(
        self, event: str, payload: Any, seq: int = 0, generation: int = 0
    ) -> None:
        if self._loop is None:
            return
        for client in list(self.ws_clients):
            if client.kind == "clipboard" and client.queue is not None:
                self._loop.call_soon_threadsafe(
                    self._enqueue_clipboard_event,
                    client,
                    (event, payload, seq, generation),
                )

    def _enqueue_clipboard_event(self, client: WsClient, item: tuple) -> None:
        if client.queue is None or client not in self.ws_clients:
            return
        if client.queue.put(item):
            client.queue_drops = 0
            return
        # Fila cheia descarta o evento velho, não o cliente bom; só quem
        # acumula descartes seguidos (lento de verdade) é derrubado.
        client.queue_drops += 1
        if client.queue_drops >= CLIPBOARD_QUEUE_MAX_DROPS:
            logger.info("Cliente WebSocket de clipboard descartado por lentidão.")
            self.ws_clients.discard(client)
            self._purge_queue(client)
            self._spawn(self._close_client(client, code=1013))

    @staticmethod
    def _purge_queue(client: WsClient) -> None:
        purge = getattr(client.queue, "purge", None)
        if callable(purge):
            purge()

    async def _close_client(self, client: WsClient, code: int, reason: str = "") -> None:
        self.ws_clients.discard(client)
        self._purge_queue(client)  # nada enfileirado é entregue após fechar
        with suppress(Exception):
            await asyncio.wait_for(
                client.websocket.close(code=code, reason=reason),
                timeout=WS_CLOSE_TIMEOUT,
            )

    async def _close_clients(self, clients: list[WsClient], code: int,
                             reason: str = "") -> None:
        if clients:
            await asyncio.gather(
                *(self._close_client(c, code, reason) for c in clients),
                return_exceptions=True,
            )

    # -- ciclo de vida ----------------------------------------------------
    def _wake_collector(self) -> None:
        """Acorda o loop de coleta já (cliente novo, reload de config)."""
        if self._collect_wake is not None:
            self._collect_wake.set()

    async def start(self) -> None:
        self._loop = asyncio.get_running_loop()
        self._collect_wake = asyncio.Event()
        loop = self._loop
        sample = await loop.run_in_executor(self._sample_executor, self.collector.sample)
        self.record_sample(sample)
        await self._run_io(self.start_clipboard_monitor)
        if self.enable_mdns and not self.demo:
            self.discovery = Discovery(self.config.machine_name, self.config.port)
            await self._run_io(self.discovery.start)
        self._collect_task = asyncio.create_task(self._collect_loop())
        self._poll_task = asyncio.create_task(self._local_poll_loop())

    async def stop(self) -> None:
        for task in (self._collect_task, self._poll_task):
            if task is not None:
                task.cancel()
                with suppress(asyncio.CancelledError, TimeoutError):
                    await asyncio.wait_for(task, timeout=5)
        self._collect_task = None
        self._poll_task = None
        for task in list(self._background_tasks):
            task.cancel()
        await self._close_clients(list(self.ws_clients), code=1001)
        self.ws_clients.clear()
        await self._run_io(self.stop_clipboard_monitor)
        if self.discovery is not None:
            discovery, self.discovery = self.discovery, None
            await self._run_io(discovery.stop)
        for executor in (
            self._sample_executor, self._processes_executor, self._io_executor
        ):
            executor.shutdown(wait=False)

    async def _collect_loop(self) -> None:
        loop = asyncio.get_running_loop()
        if self._collect_wake is None:
            self._collect_wake = asyncio.Event()
        wake = self._collect_wake
        while True:
            # Limpa ANTES de ler os intervalos: quem conectar depois da
            # leitura acorda o wait; quem conectou antes já entra no
            # cálculo do intervalo. Sem corrida de wake perdido.
            wake.clear()
            intervals = [c.interval_ms for c in self.ws_clients if c.kind == "stats"]
            with suppress(TimeoutError):
                await asyncio.wait_for(
                    wake.wait(),
                    timeout=effective_interval(intervals, self.config),
                )
            try:
                sample = await loop.run_in_executor(
                    self._sample_executor, self.collector.sample
                )
                self.record_sample(sample)
                self._broadcast_stats()  # fire-and-forget por cliente
                self._close_revoked_clients()
            except asyncio.CancelledError:
                raise
            except Exception:
                logger.exception("Falha na coleta de métricas.")

    async def _local_poll_loop(self) -> None:
        """Poll local de 1 s, separado da coleta (idle pode ser 300 s)."""
        while True:
            await asyncio.sleep(LOCAL_POLL_SECONDS)
            try:
                await self._poll_local_commands()
            except asyncio.CancelledError:
                raise
            except Exception:
                logger.exception("Falha ao aplicar comandos/configuração locais.")

    async def apply_config(self, new_config: Config) -> None:
        """Aplica configuração recarregada sem reiniciar o agente.

        Aplica clipboard (store+monitor, limites com trim imediato),
        intervalos, temperatura, ``machine_name`` (com re-anúncio mDNS) e
        ``history_seconds`` (resize). ``port`` e ``tls.enabled`` NÃO são
        aplicáveis sem reiniciar: registra em log e mantém os vigentes,
        sem fingir que aplicou. Em demo, clipboard/TLS ficam desligados.
        """
        if self.demo:
            new_config.clipboard.enabled = False
            new_config.clipboard.images.enabled = False
            new_config.tls.enabled = False
        if new_config.port != self.config.port:
            logger.warning(
                "config.json: porta %d só vale ao reiniciar o agente "
                "(vigente: %d); ignorando no reload.",
                new_config.port, self.config.port,
            )
        if new_config.tls.enabled != self.config.tls.enabled:
            logger.warning(
                "config.json: tls.enabled só vale ao reiniciar o agente; "
                "ignorando no reload."
            )
        was_enabled = self.config.clipboard.enabled
        was_images = self.config.clipboard.images.enabled
        name_changed = new_config.machine_name != self.config.machine_name
        self.config.machine_name = new_config.machine_name
        self.config.clipboard = new_config.clipboard
        self.config.enable_temperature = new_config.enable_temperature
        self.config.interval_seconds = new_config.interval_seconds
        self.config.idle_interval_seconds = new_config.idle_interval_seconds
        if new_config.history_seconds != self.config.history_seconds:
            self.config.history_seconds = new_config.history_seconds
            self.history.resize(new_config.history_seconds)
        if hasattr(self.collector, "enable_temperature"):
            self.collector.enable_temperature = new_config.enable_temperature  # type: ignore[attr-defined]
        self.clipboard_store.config = self.config.clipboard
        if self.clipboard_monitor is not None:
            self.clipboard_monitor.update_config(self.config.clipboard)
        self.clipboard_store.trim()
        if was_enabled and not new_config.clipboard.enabled:
            await self._run_io(self.stop_clipboard_monitor)
            self.clipboard_store.clear()
            await self._close_clients(
                [c for c in list(self.ws_clients) if c.kind == "clipboard"],
                code=4409, reason="clipboard_disabled",
            )
        elif new_config.clipboard.enabled and (
            self.clipboard_monitor is None or self.clipboard_monitor.is_stopped
        ):
            self.clipboard_unavailable = False
            await self._run_io(self.start_clipboard_monitor)
        if was_images and not new_config.clipboard.images.enabled:
            self.clipboard_store.delete_images()
        if name_changed and self.discovery is not None:
            old, self.discovery = self.discovery, Discovery(
                self.config.machine_name, self.config.port
            )
            await self._run_io(old.stop)
            await self._run_io(self.discovery.start)
        # Intervalos novos valem já, sem esperar o sono vigente acabar.
        self._wake_collector()

    async def _poll_local_commands(self) -> None:
        """Comandos locais da CLI: limpar clipboard e recarregar configuração.

        ``painelmac clipboard clear`` grava um arquivo de pedido (sem token,
        só quem tem acesso local à pasta 0700 consegue); ligar/desligar o
        histórico pela CLI é aplicado aqui sem reiniciar o serviço. A
        detecção é por hash do conteúdo; JSON parcial/inválido não consome
        a mudança (a próxima escrita válida é aplicada).
        """
        self._poll_clear_request()
        # Monitor zumbi que finalmente morreu: religa sem esperar reload.
        if (
            not self.demo
            and self.config.clipboard.enabled
            and self.clipboard_monitor is not None
            and self.clipboard_monitor.is_stopped
            and not self.clipboard_monitor.thread_alive
        ):
            await self._run_io(self.start_clipboard_monitor)
        # Monitor sem thread por alwaysDeny: recheca a permissão de
        # tempos em tempos — liberar no macOS religa sem reiniciar.
        if (
            not self.demo
            and self.config.clipboard.enabled
            and self.clipboard_monitor is not None
            and self.clipboard_monitor.unavailable
            and not self.clipboard_monitor.thread_alive
            and not self.clipboard_monitor.is_stopped
            and time.monotonic() >= self._next_deny_recheck
        ):
            self._next_deny_recheck = (
                time.monotonic() + CLIPBOARD_DENY_RECHECK_SECONDS
            )
            await self._run_io(self.start_clipboard_monitor)
        path = config_path()
        try:
            with path.open("rb") as handle:
                raw = handle.read(1024 * 1024 + 1)
        except OSError:
            return
        digest = hashlib.sha256(raw).hexdigest()
        if digest == self._config_hash:
            return
        fresh = parse_json_bytes(raw, None)
        if not isinstance(fresh, dict):
            if digest != self._bad_config_hash:
                self._bad_config_hash = digest
                logger.warning(
                    "config.json inválido/parcial no reload; mantendo o vigente."
                )
            return
        self._config_hash = digest
        self._bad_config_hash = None
        await self.apply_config(apply_env_overrides(Config.from_dict(fresh)))

    def _poll_clear_request(self) -> None:
        request_file = home_dir() / CLEAR_REQUEST_FILE
        try:
            stat = request_file.stat()
        except OSError:
            return
        if request_file.is_dir():
            if self._clear_request_warned != stat.st_mtime:
                self._clear_request_warned = stat.st_mtime
                logger.warning(
                    "%s é um diretório; ignorando pedido de limpeza.",
                    CLEAR_REQUEST_FILE,
                )
            return
        with suppress(OSError):
            request_file.unlink(missing_ok=True)
        if time.time() - stat.st_mtime > CLEAR_REQUEST_MAX_AGE:
            logger.info("Pedido de limpeza antigo expirado; ignorando.")
            return
        self.clipboard_store.clear()
        logger.info("Histórico da área de transferência apagado por comando local.")

    def _close_revoked_clients(self) -> None:
        """Fecha revogados sem aguardar o close no caminho da coleta."""
        for client in list(self.ws_clients):
            if not self.devices.exists(client.device_id):
                self.ws_clients.discard(client)
                self._purge_queue(client)
                self._spawn(
                    self._close_client(client, code=4401, reason="invalid_token")
                )

    def _broadcast_stats(self) -> None:
        """Fire-and-forget por cliente: lento não atrasa coleta nem os outros."""
        now = time.monotonic()
        for client in list(self.ws_clients):
            if (
                client.kind == "stats"
                and not client.send_in_flight
                and (now - client.last_stats_at) * 1000 >= client.interval_ms
            ):
                client.send_in_flight = True
                self._spawn(self._send_stats_tracked(client))

    async def _send_stats_tracked(self, client: WsClient) -> None:
        try:
            await self._send_stats(client)
        finally:
            client.send_in_flight = False

    async def _send_json(self, client: WsClient, message: dict) -> bool:
        """Envio com timeout só do envio; espera da trava não descarta bom.

        Se a trava de envio estiver ocupada além do limite, a mensagem é
        pulada e o cliente mantido (quem segura a trava tem o próprio
        timeout e será fechado se estiver travado).
        """
        try:
            await asyncio.wait_for(client.send_lock.acquire(), timeout=WS_LOCK_TIMEOUT)
        except TimeoutError:
            logger.info("Envio WebSocket pulado: trava de envio ocupada.")
            return True
        try:
            await asyncio.wait_for(
                client.websocket.send_json(message), timeout=WS_SEND_TIMEOUT
            )
        except Exception:
            client.send_lock.release()
            await self._close_client(client, code=1011)
            return False
        client.send_lock.release()
        client.last_message_at = time.monotonic()
        return True

    async def _send_stats(self, client: WsClient) -> bool:
        sample = await self.ensure_sample_async()
        entries = self.history.points_since(client.last_sent_epoch)
        seconds = max(0.0, self.latest_epoch - client.last_sent_epoch)
        aggregate = compute_aggregate(entries, seconds) if client.last_sent_epoch else None
        payload = sample.model_copy(update={"aggregate": aggregate})
        message = {"type": "stats", "data": payload.model_dump(mode="json")}
        before = client.last_message_at
        if not await self._send_json(client, message):
            return False
        if client.last_message_at == before:
            return True  # pulado por trava ocupada: tenta no próximo ciclo
        client.last_sent_epoch = self.latest_epoch
        client.last_stats_at = time.monotonic()
        return True

    async def send_ping_if_needed(self, client: WsClient) -> bool:
        if time.monotonic() - client.last_message_at < 20:
            return True
        return await self._send_json(client, {"type": "ping"})

    async def drain_client_messages(self, websocket: WebSocket) -> str:
        """Drena mensagens do cliente com rate-limit; devolve o motivo do fim.

        Frame binário é ignorado (conta no limite), desconexão encerra sem
        traceback e flood fecha com 1008. Revogação é checada por tempo no
        loop principal, não por mensagem recebida.
        """
        timestamps: deque[float] = deque()
        try:
            while True:
                message = await websocket.receive()
                if message["type"] == "websocket.disconnect":
                    return "disconnect"
                now = time.monotonic()
                timestamps.append(now)
                while timestamps and timestamps[0] < now - WS_MESSAGE_WINDOW:
                    timestamps.popleft()
                if len(timestamps) > WS_MAX_MESSAGES:
                    logger.info("Cliente WebSocket fechado por flood de mensagens.")
                    with suppress(Exception):
                        await asyncio.wait_for(
                            websocket.close(code=1008, reason="message_flood"),
                            timeout=WS_CLOSE_TIMEOUT,
                        )
                    return "flood"
        except Exception:
            return "disconnect"

def create_app(
    config: Config | None = None,
    collector: CollectorProtocol | None = None,
    clipboard_reader: PasteboardReader | None = None,
    enable_mdns: bool | None = None,
    demo: bool = False,
) -> FastAPI:
    cfg = config if config is not None else load_config()
    if collector is None:
        collector = Collector(enable_temperature=cfg.enable_temperature)
    state = AgentState(cfg, collector, clipboard_reader, enable_mdns, demo=demo)

    @asynccontextmanager
    async def lifespan(_app: FastAPI) -> AsyncIterator[None]:
        await state.start()
        try:
            yield
        finally:
            await state.stop()

    # Sem /docs, /redoc nem /openapi.json: o contrato vive em docs/API.md
    # e nada da API precisa ficar enumerável na rede local.
    app = FastAPI(
        title="Painel Mac", version=__version__, lifespan=lifespan,
        docs_url=None, redoc_url=None, openapi_url=None,
    )
    app.state.painelmac = state
    app.add_middleware(BodyLimitAndSecurityHeaders)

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
                 413: "payload_too_large", 422: "validation_error",
                 429: "rate_limited"}
        code = codes.get(exc.status_code, "internal_error")
        message = "Recurso não encontrado." if exc.status_code == 404 else "Erro na requisição."
        return error_response(exc.status_code, code, message)

    @app.exception_handler(Exception)
    async def internal_error_handler(_request: Request, exc: Exception) -> JSONResponse:
        logger.exception("Erro interno: %s", type(exc).__name__)
        return error_response(500, "internal_error", "Erro interno do agente.")

    def client_ip(request: Request) -> str:
        return request.client.host if request.client else "desconhecido"

    async def require_device(request: Request) -> Device:
        """Autentica fora do event loop: authenticate pode esperar flock
        de outro processo (last_seen) e isso não pode travar o health."""
        ip = client_ip(request)
        if state.rate_limiter.is_blocked(ip):
            raise ApiError(429, "rate_limited", "Muitas tentativas. Aguarde alguns minutos.")
        header = request.headers.get("authorization", "")
        token = header[7:].strip() if header.lower().startswith("bearer ") else ""
        device = await state._run_io(state.devices.authenticate, token) if token else None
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

        def pair_sync() -> tuple[Device, str]:
            # flock + leitura/escrita fora do event loop. Limite checado
            # ANTES de consumir o código (sob a mesma trava da adição):
            # código válido não se perde por casa cheia — mas a tentativa
            # conta no rate limit.
            with state.devices.mutation_lock():
                if state.devices.is_full():
                    state.rate_limiter.record_failure(ip)
                    raise ApiError(
                        409, "device_limit",
                        "Limite de 10 dispositivos pareados. Revogue algum com "
                        "'painelmac devices revoke <id>' e tente de novo.",
                    )
                if not state.pairing.verify_and_consume(payload.code):
                    state.rate_limiter.record_failure(ip)
                    raise ApiError(
                        401, "invalid_code",
                        "Código inválido, expirado ou já usado.",
                    )
                try:
                    return state.devices.add_device(name)
                except DeviceLimitError as exc:
                    raise ApiError(409, "device_limit", str(exc)) from exc

        try:
            device, token = await state._run_io(pair_sync)
        except (TimeoutError, OSError) as exc:
            raise ApiError(
                503, "busy", "Agente ocupado; tente novamente em instantes."
            ) from exc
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
        await require_device(request)
        static = await state._run_io(state.collector.static_info)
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
        await require_device(request)
        sample = await state.ensure_sample_async()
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
        await require_device(request)
        await state.ensure_sample_async()
        interval, points = state.history.slice(seconds, max_points)
        return HistoryResponse(interval_seconds=interval, points=points)

    @app.get("/api/v1/processes", response_model=ProcessesResponse)
    async def processes(
        request: Request,
        sort: str = Query(default="cpu", pattern="^(cpu|memory)$"),
        limit: int = Query(default=15, ge=1, le=50),
    ) -> ProcessesResponse:
        await require_device(request)
        loop = asyncio.get_running_loop()
        processes_list = await loop.run_in_executor(
            state._processes_executor,
            functools.partial(state.collector.processes, sort=sort, limit=limit),
        )
        return ProcessesResponse(
            timestamp=iso_utc(time.time()),
            processes=processes_list,
        )

    @app.get("/api/v1/devices", response_model=list[DeviceInfo])
    async def list_devices(request: Request) -> list[DeviceInfo]:
        current = await require_device(request)
        devices = await state._run_io(state.devices.list_devices)
        return [
            DeviceInfo(
                device_id=device.device_id,
                name=device.name,
                created_at=iso_utc_seconds(device.created_at),
                last_seen=iso_utc_seconds(device.last_seen) if device.last_seen else None,
                is_current=device.device_id == current.device_id,
            )
            for device in devices
        ]

    @app.delete("/api/v1/devices/{device_id}", status_code=204)
    async def delete_device(device_id: str, request: Request) -> Response:
        await require_device(request)
        try:
            revoked = await state._run_io(state.devices.revoke, device_id)
        except (TimeoutError, OSError) as exc:
            raise ApiError(
                503, "busy", "Agente ocupado; tente novamente em instantes."
            ) from exc
        if not revoked:
            raise ApiError(404, "not_found", "Dispositivo não encontrado.")
        # Purga filas e fecha sem aguardar o close na resposta.
        for client in list(state.ws_clients):
            if client.device_id == device_id:
                state.ws_clients.discard(client)
                state._purge_queue(client)
                state._spawn(
                    state._close_client(client, code=4401, reason="invalid_token")
                )
        return Response(status_code=204)

    # -- área de transferência ---------------------------------------------
    @app.get("/api/v1/clipboard", response_model=ClipboardListResponse)
    async def clipboard_list(
        request: Request,
        limit: int = Query(default=50, ge=1, le=200),
        since_id: int = Query(default=0, ge=0),
    ) -> ClipboardListResponse:
        await require_device(request)
        require_clipboard()
        state.clipboard_store.expire()
        return ClipboardListResponse(
            enabled=True, items=state.clipboard_store.list_items(limit, since_id)
        )

    @app.get("/api/v1/clipboard/{item_id}", response_model=ClipboardItemFull)
    async def clipboard_item(item_id: int, request: Request) -> ClipboardItemFull:
        await require_device(request)
        require_clipboard()
        state.clipboard_store.expire()
        item = state.clipboard_store.get(item_id)
        if item is None:
            raise ApiError(404, "not_found", "Item não encontrado.")
        return item.to_full_item()

    @app.get("/api/v1/clipboard/{item_id}/thumbnail")
    async def clipboard_thumbnail(item_id: int, request: Request) -> Response:
        await require_device(request)
        require_clipboard()
        if state.clipboard_images_feature() != "on":
            raise ApiError(409, "images_disabled", "Imagens da área de transferência desativadas.")
        state.clipboard_store.expire()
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
        await require_device(request)
        require_clipboard()
        if state.clipboard_images_feature() != "on":
            raise ApiError(409, "images_disabled", "Imagens da área de transferência desativadas.")
        state.clipboard_store.expire()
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
        await require_device(request)
        require_clipboard()
        state.clipboard_store.expire()
        if not state.clipboard_store.delete(item_id):
            raise ApiError(404, "not_found", "Item não encontrado.")
        return Response(status_code=204)

    @app.delete("/api/v1/clipboard", status_code=204)
    async def clipboard_clear(request: Request) -> Response:
        await require_device(request)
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
        device = await state._run_io(state.devices.authenticate, token) if token else None
        if device is None:
            state.rate_limiter.record_failure(ip)
            await websocket.close(code=4401, reason="invalid_token")
            return None
        state.rate_limiter.record_success(ip)
        return device

    def ws_limit_reached(device_id: str) -> bool:
        if len(state.ws_clients) >= MAX_WS_CLIENTS:
            return True
        per_device = sum(1 for c in state.ws_clients if c.device_id == device_id)
        return per_device >= MAX_WS_CLIENTS_PER_DEVICE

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
        if ws_limit_reached(device.device_id):
            await websocket.close(code=1013, reason="too_many_connections")
            return
        if state._loop is None:
            state._loop = asyncio.get_running_loop()
        client = WsClient(
            websocket=websocket, device_id=device.device_id,
            kind="stats", interval_ms=interval_ms,
        )
        client.send_in_flight = True  # broadcast não duplica o envio inicial
        state.ws_clients.add(client)
        state._wake_collector()  # amostra fresca já, sem esperar o idle
        drain = asyncio.create_task(state.drain_client_messages(websocket))
        try:
            try:
                await state._send_stats(client)
            finally:
                client.send_in_flight = False
            while websocket.client_state == WebSocketState.CONNECTED:
                done, _pending = await asyncio.wait({drain}, timeout=1.0)
                if done:
                    break
                # Revogação por tempo (1 s), não por mensagem recebida.
                if not state.devices.exists(device.device_id):
                    await websocket.close(code=4401, reason="invalid_token")
                    break
                if not await state.send_ping_if_needed(client):
                    break
        except WebSocketDisconnect:
            pass
        finally:
            drain.cancel()
            with suppress(asyncio.CancelledError):
                await drain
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
        if ws_limit_reached(device.device_id):
            await websocket.close(code=1013, reason="too_many_connections")
            return
        if state._loop is None:
            state._loop = asyncio.get_running_loop()
        queue = ClipboardEventQueue(maxsize=CLIPBOARD_QUEUE_MAXSIZE)
        client = WsClient(
            websocket=websocket, device_id=device.device_id,
            kind="clipboard", queue=queue,
        )
        state.ws_clients.add(client)
        drain = asyncio.create_task(state.drain_client_messages(websocket))
        try:
            # Ping inicial: sinaliza que o cliente já está registrado para
            # eventos (o cliente pode ignorar pings, seção 7.9).
            if not await state._send_json(client, {"type": "ping"}):
                return
            while websocket.client_state == WebSocketState.CONNECTED:
                if drain.done():
                    break
                if state.clipboard_feature() != "on":
                    await websocket.close(code=4409, reason="clipboard_disabled")
                    break
                try:
                    event, payload, _seq, generation = await asyncio.wait_for(
                        queue.get(), timeout=1.0
                    )
                except TimeoutError:
                    if not state.devices.exists(device.device_id):
                        await websocket.close(code=4401, reason="invalid_token")
                        break
                    if not await state.send_ping_if_needed(client):
                        break
                    continue
                # Antes de CADA envio: revogação, recurso e geração. Evento
                # de antes de um clear (geração velha) é descartado, não
                # entregue; o próprio cleared tem a geração nova.
                if not state.devices.exists(device.device_id):
                    queue.purge()
                    await websocket.close(code=4401, reason="invalid_token")
                    break
                if state.clipboard_feature() != "on":
                    queue.purge()
                    await websocket.close(code=4409, reason="clipboard_disabled")
                    break
                if generation != state.clipboard_store.generation:
                    continue
                if event == "clipboard_item":
                    message = {"type": event, "data": payload.model_dump(mode="json")}
                elif event == "clipboard_removed":
                    message = {"type": event, "data": payload}
                else:
                    message = {"type": event}
                if not await state._send_json(client, message):
                    break
        except WebSocketDisconnect:
            pass
        finally:
            drain.cancel()
            with suppress(asyncio.CancelledError):
                await drain
            state.ws_clients.discard(client)

    # -- painel web estático --------------------------------------------------
    # no-cache: o navegador revalida (ETag/Last-Modified do FileResponse)
    # em vez de servir app.js/style.css velhos após atualizar o agente.
    @app.get("/", include_in_schema=False)
    async def index() -> FileResponse:
        return FileResponse(
            WEB_DIR / "index.html", media_type="text/html",
            headers={"Cache-Control": "no-cache"},
        )

    @app.get("/app.js", include_in_schema=False)
    async def app_js() -> FileResponse:
        return FileResponse(
            WEB_DIR / "app.js", media_type="application/javascript",
            headers={"Cache-Control": "no-cache"},
        )

    @app.get("/style.css", include_in_schema=False)
    async def style_css() -> FileResponse:
        return FileResponse(
            WEB_DIR / "style.css", media_type="text/css",
            headers={"Cache-Control": "no-cache"},
        )

    return app
