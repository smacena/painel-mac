#!/usr/bin/env bash
# Roda com cwd=android/. Env: KEYSTORE_BASE64/KEYSTORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD (vazios fora de publicação). Escreve has-release-signing/apk-name/apk-path no GITHUB_OUTPUT; secret parcial falha alto.
set -euo pipefail
PRESENT=0
for value in "$KEYSTORE_BASE64" "$KEYSTORE_PASSWORD" "$KEY_ALIAS" "$KEY_PASSWORD"; do
  [ -n "$value" ] && PRESENT=$((PRESENT + 1))
done
if [ "$PRESENT" -eq 4 ]; then
  echo "has-release-signing=true" >> "$GITHUB_OUTPUT"
  echo "apk-name=app-release.apk" >> "$GITHUB_OUTPUT"
  echo "apk-path=app/build/outputs/apk/release/app-release.apk" >> "$GITHUB_OUTPUT"
  echo "Assinatura release configurada: publica app-release.apk."
elif [ "$PRESENT" -eq 0 ]; then
  echo "has-release-signing=false" >> "$GITHUB_OUTPUT"
  echo "apk-name=app-debug.apk" >> "$GITHUB_OUTPUT"
  echo "apk-path=app/build/outputs/apk/debug/app-debug.apk" >> "$GITHUB_OUTPUT"
  echo "Sem secrets de assinatura: publica app-debug.apk (chave debug versionada)."
else
  echo "Secrets de assinatura incompletos ($PRESENT de 4)." >&2
  echo "Cadastre KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS e KEY_PASSWORD — ou nenhum." >&2
  exit 1
fi
