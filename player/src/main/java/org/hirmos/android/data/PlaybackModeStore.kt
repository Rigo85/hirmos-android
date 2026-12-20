package org.hirmos.android.data

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException

class PlaybackModeStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "hirmos-playback-mode"))
    suspend fun online(): Boolean = withContext(Dispatchers.IO) {
        val mode = try { file.openRead().use { it.bufferedReader().readText() } } catch (_: FileNotFoundException) { "lab" }
        require(mode in setOf("lab", "online")); mode == "online"
    }
    suspend fun save(online: Boolean) = withContext(Dispatchers.IO) {
        val out = file.startWrite()
        try { out.write((if (online) "online" else "lab").toByteArray()); file.finishWrite(out) }
        catch (e: Exception) { file.failWrite(out); throw e }
    }
}
