package org.hirmos.android.online

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.hirmos.android.network.AccessRecord
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.UUID

object DeviceIdentity {
    suspend fun load(context: Context, access: AccessRecord): String = withContext(Dispatchers.IO) {
        val owner = MessageDigest.getInstance("SHA-256").digest("${access.server}\u0000${access.session.account.id}".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val file = AtomicFile(File(context.noBackupFilesDir, "hirmos-device-$owner"))
        val saved = try { file.openRead().use { it.bufferedReader().readText().also { text -> require(text.length == 36) } } }
            catch (_: FileNotFoundException) { null }
        if (saved != null) UUID.fromString(saved).toString() else {
            val id = UUID.randomUUID().toString()
            val output = file.startWrite()
            try { output.write(id.toByteArray()); file.finishWrite(output) }
            catch (e: Exception) { file.failWrite(output); throw e }
            id
        }
    }
}
