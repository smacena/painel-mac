# API do Painel Mac (v1)

Base: `http://<host>:8765`. Autenticação: `Authorization: Bearer <token>`
(token do dispositivo, obtido no pareamento). No WebSocket o token vai na
query string `?token=<token>`. Exemplos de JSON em [`../contracts/`](../contracts/).

## Rotas públicas

### `GET /api/v1/health`
```json
{ "status": "ok", "version": "1.0.0", "name": "MacBook-Air-de-Sandro" }
```

### `POST /api/v1/pair`
Troca o código de uso único (8 caracteres, 5 minutos) por um token.
```bash
curl -X POST http://192.168.1.28:8765/api/v1/pair \
  -H 'Content-Type: application/json' \
  -d '{"code":"K7P4-9QXM","device_name":"Fire HD 8"}'
```
Resposta: `{ "token": "<43 caracteres>", "device_id": "d_3f9a1c",
"machine_name": "...", "api_version": 1 }`.
Erros: `401 invalid_code`, `429 rate_limited`. Cinco tentativas erradas
invalidam o código ativo. Máximo de 10 dispositivos pareados.

## Rotas autenticadas

| Rota | Descrição |
|---|---|
| `GET /api/v1/info` | Dados estáticos: chip, núcleos, RAM, macOS, `api_version`, `features` |
| `GET /api/v1/stats` | Snapshot atual. `?aggregate_seconds=5..300` adiciona média/pico da janela |
| `GET /api/v1/history?seconds=300&max_points=120` | Histórico reamostrado (seconds 10–3600, max_points 10–600) |
| `GET /api/v1/processes?sort=cpu\|memory&limit=15` | Maiores processos (limit 1–50) |
| `GET /api/v1/devices` | Dispositivos pareados |
| `DELETE /api/v1/devices/{id}` | Revoga o dispositivo (204) e fecha seus WebSockets |
| `GET /api/v1/clipboard?limit=50&since_id=0` | Lista do histórico (409 se desligado) |
| `GET /api/v1/clipboard/{id}` | Item completo |
| `DELETE /api/v1/clipboard/{id}` / `DELETE /api/v1/clipboard` | Apaga item / tudo (204) |
| `GET /api/v1/clipboard/{id}/thumbnail` | Miniatura JPEG (imagens) |
| `GET /api/v1/clipboard/{id}/image` | PNG completo (409 `images_disabled` se desligado) |

```bash
curl -H "Authorization: Bearer <token>" http://192.168.1.28:8765/api/v1/stats
```

## WebSockets

- `WS /api/v1/ws/stats?token=...&interval_ms=1000` — envia
  `{ "type": "stats", "data": { ... } }` no ritmo pedido (1000–60000 ms;
  fora da faixa fecha com `4400`). Token inválido fecha com `4401`. Limite
  de 5 conexões simultâneas no total (excesso: `1013`). Ping a cada 20 s.
  Com intervalo lento, `data.aggregate` traz média e pico desde o envio
  anterior. Coleta adaptativa: 1 s se algum cliente pede < 5 s, senão 5 s.
- `WS /api/v1/ws/clipboard?token=...` — eventos `clipboard_item`,
  `clipboard_removed`, `clipboard_cleared`, `ping`. Recurso desligado fecha
  com `4409`.

Recomendação ao cliente: intervalo < 10 s usa WebSocket; ≥ 10 s usa HTTP
`GET /stats?aggregate_seconds=<intervalo>`, sem socket aberto (economia de
bateria no tablet).

## Erros

Formato único: `{ "error": { "code": "...", "message": "..." } }`.
Códigos: `unauthorized` (401), `invalid_code` (401), `not_found` (404),
`clipboard_disabled` / `images_disabled` (409), `validation_error` (422),
`rate_limited` (429 — após 10 tokens inválidos/min do mesmo IP, bloqueio de
5 min), `internal_error` (500).

## Versionamento

`api_version` inteiro em `/info`. Campos novos não mudam o número; quebras
incrementam. `agent_version` e a versão do app seguem SemVer.
