# Decisões fora da especificação

Registradas durante a geração (20/12/2026), conforme a seção 17 da spec.

## Versões e ferramentas

- **Android:** AGP 8.13.2 + Kotlin 2.2.21 + Compose BOM 2025.12.01 +
  Gradle 8.13 (wrapper versionado no repo), com JDK 17, em vez de
  AGP 9 — ver "Rodada 4" no fim deste arquivo para o motivo.
  `minSdk` 26, `abiFilters` armeabi-v7a + arm64-v8a. (Conjunto
  anterior, rodadas 1–3: AGP 8.7.3 + Kotlin 2.0.21 + BOM 2024.12.01
  + Gradle 8.9 gerado no CI.)
- **Python:** dependências fixadas em versões estáveis verificadas no PyPI
  (atualizadas na rodada 2: psutil 7.2.2, FastAPI 0.168.3, uvicorn
  0.58.0, pydantic 2.14.4, zeroconf 0.154.1, qrcode 8.3.1,
  platformdirs 4.16.0, Pillow 13.0.0, cryptography 51.0.1,
  pyobjc-framework-Cocoa 13.1 só em darwin; dev: pytest 9.2.0,
  pytest-asyncio 1.5.0, httpx 0.29.0, ruff 0.17.8).
- **QR com ZXing** (`com.google.zxing:core` 3.5.3, Java puro): o ML Kit
  embutido (`com.google.mlkit:barcode-scanning`) puxa
  `play-services-mlkit-barcode-scanning` e `play-services-base/basement/tasks`
  como dependências transitivas — o CI pegou isso na execução #13, embora
  testes e `assembleDebug` tivessem passado. Para manter zero
  `play-services-*` (Fire OS sem Play Services), o leitor de QR usa ZXing
  sobre o plano Y da câmera. O CI confere a ausência a cada build.

## Segurança e dados

- **Token no Android:** AES-GCM com chave do Keystore, implementação
  manual, sem `security-crypto` (alpha). Histórico do celular e fixados
  com a mesma criptografia.
- **Código de pareamento** guardado em `~/.painel-mac/pairing.json`
  (permissão 600, só o hash), relido pelo servidor a cada tentativa: assim
  `painelmac pair` funciona com o agente rodando no launchd. O mesmo vale
  para `devices.json` (revogação pela CLI derruba o dispositivo).
- **`clipboard clear`** pela CLI usa token local ou arquivo de solicitação
  no diretório de configuração, sem expor rota nova.
- **Configuração recarregada** em execução: ligar/desligar clipboard e
  imagens pela CLI vale sem reiniciar o serviço quando possível.
- **Cleartext HTTP** permitido via `network_security_config` (rede local
  doméstica; HTTPS opcional disponível). Ver `SEGURANCA.md`.

## Interface

- Teclado Painel Mac é **só de colagem** (sem teclas de letras), conforme a
  spec; a busca ganhou um mini-teclado opcional para não depender de trocar
  de teclado só para filtrar.
- "Puxar para atualizar" virou botão **Atualizar** no dashboard.
- "Testar conexão" com código de pareamento só faz `GET /health`: o código
  é de uso único e não pode ser gasto no teste.
- Widget Glance incluído, mas opcional no Fire OS 7 (pode não exibir).

## Checklist pós-entrega (aparelho real, não bloqueia o código)

- [ ] `PainelMac.dmg` no MacBook: arrastar para Aplicativos, liberar o
      Gatekeeper, parear pelo menu, **Iniciar no login** aprovado nos
      Ajustes, aviso do firewall liberado.
- [ ] `install.sh` no MacBook: escolhe Python 3.13, cria atalho, launchd
      sobe no login, aviso do firewall liberado.
- [ ] Disco principal confere com o Finder (`/System/Volumes/Data`).
- [ ] Copiar texto/imagem no Mac aparece no teclado em até ~2 s;
      comportamento do Pasteboard Privacy no macOS 27.2.1.
