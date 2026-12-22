#!/usr/bin/env bash
# Roda na raiz. Env: PAINELMAC_VERSION. Agente embutido em modo demo responde no health com a versão declarada.
set -euo pipefail
AGENT="macos-app/dist/PainelMac.app/Contents/Resources/agent/painelmac-agent"
"$AGENT" run --demo --port 18765 > /tmp/painelmac-demo.log 2>&1 &
DEMO_PID=$!
trap 'kill "$DEMO_PID" 2>/dev/null || true; wait "$DEMO_PID" 2>/dev/null || true' EXIT
for attempt in $(seq 1 30); do
  if BODY="$(curl -fsS --max-time 2 http://127.0.0.1:18765/api/v1/health 2>/dev/null)"; then
    echo "Health demo: $BODY"
    echo "$BODY" | grep -q '"status"[[:space:]]*:[[:space:]]*"ok"'
    echo "$BODY" | grep -q "\"version\"[[:space:]]*:[[:space:]]*\"$PAINELMAC_VERSION\""
    exit 0
  fi
  kill -0 "$DEMO_PID" 2>/dev/null || break
  sleep 1
done
echo "Agente demo não respondeu no health. Log:" >&2
cat /tmp/painelmac-demo.log >&2
exit 1
