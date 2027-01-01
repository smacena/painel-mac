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

## Rodada 4 (auditoria externa, 2026-12-22) — CI/macOS/docs

Frente CI/macOS/docs dos itens A1–A14 da auditoria externa. Os itens
das frentes Python e Android (A2, A8, A9, A10, A13, A14) são
resumidos nos relatórios dessas frentes e integrados na publicação;
esta seção afirma só o que esta frente fez e conferiu.

- **A1 — chave debug estável.** Workflow manual *Generate debug
  keystore* gera uma vez `android/keystore/debug.keystore` (alias
  `androiddebugkey`, senhas `android`, RSA 2048, 36500 dias) e a
  fingerprint SHA-256 em `android/keystore/debug-cert-sha256.txt`,
  commitando os dois na `main`; idempotente, nunca regenera, falha
  se os arquivos divergirem. O job `android` confere o certificado
  do `app-debug.apk` (apksigner) contra a fingerprint versionada e
  falha — com instrução de rodar o workflow manual — se ela ainda
  não existir. Com os secrets `KEYSTORE_BASE64`,
  `KEYSTORE_PASSWORD`, `KEY_ALIAS` e `KEY_PASSWORD` cadastrados
  (só injetados em evento de publicação; parcial falha alto), o CI
  publica `app-release.apk` assinado como principal em vez do
  debug, conferindo que o certificado dele difere do debug. Sem
  secrets, debug é o padrão. Risco da chave pública aceito e
  registrado em `DECISOES.md`; usuário desinstala uma vez na troca
  (perde pareamento), depois atualiza por cima.
- **A3 — IME não lê texto.** Passo de grep no job `android` falha se
  `getTextBeforeCursor|getTextAfterCursor|getExtractedText|
  getSelectedText` aparecer no pacote `ime` (nem em comentário).
- **A4 — smoke na API do alvo.** Novo job `android-smoke` (ubuntu,
  JDK 17, KVM, `reactivecircus/android-emulator-runner@v2`, API 28,
  x86_64, target default, `connectedDebugAndroidTest`, permissões
  só de leitura, não publica). O job `android` depende dele: APK
  que não sobe na API 28 não é publicado.
- **A5 — identidade estável do app do Mac.** `build-app.sh` lê
  `CODESIGN_IDENTITY` (padrão `-`, ad-hoc). Com os secrets
  `MACOS_CERT_P12_BASE64`/`MACOS_CERT_PASSWORD`, o job `macos-app`
  importa o certificado autoassinado num keychain temporário
  (`set-key-partition-list`, identidade derivada do keychain ou da
  variável `MACOS_CODESIGN_IDENTITY`), assina com ele, confere no
  smoke que o app não saiu ad-hoc e apaga o keychain. Sem secrets
  (e sempre em PR), ad-hoc. Gatekeeper na primeira abertura
  continua; atualizações mantêm firewall/login com o certificado.
  Passos para o usuário criar/exportar o certificado em
  `AMBIENTE.md`.
- **A6 — canais, somas e provenance.** `main` publica na pré-release
  móvel `latest` (recriada a cada publicação, tag movida para o
  commit atual); tag `v*` publica release imutável (existente de
  outro commit = falha, nunca `--clobber`); `v1.0.0` antiga fica
  histórica, sem receber arquivos. Marcador de commit nas notas +
  comparação de ancestralidade: execução velha não sobrescreve
  `latest` mais novo nem afirma asset alheio; notas parciais por
  job e finalizador conferindo marcador, tag e assets. O
  finalizador baixa os assets publicados, gera o `SHA256SUMS` a
  partir deles e sobe junto (em `latest`, `--clobber` só do
  `SHA256SUMS` recalculado; em tag, divergência falha).
  `attest-build-provenance` para APK e DMG, só em push, com
  `id-token: write` + `attestations: write` só nesses dois jobs.
  Dispatch manual do CI na `main`/tag republica sem commit novo.
- **A7 — wrapper e cache.** `gradle/actions/wrapper-validation` e
  `setup-gradle` (cache, somente leitura em PR) nos jobs `android`
  e `android-smoke`; wrapper gerado sobe de 8.9 para 8.13. Novo
  workflow manual *Generate Gradle wrapper* gera o wrapper 8.13
  (jar + scripts) e commita, versionando o binário.
- **A11 — análise estática e cobertura no CI.** Cache pip no
  `setup-python`; job `agent` roda `mypy painelmac` e `pytest -q`
  (cobertura/piso via `addopts`, sem duplicar flags); job `android`
  roda `lintDebug` e `detekt` junto dos testes.
