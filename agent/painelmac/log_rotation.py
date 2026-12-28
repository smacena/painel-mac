"""Rotação dos logs do launchd (N6, corrigida na R7-9).

``agent.err.log``/``agent.out.log`` são o StandardErrorPath/
StandardOutPath do launchd, sem rotação própria: um crash-loop os
faria crescer sem limite. Acima de 1 MB, o conteúdo é COPIADO para
``.1`` (um backup, 0600) e o arquivo original é TRUNCADO — nunca
renomeado: o launchd abre o arquivo antes de o agente rodar, em modo
de acréscimo, e renomear faria o processo em execução continuar
escrevendo no ``.1`` sem limite até reiniciar. Com truncamento, o
descritor aberto em acréscimo volta a escrever do início.

Bytes escritos entre a cópia (foto do tamanho no início) e o
truncamento são perdidos — é log de diagnóstico, e a alternativa
(copiar até o fim móvel) não teria teto num crash-loop. Nenhuma
função aqui levanta exceção: problema de log não derruba o agente.
"""

from __future__ import annotations

import contextlib
import os
import stat
import tempfile
from pathlib import Path

from .config import home_dir

ERR_LOG_MAX_BYTES = 1024 * 1024
LAUNCHD_LOG_NAMES = ("agent.err.log", "agent.out.log")

_COPY_CHUNK_BYTES = 64 * 1024


def _is_regular_file(path: Path) -> bool:
    """Arquivo comum, sem seguir symlink (truncar alvo de link, nunca)."""
    try:
        return stat.S_ISREG(path.lstat().st_mode)
    except OSError:
        return False


def rotate_oversized_log(path: Path, max_bytes: int = ERR_LOG_MAX_BYTES) -> bool:
    """Copia ``path`` para ``path.1`` e trunca o original se passar do teto.

    Mantém um único backup (o ``.1`` anterior é substituído), original
    e backup com permissão 0600. Devolve True se rotacionou. Nunca
    levanta: qualquer falha devolve False e o original fica intacto
    (a cópia vai para um temporário e só vira ``.1`` completa).
    """
    try:
        if not _is_regular_file(path):
            return False
        # Fecha a permissão mesmo sem rotacionar: o launchd pode ter
        # criado o arquivo 0644 conforme o umask.
        with contextlib.suppress(OSError):
            os.chmod(path, 0o600)
        size = path.stat().st_size
        if size <= max_bytes:
            return False
        backup = path.with_name(path.name + ".1")
        fd, temp_name = tempfile.mkstemp(
            dir=path.parent, prefix=f".{path.name}.", suffix=".tmp"
        )
        temp = Path(temp_name)
        try:
            with os.fdopen(fd, "wb") as out, path.open("rb") as source:
                remaining = size  # foto: não persegue o fim móvel
                while remaining > 0:
                    chunk = source.read(min(_COPY_CHUNK_BYTES, remaining))
                    if not chunk:
                        break
                    out.write(chunk)
                    remaining -= len(chunk)
                out.flush()
                os.fsync(out.fileno())
            with contextlib.suppress(OSError):
                os.chmod(temp, 0o600)
            # Substitui o .1 (inclusive se for symlink: troca o link,
            # não escreve no alvo dele).
            os.replace(temp, backup)
        except OSError:
            with contextlib.suppress(OSError):
                temp.unlink(missing_ok=True)
            return False
        # Trunca SEM renomear: o descritor do launchd (acréscimo)
        # continua válido e volta a escrever do início do arquivo.
        with path.open("r+b") as handle:
            handle.truncate(0)
        with contextlib.suppress(OSError):
            os.chmod(path, 0o600)
            os.chmod(backup, 0o600)
        return True
    except OSError:
        return False


def launchd_log_directories() -> set[Path]:
    """Pastas dos logs do launchd (fixa) e da pasta de logs atual.

    O caminho do launchd é fixo (``~/Library/Logs/painel-mac/``),
    mesmo com PAINELMAC_HOME definido (o install.sh grava a variável
    no plist, mas os StandardErrorPath/StandardOutPath continuam lá);
    a pasta de logs do PAINELMAC_HOME cobre demo/testes. O conjunto
    deduplica quando os dois caminhos coincidem.
    """
    directories = {Path.home() / "Library" / "Logs" / "painel-mac"}
    if os.environ.get("PAINELMAC_HOME"):
        directories.add(home_dir() / "logs")
    return directories


def rotate_launchd_logs(directories: set[Path] | None = None) -> None:
    """Rotaciona agent.err.log e agent.out.log acima de 1 MB (N6/R7-9).

    Chamada na inicialização (setup_logging) e periodicamente pelo
    poll local do agente: sem a repetição, um processo que nunca
    reinicia (crash-loop escrevendo no stderr) cresceria sem teto.
    Nunca levanta.
    """
    try:
        targets = launchd_log_directories() if directories is None else directories
    except Exception:
        return
    for directory in targets:
        for name in LAUNCHD_LOG_NAMES:
            with contextlib.suppress(Exception):
                rotate_oversized_log(directory / name)
