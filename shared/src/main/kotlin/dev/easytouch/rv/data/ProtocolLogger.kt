package dev.easytouch.rv.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class LogCategory { BLE, CLOUD, ARBITER, PROTOCOL, APP }

enum class LogSeverity { DEBUG, INFO, WARN, ERROR }

data class ProtocolLogEntry(
    val timestampMs: Long,
    val category: LogCategory,
    val severity: LogSeverity,
    val message: String,
) {
    fun formattedTime(): String {
        val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return sdf.format(Date(timestampMs))
    }
}

/**
 * In-memory ring buffer of live BLE/Cloud/Protocol diagnostic events with automatic
 * credential redaction, powering the in-app Diagnostics Drawer and log export.
 */
class ProtocolLogger(
    private val maxEntries: Int = 400,
    private val onEntry: ((ProtocolLogEntry) -> Unit)? = null,
) {
    private val lock = Any()
    private val buffer = ArrayDeque<ProtocolLogEntry>(maxEntries)
    private val _entries = MutableStateFlow<List<ProtocolLogEntry>>(emptyList())
    val entries: StateFlow<List<ProtocolLogEntry>> = _entries.asStateFlow()

    fun log(category: LogCategory, severity: LogSeverity, message: String) {
        val safe = redact(message)
        val entry = ProtocolLogEntry(
            timestampMs = System.currentTimeMillis(),
            category = category,
            severity = severity,
            message = safe,
        )
        synchronized(lock) {
            if (buffer.size >= maxEntries) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            _entries.value = buffer.toList()
        }
        runCatching { onEntry?.invoke(entry) }
    }

    fun d(cat: LogCategory, msg: String) = log(cat, LogSeverity.DEBUG, msg)
    fun i(cat: LogCategory, msg: String) = log(cat, LogSeverity.INFO, msg)
    fun w(cat: LogCategory, msg: String) = log(cat, LogSeverity.WARN, msg)
    fun e(cat: LogCategory, msg: String) = log(cat, LogSeverity.ERROR, msg)

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _entries.value = emptyList()
        }
    }

    fun exportPlainText(): String {
        val snapshot = synchronized(lock) { buffer.toList() }
        return snapshot.joinToString("\n") {
            "${it.formattedTime()} [${it.category}/${it.severity}] ${it.message}"
        }
    }

    companion object {
        private val SENSITIVE_JSON_REGEX = Regex(
            """("(?:PWD|password|EM|id_token|access_token|refresh_token|secret_key|session_token|key_pem)"\s*:\s*")([^"]*)(")""",
            RegexOption.IGNORE_CASE,
        )

        fun redact(raw: String): String =
            SENSITIVE_JSON_REGEX.replace(raw, "$1***$3")
    }
}
