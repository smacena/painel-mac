"""Testes de segurança (seção 13.1): hash, tempo constante, rate limit."""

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
    ip = "192.168.1.50"
    for index in range(9):
        assert limiter.record_failure(ip, now=1000.0 + index) is False
        assert not limiter.is_blocked(ip, now=1000.0 + index)
    assert limiter.record_failure(ip, now=1010.0) is True
    assert limiter.is_blocked(ip, now=1011.0)
    assert limiter.is_blocked(ip, now=1010.0 + 299)
    assert not limiter.is_blocked(ip, now=1010.0 + 301)


def test_rate_limit_window_slides():
    limiter = RateLimiter()
    ip = "192.168.1.51"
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
