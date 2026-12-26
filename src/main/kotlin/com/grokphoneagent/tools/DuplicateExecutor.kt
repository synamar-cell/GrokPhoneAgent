package com.grokphoneagent.tools

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Step 4 — EXECUTE for exact duplicates, ONE group at a time.
 *
 * Safety contract:
 *  - Only a single exact-duplicate group can execute. The all-groups
 *    plan is plan-only and [execute] refuses it. REVIEW_REQUIRED
 *    groups (including temp/hidden-KEEP groups) never execute.
 *  - No approval = no move: [execute] requires approved=true, which
 *    the UI sets only from the APPROVE QUARANTINE dialog button.
 *    The PlanManager approval token is still required internally.
 *  - Before any move, KEEP and every candidate are re-hashed and
 *    compared with the scan (hash + size). Any change, or a missing
 *    KEEP, aborts the WHOLE transaction and moves nothing.
 *  - Candidates only move to `<base>/.grok_quarantine/<txId>/` with
 *    manifest.json. KEEP is never moved. DELETE_PERMANENT and
 *    UNINSTALL do not exist here.
 *  - After moving, every check is verified and reported true/false.
 *  - Every step is audit-logged and the transaction is persisted so
 *    history + rollback survive an app restart.
 */
class DuplicateExecutor(
    private val quarantineManager: QuarantineManager,
    private val planManager: PlanManager,
    private val store: TransactionStore,
    private val audit: AuditLog,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() }
) {

    /** A prepared duplicate plan. [executable] false = plan-only. */
    data class DuplicatePlan(
        val transactionId: String,
        val plan: Plan,
        /** The single group, or null for the all-groups plan. */
        val group: DuplicateFinder.ExactDuplicateGroup?,
        val groups: List<DuplicateFinder.ExactDuplicateGroup>,
        val scopeLabel: String,
        val executable: Boolean,
        val blockedReason: String?,
        /** Exact quarantine destination shown in the dialog. */
        val quarantineDestination: String
    ) {
        val keepPaths: List<String> get() = groups.map { it.keep.path }
        val candidatePaths: List<String> get() =
            groups.filter { it.executable }.flatMap { g -> g.candidates.map { it.path } }
    }

    data class VerifyCheck(val name: String, val passed: Boolean, val detail: String)

    data class ExecutionReport(
        val transactionId: String,
        val status: String, // COMPLETED / ABORTED / FAILED
        val message: String,
        val checks: List<VerifyCheck> = emptyList(),
        val movedPaths: List<String> = emptyList()
    ) {
        val allChecksPassed: Boolean get() = checks.isNotEmpty() && checks.all { it.passed }
    }

    /** One-group plan: executable unless the group is REVIEW_REQUIRED. */
    fun createGroupPlan(
        group: DuplicateFinder.ExactDuplicateGroup,
        scopeLabel: String
    ): DuplicatePlan {
        // Step 5: ONE id — planId == transactionId == folder name.
        val transactionId = idGenerator()
        val plan = planManager.createPlan(
            DuplicateFinder.quarantineOperations(group), planId = transactionId
        )
        val destination = quarantineManager.quarantineDir(transactionId).absolutePath
        audit.log(
            AuditLog.PLAN_CREATED, transactionId,
            "scope=$scopeLabel group=${group.sha256} keep=${group.keep.path} " +
                "candidates=${group.candidates.joinToString(",") { it.path }} " +
                "items=${plan.totalItems} bytes=${plan.totalBytes} destination=$destination " +
                "executable=${group.executable}"
        )
        return DuplicatePlan(
            transactionId = transactionId,
            plan = plan,
            group = group,
            groups = listOf(group),
            scopeLabel = scopeLabel,
            executable = group.executable,
            blockedReason = group.blockedReason,
            quarantineDestination = destination
        )
    }

    /** All-groups plan: ALWAYS plan-only in Step 4. */
    fun createAllGroupsPlan(
        groups: List<DuplicateFinder.ExactDuplicateGroup>,
        scopeLabel: String
    ): DuplicatePlan {
        val transactionId = idGenerator()
        val plan = planManager.createPlan(
            DuplicateFinder.quarantineOperations(groups), planId = transactionId
        )
        val destination = quarantineManager.quarantineDir(transactionId).absolutePath
        audit.log(
            AuditLog.PLAN_CREATED, transactionId,
            "scope=$scopeLabel groups=${groups.size} items=${plan.totalItems} " +
                "bytes=${plan.totalBytes} executable=false (all-groups plan-only in Step 4)"
        )
        return DuplicatePlan(
            transactionId = transactionId,
            plan = plan,
            group = null,
            groups = groups,
            scopeLabel = scopeLabel,
            executable = false,
            blockedReason = "ALL GROUPS EXECUTE DISABLED — one group at a time",
            quarantineDestination = destination
        )
    }

    /**
     * Executes an approved one-group plan. [approved] must come from
     * the APPROVE QUARANTINE button; anything else moves nothing.
     */
    fun execute(duplicatePlan: DuplicatePlan, approved: Boolean): ExecutionReport {
        val txId = duplicatePlan.transactionId
        val group = duplicatePlan.group
        if (!approved) {
            return ExecutionReport(txId, ABORTED, "not approved — nothing moved")
        }
        if (group == null || !duplicatePlan.executable) {
            val reason = duplicatePlan.blockedReason
                ?: "plan is not executable (one exact group at a time only)"
            audit.log(AuditLog.ABORT, txId, "execute refused: $reason")
            return ExecutionReport(txId, ABORTED, "execute refused: $reason — nothing moved")
        }
        audit.log(
            AuditLog.APPROVED, txId,
            "group=${group.sha256} keep=${group.keep.path} " +
                "candidates=${group.candidates.joinToString(",") { it.path }}"
        )

        // ---- RE-HASH all-or-nothing before any move ----
        val abortReason = rehashAbortReason(group)
        if (abortReason != null) {
            audit.log(AuditLog.ABORT, txId, abortReason)
            store.save(
                TransactionRecord(
                    id = txId,
                    timeEpochMs = clock(),
                    groupSha256 = group.sha256,
                    items = group.candidates.size,
                    bytes = duplicatePlan.plan.totalBytes,
                    status = ABORTED,
                    keepPath = group.keep.path,
                    candidatePaths = group.candidates.map { it.path },
                    quarantineDir = duplicatePlan.quarantineDestination,
                    message = abortReason
                )
            )
            return ExecutionReport(txId, ABORTED, "ABORTED — nothing moved. $abortReason")
        }
        audit.log(
            AuditLog.REHASH_OK, txId,
            "KEEP and ${group.candidates.size} candidate(s) match scan hash/size ${group.sha256}"
        )

        // ---- MOVE candidates only (KEEP never in operations) ----
        val transaction = planManager.executePlan(
            planId = duplicatePlan.plan.id,
            approvalToken = duplicatePlan.plan.approvalToken,
            transactionId = txId,
            groupSha256 = group.sha256
        )
        val moved = transaction.results
            .filter { it.status == OpStatus.SUCCESS }
            .mapNotNull { it.operation.sourcePath }
        for (result in transaction.results) {
            if (result.status == OpStatus.SUCCESS) {
                audit.log(
                    AuditLog.MOVED, txId,
                    "${result.operation.sourcePath} -> ${result.outputPath}"
                )
            }
        }

        // ---- VERIFY, each check reported true/false ----
        val checks = verify(group, txId)
        val checksPassed = checks.all { it.passed }
        audit.log(
            AuditLog.VERIFIED, txId,
            checks.joinToString("; ") { "${it.name}=${it.passed}" }
        )

        val status = when {
            transaction.status == TransactionStatus.COMPLETED && checksPassed -> COMPLETED
            else -> FAILED
        }
        val message = when (status) {
            COMPLETED -> "quarantined ${moved.size} candidate(s); all verify checks passed"
            else -> "execution ${transaction.status}: ${transaction.message ?: ""} " +
                "moved=${moved.size}; verify checks passed=$checksPassed. " +
                "Already-moved files stay in quarantine; rollback is available."
        }
        store.save(
            TransactionRecord(
                id = txId,
                timeEpochMs = clock(),
                groupSha256 = group.sha256,
                items = group.candidates.size,
                bytes = duplicatePlan.plan.totalBytes,
                status = status,
                keepPath = group.keep.path,
                candidatePaths = group.candidates.map { it.path },
                quarantineDir = duplicatePlan.quarantineDestination,
                message = message
            )
        )
        return ExecutionReport(txId, status, message, checks, moved)
    }

    /** Null when KEEP + candidates still match the scan exactly. */
    private fun rehashAbortReason(group: DuplicateFinder.ExactDuplicateGroup): String? {
        val keep = File(group.keep.path)
        if (!keep.exists() || !keep.isFile) {
            return "KEEP file missing since scan: ${group.keep.path}"
        }
        if (keep.length() != group.sizeBytes) {
            return "KEEP size changed since scan: ${group.keep.path} " +
                "(${keep.length()} != ${group.sizeBytes} bytes)"
        }
        val keepHash = Hashing.sha256File(keep)
        if (keepHash != group.sha256) {
            return "KEEP hash changed since scan: ${group.keep.path} ($keepHash != ${group.sha256})"
        }
        for (candidate in group.candidates) {
            val file = File(candidate.path)
            if (!file.exists() || !file.isFile) {
                return "candidate missing since scan: ${candidate.path}"
            }
            if (file.length() != group.sizeBytes) {
                return "candidate size changed since scan: ${candidate.path} " +
                    "(${file.length()} != ${group.sizeBytes} bytes)"
            }
            val hash = Hashing.sha256File(file)
            if (hash != group.sha256) {
                return "candidate hash changed since scan: ${candidate.path} ($hash != ${group.sha256})"
            }
        }
        return null
    }

    private fun verify(
        group: DuplicateFinder.ExactDuplicateGroup,
        transactionId: String
    ): List<VerifyCheck> {
        val checks = mutableListOf<VerifyCheck>()
        val manifest = quarantineManager.readManifest(transactionId)
        for (candidate in group.candidates) {
            val original = File(candidate.path)
            checks += VerifyCheck(
                "candidate gone from original: ${candidate.path}",
                !original.exists(),
                if (original.exists()) "still present" else "gone"
            )
            val entry = manifest.firstOrNull { it.originalPath == candidate.path }
            val quarantined = entry?.let { File(it.quarantinePath) }
            checks += VerifyCheck(
                "candidate present in quarantine: ${candidate.path}",
                quarantined?.exists() == true,
                entry?.quarantinePath ?: "no manifest entry"
            )
            val hashMatches = entry != null && quarantined?.exists() == true &&
                Hashing.sha256File(quarantined) == entry.sha256 &&
                entry.sha256 == group.sha256
            checks += VerifyCheck(
                "quarantine hash matches manifest: ${candidate.path}",
                hashMatches,
                "manifest sha256=${entry?.sha256}"
            )
        }
        val keep = File(group.keep.path)
        checks += VerifyCheck(
            "KEEP still present: ${group.keep.path}",
            keep.exists() && keep.isFile,
            if (keep.exists()) "present" else "MISSING"
        )
        val keepHashOk = keep.exists() && keep.isFile &&
            Hashing.sha256File(keep) == group.sha256
        checks += VerifyCheck(
            "KEEP hash unchanged: ${group.keep.path}",
            keepHashOk,
            "expected ${group.sha256}"
        )
        return checks
    }

    fun history(): List<TransactionRecord> = store.load().sortedByDescending { it.timeEpochMs }

    /**
     * Step 5 history summary header. Candidates/bytes in quarantine
     * are counted from the actual manifests of transactions that
     * have not been rolled back (COMPLETED, or FAILED/PARTIAL with
     * files still quarantined); a COMPLETED record whose manifest
     * is unreadable falls back to its recorded items/bytes.
     * ROLLED_BACK and ABORTED records contribute nothing.
     */
    data class HistorySummary(
        val completedCount: Int,
        val rolledBackCount: Int,
        val candidatesInQuarantine: Int,
        val bytesInQuarantine: Long,
        /** Null when history is empty — shown honestly as none. */
        val oldestTransactionEpochMs: Long?
    )

    fun historySummary(): HistorySummary {
        val records = store.load()
        var candidates = 0
        var bytes = 0L
        for (record in records) {
            if (record.status == ROLLED_BACK || record.status == ABORTED) continue
            val entries = quarantineManagerFor(record).readManifest(record.id)
            if (entries.isNotEmpty()) {
                candidates += entries.size
                bytes += entries.sumOf { it.sizeBytes }
            } else if (record.status == COMPLETED) {
                candidates += record.items
                bytes += record.bytes
            }
        }
        return HistorySummary(
            completedCount = records.count { it.status == COMPLETED },
            rolledBackCount = records.count { it.status == ROLLED_BACK },
            candidatesInQuarantine = candidates,
            bytesInQuarantine = bytes,
            oldestTransactionEpochMs = records.minOfOrNull { it.timeEpochMs }
        )
    }

    /**
     * Step 5: after EXECUTE the scan is stale. Groups remaining are
     * unknown until a re-scan, and stale plan buttons stay disabled.
     * The UI applies exactly this state; regression-tested.
     */
    data class PostExecuteState(
        val planButtonsEnabled: Boolean,
        val summaryText: String
    )

    fun postExecuteState(report: ExecutionReport): PostExecuteState =
        PostExecuteState(
            planButtonsEnabled = false,
            summaryText = "Groups remaining: unknown — re-run FIND EXACT DUPLICATES " +
                "(re-scan required). Stale plan buttons are disabled until re-scan. " +
                "Use TRANSACTION HISTORY / ROLLBACK to restore."
        )

    /** True when this record has quarantined files that can roll back. */
    fun canRollback(record: TransactionRecord): Boolean {
        if (record.status != COMPLETED && record.status != FAILED) return false
        val manager = quarantineManagerFor(record)
        return manager.readManifest(record.id).isNotEmpty()
    }

    /**
     * Restores quarantined candidates to their original paths.
     * Refuses (restoring nothing) if any destination already exists;
     * verifies hashes via the manifest; audit-logs ROLLED_BACK.
     */
    fun rollback(transactionId: String): ExecutionReport {
        val record = store.load().firstOrNull { it.id == transactionId }
            ?: return ExecutionReport(transactionId, FAILED, "unknown transaction id: $transactionId")
        if (record.status == ROLLED_BACK) {
            return ExecutionReport(transactionId, FAILED, "transaction already rolled back: $transactionId")
        }
        val manager = quarantineManagerFor(record)
        val entries = manager.readManifest(transactionId)
        if (entries.isEmpty()) {
            return ExecutionReport(
                transactionId, FAILED,
                "no quarantine manifest for transaction $transactionId — nothing to roll back"
            )
        }
        val occupied = entries.firstOrNull { File(it.originalPath).exists() }
        if (occupied != null) {
            val reason = "rollback refused: destination already exists: ${occupied.originalPath}"
            audit.log(AuditLog.ABORT, transactionId, reason)
            return ExecutionReport(transactionId, FAILED, "$reason — nothing restored")
        }
        val result = manager.rollback(transactionId)
        if (result.status != OpStatus.SUCCESS) {
            audit.log(AuditLog.ABORT, transactionId, "rollback failed: ${result.message}")
            return ExecutionReport(transactionId, FAILED, "rollback failed: ${result.message}")
        }
        // Hash-verify every restored file against the manifest.
        val checks = entries.map { entry ->
            val restored = File(entry.originalPath)
            VerifyCheck(
                "restored with matching hash: ${entry.originalPath}",
                restored.exists() && Hashing.sha256File(restored) == entry.sha256,
                "expected ${entry.sha256}"
            )
        }
        audit.log(
            AuditLog.ROLLED_BACK, transactionId,
            entries.joinToString(",") { it.originalPath } +
                "; hash checks: " + checks.joinToString("; ") { "${it.passed}" }
        )
        store.save(record.copy(status = ROLLED_BACK, message = "rolled back: ${result.message}"))
        return ExecutionReport(
            transactionId,
            if (checks.all { it.passed }) ROLLED_BACK else FAILED,
            result.message,
            checks,
            entries.map { it.originalPath }
        )
    }

    /**
     * The quarantine base may differ from today's (permission state
     * changed), so derive it from the recorded quarantine directory:
     * `<base>/.grok_quarantine/<txId>`.
     */
    private fun quarantineManagerFor(record: TransactionRecord): QuarantineManager {
        val dir = File(record.quarantineDir)
        val base = dir.parentFile?.parentFile
        return if (base != null && dir.parentFile?.name == QuarantineManager.QUARANTINE_DIR_NAME) {
            QuarantineManager(base)
        } else {
            quarantineManager
        }
    }

    companion object {
        const val COMPLETED = "COMPLETED"
        const val ABORTED = "ABORTED"
        const val FAILED = "FAILED"
        const val ROLLED_BACK = "ROLLED_BACK"
    }
}