- **A12 — sem identificadores pessoais.** Nome real do Mac e IP real
  trocados por genéricos em README, docs e spec;
  `PAINEL-MAC-SPEC.md` movida para `docs/PAINEL-MAC-SPEC.md` com
  referências ajustadas.
- **Versões (decisão registrada):** AGP 8.13.2 + Gradle 8.13 +
  Kotlin 2.2.21 + Compose BOM 2025.12.01 em vez de AGP 9 — sem
  compilar local, o Compose novo exige `compileSdk` 37/AGP 9 e o
  salto conjunto é risco desnecessário para o Fire OS 7. Detalhe
  em `DECISOES.md`.

Proteções anteriores preservadas: `persist-credentials: false` em
todos os checkouts do CI, `GH_TOKEN` só nos passos de publicação,
secrets de assinatura só em evento de publicação, grupo
`painel-mac-release` com `queue: max`, artifact com
`continue-on-error` (cota), notas que só afirmam o conferido.

- **A2 — token válido nunca bloqueado.** `require_device` e o
  WebSocket validam o token antes do limitador: válido passa
  sempre; inválido recebe 429/4429 se o IP estiver bloqueado.
  `/pair` mantém o bloqueio na entrada. `RateLimiter` intacto.
- **A3/A4/A8 — teclado e smoke.** Backspace por
  `deleteSurroundingTextInCodePoints`, sem ler texto do campo
  (grep no CI trava a promessa); `ClipboardSetupActivity`
  exportada (engrenagem do IME); `androidTest` com smoke da
  MainActivity, tela de adicionar Mac e IME tolerante, rodando
  no job `android-smoke` (emulador API 28) que gateia a
  publicação do APK.
- **A7 — dependências.** Catálogo atualizado (core, activity,
  lifecycle, navigation, datastore, OkHttp 5.5.1 com revisão de
  `ApiClient`/`Sockets`, serialization, coroutines, CameraX,
  work), `compileSdk/targetSdk 36`, wrapper Gradle 8.13 com
  `distributionSha256Sum` oficial, Dependabot agrupando
  AndroidX. PRs antigos do Dependabot ficam superados.
- **A9 — Host e bind.** Middleware rejeita `Host` fora de IP
  literal/`localhost`/`*.local`/`*.ts.net`/nome da máquina com
  400 (inclusive `/health` e WS); config `bind` + `run --bind`.
- **A10 — código por IP.** Erros de pareamento contados por IP
  em memória (5 bloqueia só aquele IP, resposta 401 igual);
  teto global em disco sobe para 25.
- **A11 — portões.** mypy zerado no CI, cobertura mínima de
  80% (atual ~91%), testes de CLI, `lintDebug` + detekt.
- **A13 — TLS da CLI.** Contexto sem verificação só em
  loopback; host externo usa verificação padrão.
- **A14 — organização.** `server.py` virou pacote
  `painelmac/server/`; telas Kotlin divididas por tela; testes
  reagrupados por módulo. Agente: 197 → 247 testes. IME não
  foi dividido (risco sem compilar; registrado no código).

- **CI enxuto para o editor web.** O `ci.yml` da rodada 4 tinha 931
  linhas e não colava no editor web do GitHub; os blocos `run: |`
  longos viraram scripts versionados em `ci/scripts/*.sh` (corpos
  idênticos, publicação APK/DMG unificada com `ASSET_DESC`/
  `OTHER_JOB` via env) e o workflow caiu para 435 linhas, sem mudar
  jobs, needs, permissões, triggers, concurrency nem actions. O
  finalizador `release-notes` ficou inline de propósito: sem
  checkout, nada nele executa código do repositório. Única adição:
  a checagem de sintaxe do job `agent` agora inclui `ci/scripts/*.sh`.

### Pendências da rodada 4 (manuais)

- Rodar os workflows manuais **Generate debug keystore** e
  **Generate Gradle wrapper** e depois o CI na `main` (commit do
  `GITHUB_TOKEN` não dispara CI). Até a fingerprint existir, o job
  `android` falha de propósito com a instrução.
- Desinstalar o app do Fire uma vez e reparear (troca de chave).
- Certificado A5: criar o autoassinado e cadastrar os secrets
  (opcional; sem ele, ad-hoc como antes).
- Branch protection da `main` no GitHub (exigir PR + status checks,
  sem force-push) — atenção ao bypass para os workflows manuais que
  commitam na `main`, senão eles param (ver `DECISOES.md`).
- `distributionSha256Sum` do Gradle e pin de actions por SHA
  continuam pendências opcionais registradas na rodada 3.

## Rodada 5 — auditoria v2 (25/12/2026, commit auditado 760ebdc)

