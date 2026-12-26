package com.musebridge.agent.safety

import com.musebridge.agent.protocol.BridgeJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.util.Collections

/**
 * Single persisted audit record for an RPC or safety event executed on the device.
 */
@Serializable
data class AuditEntry(
    val timestampMs: Long,
    val method: String,
    val summary: String,
    val outcome: String,
    val durationMs: Long,
)

/**
 * Thread-safe bounded ring buffer of [AuditEntry] records persisted as JSON via [BridgeJson].
 *
 * Entries are kept in chronological append order (oldest first, newest last), dropping
 * the oldest records once more than [maxEntries] entries exist.
 */
class AuditLogStore(
    private val store: KeyValueStore,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val lock = Any()
    private val _entriesFlow = MutableStateFlow(loadEntries())

    val entriesFlow: StateFlow<List<AuditEntry>> = _entriesFlow.asStateFlow()

    fun append(entry: AuditEntry) {
        synchronized(lock) {
            val trimmed = (_entriesFlow.value + entry).takeLast(maxEntries)
            val updated: List<AuditEntry> = Collections.unmodifiableList(trimmed)
            store.putString(KEY_AUDIT_LOG, BridgeJson.encodeToString<List<AuditEntry>>(updated))
            _entriesFlow.value = updated
        }
    }

    fun list(): List<AuditEntry> = _entriesFlow.value

    fun clear() {
        synchronized(lock) {
            store.remove(KEY_AUDIT_LOG)
            _entriesFlow.value = emptyList()
        }
    }

    private fun loadEntries(): List<AuditEntry> {
        val raw = store.getString(KEY_AUDIT_LOG, null) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return try {
            val decoded: List<AuditEntry> = BridgeJson.decodeFromString<List<AuditEntry>>(raw)
            Collections.unmodifiableList(decoded.takeLast(maxEntries))
        } catch (ignored: SerializationException) {
            emptyList()
        } catch (ignored: IllegalArgumentException) {
            emptyList()
        }
    }

    companion object {
        const val KEY_AUDIT_LOG = "audit_log_entries"
        const val DEFAULT_MAX_ENTRIES = 200
    }
}