- [ ] Fire HD 8: instala por APK, pareia por código, modo painel em tela
      cheia/paisagem, volta após reiniciar o tablet.
- [ ] Log do agente sem requisições com a tela do tablet apagada
      (modo Sob demanda) e ritmo 15 s/120 s no Máxima economia.
- [ ] Colar imagem em app que aceita e copiar/compartilhar onde não aceita.

## Auditoria rodada 1 (20/12/2026)

- **`aggregate.seconds` é float** (janela real, ex.: `2.0`), e
  `processes[].user` pode ser `null`. O DTO Android tratava os dois como
  `Int`/`String` não-nulos e quebraria ao desserializar; corrigido para
  `Double`/`String?`. Os exemplos em `contracts/` agora trazem os valores
  reais (float, `image: null`, `user: null`) e
  `agent/tests/test_contracts.py` valida cada contrato contra o modelo
  Pydantic — exemplo e agente não divergem mais em silêncio.
- **`/docs`, `/redoc` e `/openapi.json` desligados.** A spec (§12) previa
  exportar o OpenAPI, mas numa API de rede local com token não há ganho em
  servir o esquema a quem estiver na rede; a referência é `docs/API.md` +
  `contracts/`.
- **`painelmac clipboard status` sem contagem de itens.** A spec (§6.10)
  pedia "quantidade de itens", mas o histórico vive só na memória do
  processo do agente e o `status` é outro processo: ele mostra a
  configuração e se o agente responde, sem inventar uma contagem. Contar
  exigiria uma rota nova só para isso.
- **Spec §11 (painel web) está desatualizada.** Ela fala em dois gráficos,
  cartão "Digite o token" e `painelmac qr`. O painel real tem um gráfico
  (CPU + memória), pareamento por código de uso único na própria página e
  a seção de área de transferência. Vale o comportamento descrito no
  README/`docs/API.md`, não o §11.
- **CI:** o job `android` passou a ter `needs: agent` (a release só sai com
  os testes do agente verdes; custo ~35 s em série, sem artifact entre
  jobs porque a cota estourou). `pip-audit` e a checagem de
  `play-services` perderam o `|| true` — vulnerabilidade conhecida deixa o
  CI vermelho até atualizar a dependência, em vez de passar despercebida.
  `assembleRelease` roda sem assinatura só para validar o R8; o APK
  publicado continua sendo o debug (ver `AMBIENTE.md`).
- **Logs do launchd:** o serviço roda com `PAINELMAC_NO_CONSOLE_LOG=1`; o
  log de verdade é o rotativo `~/Library/Logs/painel-mac/agent.log`, e
  `agent.out.log`/`agent.err.log` ficam só para erros antes de o log
  abrir. Sem isso, cada linha saía duplicada.

## Auditoria rodada 2 (20/12/2026) — web/CI/scripts/app do Mac

- **App do Mac é o caminho principal de instalação** (`PainelMac.dmg`
  na release, arrastar para Aplicativos, liberar o Gatekeeper uma
  vez); `install.sh`/launchd virou a alternativa. Os dois usam a
  mesma `~/.painel-mac/`: trocar de um para o outro não exige parear
  de novo, e se o agente externo parar, o app assume sozinho.
- **Release `v1.0.0` é o canal atual** (decisão do usuário; **superado
  na rodada 4** — canais `latest`/`vX.Y.Z`, ver fim do arquivo): push na
  `main` republica APK + DMG nela, com título/notas atualizados por
  `gh release edit` (data + commit); tag `v*` publica na própria tag.
  Publicações nunca correm em paralelo (grupo de concorrência
  `painel-mac-release`, sem cancelar) — nem APK × DMG, nem main × tag.
- **Token de escrita em PR:** em vez de duplicar jobs build/release
  (sem artifact entre jobs por causa da cota, o APK não passaria de
  um para o outro), o vazamento prático foi fechado: checkout com
  `persist-credentials: false` em todos os jobs (token fora do
  `.git/config`) e `GH_TOKEN` citado só nos passos de release, que só
  rodam em push. Código de PR não recebe o token no ambiente.
