"""Linha de comando ``painelmac`` (seções 5.1, 6.9, 6.10, 9.1 e 17).

Comandos: run [--demo --demo-seed --port --bind], pair, devices [revoke id|--all],
clipboard on/off/status/clear, clipboard images on/off, tls on/off/status/
regen, status, diagnose.

``clipboard clear``: com ``PAINELMAC_TOKEN`` definido usa o DELETE
autenticado; sem token grava um arquivo de pedido em ``~/.painel-mac`` (pasta
0700, só acesso local) que o agente em execução consome e apaga.
"""

from __future__ import annotations

import argparse
import contextlib
import ipaddress
import json
import logging
import logging.handlers
import os
import platform
import re
import shutil
import signal
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

from . import __version__
from .clipboard import read_ignored_secret_count
from .collector import temperature_supported
from .config import (
    Config,
    _as_bind,
    config_path,
    ensure_home,
    home_dir,
    load_config,
    modify_config,
)
from .devices import DeviceStore, PairingManager
from .pairing import local_ip, print_pairing
from .server import CLEAR_REQUEST_FILE, create_app

logger = logging.getLogger("painelmac")

# Parâmetro nome=valor (ou nome%3dvalor): o nome pode vir percent-encoded
# (%74oken, access%5Ftoken) porque o Starlette decodifica a query antes de
# autenticar — uma regex só sobre o texto cru deixava o token em claro no
# log do uvicorn. O nome é decodificado (repetido, p/ dupla codificação)
# antes de decidir se é sensível; nomes não sensíveis (interval_ms) ficam.
_QUERY_PARAM_RE = re.compile(
    r"(?<![A-Za-z0-9_])((?:(?!%3d)[^\s&?#;\"'=<>]){1,128}?)(=|%3d|:\s*)([^\s&;\"'<>]+)",
    re.IGNORECASE,
)
_BEARER_LOG_RE = re.compile(r"(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{8,}")
_USERINFO_LOG_RE = re.compile(r"(://[^/\s:@\"']{1,128}:)[^/\s@\"']+(@)")
_SENSITIVE_NAME_PARTS = ("token", "secret", "password", "passwd", "apikey")
_SENSITIVE_NAMES = {"code", "auth", "authorization", "api_key", "api-key"}


def _is_sensitive_param_name(raw_name: str) -> bool:
    from urllib.parse import unquote_plus

    name = raw_name
    for _ in range(3):  # decodifica até estabilizar (dupla codificação)
        decoded = unquote_plus(name)
        if decoded == name:
            break
        name = decoded
    normalized = name.strip().lower()
    if normalized in _SENSITIVE_NAMES:
        return True
    compact = normalized.replace("_", "").replace("-", "")
    return any(part in compact for part in _SENSITIVE_NAME_PARTS)


def mask_sensitive(text: str) -> str:
    """Mascara token/código/senha em query string e Bearer em texto de log.

    Cobre percent-encoding no nome e no separador (``%74oken=``,
    ``token%3d``, ``%74oken%3D``, ``access%5Ftoken=``): o valor é trocado
    por ``***`` mantendo nome e separador como vieram.
    """

    def _replace(match: re.Match[str]) -> str:
        if _is_sensitive_param_name(match.group(1)):
            return f"{match.group(1)}{match.group(2)}***"
        return match.group(0)

    masked = _QUERY_PARAM_RE.sub(_replace, text)
    masked = _USERINFO_LOG_RE.sub(r"\1***\2", masked)
    return _BEARER_LOG_RE.sub("Bearer ***", masked)


class SensitiveQueryFilter(logging.Filter):
    """Filtro que mascara segredos em qualquer registro de log.

    Crítico para o uvicorn: ``access_log=False`` desliga o access log HTTP,
    mas o ``uvicorn.error`` ainda loga ``WebSocket /api/v1/ws/stats?token=…
    [accepted]`` em stderr — sem este filtro o token vazava em claro.
    """

    def filter(self, record: logging.LogRecord) -> bool:
        if isinstance(record.msg, str):
            record.msg = mask_sensitive(record.msg)
        if record.args:
            if isinstance(record.args, dict):
                record.args = {
                    key: mask_sensitive(value) if isinstance(value, str) else value
                    for key, value in record.args.items()
                }
            else:
                record.args = tuple(
                    mask_sensitive(arg) if isinstance(arg, str) else arg
                    for arg in record.args
                )
        return True


