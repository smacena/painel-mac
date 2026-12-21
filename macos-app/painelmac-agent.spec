# PyInstaller: agente embutido do PainelMac.app (onedir).
# Uso: pyinstaller --noconfirm macos-app/painelmac-agent.spec
# Saída: dist/painelmac-agent/ (executável + _internal/)
import os
import sys

from PyInstaller.utils.hooks import collect_submodules

ROOT = os.path.abspath(os.path.join(SPECPATH, ".."))
AGENT = os.path.join(ROOT, "agent")

# collect_submodules("painelmac") importa o pacote para enumerar os
# submódulos: sem agent/ no sys.path ele não acha o pacote (o pathex do
# Analysis só vale para a análise, não para este import) e a coleta
# voltaria vazia em silêncio.
if AGENT not in sys.path:
    sys.path.insert(0, AGENT)

hidden = []
for package in ("uvicorn", "zeroconf", "qrcode", "painelmac"):
    hidden += collect_submodules(package)

a = Analysis(
    [os.path.join(SPECPATH, "agent_entry.py")],
    pathex=[AGENT],
    binaries=[],
    datas=[(os.path.join(AGENT, "painelmac", "web"), "painelmac/web")],
    hiddenimports=hidden,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=["tkinter", "test", "unittest"],
    noarchive=False,
)
pyz = PYZ(a.pure)
exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name="painelmac-agent",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=True,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
)
coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=False,
    name="painelmac-agent",
)