- **Job `macos-app` no CI** (`macos-15`, `needs: agent`): compila o
  app/DMG, smoke de `--version`, `codesign --verify --deep --strict`,
  `diagnose`/`pair` do agente embutido com home temporário e health
  do modo demo na porta 18765; publica o DMG na release só em push.
  `pip-audit` subiu para 2.10.1 e passou a auditar também o
  `requirements-dev.txt`.
- **Build do app valida o Python** (3.11–3.13 arm64, inclusive o venv
  reaproveitado), gera o ícone com o Python do venv falhando o build
  se não gerar, assina só arquivos Mach-O sem engolir erro de
  `codesign` e declara `NSBonjourServices: _painelmac._tcp`.
- **Scripts:** `PAINELMAC_HOME`/`PAINELMAC_PORT` da instalação vão
  para o plist (porta inválida é erro claro), `launchctl enable`
  antes do bootstrap, atalho symlink relativo reconhecido, e o
  `uninstall.sh` não apaga config/logs com um agente ainda vivo
  (checa launchd, processo e health na porta).

## Auditoria rodada 3 (20/12/2026) — CI/scripts/app do Mac/docs

- **Concorrência da release com `queue: max`** nos jobs `android`,
  `macos-app` e no finalizador de notas: sem isso a fila do grupo
  `painel-mac-release` guardava um único job pendente e um terceiro
  cancelava o pendente, perdendo uma publicação em silêncio.
- **Notas da release por arquivo + finalizador:** cada job publica só
  o seu arquivo e as notas afirmam só ele ("publicação em andamento
  ou parcial"); o job `release-notes` (`needs: [android, macos-app]`,
  só em push) confere os dois arquivos presentes e só então afirma
  APK+DMG do mesmo commit. Release parcial/mista não mente mais.
- **Versão validada no CI:** `pyproject.toml`, `__version__` e
  `versionName` do Android têm que concordar, e tag `v*` tem que
  bater com a versão declarada — senão o CI falha antes de publicar
  binário com versão velha embutida. O build do app recebe
  `PAINELMAC_VERSION` da versão declarada e o smoke confere o
  `--version` impresso e a `version` do health.
- **Smoke do app fortalecido:** corpo do health conferido, painel web
  em `GET /`, agente real (não só demo) com home temporário, clipboard
  ligado, `tls regen` pela CLI embutida, pareamento pela API e
  `/info` autenticado (`features.clipboard` não pode ser `off`;
  `unavailable` no runner sem pasteboard é aviso, conferir no Mac
  real), `hdiutil verify`, mount somente-leitura do DMG com
  `codesign --verify` do app interno e desmontagem com trap.
- **macOS 13+ provado:** `macos-app/check-minos.sh` varre os Mach-O do
  bundle com `otool -l` e falha se algum `minos` passar de 13.0;
  `swiftc` compila com `-warnings-as-errors` (APIs depreciadas do
  Swift foram trocadas: `activate()`, `seekToEnd()`, `readToEnd()`).
- **`PAINELMAC_PARENT_PID`:** ao subir o agente embutido, o app passa
  o próprio PID nessa variável de ambiente; o agente sai sozinho se o
  pai sumir, em vez de virar órfão segurando a porta quando o app
  morre feio (crash/kill). Só vale para o filho do app — agente do
  launchd/terminal não recebe a variável.
