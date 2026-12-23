package com.grokphoneagent.tools

import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Step 3/4 — real duplicate finder. Step 3 was READ + PLAN only;
 * Step 4 enables EXECUTE for ONE exact group at a time through
 * [DuplicateExecutor] (approval dialog, re-hash abort, quarantine,
 * verify, rollback). All-groups stays plan-only.
 *
 * Safety contract:
 *  - Scanning never modifies, moves or deletes anything.
 *  - Files are grouped by size first; SHA-256 is computed ONLY for
 *    files whose size collides with another file's size. Unique-size
 *    files are never hashed and never reported as duplicates.
 *  - EXACT duplicate = same size AND same SHA-256. Same size (or a
 *    similar name) with a different / uncomputed hash is
 *    REVIEW_REQUIRED, never grouped as exact.
 *  - A cancelled scan returns partial results explicitly marked
 *    [DuplicateScanResult.cancelled]; they must never be presented
 *    as a complete scan.
 *  - KEEP selection (Step 4 audit addendum): a non-hidden, named
 *    file with a real extension is preferred over temp/hidden
 *    copies (.org.chromium.*, dotfiles, no-extension temp names);
 *    oldest wins only among equally-preferred copies. A temp/hidden
 *    file must NEVER be KEEP when a named copy exists. If every
 *    copy is temp/hidden, the group is REVIEW_REQUIRED and
 *    execution is blocked. A named-vs-temp timestamp tie is
 *    resolved by this preference to the named file and is NOT
 *    blocked (Group 1 shape); only a temp/hidden KEEP blocks.
 *
 * Skipped while walking: any `.grok_quarantine` directory (our own
 * quarantine store), any `Android/data` subtree, symlinked
 * directories, and files smaller than [MIN_FILE_SIZE_BYTES]
 * (1 MB = 1,000,000 bytes; a file of exactly that size is included).
 */
object DuplicateFinder {

    const val MIN_FILE_SIZE_BYTES: Long = 1_000_000L

    const val QUARANTINE_DIR_NAME: String = ".grok_quarantine"

    enum class ScanPhase { SCANNING, HASHING }

    /** One eligible file as observed during the scan. */
    data class ScannedFile(
        val path: String,
        val sizeBytes: Long,
        val lastModifiedEpochMs: Long,
        /** Set only when the file's size collided and it was hashed. */
        val sha256: String? = null
    )

    /**
     * Byte-identical files (same size + same SHA-256).
     * [keep] is the preferred copy (see [selectKeep]); [candidates]
     * are the proposed QUARANTINE targets. [reclaimableBytes]
     * assumes keeping one copy. [executable] is false when KEEP
     * would still be a temp/hidden file: such a group is
     * REVIEW_REQUIRED and must never execute.
     */
    data class ExactDuplicateGroup(
        val sha256: String,
        val sizeBytes: Long,
        val files: List<ScannedFile>
    ) {
        val count: Int get() = files.size
        val shortHash: String get() = sha256.take(12)
        val reclaimableBytes: Long get() = sizeBytes * (files.size - 1)
        val keep: ScannedFile get() = selectKeep(files)
        val candidates: List<ScannedFile> get() = files.filter { it.path != keep.path }
        val keepIsTempOrHidden: Boolean get() = isTempOrHidden(keep.path)
        val executable: Boolean get() = !keepIsTempOrHidden
        val blockedReason: String?
            get() = if (executable) null else
                "REVIEW_REQUIRED: every copy is a temp/hidden file, so KEEP would be " +
                    "temp/hidden (${keep.path}); execution blocked"
    }

    /**
     * Files that look similar (same size, or similar name) but are
     * NOT proven byte-identical. Never auto-planned for quarantine.
     */
    data class ReviewRequiredGroup(
        val reason: String,
        val sizeBytes: Long?,
        val files: List<ScannedFile>
    ) {
        val label: String get() = "REVIEW_REQUIRED"
    }

    data class DuplicateScanResult(
        val roots: List<String>,
        /** Regular files seen while walking (before the size filter). */
        val scannedCount: Int,
        /** Files at/above the size threshold that entered grouping. */
        val eligibleCount: Int,
        /** Files actually hashed (size collisions only). */
        val hashedCount: Int,
        val skippedSmallCount: Int,
        val exactGroups: List<ExactDuplicateGroup>,
        val reviewRequiredGroups: List<ReviewRequiredGroup>,
        /** True when the user cancelled: results are partial. */
        val cancelled: Boolean,
        val startedAtEpochMs: Long,
        val finishedAtEpochMs: Long
    ) {
        val totalReclaimableBytes: Long get() = exactGroups.sumOf { it.reclaimableBytes }
        val duplicateFileCount: Int get() = exactGroups.sumOf { it.count }
        val quarantineCandidateCount: Int get() = exactGroups.sumOf { it.candidates.size }
    }

