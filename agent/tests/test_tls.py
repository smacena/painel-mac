"""Testes do TLS opcional com certificado autoassinado (tls.py)."""

import logging
import os
import stat
import threading
from datetime import UTC, datetime, timedelta

# ------------------------------------------- regressões das auditorias
# (movidas de test_regressions*.py, reagrupadas por módulo — A14)


# --------------------------------------------------------------- item 22
def test_tls_corrupt_or_mismatched_regenerates(tmp_path):
    from painelmac import tls

    first = tls.ensure_certificate(tmp_path)
    assert tls.ensure_certificate(tmp_path) == first
    tls.cert_path(tmp_path).write_bytes(b"lixo")
    assert tls.fingerprint(tmp_path) is None
    second = tls.ensure_certificate(tmp_path)
    assert second != first
    other = tmp_path / "outro"
    other.mkdir()
    tls.generate_certificate(other)
    tls.key_path(tmp_path).write_bytes(tls.key_path(other).read_bytes())
    third = tls.ensure_certificate(tmp_path)
    assert third != second
    assert tls.fingerprint(tmp_path) == third


# --------------------------------------------------------------- item 12
def test_tls_concurrent_ensure_rsa_regen_perms_hostname(tmp_path):
    from painelmac import tls

    results = []
    threads = [
        threading.Thread(target=lambda: results.append(tls.ensure_certificate(tmp_path)))
        for _ in range(4)
    ]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    assert len(set(results)) == 1  # um par só, sem desencontro
    os.chmod(tls.key_path(tmp_path), 0o644)
    os.chmod(tls.tls_dir(tmp_path), 0o755)
    assert tls.ensure_certificate(tmp_path) == results[0]
    assert stat.S_IMODE(tls.key_path(tmp_path).stat().st_mode) == 0o600
    assert stat.S_IMODE(tls.tls_dir(tmp_path).stat().st_mode) == 0o700

    # Par RSA válido é regenerado para EC P-256.
    from datetime import UTC, datetime, timedelta

    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    from cryptography.x509.oid import NameOID

    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "rsa.local")])
    cert = (
        x509.CertificateBuilder().subject_name(name).issuer_name(name)
        .public_key(key.public_key()).serial_number(x509.random_serial_number())
        .not_valid_before(datetime.now(UTC) - timedelta(days=1))
        .not_valid_after(datetime.now(UTC) + timedelta(days=30))
        .sign(key, hashes.SHA256())
    )
    tls.cert_path(tmp_path).write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    tls.key_path(tmp_path).write_bytes(key.private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ))
    regenerated = tls.ensure_certificate(tmp_path)
    assert regenerated != cert.fingerprint(hashes.SHA256()).hex().upper()

    assert tls.sanitize_hostname_label("Mac do Exemplo!!!.local") == "mac-do-exemplo"
    long_label = tls.sanitize_hostname_label("a" * 200)
    assert len(long_label) <= 57
    assert tls.sanitize_hostname_label("...") == "painel-mac"
    other = tmp_path / "outro"
    tls.generate_certificate(other, hostname="Host Muito Longo " + "x" * 100)
    assert tls.fingerprint(other)


# --------------------------------------------------------------- N17
def _write_ec_pair(base, not_after):
    """Par EC P-256 válido com expiração escolhida; devolve fingerprint."""
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID

    from painelmac import tls

    tls.tls_dir(base).mkdir(parents=True, exist_ok=True)
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "teste.local")])
    cert = (
        x509.CertificateBuilder().subject_name(name).issuer_name(name)
        .public_key(key.public_key()).serial_number(x509.random_serial_number())
        .not_valid_before(
            min(datetime.now(UTC), not_after) - timedelta(days=1)
        )
        .not_valid_after(not_after)
        .sign(key, hashes.SHA256())
    )
    tls.cert_path(base).write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    tls.key_path(base).write_bytes(key.private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ))
    return cert.fingerprint(hashes.SHA256()).hex().upper()


def test_expiry_warning_30_days_before_and_not_before(tmp_path):
    from painelmac import tls

    assert tls.expiry_warning(tmp_path) is None  # sem certificado
    assert tls.certificate_not_after(tmp_path) is None
    _write_ec_pair(tmp_path, datetime.now(UTC) + timedelta(days=90))
    not_after = tls.certificate_not_after(tmp_path)
    assert not_after is not None
    # 31 dias antes: silêncio. 30 e 10 dias antes: aviso com consequência.
    assert tls.expiry_warning(
        tmp_path, now=not_after - timedelta(days=31)
    ) is None
    warning = tls.expiry_warning(tmp_path, now=not_after - timedelta(days=30))
    assert warning is not None and "expira em 30 dia(s)" in warning
    assert "parear de novo" in warning
    warning = tls.expiry_warning(tmp_path, now=not_after - timedelta(days=10))
    assert warning is not None and "expira em 10 dia(s)" in warning
    # Já expirado: aviso diz que expirou.
    warning = tls.expiry_warning(tmp_path, now=not_after + timedelta(days=2))
    assert warning is not None and "expirado" in warning


def test_ensure_warns_but_keeps_fingerprint_when_expiring_soon(tmp_path, caplog):
    from painelmac import tls

    fingerprint = _write_ec_pair(
        tmp_path, datetime.now(UTC) + timedelta(days=10)
    )
    with caplog.at_level(logging.WARNING, logger="painelmac.tls"):
        # Não regera antes da hora: fingerprint/pareamento intactos.
        assert tls.ensure_certificate(tmp_path) == fingerprint
    assert "expira em" in caplog.text
    assert "parear de novo" in caplog.text


def test_regeneration_logs_clear_warning(tmp_path, caplog):
    from painelmac import tls

    old = _write_ec_pair(tmp_path, datetime.now(UTC) - timedelta(days=1))
    with caplog.at_level(logging.WARNING, logger="painelmac.tls"):
        new = tls.ensure_certificate(tmp_path)
    assert new != old
    assert "regenerando" in caplog.text
    assert "Novo certificado TLS gerado" in caplog.text
    assert new in caplog.text
    assert "parear de novo" in caplog.text
    # Certificado novo (825 dias): sem aviso de expiração.
    assert tls.expiry_warning(tmp_path) is None