- **install/uninstall enxergam o app:** os dois detectam o processo
  `PainelMac.app` (`pgrep -f`). O `install.sh` aborta com o app aberto
  (override `PAINELMAC_INSTALL_WITH_APP=1`) e, mesmo assim, confere o
  PID do serviço no launchd estável após o health — sucesso respondido
  pelo app com launchd em crash-loop não passa. O `uninstall.sh` não
  apaga config/logs com o app aberto (ele assumiria com o embutido).
  O install também exige arm64 (override
  `PAINELMAC_ALLOW_NON_ARM64=1`), instala o pacote sem `-e` e com
  `--no-deps` (dependências já fixadas do `requirements.txt`), e o
  uninstall só apaga a pasta de configuração se ela for absoluta, fora
  de pastas do sistema e contiver `config.json`/`devices.json`/
  `pairing.json`; no fim lista venv, backups `.venv.bak-*` e atalho
  que restaram.
- **Drift de dependências:** `agent/scripts/check-deps-drift.py`
  (só biblioteca padrão, `tomllib`) falha o CI se
  `agent/requirements.txt` divergir das dependências do
  `agent/pyproject.toml`. O `pip-audit` também roda no job do Mac
  sobre o `.build-venv` instalado (pyobjc darwin + PyInstaller, que o
  job Linux não enxerga), sem `|| true`.
- **Swift:** encerramento esperado virou conjunto por processo
  (`Set<ObjectIdentifier>`), health valida o corpo
  (`status: ok` + `version`, não só HTTP 200 — outro serviço na porta
  não é acompanhado como se fosse o agente), sondagens sobrepostas
  têm geração (resposta antiga não sobrescreve estado novo), itens do
  menu desabilitam com o agente parado (com item **Iniciar agente**
  no lugar de Reiniciar) e o código de pareamento regenera sozinho se
  o alerta modal ficar aberto 4+ minutos.
- **build-app.sh:** Info.plist gerado com o Python do venv validado
  (não o `python3` do PATH; `--dry-run` é a exceção, só plistlib),
  `--skip-agent` recusa binário mais velho que as fontes (override
  `PAINELMAC_ALLOW_STALE_AGENT=1`), DMG antigo removido no início do
  build, assinatura de dentro para fora por profundidade (Mach-O
  fundos, depois bundles `.framework`/`.app` internos, depois o app)
  mantendo `codesign --verify --deep --strict` como trava.

### Riscos de supply chain conhecidos (aceitos por ora)

- **Actions por tag, não por SHA:** `actions/checkout@v4` etc. são
  referências móveis; um comprometimento da action entraria no CI
  (mitigado por `persist-credentials: false` e token só nos passos de
  release em push). Fixar por SHA exige os SHAs confiáveis de cada
  action — não inventar de memória. Passo manual: para cada action,
  pegar o SHA do commit da tag na página oficial da action no GitHub,
  trocar `uses: actions/checkout@v4` por
  `uses: actions/checkout@<sha> # v4` e deixar o Dependabot propor as
  atualizações de SHA.
- **Wrapper do Gradle fora do repo (superado na rodada 4:** wrapper
  8.13 versionado via workflow manual + `wrapper-validation` no CI;
  resta opcional o `distributionSha256Sum`**):** `android/gradlew` e
  `gradle-wrapper.jar` não estão no repositório; o CI gera o wrapper
  com o Gradle pré-instalado no runner (`gradle wrapper
  --gradle-version 8.9`) e o `gradle-wrapper.properties` não tem
  `distributionSha256Sum`. Ou seja: a distribuição do Gradle baixada
  não é conferida por hash. Passo manual (numa máquina com
  Java/Gradle): `cd android && gradle wrapper --gradle-version 8.9
  --distribution-type bin`, commitar `gradlew`, `gradlew.bat` e
  `gradle/wrapper/`, e adicionar o `distributionSha256Sum` oficial da
  8.9-bin (página de checksums do Gradle) ao properties; depois o CI
  passa a usar o wrapper do repo e a validar o hash.
- **Sem lock com hashes das dependências Python:** as versões são
  fixadas (`==`) em `requirements.txt`/`pyproject.toml` e auditadas
  com `pip-audit`, mas sem `--require-hashes` um artefato trocado no
  índice com a mesma versão não seria detectado, e as transitivas
  resolvem na hora. Lock completo com hashes (ex.: `pip-compile
  --generate-hashes` ou `uv lock`) é o passo futuro; enquanto isso,
  o risco fica registrado aqui e em `SEGURANCA.md`.

