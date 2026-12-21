package br.dev.painelmac.data.local

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import br.dev.painelmac.domain.TextCipher
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-GCM manual com chave do Android Keystore (sem security-crypto alpha).
 * Formato guardado: "v1:" + base64(IV de 12 bytes + texto cifrado).
 */
class KeystoreCrypto(private val alias: String) : TextCipher {

    /**
     * Cifra sob o mesmo lock da criação/leitura da chave: nenhuma corrida
     * entre instâncias (tokens x clipboard) cria chave duplicada nem lê
     * chave pela metade. Falha vira IllegalStateException mapeada — quem
     * chama trata como erro de escrita, nunca como sucesso.
     */
    override fun encrypt(plainText: String): String {
        return try {
            // Só o acesso/criação da chave é serializado; o Cipher é local.
            val key = synchronized(KEY_LOCK) { getOrCreateKeyLocked() }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            require(iv.size == IV_LENGTH) { "IV inesperado do Keystore" }
            val encrypted = cipher.doFinal(
                plainText.toByteArray(Charsets.UTF_8),
            )
            val combined = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
            PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (error: IllegalStateException) {
            throw error
        } catch (error: Exception) {
            throw IllegalStateException(
                "Falha ao criptografar com o Keystore " +
                    "(${error.javaClass.simpleName})",
                error,
            )
        }
    }

    override fun decrypt(cipherText: String): String? {
        if (!cipherText.startsWith(PREFIX)) return null
        if (cipherText.length > MAX_CIPHERTEXT_CHARS) return null
        return try {
            val combined = Base64.decode(
                cipherText.substring(PREFIX.length), Base64.NO_WRAP,
            )
            if (combined.size <= IV_LENGTH) return null
            val iv = combined.copyOfRange(0, IV_LENGTH)
            val encrypted = combined.copyOfRange(IV_LENGTH, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // Decifrar nunca cria chave: chave ausente = dado ilegível.
            // Leitura da chave sob o lock (sem corrida com a criação).
            val key = synchronized(KEY_LOCK) { existingKey() } ?: return null
            cipher.init(
                Cipher.DECRYPT_MODE, key,
                GCMParameterSpec(GCM_TAG_BITS, iv),
            )
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (error: Exception) {
            // Chave invalidada (troca de bloqueio de tela etc.): tratar como
            // dado ilegível em vez de derrubar o app.
            null
        }
    }

    private fun existingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val entry = keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry
        return entry?.secretKey
    }

    /** Chamado sempre sob KEY_LOCK. */
    private fun getOrCreateKeyLocked(): SecretKey {
        existingKey()?.let { return it }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE,
        )
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        /** Um lock só para todas as instâncias: criação de chave é atômica. */
        private val KEY_LOCK = Any()
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val PREFIX = "v1:"
        private const val IV_LENGTH = 12
        private const val GCM_TAG_BITS = 128
        private const val MAX_CIPHERTEXT_CHARS = 32 * 1024 * 1024

        const val ALIAS_TOKENS = "painelmac_tokens"
        const val ALIAS_CLIPBOARD = "painelmac_clipboard"
    }
}
