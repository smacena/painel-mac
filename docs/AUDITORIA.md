# Auditoria — Painel Mac (2026-12-20/21)

Auditoria ampla e profunda em **3 rodadas independentes**, cada uma com três
frentes em paralelo (agente Python + web; Android/Kotlin; contrato/web/docs/
scripts/CI e, depois, `macos-app`), corrigindo entre as rodadas. A rodada
seguinte tentou quebrar de novo — inclusive as correções anteriores — em vez
de repetir a anterior. Contagens abaixo são as reais reportadas por frente
(grupos de achados; há sobreposição natural entre frentes, por isso não se
somam num total único).

Baseline antes da auditoria: 81 testes pytest verdes, Android compilado no CI
com testes verdes e zero `play-services-*`, APK na release v1.0.0.

## Rodada 1

### Agente Python — 25 achados confirmados, 6 suspeitas

Principais: token do WebSocket na query string ia para o log do uvicorn
(crítica); reload de config não atualizava o monitor de clipboard; WS de
clipboard sobrevivia a `clipboard off`; sem trava entre processos para
`devices.json`/`pairing.json`/`config.json` (revogação podia ser desfeita);
escrita JSON com temporário fixo e sem fsync; cliente WS lento travava
broadcast/coleta; corrida entre checar tipos do pasteboard e ler conteúdo
podia capturar senha; filtro de segredos só no início do texto; cópia de
arquivo com texto entrava no histórico; config sem validação (string `"false"`
ligava clipboard/TLS); `--demo` usava clipboard/dispositivos reais; sem
limite de payload; `/docs`/`/redoc`/`/openapi.json` públicos; imagem limitada
por bytes e não pixels; item expirado acessível por ID; pareamento consumia
código antes de checar limite de dispositivos; temperatura sem `sudo -n` e
sem cache; trabalho síncrono pesado no event loop; logs launchd sem rotação;
rate limiter sem teto; TLS sem validar expiração/par; histórico com baldes
por contagem e intervalo errado.

Correções: `access_log=False`/`proxy_headers=False` (complementado na rodada
2), `apply_config()` atualiza store e monitor, fecha WS clipboard com 4409,
`flock` reentrante por thread, temporário único 0600 com fsync de arquivo e
diretório, broadcast com timeout e descarte de cliente lento, `change_count`
antes/depois da leitura, segredos por busca embutida, `public.file-url`
bloqueia texto, validação/clamps de config com `.bak` do JSON inválido, demo
isolado, limite de corpo 64 KB (413), docs desligados, headers de segurança,
teto de pixels, expiração em todas as rotas de item, limite de dispositivos
antes de consumir código, temperatura com cache fora do caminho bloqueante,
executores para trabalho pesado, logs 0700/0600, rate limiter com poda, TLS
validado/regenerado, histórico por tempo.

### Android/Kotlin — 29 achados confirmados, 6 suspeitas

Principais: um único stream com vários donos que se sabotavam (dashboard,
painel, serviço, `onStop`); rede com tela apagada; coletor de alertas vazando
a cada rotação; `MonitorService` podia não chamar `startForeground` a tempo;
QR duplicado e câmera ligada fora da aba; código de uso único gasto antes de
saber se dava para salvar; IME assíncrono podia colar no campo errado,
inclusive senha; painel de colagem desligado prendia o usuário; alertas
concorrentes e estado atravessando Macs; `ApiClient` sem limite de
corpo/`callTimeout` e TLS degradando em silêncio; Keystore orfanando dados;
histórico do celular apagável por cancelamento; mDNS sem fila/retry; settings
salvos de cópia velha; DataStore sem catch; rotação perdia tela/formulário;
widget acordando rede; revogar/esquecer ignorando resultado.

Correções: leases por consumidor com prioridade e graça de 1,5 s, geração
invalidando callbacks, `ApiClient` cancelável, loops de rede em
`repeatOnLifecycle(STARTED)`, foreground síncrono, QR com trava atômica e
reset, pareamento persiste token logo após `/pair`, IME captura e revalida
alvo/Mac e cancela em `onFinishInput`, barra mínima com painel desligado,
alertas serializados com reset por Mac e notificação por Mac+tipo, limites de
corpo e fingerprint TLS inválido recusado, Keystore com lock, PhoneHistory
persistindo fora da main com fsync/rename, captura atômica de um `ClipData`,
mDNS serial com retry, settings transacionais, `rememberSaveable`,
acessibilidade (descrições, `Role.Button`, alvos de 48 dp), backoff só zera
após primeira mensagem válida.

