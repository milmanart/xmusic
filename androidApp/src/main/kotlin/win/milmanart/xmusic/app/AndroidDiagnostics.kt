package win.milmanart.xmusic.app

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.diagnostics.DiagCode
import win.milmanart.xmusic.diagnostics.DiagEvent
import win.milmanart.xmusic.diagnostics.DiagSeverity
import win.milmanart.xmusic.diagnostics.StructuredLog
import win.milmanart.xmusic.topFrame

/**
 * Local rotating JSONL ring buffer (`2 x 256 KB` in `filesDir/diag/`) + bounded UncaughtExceptionHandler
 * (writes class & top normalized frame synchronously, then ALWAYS chains to the previous handler)
 * + API 30+ `ApplicationExitInfo` capture. Zero network, zero auto-upload.
 */
object AndroidDiagnostics {
    private const val DIR_NAME = "diag"
    private const val CUR_FILE = "events.jsonl"
    private const val PREV_FILE = "events.prev.jsonl"
    private const val MAX_FILE_BYTES = 256 * 1024L
    private val json = Json { encodeDefaults = true; explicitNulls = false }
    private val lock = Any()
    @Volatile private var installed = false
    @Volatile private var diagDir: File? = null

    fun install(context: Context) {
        if (installed) return
        installed = true
        val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
        diagDir = dir
        StructuredLog.persistHook = { ev -> append(ev) }
        installUncaughtHandler()
        captureLastExitInfo(context)
    }

    private fun append(ev: DiagEvent) {
        val dir = diagDir ?: return
        synchronized(lock) {
            runCatching {
                dir.mkdirs()
                val cur = File(dir, CUR_FILE)
                if (cur.length() >= MAX_FILE_BYTES) {
                    val prev = File(dir, PREV_FILE)
                    prev.delete()
                    cur.renameTo(prev)
                }
                val line = json.encodeToString(DiagEvent.serializer(), ev) + "\n"
                FileOutputStream(cur, true).use { it.write(line.encodeToByteArray()) }
            }
        }
    }

    private fun installUncaughtHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val ev = StructuredLog.record(
                    code = DiagCode.UNCAUGHT_EXCEPTION,
                    severity = DiagSeverity.FATAL,
                    params = mapOf(
                        "area" to (thread.name ?: "thread").take(32),
                        "cls" to (throwable::class.simpleName ?: "Throwable"),
                        "frame" to throwable.topFrame(),
                    ),
                    monoMs = Platform.monoMs(),
                    utcMs = Platform.nowMs(),
                )
                append(ev)
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun captureLastExitInfo(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            val am = context.getSystemService(ActivityManager::class.java) ?: return
            val info = am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() ?: return
            val sp = context.getSharedPreferences("ui", Context.MODE_PRIVATE)
            val key = "diag.last_exit_ts"
            if (sp.getLong(key, 0L) == info.timestamp) return
            sp.edit().putLong(key, info.timestamp).apply()
            StructuredLog.record(
                code = DiagCode.APP_EXIT_INFO,
                severity = if (info.reason == android.app.ApplicationExitInfo.REASON_EXIT_SELF ||
                    info.reason == android.app.ApplicationExitInfo.REASON_USER_REQUESTED
                ) DiagSeverity.INFO else DiagSeverity.WARN,
                params = mapOf(
                    "exit_reason" to info.reason.toString(),
                    "status" to info.status.toString(),
                ),
                monoMs = Platform.monoMs(),
                utcMs = info.timestamp,
            )
        }
    }

    fun persistedTail(maxLines: Int = 40): String {
        val dir = diagDir ?: return ""
        val cur = File(dir, CUR_FILE)
        if (!cur.isFile) return ""
        return runCatching {
            cur.readLines().takeLast(maxLines).joinToString("\n")
        }.getOrDefault("")
    }
}
