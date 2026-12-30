"""Regressões N2/N3 da auditoria v2: filtro de segredos do clipboard.

N2: caminho, nome de arquivo e URL sem credencial não são segredo para a
heurística de token, e o status mostra o contador de ignorados.
N3: CPF válido, cartão Luhn e hex longo com contexto/terminal são
ignorados; numérico inválido e hash de commit solto entram.
"""

import argparse
import json
import os
import stat
from pathlib import Path

import pytest

from painelmac.__main__ import cmd_clipboard
from painelmac.clipboard import (
    ClipboardMonitor,
    ClipboardStore,
    increment_ignored_secret_count,
    looks_like_secret,
    read_ignored_secret_count,
)
from painelmac.config import ClipboardConfig

COMMIT_HASH = "abcdef0123456789abcdef0123456789abcdef01"  # 40 hex

# R7-2: casos compartilhados com o Android (contracts/secret_cases.json).
# Segredos falsos vão em "parts" e o teste concatena: nenhum padrão
# completo existe literal no repositório (secret scanning do GitHub).
SECRET_CASES = json.loads(
    (Path(__file__).resolve().parents[2] / "contracts" / "secret_cases.json")
    .read_text(encoding="utf-8")
)["cases"]


class FakeReader:
    """Leitor falso mínimo (sem macOS), com origem configurável."""

    def __init__(self):
        self._count = 0
        self._text = None
        self.app_name = "Safari"
        self.bundle_id = "com.apple.Safari"

    def copy_text(self, text):
        self._count += 1
        self._text = text

    def change_count(self):
        return self._count

    def types(self):
        return ["public.utf8-plain-text"]

    def read_text(self):
        return self._text

    def read_image(self):
        return None

    def frontmost_app(self):
        return self.app_name, self.bundle_id

    def access_behavior(self):
        return "unknown"

    def update_config(self, config):
        pass


def make_monitor():
    cfg = ClipboardConfig(enabled=True)
    reader = FakeReader()
    store = ClipboardStore(cfg)
    monitor = ClipboardMonitor(reader, cfg, store)
    monitor._last_change = 0
    return reader, store, monitor


# ------------------------------------------------- R7-2/R7-4/R7-5 casos
def test_secret_cases_file_is_well_formed():
    ids = [case["id"] for case in SECRET_CASES]
    assert len(ids) == len(set(ids))  # ids únicos
    assert len(SECRET_CASES) >= 50
    for case in SECRET_CASES:
        # Texto em "text" OU em "parts" (concatenadas), nunca os dois.
        assert ("text" in case) != ("parts" in case), case["id"]
        if "parts" in case:
            assert len(case["parts"]) >= 2, case["id"]
            assert all(isinstance(part, str) and part for part in case["parts"])
        assert isinstance(case["secret"], bool), case["id"]
        if case.get("source_dependent"):
            # Dependente de origem: precisa dizer de onde veio a cópia
            # (é o que o Android pula e o agente usa).
            assert case.get("source_app") or case.get("source_bundle_id")


@pytest.mark.parametrize(
    "case", SECRET_CASES, ids=[case["id"] for case in SECRET_CASES]
)
def test_shared_secret_cases(case):
    text = case["text"] if "text" in case else "".join(case["parts"])
    assert looks_like_secret(
        text,
        source_app=case.get("source_app"),
        source_bundle_id=case.get("source_bundle_id"),
    ) is case["secret"]


# --------------------------------------------------------------------- N2
@pytest.mark.parametrize(
    "normal",
    [
        "/Users/a/Documents/Relatorio2026_final-v2.pdf",
        "~/projetos/app-v2/README.md",
        "/Users/sandro/Documentos/Relatorio2026-final-v2",  # caminho sem extensão
        "~/Documentos2026",
        "Relatorio2026_final-v2.pdf",  # nome de arquivo solto
        "backup-fotos2026.tar.gz",
        "planilha-orcamento2026.xlsx",
        "https://exemplo.com/artigo-2026?ref=abc123def456",
        "www.exemplo.com/artigo-2026-final",
    ],
)
def test_paths_filenames_and_benign_urls_enter(normal):
    assert looks_like_secret(normal) is False
    reader, store, monitor = make_monitor()
    reader.copy_text(normal)
    assert monitor.poll_once(now=1000.0) is not None
    assert store.count() == 1
    assert monitor.ignored_secret_count == 0


@pytest.mark.parametrize(
    "secret",
    [
        # Prefixos/padrões conhecidos continuam bloqueados (intactos).
        "sk-a" + "bc123def456ghi789jkl012",
        "ghp_" + "abc123def456ghi789jkl012mno345",
        "AIza" + "SyA1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6",  # formato Google
        "sk_" + "live_abc123def456ghi789jkl012",  # Stripe
        "npm_" + "abc123def456ghi789jkl012mno345pqr678",
        "Auth" + "orization: Bearer abc123def456ghi789",
        "API_" + "KEY=abc123def456ghi789",
        "http" + "s://usuario:segredo123@exemplo.com/x",  # URL com senha
        "http" + "s://exemplo.com/cb?token=abc123def456ghi789jkl",
        "http" + "s://exemplo.com/x?auth=abc123def456ghi789jkl",
        "http" + "s://exemplo.com/x?key=abc123def456ghi789jkl",
        "http" + "s://exemplo.com/x?password=segredo123",
        "aB3d" + "E5gH7jK9mN1pQ3rS5t",  # token gerado, sem cara de arquivo
        "/Use" + "rs/a/Documents/token=abc123def456ghi789",  # caminho não salva
    ],
)
def test_known_secrets_still_blocked(secret):
    assert looks_like_secret(secret) is True


