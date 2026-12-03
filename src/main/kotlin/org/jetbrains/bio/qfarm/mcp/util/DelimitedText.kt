package org.jetbrains.bio.qfarm.mcp.util

/** Strips ANSI SGR escapes; the engine colours its console output and its `validation_summary.txt`. */
private val ANSI = Regex("\\[[0-9;]*[A-Za-z]")

fun stripAnsi(s: String): String = ANSI.replace(s, "")

/**
 * Parses a whole delimited document (RFC 4180 quoting) that already fits in memory.
 *
 * Used for the engine's small result tables; the streaming parser in
 * [org.jetbrains.bio.qfarm.mcp.profile.CsvProfiler] handles user-uploaded datasets, which do not.
 */
fun parseDelimited(text: String, delimiter: Char): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var fields = mutableListOf<String>()
    val field = StringBuilder()
    var inQuotes = false
    var rowStarted = false
    var i = 0

    fun endField() {
        fields.add(field.toString())
        field.setLength(0)
    }

    fun endRow() {
        endField()
        if (!(fields.size == 1 && fields[0].isEmpty() && !rowStarted)) rows.add(fields)
        fields = mutableListOf()
        rowStarted = false
    }

    while (i < text.length) {
        val c = text[i]
        if (inQuotes) {
            if (c == '"') {
                if (i + 1 < text.length && text[i + 1] == '"') {
                    field.append('"')
                    i++
                } else {
                    inQuotes = false
                }
            } else {
                field.append(c)
            }
            i++
            continue
        }
        when (c) {
            '"' -> { inQuotes = true; rowStarted = true }
            delimiter -> { endField(); rowStarted = true }
            '\n' -> endRow()
            '\r' -> { endRow(); if (i + 1 < text.length && text[i + 1] == '\n') i++ }
            else -> { field.append(c); rowStarted = true }
        }
        i++
    }
    if (rowStarted || field.isNotEmpty() || fields.isNotEmpty()) endRow()
    return rows
}
