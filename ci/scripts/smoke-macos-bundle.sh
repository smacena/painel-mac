#!/usr/bin/env bash
# Roda na raiz. Env: PAINELMAC_VERSION, CODESIGN_IDENTITY (opcional). Versão, assinatura, minos 13+ e o app dentro do DMG.
set -euo pipefail
APP="macos-app/dist/PainelMac.app"
AGENT="$APP/Contents/Resources/agent/painelmac-agent"
test -x "$APP/Contents/MacOS/PainelMac"
test -x "$AGENT"
test -f macos-app/dist/PainelMac.dmg
# A versão impressa tem que ser a declarada (PAINELMAC_VERSION
# veio do pyproject), não um padrão qualquer do build.
REPORTED="$("$APP/Contents/MacOS/PainelMac" --version)"
echo "$REPORTED"
test "$REPORTED" = "PainelMac $PAINELMAC_VERSION"
codesign --verify --deep --strict --verbose=2 "$APP"
# Com certificado estável configurado, o app NÃO pode sair
# ad-hoc em silêncio (identidade mudaria a cada build).
if [ -n "${CODESIGN_IDENTITY:-}" ] && [ "$CODESIGN_IDENTITY" != "-" ]; then
  SIGN_INFO="$(codesign -dvv "$APP" 2>&1)"
  echo "$SIGN_INFO" | grep -E '^(Authority|TeamIdentifier|flags)=' || true
  if echo "$SIGN_INFO" | grep -q 'flags=.*adhoc'; then
    echo "App assinado ad-hoc apesar do certificado configurado." >&2
    exit 1
  fi
  echo "$SIGN_INFO" | grep -q '^Authority=' || {
    echo "Sem Authority na assinatura; certificado não aplicado." >&2
    exit 1
  }
fi
# macOS 13+ provado binário a binário, não só no Info.plist.
bash macos-app/check-minos.sh "$APP" 13.0
# DMG íntegro e o app DENTRO dele assinado (o que o usuário
# arrasta para Aplicativos é esse, não o de dist/).
hdiutil verify macos-app/dist/PainelMac.dmg
MOUNT="$(mktemp -d)"
trap 'hdiutil detach "$MOUNT" -force >/dev/null 2>&1 || true; rmdir "$MOUNT" 2>/dev/null || true' EXIT
hdiutil attach macos-app/dist/PainelMac.dmg -readonly -nobrowse -mountpoint "$MOUNT"
test -x "$MOUNT/PainelMac.app/Contents/MacOS/PainelMac"
codesign --verify --deep --strict --verbose=2 "$MOUNT/PainelMac.app"
hdiutil detach "$MOUNT"
trap - EXIT
rmdir "$MOUNT"
# diagnose com home temporário: não toca config real.
SMOKE_HOME="$(mktemp -d)"
trap 'rm -rf "$SMOKE_HOME"' EXIT
PAINELMAC_HOME="$SMOKE_HOME" "$AGENT" diagnose
