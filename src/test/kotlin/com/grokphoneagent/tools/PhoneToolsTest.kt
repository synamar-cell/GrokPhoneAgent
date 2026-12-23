package com.grokphoneagent.tools

import java.io.File
import java.nio.file.Files

/**
 * Phone Tools unit tests (v1 + Step 2 + Step 3 duplicate finder). Plain Kotlin runner (no JUnit/Android
 * dependency) so they compile and run with kotlinc alone:
 *
 *   kotlinc (the three Phone Tools sources plus this test file) \
 *           -include-runtime -d phone-tools-test.jar
 *   java -jar phone-tools-test.jar
 *
 * Exits non-zero if any test fails.
 */

private var passed = 0
private var failed = 0

private fun test(name: String, body: () -> Unit) {
    try {
        body()
        passed++
        println("PASS: $name")
    } catch (e: Throwable) {
        failed++
        println("FAIL: $name -> ${e.message}")
    }
}

private fun check(condition: Boolean, message: String) {
    if (!condition) throw AssertionError(message)
}

private fun <T> checkEquals(expected: T, actual: T, message: String) {
    if (expected != actual) throw AssertionError("$message (expected=$expected, actual=$actual)")
}

private class Fixture {
    val root: File = Files.createTempDirectory("phone-tools-test").toFile()
    val quarantineManager = QuarantineManager(baseDir = root)
    val planManager = PlanManager(quarantineManager)
    val tools: LocalPhoneTools = LocalPhoneTools(planManager, storageRoot = root)

    fun file(name: String, content: String): File {
        val file = File(root, name)
        file.parentFile?.mkdirs()
        file.writeText(content)
        return file
    }

    fun cleanup() {
        root.deleteRecursively()
    }
}

