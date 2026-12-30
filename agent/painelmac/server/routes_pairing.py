"""Pareamento e dispositivos: POST /pair, listar e revogar."""

from __future__ import annotations

import logging

from fastapi import FastAPI, Request, Response

from .. import API_VERSION
from ..devices import Device, DeviceLimitError, sanitize_device_name
from ..models import DeviceInfo, PairRequest, PairResponse, iso_utc_seconds
from .auth import DeviceAuth
from .middleware import ApiError
from .state import AgentState

logger = logging.getLogger("painelmac.server")


def register_pairing_routes(app: FastAPI, state: AgentState, auth: DeviceAuth) -> None:
    """Registra /pair e /devices (listar/revogar)."""
    @app.post("/api/v1/pair", response_model=PairResponse)
    async def pair(payload: PairRequest, request: Request) -> PairResponse:
        ip = auth.client_ip(request)
        if state.rate_limiter.is_blocked(ip):
            raise ApiError(429, "rate_limited", "Muitas tentativas. Aguarde alguns minutos.")
        name = sanitize_device_name(payload.device_name)
        if not name:
            raise ApiError(422, "validation_error", "Nome do dispositivo inválido.")
        # R7-11: Authorization opcional com o token atual do aparelho.
        # Válido, o novo pareamento substitui o antigo sem contar no
        # limite de 10; inválido/ausente, comportamento de sempre
        # (o cabeçalho é ignorado). RateLimiter intacto, acima.
        current_token = auth.bearer_token(request)

        def pair_sync() -> tuple[Device, str, str | None]:
            # flock + leitura/escrita fora do event loop. Limite checado
            # ANTES de consumir o código (sob a mesma trava da adição):
            # código válido não se perde por casa cheia — mas a tentativa
            # conta no rate limit.
            with state.devices.mutation_lock():
                existing = (
                    state.devices.find_by_token(current_token)
                    if current_token
                    else None
                )
                if existing is None and state.devices.is_full():
                    state.rate_limiter.record_failure(ip)
                    raise ApiError(
                        409, "device_limit",
                        "Limite de 10 dispositivos pareados. Revogue algum com "
                        "'painelmac devices revoke <id>' e tente de novo.",
                    )
                if not state.pairing.verify_and_consume(payload.code, ip=ip):
                    state.rate_limiter.record_failure(ip)
                    raise ApiError(
                        401, "invalid_code",
                        "Código inválido, expirado ou já usado.",
                    )
                try:
                    device, token = state.devices.add_device(
                        name,
                        replace_device_id=(
                            existing.device_id if existing else None
                        ),
                    )
                except DeviceLimitError as exc:
                    raise ApiError(409, "device_limit", str(exc)) from exc
                return device, token, existing.device_id if existing else None

        try:
            device, token, replaced_id = await state._run_io(pair_sync)
        except (TimeoutError, OSError) as exc:
            raise ApiError(
                503, "busy", "Agente ocupado; tente novamente em instantes."
            ) from exc
        state.rate_limiter.record_success(ip)
        if replaced_id is not None:
            # Token antigo morreu na substituição: fecha os WebSockets
            # dele já, como na revogação (sem aguardar o close).
            for client in list(state.ws_clients):
                if client.device_id == replaced_id:
                    state.ws_clients.discard(client)
                    state._purge_queue(client)
                    state._spawn(
                        state._close_client(
                            client, code=4401, reason="invalid_token"
                        )
                    )
        logger.info("Novo dispositivo pareado: %s.", device.name)
        return PairResponse(
            token=token,
            device_id=device.device_id,
            machine_name=state.config.machine_name,
            api_version=API_VERSION,
        )


    @app.get("/api/v1/devices", response_model=list[DeviceInfo])
    async def list_devices(request: Request) -> list[DeviceInfo]:
        current = await auth.require_device(request)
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
        await auth.require_device(request)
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
