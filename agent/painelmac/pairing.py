"""QR code de pareamento (seção 6.8): só o código de uso único, nunca token."""

from __future__ import annotations

import ipaddress
import re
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


def local_hostname(hostname: str | None = None) -> str:
    """Nome mDNS ``<label>.local`` deste Mac (o mesmo do anúncio/certificado).

    Deriva do hostname do sistema, não do nome configurado da máquina:
    é esse nome que o Bonjour resolve quando a rede voltar.
    """
    raw = hostname if hostname is not None else socket.gethostname()
    label = re.sub(r"[^a-z0-9-]", "-", raw.split(".")[0].lower())
    label = re.sub(r"-{2,}", "-", label).strip("-")[:63].strip("-")
    return f"{label or 'painel-mac'}.local"


def pairing_host() -> tuple[str, bool]:
    """``(host, tem_rede_local)`` para o QR/endereço de pareamento (R7-6).

    Com IP anunciável, o host é o IP (como antes). Sem rede, nunca
    127.0.0.1 — outro aparelho apontaria para si mesmo — e sim o nome
    ``.local``, que passa a resolver quando o Wi-Fi voltar. O formato
    de pareamento não muda; só o valor do host.
    """
    ip = local_ip()
    if is_announceable_ip(ip):
        return ip, True
    return local_hostname(), False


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
    """Imprime endereço, código, validade e QR em ASCII; devolve a URL.

    Sem rede local (R7-6), avisa e o QR/endereço usam o nome
    ``.local`` em vez de 127.0.0.1: o código continua válido, mas o
    aparelho só alcança o Mac quando a rede voltar.
    """
    host, has_network = pairing_host()
    url = pair_url(host, port, code, machine_name, tls_fingerprint)
    scheme = "https" if tls_fingerprint else "http"
    print(f"Painel Mac: {machine_name}")
    if not has_network:
        print("Aviso: Mac sem rede local — o QR usa o nome .local e o")
        print("pareamento só funciona quando o Wi-Fi/cabo voltar.")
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