## Rodada 4 (auditoria externa) — decisões

- **Chave debug pública versionada (A1), risco aceito.** A chave
  debug (`android/keystore/debug.keystore`, alias `androiddebugkey`,
  senhas `android`, RSA 2048, 36500 dias) é gerada uma vez pelo
  workflow manual *Generate debug keystore* e commitada na `main`
  junto da fingerprint SHA-256
  (`android/keystore/debug-cert-sha256.txt`). Ela é pública de
  propósito: qualquer pessoa pode assinar um APK que o Android
  aceita como atualização deste app. Aceito porque (a) sem chave
  estável cada build do CI tinha uma chave debug nova e o Fire
  recusava atualizar por cima, forçando desinstalar e perder o
  pareamento; (b) é uso pessoal num aparelho só, instalação manual;
  (c) a saída existe: secrets de assinatura release fazem o CI
  publicar `app-release.apk` em vez do debug. O CI confere a
  fingerprint do APK debug a cada build e falha se divergir ou se a
  fingerprint ainda não existir (com instrução de rodar o workflow
  manual). O workflow nunca regenera uma chave existente.
  Consequência para o usuário: **desinstalar uma vez** na troca para
  a chave versionada (perde o pareamento, repareia), depois
  atualiza por cima para sempre.
- **Versões Android sem AGP 9.** AGP 8.13.2 + Gradle 8.13 + Kotlin
  2.2.21 + Compose BOM 2025.12.01. Não subir para AGP 9 agora: sem
  compilar localmente (sem Java/Android SDK na máquina de
  desenvolvimento), toda a prova é o CI, e o Compose mais novo puxa
  `compileSdk` 37/AGP 9 — salto de toolchain + SDK + Compose de uma
  vez é risco desnecessário para um app que roda num Fire OS 7
  (API 28). O conjunto escolhido é o degrau estável anterior,
  compatível entre si e com JDK 17. Reavaliar AGP 9 quando houver
  como compilar/testar local ou necessidade concreta.
- **Canais de release: `latest` × `vX.Y.Z` (A6).** Push na `main`
  publica na pré-release móvel `latest`, recriada a cada publicação
  com a tag movida para o commit atual (arquivo de commit anterior
  nunca sobrevive misturado; janela em que `latest` está parcial ou
  ausente durante a publicação é aceita e sinalizada nas notas).
  Tag `v*` publica release imutável: se já existe de outro commit, a
  publicação falha — nunca `--clobber` numa `vX.Y.Z`. A `v1.0.0`
  antiga fica como está, histórica, sem receber mais arquivos.
  Marcador de commit nas notas + comparação de ancestralidade
  impedem execução velha de sobrescrever `latest` mais novo e o
  finalizador de afirmar assets de outro commit. `SHA256SUMS` é
  gerado pelo finalizador baixando os assets publicados (soma do
  que está lá, não do que o job acha que subiu) e attestation de
  provenance (SLSA/Sigstore) é gerada para APK e DMG em push.
  Dispatch manual do CI na `main`/tag republica sem commit novo.
- **Certificado estável do Mac é opt-in (A5).**
  `CODESIGN_IDENTITY` no `build-app.sh` (padrão `-`, ad-hoc). Com os
  secrets `MACOS_CERT_P12_BASE64`/`MACOS_CERT_PASSWORD` (certificado
  autoassinado de Assinatura de Código criado pelo usuário —
  passos em `AMBIENTE.md`), o CI importa num keychain temporário,
  assina com identidade estável e apaga o keychain; firewall e item
  de login sobrevivem à atualização. Gatekeeper na primeira
  abertura continua (sem notarização). Sem secrets, ad-hoc como
  antes; em PR os secrets nunca são injetados.
