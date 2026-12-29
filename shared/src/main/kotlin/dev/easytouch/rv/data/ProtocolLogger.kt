package dev.easytouch.rv.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class LogCategory { BLE, CLOUD, ARBITER, PROTOCOL, APP }

enum class LogSeverity { DEBUG, INFO, WARN, ERROR }

data class ProtocolLogEntry(
    val timestampMs: Long,
    val category: LogCategory,
    val severity: LogSeverity,
    val message: String,
) {
    fun formattedTime(): String =
        TIME_FORMATTER.format(Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()))

    companion object {
        private val TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.US)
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
    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1, got $maxEntries" }
    }

    private val lock = Any()
    private val buffer = ArrayDeque<ProtocolLogEntry>(maxEntries)
    private val _entries = MutableStateFlow<List<ProtocolLogEntry>>(emptyList())
    val entries: StateFlow<List<ProtocolLogEntry>> = _entries.asStateFlow()

    fun log(category: LogCategory, severity: LogSeverity, message: String) {
        val safe = redact(message)
        val entry = synchronized(lock) {
            val e = ProtocolLogEntry(
                timestampMs = System.currentTimeMillis(),
                category = category,
                severity = severity,
                message = safe,
            )
            if (buffer.size >= maxEntries) {
                buffer.removeFirst()
            }
            buffer.addLast(e)
            _entries.value = buffer.toList()
            e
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
            """("(?:PWD|password|EM|email|id_token|IdToken|access_token|AccessToken|refresh_token|RefreshToken|secret_key|SecretKey|secretAccessKey|session_token|SessionToken|Session|SECRET_HASH|PrivateKey|key_pem|keyPem|PASSWORD_CLAIM_SIGNATURE|PASSWORD_CLAIM_SECRET_BLOCK)"\s*:\s*")((?:\\.|[^"\\])*)(")""",
            RegexOption.IGNORE_CASE,
        )

        private val PEM_PRIVATE_KEY_REGEX = Regex(
            """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
        )

        private val FREE_TEXT_EMAIL_REGEX = Regex(
            """\b([A-Za-z0-9._%+-])[A-Za-z0-9._%+-]*@([A-Za-z0-9.-]+\.[A-Za-z]{2,})\b""",
        )

        fun redact(raw: String): String {
            val jsonRedacted = SENSITIVE_JSON_REGEX.replace(raw, "$1***$3")
            val pemRedacted = PEM_PRIVATE_KEY_REGEX.replace(jsonRedacted, "[REDACTED PRIVATE KEY]")
            return FREE_TEXT_EMAIL_REGEX.replace(pemRedacted, "$1***@$2")
        }
    }
}
