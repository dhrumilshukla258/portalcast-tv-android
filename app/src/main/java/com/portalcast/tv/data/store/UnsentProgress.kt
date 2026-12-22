package com.portalcast.tv.data.store

import com.portalcast.tv.data.net.AppJson
import com.portalcast.tv.playback.KeptProgress
import com.portalcast.tv.playback.Unsent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.security.MessageDigest

/**
 * Progress rows the server does not have yet, one file per viewer and server ([identity], as in
 * DiskCache) in a folder of their own: they outlive an expired session and are never trimmed; only
 * signing out ([clear]) removes them. Written in the background, in order.
 */
class UnsentProgress(private val dir: File, scope: CoroutineScope, private val identity: () -> String?) : KeptProgress {
    private val writes = Channel<Pair<File, List<Unsent>>>(Channel.UNLIMITED)

    init {
        scope.launch(Dispatchers.IO) {
            for ((file, rows) in writes) runCatching {
                if (rows.isEmpty()) { file.delete(); return@runCatching }
                dir.mkdirs()
                val tmp = File(dir, file.name + ".tmp")
                tmp.writeText(AppJson.encodeToString(ROWS, rows))
                if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
            }
        }
    }

    private fun file(): File? = identity()?.let { id ->
        File(dir, MessageDigest.getInstance("SHA-1").digest(id.toByteArray()).joinToString("") { "%02x".format(it) } + ".json")
    }

    override suspend fun load(): List<Unsent> = withContext(Dispatchers.IO) {
        val file = file()?.takeIf { it.isFile } ?: return@withContext emptyList()
        runCatching { AppJson.decodeFromString(ROWS, file.readText()) }.getOrDefault(emptyList())
    }

    override fun keep(rows: List<Unsent>) { file()?.let { writes.trySend(it to rows) } }

    fun clear() = keep(emptyList())

    private companion object {
        val ROWS = ListSerializer(Unsent.serializer())
    }
}
