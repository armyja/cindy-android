package dev.armyja.cindylite.agentnet

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Persistent keys belong to this account and installation, independently of short-lived login tokens. */
internal class AgentSecretStore(context: Context, slot: String, deviceId: String) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "agent-$slot"))
    private val binding = "cindylite.agent.identity.v2/$slot/$deviceId".toByteArray()

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "cindylite.agent.v2"
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!create) throw IOException(tr(R.string.lite_agent_key))
        val spec = KeyGenParameterSpec.Builder(
            alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(spec)
            generateKey()
        }
    }

    fun read(): JSONObject? {
        try {
            val ciphertext = try {
                file.readFully()
            } catch (_: FileNotFoundException) {
                if (file.baseFile.exists()) throw IOException()
                return null
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, ciphertext, 0, 12))
            cipher.updateAAD(binding)
            val bytes = cipher.doFinal(ciphertext, 12, ciphertext.size - 12)
            val value = try { JSONObject(bytes.decodeToString()) } finally { bytes.fill(0) }
            check(value.opt("version") == 2 && encodedBytes(value.optString("seed"), 32))
            check(value.has("rootPublicKey") == value.has("certificate"))
            return value
        } catch (_: Exception) {
            // Do not silently replace a pinned identity if the OS keystore is locked.
            throw IOException(tr(R.string.lite_agent_unlock))
        }
    }

    fun create(): JSONObject {
        val entropy = ByteArray(32).also(SecureRandom()::nextBytes)
        val seed = try { agentBase64(entropy) } finally { entropy.fill(0) }
        return JSONObject().put("version", 2).put("seed", seed).also(::save)
    }

    fun save(value: JSONObject) {
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            cipher.updateAAD(binding)
            check(cipher.iv.size == 12)
            val plaintext = value.toString().toByteArray()
            val sealed = try { cipher.doFinal(plaintext) } finally { plaintext.fill(0) }
            val output = file.startWrite()
            try {
                output.write(cipher.iv)
                output.write(sealed)
                file.finishWrite(output)
            } catch (error: Exception) {
                file.failWrite(output)
                throw error
            }
        } catch (_: Exception) {
            throw IOException(tr(R.string.lite_agent_store))
        }
    }
}
