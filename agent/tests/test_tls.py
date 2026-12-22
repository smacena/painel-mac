"""Testes do TLS opcional com certificado autoassinado (tls.py)."""

import os
import stat
import threading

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
