package dev.armyja.cindylite.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface SessionVault {
    val deviceId: String
    fun read(): String?
    fun write(refreshToken: String?)
}

/** Separate files and Keystore aliases prevent unrelated caches from replacing login data. */
internal enum class VaultSlot(val file: String, val alias: String) {
    LOGIN("global-session", "cindylite.global.refresh.v1"),
    CARD_RECEIPTS("card-receipts", "cindylite.answer.receipts.v1"),
    BUDDY_READS("buddy-reads", "cindylite.buddy.reads.v1")
}

internal class AndroidVault(
    private val context: Context, private val slot: VaultSlot = VaultSlot.LOGIN
) : SessionVault {
    private val session by lazy { AtomicFile(File(context.noBackupFilesDir, slot.file)) }
    override val deviceId by lazy {
        val prefs = context.getSharedPreferences("installation", Context.MODE_PRIVATE)
        prefs.getString("uuid", null) ?: UUID.randomUUID().toString().also {
            if (!prefs.edit().putString("uuid", it).commit()) throw AuthException("STORAGE")
        }
    }

    private fun key(): SecretKey {
        val alias = slot.alias
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(
            alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec)
            generateKey()
        }
    }

    override fun read(): String? {
        val bytes = try {
            session.readFully()
        } catch (_: FileNotFoundException) {
            return null
        }
        if (bytes.size <= 12 + 16) throw AuthException("STORAGE")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(deviceId.toByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
    }

    override fun write(refreshToken: String?) {
        if (refreshToken == null) {
            session.delete()
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(deviceId.toByteArray())
        val bytes = cipher.iv + cipher.doFinal(refreshToken.toByteArray())
        val stream = session.startWrite()
        try {
            stream.write(bytes)
            session.finishWrite(stream)
        } catch (e: Exception) {
            session.failWrite(stream)
            throw e
        }
    }
}
