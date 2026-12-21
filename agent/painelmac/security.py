"""Limite de tentativas e comparação de tokens (seções 7.8 e 9)."""

from __future__ import annotations

import hashlib
import secrets
import threading
import time
from collections import deque

MAX_FAILURES = 10
FAILURE_WINDOW_SECONDS = 60.0
BLOCK_SECONDS = 300.0


def hash_token(token: str) -> str:
    """SHA-256 hexadecimal do token (o token em claro nunca é gravado).

    ``surrogatepass``: código/token com surrogate solto (JSON
    ``"\\ud800"``) hasheia sem explodir — só não casa com nada (401).
    """
    return hashlib.sha256(token.encode("utf-8", "surrogatepass")).hexdigest()


def token_matches(token: str, stored_hash: str) -> bool:
    """Comparação em tempo constante entre o hash recebido e o guardado."""
    return secrets.compare_digest(hash_token(token), stored_hash)


class RateLimiter:
    """10 tokens/códigos inválidos em 1 min bloqueiam o IP por 5 min.

    Poda barata: cada chamada poda só o IP tocado; a varredura completa é
    amortizada (no máximo 1x/min, ou quando o teto de entradas é atingido)
    e há teto de entradas com despejo das mais antigas — um flood de IPs
    distintos não faz cada chamada custar O(N) nem vaza memória.
    """

    MAX_ENTRIES = 4096
    SWEEP_INTERVAL_SECONDS = 60.0

    def __init__(
        self,
        max_failures: int = MAX_FAILURES,
        window_seconds: float = FAILURE_WINDOW_SECONDS,
        block_seconds: float = BLOCK_SECONDS,
        max_entries: int = MAX_ENTRIES,
    ) -> None:
        self.max_failures = max_failures
        self.window_seconds = window_seconds
        self.block_seconds = block_seconds
        self.max_entries = max(1, max_entries)
        self._failures: dict[str, deque[float]] = {}
        self._blocked_until: dict[str, float] = {}
        self._lock = threading.Lock()
        self._last_sweep: float | None = None

    def _prune_ip_locked(self, ip: str, moment: float) -> None:
        until = self._blocked_until.get(ip)
        if until is not None and until <= moment:
            del self._blocked_until[ip]
        failures = self._failures.get(ip)
        if failures is not None:
            cutoff = moment - self.window_seconds
            while failures and failures[0] < cutoff:
                failures.popleft()
            if not failures:
                del self._failures[ip]

    def _sweep_locked(self, moment: float) -> None:
        self._last_sweep = moment
        for ip in list(self._blocked_until):
            if self._blocked_until[ip] <= moment:
                del self._blocked_until[ip]
        cutoff = moment - self.window_seconds
        for ip in list(self._failures):
            failures = self._failures[ip]
            while failures and failures[0] < cutoff:
                failures.popleft()
            if not failures:
                del self._failures[ip]
        # Teto duro: despeja em lote (até 90% do teto) as falhas mais
        # antigas e os bloqueios que vencem antes, para amortizar o custo.
        if len(self._failures) > self.max_entries:
            target = max(1, int(self.max_entries * 0.9))
            by_age = sorted(self._failures, key=lambda ip: self._failures[ip][-1])
            for ip in by_age[: len(self._failures) - target]:
                del self._failures[ip]
        if len(self._blocked_until) > self.max_entries:
            target = max(1, int(self.max_entries * 0.9))
            by_expiry = sorted(self._blocked_until, key=lambda ip: self._blocked_until[ip])
            for ip in by_expiry[: len(self._blocked_until) - target]:
                del self._blocked_until[ip]

    def _maybe_sweep_locked(self, moment: float) -> None:
        if (
            self._last_sweep is None
            or moment - self._last_sweep >= self.SWEEP_INTERVAL_SECONDS
            or len(self._failures) > self.max_entries
            or len(self._blocked_until) > self.max_entries
        ):
            self._sweep_locked(moment)

    def is_blocked(self, ip: str, now: float | None = None) -> bool:
        moment = time.time() if now is None else now
        with self._lock:
            self._prune_ip_locked(ip, moment)
            self._maybe_sweep_locked(moment)
            return self._blocked_until.get(ip, 0.0) > moment

    def record_failure(self, ip: str, now: float | None = None) -> bool:
        """Registra uma falha; devolve True se o IP ficou bloqueado."""
        moment = time.time() if now is None else now
        with self._lock:
            self._prune_ip_locked(ip, moment)
            self._maybe_sweep_locked(moment)
            failures = self._failures.setdefault(ip, deque())
            failures.append(moment)
            if len(self._failures) > self.max_entries:
                self._sweep_locked(moment)
                failures = self._failures.setdefault(ip, deque([moment]))
            if len(failures) >= self.max_failures:
                self._blocked_until[ip] = moment + self.block_seconds
                self._failures.pop(ip, None)
                if len(self._blocked_until) > self.max_entries:
                    self._sweep_locked(moment)
                return True
            return False

    def record_success(self, ip: str, now: float | None = None) -> None:
        """Sucesso NÃO zera as falhas recentes (só poda as antigas).

        Zerar permitiria a um atacante intercalar um acerto para nunca
        atingir o limite; as falhas saem sozinhas ao fim da janela.
        """
        moment = time.time() if now is None else now
        with self._lock:
            self._prune_ip_locked(ip, moment)
            self._maybe_sweep_locked(moment)
