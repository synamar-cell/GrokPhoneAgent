package com.grokphoneagent.tools

import java.io.File
import java.util.UUID

/**
 * PLAN -> EXECUTE -> VERIFY -> AUDIT for file/app operations.
 *
 * [createPlan] only inspects: it totals items/bytes from what actually
 * exists on disk and lists risks. Nothing mutates until
 * [executePlan] is called with the plan's approval token
 * (sha256(planId + operations.toString())). Execution runs in batches,
 * verifies SHA-256 before/after every file operation, stops at the
 * first failure, and logs an [OpResult] for every operation —
 * including the ones skipped because of that failure.
 */
class PlanManager(
    private val quarantineManager: QuarantineManager,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() }
) {

    private val plans = mutableMapOf<String, Plan>()
    private val transactions = mutableMapOf<String, Transaction>()

    /**
     * Step 5: [planId] IS the transaction id and the quarantine
     * folder name (planId == transactionId == .grok_quarantine/<id>).
     * Callers that show the destination in an approval dialog pass
     * the one id here; the approval token derives from that same id.
     */
    fun createPlan(operations: List<Operation>, planId: String = idGenerator()): Plan {
        var totalBytes = 0L
        val risks = mutableListOf<String>()

        for (op in operations) {
            when (op.type) {
                OpType.DELETE_PERMANENT ->
                    risks += "DELETE_PERMANENT is not enabled in v1 and will fail; use QUARANTINE instead: ${op.sourcePath}"
                OpType.UNINSTALL -> {
                    risks += "UNINSTALL ${op.packageName}: app and its data may be removed"
                    if (op.isSystemApp) {
                        risks += "system app uninstall: ${op.packageName} is a system app"
                    }
                }
                OpType.UI_TAP, OpType.UI_TYPE, OpType.UI_SCROLL ->
                    risks += "${op.type} in a plan will fail; UI actions require executeUiAction with a fresh snapshotId"
                OpType.MOVE, OpType.COPY, OpType.QUARANTINE -> Unit
            }
            if (op.confidence < LOW_CONFIDENCE_THRESHOLD) {
                risks += "low confidence (${op.confidence}) for ${op.type} ${op.sourcePath ?: op.packageName ?: ""}".trim()
            }
            val sourcePath = op.sourcePath
            if (sourcePath != null && op.type in FILE_OPS) {
                val source = File(sourcePath)
                if (!source.exists()) {
                    risks += "source does not exist: $sourcePath"
                } else if (source.isFile) {
                    totalBytes += source.length()
                }
            }
            val destinationPath = op.destinationPath
            if (destinationPath != null && File(destinationPath).exists()) {
                risks += "overwrite destination: $destinationPath already exists"
            }
        }

        val rollbackPossible = operations.all { it.type in ROLLBACKABLE_OPS }
        if (!rollbackPossible) {
            risks += "rollback not possible for every operation in this plan"
        }

        val plan = Plan(
            id = planId,
            operations = operations,
            totalItems = operations.size,
            totalBytes = totalBytes,
            risks = risks,
            rollbackPossible = rollbackPossible,
            approvalToken = Hashing.sha256Hex(planId + operations.toString()),
            createdAtEpochMs = clock()
        )
        plans[planId] = plan
        return plan
    }

    /**
     * Executes an approved plan. A token mismatch rejects the whole
     * plan before anything runs. Execution stops at the first failure;
     * remaining operations are logged as SKIPPED.
     */
    fun executePlan(
        planId: String,
        approvalToken: String,
        batchSize: Int = PhoneTools.DEFAULT_BATCH_SIZE,
        // Step 5: transaction id defaults to the plan id and must
        // equal it — one id for plan, transaction and quarantine
        // folder, so the dialog destination always matches history.
        transactionId: String = planId,
        groupSha256: String? = null,
        // Step 6: recorded in the quarantine manifest so history
        // rebuilds from shared storage after reinstall.
        keepPath: String? = null,
        keepHash: String? = null
    ): Transaction {
        val startedAt = clock()
        if (transactionId != planId) {
            return record(
                Transaction(
                    id = planId,
                    planId = planId,
                    status = TransactionStatus.REJECTED,
                    results = emptyList(),
                    startedAtEpochMs = startedAt,
                    finishedAtEpochMs = clock(),
                    message = "transactionId must equal planId (Step 5 unified id): " +
                        "$transactionId != $planId"
                )
            )
        }
        val plan = plans[planId]
        if (plan == null) {
            return record(
                Transaction(
                    id = transactionId,
                    planId = planId,
                    status = TransactionStatus.REJECTED,
                    results = emptyList(),
                    startedAtEpochMs = startedAt,
                    finishedAtEpochMs = clock(),
                    message = "unknown planId: $planId"
                )
            )
        }
        if (approvalToken != plan.approvalToken) {
            return record(
                Transaction(
                    id = transactionId,
                    planId = planId,
                    status = TransactionStatus.REJECTED,
                    results = emptyList(),
                    startedAtEpochMs = startedAt,
                    finishedAtEpochMs = clock(),
                    message = "approval token mismatch: plan not executed"
                )
            )
        }

        val effectiveBatchSize = if (batchSize > 0) batchSize else PhoneTools.DEFAULT_BATCH_SIZE
        val results = mutableListOf<OpResult>()
        var failed = false
        for (batch in plan.operations.chunked(effectiveBatchSize)) {
            for (op in batch) {
                if (failed) {
                    results += OpResult(
                        operation = op,
                        status = OpStatus.SKIPPED,
                        message = "skipped: execution stopped at first failure",
                        timestampEpochMs = clock()
                    )
                    continue
                }
                val result = executeOperation(op, transactionId, groupSha256, keepPath, keepHash)
                results += result
                if (result.status == OpStatus.FAILED) failed = true
            }
        }

        // Step 6: manifest status reflects execution outcome
        // (DuplicateExecutor overwrites after VERIFY checks).
        if (plan.operations.any { it.type == OpType.QUARANTINE } &&
            results.any { it.status == OpStatus.SUCCESS }
        ) {
            quarantineManager.updateManifestStatus(
                transactionId,
                if (failed) QuarantineManager.STATUS_FAILED
                else QuarantineManager.STATUS_COMPLETED,
                keepPath = keepPath, keepHash = keepHash, groupHash = groupSha256
            )
        }
        val anySuccess = results.any { it.status == OpStatus.SUCCESS }
        val status = when {
            !failed -> TransactionStatus.COMPLETED
            anySuccess -> TransactionStatus.PARTIAL
            else -> TransactionStatus.FAILED
        }
        return record(
            Transaction(
                id = transactionId,
                planId = planId,
                status = status,
                results = results,
                startedAtEpochMs = startedAt,
                finishedAtEpochMs = clock(),
                message = if (failed) "stopped at first failure" else null
            )
        )
    }

    private fun executeOperation(
        op: Operation,
        transactionId: String,
        groupSha256: String? = null,
        keepPath: String? = null,
        keepHash: String? = null
    ): OpResult {
        return when (op.type) {
            OpType.DELETE_PERMANENT -> OpResult(
                operation = op,
                status = OpStatus.FAILED,
                message = QuarantineManager.DELETE_PERMANENT_MESSAGE,
                timestampEpochMs = clock()
            )
            OpType.UNINSTALL -> OpResult(
                operation = op,
                status = OpStatus.FAILED,
                message = "UNINSTALL not available in v1 core: requires the Android package installer and user confirmation",
                timestampEpochMs = clock()
            )
            OpType.UI_TAP, OpType.UI_TYPE, OpType.UI_SCROLL -> OpResult(
                operation = op,
                status = OpStatus.FAILED,
                message = "UI actions must go through executeUiAction with a fresh snapshotId, not a plan",
                timestampEpochMs = clock()
            )
            OpType.QUARANTINE -> executeQuarantine(op, transactionId, groupSha256, keepPath, keepHash)
            OpType.MOVE -> executeMoveOrCopy(op, move = true)
            OpType.COPY -> executeMoveOrCopy(op, move = false)
        }
    }

    private fun executeQuarantine(
        op: Operation,
        transactionId: String,
        groupSha256: String? = null,
        keepPath: String? = null,
        keepHash: String? = null
    ): OpResult {
        val sourcePath = op.sourcePath
            ?: return failed(op, "QUARANTINE requires sourcePath")
        val source = File(sourcePath)
        if (!source.exists()) return failed(op, "source does not exist: $sourcePath")
        val hashBefore = if (source.isFile) Hashing.sha256File(source) else null
        val result = quarantineManager.quarantine(source, transactionId, groupSha256, keepPath, keepHash)
        return result.fold(
            onSuccess = { entry ->
                OpResult(
                    operation = op,
                    status = OpStatus.SUCCESS,
                    message = "quarantined to ${entry.quarantinePath}",
                    sourceSha256 = hashBefore,
                    destinationSha256 = entry.sha256,
                    outputPath = entry.quarantinePath,
                    timestampEpochMs = clock()
                )
            },
            onFailure = { error -> failed(op, "quarantine failed: ${error.message}", hashBefore) }
        )
    }

    private fun executeMoveOrCopy(op: Operation, move: Boolean): OpResult {
        val verb = if (move) "MOVE" else "COPY"
        val sourcePath = op.sourcePath ?: return failed(op, "$verb requires sourcePath")
        val destinationPath = op.destinationPath ?: return failed(op, "$verb requires destinationPath")
        val source = File(sourcePath)
        val destination = File(destinationPath)
        if (!source.exists()) return failed(op, "source does not exist: $sourcePath")
        if (!source.isFile) return failed(op, "$verb supports files only in v1: $sourcePath")
        if (destination.exists()) {
            // Safety-first: an approved plan still never overwrites.
            return failed(op, "destination already exists, refusing to overwrite: $destinationPath")
        }
        val hashBefore = Hashing.sha256File(source)
        val outcome: Result<Unit> = if (move) {
            QuarantineManager.moveFile(source, destination)
        } else {
            try {
                destination.parentFile?.let { parent ->
                    if (!parent.exists()) parent.mkdirs()
                }
                source.inputStream().use { input ->
                    destination.outputStream().use { output -> input.copyTo(output) }
                }
                Result.success(Unit)
            } catch (e: Exception) {
                destination.delete()
                Result.failure(e)
            }
        }
        outcome.onFailure { return failed(op, "$verb failed: ${it.message}", hashBefore) }
        if (!destination.exists()) {
            return failed(op, "$verb failed, destination missing: $destinationPath", hashBefore)
        }
        val hashAfter = Hashing.sha256File(destination)
        if (hashAfter != hashBefore) {
            return OpResult(
                operation = op,
                status = OpStatus.FAILED,
                message = "hash mismatch after $verb: $hashBefore != $hashAfter",
                sourceSha256 = hashBefore,
                destinationSha256 = hashAfter,
                outputPath = destination.absolutePath,
                timestampEpochMs = clock()
            )
        }
        if (!move && (!source.exists() || Hashing.sha256File(source) != hashBefore)) {
            return failed(op, "source changed during COPY: $sourcePath", hashBefore)
        }
        return OpResult(
            operation = op,
            status = OpStatus.SUCCESS,
            message = "${if (move) "moved" else "copied"} to $destinationPath",
            sourceSha256 = hashBefore,
            destinationSha256 = hashAfter,
            outputPath = destination.absolutePath,
            timestampEpochMs = clock()
        )
    }

    /**
     * VERIFY: every successful file operation's output must still
     * exist with the hash recorded at execution time.
     */
    fun verifyTransaction(id: String): Boolean {
        val transaction = transactions[id] ?: return false
        for (result in transaction.results) {
            if (result.status != OpStatus.SUCCESS) continue
            val outputPath = result.outputPath ?: continue
            val output = File(outputPath)
            if (!output.exists() || !output.isFile) return false
            val expected = result.destinationSha256 ?: continue
            if (Hashing.sha256File(output) != expected) return false
        }
        return true
    }

    fun getTransactionLog(id: String? = null): List<Transaction> =
        if (id == null) {
            transactions.values.sortedBy { it.startedAtEpochMs }
        } else {
            listOfNotNull(transactions[id])
        }

    /**
     * Undoes a transaction in reverse order: quarantined files are
     * restored from the manifest, moves are moved back, and copies
     * made by the transaction are removed only when their hash still
     * matches what the transaction wrote.
     */
    fun rollbackTransaction(id: String): OpResult {
        val marker = Operation(type = OpType.QUARANTINE)
        val transaction = transactions[id]
            ?: return OpResult(marker, OpStatus.FAILED, "unknown transaction id: $id", timestampEpochMs = clock())
        if (transaction.status == TransactionStatus.ROLLED_BACK) {
            return OpResult(marker, OpStatus.FAILED, "transaction already rolled back: $id", timestampEpochMs = clock())
        }

        var quarantineRolledBack = false
        for (result in transaction.results.asReversed()) {
            if (result.status != OpStatus.SUCCESS) continue
            val op = result.operation
            when (op.type) {
                OpType.QUARANTINE -> {
                    if (!quarantineRolledBack) {
                        val rollback = quarantineManager.rollback(id)
                        if (rollback.status == OpStatus.FAILED) return rollback
                        quarantineRolledBack = true
                    }
                }
                OpType.MOVE -> {
                    val current = result.outputPath?.let { File(it) }
                    val original = op.sourcePath?.let { File(it) }
                    if (current == null || original == null || !current.exists()) {
                        return OpResult(marker, OpStatus.FAILED, "cannot roll back MOVE, output missing: ${result.outputPath}", timestampEpochMs = clock())
                    }
                    if (original.exists()) {
                        return OpResult(marker, OpStatus.FAILED, "cannot roll back MOVE, original path occupied: ${original.path}", timestampEpochMs = clock())
                    }
                    if (result.destinationSha256 != null && Hashing.sha256File(current) != result.destinationSha256) {
                        return OpResult(marker, OpStatus.FAILED, "cannot roll back MOVE, file changed since transaction: ${current.path}", timestampEpochMs = clock())
                    }
                    QuarantineManager.moveFile(current, original).onFailure {
                        return OpResult(marker, OpStatus.FAILED, "rollback MOVE failed: ${it.message}", timestampEpochMs = clock())
                    }
                }
                OpType.COPY -> {
                    val copy = result.outputPath?.let { File(it) }
                    if (copy != null && copy.exists()) {
                        if (result.destinationSha256 != null && Hashing.sha256File(copy) != result.destinationSha256) {
                            return OpResult(marker, OpStatus.FAILED, "cannot roll back COPY, copy changed since transaction: ${copy.path}", timestampEpochMs = clock())
                        }
                        if (!copy.delete()) {
                            return OpResult(marker, OpStatus.FAILED, "rollback COPY could not remove: ${copy.path}", timestampEpochMs = clock())
                        }
                    }
                }
                else -> return OpResult(
                    marker,
                    OpStatus.FAILED,
                    "operation ${op.type} is not rollbackable",
                    timestampEpochMs = clock()
                )
            }
        }

        transactions[id] = transaction.copy(
            status = TransactionStatus.ROLLED_BACK,
            finishedAtEpochMs = clock()
        )
        return OpResult(
            operation = marker,
            status = OpStatus.SUCCESS,
            message = "transaction $id rolled back",
            timestampEpochMs = clock()
        )
    }

    private fun failed(op: Operation, message: String, sourceSha256: String? = null): OpResult =
        OpResult(
            operation = op,
            status = OpStatus.FAILED,
            message = message,
            sourceSha256 = sourceSha256,
            timestampEpochMs = clock()
        )

    private fun record(transaction: Transaction): Transaction {
        transactions[transaction.id] = transaction
        return transaction
    }

    companion object {
        /** Below this planner confidence, a plan flags a low-confidence risk. */
        const val LOW_CONFIDENCE_THRESHOLD: Double = 0.8

        private val FILE_OPS = setOf(OpType.MOVE, OpType.COPY, OpType.QUARANTINE, OpType.DELETE_PERMANENT)
        private val ROLLBACKABLE_OPS = setOf(OpType.MOVE, OpType.COPY, OpType.QUARANTINE)
    }
}
