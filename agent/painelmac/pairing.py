"""QR code de pareamento (seção 6.8): só o código de uso único, nunca token."""

from __future__ import annotations

import socket
from urllib.parse import quote


def local_ip() -> str:
    """IP local via socket UDP (sem enviar dados); alternativa 127.0.0.1."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("10.255.255.255", 1))
        return str(sock.getsockname()[0])
    except OSError:
        return "127.0.0.1"
    finally:
        sock.close()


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