class PrivateRotatingFileHandler(logging.handlers.RotatingFileHandler):
    """Rotação que nasce 0600 (o padrão nasce 0644 conforme o umask)."""

    def _open(self):
        fd = os.open(
            self.baseFilename,
            os.O_WRONLY | os.O_CREAT | os.O_APPEND,
            0o600,
        )
        with contextlib.suppress(OSError):
            os.fchmod(fd, 0o600)
        return os.fdopen(fd, self.mode, encoding=self.encoding, errors=self.errors)

    def doRollover(self) -> None:  # noqa: N802 - nome da stdlib
        super().doRollover()
        for index in range(1, self.backupCount + 1):
            with contextlib.suppress(OSError):
                os.chmod(f"{self.baseFilename}.{index}", 0o600)


def log_file_path() -> Path:
    if os.environ.get("PAINELMAC_HOME"):
        return home_dir() / "logs" / "agent.log"
    return Path.home() / "Library" / "Logs" / "painel-mac" / "agent.log"


# agent.err.log/agent.out.log são o StandardErrorPath/StandardOutPath
# do launchd (install.sh): sem rotação própria, um crash-loop os faria
# crescer sem limite (N6). Na inicialização, acima de 1 MB cada um vira
# .1 (um backup, 0600), igual ao app-agent.log do app da barra de menus.
ERR_LOG_MAX_BYTES = 1024 * 1024
LAUNCHD_LOG_NAMES = ("agent.err.log", "agent.out.log")


def rotate_oversized_log(path: Path, max_bytes: int = ERR_LOG_MAX_BYTES) -> bool:
    """Renomeia ``path`` para ``path.1`` se passar de ``max_bytes``.

    Mantém um único backup (o .1 anterior é substituído) com
    permissão 0600. Devolve True se rotacionou. Nunca levanta:
    problema de log não pode impedir o agente de subir.
    """
    try:
        if path.stat().st_size <= max_bytes:
            return False
    except OSError:
        return False
    backup = path.with_name(path.name + ".1")
    try:
        backup.unlink(missing_ok=True)
        path.replace(backup)
    except OSError:
        return False
    with contextlib.suppress(OSError):
        os.chmod(backup, 0o600)
    return True


def rotate_launchd_logs() -> None:
    """Rotaciona agent.err.log e agent.out.log se passarem de 1 MB (N6).

    O caminho do launchd é fixo (~/Library/Logs/painel-mac/), mesmo
    com PAINELMAC_HOME definido (o install.sh grava a variável no
    plist, mas os StandardErrorPath/StandardOutPath continuam lá); a
    pasta de logs atual cobre o caso PAINELMAC_HOME (demo/testes). O
    conjunto deduplica quando os dois caminhos coincidem.
    """
    directories = {
        Path.home() / "Library" / "Logs" / "painel-mac",
        log_file_path().parent,
    }
    for directory in directories:
        for name in LAUNCHD_LOG_NAMES:
            rotate_oversized_log(directory / name)


def setup_logging() -> Path:
    """Log em arquivo com rotação (5 x 1 MB) e no terminal.

    Diretório 0700 e arquivo 0600. Com ``PAINELMAC_NO_CONSOLE_LOG=1``
    (uso no launchd, que já redireciona a saída) não duplica no console.
    """
    path = log_file_path()
    path.parent.mkdir(parents=True, exist_ok=True)
    rotate_launchd_logs()  # agent.err.log/agent.out.log, teto de 1 MB (N6)
    with contextlib.suppress(OSError):
        os.chmod(path.parent, 0o700)
    if not path.exists():
        fd = os.open(path, os.O_WRONLY | os.O_CREAT, 0o600)
        os.close(fd)
    with contextlib.suppress(OSError):
        os.chmod(path, 0o600)
    for index in range(1, 6):  # rotações antigas também fechadas
        with contextlib.suppress(OSError):
            os.chmod(f"{path}.{index}", 0o600)
    formatter = logging.Formatter("%(asctime)s %(levelname)s %(name)s: %(message)s")
    root = logging.getLogger()
    root.setLevel(logging.INFO)
    for handler in root.handlers:
        handler.close()
    file_handler = PrivateRotatingFileHandler(
        path, maxBytes=1024 * 1024, backupCount=5, encoding="utf-8"
    )
    file_handler.setFormatter(formatter)
    file_handler.addFilter(SensitiveQueryFilter())
    handlers: list[logging.Handler] = [file_handler]
    if os.environ.get("PAINELMAC_NO_CONSOLE_LOG", "").strip() not in {"1", "true", "sim"}:
        console = logging.StreamHandler()
        console.setFormatter(formatter)
        console.addFilter(SensitiveQueryFilter())
        handlers.append(console)
    root.handlers = handlers
    return path


