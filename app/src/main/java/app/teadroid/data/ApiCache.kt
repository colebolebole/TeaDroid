package app.teadroid.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Marker context element: when present, API reads are answered from the local cache only
 * (or fail with [CacheMiss]). Used to paint screens instantly with the last known data
 * before the network refresh lands.
 */
class CacheOnly : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CacheOnly>
}

class CacheMiss : Exception("not cached")

/** Two-level (memory + disk) cache of raw JSON GET responses, keyed by server, user and URL. */
class ApiCache(private val dir: File) {
    class Entry(val body: String, val total: Int?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val memory = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > 96
    }

    init {
        dir.mkdirs()
        scope.launch { prune() }
    }

    private fun fileFor(key: String): File {
        val hash = MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "$hash.json")
    }

    fun get(key: String): Entry? {
        synchronized(memory) { memory[key] }?.let { return it }
        val f = fileFor(key)
        if (!f.exists()) return null
        return runCatching {
            val text = f.readText()
            val nl = text.indexOf('\n')
            val entry = Entry(text.substring(nl + 1), text.substring(0, nl).toIntOrNull())
            synchronized(memory) { memory[key] = entry }
            entry
        }.getOrNull()
    }

    fun put(key: String, body: String, total: Int?) {
        synchronized(memory) { memory[key] = Entry(body, total) }
        scope.launch {
            runCatching { fileFor(key).writeText((total?.toString() ?: "") + "\n" + body) }
        }
    }

    fun clear() {
        synchronized(memory) { memory.clear() }
        scope.launch { dir.listFiles()?.forEach { it.delete() } }
    }

    /** Keeps the on-disk cache under ~20 MB by dropping the oldest files. */
    private fun prune() {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        var total = 0L
        files.forEach {
            total += it.length()
            if (total > 20L * 1024 * 1024) it.delete()
        }
    }
}
