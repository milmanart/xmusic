package win.milmanart.xmusic

import kotlinx.coroutines.CoroutineExceptionHandler
import win.milmanart.xmusic.diagnostics.DiagCode
import win.milmanart.xmusic.diagnostics.DiagSeverity
import win.milmanart.xmusic.diagnostics.StructuredLog

/**
 * Root-scope handler: an exception nobody caught is logged and dropped instead of killing the process. Only the class
 * and the top frame are logged; messages can carry URLs with signed query strings.
 */
fun crashLogger(area: String): CoroutineExceptionHandler = CoroutineExceptionHandler { _, t ->
    val cls = t::class.simpleName ?: "Throwable"
    val frame = t.topFrame()
    xlog("$area: uncaught $cls at $frame")
    StructuredLog.record(
        code = DiagCode.UNCAUGHT_COROUTINE,
        severity = DiagSeverity.ERROR,
        params = mapOf("area" to area, "cls" to cls, "frame" to frame),
        monoMs = Platform.monoMs(),
        utcMs = Platform.nowMs(),
    )
}

/** `Class.method:line` of the first stack frame, or "?" when the throwable carries none. */
fun Throwable.topFrame(): String {
    // "at pkg.Class.method(File.kt:123)" — the common stdlib has no StackTraceElement, so the text is parsed.
    val frame = stackTraceToString().lineSequence().drop(1).firstOrNull()?.trim()?.removePrefix("at ") ?: return "?"
    val where = frame.substringBefore('(').split('.').takeLast(2).joinToString(".")
    val line = frame.substringAfter('(', "").substringBefore(')').substringAfterLast(':', "")
    return if (line.all(Char::isDigit) && line.isNotEmpty()) "$where:$line" else where
}