    /**
     * True for temp/hidden copies that must never be KEEP when a
     * named copy exists: dotfiles / hidden path segments,
     * `.org.chromium.*` browser temp files, temp extensions, and
     * names with no real extension (e.g. bare numeric temp names).
     * A "real extension" is 1-10 alphanumeric chars containing a
     * letter, after a dot that is not the first character.
     */
    fun isTempOrHidden(path: String): Boolean {
        val segments = path.split('/', '\\').filter { it.isNotEmpty() }
        if (segments.any { it.startsWith(".") && it != "." && it != ".." }) return true
        val name = segments.lastOrNull() ?: return true
        val lower = name.lowercase(Locale.US)
        if (lower.contains(".org.chromium.")) return true
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return true // no extension: temp name
        val extension = name.substring(dot + 1)
        if (extension.isEmpty() || extension.length > 10) return true
        if (!extension.all { it.isLetterOrDigit() }) return true
        if (extension.none { it.isLetter() }) return true
        if (extension.lowercase(Locale.US) in TEMP_EXTENSIONS) return true
        return false
    }

    private val TEMP_EXTENSIONS = setOf("tmp", "temp", "part", "crdownload", "download", "partial")

    /**
     * KEEP selection (Step 4 addendum, NOT oldest-only):
     * (a) non-hidden named file with a real extension first,
     * (b) temp/hidden copies last, (c) then oldest modified,
     * ties by shortest path then lexicographic. So a named PDF
     * newer than a temp copy is KEEP (Group 7), and a named .apk
     * tied on timestamp with a temp copy is KEEP and executable
     * (Group 1) — the tie is resolved by preference, not blocked.
     */
    fun selectKeep(files: List<ScannedFile>): ScannedFile {
        require(files.isNotEmpty()) { "selectKeep needs at least one file" }
        return files.minWith(
            compareBy<ScannedFile> { if (isTempOrHidden(it.path)) 1 else 0 }
                .thenBy { it.lastModifiedEpochMs }
                .thenBy { it.path.length }
                .thenBy { it.path }
        )
    }

    /** QUARANTINE operations for one exact group (keep-oldest excluded). */
    fun quarantineOperations(group: ExactDuplicateGroup): List<Operation> =
        group.candidates.map { candidate ->
            Operation(OpType.QUARANTINE, sourcePath = candidate.path)
        }

    /**
     * QUARANTINE operations for every executable exact group.
     * REVIEW_REQUIRED (temp/hidden-KEEP) groups are excluded: they
     * must never be planned into an executable set.
     */
    fun quarantineOperations(groups: List<ExactDuplicateGroup>): List<Operation> =
        groups.filter { it.executable }.flatMap { quarantineOperations(it) }

