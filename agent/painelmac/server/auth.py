"""Autenticação de dispositivos e limite de tentativas (A2).

Token válido é validado ANTES do bloqueio por IP: quem tem token nunca
recebe 429/4429 por erros de outro aparelho no mesmo IP (NAT). Token
inválido/ausente recebe 429/4429 se o IP já estiver bloqueado, senão
registra a falha e recebe 401/4401.
"""

from __future__ import annotations

import logging

from fastapi import Request, WebSocket

from ..devices import Device
from .middleware import ApiError
from .state import AgentState

logger = logging.getLogger("painelmac.server")


class DeviceAuth:
    """Autenticação HTTP/WebSocket sobre o estado do agente."""

    def __init__(self, state: AgentState) -> None:
        self.state = state

    def client_ip(self, request: Request) -> str:
        return request.client.host if request.client else "desconhecido"

    @staticmethod
    def bearer_token(request: Request) -> str:
        """Token do ``Authorization: Bearer ...``; ``""`` se ausente/outro esquema."""
        header = request.headers.get("authorization", "")
        return header[7:].strip() if header.lower().startswith("bearer ") else ""

    async def require_device(self, request: Request) -> Device:
        """Autentica fora do event loop: authenticate pode esperar flock
        de outro processo (last_seen) e isso não pode travar o health."""
        ip = self.client_ip(request)
        token = self.bearer_token(request)
        device = await self.state._run_io(self.state.devices.authenticate, token) if token else None
        if device is not None:
            # Token válido nunca recebe 429 (A2): o bloqueio por IP pune
            # tentativas inválidas, não o aparelho legítimo que divide o
            # IP (NAT) com quem errou. Sucesso não zera as falhas.
            self.state.rate_limiter.record_success(ip)
            return device
        if self.state.rate_limiter.is_blocked(ip):
            raise ApiError(429, "rate_limited", "Muitas tentativas. Aguarde alguns minutos.")
        self.state.rate_limiter.record_failure(ip)
        raise ApiError(401, "unauthorized", "Token inválido ou ausente.")

    def require_clipboard(self) -> None:
        feature = self.state.clipboard_feature()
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

    async def ws_authenticate(self, websocket: WebSocket) -> Device | None:
        ip = websocket.client.host if websocket.client else "desconhecido"
        token = websocket.query_params.get("token", "")
        device = await self.state._run_io(self.state.devices.authenticate, token) if token else None
        if device is not None:
            # Token válido nunca recebe 4429 (A2), como no HTTP.
            self.state.rate_limiter.record_success(ip)
            return device
        if self.state.rate_limiter.is_blocked(ip):
            await websocket.close(code=4429, reason="rate_limited")
            return None
        self.state.rate_limiter.record_failure(ip)
        await websocket.close(code=4401, reason="invalid_token")
        return None
