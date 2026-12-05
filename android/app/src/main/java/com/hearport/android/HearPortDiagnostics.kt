package com.hearport.android

import android.content.Context
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

internal enum class DiagnosticEvent(val category: String, val level: String = "INFO") {
    AppOpened("app"),
    SessionRequested("app"),
    RouteAttempted("transport"),
    RouteAuthenticated("security"),
    RouteSelected("transport"),
    RouteEnded("transport"),
    RouteFailed("transport", "WARN"),
    PairingCreated("pairing"),
    PairingRemoved("pairing"),
    ReconnectScheduled("transport"),
    SessionStopped("app"),
    PlaybackMetrics("realtime", "DEBUG"),
    AudioFailed("audio", "ERROR"),
    TestStarted("control"),
    TestFinished("control"),
    AutomationMarker("app"),
    AutomationCommand("app"),
    ExportRequested("app"),
}

internal data class DiagnosticsSummary(
    val detailed: Boolean,
    val entries: Int,
    val bytes: Long,
)

internal class HearPortDiagnostics private constructor(private val context: Context) {
    private val settings = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE)
    @Volatile
    private var detailed = settings.getBoolean(DETAILED_LOGGING, false)
    private val dropped = AtomicLong()
    private val commands = Channel<() -> Unit>(128)
    private val log by lazy {
        RetainedDiagnostics(File(context.noBackupFilesDir, "diagnostics"), 1_048_576, fileLimit(detailed))
    }
    private val exports = File(context.cacheDir, EXPORT_DIRECTORY)

    init {
        CoroutineScope(Dispatchers.IO).launch {
            for (command in commands) command()
        }
    }

    // The event, route and counters are allowlisted so credentials, protocol messages,
    // raw audio and exception strings cannot enter the log through this API.
    fun record(event: DiagnosticEvent, path: Path? = null, metrics: SessionMetrics? = null) {
        if (event.level == "DEBUG" && !detailed) return
        val now = Instant.now()
        if (commands.trySend {
                try {
                    val line = buildString {
                        append("$now [${event.level}] [${event.category}] ${event.name}")
                        path?.let { append(" path=${it.name.lowercase(Locale.ROOT)}") }
                        metrics?.let {
                            append(" received=${it.received} rendered=${it.rendered}")
                            append(" underruns=${it.underruns} buffered_ms=${it.bufferedMs}")
                        }
                    }
                    log.append(line)
                } catch (_: IOException) {
                    dropped.incrementAndGet()
                }
            }.isFailure
        ) dropped.incrementAndGet()
    }

    suspend fun summary(): DiagnosticsSummary = onWriter {
        val retained = log.summary()
        DiagnosticsSummary(detailed, retained.entries, retained.bytes)
    }

    suspend fun setDetailed(enabled: Boolean) = onWriter {
        log.retain(fileLimit(enabled))
        settings.edit().putBoolean(DETAILED_LOGGING, enabled).apply()
        detailed = enabled
    }

    suspend fun export(): File = onWriter {
        val retained = log.summary()
        if (!exports.isDirectory && !exports.mkdirs()) {
            throw IOException("Unable to create the export directory")
        }
        exportFiles().sortedByDescending { it.lastModified() }.drop(2).forEach {
            Files.deleteIfExists(it.toPath())
        }
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        val exported = File.createTempFile(EXPORT_PREFIX, ".txt", exports)
        var complete = false
        try {
            exported.bufferedWriter().use {
                it.appendLine("HearPort diagnostics")
                it.appendLine("Generated: ${Instant.now()}")
                it.appendLine("Log level: ${if (detailed) "debug" else "info"}")
                it.appendLine("Retained entries: ${retained.entries}")
                it.appendLine("Entries dropped: ${dropped.get()}")
                it.appendLine()
                it.appendLine("Environment:")
                it.appendLine("platform=Android")
                it.appendLine("os_version=${Build.VERSION.RELEASE}")
                it.appendLine("sdk=${Build.VERSION.SDK_INT}")
                it.appendLine("app_version=${packageInfo.versionName}")
                it.appendLine("app_build=${PackageInfoCompat.getLongVersionCode(packageInfo)}")
                it.appendLine()
                it.appendLine("--- retained logs ---")
                log.copyTo(it)
            }
            complete = true
            exported
        } finally {
            if (!complete) exported.delete()
        }
    }

    suspend fun clear() = onWriter {
        log.clear()
        dropped.set(0)
        exportFiles().forEach { Files.deleteIfExists(it.toPath()) }
    }

    private fun exportFiles() = exports.listFiles { file ->
        file.isFile && file.name.startsWith(EXPORT_PREFIX) && file.extension == "txt"
    }.orEmpty()

    // Operations share the writer queue so a clear or export sees all earlier accepted events.
    private suspend fun <T> onWriter(operation: () -> T): T {
        val result = CompletableDeferred<T>()
        commands.send {
            try {
                result.complete(operation())
            } catch (failure: Exception) {
                result.completeExceptionally(failure)
            }
        }
        return result.await()
    }

    companion object {
        const val EXPORT_FILE_NAME = "HearPort-diagnostics.txt"
        private const val EXPORT_DIRECTORY = "diagnostics-exports"
        private const val EXPORT_PREFIX = "HearPort-diagnostics-"
        private const val DETAILED_LOGGING = "detailed_logging"

        @Volatile
        private var instance: HearPortDiagnostics? = null

        fun get(context: Context): HearPortDiagnostics = instance ?: synchronized(this) {
            instance ?: HearPortDiagnostics(context.applicationContext).also { instance = it }
        }

        private fun fileLimit(detailed: Boolean) = if (detailed) 8 else 4
    }
}
