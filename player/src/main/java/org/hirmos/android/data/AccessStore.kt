package org.hirmos.android.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.hirmos.android.network.AccessRecord
import org.hirmos.android.network.OnlineJson
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface AccessStore {
    fun read(): AccessRecord?
    fun write(record: AccessRecord?)
}

/** Called on IO, excluded from backup, atomic publication of an authenticated envelope. */
class KeystoreAccessStore(context: Context, private val name: String = "hirmos-access-v1") : AccessStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, "$name.bin"))
    private val aad = "Hirmos session envelope v1:$name".toByteArray()
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(name, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).setUserAuthenticationRequired(false).build())
        }.generateKey()
    }
    @Synchronized override fun read(): AccessRecord? {
        // Let AtomicFile recover its backup even when the base file is absent.
        val input = try { file.openRead() } catch (_: FileNotFoundException) { return null }
        val bytes = input.use {
            val buffer = ByteArray(16_385)
            var count = 0
            while (count < buffer.size) {
                val size = it.read(buffer, count, buffer.size - count)
                if (size < 0) break
                count += size
            }
            buffer.copyOf(count)
        }
        require(bytes.size in 30..16_384 && bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        cipher.updateAAD(aad)
        val json = JSONObject(cipher.doFinal(bytes.copyOfRange(13, bytes.size)).toString(Charsets.UTF_8))
        if (json.optBoolean("empty")) return null
        return AccessRecord(json.getString("server"), OnlineJson.session(json.getJSONObject("session")),
            if (json.isNull("cookie")) null else json.getString("cookie"))
    }
    @Synchronized override fun write(record: AccessRecord?) {
        val json = if (record == null) JSONObject().put("empty", true) else JSONObject()
            .put("server", record.server).put("session", OnlineJson.sessionJson(record.session))
            .put("cookie", record.cookie ?: JSONObject.NULL)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key()); cipher.updateAAD(aad)
        val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(json.toString().toByteArray())
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch (e: Exception) { file.failWrite(stream); throw e }
    }
}
