#!/bin/bash
# Monta PainelMac.app (barra de menus + agente Python embutido) e PainelMac.dmg.
#
# Uso:
#   ./macos-app/build-app.sh [--skip-agent] [--no-dmg] [--dry-run]
#
#   --skip-agent  reutiliza macos-app/dist/painelmac-agent já compilado
#   --no-dmg      monta só o .app
#   --dry-run     valida arquivos/plist e imprime o plano (roda em qualquer SO)
#
# Requisitos no Mac: Xcode (swiftc, iconutil, codesign, hdiutil) e Python
# 3.11–3.13 para o PyInstaller. No CI roda no runner macos-15.
# Assinatura: CODESIGN_IDENTITY define a identidade do codesign; o
# padrão "-" é ad-hoc (sem conta paga da Apple). Com um certificado
# autoassinado estável (secrets no CI — docs/AMBIENTE.md), a
# identidade do app para de mudar a cada build e firewall/item de
# login sobrevivem à atualização. Nos dois casos, sem notarização, a
# primeira abertura o usuário libera em Ajustes → Privacidade e
# Segurança → Abrir Mesmo Assim.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP_DIR="$ROOT/macos-app"
DIST="$APP_DIR/dist"
APP="$DIST/PainelMac.app"
VERSION="${PAINELMAC_VERSION:-1.1.0}"
CODESIGN_IDENTITY="${CODESIGN_IDENTITY:--}"
PYINSTALLER_VERSION="6.11.1"
# pip fixo, igual ao agent/scripts/install.sh (N6): nada de
# "--upgrade pip" instalando a versão do dia sem registro.
PIP_VERSION="26.3.1"
SKIP_AGENT=0
MAKE_DMG=1
DRY_RUN=0
for arg in "$@"; do
  case "$arg" in
    --skip-agent) SKIP_AGENT=1 ;;
    --no-dmg) MAKE_DMG=0 ;;
    --dry-run) DRY_RUN=1 ;;
    *) echo "Opção desconhecida: $arg" >&2; exit 2 ;;
  esac
done

# Python para gerar o Info.plist: no build de verdade é o do venv
# validado (definido após ensure_build_venv), nunca um python3 qualquer
# do PATH. No --dry-run (qualquer SO, sem venv) o python3 do sistema
# serve — é só plistlib da biblioteca padrão.
PLIST_PYTHON="python3"

write_info_plist() {
  # $1 = caminho do Info.plist. Gerado com plistlib: sem sed, sem escape manual.
  "$PLIST_PYTHON" - "$1" "$VERSION" <<'PY'
import plistlib
import sys

path, version = sys.argv[1], sys.argv[2]
plist = {
    "CFBundleName": "Painel Mac",
    "CFBundleDisplayName": "Painel Mac",
    "CFBundleExecutable": "PainelMac",
    "CFBundleIdentifier": "br.dev.painelmac.menubar",
    "CFBundleShortVersionString": version,
    "CFBundleVersion": version,
    "CFBundlePackageType": "APPL",
    "CFBundleIconFile": "AppIcon",
    "LSMinimumSystemVersion": "13.0",
    "LSUIElement": True,  # só barra de menus, sem ícone no Dock
    "NSHighResolutionCapable": True,
    "NSLocalNetworkUsageDescription": (
        "O Painel Mac serve as métricas deste Mac para o seu tablet "
        "na rede local."
    ),
    # Serviço Bonjour que o agente anuncia (discovery.py): sem declarar,
    # o macOS pode bloquear o anúncio mDNS do app.
    "NSBonjourServices": ["_painelmac._tcp"],
}
with open(path, "wb") as fh:
    plistlib.dump(plist, fh)
PY
}

if [ "$DRY_RUN" = 1 ]; then
  echo "Plano de build do PainelMac.app $VERSION:"
  echo "  1. PyInstaller $PYINSTALLER_VERSION: macos-app/painelmac-agent.spec"
  echo "     -> macos-app/dist/painelmac-agent/ (onedir)"
  echo "  2. swiftc: macos-app/Sources/PainelMacMenuBar/main.swift"
  echo "     -> PainelMac.app/Contents/MacOS/PainelMac (arm64, macOS 13+)"
  echo "  3. Ícone: generate_icon.py + iconutil -> AppIcon.icns"
  if [ "$CODESIGN_IDENTITY" = "-" ]; then
    echo "  4. Bundle: Info.plist + Resources/agent/ + codesign ad-hoc"
  else
    echo "  4. Bundle: Info.plist + Resources/agent/ + codesign ($CODESIGN_IDENTITY)"
  fi
  echo "  5. DMG: hdiutil -> macos-app/dist/PainelMac.dmg"
  for f in \
    "$APP_DIR/Sources/PainelMacMenuBar/main.swift" \
    "$APP_DIR/agent_entry.py" \
    "$APP_DIR/painelmac-agent.spec" \
    "$APP_DIR/generate_icon.py" \
    "$ROOT/agent/requirements.txt"; do
    [ -f "$f" ] || { echo "FALTANDO: $f" >&2; exit 1; }
  done
  tmp_plist="$(mktemp)"
  write_info_plist "$tmp_plist"
  python3 -c "import plistlib,sys; d=plistlib.load(open(sys.argv[1],'rb')); assert d['LSUIElement'] is True; assert d['NSBonjourServices'] == ['_painelmac._tcp']; print('Info.plist válido:', d['CFBundleIdentifier'], d['CFBundleShortVersionString'])" "$tmp_plist"
  rm -f "$tmp_plist"
  echo "Dry-run OK."
  exit 0
