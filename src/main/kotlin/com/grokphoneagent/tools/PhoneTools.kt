package com.grokphoneagent.tools

import java.io.File
import java.security.MessageDigest

/**
 * Phone Tools v1 — safety-first Android device agent contract.
 *
 * Flow: READ -> PLAN -> EXECUTE -> VERIFY -> AUDIT.
 *
 * Hard rules enforced by this layer:
 *  - Never fabricate device state. A read that this build cannot perform
 *    returns null (unavailable), never invented values.
 *  - Never execute without approval. Mutating work runs only through
 *    [PhoneTools.executePlan] with the plan's approval token, or
 *    [PhoneTools.executeUiAction] with a fresh screen snapshot id.
 *  - Delete means quarantine first (see QuarantineManager), so every
 *    removal is reversible. DELETE_PERMANENT is not enabled in v1.
 *
 * This file is pure Kotlin/JVM (no Android SDK dependency) so the core
 * logic and its unit tests run anywhere. Android-specific reads
 * (device info, installed apps, screen state, UI actions) sit behind
 * this interface; an Android implementation supplies them, and the
 * bundled [LocalPhoneTools] honestly reports them as unavailable
 * instead of guessing.
 */

enum class OpType {
    MOVE,
    COPY,
    QUARANTINE,
    DELETE_PERMANENT,
    UNINSTALL,
    UI_TAP,
    UI_TYPE,
    UI_SCROLL
}

enum class OpStatus {
    SUCCESS,
    FAILED,
    SKIPPED
}

enum class TransactionStatus {
    IN_PROGRESS,
    COMPLETED,
    PARTIAL,
    FAILED,
    REJECTED,
    ROLLED_BACK
}

/** One filesystem entry as actually observed on disk. */
data class FileEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedEpochMs: Long,
    /** Lowercase hex SHA-256, present only when hashing was requested. */
    val sha256: String? = null
)

/** One installed application, as reported by the Android layer. */
data class AppEntry(
    val packageName: String,
    val label: String,
    val versionName: String? = null,
    val isSystem: Boolean = false,
    val apkPath: String? = null,
    val sizeBytes: Long? = null,
    /** Null when genuinely unavailable (needs usage-access permission). */
    val lastUsedEpochMs: Long? = null
)

/**
 * A single proposed mutation. Nothing in an [Operation] has happened
 * yet; it only takes effect inside an approved plan (file/app ops) or
 * a fresh-snapshot UI action (UI_* ops).
 *
 * [confidence] is the planner's confidence that this operation is what
 * the user wants, in [0.0, 1.0]. Low confidence is surfaced as a plan
 * risk (see PlanManager.LOW_CONFIDENCE_THRESHOLD).
 */
data class Operation(
    val type: OpType,
    val sourcePath: String? = null,
    val destinationPath: String? = null,
    val packageName: String? = null,
    val confidence: Double = 1.0,
    /** True when [packageName] is a system app (set by the planner from listApps). */
    val isSystemApp: Boolean = false,
    val uiX: Int? = null,
    val uiY: Int? = null,
    val uiText: String? = null,
    /** Accessibility view id of the target node, from the snapshot. */
    val uiNodeId: String? = null,
    val scrollDirection: String? = null
)

/**
 * An immutable, reviewable proposal. [approvalToken] binds approval to
 * exactly these operations: sha256(planId + operations.toString()).
 * Changing any operation changes the token.
 */
data class Plan(
    val id: String,
    val operations: List<Operation>,
    val totalItems: Int,
    val totalBytes: Long,
    val risks: List<String>,
    val rollbackPossible: Boolean,
    val approvalToken: String,
    val createdAtEpochMs: Long
)

/** Outcome of one operation. Every executed or skipped op gets one. */
data class OpResult(
    val operation: Operation,
    val status: OpStatus,
    val message: String,
    val sourceSha256: String? = null,
    val destinationSha256: String? = null,
    /** Where the file ended up (destination, or quarantine path). */
    val outputPath: String? = null,
    val timestampEpochMs: Long = System.currentTimeMillis()
)

