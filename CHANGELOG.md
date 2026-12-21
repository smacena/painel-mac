# Changelog

Formato baseado em [Keep a Changelog](https://keepachangelog.com/pt-BR/1.1.0/),
versionamento [SemVer](https://semver.org/lang/pt-BR/).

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
