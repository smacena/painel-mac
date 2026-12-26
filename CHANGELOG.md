# Changelog

Formato baseado em [Keep a Changelog](https://keepachangelog.com/pt-BR/1.1.0/),
versionamento [SemVer](https://semver.org/lang/pt-BR/).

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