- **Lint, detekt, mypy, cobertura e smoke (A4/A11).** Job `agent`
  roda `mypy painelmac` e `pytest -q` com cobertura/piso vindos do
  `addopts` do `pyproject.toml` (CI não duplica flags). Job
  `android` roda `lintDebug` e `detekt` junto dos testes. Novo job
  `android-smoke` (emulador API 28 x86_64, KVM,
  `connectedDebugAndroidTest`, só leitura, não publica) gateia o
  job que publica o APK: app que não sobe na API do Fire HD 8 não
  chega à release. Custo: minutos em série antes da publicação.
- **IME não lê texto, travado por grep (A3).** O CI falha se
  `getTextBeforeCursor|getTextAfterCursor|getExtractedText|
  getSelectedText` aparecer no pacote do IME — nem em comentário,
  para a trava não ter exceção. O teclado só cola.
- **Wrapper versionado + cache (A7).** Workflow manual *Generate
  Gradle wrapper* gera e commita o wrapper 8.13 (jar binário
  incluído); CI usa `gradle/actions/wrapper-validation` (jar
  conferido contra checksums conhecidos) e `setup-gradle` com cache
  (somente leitura em PR). Gerar wrapper no CI virou só rede de
  segurança. `distributionSha256Sum` no properties continua
  pendência opcional (exige o checksum oficial da distribuição;
  não inventar de memória).
- **Spec movida e identificadores genéricos (A12).**
  `PAINEL-MAC-SPEC.md` foi para `docs/PAINEL-MAC-SPEC.md`; nome real
  do Mac e IP real viraram genéricos (`nome-do-mac.local`,
  `192.168.1.50`) em README, docs e spec. Exemplos em
  `contracts/` e testes das outras frentes ficam com elas.

- **Scripts do CI em `ci/scripts/` (rodada 4).** Blocos longos do
  `ci.yml` vivem como scripts versionados para o workflow caber no
  editor web do GitHub; o finalizador de release segue inline por
  não fazer checkout. Comportamento inalterado.

### Pendências manuais da rodada 4

- [ ] Rodar **Generate debug keystore** e **Generate Gradle
      wrapper** (aba Actions) e depois o CI na `main` — nessa ordem,
      antes de esperar CI verde/publicação nova.
- [ ] Desinstalar o app do Fire uma vez, instalar o APK da chave
      versionada e reparear.
- [ ] (Opcional) Criar o certificado autoassinado do Mac e
      cadastrar `MACOS_CERT_*` (passos em `AMBIENTE.md`).
- [ ] (Opcional) Secrets de assinatura release do Android, se um
      dia o risco da chave debug pública deixar de ser aceitável.
- [ ] Branch protection da `main` (Settings → Branches): exigir PR
      e status checks (`agent`, `android-smoke`, `android`,
      `macos-app`) e proibir force-push. Atenção: os workflows
      manuais commitam direto na `main` com o `GITHUB_TOKEN` — se a
      proteção exigir PR sem exceção, eles param de funcionar; ou
      rode-os antes de proteger, ou configure bypass para o GitHub
      Actions, ou aceite gerar chave/wrapper via PR.

- **Pillow CVE-2026-137940 (2026-12-22):** advisory de ImageMath sem versão corrigida publicada (13.1.0 ainda não saiu); o projeto não usa ImageMath (teste de regressão trava isso) e o pip-audit do CI ignora só esse CVE até o bump para 13.1.0, quando o ignore sai.

- **OkHttp 5.3.2 (2026-12-22):** 5.5.x exige compileSdk 37 (ECH/Android 17) e o AGP 8.13 vai até 36; ficamos no 5.3.2 até a migração AGP 9/compileSdk 37.