### Contrato/web/docs/scripts/CI

Principais: **crítica** — `aggregate.seconds` float no agente e `Int` no
Android (modos lento/economia quebravam decode); `processes[].user` podia ser
`null`; preview achatava quebras de linha e colar corrompia texto multilinha;
backoff anulado pelo accept antes da autenticação; CI publicava release sem
depender do agente e sobrescrevia `v1.0.0`; `pip-audit || true` e checagem
play-services com `|| true` não podiam falhar; docs prometiam assinatura
release inexistente; web com timer/socket duplicados e vazamento de object
URLs; `install.sh` sem validar venv nem health-check; docs e contracts
divergindo do código sem validação.

Correções: DTOs (`seconds: Double`, `user: String?`), contracts com valores
reais e 4 novos (`health`, `devices`, `pair_request`, `clipboard_image_item`),
`agent/tests/test_contracts.py` validando contracts contra os modelos, web com
backoff/gerações corretos e nunca colando preview, CI com `needs`, permissões
mínimas, auditorias sem `|| true`, `assembleRelease` unsigned para validar R8,
`node --check`/`bash -n`/JSON no CI, `install.sh`/`uninstall.sh` endurecidos,
`.gitignore` cobrindo segredos e artefatos.

Após a rodada 1: 135 testes pytest verdes.

## Dependências Python (entre rodadas)

`pip-audit` encontrou 73 vulnerabilidades nos pins de 2024. Pins atualizados
e testados (`psutil 7.2.2`, `fastapi 0.168.3`, `uvicorn 0.58.0`,
`pydantic 2.14.4`, `zeroconf 0.154.1`, `qrcode 8.3.1`, `platformdirs 4.16.0`,
`Pillow 13.0.0`, `cryptography 51.0.1`, `pyobjc-framework-Cocoa 13.1` no
darwin; dev `pytest 9.2.0`, `pytest-asyncio 1.5.0`, `httpx 0.29.0`,
`ruff 0.17.8`). `pip-audit` limpo nos dois requirements. Ressalva: Starlette
TestClient com `httpx` está depreciado (sugere `httpx2`) — só warning.

## Rodada 2

### Agente Python — 20 grupos confirmados

O mais importante: a correção da rodada 1 estava furada — `access_log=False`
só desliga o access log HTTP; o uvicorn ainda logava em stderr
`WebSocket /api/v1/ws/stats?token=<token real> [accepted]`, que sob launchd
cai em `agent.err.log`. **Tokens já usados podem estar gravados no Mac** (ver
"ação recomendada" abaixo). Outros: ping adiando stats de intervalos longos;
monitor clipboard "zumbi"; `flock` síncrono congelando o event loop; flood e
frame binário no WS; fila clipboard entregue após revogação; ReDoS quadrático
no detector de segredos; rate limiter O(N) por chamada; executor compartilhado
esgotável; cliente lento atrasando coleta; reload de config com latência de
até 300 s; TLS com geração concorrente desencontrada; log rotacionado 0644;
fuzz de JSON local (`RecursionError`, NaN/Infinity); `file_lock` com deadlock
por grafia/symlink e fallback silencioso; config destruindo chaves futuras e
persistindo env; eventos clipboard fora de ordem; demo religando clipboard
real no reload.

Correções: `SensitiveQueryFilter` mascarando segredos em `msg` e `args`
(verificado ao vivo: `token=***`), `last_stats_at` separado do ping, monitor
com geração, trava/IO em executores dedicados (sample/processes/IO), drenagem
WS com rate-limit, eventos com `seq`/geração e purga em clear/revoke,
detector de segredos linear com novos padrões, rate limiter amortizado com
teto, broadcast fire-and-forget por cliente, poll local de 1 s por hash, TLS
sob trava validando EC P-256/validade/permissões, log rotacionado 0600, JSON
local com teto/profundidade/sem NaN, `file_lock` fail-closed com timeout,
config preservando chaves desconhecidas, demo com flag que nunca religa
clipboard/TLS/mDNS.

### Android/Kotlin — 32 itens

