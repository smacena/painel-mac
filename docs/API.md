# API do Painel Mac (v1)

Base: `http://<host>:8765` — ou `https://<host>:8765` com o HTTPS opcional
ligado (`painelmac tls on`; mesma porta, o HTTP simples deixa de responder,
e os WebSockets viram `wss://`). Autenticação: `Authorization: Bearer
<token>` (token do dispositivo, obtido no pareamento). No WebSocket o token
vai na query string `?token=<token>` (o navegador não deixa mandar header
em WebSocket). Exemplos de JSON em [`../contracts/`](../contracts/),
validados contra os modelos do agente em `agent/tests/test_contracts.py`.

As respostas de `/api/...` levam `Cache-Control: no-store`. As páginas
`/docs`, `/redoc` e `/openapi.json` ficam **desligadas** de propósito: a
referência do contrato é este arquivo mais `contracts/` (ver
[`DECISOES.md`](DECISOES.md)). O painel web estático é servido em `/`,
`/app.js` e `/style.css`, sem token no HTML (o token fica no
`localStorage` do navegador depois do pareamento).

Tipos que já quebraram cliente e merecem atenção:

- `aggregate.seconds` é **float** com a janela real (ex.: `2.0`, `15.3`),
  nunca inteiro garantido.
- `processes[].user` pode ser **`null`** (o psutil nem sempre sabe o dono).
- `battery`, `temperature`, `cpu.freq_mhz`, `aggregate`,
  `clipboard[].image`, `source_app` e `devices[].last_seen` podem ser
  `null`.

## Rotas públicas

### `GET /api/v1/health`

Sem token. Exemplo em `contracts/health.json`:

```json
{ "status": "ok", "version": "1.0.0", "name": "MacBook-Air-de-Sandro" }
```

### `POST /api/v1/pair`

Troca o código de uso único (8 caracteres, exibido como `XXXX-XXXX`, vale
5 minutos) por um token de dispositivo. Corpo em
`contracts/pair_request.json`; `device_name` de 1 a 40 caracteres
(sanitizado no agente). A entrada do código aceita minúsculas e com ou sem
hífen.

```bash
curl -X POST http://192.168.1.28:8765/api/v1/pair \
  -H 'Content-Type: application/json' \
  -d '{"code":"K7P4-9QXM","device_name":"Fire HD 8"}'
```

Resposta (`contracts/pair_response.json`): `{ "token": "<43 caracteres>",
"device_id": "d_3f9a1c", "machine_name": "...", "api_version": 1 }`. O token
aparece **uma única vez**; no Mac fica só o hash.

Erros: `401 invalid_code` (errado, expirado ou já usado), `409
device_limit` (já há 10 dispositivos pareados — revogue algum com
`painelmac devices revoke <id>`), `422 validation_error` (corpo fora do
formato ou nome inválido) e `429 rate_limited`. Cinco tentativas erradas
(somadas, de qualquer IP) invalidam o código ativo; só existe um código
ativo por vez.

## Rotas autenticadas

Todas exigem o header `Authorization: Bearer <token>`. Token ausente ou
inválido: `401 unauthorized` (e conta para o limite de tentativas).

| Rota | Descrição |
|---|---|
| `GET /api/v1/info` | Dados estáticos: chip, modelo, núcleos, RAM, macOS, `api_version`, `interval_seconds`, `features`, `clipboard_access` |
| `GET /api/v1/stats` | Snapshot atual; `?aggregate_seconds=<5–300>` adiciona média/pico da janela |
| `GET /api/v1/history?seconds=300&max_points=120` | Histórico reamostrado (`seconds` 10–3600, `max_points` 10–600) |
| `GET /api/v1/processes?sort=cpu\|memory&limit=15` | Maiores processos (`limit` 1–50); `user` pode ser `null` |
| `GET /api/v1/devices` | **Array** de dispositivos pareados (`contracts/devices.json`) |
| `DELETE /api/v1/devices/{id}` | Revoga o dispositivo (204) e fecha os WebSockets dele com `4401` |
| `GET /api/v1/clipboard?limit=50&since_id=0` | Lista do histórico (`limit` 1–200) |
| `GET /api/v1/clipboard/{id}` | Item completo (texto inteiro ou metadados da imagem) |
| `GET /api/v1/clipboard/{id}/thumbnail` | Miniatura JPEG da imagem |
| `GET /api/v1/clipboard/{id}/image` | PNG completo da imagem |
| `DELETE /api/v1/clipboard/{id}` | Apaga um item (204) |
| `DELETE /api/v1/clipboard` | Apaga o histórico inteiro (204) |