- **Rodada 5 (auditoria v2, 2026-12-25).** Filtro de segredos:
  exceções de caminho/arquivo/URL valem só na heurística, nunca
  sobre padrões conhecidos; hex de 64 segue bloqueado sempre
  (SHA-256/token), demais hex ≥32 exige terminal/contexto;
  contador de ignorados persiste só o número (0600), sem
  conteúdo. Actions fixadas por SHA com Dependabot
  github-actions propondo atualização. Versão 1.1.0 para a
  estável virar a "Latest" do GitHub; `latest` segue pré-release
  móvel. IME dividido enfim (captura/imagens/painel), movimento
  mecânico conferido por multiset de linhas; compilação só o CI
  prova.

- **Rodada 6 (auditoria v3, 2026-12-27).** A v3 auditou o commit
  antigo `760ebdc` (o mesmo da v2), então N1–N7 já estavam feitos na
  Rodada 5; entraram os novos N8–N19 e só as pontas que faltavam
  (N2 no Android, `agent.out.log` no N6). Versão declarada 1.2.0
  (Android `versionCode` 3); README aponta para a estável `v1.2.0`.
  Decisões novas: (a) o QR da janela de pareamento do Mac codifica a
  linha `URL do QR:` que a CLI embutida já imprime — formato
  `painelmac://pair?…` intacto, sem o Swift remontar host/porta/
  fingerprint e sem risco de divergir do agente; fechar a janela não
  gera código novo (quem quiser outro pede pelo menu). (b) O aviso de
  certificado a ≤ 30 dias no app do Mac lê a validade direto de
  `~/.painel-mac/tls/cert.pem` (Security framework), sem depender de
  campo novo na API nem quebrar se o arquivo/HTTPS não existir; um
  alerta por execução do app mais item permanente no menu enquanto
  valer. (c) Temperatura é recurso só de Mac Intel: em Apple Silicon
  é informado indisponível e a documentação não manda criar regra de
  `sudoers` para um amostrador que não existe lá.

- **Rodada 7 (auditoria v4, 2026-12-28).** Versão 1.3.0 (Android
  `versionCode` 4). Decisões novas: (a) os casos do filtro de
  segredos vivem em `contracts/secret_cases.json`, lidos pelos dois
  lados, com segredos falsos em `parts` para o secret scanning não
  bloquear o push; (b) a exceção do CVE-2026-137940 do Pillow tem
  prazo automático — o CI falha quando houver versão corrigida no
  PyPI, em vez de data de revisão manual; (c) sem rede local o QR
  de pareamento usa o nome `.local` do hostname do sistema (não o
  `machine_name` configurado), porque é esse nome que o Bonjour
  resolve; (d) rotação de log copia e trunca no mesmo inode, nunca
  renomeia, para o descritor do `launchd` continuar limitado;
  (e) `POST /api/v1/pair` com `Authorization` válido substitui o
  dispositivo sem contar no limite — adição compatível ao contrato
  `api_version` 1, RateLimiter intacto (429 prévio continua valendo
  mesmo com token válido). R7-7 (assets da v1.0.0) e R7-10
  (Dependabot) fora desta rodada.

- **Dependabot Rodada 7 (2026-12-30).** Incorporados um a um com CI
  verde: Actions #20–#25, FastAPI #26, ZXing #27. Não incorporados,
  por incompatibilidade comprovada em CI: Kotlin 2.5.0 (#17, exige
  Gradle ≥ 8.14), Gradle 9.9.4 (#22, exige AGP novo), serialização
  1.13.0 (#19, metadata Kotlin 2.4) e AndroidX novo (#16, exige
  compileSdk 37 e AGP ≥ 9.1). A cadeia atual (Gradle 8.13 + AGP
  8.13.2 + compileSdk 36) fica até um incremento próprio de
  AGP/Gradle/compileSdk; o Dependabot ignora esses quatro até lá.
- **Rodada 8 (auditoria v5, 2027-01-01).** Versão 1.3.1. O
  resolvedor `.local` próprio só atua abaixo da API 31 e casa o
  nome salvo com o TXT `host` do anúncio; a regra do Dependabot
  cai quando a cadeia AGP 9.1+/compileSdk 37 entrar.