fi

if [ "$(uname -s)" != "Darwin" ]; then
  echo "Este build precisa de macOS (swiftc/iconutil/codesign/hdiutil)." >&2
  echo "Use --dry-run para validar a estrutura em outro sistema." >&2
  exit 1
fi

mkdir -p "$DIST"
# DMG antigo sai já no início: se o build falhar no meio, não sobra um
# PainelMac.dmg velho parecendo o resultado deste build.
if [ "$MAKE_DMG" = 1 ]; then
  rm -f "$DIST/PainelMac.dmg"
fi

# Python do build precisa ser 3.11–3.13 E arm64: um Python x86_64 (Rosetta)
# geraria um agente Intel que não roda no M1, e 3.14 ainda não tem rodas
# de todas as dependências. Vale para o interpretador escolhido e para o
# venv reaproveitado.
python_build_ok() {
  # $1 = caminho do interpretador
  [ -n "$1" ] && [ -x "$1" ] || return 1
  "$1" -c 'import platform, sys; raise SystemExit(0 if (3, 11) <= sys.version_info < (3, 14) and platform.machine() == "arm64" else 1)' 2>/dev/null
}

resolve_build_python() {
  if [ -n "${PAINELMAC_PYTHON:-}" ]; then
    if python_build_ok "$PAINELMAC_PYTHON"; then
      PYTHON_BIN="$PAINELMAC_PYTHON"
      return
    fi
    echo "PAINELMAC_PYTHON inválido para o build: $PAINELMAC_PYTHON" >&2
    echo "Precisa ser Python 3.11–3.13 arm64 (não x86_64/Rosetta, não 3.14)." >&2
    if [ -x "$PAINELMAC_PYTHON" ]; then
      "$PAINELMAC_PYTHON" -c 'import platform, sys; print("  encontrado:", sys.version.split()[0], platform.machine())' >&2 || true
    fi
    exit 1
  fi
  local candidate
  for candidate in /opt/homebrew/bin/python3.13 python3.13 python3.12 python3.11 python3; do
    if command -v "$candidate" >/dev/null 2>&1 && python_build_ok "$(command -v "$candidate")"; then
      PYTHON_BIN="$(command -v "$candidate")"
      return
    fi
  done
  echo "Nenhum Python 3.11–3.13 arm64 encontrado para o build." >&2
  echo "Instale com: brew install python@3.13 (ou defina PAINELMAC_PYTHON)." >&2
  exit 1
}

# Venv de build validado: reaproveita só se o Python dele ainda servir
# (versão + arm64 + pip). Venv inválido é descartado e recriado — é
# artefato de build, não dado do usuário.
ensure_build_venv() {
  VENV="$APP_DIR/.build-venv"
  if [ -e "$VENV" ]; then
    if python_build_ok "$VENV/bin/python" && "$VENV/bin/python" -m pip --version >/dev/null 2>&1; then
      return
    fi
    echo "Venv de build inválido (versão/arquitetura/pip); recriando $VENV"
    rm -rf "$VENV"
  fi
  resolve_build_python
  echo "Python do build: $PYTHON_BIN ($("$PYTHON_BIN" --version 2>&1), arm64)"
  "$PYTHON_BIN" -m venv "$VENV"
  python_build_ok "$VENV/bin/python" || {
    echo "O venv criado não é Python 3.11–3.13 arm64; abortando." >&2
    exit 1
  }
}

# 1) Agente embutido (PyInstaller onedir) ------------------------------------
ensure_build_venv
PLIST_PYTHON="$VENV/bin/python"
if [ "$SKIP_AGENT" = 1 ]; then
  # --skip-agent exige frescor: reutilizar binário mais velho que o
  # código-fonte embute agente desatualizado sem aviso. Ausência é
  # conferida logo abaixo; velhice falha aqui (override consciente
  # com PAINELMAC_ALLOW_STALE_AGENT=1).
  AGENT_BIN="$DIST/painelmac-agent/painelmac-agent"
  if [ -x "$AGENT_BIN" ]; then
    STALE="$(find "$ROOT/agent/painelmac" "$ROOT/agent/requirements.txt" \
        "$APP_DIR/agent_entry.py" "$APP_DIR/painelmac-agent.spec" \
        -newer "$AGENT_BIN" -print -quit 2>/dev/null || true)"
    if [ -n "$STALE" ]; then
      if [ "${PAINELMAC_ALLOW_STALE_AGENT:-}" = 1 ]; then
        echo "AVISO: --skip-agent com binário mais velho que $STALE (override ativo)."
      else
        echo "--skip-agent recusado: $STALE é mais novo que o agente compilado." >&2
        echo "Rode sem --skip-agent, ou defina PAINELMAC_ALLOW_STALE_AGENT=1 se for de propósito." >&2
        exit 1
      fi
    fi
  fi