```bash
curl -H "Authorization: Bearer <token>" http://192.168.1.28:8765/api/v1/stats
```

### `/info` e `features`

`features.clipboard` e `features.clipboard_images` valem `"off"` (desligado
na configuração), `"on"` ou `"unavailable"` (ligado, mas o agente não
consegue ler a área de transferência neste sistema/sessão).
`clipboard_access` reflete a permissão do macOS para leitura do pasteboard
(`"unknown"` quando não dá para saber). `chip`/`model` vêm como string
(pode ser vazia se o sistema não informar).

### `/stats` e a janela agregada

Sem parâmetro, `aggregate` é `null`. Com `?aggregate_seconds=N` — **qualquer**
valor entre 5 e 300, inteiro ou fracionário (ex.: `7.5`) — a resposta traz
`aggregate` com média e pico das amostras da janela: `seconds` (float, a
janela pedida), `samples`, `cpu_avg`, `cpu_max`, `mem_max`,
`net_up_avg_bps`, `net_down_avg_bps`, `net_up_max_bps`, `net_down_max_bps`.
Com menos de 2 amostras na janela, `aggregate` volta `null`. Fora da faixa:
`422 validation_error`. Os campos `cpu`/`network` do objeto principal são
sempre a **última amostra**. Exemplo completo em `contracts/stats.json`.

### `/devices`

Devolve um **array** (não um objeto): `[{ "device_id", "name",
"created_at", "last_seen", "is_current" }]`. `last_seen` é `null` para
aparelho que pareou e nunca acessou; `is_current` marca o dispositivo do
token usado na requisição. `DELETE` de id inexistente: `404 not_found`. Um
dispositivo pode revogar a si mesmo.

### Área de transferência

Recurso opt-in, ligado só no Mac. Nas rotas de clipboard:

- desligado na configuração → `409 clipboard_disabled`;
- ligado, mas indisponível no sistema → `409 clipboard_unavailable`;
- item inexistente (ou miniatura/imagem de item que não é imagem) →
  `404 not_found`;
- `thumbnail`/`image` com o sub-recurso de imagens desligado →
  `409 images_disabled` (vale para as duas rotas).

Na lista (`contracts/clipboard_list.json`), `preview` é uma prévia
**achatada** (quebras de linha viram espaço) de até 200 caracteres e
`truncated` indica que o texto completo é maior que a prévia. **Nunca cole
a prévia**: busque `GET /api/v1/clipboard/{id}` e use `text`; se a busca
falhar, avise em vez de colar a prévia. Itens de imagem têm `preview`
vazio, `text` vazio no item completo e `image` com `width`, `height`,
`mime` (`image/png`) e `thumb_bytes`; itens de texto têm `image: null`
(`contracts/clipboard_item.json` e `contracts/clipboard_image_item.json`).
`kind` é `text`, `url`, `email` ou `image`. `since_id` devolve só itens
com id maior que o informado (para sincronização incremental).

## WebSockets

Mesma base e porta; `ws://` com HTTP, `wss://` com o HTTPS opcional. Token
na query: `?token=<token>`. Limite de **5 conexões simultâneas no total**
(stats + clipboard). Ping `{"type":"ping"}` a cada ~20 s sem mensagem (o
cliente pode ignorar). Coleta adaptativa: o agente coleta a cada 1 s
enquanto algum cliente de stats pedir `interval_ms` abaixo de 5000, e a
cada 5 s nos demais casos, inclusive sem clientes.