Graça de release apagando lease readquirido; troca de host/token/TLS sem
reiniciar transporte; supressão de alertas pela config e não pelo serviço
vivo; DataStore corrompido sem recuperação de escrita; JSON de Macs corrompido
virando lista vazia sobrescrita; histórico ilegível; credencial manual no
SavedState; pareamento perdendo token ao sair da tela; IME misturando Macs e
snapshot sobrescrevendo eventos; revalidação de alvo fail-open; revogar
dispositivo de outro Mac; leitura HTTP na main; toque em notificação/widget
sem navegar; FGS `dataSync` × limite do Android 15; rotação reiniciando
stream; `ApiClient` cast inseguro e LRU fechando cliente em uso; sockets com
retry infinito em config inválida; mDNS pendurado; Keystore sem tratamento;
thumbnail OOM; QR stale; widget cancelando por erro transitório; NaN/extremos
no domínio; string `10%%`.

Correções correspondentes em `android/**` (gate de release, lock de
transporte, `StreamConnectionKey` completa, heartbeat do serviço,
`ReplaceFileCorruptionHandler` com quarentena, JSON com resultado selado e
backup do bruto, credencial fora do SavedState, pareamento em escopo de
aplicação com validação, IME com geração/`ownerMacId`/merge, fail-closed,
`onTimeout` do FGS, LRU com refcount, mDNS com timeout/época, settings
compartilhados com cache de decrypt, PhoneHistory serializado, thumbnail com
bounds/downsample, widget com retry, sanitização de extremos). Novo
`AuditRound2Test.kt` (escrito, não executado localmente — sem Java).

### Web/CI/scripts/macos-app/docs

CI nascia vermelho pelo `pip-audit`; job Android com token de escrita no
`.git/config` executando código de PR; `.app` inexistente no CI apesar da doc;
ícone provavelmente não gerado (`python3` do sistema sem Pillow); agente
externo morto virando beco sem saída no app Swift; loop de crash; vazamento
de `URLSession`; CLI síncrona na main; parse do código de pareamento pegando
match errado; build sem validar Python/arquitetura; assinatura mascarando
erro; Info.plist sem `NSBonjourServices`; web sem refazer cargas na
reconexão; 401 atrasado apagando token novo; estáticos sem `Cache-Control`
(corrigido de fato na rodada 3); release sobrescrita com corrida main×tag;
wrapper Gradle fora do repo; `PAINELMAC_HOME`/`PAINELMAC_PORT` divergindo;
uninstall apagando config com agente vivo.

Correções: `persist-credentials: false` em todos os checkouts e `GH_TOKEN`
só nos passos de release em push; novo job **`macos-app`** (macos-15) que
compila o `.app`/DMG, faz smoke e publica na release; web refazendo só o que
não carregou, com token capturado por requisição; install gravando
home/porta no plist com health-check; uninstall sem apagar com agente vivo;
Swift assumindo agente externo morto, restart só zera após 60 s estáveis,
`URLSession` única, CLI assíncrona com timeout, parse ancorado, log 0600 com
rotação; build validando Python 3.11–3.13 arm64, ícone com Python do venv,
codesign sem engolir erro e verify `--deep --strict`; README com `.app`/DMG
como caminho principal.

Após a rodada 2: 178 testes pytest verdes, ruff limpo.

## Rodada 3 (verificação adversarial)

### Agente + web — 9 itens, nada de severidade alta

1. [Média] Máscara de token furada por percent-encoding
   (`?%74oken=<token>` autentica e logava em claro). Corrigido: a máscara
   decodifica o nome do parâmetro (até dupla codificação) antes de decidir.
2. [Média] Demo impossível de parear (home temporário não impresso; CLI
   gravava no home real). Corrigido: demo imprime código próprio na subida
   (uso único, TTL 12 h só na demo, isolamento mantido).
3. [Média] Slowloris: sem timeout de corpo/`limit_concurrency`/
   `timeout_graceful_shutdown`, SIGTERM não encerrava. Corrigido: prazo de
   10 s para o corpo (408), `limit_concurrency=64`,
   `timeout_graceful_shutdown=5`.
4. [Média-baixa] Coleta dormia sem acordar (cliente novo esperava até 300 s).
   Corrigido com evento de wake em conexão WS e `apply_config`.
