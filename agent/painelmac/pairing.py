"""QR code de pareamento (seção 6.8): só o código de uso único, nunca token."""

from __future__ import annotations

import ipaddress
import socket
from urllib.parse import quote


def local_ip() -> str:
    """IP local via socket UDP (sem enviar dados); alternativa 127.0.0.1.

    Sem rede (ex.: agente subiu no login antes do Wi-Fi), devolve
    loopback — quem anuncia na rede (mDNS, N11) precisa filtrar com
    ``is_announceable_ip`` e reverificar depois, nunca anunciar isso.
    """
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("10.255.255.255", 1))
        return str(sock.getsockname()[0])
    except OSError:
        return "127.0.0.1"
    finally:
        sock.close()


def is_announceable_ip(ip: str) -> bool:
    """True só para IPv4 alcançável por outro aparelho da rede local.

    Loopback (127.0.0.0/8), não especificado (0.0.0.0) e link-local
    (169.254.0.0/16, DHCP ainda não respondeu) não são anunciáveis.
    """
    try:
        address = ipaddress.ip_address(ip)
    except ValueError:
        return False
    return (
        isinstance(address, ipaddress.IPv4Address)
        and not address.is_loopback
        and not address.is_unspecified
        and not address.is_link_local
    )


def pair_url(
    host: str,
    port: int,
    code: str,
    name: str,
    tls_fingerprint: str | None = None,
) -> str:
    url = (
        f"painelmac://pair?host={quote(host, safe='')}&port={port}"
        f"&code={quote(code, safe='')}&name={quote(name, safe='')}"
    )
    if tls_fingerprint:
        url += f"&tls=1&fp={quote(tls_fingerprint, safe='')}"
    return url


def print_pairing(
    code: str,
    port: int,
    machine_name: str,
    tls_fingerprint: str | None = None,
    validity_label: str = "5 minutos",
) -> str:
    """Imprime endereço, código, validade e QR em ASCII; devolve a URL."""
    host = local_ip()
    url = pair_url(host, port, code, machine_name, tls_fingerprint)
    scheme = "https" if tls_fingerprint else "http"
    print(f"Painel Mac: {machine_name}")
    print(f"Endereço: {scheme}://{host}:{port}/  (painel web)")
    print(f"Código de pareamento: {code}")
    print(f"Validade: {validity_label}, uso único. Não compartilhe foto desta tela.")
    if tls_fingerprint:
        print(f"Fingerprint do certificado (SHA-256): {tls_fingerprint}")
    print(f"URL do QR: {url}")
    try:
        import qrcode

        qr = qrcode.QRCode(border=1)
        qr.add_data(url)
        qr.make(fit=True)
        qr.print_ascii(invert=True)
    except Exception:
        print("(QR indisponível; digite o código manualmente no app ou no painel web.)")
    return url