/** Audit record of one executePlan / rollback attempt. */
data class Transaction(
    val id: String,
    val planId: String,
    val status: TransactionStatus,
    val results: List<OpResult>,
    val startedAtEpochMs: Long,
    val finishedAtEpochMs: Long? = null,
    val message: String? = null
)

/** One accessibility node. Bounds are "left,top,right,bottom" in px. */
data class UiNode(
    val id: String? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    val className: String? = null,
    val bounds: String? = null,
    val clickable: Boolean = false,
    val children: List<UiNode> = emptyList()
)

/**
 * A point-in-time view of the screen. UI actions must reference the
 * latest snapshot id; acting on a stale snapshot is refused, because
 * the screen may have changed since it was captured.
 */
data class ScreenSnapshot(
    val id: String,
    val capturedAtEpochMs: Long,
    val packageName: String? = null,
    /** Best-effort activity class name; null when unknown, never guessed. */
    val activityName: String? = null,
    val root: UiNode? = null
)

data class DeviceInfo(
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int
)

data class StorageInfo(
    val totalBytes: Long,
    val freeBytes: Long,
    val usedBytes: Long
)

/** Files with byte-identical content (same SHA-256 and size). */
data class DuplicateGroup(
    val sha256: String,
    val sizeBytes: Long,
    val paths: List<String>
)

interface PhoneTools {

    // ---- READ (read-only, no approval needed) ----
    // A null return means "unavailable in this build/environment".
    // Implementations must never fabricate device state to fill these in.

    fun getDeviceInfo(): DeviceInfo?

    fun getStorageInfo(): StorageInfo?

    fun listApps(includeSystem: Boolean): List<AppEntry>?

    fun listDirectory(path: String, recursive: Boolean, limit: Int): List<FileEntry>

    fun getFileMetadata(path: String, includeHash: Boolean): FileEntry?

    fun findExactDuplicates(paths: List<String>): List<DuplicateGroup>

    fun getScreenState(): ScreenSnapshot?

    // ---- PLAN (no device mutation, no approval needed) ----

    fun createPlan(operations: List<Operation>): Plan

    // ---- EXECUTE (approval required) ----

    /**
     * Executes an approved plan in batches of [batchSize], stopping at
     * the first failure. Rejects (status REJECTED, nothing executed)
     * when [approvalToken] does not match the plan.
     */
    fun executePlan(planId: String, approvalToken: String, batchSize: Int = DEFAULT_BATCH_SIZE): Transaction

    /**
     * Executes one UI_* operation against the screen captured as
     * [snapshotId]. Refused when the snapshot is stale or unknown.
     */
    fun executeUiAction(snapshotId: String, op: Operation): OpResult

    // ---- VERIFY / AUDIT / ROLLBACK ----

    /** Re-checks a transaction's outputs still exist with matching hashes. */
    fun verifyTransaction(id: String): Boolean

    /** All transactions, or the single one with [id] when given. */
    fun getTransactionLog(id: String? = null): List<Transaction>

    /** Undoes a transaction where possible (quarantine/move/copy). */
    fun rollbackTransaction(id: String): OpResult

    companion object {
        const val DEFAULT_BATCH_SIZE: Int = 20
    }
}

