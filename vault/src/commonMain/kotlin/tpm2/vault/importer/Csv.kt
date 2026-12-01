package tpm2.vault.importer

/** Minimal RFC 4180 CSV reader: quoted fields may contain commas, quotes ("") and line breaks. */
internal object Csv {
    fun parse(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var i = if (text.startsWith('﻿')) 1 else 0 // byte order mark
        fun endField() {
            row.add(field.toString())
            field.clear()
        }
        fun endRow() {
            endField()
            if (row.size > 1 || row.single().isNotEmpty()) rows.add(row)
            row = mutableListOf()
        }
        while (i < text.length) {
            val c = text[i]
            if (quoted) {
                when {
                    c == '"' && text.getOrNull(i + 1) == '"' -> { field.append('"'); i++ }
                    c == '"' -> quoted = false
                    else -> field.append(c)
                }
            } else {
                when (c) {
                    '"' -> quoted = true
                    ',' -> endField()
                    '\r' -> if (text.getOrNull(i + 1) != '\n') endRow()
                    '\n' -> endRow()
                    else -> field.append(c)
                }
            }
            i++
        }
        require(!quoted) { "Unterminated quoted field in CSV" }
        if (field.isNotEmpty() || row.isNotEmpty()) endRow()
        return rows
    }

    /** Rows as maps keyed by the header row's (lowercase, trimmed) column names. */
    fun parseWithHeader(text: String): List<Map<String, String>> {
        val rows = parse(text)
        if (rows.isEmpty()) return emptyList()
        val header = rows.first().map { it.trim().lowercase() }
        return rows.drop(1).map { cells -> header.indices.associate { header[it] to cells.getOrElse(it) { "" } } }
    }
}
