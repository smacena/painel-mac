"""Rotas da área de transferência (listar, item, imagem, apagar)."""

from __future__ import annotations

import logging

from fastapi import FastAPI, Query, Request, Response

from ..models import ClipboardItemFull, ClipboardListResponse
from .auth import DeviceAuth
from .middleware import ApiError
from .state import AgentState

logger = logging.getLogger("painelmac.server")


def register_clipboard_routes(app: FastAPI, state: AgentState, auth: DeviceAuth) -> None:
    """Registra as rotas /clipboard."""
    @app.get("/api/v1/clipboard", response_model=ClipboardListResponse)
    async def clipboard_list(
        request: Request,
        limit: int = Query(default=50, ge=1, le=200),
        since_id: int = Query(default=0, ge=0),
    ) -> ClipboardListResponse:
        await auth.require_device(request)
        auth.require_clipboard()
        state.clipboard_store.expire()
        return ClipboardListResponse(
            enabled=True, items=state.clipboard_store.list_items(limit, since_id)
        )

    @app.get("/api/v1/clipboard/{item_id}", response_model=ClipboardItemFull)
    async def clipboard_item(item_id: int, request: Request) -> ClipboardItemFull:
        await auth.require_device(request)
        auth.require_clipboard()
        state.clipboard_store.expire()
        item = state.clipboard_store.get(item_id)
        if item is None:
            raise ApiError(404, "not_found", "Item não encontrado.")
        return item.to_full_item()

    @app.get("/api/v1/clipboard/{item_id}/thumbnail")
    async def clipboard_thumbnail(item_id: int, request: Request) -> Response:
        await auth.require_device(request)
        auth.require_clipboard()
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
        await auth.require_device(request)
        auth.require_clipboard()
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
        await auth.require_device(request)
        auth.require_clipboard()
        state.clipboard_store.expire()
        if not state.clipboard_store.delete(item_id):
            raise ApiError(404, "not_found", "Item não encontrado.")
        return Response(status_code=204)

    @app.delete("/api/v1/clipboard", status_code=204)
    async def clipboard_clear(request: Request) -> Response:
        await auth.require_device(request)
        auth.require_clipboard()
        state.clipboard_store.clear()
        return Response(status_code=204)
