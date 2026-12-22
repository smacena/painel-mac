"""Servidor FastAPI: REST + WebSocket (seções 6.6, 7 e 7.10).

Pacote dividido por responsabilidade (auditoria A14), mantendo a
superfície pública antiga: ``from painelmac.server import create_app``
(``AgentState``, ``WsClient`` etc.) continua funcionando.

- ``app``: montagem (middlewares, erros, painel web estático)
- ``auth``: autenticação de dispositivos + limite de tentativas
- ``middleware``: Host (A9), limite de corpo e headers de segurança
- ``state``: estado compartilhado, coleta adaptativa, filas de clipboard
- ``routes_metrics`` / ``routes_clipboard`` / ``routes_pairing``: rotas
- ``websocket``: WebSockets de stats e clipboard
"""

from .app import WEB_DIR, create_app
from .auth import DeviceAuth
from .middleware import (
    BODY_READ_TIMEOUT_SECONDS,
    CONTENT_SECURITY_POLICY,
    MAX_BODY_BYTES,
    SECURITY_HEADERS,
    ApiError,
    BodyLimitAndSecurityHeaders,
    HostValidationMiddleware,
    error_response,
    host_allowed,
)
from .state import (
    CLEAR_REQUEST_FILE,
    CLIPBOARD_QUEUE_MAX_DROPS,
    CLIPBOARD_QUEUE_MAXSIZE,
    MAX_WS_CLIENTS,
    MAX_WS_CLIENTS_PER_DEVICE,
    WS_CLOSE_TIMEOUT,
    WS_LOCK_TIMEOUT,
    WS_MAX_MESSAGES,
    WS_MESSAGE_WINDOW,
    WS_SEND_TIMEOUT,
    AgentState,
    ClipboardEventQueue,
    WsClient,
    effective_interval,
)

__all__ = [
    "BODY_READ_TIMEOUT_SECONDS",
    "CLEAR_REQUEST_FILE",
    "CLIPBOARD_QUEUE_MAX_DROPS",
    "CLIPBOARD_QUEUE_MAXSIZE",
    "CONTENT_SECURITY_POLICY",
    "MAX_BODY_BYTES",
    "MAX_WS_CLIENTS",
    "MAX_WS_CLIENTS_PER_DEVICE",
    "SECURITY_HEADERS",
    "WEB_DIR",
    "WS_CLOSE_TIMEOUT",
    "WS_LOCK_TIMEOUT",
    "WS_MAX_MESSAGES",
    "WS_MESSAGE_WINDOW",
    "WS_SEND_TIMEOUT",
    "AgentState",
    "ApiError",
    "BodyLimitAndSecurityHeaders",
    "ClipboardEventQueue",
    "DeviceAuth",
    "HostValidationMiddleware",
    "WsClient",
    "create_app",
    "effective_interval",
    "error_response",
    "host_allowed",
]