def _restart_hint() -> None:
    print("Para aplicar no serviço em segundo plano, reinicie o agente:")
    print("  launchctl kickstart -k gui/$(id -u)/com.painelmac.agent")
    print("  (kickstart reinicia o serviço; -k encerra a instância atual antes;")
    print("   gui/$(id -u) é o domínio do seu usuário; o último trecho é o rótulo.)")


_HTTP_JSON_MAX_BYTES = 64 * 1024


def _is_loopback_host(hostname: str | None) -> bool:
    if hostname is None:
        return False
    if hostname.rstrip(".").lower() == "localhost":
        return True
    try:
        return ipaddress.ip_address(hostname).is_loopback
    except ValueError:
        return False


def _http_json(url: str, token: str | None = None, method: str = "GET") -> dict | None:
    request = urllib.request.Request(url, method=method)
    if token:
        request.add_header("Authorization", f"Bearer {token}")
    # Certificado autoassinado do agente local: sem verificação SÓ para
    # loopback (127.0.0.1, localhost, ::1). Host externo usa o contexto
    # padrão do urllib (verificação ligada) — nunca o inseguro (A13).
    from urllib.parse import urlsplit

    parts = urlsplit(url)
    context = (
        ssl._create_unverified_context()
        if parts.scheme == "https" and _is_loopback_host(parts.hostname)
        else None
    )
    try:
        with urllib.request.urlopen(request, timeout=3, context=context) as response:
            body = response.read(_HTTP_JSON_MAX_BYTES + 1)
            if len(body) > _HTTP_JSON_MAX_BYTES:
                return None
            parsed = json.loads(body) if body else {}
            return parsed if isinstance(parsed, dict) else None
    except (urllib.error.URLError, OSError, ValueError, RecursionError):
        return None


def _base_url(port: int, tls_enabled: bool) -> str:
    scheme = "https" if tls_enabled else "http"
    return f"{scheme}://127.0.0.1:{port}"


def prepare_demo_env() -> Path:
    """Isola o modo demonstração: home temporário próprio.

    Dispositivos, configuração e clipboard reais não são tocados; o
    diretório temporário é apagado ao sair do processo.
    """
    import atexit

    demo_home = Path(tempfile.mkdtemp(prefix="painelmac-demo-"))
    os.environ["PAINELMAC_HOME"] = str(demo_home)
    os.environ["PAINELMAC_NO_MDNS"] = "1"
    atexit.register(shutil.rmtree, demo_home, ignore_errors=True)
    return demo_home


def uvicorn_log_config() -> dict:
    """log_config do uvicorn com máscara de segredos em todos os handlers.

    ``access_log=False`` NÃO basta: o logger ``uvicorn.error`` registra a
    conexão WebSocket com a query inteira (``?token=… [accepted]``). O
    filtro mascara token/código/senha mantendo o restante do log útil.
    """
    return {
        "version": 1,
        "disable_existing_loggers": False,
        "filters": {
            "mask_sensitive": {"()": "painelmac.__main__.SensitiveQueryFilter"},
        },
        "formatters": {
            "default": {
                "format": "%(levelprefix)s %(message)s",
                "()": "uvicorn.logging.DefaultFormatter",
            },
            "access": {
                "format": '%(levelprefix)s %(client_addr)s - "%(request_line)s" '
                          "%(status_code)s",
                "()": "uvicorn.logging.AccessFormatter",
            },
        },
        "handlers": {
            "default": {
                "formatter": "default",
                "class": "logging.StreamHandler",
                "stream": "ext://sys.stderr",
                "filters": ["mask_sensitive"],
            },
            "access": {
                "formatter": "access",
                "class": "logging.StreamHandler",
                "stream": "ext://sys.stdout",
                "filters": ["mask_sensitive"],
            },
        },
        "loggers": {
            "uvicorn": {"handlers": ["default"], "level": "INFO", "propagate": False},
            "uvicorn.error": {"level": "INFO"},
            "uvicorn.access": {
                "handlers": ["access"], "level": "INFO", "propagate": False,
            },
        },
    }


