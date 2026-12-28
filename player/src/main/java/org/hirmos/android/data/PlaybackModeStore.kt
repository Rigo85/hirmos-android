package org.hirmos.android.data

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException

class PlaybackModeStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "hirmos-playback-mode"))
    internal data class Mode(val online: Boolean = false, val owner: String? = null)
    internal suspend fun read(): Mode = withContext(Dispatchers.IO) {
        decode(try { file.openRead().use { it.bufferedReader().readText() } } catch (_: FileNotFoundException) { null })
    }
    internal companion object {
        // Old lab installs have no real queue to resume. Keep credentials and downloaded profiles intact.
        fun decode(mode: String?) = when {
            mode == null || mode == "lab" -> Mode()
            mode == "online" -> Mode(online = true)
            Regex("offline/[a-f0-9]{64}").matches(mode) -> Mode(owner = mode.substringAfter('/'))
            else -> error("Unknown playback mode")
        }
    }
    internal suspend fun saveOnline() = write("online")
    internal suspend fun offline(owner: String) {
        require(Regex("[a-f0-9]{64}").matches(owner))
        write("offline/" + owner)
    }
    private suspend fun write(mode: String) = withContext(Dispatchers.IO) {
        val out = file.startWrite()
        try { out.write(mode.toByteArray()); out.fd.sync(); file.finishWrite(out) }
        catch (e: Exception) { file.failWrite(out); throw e }
        check(file.openRead().use { it.bufferedReader().readText() } == mode)
    }
}
