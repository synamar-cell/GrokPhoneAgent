package com.grokphoneagent.launcher

import java.io.File

/**
 * Manual folder overrides ("Move to folder"), persisted in shared
 * storage at Download/grokphoneagent-app-folders.json so they
 * survive uninstall/reinstall. App-private storage is never the
 * source of truth for overrides.
 *
 * Format: {"version":1,"overrides":{"com.example.app":"Games"}}
 * Hand-rolled JSON (no Android/org.json dependency) so the store
 * is unit-testable with kotlinc alone. Unknown/malformed content
 * yields an empty map rather than crashing the launcher; the file
 * is only ever rewritten from a successfully parsed state plus
 * the user's new move.
 */
class FolderOverrideStore(private val file: File) {

    fun load(): MutableMap<String, String> {
        if (!file.isFile) return mutableMapOf()
        val text = try {
            file.readText()
        } catch (e: Exception) {
            return mutableMapOf()
        }
        return parse(text)
    }

    /** Returns true when the file was written. */
    fun save(overrides: Map<String, String>): Boolean {
        return try {
            file.parentFile?.mkdirs()
            file.writeText(serialize(overrides))
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Move one app and persist. Returns true when written. */
    fun move(packageName: String, folder: String): Boolean {
        val overrides = load()
        overrides[packageName] = folder
        return save(overrides)
    }

    companion object {
        const val FILE_NAME = "grokphoneagent-app-folders.json"

        fun serialize(overrides: Map<String, String>): String {
            val entries = overrides.entries
                .sortedBy { it.key }
                .joinToString(",") { (pkg, folder) ->
                    "\"${escape(pkg)}\":\"${escape(folder)}\""
                }
            return "{\"version\":1,\"overrides\":{$entries}}\n"
        }

        fun parse(text: String): MutableMap<String, String> {
            val result = mutableMapOf<String, String>()
            val overridesStart = text.indexOf("\"overrides\"")
            if (overridesStart < 0) return result
            val braceStart = text.indexOf('{', overridesStart)
            if (braceStart < 0) return result
            var i = braceStart + 1
            while (i < text.length) {
                i = skipWhitespaceAndCommas(text, i)
                if (i >= text.length || text[i] == '}') break
                val (key, afterKey) = readJsonString(text, i) ?: break
                var j = skipWhitespace(text, afterKey)
                if (j >= text.length || text[j] != ':') break
                j = skipWhitespace(text, j + 1)
                val (value, afterValue) = readJsonString(text, j) ?: break
                val canonical = AppCategorizer.canonicalFolder(value)
                if (key.isNotEmpty() && canonical != null) {
                    result[key] = canonical
                }
                i = afterValue
            }
            return result
        }

        private fun escape(value: String): String = buildString {
            for (c in value) {
                when (c) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (c.code < 0x20) {
                        append("\\u%04x".format(c.code))
                    } else {
                        append(c)
                    }
                }
            }
        }

        private fun skipWhitespace(text: String, from: Int): Int {
            var i = from
            while (i < text.length && text[i].isWhitespace()) i++
            return i
        }

        private fun skipWhitespaceAndCommas(text: String, from: Int): Int {
            var i = from
            while (i < text.length && (text[i].isWhitespace() || text[i] == ',')) i++
            return i
        }

        /** Reads a JSON string at [from]; returns value + index after it. */
        private fun readJsonString(text: String, from: Int): Pair<String, Int>? {
            if (from >= text.length || text[from] != '"') return null
            val builder = StringBuilder()
            var i = from + 1
            while (i < text.length) {
                val c = text[i]
                when {
                    c == '"' -> return builder.toString() to (i + 1)
                    c == '\\' && i + 1 < text.length -> {
                        when (val esc = text[i + 1]) {
                            '"' -> builder.append('"')
                            '\\' -> builder.append('\\')
                            '/' -> builder.append('/')
                            'n' -> builder.append('\n')
                            'r' -> builder.append('\r')
                            't' -> builder.append('\t')
                            'b' -> builder.append('\b')
                            'f' -> builder.append('\u000C')
                            'u' -> {
                                if (i + 5 < text.length) {
                                    val hex = text.substring(i + 2, i + 6)
                                    hex.toIntOrNull(16)?.let { builder.append(it.toChar()) }
                                    i += 4
                                }
                            }
                            else -> builder.append(esc)
                        }
                        i += 2
                    }
                    else -> {
                        builder.append(c)
                        i++
                    }
                }
            }
            return null
        }
    }
}
