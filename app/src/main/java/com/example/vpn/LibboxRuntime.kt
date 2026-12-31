package com.example.vpn

import android.content.Context
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
import java.io.File

/**
 * Shared thread-safe initializer for the `sing-box` (`libbox`) Go runtime so both
 * [TapTunnelVpnService] and [com.example.servers.data.SpeedTestManager] can call
 * [Libbox.setup] safely within the same process.
 */
object LibboxRuntime {
  @Volatile private var initialized: Boolean = false
  private val initLock = Any()

  fun ensureInitialized(context: Context) {
    if (initialized) return
    synchronized(initLock) {
      if (initialized) return
      val appContext = context.applicationContext
      val baseDir = appContext.filesDir.apply { mkdirs() }
      val workDir = File(baseDir, "singbox_work").apply { mkdirs() }
      val tempDir = appContext.cacheDir.apply { mkdirs() }
      // Remove any stale cache.db that might cause cache-file lock timeouts on reconnect
      runCatching { File(workDir, "cache.db").takeIf { it.exists() }?.delete() }
      runCatching { File(baseDir, "cache.db").takeIf { it.exists() }?.delete() }
      val options = SetupOptions().apply {
        basePath = baseDir.absolutePath
        workingPath = workDir.absolutePath
        tempPath = tempDir.absolutePath
        fixAndroidStack = true
        logMaxLines = 300
        debug = false
      }
      Libbox.setup(options)
      initialized = true
    }
  }
}
