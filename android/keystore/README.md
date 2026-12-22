# Keystore de debug

`debug.keystore` (neste diretório) é a chave de assinatura dos builds
**debug** do app. Ela é versionada de propósito — é a única exceção à
regra `*.keystore` do `.gitignore` da raiz — para a assinatura de debug
ser a mesma no CI e em qualquer máquina: assim um APK debug novo instala
por cima do anterior sem desinstalar (dados, pareamento e o teclado IME
habilitado sobrevivem à atualização).

O `app/build.gradle.kts` só usa este arquivo **se ele existir**
(`file.exists()`). Sem ele, o build local cai no debug keystore padrão
do AGP (`~/.android/debug.keystore`) e não quebra — só perde a
assinatura estável.

## Geração (uma vez)

Gerado pelo workflow manual do CI, ou localmente com:

```sh
keytool -genkeypair -v \
  -keystore android/keystore/debug.keystore \
  -alias androiddebugkey \
  -keyalg RSA -keysize 2048 -validity 36500 \
  -storepass android -keypass android \
  -dname "CN=Painel Mac Debug, O=Painel Mac, C=BR"
```

Alias `androiddebugkey` e senhas `android`/`android` são os valores
padrão de debug do Android — não são segredo.

## Risco aceito

Quem tiver este arquivo pode assinar um APK que o Android aceita como
atualização de uma instalação **debug** deste app. Isso é aceito porque:

- vale só para debug; release usa chave própria via variáveis de
  ambiente (`KEYSTORE_PATH` etc.) e nunca entra no repositório;
- o app é de uso pessoal, instalado manualmente, sem distribuição
  pública do APK debug;
- a alternativa (chave debug diferente a cada build do CI) obrigaria
  desinstalar a cada atualização, perdendo pareamento e configurações.

Se um dia o APK debug for distribuído para terceiros, esta chave deve
ser trocada e o arquivo removido do repositório.