fi
if [ "$SKIP_AGENT" = 0 ]; then
  "$VENV/bin/pip" install --quiet --upgrade "pip==$PIP_VERSION"
  "$VENV/bin/pip" install --quiet \
    -r "$ROOT/agent/requirements.txt" "pyinstaller==$PYINSTALLER_VERSION"
  (cd "$APP_DIR" && "$VENV/bin/pyinstaller" --noconfirm \
      --distpath "$DIST" --workpath "$APP_DIR/.build-work" \
      painelmac-agent.spec)
fi
[ -x "$DIST/painelmac-agent/painelmac-agent" ] || {
  echo "Binário do agente não encontrado em $DIST/painelmac-agent/" >&2
  exit 1
}

# 2) Casca Swift -------------------------------------------------------------
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
# -warnings-as-errors: warning novo (ex.: API depreciada) quebra o
# build em vez de passar despercebido até virar erro num Xcode futuro.
swiftc -O -warnings-as-errors \
  -target arm64-apple-macos13.0 \
  -o "$APP/Contents/MacOS/PainelMac" \
  "$APP_DIR/Sources/PainelMacMenuBar/main.swift"

# 3) Agente + ícone + Info.plist ---------------------------------------------
cp -R "$DIST/painelmac-agent" "$APP/Contents/Resources/agent"
chmod +x "$APP/Contents/Resources/agent/painelmac-agent"
# Ícone com o Python do venv de build (que tem o Pillow das
# dependências), nunca com o python3 do sistema. Falha aqui é erro de
# build: app sem ícone não é publicado em silêncio.
if ! "$VENV/bin/python" -c 'import PIL' >/dev/null 2>&1; then
  "$VENV/bin/pip" install --quiet --upgrade "pip==$PIP_VERSION"
  "$VENV/bin/pip" install --quiet -r "$ROOT/agent/requirements.txt"
fi
rm -rf "$DIST/AppIcon.iconset"
"$VENV/bin/python" "$APP_DIR/generate_icon.py" "$DIST/AppIcon.iconset"
command -v iconutil >/dev/null 2>&1 || {
  echo "iconutil não encontrado (instale o Xcode); ícone não gerado." >&2
  exit 1
}
iconutil -c icns "$DIST/AppIcon.iconset" -o "$APP/Contents/Resources/AppIcon.icns"
[ -s "$APP/Contents/Resources/AppIcon.icns" ] || {
  echo "AppIcon.icns não foi gerado; abortando." >&2
  exit 1
}
write_info_plist "$APP/Contents/Info.plist"

# 4) Assinatura (ad-hoc ou certificado estável) ------------------------------
# Assina de dentro para fora, por profundidade decrescente: primeiro os
# arquivos Mach-O mais fundos do agente (executáveis, .dylib, .so),
# depois os bundles .framework/.app internos (assinar um Mach-O dentro
# de um framework depois de selar o framework invalidaria o selo dele),
# depois o binário do app e o bundle. Erro de codesign é erro de
# build — nada de "|| true" escondendo binário sem assinatura, que o
# Gatekeeper recusaria depois. O --verify --deep --strict no fim é a
# trava: se a ordem quebrar algum selo, o build falha aqui.
while IFS= read -r file; do
  if file -b "$file" | grep -q "Mach-O"; then
    codesign --force --sign "$CODESIGN_IDENTITY" "$file"
  fi
done < <(find "$APP/Contents/Resources/agent" -type f \
  | awk -F/ '{print NF, $0}' | sort -rn | cut -d' ' -f2-)
while IFS= read -r bundle; do
  [ -n "$bundle" ] || continue
  codesign --force --sign "$CODESIGN_IDENTITY" "$bundle"
done < <(find "$APP/Contents/Resources/agent" -type d \
  \( -name "*.framework" -o -name "*.app" \) \
  | awk -F/ '{print NF, $0}' | sort -rn | cut -d' ' -f2-)
codesign --force --sign "$CODESIGN_IDENTITY" "$APP/Contents/MacOS/PainelMac"
codesign --force --sign "$CODESIGN_IDENTITY" "$APP"
codesign --verify --deep --strict --verbose=2 "$APP"

echo "App pronto: $APP"

# 5) DMG ----------------------------------------------------------------------
if [ "$MAKE_DMG" = 1 ]; then
  STAGING="$DIST/dmg-staging"
  rm -rf "$STAGING"
  mkdir -p "$STAGING"
  cp -R "$APP" "$STAGING/"
  ln -s /Applications "$STAGING/Applications"
  rm -f "$DIST/PainelMac.dmg"
  hdiutil create -volname "Painel Mac" -srcfolder "$STAGING" \
    -ov -format UDZO "$DIST/PainelMac.dmg"
  rm -rf "$STAGING"
  echo "DMG pronto: $DIST/PainelMac.dmg"
fi