/** SHA-256 helpers shared by planning, quarantine and verification. */
object Hashing {

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Hashes a file's contents. Caller must check the file exists first. */
    fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * Pure-JVM [PhoneTools]: real filesystem reads and plan execution,
 * honest "unavailable" for Android-only state. An Android build
 * subclasses or wraps this and supplies device/app/screen access via
 * PackageManager and an AccessibilityService; until then those reads
 * return null rather than invented values.
 */
open class LocalPhoneTools(
    private val planManager: PlanManager,
    private val storageRoot: File = File("/")
) : PhoneTools {

    @Volatile
    private var latestSnapshot: ScreenSnapshot? = null

    /** Called by the Android layer whenever a fresh snapshot is captured. */
    fun registerSnapshot(snapshot: ScreenSnapshot) {
        latestSnapshot = snapshot
    }

    override fun getDeviceInfo(): DeviceInfo? = null // Android layer only; never fabricated.

    override fun getStorageInfo(): StorageInfo? {
        if (!storageRoot.exists()) return null
        val total = storageRoot.totalSpace
        val free = storageRoot.freeSpace
        if (total <= 0L) return null
        return StorageInfo(totalBytes = total, freeBytes = free, usedBytes = total - free)
    }

    override fun listApps(includeSystem: Boolean): List<AppEntry>? = null // Needs PackageManager.

    override fun listDirectory(path: String, recursive: Boolean, limit: Int): List<FileEntry> {
        val root = File(path)
        if (!root.exists() || !root.isDirectory) return emptyList()
        val cappedLimit = if (limit > 0) limit else Int.MAX_VALUE
        val entries = mutableListOf<FileEntry>()
        val walk: Sequence<File> =
            if (recursive) root.walkTopDown().drop(1) else (root.listFiles()?.asSequence() ?: emptySequence())
        for (file in walk) {
            if (entries.size >= cappedLimit) break
            entries += file.toEntry(includeHash = false)
        }
        return entries
    }

    override fun getFileMetadata(path: String, includeHash: Boolean): FileEntry? {
        val file = File(path)
        if (!file.exists()) return null
        return file.toEntry(includeHash = includeHash && file.isFile)
    }

    override fun findExactDuplicates(paths: List<String>): List<DuplicateGroup> {
        val byHash = mutableMapOf<String, MutableList<File>>()
        for (path in paths) {
            val file = File(path)
            // Never assume: missing paths and directories are skipped,
            // not reported as duplicates of anything.
            if (!file.exists() || !file.isFile) continue
            val hash = Hashing.sha256File(file)
            byHash.getOrPut(hash) { mutableListOf() } += file
        }
        return byHash.entries
            .filter { it.value.size > 1 }
            .map { (hash, files) ->
                DuplicateGroup(
                    sha256 = hash,
                    sizeBytes = files.first().length(),
                    paths = files.map { it.absolutePath }.sorted()
                )
            }
            .sortedByDescending { it.sizeBytes }
    }

    override fun getScreenState(): ScreenSnapshot? = latestSnapshot

    override fun createPlan(operations: List<Operation>): Plan = planManager.createPlan(operations)

    override fun executePlan(planId: String, approvalToken: String, batchSize: Int): Transaction =
        planManager.executePlan(planId, approvalToken, batchSize)

    override fun executeUiAction(snapshotId: String, op: Operation): OpResult {
        val latest = latestSnapshot
        if (latest == null || latest.id != snapshotId) {
            return OpResult(
                operation = op,
                status = OpStatus.FAILED,
                message = "stale or unknown snapshotId '$snapshotId': capture a fresh screen state before UI actions"
            )
        }
        if (op.type !in setOf(OpType.UI_TAP, OpType.UI_TYPE, OpType.UI_SCROLL)) {
            return OpResult(
                operation = op,
                status = OpStatus.FAILED,
                message = "executeUiAction only accepts UI_TAP, UI_TYPE or UI_SCROLL, not ${op.type}"
            )
        }
        // Fresh snapshot, but this pure-JVM build has no AccessibilityService
        // to perform the gesture. Fail honestly instead of pretending.
        return OpResult(
            operation = op,
            status = OpStatus.FAILED,
            message = "UI actions not available in v1 core: requires the Android AccessibilityService implementation"
        )
    }

    override fun verifyTransaction(id: String): Boolean = planManager.verifyTransaction(id)

    override fun getTransactionLog(id: String?): List<Transaction> = planManager.getTransactionLog(id)

    override fun rollbackTransaction(id: String): OpResult = planManager.rollbackTransaction(id)

    private fun File.toEntry(includeHash: Boolean): FileEntry = FileEntry(
        path = absolutePath,
        name = name,
        isDirectory = isDirectory,
        sizeBytes = if (isFile) length() else 0L,
        lastModifiedEpochMs = lastModified(),
        sha256 = if (includeHash) Hashing.sha256File(this) else null
    )
}