def uvicorn_kwargs(config: Config) -> dict:
    """Opções do uvicorn.

    ``access_log=False`` + ``log_config`` com máscara são críticos: o token
    vai na query do WebSocket e tanto o access log quanto o log de conexão
    do ``uvicorn.error`` o gravariam em claro. ``proxy_headers=False``
    impede forjar o IP do cliente (rate limit) via X-Forwarded-For.
    """
    kwargs: dict = {
        "host": config.bind,
        "port": config.port,
        "log_level": "info",
        "access_log": False,
        "log_config": uvicorn_log_config(),
        "proxy_headers": False,
        "ws_max_size": 64 * 1024,
        "server_header": False,
        # Slowloris/encerramento: teto de conexões simultâneas e prazo
        # para o shutdown gracioso não ficar refém de corpo parcial.
        # WebSockets de longa duração CONTAM no limit_concurrency, mas o
        # app já limita a 5 clientes WS no total (3 por dispositivo) e o
        # uso normal é poucos aparelhos: 64 deixa folga ampla para HTTP
        # sem permitir centenas de conexões seguradas.
        "limit_concurrency": 64,
        "timeout_graceful_shutdown": 5,
    }
    if config.tls.enabled:
        from . import tls

        kwargs["ssl_certfile"] = str(tls.cert_path())
        kwargs["ssl_keyfile"] = str(tls.key_path())
        kwargs["ssl_version"] = ssl.PROTOCOL_TLS_SERVER
    return kwargs


# ------------------------------------------------------- processo pai (app)
def parse_parent_pid(raw: str | None) -> int | None:
    """PID do app pai (``PAINELMAC_PARENT_PID``); ``None`` se ausente/inválido."""
    if raw is None or not raw.strip():
        return None
    try:
        pid = int(raw.strip())
    except ValueError:
        return None
    # PID 1 (launchd/init) e o próprio processo nunca são "o pai" a vigiar:
    # vigiá-los ou mataria o agente à toa ou nunca dispararia.
    if pid <= 1 or pid == os.getpid():
        return None
    return pid


def parent_is_gone(
    parent_pid: int,
    *,
    getppid: object = os.getppid,
    kill: object = os.kill,
    own_pid: int | None = None,
    initial_ppid: int | None = None,
) -> bool:
    """True se o pai sumiu ou o agente foi reparentado.

    Reparentado = ``getppid`` mudou desde a subida (``initial_ppid``;
    sem ele, diferente do PID do pai) — conta mesmo se o PID antigo
    parecer vivo, pois pode ser reuso de PID. Guardar o ppid inicial
    também cobre lançamento via wrapper (ppid != PID do app desde o
    início não é reparentamento). Erro ambíguo do ``kill(pid, 0)``
    (permissão etc.) NÃO mata o agente.
    """
    if parent_pid <= 1 or parent_pid == (os.getpid() if own_pid is None else own_pid):
        return False
    expected_ppid = parent_pid if initial_ppid is None else initial_ppid
    if getppid() != expected_ppid:  # type: ignore[operator]
        return True
    try:
        kill(parent_pid, 0)  # type: ignore[operator]
    except ProcessLookupError:
        return True
    except OSError:
        return False
    return False


def start_parent_watchdog(
    parent_pid: int | None = None,
    *,
    interval_seconds: float = 2.0,
    on_gone: object = None,
    getppid: object = os.getppid,
    kill: object = os.kill,
) -> threading.Thread | None:
    """Thread daemon: se o app pai sumir, encerra o agente graciosamente.

    Só atua com ``PAINELMAC_PARENT_PID`` válida (app Swift embutido);
    sem a variável (launchd/CLI) devolve ``None`` e nada muda. O
    encerramento padrão é SIGTERM no próprio processo — o uvicorn trata
    e o lifespan fecha WebSockets/coletor (com timeout de shutdown).
    """
    pid = parse_parent_pid(os.environ.get("PAINELMAC_PARENT_PID")) \
        if parent_pid is None else parent_pid
    if pid is None or pid <= 1 or pid == os.getpid():
        if os.environ.get("PAINELMAC_PARENT_PID"):
            logger.warning(
                "PAINELMAC_PARENT_PID inválida; vigia do processo pai desligada."
            )
        return None

    def _default_on_gone() -> None:
        logger.info("Processo pai (%d) sumiu; encerrando o agente.", pid)
        os.kill(os.getpid(), signal.SIGTERM)

    callback = on_gone if on_gone is not None else _default_on_gone
    initial_ppid = getppid()  # type: ignore[operator]

    def _watch() -> None:
        while True:
            time.sleep(interval_seconds)
            if parent_is_gone(
                pid, getppid=getppid, kill=kill, initial_ppid=initial_ppid
            ):
                callback()  # type: ignore[operator]
                return

    thread = threading.Thread(
        target=_watch, name="painelmac-parent-watchdog", daemon=True
    )
    thread.start()
    return thread


