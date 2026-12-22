#!/usr/bin/env bash
# Roda na raiz. Env: PAINELMAC_VERSION. Agente embutido real: clipboard, TLS, pareamento pela API, health/painel//info com token. Home temporário; trap mata o agente.
set -euo pipefail
AGENT="macos-app/dist/PainelMac.app/Contents/Resources/agent/painelmac-agent"
SMOKE_HOME="$(mktemp -d)"
export PAINELMAC_HOME="$SMOKE_HOME"
"$AGENT" clipboard on
"$AGENT" tls regen
"$AGENT" tls status
"$AGENT" run --port 18766 > /tmp/painelmac-real.log 2>&1 &
AGENT_PID=$!
trap 'kill "$AGENT_PID" 2>/dev/null || true; wait "$AGENT_PID" 2>/dev/null || true; rm -rf "$SMOKE_HOME"' EXIT
HEALTH=""
for attempt in $(seq 1 30); do
  if HEALTH="$(curl -fsS --max-time 2 http://127.0.0.1:18766/api/v1/health 2>/dev/null)"; then
    break
  fi
  kill -0 "$AGENT_PID" 2>/dev/null || break
  sleep 1
done
if [ -z "$HEALTH" ]; then
  echo "Agente real não respondeu no health. Log:" >&2
  cat /tmp/painelmac-real.log >&2
  exit 1
fi
echo "Health: $HEALTH"
echo "$HEALTH" | grep -q '"status"[[:space:]]*:[[:space:]]*"ok"'
echo "$HEALTH" | grep -q "\"version\"[[:space:]]*:[[:space:]]*\"$PAINELMAC_VERSION\""
curl -fsS --max-time 5 http://127.0.0.1:18766/ | grep -q "Painel Mac"
PAIR_OUTPUT="$("$AGENT" pair)"
echo "$PAIR_OUTPUT" | grep -E '^Código de pareamento:' || true
CODE="$(echo "$PAIR_OUTPUT" | sed -n 's/^Código de pareamento: //p' | head -1)"
test -n "$CODE"
PAIR_RESPONSE="$(curl -sS --max-time 5 -X POST http://127.0.0.1:18766/api/v1/pair \
  -H 'Content-Type: application/json' \
  -d "{\"code\":\"$CODE\",\"device_name\":\"CI smoke\"}")"
echo "Pair: $PAIR_RESPONSE"
TOKEN="$(echo "$PAIR_RESPONSE" | python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])')"
test -n "$TOKEN"
INFO="$(curl -fsS --max-time 5 -H "Authorization: Bearer $TOKEN" \
  http://127.0.0.1:18766/api/v1/info)"
echo "Info: $INFO"
# Clipboard ligado na config não pode voltar "off". Voltar
# "unavailable" no runner (sem sessão gráfica de verdade)
# é aviso, não falha — no Mac do usuário ele tem que ser "on"
# (checklist em docs/DECISOES.md).
CLIPBOARD="$(echo "$INFO" | python3 -c 'import json,sys; print(json.load(sys.stdin)["features"]["clipboard"])')"
test "$CLIPBOARD" != "off"
if [ "$CLIPBOARD" = "unavailable" ]; then
  echo "::warning::features.clipboard=unavailable no runner do CI (sem pasteboard). Conferir no Mac real."
fi
kill "$AGENT_PID"
wait "$AGENT_PID" 2>/dev/null || true
trap - EXIT
rm -rf "$SMOKE_HOME"
echo "Smoke real OK."