5. [Média-baixa] Corrida de gravação do clipboard após clear/off e após
   desligar imagens. Corrigido: geração/feature validadas dentro da trava do
   store no `add_*`; desligar imagens avança a geração de imagens.
6. [Média-baixa] Imagem de 40 MP custava ~650 MB de RSS e ~6 s. Corrigido:
   uma decodificação para PNG limpo + miniatura, metadados limpos sem cópias
   via bytes, teto de 20 MP (screenshot 5K passa; 6K fica de fora).
7. [Baixa-média] Filtro de segredos só varria 256 KB. Agora varre o texto
   inteiro, mantendo linearidade.
8. [Baixa-média] Estáticos sem `Cache-Control`. Agora `no-cache` com ETag.
9. [Baixa] Surrogates JSON explodindo escrita/pareamento; monitor
   `alwaysDeny` nunca rechecado. Corrigidos (limpeza recursiva; recheque a
   cada 30 s).

Mais o filho órfão do `.app`: com `PAINELMAC_PARENT_PID` definida (o app passa
o próprio PID), o agente sai graciosamente se o pai sumir. Sem a variável,
comportamento idêntico (launchd/CLI).

Verificado e segurou: token ausente de logs no caminho normal, ping/stats,
flood WS fechado com 1008, flock sem travar o loop, ReDoS (11 padrões de
~1 MB em ≤0,09 s), reload em 1 s, TLS concorrente íntegro, payload 413,
fuzz de config/JSON sem crash, CSP e `textContent` na web, suíte verde nas
deps novas e antigas.

### Android — 18 itens, nenhum erro provável de compilação

Altas: navegação do pareamento fora da main; `save()` lendo replay velho e
navegando para UUID não salvo; erro transitório de IO congelando settings
pelo processo inteiro; miniatura de proporção extrema com OOM. Médias: aviso
de corrupção sumindo/preso; IDs duplicados derrubando `LazyColumn`;
estatísticas de outro Mac na tela; `enqueue` do widget derrubando processo;
cargas concorrentes do Clipboard VM; persistência do PhoneHistory sem
rollback; thresholds corrompidos e `decodeMacs` validando pouco; rotação
reiniciando transporte; vazamento de `Response`; QR com TLS inválido
degradando para HTTP e host aceito localmente mas rejeitado pelo OkHttp;
monitoramento não religando no boot. Baixas: alertas/quiet hours, IME
(captura na main, share sem `clipData`, surrogate no backspace, diálogo sem
scroll), widget stale/clipando em 2×1.

Todos corrigidos em `android/**`, com `AuditRound3Test.kt` (19 testes de
lógica pura, escritos e não executados — sem Java local). Mudança de
comportamento intencional: hosts com underscore ou IPv4 com zero à esquerda
agora são recusados (fail-closed); se algum Mac real usa isso, reparear com
host válido.

### CI/scripts/macos-app/docs — 13 itens

Alta: grupo de concorrência da release podia cancelar job pendente —
`queue: max` nos jobs que publicam. Médias: release não atômica com notas
mentindo (notas por arquivo + job finalizador `release-notes` que só afirma
APK+DMG após conferir os dois assets); tag `v*` com versão embutida divergente
(CI valida tag == pyproject/`__version__`/`versionName` e passa
`PAINELMAC_VERSION`); smoke do macos-app fraco (agora corpo do health, `GET /`,
run real com home temporário, pareamento + `/info` autenticado, `tls regen`,
`hdiutil verify`, mount read-only e codesign do app interno); macOS 13+ não
provado (`check-minos.sh` varre Mach-O e falha se `minos > 13.0`; Swift com
`-warnings-as-errors`); filho órfão (app passa `PAINELMAC_PARENT_PID`);
install/uninstall sem enxergar o app da barra de menus (detectam o processo e
abortam com mensagem); drift de dependências (checagem
`requirements.txt` × `pyproject.toml` no CI e `pip-audit` também no job macos
sobre o venv de build, cobrindo pyobjc/PyInstaller). Baixas: Swift
(`expectedTermination` por processo, health validando corpo, sondagens com
geração, menu desabilitado com agente parado, código regenerando se o alerta
ficar aberto), `build-app.sh` (Python validado para o plist, `--skip-agent`
com frescor, DMG antigo removido, assinatura de dentro para fora),
install/uninstall (arm64, instalação não-editável, guarda forte de
`CONFIG_DIR`), CHANGELOG/SEGURANCA/README (app/DMG, `app-agent.log`, release
parcial/mista, tokens antigos).

