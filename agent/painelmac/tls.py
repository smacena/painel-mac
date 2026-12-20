"""HTTPS opcional (seção 9.1): certificado autoassinado EC P-256, 825 dias."""

from __future__ import annotations

import contextlib
import hashlib
import ipaddress
import os
import socket
from datetime import UTC, datetime, timedelta
from pathlib import Path

from .config import home_dir


def tls_dir(base: Path | None = None) -> Path:
    return (base or home_dir()) / "tls"


def cert_path(base: Path | None = None) -> Path:
    return tls_dir(base) / "cert.pem"


def key_path(base: Path | None = None) -> Path:
    return tls_dir(base) / "key.pem"


def fingerprint(base: Path | None = None) -> str | None:
    """SHA-256 do certificado (hex maiúsculo, sem dois-pontos) ou ``None``."""
    path = cert_path(base)
    if not path.exists():
        return None
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes

    cert = x509.load_pem_x509_certificate(path.read_bytes())
    return cert.fingerprint(hashes.SHA256()).hex().upper()


def fingerprint_of_der(der_bytes: bytes) -> str:
    return hashlib.sha256(der_bytes).hexdigest().upper()


def ensure_certificate(base: Path | None = None, hostname: str | None = None) -> str:
    """Gera o certificado se não existir; devolve o fingerprint SHA-256."""
    existing = fingerprint(base)
    if existing and key_path(base).exists():
        return existing
    return generate_certificate(base, hostname)


def generate_certificate(base: Path | None = None, hostname: str | None = None) -> str:
    """Gera (ou regenera) chave EC P-256 e certificado autoassinado de 825 dias."""
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID

    directory = tls_dir(base)
    directory.mkdir(parents=True, exist_ok=True)
    with contextlib.suppress(OSError):
        os.chmod(directory, 0o700)
    host = (hostname or socket.gethostname()).split(".")[0]
    key = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, f"{host}.local")])
    now = datetime.now(UTC)
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(days=1))
        .not_valid_after(now + timedelta(days=825))
        .add_extension(
            x509.SubjectAlternativeName(
                [
                    x509.DNSName(f"{host}.local"),
                    x509.DNSName("localhost"),
                    x509.IPAddress(ipaddress.ip_address("127.0.0.1")),
                ]
            ),
            critical=False,
        )
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .sign(key, hashes.SHA256())
    )
    cert_pem = cert.public_bytes(serialization.Encoding.PEM)
    key_pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )
    _write_private(cert_path(base), cert_pem)
    _write_private(key_path(base), key_pem)
    return cert.fingerprint(hashes.SHA256()).hex().upper()


def _write_private(path: Path, data: bytes) -> None:
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "wb") as handle:
        handle.write(data)
    with contextlib.suppress(OSError):
        os.chmod(path, 0o600)
