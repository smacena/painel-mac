"""Testes de segurança (seção 13.1): hash, tempo constante, rate limit."""

from pathlib import Path

from painelmac.security import RateLimiter, hash_token, token_matches


def test_hash_and_match():
    token = "segredo-de-teste"
    stored = hash_token(token)
    assert stored != token
    assert len(stored) == 64
    assert token_matches(token, stored)
    assert not token_matches("outro", stored)
    assert not token_matches("", stored)


def test_rate_limit_10_per_minute_blocks_5_minutes():
    limiter = RateLimiter()
    ip = "192.0.2.50"
    for index in range(9):
        assert limiter.record_failure(ip, now=1000.0 + index) is False
        assert not limiter.is_blocked(ip, now=1000.0 + index)
    assert limiter.record_failure(ip, now=1010.0) is True
    assert limiter.is_blocked(ip, now=1011.0)
    assert limiter.is_blocked(ip, now=1010.0 + 299)
    assert not limiter.is_blocked(ip, now=1010.0 + 301)


def test_rate_limit_window_slides():
    limiter = RateLimiter()
    ip = "192.0.2.51"
    for index in range(9):
        limiter.record_failure(ip, now=1000.0 + index)
    # Falhas antigas saem da janela de 1 minuto.
    assert limiter.record_failure(ip, now=1200.0) is False
    assert not limiter.is_blocked(ip, now=1200.0)


def test_rate_limit_per_ip_and_success_does_not_reset():
    """Sucesso não zera falhas recentes (item 21 da auditoria)."""
    limiter = RateLimiter()
    for index in range(9):
        limiter.record_failure("10.0.0.1", now=1000.0 + index)
    limiter.record_success("10.0.0.1", now=1009.0)
    # A 10ª falha na janela bloqueia, mesmo após o sucesso.
    assert limiter.record_failure("10.0.0.1", now=1010.0) is True
    assert limiter.is_blocked("10.0.0.1", now=1010.0)
    assert not limiter.is_blocked("10.0.0.2", now=1010.0)


# ------------------------------------------- regressões das auditorias
# (movidas de test_regressions*.py, reagrupadas por módulo — A14)


# --------------------------------------------------------------- item 21
def test_rate_limiter_prunes_old_entries():
    limiter = RateLimiter()
    for index in range(5):
        limiter.record_failure(f"10.0.0.{index}", now=1000.0)
    limiter.record_failure("10.0.0.99", now=1000.0 + 3600)
    assert set(limiter._failures) == {"10.0.0.99"}


# --------------------------------------------------------------- item 8
def test_rate_limiter_amortized_prune_and_cap():
    limiter = RateLimiter(window_seconds=10.0, max_entries=10)
    limiter.record_failure("10.0.0.1", now=1000.0)
    limiter.record_failure("10.0.0.2", now=1030.0)
    # Sem varredura O(N) a cada chamada: entrada expirada segue até o sweep.
    assert "10.0.0.1" in limiter._failures
    limiter.record_failure("10.0.0.3", now=1061.0)  # sweep amortizado
    assert set(limiter._failures) == {"10.0.0.3"}
    capped = RateLimiter(max_entries=10)
    for index in range(50):
        capped.record_failure(f"192.168.0.{index}", now=2000.0 + index * 0.01)
    assert len(capped._failures) <= 10


def test_no_imagemath_usage() -> None:
    """CVE-2026-137940 é do ImageMath do Pillow; o projeto não pode usá-lo
    enquanto o pip-audit ignora esse CVE sem correção publicada."""
    root = Path(__file__).resolve().parents[2]
    offenders = [
        str(path.relative_to(root))
        for base in (root / "agent" / "painelmac", root / "macos-app")
        for path in base.rglob("*.py")
        if "ImageMath" in path.read_text(encoding="utf-8")
    ]
    assert offenders == []
