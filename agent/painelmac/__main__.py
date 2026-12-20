"""Linha de comando ``painelmac`` (seções 5.1, 6.9, 6.10, 9.1 e 17).

Comandos: run [--demo --demo-seed --port], pair, devices [revoke id|--all],
clipboard on/off/status/clear, clipboard images on/off, tls on/off/status/
regen, status, diagnose.

``clipboard clear``: com ``PAINELMAC_TOKEN`` definido usa o DELETE
autenticado; sem token grava um arquivo de pedido em ``~/.painel-mac`` (pasta
0700, só acesso local) que o agente em execução consome e apaga.
"""

from __future__ import annotations

import argparse
import json
import logging
import logging.handlers
import os
import platform
import socket
import ssl
import subprocess
import sys
import urllib.error
import urllib.request
from pathlib import Path

from . import __version__
from .config import config_path, ensure_home, home_dir, load_config, save_config
from .devices import DeviceStore, PairingManager
from .pairing import local_ip, print_pairing
from .server import CLEAR_REQUEST_FILE, create_app

logger = logging.getLogger("painelmac")


def log_file_path() -> Path:
    if os.environ.get("PAINELMAC_HOME"):
        return home_dir() / "logs" / "agent.log"
    return Path.home() / "Library" / "Logs" / "painel-mac" / "agent.log"


def setup_logging() -> Path:
    """Log em arquivo com rotação (5 x 1 MB) e no terminal."""
    path = log_file_path()
    path.parent.mkdir(parents=True, exist_ok=True)
    formatter = logging.Formatter("%(asctime)s %(levelname)s %(name)s: %(message)s")
    root = logging.getLogger()
    root.setLevel(logging.INFO)
    file_handler = logging.handlers.RotatingFileHandler(
        path, maxBytes=1024 * 1024, backupCount=5, encoding="utf-8"
    )
    file_handler.setFormatter(formatter)
    console = logging.StreamHandler()
    console.setFormatter(formatter)
    root.handlers = [file_handler, console]
    return path


def _restart_hint() -> None:
    print("Para aplicar no serviço em segundo plano, reinicie o agente:")
    print("  launchctl kickstart -k gui/$(id -u)/com.painelmac.agent")
    print("  (kickstart reinicia o serviço; -k encerra a instância atual antes;")
    print("   gui/$(id -u) é o domínio do seu usuário; o último trecho é o rótulo.)")


def _http_json(url: str, token: str | None = None, method: str = "GET") -> dict | None:
    request = urllib.request.Request(url, method=method)
    if token:
        request.add_header("Authorization", f"Bearer {token}")
    context = ssl._create_unverified_context() if url.startswith("https") else None
    try:
        with urllib.request.urlopen(request, timeout=3, context=context) as response:
            body = response.read()
            return json.loads(body) if body else {}
    except (urllib.error.URLError, OSError, ValueError):
        return None


def _base_url(port: int, tls_enabled: bool) -> str:
    scheme = "https" if tls_enabled else "http"
    return f"{scheme}://127.0.0.1:{port}"


def cmd_run(args: argparse.Namespace) -> int:
    import uvicorn

    setup_logging()
    config = load_config()
    if args.port:
        # Persiste para pair/status/clipboard (outro processo) usarem a
        # mesma porta deste agente.
        config.port = args.port
        save_config(config)
    collector = None
    if args.demo:
        from .demo import DemoCollector

        collector = DemoCollector(seed=args.demo_seed)
        print(f"Modo demonstração ligado (seed {args.demo_seed}): dados fictícios.")
    app = create_app(config=config, collector=collector)
    scheme = "https" if config.tls.enabled else "http"
    print(f"Painel Mac {__version__} em {scheme}://{local_ip()}:{config.port}/")
    print("Para parear um aparelho, rode em outro terminal: painelmac pair")
    logger.info("Agente iniciado na porta %d (demo=%s).", config.port, bool(args.demo))
    kwargs: dict = {
        "host": "0.0.0.0",
        "port": config.port,
        "log_level": "info",
    }
    if config.tls.enabled:
        from . import tls

        fingerprint = tls.ensure_certificate()
        print(f"HTTPS ligado. Fingerprint do certificado (SHA-256): {fingerprint}")
        kwargs["ssl_certfile"] = str(tls.cert_path())
        kwargs["ssl_keyfile"] = str(tls.key_path())
        kwargs["ssl_version"] = ssl.PROTOCOL_TLS_SERVER
    # uvicorn trata SIGINT/SIGTERM e o lifespan fecha WebSockets e o coletor.
    uvicorn.run(app, **kwargs)
    return 0


def cmd_pair(_args: argparse.Namespace) -> int:
    config = load_config()
    code, _expires = PairingManager().create_code()
    fingerprint = None
    if config.tls.enabled:
        from . import tls

        fingerprint = tls.ensure_certificate()
    print_pairing(code, config.port, config.machine_name, fingerprint)
    return 0


def cmd_devices(args: argparse.Namespace) -> int:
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
            config.clipboard.images.enabled = True
            save_config(config)
            print("Imagens da área de transferência LIGADAS.")
            print("Aviso: capturas de tela costumam ser ainda mais sensíveis que texto.")
            print("Elas ficam só na memória do agente e trafegam na rede local")
            print("para quem tiver um token de dispositivo válido.")
            _restart_hint()
            return 0
        config.clipboard.images.enabled = False
        save_config(config)
        print("Imagens da área de transferência DESLIGADAS (as guardadas são apagadas).")
        _restart_hint()
        return 0
    if args.action == "on":
        config.clipboard.enabled = True
        save_config(config)
        print("Histórico da área de transferência LIGADO.")
        print("Aviso: o conteúdo copiado no Mac (inclusive senhas copiadas à mão)")
        print("passará a ficar acessível, na rede local e sem criptografia, para")
        print("quem tiver um token de dispositivo válido. Itens que parecem")
        print("segredos e cópias de gerenciadores de senhas são ignorados.")
        _restart_hint()
        return 0
    if args.action == "off":
        config.clipboard.enabled = False
        save_config(config)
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
    health = _http_json(f"{_base_url(config.port, config.tls.enabled)}/api/v1/health")
    print(f"Agente em execução: {'sim' if health else 'não (ou inacessível)'}")
    return 0


def cmd_tls(args: argparse.Namespace) -> int:
    from . import tls

    config = load_config()
    if args.action == "on":
        fingerprint = tls.ensure_certificate()
        config.tls.enabled = True
        save_config(config)
        print("HTTPS LIGADO (o agente deixa de atender HTTP simples na mesma porta).")
        print(f"Fingerprint do certificado (SHA-256): {fingerprint}")
        print("O navegador mostrará o aviso de certificado autoassinado uma vez.")
        _restart_hint()
        return 0
    if args.action == "off":
        config.tls.enabled = False
        save_config(config)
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
    return 0


def cmd_status(_args: argparse.Namespace) -> int:
    config = load_config()
    health = _http_json(f"{_base_url(config.port, config.tls.enabled)}/api/v1/health")
    if health:
        print(
            f"Agente no ar: {health.get('name')} "
            f"(versão {health.get('version')}) na porta {config.port}."
        )
        return 0
    print(f"Agente não respondeu em {_base_url(config.port, config.tls.enabled)}.")
    print("Ele pode estar parado ou o Mac em repouso. Para subir: painelmac run")
    return 1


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
    print(f"HTTPS: {'ligado' if config.tls.enabled else 'desligado'}")
    print(f"Log: {log_file_path()}")
    return 0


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
    run.add_argument("--port", type=int, default=None, help="porta (padrão: a da configuração)")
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