/** Persisted transaction-history record (survives app restart). */
data class TransactionRecord(
    val id: String,
    val timeEpochMs: Long,
    val groupSha256: String,
    val items: Int,
    val bytes: Long,
    val status: String,
    val keepPath: String,
    val candidatePaths: List<String>,
    val quarantineDir: String,
    val message: String? = null
)

/**
 * Append/update store for [TransactionRecord]s. One URL-encoded,
 * tab-separated record per line, so paths with spaces or special
 * characters round-trip exactly. Internal format, not an export.
 */
class TransactionStore(private val file: File) {

    @Synchronized
    fun load(): List<TransactionRecord> {
        if (!file.exists()) return emptyList()
        return file.readLines(Charsets.UTF_8).mapNotNull { line ->
            if (line.isBlank()) return@mapNotNull null
            val fields = line.split("\t").map { URLDecoder.decode(it, "UTF-8") }
            if (fields.size < 10) return@mapNotNull null
            TransactionRecord(
                id = fields[0],
                timeEpochMs = fields[1].toLongOrNull() ?: 0L,
                groupSha256 = fields[2],
                items = fields[3].toIntOrNull() ?: 0,
                bytes = fields[4].toLongOrNull() ?: 0L,
                status = fields[5],
                keepPath = fields[6],
                candidatePaths = if (fields[7].isEmpty()) emptyList()
                    else fields[7].split("\n"),
                quarantineDir = fields[8],
                message = fields[9].ifEmpty { null }
            )
        }
    }

