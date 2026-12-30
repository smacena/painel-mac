#!/usr/bin/env bash
# Roda na raiz. Env: MACOS_CERT_P12_BASE64, MACOS_CERT_PASSWORD, EXPECTED_IDENTITY. Keychain temporário do job; exporta CODESIGN_IDENTITY no GITHUB_ENV. Sem -v: autoassinado não é 'válido', mas assina com identidade estável.
set -euo pipefail
KEYCHAIN="$RUNNER_TEMP/painel-mac-signing.keychain-db"
P12="$RUNNER_TEMP/painel-mac-cert.p12"
KEYCHAIN_PASSWORD="$(openssl rand -hex 32)"
printf '%s' "$MACOS_CERT_P12_BASE64" | base64 -d > "$P12"
chmod 600 "$P12"
security create-keychain -p "$KEYCHAIN_PASSWORD" "$KEYCHAIN"
security set-keychain-settings -lut 21600 "$KEYCHAIN"
security unlock-keychain -p "$KEYCHAIN_PASSWORD" "$KEYCHAIN"
security import "$P12" -k "$KEYCHAIN" -P "$MACOS_CERT_PASSWORD" \
  -T /usr/bin/codesign -T /usr/bin/security
security set-key-partition-list \
  -S apple-tool:,apple:,codesign: -s \
  -k "$KEYCHAIN_PASSWORD" "$KEYCHAIN" >/dev/null
# Keychain temporário entra na busca sem tirar os do runner.
# shellcheck disable=SC2046
security list-keychains -d user -s "$KEYCHAIN" \
  $(security list-keychains -d user | tr -d '"')
rm -f "$P12"
# Sem -v: certificado autoassinado não é "válido" para a
# cadeia de confiança, mas assina — é a identidade estável
# que importa aqui, não a confiança do Gatekeeper.
IDENTITIES="$(security find-identity -p codesigning "$KEYCHAIN")"
echo "$IDENTITIES"
if [ -n "$EXPECTED_IDENTITY" ]; then
  IDENTITY="$EXPECTED_IDENTITY"
  printf '%s\n' "$IDENTITIES" | grep -F "\"$IDENTITY\"" >/dev/null || {
    echo "Identidade MACOS_CODESIGN_IDENTITY não está no .p12 importado." >&2
    exit 1
  }
else
  IDENTITY="$(printf '%s\n' "$IDENTITIES" \
    | sed -n 's/^[[:space:]]*[0-9]*) [0-9A-F]* "\(.*\)"$/\1/p' | head -1)"
fi
if [ -z "$IDENTITY" ]; then
  echo "Nenhuma identidade de assinatura no .p12 importado." >&2
  echo "Exporte um certificado do tipo Assinatura de Código" >&2
  echo "(docs/AMBIENTE.md) com a chave privada junto." >&2
  exit 1
fi
echo "CODESIGN_IDENTITY=$IDENTITY" >> "$GITHUB_ENV"
echo "Assinando com: $IDENTITY"