    /**
     * Recursive scan of [roots]. [onProgress] receives
     * (phase, scannedCount, hashedCount, currentPath). [isCancelled]
     * is polled during the walk and during hashing. [hasher] is
     * injectable so tests can prove unique-size files are not hashed.
     */
    fun scan(
        roots: List<File>,
        minFileSizeBytes: Long = MIN_FILE_SIZE_BYTES,
        hasher: (File) -> String = { Hashing.sha256File(it) },
        isCancelled: () -> Boolean = { false },
        onProgress: (ScanPhase, Int, Int, String?) -> Unit = { _, _, _, _ -> }
    ): DuplicateScanResult {
        val startedAt = System.currentTimeMillis()
        var scanned = 0
        var skippedSmall = 0
        var cancelled = false
        val eligible = mutableListOf<ScannedFile>()

        // ---- Walk (READ only) ----
        val stack = ArrayDeque<File>()
        roots.filter { it.exists() }.forEach { stack.addLast(it) }
        while (stack.isNotEmpty()) {
            if (isCancelled()) {
                cancelled = true
                break
            }
            val current = stack.removeLast()
            if (current.isDirectory) {
                if (isSkippedDirectory(current)) continue
                val children = try {
                    current.listFiles()
                } catch (e: SecurityException) {
                    null
                } ?: continue
                for (child in children) {
                    if (child.isDirectory) {
                        if (!Files.isSymbolicLink(child.toPath())) stack.addLast(child)
                    } else if (child.isFile) {
                        if (isCancelled()) {
                            cancelled = true
                            break
                        }
                        scanned++
                        val size = child.length()
                        if (size < minFileSizeBytes) {
                            skippedSmall++
                        } else {
                            eligible += ScannedFile(
                                path = child.absolutePath,
                                sizeBytes = size,
                                lastModifiedEpochMs = child.lastModified()
                            )
                        }
                        if (scanned % 25 == 0) {
                            onProgress(ScanPhase.SCANNING, scanned, 0, child.absolutePath)
                        }
                    }
                }
                if (cancelled) break
            } else if (current.isFile) {
                scanned++
                val size = current.length()
                if (size < minFileSizeBytes) {
                    skippedSmall++
                } else {
                    eligible += ScannedFile(
                        path = current.absolutePath,
                        sizeBytes = size,
                        lastModifiedEpochMs = current.lastModified()
                    )
                }
            }
        }
        onProgress(ScanPhase.SCANNING, scanned, 0, null)

        // ---- Group by size, hash ONLY size collisions ----
        var hashed = 0
        val hashedFiles = mutableListOf<ScannedFile>()
        val bySize = eligible.groupBy { it.sizeBytes }
        for ((_, sameSize) in bySize) {
            if (sameSize.size < 2) continue // unique size: never hashed
            for (file in sameSize) {
                if (isCancelled()) {
                    cancelled = true
                    break
                }
                val hash = try {
                    hasher(File(file.path))
                } catch (e: Exception) {
                    // Unreadable mid-scan: exclude from grouping rather
                    // than guessing. It stays out of exact AND review.
                    null
                }
                hashed++
                if (hash != null) hashedFiles += file.copy(sha256 = hash)
                if (hashed % 10 == 0) {
                    onProgress(ScanPhase.HASHING, scanned, hashed, file.path)
                }
            }
            if (cancelled) break
        }
        onProgress(ScanPhase.HASHING, scanned, hashed, null)

        // ---- Exact groups: same size AND same hash ----
        val exactGroups = hashedFiles
            .groupBy { it.sizeBytes to it.sha256 }
            .values
            .filter { it.size >= 2 }
            .map { files ->
                ExactDuplicateGroup(
                    sha256 = files.first().sha256!!,
                    sizeBytes = files.first().sizeBytes,
                    files = files.sortedWith(
                        compareBy<ScannedFile> { it.lastModifiedEpochMs }.thenBy { it.path }
                    )
                )
            }
            .sortedByDescending { it.reclaimableBytes }

        val exactPaths = exactGroups.flatMap { group -> group.files.map { it.path } }.toSet()

        // ---- REVIEW_REQUIRED ----
        val reviewGroups = mutableListOf<ReviewRequiredGroup>()

        // (a) Same size, different hash: hashed files in a size bucket
        // with more than one distinct hash, excluding files already
        // proven exact duplicates of each other. If every file in the
        // bucket has a unique hash, all of them are review-required.
        for ((size, sameSize) in hashedFiles.groupBy { it.sizeBytes }) {
            val distinctHashes = sameSize.map { it.sha256 }.distinct()
            if (distinctHashes.size < 2) continue
            val unmatched = sameSize.filter { it.path !in exactPaths }
            if (unmatched.isNotEmpty()) {
                reviewGroups += ReviewRequiredGroup(
                    reason = "same size ($size bytes) but different SHA-256 — not exact duplicates",
                    sizeBytes = size,
                    files = unmatched.sortedBy { it.path }
                )
            }
        }

        // (b) Similar names (e.g. "video.mp4" / "video (1).mp4" /
        // "video - Copy.mp4") that are not all one exact group.
        // Size may differ, in which case no hash was computed; either
        // way they are never treated as exact without a hash match.
        val reviewPaths = reviewGroups.flatMap { it.files.map { f -> f.path } }.toSet()
        val bySimilarName = eligible
            .filter { it.path !in exactPaths && it.path !in reviewPaths }
            .groupBy { similarNameKey(File(it.path).name) }
        for ((_, sameName) in bySimilarName) {
            if (sameName.size < 2) continue
            reviewGroups += ReviewRequiredGroup(
                reason = "similar file names without a SHA-256 match — not exact duplicates",
                sizeBytes = null,
                files = sameName.sortedBy { it.path }
            )
        }

        return DuplicateScanResult(
            roots = roots.map { it.absolutePath },
            scannedCount = scanned,
            eligibleCount = eligible.size,
            hashedCount = hashed,
            skippedSmallCount = skippedSmall,
            exactGroups = exactGroups,
            reviewRequiredGroups = reviewGroups.sortedByDescending { it.files.size },
            cancelled = cancelled,
            startedAtEpochMs = startedAt,
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private fun isSkippedDirectory(dir: File): Boolean {
        if (dir.name == QUARANTINE_DIR_NAME) return true
        // Any Android/data subtree, wherever it appears.
        val segments = dir.absolutePath.split(File.separatorChar).filter { it.isNotEmpty() }
        for (i in 0 until segments.size - 1) {
            if (segments[i].equals("Android", ignoreCase = true) &&
                segments[i + 1].equals("data", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Normalizes "video (1).mp4", "video - Copy.mp4", "video_copy.mp4"
     * and "video.mp4" to the same key. Extension must match.
     */
    fun similarNameKey(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val extension = if (dot > 0) fileName.substring(dot + 1) else ""
        var normalized = base.lowercase(Locale.US).trim()
        normalized = normalized.replace(Regex("\\s*\\(\\d+\\)\\s*$"), "")
        normalized = normalized.replace(Regex("\\s*[-_ ]copy(\\s*\\(\\d+\\))?\\s*$"), "")
        normalized = normalized.replace(Regex("\\s+"), " ").trim()
        return "$normalized.${extension.lowercase(Locale.US)}"
    }

    /**
     * Plain-text audit report. Paths, sizes, hashes and decisions
     * only — never file contents.
     */
    fun buildAuditReport(
        result: DuplicateScanResult,
        deviceDescription: String? = null,
        generatedAtEpochMs: Long = System.currentTimeMillis()
    ): String {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val report = StringBuilder()
        report.appendLine("GrokPhoneAgent — Duplicate Finder Audit (Step 4: one-group EXECUTE, all-groups plan-only)")
        report.appendLine("Generated: ${dateFormat.format(Date(generatedAtEpochMs))}")
        if (deviceDescription != null) report.appendLine("Device: $deviceDescription")
        report.appendLine("Scan roots: ${result.roots.joinToString(", ")}")
        report.appendLine(
            "Scanned files: ${result.scannedCount} " +
                "(eligible >= ${MIN_FILE_SIZE_BYTES} bytes: ${result.eligibleCount}, " +
                "skipped smaller: ${result.skippedSmallCount}, hashed: ${result.hashedCount})"
        )
        if (result.cancelled) {
            report.appendLine("WARNING: scan was CANCELLED — results below are PARTIAL, not complete.")
        }
        report.appendLine(
            "Exact duplicate groups: ${result.exactGroups.size}, " +
                "duplicate files: ${result.duplicateFileCount}, " +
                "quarantine candidates (keep preferred copy): ${result.quarantineCandidateCount}, " +
                "total reclaimable if keep 1 per group: ${result.totalReclaimableBytes} bytes"
        )
        report.appendLine("Step 4: EXECUTE is enabled for ONE exact group at a time only, after approval + re-hash. ALL GROUPS plan is plan-only. REVIEW_REQUIRED groups never execute. This report itself moved nothing.")
        report.appendLine()

        result.exactGroups.forEachIndexed { index, group ->
            report.appendLine(
                "EXACT GROUP ${index + 1}: sha256=${group.sha256} (short ${group.shortHash}), " +
                    "count=${group.count}, size each=${group.sizeBytes} bytes, " +
                    "reclaimable=${group.reclaimableBytes} bytes"
            )
            if (!group.executable) {
                report.appendLine("  ${group.blockedReason}")
            }
            for (file in group.files) {
                val role = if (file.path == group.keep.path) "KEEP (preferred copy)" else "QUARANTINE candidate"
                report.appendLine(
                    "  [$role] ${file.path} " +
                        "(modified ${dateFormat.format(Date(file.lastModifiedEpochMs))})"
                )
            }
            report.appendLine()
        }

        if (result.reviewRequiredGroups.isNotEmpty()) {
            report.appendLine("REVIEW_REQUIRED (similar, NOT exact duplicates — never auto-quarantined):")
            result.reviewRequiredGroups.forEachIndexed { index, group ->
                report.appendLine("REVIEW GROUP ${index + 1}: ${group.reason}")
                for (file in group.files) {
                    report.appendLine(
                        "  [REVIEW_REQUIRED] ${file.path} (${file.sizeBytes} bytes, " +
                            "sha256=${file.sha256 ?: "not computed — unique size"})"
                    )
                }
                report.appendLine()
            }
        }
        return report.toString()
    }
}
