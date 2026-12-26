package com.grokphoneagent.tools

import java.io.File

/**
 * Quarantine-first deletion.
 *
 * A QUARANTINE operation moves a file to
 * `<baseDir>/.grok_quarantine/<transactionId>/` (on Android, baseDir is
 * the shared-storage root, giving `/.grok_quarantine/<transactionId>/`)
 * and records it in that directory's manifest.json (Step 6 format:
 * transactionId, planId, status, createdAt, groupHash, keepPath,
 * keepHash, candidates[]). The manifest lives in shared storage
 * inside the quarantine folder, so history can be rebuilt by
 * scanning `.grok_quarantine/<id>/manifest.json` even after the app
 * (and its app-private cache) is uninstalled. Folders without a
 * valid manifest are ORPHANED/RECOVERABLE: counted and listed,
 * never auto-deleted and never auto-rolled back.
 * [rollback] restores every file from the manifest, verifying
 * hashes, then keeps the folder + manifest marked ROLLED_BACK so
 * the rebuilt history still reflects it.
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

    /** Step 6 manifest document stored inside the quarantine folder. */
    data class QuarantineManifest(
        val transactionId: String,
        val planId: String,
        /** COMPLETED / FAILED / ROLLED_BACK / IN_PROGRESS; null in pre-Step-6 manifests. */
        val status: String?,
        val createdAtEpochMs: Long,
        val groupHash: String?,
        val keepPath: String?,
        val keepHash: String?,
        val candidates: List<QuarantineEntry>,
        /** True when parsed from a pre-Step-6 manifest (entries[] only). */
        val legacy: Boolean = false
    ) {
        /** planId == transactionId == folder name, or the manifest is not trusted. */
        fun idsMatchFolder(folderName: String): Boolean =
            transactionId == folderName && planId == folderName
    }

    /**
     * One folder found by scanning `.grok_quarantine/`. [manifest]
     * is null (or id-mismatched) for ORPHANED/RECOVERABLE folders:
     * status unknown, files listed, never auto-deleted/rolled back.
     */
    data class QuarantineFolder(
        val transactionId: String,
        val dir: File,
        val manifest: QuarantineManifest?,
        /** Files inside, excluding manifest.json itself. */
        val files: List<File>,
        val bytesInQuarantine: Long,
        /** Manifest createdAt, else oldest file/folder modified time. */
        val oldestEpochMs: Long?,
        val orphanReason: String?
    ) {
        val orphaned: Boolean get() = orphanReason != null
    }

    fun quarantineRoot(): File = File(baseDir, QUARANTINE_DIR_NAME)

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
    fun quarantine(
        source: File,
        transactionId: String,
        groupSha256: String? = null,
        keepPath: String? = null,
        keepHash: String? = null
    ): Result<QuarantineEntry> {
        if (!source.exists()) {
            return Result.failure(IllegalArgumentException("source does not exist: ${source.path}"))
        }
        if (!source.isFile) {
            return Result.failure(IllegalArgumentException("quarantine supports files only in v1: ${source.path}"))
        }
        // Step 6: an existing manifest whose ids do not match the
        // folder is not trusted — refuse before moving anything.
        val existing = readManifestDocument(transactionId)
        if (existing != null && !existing.idsMatchFolder(transactionId)) {
            return Result.failure(
                IllegalStateException(
                    "manifest id mismatch in ${quarantineDir(transactionId).path}: " +
                        "planId=${existing.planId} transactionId=${existing.transactionId} " +
                        "folder=$transactionId — nothing moved"
                )
            )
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
        writeManifest(
            QuarantineManifest(
                transactionId = transactionId,
                planId = transactionId,
                status = existing?.status ?: STATUS_IN_PROGRESS,
                createdAtEpochMs = existing?.createdAtEpochMs ?: entry.timestampEpochMs,
                groupHash = groupSha256 ?: existing?.groupHash,
                keepPath = keepPath ?: existing?.keepPath,
                keepHash = keepHash ?: existing?.keepHash,
                candidates = entries
            )
        )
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
        val document = readManifestDocument(transactionId)
        if (document == null) {
            // Orphan folder: no manifest, no guessed restore path.
            return OpResult(
                operation = marker,
                status = OpStatus.FAILED,
                message = "no quarantine manifest found for transaction $transactionId — " +
                    "orphaned folder left untouched, nothing restored or deleted"
            )
        }
        if (!document.idsMatchFolder(transactionId)) {
            return OpResult(
                operation = marker,
                status = OpStatus.FAILED,
                message = "manifest id mismatch for transaction $transactionId " +
                    "(planId=${document.planId}, transactionId=${document.transactionId}) — nothing restored"
            )
        }
        val entries = document.candidates
        if (entries.isEmpty()) {
            return OpResult(
                operation = marker,
                status = OpStatus.FAILED,
                message = "quarantine manifest has no candidates for transaction $transactionId"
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
        // Step 6: keep folder + manifest, marked ROLLED_BACK, so a
        // history rebuild after reinstall still counts it. The
        // quarantined copies themselves are already restored/gone.
        writeManifest(document.copy(status = STATUS_ROLLED_BACK))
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

    fun readManifest(transactionId: String): List<QuarantineEntry> =
        readManifestDocument(transactionId)?.candidates ?: emptyList()

    /**
     * Parses `.grok_quarantine/<id>/manifest.json` (Step 6 format,
     * or the pre-Step-6 entries[] format as legacy). Null when the
     * manifest is absent or unreadable — an orphan folder.
     */
    fun readManifestDocument(transactionId: String): QuarantineManifest? {
        val manifest = manifestFile(transactionId)
        if (!manifest.exists() || !manifest.isFile) return null
        val text = try {
            manifest.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            return null
        }
        return parseManifestDocument(text)
    }

    /** Updates manifest status/keep info in place; no-op without a manifest. */
    fun updateManifestStatus(
        transactionId: String,
        status: String,
        keepPath: String? = null,
        keepHash: String? = null,
        groupHash: String? = null
    ): Boolean {
        val document = readManifestDocument(transactionId) ?: return false
        if (!document.idsMatchFolder(transactionId)) return false
        writeManifest(
            document.copy(
                status = status,
                keepPath = keepPath ?: document.keepPath,
                keepHash = keepHash ?: document.keepHash,
                groupHash = groupHash ?: document.groupHash,
                legacy = false
            )
        )
        return true
    }

    /**
     * Step 6 rebuild scan: every folder under `.grok_quarantine/`,
     * with its manifest when valid. Folders without a manifest, or
     * with planId/transactionId not matching the folder name, are
     * ORPHANED/RECOVERABLE (status unknown). Read-only: this scan
     * never deletes or restores anything.
     */
    fun scanQuarantine(): List<QuarantineFolder> {
        val root = quarantineRoot()
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        return dirs.map { dir ->
            val files = dir.walkTopDown()
                .filter { it.isFile && it.name != MANIFEST_NAME }
                .sortedBy { it.absolutePath }
                .toList()
            val document = readManifestDocument(dir.name)
            val orphanReason = when {
                document == null -> "no manifest.json — status unknown"
                !document.idsMatchFolder(dir.name) ->
                    "manifest id mismatch (planId=${document.planId}, " +
                        "transactionId=${document.transactionId}, folder=${dir.name}) — status unknown"
                else -> null
            }
            val oldest = document?.createdAtEpochMs?.takeIf { it > 0 }
                ?: (files.map { it.lastModified() } + dir.lastModified())
                    .filter { it > 0 }.minOrNull()
            QuarantineFolder(
                transactionId = dir.name,
                dir = dir,
                manifest = if (orphanReason == null) document else null,
                files = files,
                bytesInQuarantine = files.sumOf { it.length() },
                oldestEpochMs = oldest,
                orphanReason = orphanReason
            )
        }.sortedBy { it.oldestEpochMs ?: Long.MAX_VALUE }
    }

    private fun writeManifest(document: QuarantineManifest) {
        val dir = quarantineDir(document.transactionId)
        if (!dir.exists()) dir.mkdirs()
        val body = buildString {
            append("{\n")
            append("  \"transactionId\": ").append(jsonString(document.transactionId)).append(",\n")
            append("  \"planId\": ").append(jsonString(document.planId)).append(",\n")
            append("  \"status\": ").append(jsonString(document.status ?: STATUS_IN_PROGRESS)).append(",\n")
            append("  \"createdAt\": ").append(document.createdAtEpochMs).append(",\n")
            append("  \"groupHash\": ")
                .append(document.groupHash?.let { jsonString(it) } ?: "null").append(",\n")
            append("  \"keepPath\": ")
                .append(document.keepPath?.let { jsonString(it) } ?: "null").append(",\n")
            append("  \"keepHash\": ")
                .append(document.keepHash?.let { jsonString(it) } ?: "null").append(",\n")
            append("  \"candidates\": [\n")
            document.candidates.forEachIndexed { index, entry ->
                append("    {\n")
                append("      \"originalPath\": ").append(jsonString(entry.originalPath)).append(",\n")
                append("      \"quarantinePath\": ").append(jsonString(entry.quarantinePath)).append(",\n")
                append("      \"sizeBytes\": ").append(entry.sizeBytes).append(",\n")
                append("      \"sha256\": ").append(jsonString(entry.sha256)).append(",\n")
                if (entry.groupSha256 != null) {
                    append("      \"groupSha256\": ").append(jsonString(entry.groupSha256)).append(",\n")
                }
                append("      \"timestampEpochMs\": ").append(entry.timestampEpochMs).append("\n")
                append("    }").append(if (index < document.candidates.lastIndex) "," else "").append("\n")
            }
            append("  ]\n")
            append("}\n")
        }
        manifestFile(document.transactionId).writeText(body, Charsets.UTF_8)
    }

    /**
     * Parses a Step 6 manifest, or a pre-Step-6 manifest
     * (transactionId + entries[]) as legacy with status unknown.
     * Field extraction is scoped per candidate object so file names
     * containing escaped quotes or backslashes round-trip correctly.
     * Top-level fields are read only from the text before the
     * candidates/entries array, so candidate fields never shadow them.
     */
    private fun parseManifestDocument(text: String): QuarantineManifest? {
        val arrayKey = when {
            text.contains("\"candidates\"") -> "\"candidates\""
            text.contains("\"entries\"") -> "\"entries\""
            else -> return null
        }
        val arrayStart = text.indexOf(arrayKey)
        val header = text.substring(0, arrayStart)
        val transactionId = extractStringField(header, "transactionId") ?: return null
        val legacy = arrayKey == "\"entries\""
        val candidates = parseCandidates(text.substring(arrayStart), transactionId)
        return QuarantineManifest(
            transactionId = transactionId,
            planId = extractStringField(header, "planId") ?: transactionId,
            status = extractStringField(header, "status"),
            createdAtEpochMs = extractLongField(header, "createdAt")
                ?: candidates.minOfOrNull { it.timestampEpochMs } ?: 0L,
            groupHash = extractStringField(header, "groupHash")
                ?: candidates.firstNotNullOfOrNull { it.groupSha256 },
            keepPath = extractStringField(header, "keepPath"),
            keepHash = extractStringField(header, "keepHash"),
            candidates = candidates,
            legacy = legacy
        )
    }

    private fun parseCandidates(arrayText: String, transactionId: String): List<QuarantineEntry> {
        val entries = mutableListOf<QuarantineEntry>()
        var cursor = 0
        while (true) {
            val objectStart = arrayText.indexOf('{', cursor)
            if (objectStart < 0) break
            val objectEnd = findObjectEnd(arrayText, objectStart)
            if (objectEnd < 0) break
            val obj = arrayText.substring(objectStart, objectEnd + 1)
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
        const val STATUS_IN_PROGRESS: String = "IN_PROGRESS"
        const val STATUS_COMPLETED: String = "COMPLETED"
        const val STATUS_FAILED: String = "FAILED"
        const val STATUS_ROLLED_BACK: String = "ROLLED_BACK"
        const val STATUS_ORPHANED: String = "ORPHANED"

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