# Código da demonstração: TTL longo porque ele é impresso uma vez, na
# subida, e precisa durar a sessão de teste (home temporário isolado).
DEMO_PAIRING_TTL_SECONDS = 12 * 3600.0


def cmd_run(args: argparse.Namespace) -> int:
    import uvicorn

    if args.port is not None and not 1 <= args.port <= 65535:
        print(f"Porta inválida: {args.port} (use 1-65535).", file=sys.stderr)
        return 2
    bind = getattr(args, "bind", None)
    if bind is not None and _as_bind(bind, default="") != bind.strip():
        print(f"Endereço de escuta inválido: {bind!r}.", file=sys.stderr)
        return 2
    demo_home = prepare_demo_env() if args.demo else None
    setup_logging()
    config = load_config()
    if args.demo:
        # Demonstração nunca lê o clipboard real nem usa TLS/dispositivos.
        config.clipboard.enabled = False
        config.clipboard.images.enabled = False
        config.tls.enabled = False
        if args.port:
            config.port = args.port
        if bind:
            config.bind = bind
    elif args.port or bind:
        # Persiste para pair/status/clipboard (outro processo) usarem a
        # mesma porta/endereço deste agente, relendo dentro da trava.
        def _apply_run_overrides(cfg: Config) -> None:
            if args.port:
                cfg.port = args.port
            if bind:
                cfg.bind = bind

        config = modify_config(_apply_run_overrides)
    collector = None
    if args.demo:
        from .demo import DemoCollector

        collector = DemoCollector(seed=args.demo_seed)
        print(f"Modo demonstração ligado (seed {args.demo_seed}): dados fictícios,")
        print("home temporário isolado e área de transferência desligada.")
    app = create_app(
        config=config, collector=collector,
        enable_mdns=False if args.demo else None,
        demo=bool(args.demo),
    )
    scheme = "https" if config.tls.enabled else "http"
    print(f"Painel Mac {__version__} em {scheme}://{local_ip()}:{config.port}/")
    if args.demo:
        # A demo tem home temporário próprio: `painelmac pair` em outro
        # terminal gravaria no home REAL e o POST /pair daria 401. O
        # código da demo nasce aqui, no home temporário, e é impresso
        # na subida (uso único; reinicie a demo para um código novo).
        print(f"Home temporário da demonstração: {demo_home}")
        print("Para parear com a demonstração, use o código abaixo")
        print("(NÃO rode 'painelmac pair': ele vale para o agente real).")
        demo_code, _expires = PairingManager().create_code(
            ttl_seconds=DEMO_PAIRING_TTL_SECONDS
        )
        print_pairing(
            demo_code, config.port, config.machine_name,
            validity_label="enquanto a demonstração rodar (até 12 horas)",
        )
    else:
        print("Para parear um aparelho, rode em outro terminal: painelmac pair")
    logger.info(
        "Agente iniciado em %s:%d (demo=%s).", config.bind, config.port, bool(args.demo)
    )
    if config.tls.enabled:
        from . import tls

        fingerprint = tls.ensure_certificate()
        print(f"HTTPS ligado. Fingerprint do certificado (SHA-256): {fingerprint}")
    # App embutido (Swift) passa o próprio PID: se ele sumir, o agente
    # encerra graciosamente em vez de ficar órfão segurando a porta.
    start_parent_watchdog()
    # uvicorn trata SIGINT/SIGTERM e o lifespan fecha WebSockets e o coletor.
    uvicorn.run(app, **uvicorn_kwargs(config))
    return 0


def cmd_pair(_args: argparse.Namespace) -> int:
    config = load_config()
    fingerprint = None
    if config.tls.enabled:
        # Valida/gera o certificado ANTES de criar o código: código de
        # pareamento não pode nascer (e expirar) se o TLS estiver quebrado.
        from . import tls

        try:
            fingerprint = tls.ensure_certificate()
        except Exception as exc:
            print(f"Erro de TLS, código não criado: {exc}", file=sys.stderr)
            return 1
    code, _expires = PairingManager().create_code()
    print_pairing(code, config.port, config.machine_name, fingerprint)
    return 0


