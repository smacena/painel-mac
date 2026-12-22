"""WebSockets de stats e clipboard (autenticação via DeviceAuth)."""

from __future__ import annotations

import asyncio
import logging
from contextlib import suppress

from fastapi import FastAPI, WebSocket
from starlette.websockets import WebSocketDisconnect, WebSocketState

from .auth import DeviceAuth
from .state import (
    CLIPBOARD_QUEUE_MAXSIZE,
    MAX_WS_CLIENTS,
    MAX_WS_CLIENTS_PER_DEVICE,
    AgentState,
    ClipboardEventQueue,
    WsClient,
)

logger = logging.getLogger("painelmac.server")


def register_websocket_routes(app: FastAPI, state: AgentState, auth: DeviceAuth) -> None:
    """Registra /ws/stats e /ws/clipboard."""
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
        device = await auth.ws_authenticate(websocket)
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
        device = await auth.ws_authenticate(websocket)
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