- `WS /api/v1/ws/stats?token=<token>&interval_ms=1000` — envia
  `{ "type": "stats", "data": { ... } }` no ritmo pedido (`interval_ms` de
  1000 a 60000, padrão 1000; fora da faixa fecha com `4400`). A primeira
  mensagem chega logo ao conectar. Com intervalo lento, `data.aggregate`
  cobre as amostras desde o envio anterior àquele cliente, e
  `aggregate.seconds` é o tempo real decorrido (float, ex.: `2.0`).
  Exemplo completo em `contracts/ws_stats_message.json`.
- `WS /api/v1/ws/clipboard?token=<token>` — eventos
  `{"type":"clipboard_item","data":{...item da lista...}}`,
  `{"type":"clipboard_removed","data":{"id":123}}`,
  `{"type":"clipboard_cleared"}` e `ping`. Um `ping` inicial sinaliza que
  o cliente já está registrado para eventos. Recurso desligado ou
  indisponível fecha com `4409`.

### Códigos de fechamento

| Código | Motivo | O que o cliente deve fazer |
|---|---|---|
| `1001` | Agente encerrando | Reconectar com backoff normal |
| `1013` | `too_many_connections` (limite de 5) | Esperar bastante (ex.: 60 s) antes de tentar |
| `4400` | `invalid_interval` | Corrigir o `interval_ms`; não adianta repetir igual |
| `4401` | `invalid_token` (inválido ou revogado) | **Não reconectar**; voltar ao pareamento |
| `4409` | `clipboard_disabled` | Não reconectar até o recurso ser ligado no Mac |
| `4429` | `rate_limited` (IP bloqueado) | Esperar bastante (ex.: 60 s); reconectar rápido só prolonga |

Recomendação ao cliente: intervalo < 10 s usa WebSocket; ≥ 10 s usa HTTP
`GET /stats?aggregate_seconds=<intervalo>`, sem socket aberto (economia de
bateria no tablet). Reconexão com backoff crescente (1/2/4/8/15 s, com
jitter), zerado só depois da primeira mensagem válida — abrir o socket não
basta, o agente pode fechar logo em seguida com `1013`/`4429`.

## Erros

Formato único: `{ "error": { "code": "...", "message": "..." } }`
(`contracts/error.json`). A `message` é para exibir ao usuário; decisões do
cliente devem usar o `code` (e o status HTTP).

| Status | `code` | Quando |
|---|---|---|
| 401 | `unauthorized` | Token ausente/inválido nas rotas autenticadas |
| 401 | `invalid_code` | Código de pareamento errado, expirado ou já usado |
| 404 | `not_found` | Rota, dispositivo ou item inexistente |
| 405 | `not_found` | Método errado numa rota existente (o código é `not_found` mesmo; o status é que diz 405) |
| 409 | `device_limit` | Pareamento com 10 dispositivos já pareados |
| 409 | `clipboard_disabled` | Histórico desligado na configuração |
| 409 | `clipboard_unavailable` | Histórico ligado, mas ilegível neste sistema |
| 409 | `images_disabled` | Miniatura/imagem com imagens desligadas |
| 422 | `validation_error` | Parâmetro ou corpo fora do formato/faixa |
| 429 | `rate_limited` | 10 tokens/códigos inválidos em 1 min do mesmo IP → bloqueio de 5 min |
| 500 | `internal_error` | Erro interno do agente (detalhe só no log do Mac) |

## Versionamento

`api_version` inteiro em `/info` e na resposta do pareamento. Campos novos
não mudam o número; quebras incrementam. Cliente que conhece uma versão
menor deve pedir atualização do app; agente mais antigo que o mínimo do
app, atualização do agente. `agent_version` e a versão do app seguem
SemVer.