- **N1 — release estável.** Versão declarada 1.1.0 (agente,
  pyproject, Android versionCode 2, bundle macOS); README aponta
  o download para a estável `v1.1.0` e explica o canal `latest`
  (pré-release móvel da main). Publicação da tag e marcação da
  v1.0.0 como obsoleta são passos manuais/de publicação.
- **N2 — filtro de segredos.** Caminhos (`/…`, `~/…`), arquivos
  com extensão conhecida e URLs sem credencial/parâmetro
  sensível não são mais descartados pela heurística; padrões
  conhecidos intactos. `clipboard status` mostra contador
  acumulado de ignorados (só o número, arquivo 0600).
- **N3 — CPF/cartão/hex.** CPF com verificadores válidos e
  cartão que passa no Luhn são ignorados; hex ≥32 só com origem
  terminal ou contexto token/key/secret (64 hex continua sempre
  bloqueado). Senhas curtas: limite documentado, sem adivinhar.
- **N4 — pareamento.** Copiar o código no app do Mac declara
  `org.nspasteboard.ConcealedType`; não entra no histórico.
- **N5 — actions por SHA.** Todas as `uses:` fixadas por SHA de
  40 hex com versão em comentário; passo no CI
  (`ci/scripts/check-actions-pinned.sh`) reprova tag/branch.
- **N6 — log e pip.** `agent.err.log` rotaciona acima de 1 MiB
  na inicialização (um backup `.1`); pip fixado no install.sh
  e no build do app.
- **N7 — organização.** IME dividido (captura, imagens, painel
  Compose; service 1.571 → 381 linhas) e `DevicesScreens.kt`
  um arquivo por tela, sem mudar comportamento.
  `ClipboardPanelViewModel.kt` ficou como estava.

## Rodada 6 — auditoria v3 (27/12/2026, commit auditado 760ebdc)

A v3 foi auditada sobre o commit antigo `760ebdc`, o mesmo da v2, e
inclui os itens dela: **N1–N7 já estavam feitos na Rodada 5** (acima)
e não foram refeitos — só as pontas que faltavam entraram aqui (N2 no
Android e rotação do `agent.out.log` no N6). Os itens novos são
N8–N19. Versão declarada sobe para 1.2.0 (agente, pyproject,
Android `versionCode` 3, bundle macOS); README aponta o download
para a estável `v1.2.0`.

- **N8 — colar sem perder quebras de linha.** `truncated` verdadeiro
  sempre que a prévia difere do texto (agente) e o Android busca o
  texto completo antes de colar/fixar/exibir item do Mac, sem usar a
  prévia como conteúdo.
- **N9 — fechamento do WebSocket.** `onClosing` nos dois sockets do
  Android, entregando código/motivo uma única vez: 4401 vira "Token
  inválido" sem reconectar, 4409 mostra histórico desativado.
- **N10 — texto + imagem juntos.** Com imagens ligadas, copiar de
  planilha registra os dois itens (texto por último, no topo), com os
  filtros aplicados a cada um.
- **N11 — mDNS com endereço certo.** Nada de anunciar `127.0.0.1`;
  IP conferido periodicamente e reanunciado quando a rede aparece ou
  o endereço muda.
- **N12 — memória consistente.** `memory.used = total - available`,
  batendo com `percent` (contrato intacto).
- **N13 — nome longo.** Renomear corta em 80 caracteres e remove
  caracteres de controle, na gravação e no campo.
- **N14 — dispositivos acumulados.** Atualizar um Mac já salvo
  revoga o `deviceId` anterior; "Remover" tenta revogar e avisa se o
  Mac estiver inacessível.
- **N15 — tela de bloqueio.** `showWhenLocked` só com a rota do
  painel visível; demais telas exigem desbloquear.
- **N16 — temperatura só Intel.** Em `arm64`,
  `features.temperature = false` mesmo com a configuração pedindo,
  explicação no `diagnose` e README/SEGURANCA sem instrução de
  `sudoers`/`powermetrics` para Apple Silicon.
- **N17 — certificado TLS.** Aviso 30 dias antes no `status`, no
  `diagnose` e no app do Mac (menu + um alerta por execução, lendo
  `~/.painel-mac/tls/cert.pem`); ao regerar, aviso claro registrado;
  no Android, "o certificado do Mac mudou, pareie de novo".
- **N18 — janela de pareamento do Mac.** Fechar não reabre com código
  novo; o QR é desenhado na própria janela (CoreImage
  `CIQRCodeGenerator`) codificando a linha `URL do QR:` da CLI
  embutida — mesmo formato `painelmac://pair?…`, sem remontar a URL;
  menção a terminal removida.
