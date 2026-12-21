"""Ponto de entrada do agente embutido no PainelMac.app (PyInstaller).

É a mesma CLI ``painelmac``: ``run``, ``pair``, ``devices``, ``clipboard``,
``tls``, ``status`` e ``diagnose`` funcionam iguais dentro do .app.
"""

import multiprocessing
import sys
from pathlib import Path

# No bundle onedir os módulos ficam ao lado; no repo, em ../agent.
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "agent"))

from painelmac.__main__ import main  # noqa: E402

if __name__ == "__main__":
    multiprocessing.freeze_support()
    raise SystemExit(main())
