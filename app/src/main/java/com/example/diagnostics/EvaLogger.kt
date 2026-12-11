package com.example.diagnostics

import android.util.Log

/**
 * Structured diagnostic logger for Eva HUD.
 * Redacts potential secrets/tokens and avoids logging private user transcripts or note contents.
 */
object EvaLogger {
    private const val TAG = "EvaHUD"

    private val SECRET_PATTERNS = listOf(
        Regex("AIza[0-9A-Za-z\\-_]{20,}"),
        Regex("(?i)(api[_-]?key|token|secret|password|authorization)\\s*[:=]\\s*[^\\s,;]+")
    )

    fun info(category: String, event: String, vararg fields: Pair<String, Any?>) {
        Log.i(TAG, format(category, event, fields))
    }

    fun warn(category: String, event: String, vararg fields: Pair<String, Any?>, throwable: Throwable? = null) {
        val msg = format(category, event, fields)
        if (throwable != null) {
            Log.w(TAG, "$msg ${formatThrowableSummary(throwable)}", throwable)
        } else {
            Log.w(TAG, msg)
        }
    }

    fun error(category: String, event: String, vararg fields: Pair<String, Any?>, throwable: Throwable? = null) {
        val msg = format(category, event, fields)
        if (throwable != null) {
            Log.e(TAG, "$msg ${formatThrowableSummary(throwable)}", throwable)
        } else {
            Log.e(TAG, msg)
        }
    }

    internal fun formatThrowableSummary(throwable: Throwable): String {
        val errType = throwable::class.java.simpleName.ifBlank { "Throwable" }
        val errMsg = throwable.message?.let(::redact).orEmpty()
        var root: Throwable = throwable
        var depth = 0
        while (root.cause != null && root.cause !== root && depth < 8) {
            root = root.cause!!
            depth++
        }
        return buildString {
            append("errType=").append(errType)
            if (errMsg.isNotBlank()) {
                append(" errMsg=").append(errMsg)
            }
            if (root !== throwable) {
                val rootType = root::class.java.simpleName.ifBlank { "Throwable" }
                val rootMsg = root.message?.let(::redact).orEmpty()
                append(" causeType=").append(rootType)
                if (rootMsg.isNotBlank()) {
                    append(" causeMsg=").append(rootMsg)
                }
            }
        }
    }

    internal fun format(category: String, event: String, fields: Array<out Pair<String, Any?>>): String {
        val pairs = if (fields.isEmpty()) {
            ""
        } else {
            " " + fields.joinToString(" ") { (k, v) ->
                val sanitized = redact(v?.toString() ?: "null")
                "$k=$sanitized"
            }
        }
        return "[EVA][$category][$event]$pairs"
    }

    internal fun redact(input: String): String {
        var out = input
        for (pattern in SECRET_PATTERNS) {
            out = pattern.replace(out, "[REDACTED]")
        }
        return out.replace('\n', ' ').take(180)
    }
}