Supply chain sem correção automática possível aqui — riscos documentados em
`docs/DECISOES.md` com passos manuais: actions por tag mutável (fixar por SHA
oficial), wrapper Gradle fora do repo e sem `distributionSha256Sum` (gerar
com Java/Gradle e commitar), sem lock com hashes das transitivas.

## Estado final provado localmente

- **197 testes pytest verdes** (81 baseline → 135 → 178 → 197), ruff limpo no
  escopo do CI (`ruff check .` em `agent/`).
- `node --check agent/painelmac/web/app.js` OK; `bash -n` em install,
  uninstall, `build-app.sh` e `check-minos.sh` OK; YAML do CI parseável;
  13 contracts JSON válidos; `macos-app/build-app.sh --dry-run` OK com
  Info.plist válido; checagem de drift de dependências OK.
- Android e Swift **não compilados localmente** (sem Java/Swift neste
  ambiente): revisão estática apenas. Só o CI prova.

## O `.app` (empacotamento)

Casca Swift/AppKit mínima (macOS 13+, arm64, `LSUIElement`, só barra de
menus) em `macos-app/`; agente Python embutido via PyInstaller onedir em
`PainelMac.app/Contents/Resources/agent/painelmac-agent`, sem depender do
Python do usuário. Menu: estado/porta, código de pareamento com copiar, abrir
painel web, ligar/desligar clipboard com confirmação de privacidade, iniciar
no login (`SMAppService`), reiniciar/iniciar, sobre e sair. Acompanha agente
externo sem duplicar e assume se ele morrer; restart limitado; health local a
cada 5 s validando o corpo; mesmo `~/.painel-mac/` e logs da CLI.
`macos-app/build-app.sh` monta bundle + ícone desenhado por código, assina
ad-hoc de dentro para fora, verifica `--deep --strict`, confere `minos` e gera
`PainelMac.dmg` com symlink para Aplicativos. Sem assinatura paga/notarização:
a primeira abertura exige liberar em Ajustes → Privacidade e Segurança →
Abrir Mesmo Assim. O job `macos-app` do CI (macos-15) compila, faz smoke
forte e publica o DMG na release; **o `.app` nunca foi compilado de verdade
ainda** — PyInstaller + pyobjc 13.1 + codesign deep/strict são o maior risco
imediato e só a primeira execução do CI macOS prova.

## Ação recomendada no Mac (tokens antigos em log)

Antes da máscara da rodada 2, o token do WebSocket podia ir para
`~/Library/Logs/painel-mac/agent.err.log` em claro. Após atualizar o agente:
revogar os dispositivos pareados, reparear e apagar/rotacionar os logs
antigos. A máscara nova não apaga o passado.

## Riscos restantes / só aparelho real prova

- CI macOS: swiftc com `-warnings-as-errors`, PyInstaller com deps novas,
  iconutil, codesign sobre onedir em Resources, hdiutil, CLI congelada,
  `check-minos.sh`, `pip-audit` do venv de build (transitiva vulnerável deixa
  o job vermelho até atualizar — intencional).
- MacBook real: Gatekeeper/quarentena/translocation, login item e aprovação,
  firewall/rede local/Bonjour/mDNS na LAN, Pasteboard Privacy no macOS
  27.2.1, sleep/wake, macOS 13 real, install/uninstall com o app aberto.
- Fire HD 8 real: instalar APK, parear por código/QR, IME (diálogos, senha,
  colar imagem), clipboard/imagens, modo painel/energia e nenhuma rede com
  tela apagada, widget, FGS/boot, câmera QR.
- Release `v1.0.0` é canal atual sobrescrito a cada push; com o finalizador,
  notas só afirmam os dois arquivos quando ambos são do mesmo commit, mas a
  janela parcial/mista continua existindo durante a publicação.
- Cota de artifacts da conta GitHub estourada; release é o caminho de entrega.
- Slowloris/watchdog/demo provados em nível ASGI/lógica, não com uvicorn real
  segurando socket nem matando processo de verdade; imagem sem medição de RSS
  na correção.
- Depreciação do TestClient (`httpx` → `httpx2`) pendente como warning.
