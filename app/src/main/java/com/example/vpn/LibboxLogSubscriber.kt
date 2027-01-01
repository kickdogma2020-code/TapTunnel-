package com.example.vpn

import com.example.model.LogLevel
import com.example.model.LogSource
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.DnsQuery
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LogEntry
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.OutboundGroupItemIterator
import io.nekohasekai.libbox.OutboundGroupIterator
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.StringIterator
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Subscribes to real `sing-box` 1.14.12-lx runtime log stream via `CommandClient` +
 * `Libbox.CommandLog` (`CommandClientHandler.writeLogs(LogIterator)`).
 *
 * Unlike `CommandServerHandler.writeDebugMessage(String)` (which only receives Go runtime
 * notices), `CommandLog` delivers actual `sing-box` `warn`/`error`/`info` lines from
 * inbound/outbound/DNS/TLS handlers directly into [TunnelStateHolder] under [LogSource.SING_BOX].
 */
class LibboxLogSubscriber(
  private val attemptIdProvider: () -> Long,
  private val debugLoggingEnabled: Boolean,
  private val contextTag: String? = null,
  private val maxEntries: Int = 0,
  private val isAttemptStillActive: () -> Boolean = { true },
) {
  companion object {
    private val ANSI_REGEX = Regex("\\u001B\\[[0-9;]*[A-Za-z]")
    private const val CONNECT_RETRY_DELAY_MS = 120L
    private const val MAX_CONNECT_ATTEMPTS = 6
    private const val MAX_RECENT_ISSUES = 5
    private const val DEDUP_WINDOW_MS = 300L

    /**
     * Maps sing-box numeric log level (`0=panic, 1=fatal, 2=error, 3=warn, 4=info, 5=debug, 6=trace`)
     * with message-text fallback into app [LogLevel].
     */
    internal fun mapLogLevel(numericLevel: Int, message: String): LogLevel {
      val upper = message.uppercase()
      return when {
        numericLevel in 0..2 -> LogLevel.ERROR
        numericLevel == 3 -> LogLevel.WARN
        upper.contains("FATAL") || upper.contains("PANIC") || upper.contains("ERROR") -> LogLevel.ERROR
        upper.contains("WARN") -> LogLevel.WARN
        else -> LogLevel.INFO
      }
    }

    internal fun cleanMessage(raw: String?): String =
      raw?.replace(ANSI_REGEX, "")?.trim().orEmpty()
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val stopped = AtomicBoolean(false)
  private val emittedCount = AtomicInteger(0)
  private val recentIssues = CopyOnWriteArrayList<String>()

  @Volatile private var commandClient: CommandClient? = null
  @Volatile private var connectJob: Job? = null
  @Volatile private var lastMessageText: String = ""
  @Volatile private var lastMessageAtMs: Long = 0L

  val latestIssues: List<String>
    get() = recentIssues.toList()

  val lastIssue: String?
    get() = recentIssues.lastOrNull()

  fun start() {
    if (stopped.get()) return
    connectJob?.cancel()
    connectJob = scope.launch {
      repeat(MAX_CONNECT_ATTEMPTS) { attempt ->
        if (stopped.get() || !isActive) return@launch
        val options = CommandClientOptions().apply {
          addCommand(Libbox.CommandLog)
          statusInterval = 1_000_000_000L
        }
        val client = Libbox.newCommandClient(handler, options)
        commandClient = client
        val connected = runCatching {
          client.connect()
          true
        }.getOrElse {
          runCatching { client.disconnect() }
          if (commandClient === client) commandClient = null
          false
        }
        if (connected) {
          return@launch
        }
        if (attempt < MAX_CONNECT_ATTEMPTS - 1 && !stopped.get()) {
          delay(CONNECT_RETRY_DELAY_MS)
        }
      }
    }
  }

  fun stop() {
    if (!stopped.compareAndSet(false, true)) return
    connectJob?.cancel()
    connectJob = null
    val client = commandClient
    commandClient = null
    if (client != null) {
      runCatching { client.disconnect() }
    }
    scope.cancel()
  }

  private val handler = object : CommandClientHandler {
    override fun connected() = Unit
    override fun disconnected(message: String?) = Unit
    override fun clearLogs() = Unit
    override fun setDefaultLogLevel(level: Int) = Unit
    override fun initializeClashMode(modeList: StringIterator?, currentMode: String?) = Unit
    override fun updateClashMode(newMode: String?) = Unit
    override fun writeConnectionEvents(events: ConnectionEvents?) = Unit
    override fun writeGroups(message: OutboundGroupIterator?) = Unit
    override fun writeOutbounds(message: OutboundGroupItemIterator?) = Unit
    override fun writeStatus(message: StatusMessage?) = Unit
    override fun writeDNSQuery(query: DnsQuery?) = Unit

    override fun writeLogs(messageList: LogIterator?) {
      if (messageList == null || stopped.get()) return
      while (messageList.hasNext()) {
        if (stopped.get()) break
        val entry: LogEntry = runCatching { messageList.next() }.getOrNull() ?: break
        handleLogEntry(entry.level, entry.message)
      }
    }
  }

  internal fun handleLogEntry(numericLevel: Int, rawMessage: String?) {
    val clean = cleanMessage(rawMessage)
    if (clean.isEmpty()) return
    val mappedLevel = mapLogLevel(numericLevel, clean)
    if (mappedLevel == LogLevel.INFO && !debugLoggingEnabled) return

    if (mappedLevel != LogLevel.INFO) {
      recentIssues.add(clean.take(220))
      while (recentIssues.size > MAX_RECENT_ISSUES) {
        recentIssues.removeAt(0)
      }
    }

    if (!isAttemptStillActive()) return

    val now = System.currentTimeMillis()
    if (clean == lastMessageText && (now - lastMessageAtMs) < DEDUP_WINDOW_MS) {
      return
    }
    lastMessageText = clean
    lastMessageAtMs = now

    if (maxEntries > 0 && emittedCount.incrementAndGet() > maxEntries) {
      return
    }

    val formatted = if (!contextTag.isNullOrBlank()) {
      "[$contextTag] $clean"
    } else {
      clean
    }
    TunnelStateHolder.addLog(
      message = formatted,
      level = mappedLevel,
      source = LogSource.SING_BOX,
      attemptId = attemptIdProvider(),
      category = TunnelStateHolder.categorizeCoreError(clean),
    )
  }
}