def cmd_devices(args: argparse.Namespace) -> int:
    if args.all and args.action != "revoke":
        print("Uso: painelmac devices revoke --all", file=sys.stderr)
        return 2
    if args.all and args.device_id:
        print("Uso: painelmac devices revoke <device_id>  (ou --all, não os dois)",
              file=sys.stderr)
        return 2
    store = DeviceStore()
    if args.action == "revoke":
        if args.all:
            count = store.revoke_all()
            print(f"{count} dispositivo(s) revogado(s). Todos precisarão parear de novo.")
            return 0
        if not args.device_id:
            print("Uso: painelmac devices revoke <device_id>  (ou --all)", file=sys.stderr)
            return 2
        if store.revoke(args.device_id):
            print(f"Dispositivo {args.device_id} revogado.")
            return 0
        print(f"Dispositivo {args.device_id} não encontrado.", file=sys.stderr)
        return 1
    devices = store.list_devices()
    if not devices:
        print("Nenhum dispositivo pareado. Rode: painelmac pair")
        return 0
    for device in devices:
        last = device.last_seen
        from .models import iso_utc_seconds

        print(
            f"{device.device_id}  {device.name}  "
            f"criado em {iso_utc_seconds(device.created_at)}  "
            f"último acesso: {iso_utc_seconds(last) if last else 'nunca'}"
        )
    return 0