- **N19 — expirados no celular.** Ao carregar o histórico do
  aparelho, se algo foi descartado por expiração, o arquivo é
  regravado.
- **Pontas N2/N6.** Filtro de segredos do Android alinhado ao do
  agente (caminhos/extensões conhecidas não são descartados, mesmos
  casos de `contracts/`); `agent.out.log` rotaciona acima de 1 MB na
  partida, como o `agent.err.log`.

## Rodada 7 — auditoria v4 (28/12/2026, commit auditado 9f645be)

Itens R7-1 a R7-6, R7-8, R7-9 e R7-11 aplicados; R7-7 (remover
APK/DMG da release v1.0.0) e R7-10 (PRs do Dependabot) ficam fora
desta rodada de código. Versão declarada 1.3.0 (Android
`versionCode` 4); README aponta para a estável `v1.3.0`.

- **R7-1 — smoke do teclado estrito.** No CI, o job
  `android-smoke` passa `strictSmoke=true`: `ime enable`/`ime set`/
  navegação falhando reprova o teste em vez de pular; passo extra
  reprova o job se qualquer teste instrumentado sair `skipped` (ou
  se o XML de resultados sumir). Em aparelho real, sem o argumento,
  o comportamento tolerante continua.
- **R7-2 — filtros iguais nos dois lados.** O agente ganhou os
  prefixos que só o Android conhecia (`sk_live_`/`sk_test_`,
  `glpat-`, `npm_`, `AIza`); `contracts/secret_cases.json` (58
  casos) é lido pelos testes do agente e do Android, com segredos
  falsos em `parts` concatenadas para não disparar o secret
  scanning. Casos dependentes do app de origem marcados
  `source_dependent`.
- **R7-3 — colar com o Mac em repouso.** Cache em memória no app:
  prévia certamente completa (`truncated` falso e agente ≥ 1.2.0)
  e textos completos já buscados na sessão colam/fixam/exibem sem
  rede; agente antigo mantém busca obrigatória; prévia truncada
  nunca é conteúdo.
- **R7-4 — exceção de caminho estreita.** Caminho só com 2+ barras
  ou extensão conhecida, e `+`/`=` derrubam a exceção em qualquer
  forma (inclusive `~/`).
- **R7-5 — webhooks.** `hooks.slack.com/services/` e
  `discord.com/api/webhooks/` seguidos de identificadores bloqueiam
  nos dois lados; host de documentação sem identificador passa.
- **R7-6 — QR sem rede.** Sem IP anunciável, o pareamento usa o
  nome `.local` (hostname do sistema, o que o Bonjour resolve) e
  avisa "Mac sem rede local" na CLI, no banner e na janela do app
  do Mac (detecção pelo host da URL do QR); nenhum QR sai com
  `127.0.0.1`. Formato de pareamento intacto.
- **R7-8 — prazo da CVE do Pillow.** Passo no CI
  (`ci/scripts/check-pillow-cve.py`) consulta o PyPI e falha
  quando existir Pillow estável acima de 13.0.0, obrigando
  atualizar o pin e remover o `--ignore-vuln CVE-2026-137940`;
  rede fora não reprova o CI.
- **R7-9 — rotação que limita o processo.** Rotacionar copia para
  `.1` e trunca o original no mesmo inode (o `launchd` segue
  escrevendo nele, do início), com verificação periódica a cada
  30 s no poll existente; symlink nunca é seguido.
- **R7-11 — re-parear no limite.** `POST /api/v1/pair` aceita
  `Authorization` opcional: token válido substitui o dispositivo
  antigo na mesma gravação, sem contar no limite de 10, e fecha os
  WebSockets dele (4401); token inválido/ausente mantém o
  comportamento atual. Adição compatível, `api_version` 1.

## Rodada 8 (auditoria v5, 2027-01-01)

- **R8-1:** v1.3.1 a partir da main, com a correção do teclado
  (`1ffd391`) e os demais itens desta rodada.
- **R8-2:** o app envia o token salvo só para o mesmo
  endereço/porta (e fingerprint com TLS) ao re-parear.
- **R8-3:** Android < 12 resolve `.local` pelo anúncio mDNS
  (TXT `host`); sem anúncio, erro explicativo.
- **R8-4:** smoke espera o painel do teclado e toca em espaço.
- **R8-5:** Dependabot ignora só major/minor da cadeia AGP;
  patch volta a ser proposto.
- **R8-6:** webhooks `discordapp.com` e `discord.com/api/vN/`
  bloqueiam nos dois lados, com casos compartilhados.
- **R8-7:** textos citam primeiro o app na barra de menus.
