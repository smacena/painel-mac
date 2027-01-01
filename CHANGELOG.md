# Changelog

Formato baseado em [Keep a Changelog](https://keepachangelog.com/pt-BR/1.1.0/),
versionamento [SemVer](https://semver.org/lang/pt-BR/).

## [1.3.1] - 2027-01-01

Rodada 8, da auditoria v5 (R8-1 a R8-7): correção do teclado na
release, token no re-pareamento, `.local` no Android 9, smoke do
painel, Dependabot só major/minor, webhooks Discord e textos da
barra de menus.

## [1.3.0] - 2026-12-28

Rodada 7, da auditoria v4 (itens R7-1 a R7-6, R7-8, R7-9 e R7-11;
R7-7 e R7-10 fora desta rodada). Versão declarada 1.3.0 no agente,
no Android (`versionCode` 4) e no bundle do app do Mac; o README
aponta o download para a estável `v1.3.0`.

### Corrigido
- **R7-1:** o teste de fumaça do teclado no CI falha em vez de ser
  pulado em silêncio (`strictSmoke=true` + trava de `skipped`).
- **R7-2/R7-4/R7-5:** filtro de segredos igual no agente e no
  Android, com casos compartilhados em
  `contracts/secret_cases.json`; caminho só com 2+ barras ou
  extensão conhecida e sem `+`/`=`; webhooks Slack/Discord
  bloqueiam.
- **R7-3:** item curto do Mac cola/fixa/exibe com o Mac em repouso
  (cache em memória da prévia certamente completa e dos textos já
  buscados); prévia truncada nunca é conteúdo.
- **R7-6:** pareamento sem rede usa o nome `.local` e avisa "Mac
  sem rede local" (CLI, banner e janela do app do Mac); nenhum QR
  com `127.0.0.1`.
- **R7-8:** o CI falha quando houver Pillow corrigido no PyPI,
  obrigando remover a exceção do CVE-2026-137940.
- **R7-9:** rotação de log copia para `.1` e trunca o original,
  limitando também o processo em execução, com verificação
  periódica.
- **R7-11:** re-parear o mesmo aparelho com o token atual substitui
  o dispositivo antigo sem contar no limite de 10.

## [1.2.0] - 2026-12-27

Rodada 6, da auditoria v3 (itens N8–N19, mais as pontas que faltavam
do N2 no Android e do N6 no `agent.out.log`). A v3 foi auditada sobre
o commit antigo `760ebdc`, o mesmo da v2: os itens N1–N7 dela já
estavam feitos na Rodada 5. Versão declarada 1.2.0 no agente, no
Android (`versionCode` 3) e no bundle do app do Mac; o README aponta
o download para a estável `v1.2.0`.

### Corrigido
- **N8:** colar no Android não perde mais as quebras de linha — o
  agente marca `truncated` sempre que a prévia difere do texto e o
  app busca o texto completo antes de colar/fixar/exibir.
- **N9:** o app Android trata o fechamento do WebSocket (`onClosing`):
  token revogado, histórico desligado e limite aparecem como o erro
  real, sem reconexão sem fim.
- **N10:** copiar de planilha com imagens ligadas registra texto e
  imagem (os dois itens); o texto das células não se perde.
- **N11:** o anúncio mDNS não usa `127.0.0.1` nem IP velho: o
  endereço é conferido periodicamente e reanunciado quando muda.
- **N12:** memória "usada" passa a ser `total - available`, batendo
  com o percentual mostrado.
- **N13:** renomear um Mac corta o nome em 80 caracteres (sem
  caracteres de controle): nome longo não faz o Mac sumir da lista.
- **N14:** parear de novo o mesmo Mac revoga o dispositivo anterior
  e "Remover" tenta revogar no agente, avisando se ele estiver
  inacessível.
- **N15:** o modo painel só fica sobre a tela de bloqueio na tela do
  painel; pareamento, configurações e demais telas exigem desbloquear.
- **N16:** temperatura é só para Mac Intel (amostrador `smc` do
  `powermetrics`); em Apple Silicon o recurso é informado como
  indisponível e o README não manda mais criar regra de `sudoers`
  para esse caso.
- **N17:** certificado TLS perto de expirar (≤ 30 dias) avisa no
  `status`, no `diagnose` e no app do Mac (menu + alerta); ao
  regerar, fica registro claro e o Android diz que o certificado
  mudou e é preciso parear de novo.
- **N18:** a janela de pareamento do app do Mac desenha o QR nela
  mesma (mesmo formato `painelmac://pair?…` de sempre), não reabre
  ao fechar e não manda mais usar terminal.
- **N19:** itens expirados do histórico do celular são removidos do
  arquivo ao carregar, não só da memória.
- **Pontas da Rodada 5:** filtro de segredos do Android alinhado ao
  do agente (N2: caminhos de arquivo não são descartados) e
  `agent.out.log` também rotaciona acima de 1 MB (N6).


## [1.1.0] - 2026-12-25

Rodada 5, da auditoria v2 (itens N1–N7). Versão declarada 1.1.0 no
agente, no Android (`versionCode` 2) e no bundle do app do Mac.

### Corrigido
- **N1:** nova release estável `v1.1.0` como a "Latest" do GitHub,
  com APK, DMG e `SHA256SUMS`; a `v1.0.0` antiga fica marcada como
  obsoleta (não instalar: o APK dela é anterior à chave fixa). O
  canal `latest` continua sendo a pré-release móvel da `main`.
- **N2:** o filtro de segredos não descarta mais caminhos de arquivo
  comuns (ex.: `/Users/.../Relatorio2026_final-v2.pdf`); contador de
  itens ignorados em `painelmac clipboard status`, sem o conteúdo.
- **N3:** o filtro ignora CPF com dígitos verificadores válidos,
  número de cartão que passa no Luhn e token hexadecimal longo em
  contexto de segredo. Senhas curtas (< 20 caracteres) continuam
  não detectadas — limite documentado no README e em
  `docs/SEGURANCA.md`.
- **N4:** o código de pareamento copiado pelo menu do app do Mac é
  declarado `org.nspasteboard.ConcealedType`: não entra no histórico
  da área de transferência; colar em outro app continua funcionando.
- **N6:** `agent.err.log` (launchd) rotaciona na inicialização do
  agente ao passar de 1 MB (um backup `.1`, permissão 0600), e o
  `pip` da instalação/build é fixado por versão (`pip==26.3.1`).

### Alterado
- **N5:** GitHub Actions fixadas pelo SHA completo do commit, com a
  versão em comentário e verificação no CI.
- **N7:** reorganização interna do teclado de colagem e da tela de
  dispositivos do Android, sem mudança de comportamento.

## [1.0.0] - 2026-12-20

### Adicionado
- App do Mac (`PainelMac.dmg` na release): casca Swift de barra de
  menus com o agente embutido (PyInstaller), sem precisar de terminal
  nem do Python instalado — caminho principal de instalação no Mac.
  Código de pareamento pelo menu, histórico da área de transferência
  liga/desliga, início no login, assume sozinho se um agente externo
  (install.sh) parar, e o agente filho sai junto se o app morrer
  (`PAINELMAC_PARENT_PID`).
- Agente Python para macOS: métricas (CPU, memória, disco, rede, bateria,
  uptime, processos), histórico de 1 hora, janela agregada média/pico e
  coleta adaptativa.
- Pareamento por código de uso único com token por dispositivo (só o hash
  fica no Mac) e revogação individual.
- Painel web servido pelo agente, com pareamento por código.
- Histórico da área de transferência opt-in (texto e imagens), só em
  memória, com filtros de privacidade.
- App Android (Kotlin/Compose) para Fire HD 8 e Android 8+: dashboard,
  detalhes, processos, alertas, teclado de colagem e modo painel dedicado
  com perfis de economia de energia.
- HTTPS opcional com certificado autoassinado e fixação por fingerprint.
- Modo demonstração (`painelmac run --demo`) e diagnóstico.
