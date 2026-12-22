"""Montagem do aplicativo FastAPI: middlewares, erros, rotas, painel web."""

from __future__ import annotations

import logging
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import FileResponse, JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

from .. import __version__
from ..clipboard import PasteboardReader
from ..collector import Collector, CollectorProtocol
from ..config import Config, load_config
from .auth import DeviceAuth
from .middleware import (
    ApiError,
    BodyLimitAndSecurityHeaders,
    HostValidationMiddleware,
    error_response,
)
from .routes_clipboard import register_clipboard_routes
from .routes_metrics import register_metrics_routes
from .routes_pairing import register_pairing_routes
from .state import AgentState
from .websocket import register_websocket_routes

logger = logging.getLogger("painelmac.server")

WEB_DIR = Path(__file__).parent.parent / "web"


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
    auth = DeviceAuth(state)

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
    # Host por último = mais externo: recusa antes de ler o corpo.
    app.add_middleware(
        HostValidationMiddleware, machine_name=lambda: state.config.machine_name
    )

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

    register_metrics_routes(app, state, auth)
    register_pairing_routes(app, state, auth)
    register_clipboard_routes(app, state, auth)
    register_websocket_routes(app, state, auth)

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
