"""Limite de tentativas e comparação de tokens (seções 7.8 e 9)."""

from __future__ import annotations

import hashlib
import secrets
import threading
import time
from collections import defaultdict, deque

MAX_FAILURES = 10
FAILURE_WINDOW_SECONDS = 60.0
BLOCK_SECONDS = 300.0


def hash_token(token: str) -> str:
    """SHA-256 hexadecimal do token (o token em claro nunca é gravado)."""
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def token_matches(token: str, stored_hash: str) -> bool:
    """Comparação em tempo constante entre o hash recebido e o guardado."""
    return secrets.compare_digest(hash_token(token), stored_hash)


class RateLimiter:
    """10 tokens/códigos inválidos em 1 min bloqueiam o IP por 5 min."""

    def __init__(
        self,
        max_failures: int = MAX_FAILURES,
        window_seconds: float = FAILURE_WINDOW_SECONDS,
        block_seconds: float = BLOCK_SECONDS,
    ) -> None:
        self.max_failures = max_failures
        self.window_seconds = window_seconds
        self.block_seconds = block_seconds
        self._failures: dict[str, deque[float]] = defaultdict(deque)
        self._blocked_until: dict[str, float] = {}
        self._lock = threading.Lock()

    def is_blocked(self, ip: str, now: float | None = None) -> bool:
        moment = time.time() if now is None else now
        with self._lock:
            return self._blocked_until.get(ip, 0.0) > moment

    def record_failure(self, ip: str, now: float | None = None) -> bool:
        """Registra uma falha; devolve True se o IP ficou bloqueado."""
        moment = time.time() if now is None else now
        with self._lock:
            failures = self._failures[ip]
            failures.append(moment)
            while failures and failures[0] < moment - self.window_seconds:
                failures.popleft()
            if len(failures) >= self.max_failures:
                self._blocked_until[ip] = moment + self.block_seconds
                failures.clear()
                return True
            return False

    def record_success(self, ip: str) -> None:
        with self._lock:
            self._failures.pop(ip, None)
