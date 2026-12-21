"""HTTPS opcional (seção 9.1): certificado autoassinado EC P-256, 825 dias."""

from __future__ import annotations

import contextlib
import hashlib
import ipaddress
import logging
import os
import re
import socket
from datetime import UTC, datetime, timedelta
from pathlib import Path

from .config import file_lock, fsync_dir, home_dir

logger = logging.getLogger("painelmac.tls")


def tls_dir(base: Path | None = None) -> Path:
    return (base or home_dir()) / "tls"


def cert_path(base: Path | None = None) -> Path:
    return tls_dir(base) / "cert.pem"


def key_path(base: Path | None = None) -> Path:
    return tls_dir(base) / "key.pem"


def fingerprint(base: Path | None = None) -> str | None:
    """SHA-256 do certificado (hex maiúsculo, sem dois-pontos) ou ``None``.

    Certificado corrompido devolve ``None`` em vez de derrubar quem chama.
    """
    path = cert_path(base)
    try:
        if not path.exists() or path.stat().st_size > 64 * 1024:
            return None
    except OSError:
        return None
    try:
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes

        cert = x509.load_pem_x509_certificate(path.read_bytes())
        return cert.fingerprint(hashes.SHA256()).hex().upper()
    except Exception:
        return None


def fingerprint_of_der(der_bytes: bytes) -> str:
    return hashlib.sha256(der_bytes).hexdigest().upper()


def _pair_is_valid(base: Path | None) -> bool:
    """Par EC P-256 que parseia, casa e está dentro da validade."""
    try:
        from cryptography import x509
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric import ec

        if cert_path(base).stat().st_size > 64 * 1024 or (
            key_path(base).stat().st_size > 64 * 1024
        ):
            return False
        cert = x509.load_pem_x509_certificate(cert_path(base).read_bytes())
        key = serialization.load_pem_private_key(
            key_path(base).read_bytes(), password=None
        )
        if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(
            key.curve, ec.SECP256R1
        ):
            return False
        cert_key = cert.public_key()
        if not isinstance(cert_key, ec.EllipticCurvePublicKey) or not isinstance(
            cert_key.curve, ec.SECP256R1
        ):
            return False
        cert_public = cert.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo,
        )
        key_public = key.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo,
        )
        if cert_public != key_public:
            return False
        now = datetime.now(UTC)
        not_before = getattr(cert, "not_valid_before_utc", None)
        if not_before is None:
            not_before = cert.not_valid_before.replace(tzinfo=UTC)
        not_after = getattr(cert, "not_valid_after_utc", None)
        if not_after is None:
            not_after = cert.not_valid_after.replace(tzinfo=UTC)
        return not_before <= now <= not_after
    except Exception:
        return False


def _ensure_tls_dir(base: Path | None) -> Path:
    directory = tls_dir(base)
    directory.mkdir(parents=True, exist_ok=True)
    with contextlib.suppress(OSError):
        os.chmod(directory, 0o700)
    return directory


def _fix_permissions(base: Path | None) -> None:
    _ensure_tls_dir(base)
    for path in (cert_path(base), key_path(base)):
        with contextlib.suppress(OSError):
            if path.exists():
                os.chmod(path, 0o600)


def ensure_certificate(base: Path | None = None, hostname: str | None = None) -> str:
    """Devolve o fingerprint, gerando/regenerando se preciso.

    Par ausente, corrompido, desencontrado, expirado ou fora do EC P-256 é
    regenerado com aviso (aparelhos precisarão confirmar o novo
    fingerprint). Tudo sob trava entre processos: duas gerações
    concorrentes não produzem par desencontrado.
    """
    _ensure_tls_dir(base)
    with file_lock(cert_path(base)):
        if cert_path(base).exists() or key_path(base).exists():
            if _pair_is_valid(base):
                existing = fingerprint(base)
                if existing:
                    _fix_permissions(base)
                    return existing
            logger.warning(
                "Certificado TLS inválido, desencontrado ou expirado; regenerando."
            )
        try:
            return generate_certificate(base, hostname)
        except Exception as exc:
            raise RuntimeError(
                "Não foi possível gerar o certificado TLS; verifique a pasta "
                f"{tls_dir(base)} e tente 'painelmac tls regen'."
            ) from exc


def sanitize_hostname_label(hostname: str) -> str:
    """Label DNS seguro: minúsculas, [a-z0-9-], sem hífen nas pontas.

    Teto de 57: ``<label>.local`` precisa caber no CN (64) e no label
    DNS (63 bytes).
    """
    label = re.sub(r"[^a-z0-9-]", "-", hostname.split(".")[0].lower())
    label = re.sub(r"-{2,}", "-", label).strip("-")[:57].strip("-")
    return label or "painel-mac"


def generate_certificate(base: Path | None = None, hostname: str | None = None) -> str:
    """Gera (ou regenera) chave EC P-256 e certificado autoassinado de 825 dias."""
    _ensure_tls_dir(base)
    with file_lock(cert_path(base)):
        return _generate_certificate_locked(base, hostname)


def _generate_certificate_locked(
    base: Path | None = None, hostname: str | None = None
) -> str:
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID

    host = sanitize_hostname_label(hostname or socket.gethostname())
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
    _write_pair(cert_path(base), cert_pem, key_path(base), key_pem)
    return cert.fingerprint(hashes.SHA256()).hex().upper()


def _write_pair(cert_file: Path, cert_pem: bytes, key_file: Path, key_pem: bytes) -> None:
    """Escreve o par o mais atomicamente possível.

    Os dois arquivos novos são gravados (tmp único + fsync) antes de
    qualquer troca; depois os dois ``os.replace`` acontecem em sequência
    e o diretório é sincronizado. A janela de par desencontrado fica
    reduzida ao intervalo entre os dois replaces — e ``ensure_certificate``
    detecta e regenera se uma queda acontecer bem ali.
    """
    import tempfile

    tmps: list[Path] = []
    try:
        staged: list[tuple[Path, Path]] = []
        for target, data in ((cert_file, cert_pem), (key_file, key_pem)):
            fd, tmp_name = tempfile.mkstemp(
                dir=target.parent, prefix=target.name + ".", suffix=".tmp"
            )
            tmp = Path(tmp_name)
            tmps.append(tmp)
            os.fchmod(fd, 0o600)
            with os.fdopen(fd, "wb") as handle:
                handle.write(data)
                handle.flush()
                os.fsync(handle.fileno())
            staged.append((tmp, target))
        for tmp, target in staged:
            os.replace(tmp, target)
            tmps.remove(tmp)
            with contextlib.suppress(OSError):
                os.chmod(target, 0o600)
        fsync_dir(cert_file.parent)
    finally:
        for tmp in tmps:
            tmp.unlink(missing_ok=True)
