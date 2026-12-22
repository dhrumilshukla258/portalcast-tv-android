package com.portalcast.tv.data.repo

import com.portalcast.tv.data.model.ProgressRecord
import com.portalcast.tv.playback.KeptProgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer

/**
 * Progress rows the server does not have yet, in [disk]: per viewer and server, gone at sign-out.
 * Written one after the other, the newest list last.
 */
class UnsentProgress(private val disk: DiskCache) : KeptProgress {
    private val newest = MutableStateFlow<List<ProgressRecord>?>(null)

    init {
        disk.scope.launch { newest.filterNotNull().collect { disk.write(NS, KEY, SERIALIZER, it) } }
    }

    override suspend fun load(): List<ProgressRecord> = disk.read(NS, KEY, SERIALIZER).orEmpty()

    override fun keep(rows: List<ProgressRecord>) { newest.value = rows }

    private companion object {
        const val NS = "progress"
        const val KEY = "unsent"
        val SERIALIZER = ListSerializer(ProgressRecord.serializer())
    }
}
