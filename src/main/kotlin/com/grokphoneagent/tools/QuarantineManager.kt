package com.grokphoneagent.tools

import java.io.File

/**
 * Quarantine-first deletion.
 *
 * A QUARANTINE operation moves a file to
 * `<baseDir>/.grok_quarantine/<transactionId>/` (on Android, baseDir is
 * the shared-storage root, giving `/.grok_quarantine/<transactionId>/`)
 * and records it in that directory's manifest.json with the original
 * path, quarantine destination, SHA-256 and timestamp.
 * [rollback] restores every file from the manifest, verifying hashes,
 * and only then removes the quarantine copy.
 *
 * DELETE_PERMANENT is deliberately not implemented in v1.
 */
class QuarantineManager(
    private val baseDir: File,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    data class QuarantineEntry(
        val transactionId: String,
        val originalPath: String,
        val quarantinePath: String,
        val sha256: String,
        val timestampEpochMs: Long,
        /** Step 4: file size at quarantine time (0 in old manifests). */
        val sizeBytes: Long = 0L,
        /** Step 4: duplicate-group SHA-256 this file belonged to. */
        val groupSha256: String? = null
    )

    fun quarantineDir(transactionId: String): File =
        File(File(baseDir, QUARANTINE_DIR_NAME), transactionId)

    fun manifestFile(transactionId: String): File =
        File(quarantineDir(transactionId), MANIFEST_NAME)

    /**
     * Moves [source] into quarantine under [transactionId], verifying
     * its SHA-256 before and after the move, and appends it to the
     * manifest. Fails without touching anything when the source does
     * not exist or is not a regular file.
     */
    fun quarantine(source: File, transactionId: String, groupSha256: String? = null): Result<QuarantineEntry> {
        if (!source.exists()) {
            return Result.failure(IllegalArgumentException("source does not exist: ${source.path}"))
        }
        if (!source.isFile) {
            return Result.failure(IllegalArgumentException("quarantine supports files only in v1: ${source.path}"))
        }
        val dir = quarantineDir(transactionId)
        if (!dir.exists() && !dir.mkdirs()) {
            return Result.failure(IllegalStateException("cannot create quarantine directory: ${dir.path}"))
        }
        // Keep the original file name; disambiguate collisions inside
        // the same transaction instead of overwriting an earlier file.
        var destination = File(dir, source.name)
        var suffix = 1
        while (destination.exists()) {
            destination = File(dir, "${source.name}.$suffix")
            suffix++
        }

        val hashBefore = Hashing.sha256File(source)
        moveFile(source, destination).onFailure { return Result.failure(it) }
        if (!destination.exists()) {
            return Result.failure(IllegalStateException("quarantine move failed, destination missing: ${destination.path}"))
        }
        val hashAfter = Hashing.sha256File(destination)
        if (hashAfter != hashBefore) {
            return Result.failure(
                IllegalStateException("hash mismatch after quarantine move for ${source.path}: $hashBefore != $hashAfter")
            )
        }

        val entry = QuarantineEntry(
            transactionId = transactionId,
            originalPath = source.absolutePath,
            quarantinePath = destination.absolutePath,
            sha256 = hashBefore,
            timestampEpochMs = clock(),
            sizeBytes = destination.length(),
            groupSha256 = groupSha256
        )
        val entries = readManifest(transactionId).toMutableList()
        entries += entry
        writeManifest(transactionId, entries)
        return Result.success(entry)
    }

    /**
     * Restores every file quarantined under [transactionId] from its
     * manifest: verifies the quarantine copy's hash, refuses to
     * overwrite a file that now sits at the original path, moves the
     * file back, verifies the restored hash, and removes the
     * quarantine copy and manifest once all entries are restored.
     */
    fun rollback(transactionId: String): OpResult {
        val marker = Operation(type = OpType.QUARANTINE)
        val entries = readManifest(transactionId)
        if (entries.isEmpty()) {
            return OpResult(
                operation = marker,
                status = OpStatus.FAILED,
                message = "no quarantine manifest found for transaction $transactionId"
            )
        }
        // Pre-check every entry before restoring any: if a destination
        // is occupied (or a copy is missing/corrupt), refuse the whole
        // rollback and restore nothing.
        for (entry in entries) {
            val quarantined = File(entry.quarantinePath)
            val original = File(entry.originalPath)
            if (!quarantined.exists()) {
                return OpResult(
                    operation = marker,
                    status = OpStatus.FAILED,
                    message = "quarantine copy missing, cannot restore: ${entry.quarantinePath}"
                )
            }
            if (Hashing.sha256File(quarantined) != entry.sha256) {
                return OpResult(
                    operation = marker,
                    status = OpStatus.FAILED,
                    message = "hash mismatch in quarantine copy, refusing to restore: ${entry.quarantinePath}"
                )
            }
            if (original.exists()) {
                return OpResult(
                    operation = marker,
                    status = OpStatus.FAILED,
                    message = "original path is occupied again, refusing to overwrite: ${entry.originalPath}"
                )
            }
        }
        for (entry in entries) {
            val quarantined = File(entry.quarantinePath)
            val original = File(entry.originalPath)
            if (!quarantined.exists()) {
                return OpResult(
                    operation = marker,
                    status = OpStatus.FAILED,
                    message = "quarantine copy missing, cannot restore: ${entry.quarantinePath}"
                )
            }
            if (Hashing.sha256File(quarantined) != entry.sha256) {
                return OpResult(
                    operation = marker,
                    status = OpStatus.FAILED,
                    message = "hash mismatch in quarantine copy, refusing to restore: ${entry.quarantinePath}"
                )
            }
            if (original.exists()) {
                return OpResult(
                    operation = marker,
                    status = OpStatus.FAILED,
                    message = "original path is occupied again, refusing to overwrite: ${entry.originalPath}"
                )
            }
            original.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            moveFile(quarantined, original).onFailure {
                return OpResult(
                    operation = marker,
                    status = OpStatus.FAILED,
                    message = "restore move failed for ${entry.originalPath}: ${it.message}"
                )
            }
            if (!original.exists() || Hashing.sha256File(original) != entry.sha256) {
                return OpResult(
                    operation = marker,
                    status = OpStatus.FAILED,
                    message = "hash verification failed after restoring ${entry.originalPath}"
                )
            }
            // The move already removed the quarantine copy; make sure
            // no duplicate is left behind by the copy fallback.
            if (quarantined.exists()) quarantined.delete()
        }
        manifestFile(transactionId).delete()
        quarantineDir(transactionId).delete()
        return OpResult(
            operation = marker,
            status = OpStatus.SUCCESS,
            message = "restored ${entries.size} file(s) from quarantine transaction $transactionId"
        )
    }

    /** Permanent deletion is intentionally unavailable in v1. */
    fun deletePermanent(file: File): OpResult = OpResult(
        operation = Operation(type = OpType.DELETE_PERMANENT, sourcePath = file.path),
        status = OpStatus.FAILED,
        message = DELETE_PERMANENT_MESSAGE
    )

    fun readManifest(transactionId: String): List<QuarantineEntry> {
        val manifest = manifestFile(transactionId)
        if (!manifest.exists()) return emptyList()
        val text = manifest.readText(Charsets.UTF_8)
        return parseManifest(text)
    }

    private fun writeManifest(transactionId: String, entries: List<QuarantineEntry>) {
        val dir = quarantineDir(transactionId)
        if (!dir.exists()) dir.mkdirs()
        val body = buildString {
            append("{\n")
            append("  \"transactionId\": ").append(jsonString(transactionId)).append(",\n")
            append("  \"entries\": [\n")
            entries.forEachIndexed { index, entry ->
                append("    {\n")
                append("      \"originalPath\": ").append(jsonString(entry.originalPath)).append(",\n")
                append("      \"quarantinePath\": ").append(jsonString(entry.quarantinePath)).append(",\n")
                append("      \"sha256\": ").append(jsonString(entry.sha256)).append(",\n")
                append("      \"sizeBytes\": ").append(entry.sizeBytes).append(",\n")
                if (entry.groupSha256 != null) {
                    append("      \"groupSha256\": ").append(jsonString(entry.groupSha256)).append(",\n")
                }
                append("      \"timestampEpochMs\": ").append(entry.timestampEpochMs).append("\n")
                append("    }").append(if (index < entries.lastIndex) "," else "").append("\n")
            }
            append("  ]\n")
            append("}\n")
        }
        manifestFile(transactionId).writeText(body, Charsets.UTF_8)
    }

    /**
     * Parses a manifest written by [writeManifest]. Field extraction is
     * scoped per entry object so file names containing escaped quotes
     * or backslashes round-trip correctly.
     */
    private fun parseManifest(text: String): List<QuarantineEntry> {
        val transactionId = extractStringField(text, "transactionId") ?: ""
        val entriesStart = text.indexOf("\"entries\"")
        if (entriesStart < 0) return emptyList()
        val entriesText = text.substring(entriesStart)
        val entries = mutableListOf<QuarantineEntry>()
        var cursor = 0
        while (true) {
            val objectStart = entriesText.indexOf('{', cursor)
            if (objectStart < 0) break
            val objectEnd = findObjectEnd(entriesText, objectStart)
            if (objectEnd < 0) break
            val obj = entriesText.substring(objectStart, objectEnd + 1)
            val original = extractStringField(obj, "originalPath")
            val quarantine = extractStringField(obj, "quarantinePath")
            val sha = extractStringField(obj, "sha256")
            val timestamp = extractLongField(obj, "timestampEpochMs")
            if (original != null && quarantine != null && sha != null && timestamp != null) {
                entries += QuarantineEntry(
                    transactionId, original, quarantine, sha, timestamp,
                    sizeBytes = extractLongField(obj, "sizeBytes") ?: 0L,
                    groupSha256 = extractStringField(obj, "groupSha256")
                )
            }
            cursor = objectEnd + 1
        }
        return entries
    }

    /** Index of the closing brace matching the '{' at [start], string-aware. */
    private fun findObjectEnd(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                !inString && c == '{' -> depth++
                !inString && c == '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun extractStringField(text: String, field: String): String? {
        val key = "\"$field\""
        val keyIndex = text.indexOf(key)
        if (keyIndex < 0) return null
        var i = text.indexOf(':', keyIndex + key.length)
        if (i < 0) return null
        i++
        while (i < text.length && text[i].isWhitespace()) i++
        if (i >= text.length || text[i] != '"') return null
        i++
        val value = StringBuilder()
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' && i + 1 < text.length -> {
                    when (val next = text[i + 1]) {
                        'n' -> value.append('\n')
                        'r' -> value.append('\r')
                        't' -> value.append('\t')
                        'u' -> {
                            val hex = text.substring(i + 2, minOf(i + 6, text.length))
                            value.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                            i += 4
                        }
                        else -> value.append(next)
                    }
                    i += 2
                }
                c == '"' -> return value.toString()
                else -> {
                    value.append(c)
                    i++
                }
            }
        }
        return null
    }

    private fun extractLongField(text: String, field: String): Long? {
        val key = "\"$field\""
        val keyIndex = text.indexOf(key)
        if (keyIndex < 0) return null
        var i = text.indexOf(':', keyIndex + key.length)
        if (i < 0) return null
        i++
        while (i < text.length && text[i].isWhitespace()) i++
        val start = i
        while (i < text.length && (text[i].isDigit() || text[i] == '-')) i++
        if (start == i) return null
        return text.substring(start, i).toLongOrNull()
    }

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (c in value) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    companion object {
        const val QUARANTINE_DIR_NAME: String = ".grok_quarantine"
        const val MANIFEST_NAME: String = "manifest.json"
        const val DELETE_PERMANENT_MESSAGE: String = "not enabled in v1, use QUARANTINE"

        /**
         * Moves a file, falling back to copy-then-delete across
         * filesystems. The copy is hash-verified before the source is
         * removed, so a failed copy never loses the original.
         */
        fun moveFile(source: File, destination: File): Result<Unit> {
            if (!source.exists()) {
                return Result.failure(IllegalArgumentException("source does not exist: ${source.path}"))
            }
            destination.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    return Result.failure(IllegalStateException("cannot create directory: ${parent.path}"))
                }
            }
            if (source.renameTo(destination)) return Result.success(Unit)
            // Cross-filesystem fallback.
            val hashBefore = Hashing.sha256File(source)
            return try {
                source.inputStream().use { input ->
                    destination.outputStream().use { output -> input.copyTo(output) }
                }
                if (!destination.exists() || Hashing.sha256File(destination) != hashBefore) {
                    destination.delete()
                    Result.failure(IllegalStateException("copy verification failed moving ${source.path}"))
                } else if (!source.delete()) {
                    Result.failure(IllegalStateException("copied but could not remove source: ${source.path}"))
                } else {
                    Result.success(Unit)
                }
            } catch (e: Exception) {
                destination.delete()
                Result.failure(e)
            }
        }
    }
}