fun main() {
    test("plan token mismatch is rejected and nothing executes") {
        val f = Fixture()
        try {
            val source = f.file("a.txt", "hello")
            val destination = File(f.root, "b.txt")
            val plan = f.tools.createPlan(
                listOf(Operation(OpType.MOVE, sourcePath = source.path, destinationPath = destination.path))
            )
            val transaction = f.tools.executePlan(plan.id, approvalToken = "wrong-token")
            checkEquals(TransactionStatus.REJECTED, transaction.status, "status")
            check(source.exists(), "source must be untouched after token mismatch")
            check(!destination.exists(), "destination must not be created after token mismatch")
            // The correct token still works afterwards.
            val ok = f.tools.executePlan(plan.id, plan.approvalToken)
            checkEquals(TransactionStatus.COMPLETED, ok.status, "correct token executes")
            check(destination.exists() && !source.exists(), "move happened with correct token")
        } finally {
            f.cleanup()
        }
    }

    test("approval token is sha256(planId + operations)") {
        val f = Fixture()
        try {
            val ops = listOf(Operation(OpType.QUARANTINE, sourcePath = "/tmp/x.txt"))
            val plan = f.tools.createPlan(ops)
            checkEquals(Hashing.sha256Hex(plan.id + ops.toString()), plan.approvalToken, "token formula")
        } finally {
            f.cleanup()
        }
    }

    test("quarantine + rollback restores file, verifies hash, removes quarantine copy") {
        val f = Fixture()
        try {
            val source = f.file("photos/cat photo.jpg", "fake-jpeg-bytes")
            val originalHash = Hashing.sha256File(source)
            val plan = f.tools.createPlan(listOf(Operation(OpType.QUARANTINE, sourcePath = source.path)))
            val transaction = f.tools.executePlan(plan.id, plan.approvalToken)
            checkEquals(TransactionStatus.COMPLETED, transaction.status, "quarantine transaction")
            check(!source.exists(), "original removed after quarantine")

            val quarantined = File(transaction.results.single().outputPath!!)
            check(quarantined.exists(), "quarantine copy exists")
            check(
                quarantined.path.contains(".grok_quarantine/${transaction.id}"),
                "quarantine path is .grok_quarantine/<transactionId>/, was ${quarantined.path}"
            )
            checkEquals(originalHash, Hashing.sha256File(quarantined), "hash preserved in quarantine")

            val manifest = f.quarantineManager.manifestFile(transaction.id)
            check(manifest.exists(), "manifest.json written")
            val entries = f.quarantineManager.readManifest(transaction.id)
            checkEquals(1, entries.size, "one manifest entry")
            checkEquals(source.absolutePath, entries.single().originalPath, "manifest original path")
            checkEquals(originalHash, entries.single().sha256, "manifest sha256")

            check(f.tools.verifyTransaction(transaction.id), "verify before rollback")
            val rollback = f.tools.rollbackTransaction(transaction.id)
            checkEquals(OpStatus.SUCCESS, rollback.status, "rollback succeeds: ${rollback.message}")
            check(source.exists(), "file restored to original path")
            checkEquals(originalHash, Hashing.sha256File(source), "restored hash matches")
            check(!quarantined.exists(), "quarantine copy deleted after rollback")
            check(!manifest.exists(), "manifest removed after rollback")
        } finally {
            f.cleanup()
        }
    }

    test("duplicate detection groups by content hash") {
        val f = Fixture()
        try {
            val a = f.file("a.bin", "same-content")
            val b = f.file("sub/b.bin", "same-content")
            val c = f.file("c.bin", "different-content")
            val missing = File(f.root, "missing.bin")
            val groups = f.tools.findExactDuplicates(listOf(a.path, b.path, c.path, missing.path))
            checkEquals(1, groups.size, "exactly one duplicate group")
            checkEquals(
                listOf(a.absolutePath, b.absolutePath).sorted(),
                groups.single().paths,
                "group contains the identical files only"
            )
            checkEquals(Hashing.sha256File(a), groups.single().sha256, "group hash")
        } finally {
            f.cleanup()
        }
    }

    test("execution stops at first failure and skips the rest") {
        val f = Fixture()
        try {
            val first = f.file("first.txt", "1")
            val firstCopy = File(f.root, "first-copy.txt")
            val doomed = f.file("doomed.txt", "2")
            val third = f.file("third.txt", "3")
            val thirdCopy = File(f.root, "third-copy.txt")
            val plan = f.tools.createPlan(
                listOf(
                    Operation(OpType.COPY, sourcePath = first.path, destinationPath = firstCopy.path),
                    Operation(OpType.DELETE_PERMANENT, sourcePath = doomed.path),
                    Operation(OpType.COPY, sourcePath = third.path, destinationPath = thirdCopy.path)
                )
            )
            val transaction = f.tools.executePlan(plan.id, plan.approvalToken)
            checkEquals(TransactionStatus.PARTIAL, transaction.status, "partial after failure")
            checkEquals(
                listOf(OpStatus.SUCCESS, OpStatus.FAILED, OpStatus.SKIPPED),
                transaction.results.map { it.status },
                "success, failure, skipped"
            )
            check(firstCopy.exists(), "first copy executed")
            check(doomed.exists(), "permanent delete did not happen")
            check(!thirdCopy.exists(), "third operation never executed")
            checkEquals(
                "not enabled in v1, use QUARANTINE",
                transaction.results[1].message,
                "DELETE_PERMANENT failure message"
            )
        } finally {
            f.cleanup()
        }
    }

    test("plan risks cover delete, uninstall, system app, overwrite, low confidence, missing source") {
        val f = Fixture()
        try {
            val existing = f.file("exists.txt", "x")
            val source = f.file("source.txt", "y")
            val plan = f.tools.createPlan(
                listOf(
                    Operation(OpType.DELETE_PERMANENT, sourcePath = source.path),
                    Operation(OpType.UNINSTALL, packageName = "com.example.system", isSystemApp = true),
                    Operation(OpType.MOVE, sourcePath = source.path, destinationPath = existing.path),
                    Operation(OpType.COPY, sourcePath = File(f.root, "nope.txt").path, destinationPath = File(f.root, "out.txt").path, confidence = 0.4)
                )
            )
            val risks = plan.risks.joinToString("\n")
            check(risks.contains("DELETE_PERMANENT"), "delete risk: $risks")
            check(risks.contains("UNINSTALL"), "uninstall risk: $risks")
            check(risks.contains("system app"), "system app risk: $risks")
            check(risks.contains("overwrite destination"), "overwrite risk: $risks")
            check(risks.contains("low confidence"), "low confidence risk: $risks")
            check(risks.contains("source does not exist"), "missing source risk: $risks")
            check(!plan.rollbackPossible, "plan with delete/uninstall is not fully rollbackable")
            checkEquals(4, plan.totalItems, "totalItems")
        } finally {
            f.cleanup()
        }
    }

    test("move refuses to overwrite an existing destination") {
        val f = Fixture()
        try {
            val source = f.file("new.txt", "new")
            val destination = f.file("old.txt", "old")
            val plan = f.tools.createPlan(
                listOf(Operation(OpType.MOVE, sourcePath = source.path, destinationPath = destination.path))
            )
            val transaction = f.tools.executePlan(plan.id, plan.approvalToken)
            checkEquals(TransactionStatus.FAILED, transaction.status, "overwrite refused")
            checkEquals("old", destination.readText(), "destination untouched")
            check(source.exists(), "source untouched")
        } finally {
            f.cleanup()
        }
    }

    test("UI action with stale snapshot is refused") {
        val f = Fixture()
        try {
            val op = Operation(OpType.UI_TAP, uiX = 100, uiY = 200)
            val noSnapshot = f.tools.executeUiAction("snapshot-1", op)
            checkEquals(OpStatus.FAILED, noSnapshot.status, "no snapshot captured yet")
            check(noSnapshot.message.contains("stale"), "stale message: ${noSnapshot.message}")

            f.tools.registerSnapshot(ScreenSnapshot(id = "snapshot-2", capturedAtEpochMs = 1L))
            val stale = f.tools.executeUiAction("snapshot-1", op)
            checkEquals(OpStatus.FAILED, stale.status, "old snapshot id refused")
            val fresh = f.tools.executeUiAction("snapshot-2", op)
            checkEquals(OpStatus.FAILED, fresh.status, "fresh snapshot still needs Android layer in v1 core")
            check(fresh.message.contains("AccessibilityService"), "honest unavailable message: ${fresh.message}")
        } finally {
            f.cleanup()
        }
    }

    test("reads never fabricate: missing file is null, Android-only reads are null") {
        val f = Fixture()
        try {
            checkEquals(null, f.tools.getFileMetadata(File(f.root, "missing.txt").path, includeHash = true), "missing metadata")
            checkEquals(null, f.tools.getDeviceInfo(), "device info unavailable in JVM core")
            checkEquals(null, f.tools.listApps(includeSystem = true), "apps unavailable in JVM core")
            checkEquals(null, f.tools.getScreenState(), "no snapshot captured")
            val present = f.file("present.txt", "data")
            val metadata = f.tools.getFileMetadata(present.path, includeHash = true)
            checkEquals(Hashing.sha256File(present), metadata?.sha256, "metadata hash")
            check(f.tools.listDirectory(f.root.path, recursive = false, limit = 10).isNotEmpty(), "listDirectory reads real entries")
        } finally {
            f.cleanup()
        }
    }

    test("rollback of move and copy restores original state") {
        val f = Fixture()
        try {
            val moved = f.file("moved.txt", "move-me")
            val movedTo = File(f.root, "moved-to.txt")
            val copied = f.file("copied.txt", "copy-me")
            val copiedTo = File(f.root, "copied-to.txt")
            val plan = f.tools.createPlan(
                listOf(
                    Operation(OpType.MOVE, sourcePath = moved.path, destinationPath = movedTo.path),
                    Operation(OpType.COPY, sourcePath = copied.path, destinationPath = copiedTo.path)
                )
            )
            check(plan.rollbackPossible, "move+copy plan is rollbackable")
            val transaction = f.tools.executePlan(plan.id, plan.approvalToken)
            checkEquals(TransactionStatus.COMPLETED, transaction.status, "executed")
            val rollback = f.tools.rollbackTransaction(transaction.id)
            checkEquals(OpStatus.SUCCESS, rollback.status, "rollback: ${rollback.message}")
            check(moved.exists() && !movedTo.exists(), "move undone")
            check(copied.exists() && !copiedTo.exists(), "copy removed, source kept")
            checkEquals(
                TransactionStatus.ROLLED_BACK,
                f.tools.getTransactionLog(transaction.id).single().status,
                "audit log shows rolled back"
            )
        } finally {
            f.cleanup()
        }
    }

    test("Step 2: stale snapshot and disabled service reject UI actions") {
        val tap = Operation(OpType.UI_TAP, uiX = 10, uiY = 20)
        checkEquals(
            "AccessibilityService not enabled",
            UiActionGuard.validate(false, "snap-1", "snap-1", tap),
            "disabled service refused even with fresh snapshot"
        )
        val stale = UiActionGuard.validate(true, "snap-2", "snap-1", tap)
        check(stale != null && stale.contains("stale"), "stale snapshot refused: $stale")
        check(
            UiActionGuard.validate(true, null, "snap-1", tap)?.contains("stale") == true,
            "no snapshot captured yet refused"
        )
        checkEquals(
            null,
            UiActionGuard.validate(true, "snap-1", "snap-1", tap),
            "fresh snapshot + enabled service may proceed"
        )
        val scroll = UiActionGuard.validate(true, "snap-1", "snap-1", Operation(OpType.UI_SCROLL))
        check(scroll != null && scroll.contains("UI_TAP or UI_TYPE"), "UI_SCROLL not in Step 2: $scroll")
        val before = ScreenSnapshot(
            id = "snap-1", capturedAtEpochMs = 1L, packageName = "com.example",
            root = UiNode(text = "Hello", bounds = "0,0,100,50", clickable = true)
        )
        val same = before.copy(id = "snap-2", capturedAtEpochMs = 2L)
        val changed = before.copy(
            id = "snap-3",
            root = UiNode(text = "World", bounds = "0,0,100,50", clickable = true)
        )
        check(!UiActionGuard.screenChanged(before, same), "identical screen is not a change")
        check(UiActionGuard.screenChanged(before, changed), "different text is a change")
    }

    test("Step 2: permission-missing reads return null, never partial data") {
        val sample = listOf(
            AppEntry(packageName = "com.example.user", label = "User", isSystem = false),
            AppEntry(packageName = "com.example.system", label = "System", isSystem = true)
        )
        checkEquals(
            null,
            PermissionGuards.appsOrNull(visibilityEffective = false, includeSystem = true) { sample },
            "no package visibility -> null, not a partial list"
        )
        checkEquals(
            2,
            PermissionGuards.appsOrNull(visibilityEffective = true, includeSystem = true) { sample }?.size,
            "visibility effective -> full list"
        )
        checkEquals(
            listOf("com.example.user"),
            PermissionGuards.appsOrNull(visibilityEffective = true, includeSystem = false) { sample }
                ?.map { it.packageName },
            "includeSystem=false filters system apps"
        )
        checkEquals(
            null,
            PermissionGuards.screenOrNull(serviceEnabled = false) {
                ScreenSnapshot(id = "x", capturedAtEpochMs = 1L)
            },
            "service disabled -> null screen, never fabricated"
        )
        check(
            PermissionGuards.screenOrNull(serviceEnabled = true) {
                ScreenSnapshot(id = "x", capturedAtEpochMs = 1L)
            } != null,
            "service enabled -> captured snapshot"
        )
    }

    test("Step 3: only size collisions are hashed") {
        val f = Fixture()
        try {
            val dupA = f.file("Download/dup-a.bin", "x".repeat(100))
            val dupB = f.file("Documents/dup-b.bin", "x".repeat(100))
            val unique = f.file("Download/unique.bin", "y".repeat(150))
            val hashedPaths = mutableListOf<String>()
            val result = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10,
                hasher = { file -> hashedPaths += file.absolutePath; Hashing.sha256File(file) }
            )
            checkEquals(
                listOf(dupA.absolutePath, dupB.absolutePath).sorted(),
                hashedPaths.sorted(),
                "only the two size-colliding files hashed"
            )
            check(!hashedPaths.contains(unique.absolutePath), "unique-size file never hashed")
            checkEquals(2, result.hashedCount, "hashedCount")
            checkEquals(1, result.exactGroups.size, "one exact group")
            val group = result.exactGroups.single()
            checkEquals(100L, group.sizeBytes, "group size")
            checkEquals(100L, group.reclaimableBytes, "reclaimable = size x (count - 1)")
            checkEquals(Hashing.sha256File(dupA).take(12), group.shortHash, "short hash")
            check(!result.cancelled, "not cancelled")
        } finally {
            f.cleanup()
        }
    }

    test("Step 3: keep-oldest selection with deterministic tie-break") {
        val older = DuplicateFinder.ScannedFile("/storage/Download/old.bin", 100, 1_000)
        val newer = DuplicateFinder.ScannedFile("/storage/Download/new.bin", 100, 2_000)
        val newest = DuplicateFinder.ScannedFile("/storage/Documents/newest.bin", 100, 3_000)
        val group = DuplicateFinder.ExactDuplicateGroup("a".repeat(64), 100, listOf(newest, newer, older))
        checkEquals(older.path, group.keep.path, "oldest file is KEEP")
        checkEquals(
            listOf(newest.path, newer.path).sorted(),
            group.candidates.map { it.path }.sorted(),
            "all non-oldest files are quarantine candidates"
        )
        val ops = DuplicateFinder.quarantineOperations(group)
        checkEquals(2, ops.size, "one QUARANTINE op per candidate")
        check(ops.all { it.type == OpType.QUARANTINE }, "plan ops are QUARANTINE only")
        check(ops.none { it.sourcePath == older.path }, "KEEP file is never planned")
        // Tie on modified time: shortest path wins, then lexicographic.
        val tieLong = DuplicateFinder.ScannedFile("/storage/Download/longer-name.bin", 100, 5_000)
        val tieShortB = DuplicateFinder.ScannedFile("/storage/Download/b.bin", 100, 5_000)
        val tieShortA = DuplicateFinder.ScannedFile("/storage/Download/a.bin", 100, 5_000)
        checkEquals(
            tieShortA.path,
            DuplicateFinder.selectKeep(listOf(tieLong, tieShortB, tieShortA)).path,
            "tie-break: shortest path, then lexicographic"
        )
    }

    test("Step 3: same size different hash is REVIEW_REQUIRED, never exact") {
        val f = Fixture()
        try {
            f.file("Download/one.bin", "a".repeat(100))
            f.file("Download/two.bin", "b".repeat(100))
            f.file("Documents/three.bin", "c".repeat(100))
            // Similar names, different sizes: no hash match possible.
            f.file("Download/video.mp4", "v".repeat(120))
            f.file("Documents/video (1).mp4", "w".repeat(130))
            val result = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            )
            checkEquals(0, result.exactGroups.size, "no exact groups without hash match")
            checkEquals(0L, result.totalReclaimableBytes, "nothing reclaimable from review groups")
            val reviewPaths = result.reviewRequiredGroups.flatMap { g -> g.files.map { it.path } }
            checkEquals(5, reviewPaths.size, "all similar files are REVIEW_REQUIRED: $reviewPaths")
            check(
                result.reviewRequiredGroups.all { it.label == "REVIEW_REQUIRED" },
                "review groups labelled REVIEW_REQUIRED"
            )
            check(
                result.reviewRequiredGroups.any { it.reason.contains("different SHA-256") },
                "same-size/different-hash reason present"
            )
            check(
                result.reviewRequiredGroups.any { it.reason.contains("similar file names") },
                "similar-name reason present"
            )
            checkEquals(
                0,
                DuplicateFinder.quarantineOperations(result.exactGroups).size,
                "review-required files produce no quarantine operations"
            )
        } finally {
            f.cleanup()
        }
    }

    test("Step 3: scan skips .grok_quarantine, Android/data and files under 1 MB") {
        val f = Fixture()
        try {
            val content = "z".repeat(100)
            val realA = f.file("Download/real-a.bin", content)
            val realB = f.file("Documents/real-b.bin", content)
            // Identical copies in skipped locations must not be grouped.
            f.file("Download/.grok_quarantine/tx-1/real-a.bin", content)
            f.file(".grok_quarantine/tx-2/real-b.bin", content)
            f.file("Download/Android/data/com.example/real-c.bin", content)
            // Under the size threshold.
            f.file("Download/small-a.bin", "s".repeat(50))
            f.file("Documents/small-b.bin", "s".repeat(50))
            val result = DuplicateFinder.scan(
                roots = listOf(f.root),
                minFileSizeBytes = 60
            )
            checkEquals(1, result.exactGroups.size, "only the real pair groups")
            checkEquals(
                listOf(realA.absolutePath, realB.absolutePath).sorted(),
                result.exactGroups.single().files.map { it.path }.sorted(),
                "quarantine and Android/data copies excluded"
            )
            checkEquals(2, result.skippedSmallCount, "both small files skipped")
            // Default threshold boundary: exactly 1,000,000 bytes is in, below is out.
            checkEquals(1_000_000L, DuplicateFinder.MIN_FILE_SIZE_BYTES, "1 MB = 1,000,000 bytes")
            val boundary = Fixture()
            try {
                java.io.RandomAccessFile(File(boundary.root, "below.bin"), "rw").use {
                    it.setLength(DuplicateFinder.MIN_FILE_SIZE_BYTES - 1)
                }
                java.io.RandomAccessFile(File(boundary.root, "exact.bin"), "rw").use {
                    it.setLength(DuplicateFinder.MIN_FILE_SIZE_BYTES)
                }
                java.io.RandomAccessFile(File(boundary.root, "above.bin"), "rw").use {
                    it.setLength(DuplicateFinder.MIN_FILE_SIZE_BYTES + 1)
                }
                val boundaryResult = DuplicateFinder.scan(roots = listOf(boundary.root))
                checkEquals(2, boundaryResult.eligibleCount, "exact-threshold and above are eligible")
                checkEquals(1, boundaryResult.skippedSmallCount, "below-threshold skipped")
                checkEquals(0, boundaryResult.hashedCount, "unique sizes not hashed")
            } finally {
                boundary.cleanup()
            }
        } finally {
            f.cleanup()
        }
    }

    test("Step 3: cancelled scan is marked partial; audit report has no file contents") {
        val f = Fixture()
        try {
            val secret = "SECRET-CONTENT-MARKER"
            val a = f.file("Download/a.bin", secret + "x".repeat(100))
            f.file("Documents/b.bin", secret + "x".repeat(100))
            val cancelled = DuplicateFinder.scan(
                roots = listOf(f.root),
                minFileSizeBytes = 10,
                isCancelled = { true }
            )
            check(cancelled.cancelled, "cancelled scan flagged")
            val report = DuplicateFinder.buildAuditReport(
                DuplicateFinder.scan(roots = listOf(f.root), minFileSizeBytes = 10),
                deviceDescription = "test device"
            )
            check(report.contains("EXACT GROUP 1"), "report lists exact group")
            check(report.contains(a.absolutePath), "report lists full paths")
            check(report.contains("KEEP (oldest)"), "report marks KEEP")
            check(report.contains("EXECUTE DISABLED IN STEP 3"), "report states execute disabled")
            check(!report.contains(secret), "report never contains file contents")
            val cancelledReport = DuplicateFinder.buildAuditReport(cancelled)
            check(cancelledReport.contains("PARTIAL"), "cancelled report warns partial")
        } finally {
            f.cleanup()
        }
    }

    println("----")
    println("$passed passed, $failed failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
