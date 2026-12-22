#!/usr/bin/env bash
# Roda na raiz. Env: MACOS_CERT_P12_BASE64/MACOS_CERT_PASSWORD (vazios fora de publicação). Escreve has-cert no GITHUB_OUTPUT; secret parcial falha alto.
set -euo pipefail
if [ -n "$MACOS_CERT_P12_BASE64" ] && [ -n "$MACOS_CERT_PASSWORD" ]; then
  echo "has-cert=true" >> "$GITHUB_OUTPUT"
  echo "Certificado estável configurado: build assinado com ele."
elif [ -z "$MACOS_CERT_P12_BASE64" ] && [ -z "$MACOS_CERT_PASSWORD" ]; then
  echo "has-cert=false" >> "$GITHUB_OUTPUT"
  echo "Sem certificado configurado: assinatura ad-hoc."
else
  echo "Secrets do certificado incompletos: cadastre" >&2
  echo "MACOS_CERT_P12_BASE64 e MACOS_CERT_PASSWORD — ou nenhum." >&2
  exit 1
fi