def test_short_sensitive_query_value_still_passes():
    # Comportamento anterior preservado: valor curto demais para ser
    # credencial não bloqueia a URL.
    assert looks_like_secret("https://exemplo.com/x?token=abc12") is False


# --------------------------------------------------------------------- N3
@pytest.mark.parametrize(
    "secret",
    [
        "123.456.789-09",  # CPF formatado válido
        "12345678909",  # CPF só dígitos
        "meu CPF é 123.456.789-09, anota aí",
        "4111 1111 1111 1111",  # cartão de teste, espaços
        "4111-1111-1111-1111",  # hífens
        "4111111111111111",  # contínuo
        "378282246310005",  # 15 dígitos, Luhn válido
        "cartão 4111 1111 1111 1111 para a compra",
    ],
)
def test_valid_cpf_and_card_ignored(secret):
    assert looks_like_secret(secret) is True
    reader, store, monitor = make_monitor()
    reader.copy_text(secret)
    assert monitor.poll_once(now=1000.0) is None
    assert store.count() == 0


@pytest.mark.parametrize(
    "normal",
    [
        "123.456.789-00",  # dígito verificador inválido
        "12345678900",
        "111.111.111-11",  # repetido não é CPF válido
        "4111 1111 1111 1112",  # Luhn inválido
        "4111111111111112",
        "+55 11 98765-4321",  # telefone não é cartão
    ],
)
def test_invalid_numeric_sequences_enter(normal):
    assert looks_like_secret(normal) is False
    reader, _store, monitor = make_monitor()
    reader.copy_text(normal)
    assert monitor.poll_once(now=1000.0) is not None


def test_commit_hash_without_context_enters():
    assert looks_like_secret(COMMIT_HASH) is False
    assert looks_like_secret(f"commit {COMMIT_HASH} ok") is False
    assert looks_like_secret(
        COMMIT_HASH, source_app="Safari", source_bundle_id="com.apple.Safari"
    ) is False
    reader, store, monitor = make_monitor()  # origem: Safari (navegador)
    reader.copy_text(COMMIT_HASH)
    assert monitor.poll_once(now=1000.0) is not None
    assert store.count() == 1


def test_hex_with_secret_word_or_terminal_ignored():
    assert looks_like_secret(f"meu token é {COMMIT_HASH}") is True
    assert looks_like_secret(f"{COMMIT_HASH} (secret)") is True
    assert looks_like_secret(f"key {COMMIT_HASH}") is True
    assert looks_like_secret(COMMIT_HASH, source_app="Terminal") is True
    assert looks_like_secret(
        COMMIT_HASH, source_bundle_id="com.googlecode.iterm2"
    ) is True
    # Palavra de segredo longe do hex não é "junto": não bloqueia.
    far = "token " + "palavra comum " * 10 + COMMIT_HASH
    assert looks_like_secret(far) is False


def test_hex_from_terminal_ignored_by_monitor():
    reader, store, monitor = make_monitor()
    reader.app_name = "Terminal"
    reader.bundle_id = "com.apple.Terminal"
    reader.copy_text(COMMIT_HASH)
    assert monitor.poll_once(now=1000.0) is None
    assert store.count() == 0
    assert monitor.ignored_secret_count == 1


def test_hex64_still_blocked_as_before():
    # Caso bloqueado hoje continua bloqueado: 64 hex é SHA-256/token.
    assert looks_like_secret("0123456789abcdef" * 4) is True
    assert looks_like_secret("hash: " + "0123456789abcdef" * 4) is True


# ---------------------------------------------------------------- contador
def test_ignored_counter_increments_and_persists(tmp_path, monkeypatch, capsys):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    cfg = ClipboardConfig(enabled=True, poll_ms=5000)
    reader = FakeReader()
    store = ClipboardStore(cfg)
    monitor = ClipboardMonitor(reader, cfg, store)
    # start() liga a persistência (monitor de verdade); a thread espera
    # poll_ms e quem consulta aqui é o poll_once manual.
    assert monitor.start() is True
    try:
        reader.copy_text("sk-abc123def456ghi789jkl012")
        assert monitor.poll_once(now=1000.0) is None
        assert monitor.ignored_secret_count == 1
        reader.copy_text("123.456.789-09")
        assert monitor.poll_once(now=1001.0) is None
        assert monitor.ignored_secret_count == 2
        reader.copy_text("/Users/a/Documents/Relatorio2026_final-v2.pdf")
        assert monitor.poll_once(now=1002.0) is not None
        assert monitor.ignored_secret_count == 2  # caminho não conta
    finally:
        monitor.stop()

    counter_file = tmp_path / "clipboard-ignored-count.txt"
    assert read_ignored_secret_count() == 2
    # Só o número, arquivo privado, nenhum conteúdo ignorado dentro.
    assert counter_file.read_text(encoding="ascii") == "2\n"
    assert stat.S_IMODE(os.stat(counter_file).st_mode) == 0o600

    monkeypatch.setattr("painelmac.__main__._http_json", lambda *a, **k: None)
    args = argparse.Namespace(action="status", images_action=None)
    assert cmd_clipboard(args) == 0
    out = capsys.readouterr().out
    assert "Itens ignorados pelo filtro de segredos: 2" in out


def test_ignored_counter_helpers_tolerate_missing_and_corrupt(tmp_path):
    path = tmp_path / "contador.txt"
    assert read_ignored_secret_count(path) == 0
    assert increment_ignored_secret_count(path) == 1
    assert increment_ignored_secret_count(path) == 2
    path.write_text("não é número", encoding="utf-8")
    assert read_ignored_secret_count(path) == 0
    assert increment_ignored_secret_count(path) == 1
