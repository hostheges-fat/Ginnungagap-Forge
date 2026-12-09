/*
OpenDroidChat Keystore Encryption Util
Copyright (C) 2025-2026 HOE Team. All rights reserved.
The source code is open-sourced under the MIT License.
*/
package com.hoeteam.opendroidchat.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val KEY_ALIAS = "llm_api_key_master_key"
private const val GCM_TAG_LENGTH = 128

/** Testable boundary for the credential storage layer. */
internal interface ApiKeyCipher {
    fun encrypt(plainText: String): CiphertextWrapper
    fun decrypt(wrapper: CiphertextWrapper): String
}

/** Encrypted data and its initialization vector. */
data class CiphertextWrapper(val ciphertext: ByteArray, val iv: ByteArray)

/**
 * Android Keystore AES-GCM helper.
 *
 * Key creation is intentionally restricted to encryption. Decryption only reads an existing
 * alias; if that alias is missing, it fails closed instead of generating an unrelated key.
 */
internal class KeyStoreEncryptionUtil(
    private val keyAlias: String = KEY_ALIAS
) : ApiKeyCipher {

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun getOrCreateEncryptionKey(): SecretKey {
        val existingStore = loadKeyStore()
        if (existingStore.containsAlias(keyAlias)) {
            return existingStore.getKey(keyAlias, null) as? SecretKey
                ?: throw IllegalStateException("The stored API key alias is not an AES secret key.")
        }

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        )
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()

        generator.init(spec)
        return generator.generateKey()
    }

    private fun getExistingDecryptionKey(): SecretKey {
        val store = loadKeyStore()
        check(store.containsAlias(keyAlias)) {
            "The original API key encryption alias is missing; refusing to create a replacement."
        }
        return store.getKey(keyAlias, null) as? SecretKey
            ?: throw IllegalStateException("The existing API key alias cannot be loaded.")
    }

    override fun encrypt(plainText: String): CiphertextWrapper {
        val cipher = Cipher.getInstance(
            "${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}"
        )
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateEncryptionKey())
        return CiphertextWrapper(
            ciphertext = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8)),
            iv = cipher.iv
        )
    }

    override fun decrypt(wrapper: CiphertextWrapper): String {
        val cipher = Cipher.getInstance(
            "${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}"
        )
        cipher.init(
            Cipher.DECRYPT_MODE,
            getExistingDecryptionKey(),
            GCMParameterSpec(GCM_TAG_LENGTH, wrapper.iv)
        )
        return String(cipher.doFinal(wrapper.ciphertext), Charsets.UTF_8)
    }
}

/** Base64 storage helpers used by the existing DataStore JSON format. */
fun ByteArray.toBase64String(): String =
    android.util.Base64.encodeToString(this, android.util.Base64.NO_WRAP)

fun String.fromBase64String(): ByteArray =
    android.util.Base64.decode(this, android.util.Base64.NO_WRAP)

fun CiphertextWrapper.toStorageString(): String =
    "${ciphertext.toBase64String()}:${iv.toBase64String()}"

fun String.toCiphertextWrapper(): CiphertextWrapper {
    val parts = split(":")
    require(parts.size == 2) { "Invalid storage string format" }
    return CiphertextWrapper(parts[0].fromBase64String(), parts[1].fromBase64String())
}