def cmd_clipboard(args: argparse.Namespace) -> int:
    config = load_config()
    if args.action == "images":
        if args.images_action == "on":
            modify_config(lambda cfg: setattr(cfg.clipboard.images, "enabled", True))
            print("Imagens da área de transferência LIGADAS.")
            print("Aviso: capturas de tela costumam ser ainda mais sensíveis que texto.")
            print("Elas ficam só na memória do agente e trafegam na rede local")
            print("para quem tiver um token de dispositivo válido.")
            _restart_hint()
            return 0
        modify_config(lambda cfg: setattr(cfg.clipboard.images, "enabled", False))
        print("Imagens da área de transferência DESLIGADAS (as guardadas são apagadas).")
        _restart_hint()
        return 0
    if args.action == "on":
        modify_config(lambda cfg: setattr(cfg.clipboard, "enabled", True))
        print("Histórico da área de transferência LIGADO.")
        print("Aviso: o conteúdo copiado no Mac (inclusive senhas copiadas à mão)")
        print("passará a ficar acessível, na rede local e sem criptografia, para")
        print("quem tiver um token de dispositivo válido. Itens que parecem")
        print("segredos e cópias de gerenciadores de senhas são ignorados.")
        _restart_hint()
        return 0
    if args.action == "off":
        modify_config(lambda cfg: setattr(cfg.clipboard, "enabled", False))
        print("Histórico da área de transferência DESLIGADO e apagado da memória.")
        _restart_hint()
        return 0
    if args.action == "clear":
        token = os.environ.get("PAINELMAC_TOKEN", "")
        if token:
            url = f"{_base_url(config.port, config.tls.enabled)}/api/v1/clipboard"
            result = _http_json(url, token=token, method="DELETE")
            if result is not None:
                print("Histórico da área de transferência apagado.")
                return 0
            print("Não foi possível falar com o agente; usando o pedido local.")
        ensure_home()
        request_file = home_dir() / CLEAR_REQUEST_FILE
        fd = os.open(request_file, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        os.close(fd)
        print("Pedido de limpeza gravado; o agente em execução apaga em até 5 segundos.")
        print("(Sem agente em execução, o histórico já está vazio: ele vive só na memória.)")
        return 0
    # status
    clip = config.clipboard
    print(f"Histórico de texto: {'ligado' if clip.enabled else 'desligado'}")
    print(f"Imagens: {'ligadas' if clip.images.enabled else 'desligadas'}")
    print(f"Máximo de itens: {clip.max_items}; tamanho máximo: {clip.max_item_kb} KB;")
    print(f"expiração: {clip.expire_hours} h; consulta a cada {clip.poll_ms} ms;")
    print(f"ignorar o que parece segredo: {'sim' if clip.ignore_secret_like else 'não'}")
    # Só o número acumulado persiste (sem conteúdo): o monitor roda no
    # processo do agente e este status é outro processo.
    print(
        "Itens ignorados pelo filtro de segredos: "
        f"{read_ignored_secret_count()} (contador acumulado, sem conteúdo)"
    )
    health = _http_json(f"{_base_url(config.port, config.tls.enabled)}/api/v1/health")
    print(f"Agente em execução: {'sim' if health else 'não (ou inacessível)'}")
    return 0


def _print_tls_expiry_warning() -> None:
    """Aviso de expiração do certificado (N17), sem gerar nada."""
    from . import tls

    warning = tls.expiry_warning()
    if warning:
        print(f"Aviso: {warning}")


def _temperature_diagnosis(
    config: Config,
    machine: str | None = None,
    system: str | None = None,
) -> str:
    """Linha do diagnose sobre temperatura (N16)."""
    arch = machine if machine is not None else platform.machine()
    os_name = system if system is not None else platform.system()
    requested = "ligado" if config.enable_temperature else "desligado"
    if os_name.lower() == "darwin" and arch.lower() in ("arm64", "aarch64"):
        return (
            "Temperatura: indisponível no Apple Silicon (arm64) — a "
            "leitura usa powermetrics --samplers smc, de Macs Intel; "
            "features.temperature=false mesmo com enable_temperature "
            f"ligado na configuração (atual: {requested})."
        )
    if not temperature_supported(machine=arch, system=os_name):
        return (
            "Temperatura: indisponível fora de Mac Intel "
            f"(sistema {os_name}, arquitetura {arch})."
        )
    state = "ligada" if config.enable_temperature else "desligada"
    return f"Temperatura: {state} (Mac Intel, via powermetrics --samplers smc)."


def cmd_tls(args: argparse.Namespace) -> int:
    from . import tls

    config = load_config()
    if args.action == "on":
        fingerprint: str | None = tls.ensure_certificate()
        modify_config(lambda cfg: setattr(cfg.tls, "enabled", True))
        print("HTTPS LIGADO (o agente deixa de atender HTTP simples na mesma porta).")
        print(f"Fingerprint do certificado (SHA-256): {fingerprint}")
        print("O navegador mostrará o aviso de certificado autoassinado uma vez.")
        _restart_hint()
        return 0
    if args.action == "off":
        modify_config(lambda cfg: setattr(cfg.tls, "enabled", False))
        print("HTTPS DESLIGADO (volta o HTTP simples na rede local).")
        _restart_hint()
        return 0
    if args.action == "regen":
        fingerprint = tls.generate_certificate()
        print("Novo certificado gerado. Aparelhos pareados precisarão confirmar")
        print("o novo fingerprint ao parear de novo.")
        print(f"Fingerprint do certificado (SHA-256): {fingerprint}")
        _restart_hint()
        return 0
    print(f"HTTPS: {'ligado' if config.tls.enabled else 'desligado'}")
    fingerprint = tls.fingerprint()
    print(f"Certificado: {tls.cert_path()} ({'existe' if fingerprint else 'não gerado'})")
    if fingerprint:
        print(f"Fingerprint (SHA-256): {fingerprint}")
    not_after = tls.certificate_not_after()
    if not_after is not None:
        print(f"Expira em: {not_after.date().isoformat()}")
    _print_tls_expiry_warning()
    return 0


def cmd_status(_args: argparse.Namespace) -> int:
    config = load_config()
    health = _http_json(f"{_base_url(config.port, config.tls.enabled)}/api/v1/health")
    if health:
        print(
            f"Agente no ar: {health.get('name')} "
            f"(versão {health.get('version')}) na porta {config.port}."
        )
        result = 0
    else:
        print(f"Agente não respondeu em {_base_url(config.port, config.tls.enabled)}.")
        print("Ele pode estar parado ou o Mac em repouso. Para subir: painelmac run")
        result = 1
    if config.tls.enabled:
        # N17: aviso 30 dias antes da expiração, mesmo com agente fora.
        _print_tls_expiry_warning()
    return result


def cmd_diagnose(_args: argparse.Namespace) -> int:
    config = load_config()
    print("Diagnóstico do Painel Mac (sem segredos)")
    print(f"Versão do agente: {__version__}")
    print(f"Python: {platform.python_version()} ({sys.executable})")
    print(f"Sistema: {platform.system()} {platform.release()} ({platform.machine()})")
    print(f"Pasta de configuração: {home_dir()}")
    for label, path in [
        ("config.json", config_path()),
        ("devices.json", home_dir() / "devices.json"),
        ("pairing.json", home_dir() / "pairing.json"),
    ]:
        if path.exists():
            mode = oct(path.stat().st_mode & 0o777)
            print(f"  {label}: existe, permissão {mode}")
        else:
            print(f"  {label}: não existe")
    print(f"Configuração: {json.dumps(config.public_dict(), ensure_ascii=False)}")
    print(f"Dispositivos pareados: {len(DeviceStore().list_devices())}")
    print(f"Porta configurada: {config.port}")
    with socket.socket() as sock:
        sock.settimeout(1)
        listening = sock.connect_ex(("127.0.0.1", config.port)) == 0
    print(f"Porta respondendo localmente: {'sim' if listening else 'não'}")
    if sys.platform == "darwin":
        try:
            result = subprocess.run(
                ["/usr/libexec/ApplicationFirewall/socketfilterfw", "--getglobalstate"],
                capture_output=True, text=True, timeout=3, check=False,
            )
            print(f"Firewall do macOS: {result.stdout.strip() or 'sem resposta'}")
        except (OSError, subprocess.TimeoutExpired):
            print("Firewall do macOS: não foi possível consultar.")
    print(
        "Área de transferência: "
        f"{'ligada' if config.clipboard.enabled else 'desligada'}; "
        f"imagens {'ligadas' if config.clipboard.images.enabled else 'desligadas'}"
    )
    print(_temperature_diagnosis(config))
    print(f"HTTPS: {'ligado' if config.tls.enabled else 'desligado'}")
    from . import tls

    not_after = tls.certificate_not_after()
    if not_after is not None:
        print(f"Certificado TLS expira em: {not_after.date().isoformat()}")
    _print_tls_expiry_warning()
    print(f"Log: {log_file_path()}")
    return 0


def _valid_port(value: str) -> int:
    try:
        port = int(value)
    except ValueError:
        raise argparse.ArgumentTypeError(f"porta inválida: {value!r}") from None
    if not 1 <= port <= 65535:
        raise argparse.ArgumentTypeError(f"porta fora do intervalo 1-65535: {port}")
    return port


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="painelmac",
        description="Agente do Painel Mac: métricas do Mac na rede local.",
    )
    sub = parser.add_subparsers(dest="command")

    run = sub.add_parser("run", help="sobe o agente (servidor HTTP/WebSocket)")
    run.add_argument("--demo", action="store_true", help="dados fictícios, sem ler o Mac")
    run.add_argument("--demo-seed", type=int, default=42,
                     help="seed do modo demonstração (sequência repetível)")
    run.add_argument("--port", type=_valid_port, default=None,
                     help="porta 1-65535 (padrão: a da configuração)")
    run.add_argument("--bind", default=None, metavar="ENDEREÇO",
                     help="endereço de escuta (padrão: o da configuração, "
                          "0.0.0.0; use 127.0.0.1 para só este Mac)")
    run.set_defaults(func=cmd_run)

    pair = sub.add_parser("pair", help="mostra código de pareamento (5 min, uso único) e QR")
    pair.set_defaults(func=cmd_pair)

    devices = sub.add_parser("devices", help="lista dispositivos pareados ou revoga")
    devices.add_argument("action", nargs="?", choices=["revoke"], default=None)
    devices.add_argument("device_id", nargs="?", default=None)
    devices.add_argument("--all", action="store_true", help="revoga todos os dispositivos")
    devices.set_defaults(func=cmd_devices)

    clipboard = sub.add_parser("clipboard", help="histórico da área de transferência (opt-in)")
    clipboard.add_argument(
        "action", choices=["on", "off", "status", "clear", "images"],
        help="clear: apaga via DELETE se PAINELMAC_TOKEN estiver definido; "
             "senão grava pedido local consumido pelo agente",
    )
    clipboard.add_argument("images_action", nargs="?", choices=["on", "off"], default=None)
    clipboard.set_defaults(func=cmd_clipboard)

    tls_parser = sub.add_parser("tls", help="HTTPS opcional com certificado autoassinado")
    tls_parser.add_argument("action", choices=["on", "off", "status", "regen"])
    tls_parser.set_defaults(func=cmd_tls)

    status = sub.add_parser("status", help="consulta o /health do agente local")
    status.set_defaults(func=cmd_status)

    diagnose = sub.add_parser("diagnose", help="diagnóstico sem segredos")
    diagnose.set_defaults(func=cmd_diagnose)
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if not hasattr(args, "func"):
        parser.print_help()
        return 2
    if args.command == "clipboard" and args.action == "images" and not args.images_action:
        parser.error("uso: painelmac clipboard images on|off")
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