    @Synchronized
    fun save(record: TransactionRecord) {
        val records = load().filter { it.id != record.id } + record
        file.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val text = records.sortedBy { it.timeEpochMs }.joinToString("\n") { r ->
            listOf(
                r.id, r.timeEpochMs.toString(), r.groupSha256, r.items.toString(),
                r.bytes.toString(), r.status, r.keepPath,
                r.candidatePaths.joinToString("\n"), r.quarantineDir, r.message ?: ""
            ).joinToString("\t") { URLEncoder.encode(it, "UTF-8") }
        }
        file.writeText(text + "\n", Charsets.UTF_8)
    }
}

/**
 * Append-only audit log: timestamp, event, transaction id, detail.
 * Events: PLAN_CREATED, APPROVED, REHASH_OK, ABORT, MOVED, VERIFIED,
 * ROLLED_BACK. Paths/hashes only — never file contents.
 */
class AuditLog(
    private val file: File,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    @Synchronized
    fun log(event: String, transactionId: String, detail: String) {
        file.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .format(Date(clock()))
        val safeDetail = detail.replace("\n", " ").replace("\r", " ")
        file.appendText("$timestamp\t$event\t$transactionId\t$safeDetail\n", Charsets.UTF_8)
    }

    fun readAll(): String = if (file.exists()) file.readText(Charsets.UTF_8) else ""

    companion object {
        const val PLAN_CREATED = "PLAN_CREATED"
        const val APPROVED = "APPROVED"
        const val REHASH_OK = "REHASH_OK"
        const val ABORT = "ABORT"
        const val MOVED = "MOVED"
        const val VERIFIED = "VERIFIED"
        const val ROLLED_BACK = "ROLLED_BACK"
    }
}
