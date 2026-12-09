package win.milmanart.xmusic

import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * Root-scope handler: an exception nobody caught is logged and dropped instead of killing the process. Only the class
 * and the top frame are logged; messages can carry URLs with signed query strings.
 */
fun crashLogger(area: String): CoroutineExceptionHandler = CoroutineExceptionHandler { _, t ->
    xlog("$area: uncaught ${t::class.simpleName} at ${t.topFrame()}")
}

/** `Class.method:line` of the first stack frame, or "?" when the throwable carries none. */
fun Throwable.topFrame(): String {
    // "at pkg.Class.method(File.kt:123)" — the common stdlib has no StackTraceElement, so the text is parsed.
    val frame = stackTraceToString().lineSequence().drop(1).firstOrNull()?.trim()?.removePrefix("at ") ?: return "?"
    val where = frame.substringBefore('(').split('.').takeLast(2).joinToString(".")
    val line = frame.substringAfter('(', "").substringBefore(')').substringAfterLast(':', "")
    return if (line.all(Char::isDigit) && line.isNotEmpty()) "$where:$line" else where
}
