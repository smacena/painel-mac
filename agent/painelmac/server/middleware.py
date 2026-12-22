"""Middlewares ASGI e formato de erro da API (A9: validação de Host)."""

from __future__ import annotations

import asyncio
import ipaddress
import json
import logging
import re
from collections.abc import Awaitable, Callable, MutableMapping
from typing import Any

from fastapi.responses import JSONResponse

logger = logging.getLogger("painelmac.server")

# Tipos ASGI dos middlewares próprios (sem depender de stubs do Starlette).
Scope = MutableMapping[str, Any]
Message = MutableMapping[str, Any]
Receive = Callable[[], Awaitable[Message]]
Send = Callable[[Message], Awaitable[None]]
ASGIApp = Callable[[Scope, Receive, Send], Awaitable[None]]

MAX_BODY_BYTES = 64 * 1024
BODY_READ_TIMEOUT_SECONDS = 10.0  # slowloris: corpo inteiro em até 10 s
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



def _host_without_port(raw: str) -> str | None:
    """Host sem porta (a porta é ignorada); ``None`` se malformado."""
    value = raw.strip()
    if not value or any(ch.isspace() for ch in value) or "@" in value:
        return None
    if value.startswith("["):  # IPv6 literal: [::1] ou [::1]:8765
        closing = value.find("]")
        if closing < 0:
            return None
        rest = value[closing + 1:]
        if rest and not (rest.startswith(":") and rest[1:].isdigit()):
            return None
        return value[1:closing]
    if value.count(":") == 1:
        host, _, port = value.partition(":")
        if not port.isdigit():
            return None
        value = host
    elif ":" in value:
        return None  # IPv6 sem colchetes não é Host válido
    return value.rstrip(".").lower() or None


def _machine_host_variants(machine_name: str) -> set[str]:
    """Formas do nome configurado que podem vir no Host.

    O nome exibido pode ter espaços/maiúsculas (``Meu Mac``); na rede ele
    vira label DNS (``meu-mac``, ``meu-mac.local`` — este último já cai
    no ``*.local``). Vale o nome exato, a forma sanitizada e o primeiro
    label sanitizado.
    """
    raw = machine_name.strip().rstrip(".").lower()
    if not raw:
        return set()
    sanitized = re.sub(r"[^a-z0-9.-]+", "-", raw)
    sanitized = re.sub(r"-{2,}", "-", sanitized).strip("-.")
    variants = {raw, sanitized}
    first_label = sanitized.split(".")[0].strip("-")
    if first_label:
        variants.add(first_label)
    return {variant for variant in variants if variant}


def host_allowed(raw_host: str | None, machine_name: str) -> bool:
    """Anti DNS-rebinding (A9): só nomes esperados na rede local.

    Aceita IP literal (v4/v6), ``localhost`` (e subdomínios dele),
    ``*.local`` (mDNS), ``*.ts.net`` (Tailscale) e o nome da máquina
    configurado. Qualquer outro Host — inclusive ausente — é recusado.
    """
    if raw_host is None:
        return False
    host = _host_without_port(raw_host)
    if host is None:
        return False
    try:
        ipaddress.ip_address(host)
        return True
    except ValueError:
        pass
    if not re.fullmatch(r"[a-z0-9]([a-z0-9.-]*[a-z0-9])?", host) or ".." in host:
        return False
    if host == "localhost" or host.endswith(".localhost"):
        return True
    if host.endswith(".local") and len(host) > len(".local"):
        return True
    if host.endswith(".ts.net") and len(host) > len(".ts.net"):
        return True
    return host in _machine_host_variants(machine_name)


class HostValidationMiddleware:
    """Middleware ASGI de Host (A9), o mais externo: roda antes do corpo.

    Host estranho recebe 400 no formato de erro padrão da API (vale
    também para ``/api/v1/health``); WebSocket com Host estranho fecha
    com 4400 antes do accept. Não há exceção para ``testserver``: os
    testes usam ``base_url`` com IP, como um cliente real da rede.
    """

    def __init__(
        self, app: ASGIApp, machine_name: Callable[[], str] = lambda: ""
    ) -> None:
        self.app = app
        self.machine_name = machine_name

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] not in ("http", "websocket"):
            await self.app(scope, receive, send)
            return
        raw_host = None
        for name, value in scope.get("headers", []):
            if name.lower() == b"host":
                raw_host = value.decode("latin-1")
                break
        if host_allowed(raw_host, self.machine_name()):
            await self.app(scope, receive, send)
            return
        if scope["type"] == "websocket":
            await send({"type": "websocket.close", "code": 4400,
                        "reason": "invalid_host"})
            return
        payload = json.dumps(
            {"error": {"code": "invalid_host", "message": "Host não permitido."}}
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
        await send({"type": "http.response.start", "status": 400,
                    "headers": headers})
        await send({"type": "http.response.body", "body": payload})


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
        app: ASGIApp,
        max_bytes: int = MAX_BODY_BYTES,
        body_timeout: float = BODY_READ_TIMEOUT_SECONDS,
    ) -> None:
        self.app = app
        self.max_bytes = max_bytes
        self.body_timeout = body_timeout

    async def _send_error(self, send: Send, status: int, code: str,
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

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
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

        async def replay_receive() -> Message:
            nonlocal replayed
            if not replayed:
                replayed = True
                return {"type": "http.request", "body": body, "more_body": False}
            return await receive()

        async def send_with_headers(message: Message) -> None:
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
