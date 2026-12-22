#!/usr/bin/env bash
# Roda com cwd=android/. Env: HAS_RELEASE_SIGNING. APK debug tem que usar a chave versionada (A1); fingerprint ausente falha com instrução, nunca gera chave nova.
set -euo pipefail
FINGERPRINT_FILE="keystore/debug-cert-sha256.txt"
if [ ! -f "$FINGERPRINT_FILE" ]; then
  echo "Falta android/$FINGERPRINT_FILE." >&2
  echo "Rode primeiro o workflow manual 'Generate debug keystore'" >&2
  echo "(aba Actions do GitHub), que gera a chave debug versionada" >&2
  echo "e commita a fingerprint na main. Depois rode o CI de novo." >&2
  exit 1
fi
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
APKSIGNER="$(ls "$SDK"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1)"
if [ -z "$APKSIGNER" ] || [ ! -x "$APKSIGNER" ]; then
  echo "apksigner não encontrado em $SDK/build-tools/*/apksigner" >&2
  exit 1
fi
normalize() { tr -cd '0-9a-fA-F' | tr '[:upper:]' '[:lower:]'; }
cert_fingerprint() {
  "$APKSIGNER" verify --print-certs "$1" \
    | grep -iE 'certificate SHA-256 digest:' | head -1 \
    | sed 's/.*digest:[[:space:]]*//' | normalize
}
EXPECTED="$(normalize < "$FINGERPRINT_FILE")"
ACTUAL="$(cert_fingerprint app/build/outputs/apk/debug/app-debug.apk)"
echo "Fingerprint esperada (versionada): $EXPECTED"
echo "Fingerprint do app-debug.apk:      $ACTUAL"
if [ -z "$EXPECTED" ] || [ "$ACTUAL" != "$EXPECTED" ]; then
  echo "Certificado do APK debug difere da chave versionada." >&2
  echo "O build não usou android/keystore/debug.keystore — corrija" >&2
  echo "a signingConfig debug em vez de trocar a fingerprint." >&2
  exit 1
fi
if [ "$HAS_RELEASE_SIGNING" = "true" ]; then
  RELEASE_APK="app/build/outputs/apk/release/app-release.apk"
  "$APKSIGNER" verify "$RELEASE_APK"
  RELEASE_FP="$(cert_fingerprint "$RELEASE_APK")"
  echo "Fingerprint do app-release.apk:    $RELEASE_FP"
  if [ -z "$RELEASE_FP" ] || [ "$RELEASE_FP" = "$EXPECTED" ]; then
    echo "APK release assinado com a chave debug (ou sem certificado)." >&2
    echo "Confira os secrets KEYSTORE_* — release exige chave própria." >&2
    exit 1
  fi
fi
