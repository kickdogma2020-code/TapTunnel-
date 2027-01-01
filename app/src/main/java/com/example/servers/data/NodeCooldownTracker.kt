package com.example.servers.data

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class NodeCooldownEntry(
  val failureCount: Int = 0,
  val cooldownUntilMillis: Long = 0L,
  val lastReason: String = "",
)

interface CooldownPersistence {
  fun loadAll(): Map<String, NodeCooldownEntry>
  fun saveAll(entries: Map<String, NodeCooldownEntry>)
}

class InMemoryCooldownPersistence : CooldownPersistence {
  private var snapshot: Map<String, NodeCooldownEntry> = emptyMap()
  override fun loadAll(): Map<String, NodeCooldownEntry> = snapshot
  override fun saveAll(entries: Map<String, NodeCooldownEntry>) {
    snapshot = entries.toMap()
  }
}

class SharedPrefsCooldownPersistence(context: Context) : CooldownPersistence {
  private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val json = Json { ignoreUnknownKeys = true }

  override fun loadAll(): Map<String, NodeCooldownEntry> {
    val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyMap()
    return runCatching {
      json.decodeFromString<Map<String, NodeCooldownEntry>>(raw)
    }.getOrDefault(emptyMap())
  }

  override fun saveAll(entries: Map<String, NodeCooldownEntry>) {
    val encoded = runCatching { json.encodeToString(entries) }.getOrNull() ?: return
    prefs.edit().putString(KEY_ENTRIES, encoded).apply()
  }

  companion object {
    private const val PREFS_NAME = "taptunnel_node_cooldowns"
    private const val KEY_ENTRIES = "cooldown_entries_json"
  }
}

/**
 * Persistent failure cooldown tracker for VPN nodes.
 * After [FAILURE_THRESHOLD] consecutive failures (timeout, TLS/REALITY error, refused),
 * places the node on a 45-minute cooldown ([COOLDOWN_MS]) so it is sorted to the end.
 * Any successful connection/probe immediately resets the counter and clears cooldown.
 */
class NodeCooldownTracker(
  private val persistence: CooldownPersistence = InMemoryCooldownPersistence(),
  private val failureThreshold: Int = FAILURE_THRESHOLD,
  private val cooldownDurationMs: Long = COOLDOWN_MS,
) {
  companion object {
    const val FAILURE_THRESHOLD = 2
    const val COOLDOWN_MS = 45L * 60L * 1000L
    private const val MAX_TRACKED_NODES = 600
  }

  private val entries = ConcurrentHashMap<String, NodeCooldownEntry>().apply {
    putAll(persistence.loadAll())
  }

  fun isInCooldown(key: String, nowMillis: Long = System.currentTimeMillis()): Boolean {
    if (key.isBlank()) return false
    val entry = entries[key] ?: return false
    return entry.cooldownUntilMillis > nowMillis
  }

  fun getEntry(key: String): NodeCooldownEntry? = if (key.isBlank()) null else entries[key]

  fun recordFailure(
    key: String,
    reason: String = "",
    nowMillis: Long = System.currentTimeMillis(),
  ): NodeCooldownEntry {
    if (key.isBlank()) return NodeCooldownEntry()
    val updated = entries.compute(key) { _, existing ->
      val prevCount = if (existing != null && existing.cooldownUntilMillis > 0L && existing.cooldownUntilMillis <= nowMillis) {
        0
      } else {
        existing?.failureCount ?: 0
      }
      val nextCount = prevCount + 1
      val until = if (nextCount >= failureThreshold) {
        nowMillis + cooldownDurationMs
      } else {
        0L
      }
      NodeCooldownEntry(
        failureCount = nextCount,
        cooldownUntilMillis = until,
        lastReason = reason.take(160),
      )
    } ?: NodeCooldownEntry()
    pruneAndPersist(nowMillis)
    return updated
  }

  fun recordSuccess(key: String) {
    if (key.isBlank()) return
    if (entries.remove(key) != null) {
      persist()
    }
  }

  fun sortPenalty(key: String, nowMillis: Long = System.currentTimeMillis()): Int {
    val entry = entries[key] ?: return 0
    return when {
      entry.cooldownUntilMillis > nowMillis -> 2
      entry.failureCount > 0 -> 1
      else -> 0
    }
  }

  fun clearAll() {
    entries.clear()
    persist()
  }

  private fun pruneAndPersist(nowMillis: Long) {
    if (entries.size > MAX_TRACKED_NODES) {
      val expired = entries.entries.filter { it.value.cooldownUntilMillis in 1..nowMillis }
      expired.forEach { entries.remove(it.key) }
      if (entries.size > MAX_TRACKED_NODES) {
        val toDrop = entries.entries
          .sortedBy { it.value.cooldownUntilMillis }
          .take(entries.size - MAX_TRACKED_NODES)
        toDrop.forEach { entries.remove(it.key) }
      }
    }
    persist()
  }

  private fun persist() {
    persistence.saveAll(HashMap(entries))
  }
}

object NodeCooldownStore {
  @Volatile
  private var tracker: NodeCooldownTracker = NodeCooldownTracker()

  @Volatile
  private var initialized = false

  fun init(context: Context) {
    if (initialized) return
    synchronized(this) {
      if (!initialized) {
        tracker = NodeCooldownTracker(SharedPrefsCooldownPersistence(context))
        initialized = true
      }
    }
  }

  fun instance(): NodeCooldownTracker = tracker

  internal fun resetForTest(customTracker: NodeCooldownTracker = NodeCooldownTracker()) {
    tracker = customTracker
    initialized = false
  }
}
