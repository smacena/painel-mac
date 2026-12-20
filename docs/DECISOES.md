# Decisões fora da especificação

Registradas durante a geração (20/12/2026), conforme a seção 17 da spec.

## Versões e ferramentas

- **Android:** AGP 8.7.3 + Kotlin 2.0.21 + Compose BOM 2024.12.01 +
  compile/target SDK 35 + Gradle 8.9 (wrapper gerado no CI), em vez de
  AGP 9: conjunto conhecido e compatível, com JDK 17. `minSdk` 26,
  `abiFilters` armeabi-v7a + arm64-v8a.
- **Python:** dependências fixadas em versões estáveis verificadas no PyPI
  (psutil 6.1.0, FastAPI 0.115.5, uvicorn 0.32.0, pydantic 2.9.2,
  zeroconf 0.131.0, qrcode 7.4.2, platformdirs 4.3.6, Pillow 11.0.0,
  cryptography 43.0.3, pyobjc-framework-Cocoa 10.3.2 só em darwin).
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
