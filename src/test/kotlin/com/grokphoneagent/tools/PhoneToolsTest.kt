package com.grokphoneagent.tools

import com.grokphoneagent.launcher.AppCategorizer
import com.grokphoneagent.launcher.FolderOverrideStore
import com.grokphoneagent.launcher.CardOpacity
import com.grokphoneagent.launcher.LauncherAppInfo
import com.grokphoneagent.launcher.LauncherSettingsStore
import com.grokphoneagent.launcher.NewsCacheStore
import com.grokphoneagent.launcher.NewsFeedDef
import com.grokphoneagent.launcher.NewsFeeds
import com.grokphoneagent.launcher.NewsItem
import com.grokphoneagent.launcher.RssParser
import java.io.File
import java.nio.file.Files

/**
 * Phone Tools unit tests (v1 + Step 2 + Step 3 finder + Step 4 executor). Plain Kotlin runner (no JUnit/Android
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

/** Step 4 executor wired to a fixture root (history/audit inside it). */
private fun step4Executor(f: Fixture): DuplicateExecutor = DuplicateExecutor(
    quarantineManager = f.quarantineManager,
    planManager = PlanManager(f.quarantineManager),
    store = TransactionStore(File(f.root, "transactions.tsv")),
    audit = AuditLog(File(f.root, "audit.log"))
)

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
            // Step 6: folder + manifest kept, marked ROLLED_BACK, so
            // history rebuild after reinstall still counts it.
            check(manifest.exists(), "manifest kept after rollback (Step 6)")
            checkEquals(
                QuarantineManager.STATUS_ROLLED_BACK,
                f.quarantineManager.readManifestDocument(transaction.id)?.status,
                "manifest status ROLLED_BACK after rollback"
            )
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
            check(report.contains("KEEP (preferred copy)"), "report marks KEEP")
            check(report.contains("ALL GROUPS plan is plan-only"), "report states all-groups plan-only")
            check(!report.contains(secret), "report never contains file contents")
            val cancelledReport = DuplicateFinder.buildAuditReport(cancelled)
            check(cancelledReport.contains("PARTIAL"), "cancelled report warns partial")
        } finally {
            f.cleanup()
        }
    }


    // ---- Step 4: one-group EXECUTE ----

    test("Step 4 Group 7 shape: temp oldest, named PDF newer -> KEEP is the PDF") {
        val temp = DuplicateFinder.ScannedFile(
            "/storage/emulated/0/Download/.org.chromium.123456", 100, 1_000
        )
        val pdf = DuplicateFinder.ScannedFile(
            "/storage/emulated/0/Download/Signed-PS-document.pdf", 100, 2_000
        )
        val group = DuplicateFinder.ExactDuplicateGroup("b".repeat(64), 100, listOf(temp, pdf))
        checkEquals(pdf.path, group.keep.path, "named PDF is KEEP despite being newer")
        checkEquals(listOf(temp.path), group.candidates.map { it.path }, "temp file is the candidate")
        check(group.executable, "group with named KEEP is executable")
        check(DuplicateFinder.isTempOrHidden(temp.path), "chromium temp detected")
        check(!DuplicateFinder.isTempOrHidden(pdf.path), "named PDF is not temp/hidden")
    }

    test("Step 4 Group 1 shape: equal timestamps, named .apk vs temp -> KEEP .apk, executable") {
        val temp = DuplicateFinder.ScannedFile(
            "/storage/emulated/0/Download/.org.chromium.789012", 100, 5_000
        )
        val apk = DuplicateFinder.ScannedFile(
            "/storage/emulated/0/Download/app-release.apk", 100, 5_000
        )
        val group = DuplicateFinder.ExactDuplicateGroup("c".repeat(64), 100, listOf(temp, apk))
        checkEquals(apk.path, group.keep.path, "named .apk wins the timestamp tie")
        check(group.executable, "named-vs-temp tie resolved by preference is NOT blocked")
        checkEquals(null, group.blockedReason, "no blocked reason")
        // No-extension and dotfile copies are temp/hidden too.
        check(DuplicateFinder.isTempOrHidden("/storage/Download/123456789"), "no-extension temp")
        check(DuplicateFinder.isTempOrHidden("/storage/Download/.hidden.pdf"), "dotfile")
        check(DuplicateFinder.isTempOrHidden("/storage/Download/.hidden/file.pdf"), "hidden dir")
        check(!DuplicateFinder.isTempOrHidden("/storage/Download/video.mp4"), "named video")
    }

    test("Step 4: temp-only group is REVIEW_REQUIRED and execution blocked, moves nothing") {
        val f = Fixture()
        try {
            val content = "t".repeat(100)
            val a = f.file("Download/.org.chromium.111", content)
            val b = f.file("Documents/.org.chromium.222", content)
            val result = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            )
            val group = result.exactGroups.single()
            check(!group.executable, "temp-only group not executable")
            check(
                group.blockedReason?.contains("REVIEW_REQUIRED") == true,
                "blocked reason is REVIEW_REQUIRED: ${group.blockedReason}"
            )
            val executor = step4Executor(f)
            val plan = executor.createGroupPlan(group, "temp-only group")
            val report = executor.execute(plan, approved = true)
            checkEquals(DuplicateExecutor.ABORTED, report.status, "execute refused")
            check(a.exists() && b.exists(), "nothing moved")
            checkEquals(
                0,
                DuplicateFinder.quarantineOperations(result.exactGroups).size,
                "blocked group excluded from all-groups operations"
            )
        } finally {
            f.cleanup()
        }
    }

    test("Step 4: rehash mismatch aborts whole transaction, moves nothing") {
        val f = Fixture()
        try {
            val content = "d".repeat(100)
            val keep = f.file("Download/keep.bin", content)
            val candidate = f.file("Documents/copy.bin", content)
            val group = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            ).exactGroups.single()
            // Candidate changes after the scan (same size, new hash).
            candidate.writeText("e".repeat(100))
            val executor = step4Executor(f)
            val plan = executor.createGroupPlan(group, "group 1")
            val report = executor.execute(plan, approved = true)
            checkEquals(DuplicateExecutor.ABORTED, report.status, "aborted on rehash mismatch")
            check(report.message.contains("hash changed"), "abort reason shown: ${report.message}")
            check(keep.exists() && candidate.exists(), "KEEP and candidate untouched")
            checkEquals(content, keep.readText(), "KEEP content unchanged")
            val history = executor.history()
            checkEquals(1, history.size, "aborted transaction recorded in history")
            checkEquals(DuplicateExecutor.ABORTED, history.single().status, "history status ABORTED")
            val audit = File(f.root, "audit.log").readText()
            check(audit.contains("PLAN_CREATED"), "audit PLAN_CREATED")
            check(audit.contains("APPROVED"), "audit APPROVED")
            check(audit.contains("ABORT"), "audit ABORT")
            check(!audit.contains("MOVED"), "audit has no MOVED")
            // Missing KEEP also aborts.
            val f2 = Fixture()
            try {
                val k2 = f2.file("Download/keep.bin", content)
                f2.file("Documents/copy.bin", content)
                val g2 = DuplicateFinder.scan(
                    roots = listOf(File(f2.root, "Download"), File(f2.root, "Documents")),
                    minFileSizeBytes = 10
                ).exactGroups.single()
                check(k2.delete(), "delete KEEP to simulate disappearance")
                val ex2 = step4Executor(f2)
                val r2 = ex2.execute(ex2.createGroupPlan(g2, "group 1"), approved = true)
                checkEquals(DuplicateExecutor.ABORTED, r2.status, "missing KEEP aborts")
                check(r2.message.contains("KEEP file missing"), "reason: ${r2.message}")
                check(File(f2.root, "Documents/copy.bin").exists(), "candidate not moved")
            } finally {
                f2.cleanup()
            }
        } finally {
            f.cleanup()
        }
    }

    test("Step 4: approved one-group execute quarantines candidate, verifies, KEEP untouched") {
        val f = Fixture()
        try {
            val content = "q".repeat(100)
            val keep = f.file("Download/Signed-PS-document.pdf", content)
            keep.setLastModified(2_000)
            val temp = f.file("Download/.org.chromium.424242", content)
            temp.setLastModified(1_000)
            val group = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download")),
                minFileSizeBytes = 10
            ).exactGroups.single()
            checkEquals(keep.absolutePath, group.keep.path, "KEEP is named PDF")
            check(group.candidates.none { it.path == group.keep.path }, "KEEP never in candidates")
            val executor = step4Executor(f)
            val plan = executor.createGroupPlan(group, "group 7")
            check(
                plan.quarantineDestination.endsWith(".grok_quarantine/${plan.transactionId}"),
                "dialog destination is exact tx dir: ${plan.quarantineDestination}"
            )
            // No approval = no move.
            val refused = executor.execute(plan, approved = false)
            checkEquals(DuplicateExecutor.ABORTED, refused.status, "unapproved refused")
            check(temp.exists(), "unapproved moved nothing")
            val report = executor.execute(plan, approved = true)
            checkEquals(DuplicateExecutor.COMPLETED, report.status, "completed: ${report.message}")
            check(report.allChecksPassed, "all verify checks true: ${report.checks}")
            check(report.checks.all { it.passed }, "each check reported true")
            check(keep.exists() && keep.readText() == content, "KEEP present, unchanged")
            check(!temp.exists(), "candidate gone from original")
            val manifest = f.quarantineManager.readManifest(plan.transactionId)
            checkEquals(1, manifest.size, "one manifest entry")
            checkEquals(temp.absolutePath, manifest.single().originalPath, "manifest original path")
            checkEquals(100L, manifest.single().sizeBytes, "manifest size")
            checkEquals(group.sha256, manifest.single().groupSha256, "manifest group hash")
            check(File(manifest.single().quarantinePath).exists(), "candidate in quarantine")
            val audit = File(f.root, "audit.log").readText()
            for (event in listOf("PLAN_CREATED", "APPROVED", "REHASH_OK", "MOVED", "VERIFIED")) {
                check(audit.contains(event), "audit contains $event")
            }
            check(audit.contains(plan.transactionId), "audit carries transaction id")
            // History persists across executor instances (app restart).
            val history = step4Executor(f).history()
            checkEquals(1, history.size, "history persisted")
            checkEquals(DuplicateExecutor.COMPLETED, history.single().status, "history COMPLETED")
            checkEquals(group.sha256, history.single().groupSha256, "history group hash")
        } finally {
            f.cleanup()
        }
    }

    test("Step 4: rollback restores candidate, verifies hash, history updated") {
        val f = Fixture()
        try {
            val content = "r".repeat(100)
            val keep = f.file("Download/keep.bin", content)
            val candidate = f.file("Documents/copy.bin", content)
            val group = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            ).exactGroups.single()
            val executor = step4Executor(f)
            val plan = executor.createGroupPlan(group, "group 1")
            val report = executor.execute(plan, approved = true)
            checkEquals(DuplicateExecutor.COMPLETED, report.status, "executed")
            val movedCandidate = group.candidates.single().path
            check(!File(movedCandidate).exists(), "candidate quarantined")
            // Fresh executor (restart) rolls back from persisted history.
            val rollback = step4Executor(f).rollback(plan.transactionId)
            checkEquals(DuplicateExecutor.ROLLED_BACK, rollback.status, "rolled back: ${rollback.message}")
            check(rollback.checks.all { it.passed }, "restore hash checks true")
            check(File(movedCandidate).exists(), "candidate restored to original path")
            checkEquals(content, File(movedCandidate).readText(), "restored content identical")
            check(keep.exists() && candidate.exists(), "both copies present again")
            checkEquals(
                DuplicateExecutor.ROLLED_BACK,
                step4Executor(f).history().single().status,
                "history shows ROLLED_BACK"
            )
            check(File(f.root, "audit.log").readText().contains("ROLLED_BACK"), "audit ROLLED_BACK")
        } finally {
            f.cleanup()
        }
    }

    test("Step 4: rollback refuses overwrite when destination exists again") {
        val f = Fixture()
        try {
            val content = "o".repeat(100)
            f.file("Download/keep.bin", content)
            f.file("Documents/copy.bin", content)
            val group = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            ).exactGroups.single()
            val executor = step4Executor(f)
            val plan = executor.createGroupPlan(group, "group 1")
            checkEquals(
                DuplicateExecutor.COMPLETED,
                executor.execute(plan, approved = true).status,
                "executed"
            )
            val candidatePath = group.candidates.single().path
            // A new file appears at the original path.
            File(candidatePath).writeText("new file, do not overwrite")
            val rollback = executor.rollback(plan.transactionId)
            checkEquals(DuplicateExecutor.FAILED, rollback.status, "rollback refused")
            check(
                rollback.message.contains("already exists"),
                "refusal reason: ${rollback.message}"
            )
            checkEquals(
                "new file, do not overwrite",
                File(candidatePath).readText(),
                "existing destination never overwritten"
            )
            check(
                f.quarantineManager.readManifest(plan.transactionId).isNotEmpty(),
                "quarantine copy retained after refused rollback"
            )
        } finally {
            f.cleanup()
        }
    }

    test("Step 4: all-groups plan cannot execute") {
        val f = Fixture()
        try {
            val content = "a".repeat(100)
            val keep = f.file("Download/keep.bin", content)
            val candidate = f.file("Documents/copy.bin", content)
            val groups = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            ).exactGroups
            val executor = step4Executor(f)
            val plan = executor.createAllGroupsPlan(groups, "all groups")
            check(!plan.executable, "all-groups plan-only")
            check(
                plan.blockedReason?.contains("ALL GROUPS EXECUTE DISABLED") == true,
                "blocked reason: ${plan.blockedReason}"
            )
            val report = executor.execute(plan, approved = true)
            checkEquals(DuplicateExecutor.ABORTED, report.status, "all-groups execute refused")
            check(keep.exists() && candidate.exists(), "nothing moved")
        } finally {
            f.cleanup()
        }
    }


    // ---- Step 5: audit fixes ----

    test("Step 5: planId == transactionId == quarantine folder name") {
        val f = Fixture()
        try {
            val content = "u".repeat(100)
            f.file("Download/keep.bin", content)
            f.file("Documents/copy.bin", content)
            val group = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            ).exactGroups.single()
            val executor = step4Executor(f)
            val plan = executor.createGroupPlan(group, "group 1")
            checkEquals(plan.plan.id, plan.transactionId, "planId equals transactionId")
            check(
                plan.quarantineDestination.endsWith(".grok_quarantine/${plan.plan.id}"),
                "dialog destination folder is the plan id: ${plan.quarantineDestination}"
            )
            checkEquals(
                Hashing.sha256Hex(plan.plan.id + plan.plan.operations.toString()),
                plan.plan.approvalToken,
                "approval token derives from the unified id"
            )
            val report = executor.execute(plan, approved = true)
            checkEquals(DuplicateExecutor.COMPLETED, report.status, "executed")
            checkEquals(plan.plan.id, report.transactionId, "executed transaction id equals plan id")
            val manifest = f.quarantineManager.readManifest(plan.plan.id)
            checkEquals(1, manifest.size, "manifest under unified id")
            checkEquals(plan.plan.id, manifest.single().transactionId, "manifest transaction id")
            check(
                File(manifest.single().quarantinePath).parentFile?.name == plan.plan.id,
                "quarantine folder name equals plan id"
            )
            checkEquals(plan.plan.id, executor.history().single().id, "history id equals plan id")
            check(
                File(f.root, "audit.log").readText().contains(plan.plan.id),
                "audit id equals plan id"
            )
            // A mismatched transaction id is rejected, moving nothing.
            val f2 = Fixture()
            try {
                val src = f2.file("Download/a.bin", content)
                val pm = PlanManager(f2.quarantineManager)
                val p2 = pm.createPlan(
                    listOf(Operation(OpType.QUARANTINE, sourcePath = src.absolutePath))
                )
                val rejected = pm.executePlan(p2.id, p2.approvalToken, transactionId = "different-id")
                checkEquals(TransactionStatus.REJECTED, rejected.status, "mismatched id rejected")
                checkEquals(p2.id, rejected.id, "rejected transaction recorded under plan id")
                check(src.exists(), "mismatched id moved nothing")
                // Default executePlan uses planId as transactionId.
                val tx = pm.executePlan(p2.id, p2.approvalToken)
                checkEquals(p2.id, tx.id, "default transactionId is planId")
                checkEquals(p2.id, tx.planId, "transaction planId")
                check(
                    tx.results.single().outputPath?.contains(".grok_quarantine/${p2.id}/") == true,
                    "folder is plan id: ${tx.results.single().outputPath}"
                )
            } finally {
                f2.cleanup()
            }
        } finally {
            f.cleanup()
        }
    }

    test("Step 5: history summary header counts, quarantine totals, oldest date") {
        val f = Fixture()
        try {
            val executor = step4Executor(f)
            val empty = executor.historySummary()
            checkEquals(0, empty.completedCount, "empty completed")
            checkEquals(0, empty.rolledBackCount, "empty rolled back")
            checkEquals(0, empty.candidatesInQuarantine, "empty candidates")
            checkEquals(0L, empty.bytesInQuarantine, "empty bytes")
            checkEquals(null, empty.oldestTransactionEpochMs, "empty oldest is none")

            val content = "s".repeat(100)
            f.file("Download/keep1.bin", content)
            f.file("Documents/copy1.bin", content)
            val content2 = "w".repeat(60)
            f.file("Download/keep2.bin", content2)
            f.file("Documents/copy2.bin", content2)
            val groups = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            ).exactGroups
            checkEquals(2, groups.size, "two groups")
            val plans = groups.map { executor.createGroupPlan(it, "group") }
            plans.forEach {
                checkEquals(
                    DuplicateExecutor.COMPLETED,
                    executor.execute(it, approved = true).status,
                    "executed ${it.transactionId}"
                )
            }
            var summary = executor.historySummary()
            checkEquals(2, summary.completedCount, "two completed")
            checkEquals(0, summary.rolledBackCount, "none rolled back yet")
            checkEquals(2, summary.candidatesInQuarantine, "two candidates quarantined")
            checkEquals(160L, summary.bytesInQuarantine, "100 + 60 bytes in quarantine")
            check(summary.oldestTransactionEpochMs != null, "oldest date present")
            checkEquals(
                executor.history().minOf { it.timeEpochMs },
                summary.oldestTransactionEpochMs,
                "oldest is earliest record"
            )
            // Roll one back: summary drops it from quarantine totals.
            checkEquals(
                DuplicateExecutor.ROLLED_BACK,
                executor.rollback(plans.first().transactionId).status,
                "rolled back one"
            )
            summary = executor.historySummary()
            checkEquals(1, summary.completedCount, "one completed remains")
            checkEquals(1, summary.rolledBackCount, "one rolled back")
            checkEquals(1, summary.candidatesInQuarantine, "one candidate remains quarantined")
            check(
                summary.bytesInQuarantine == 100L || summary.bytesInQuarantine == 60L,
                "remaining bytes match remaining group: ${summary.bytesInQuarantine}"
            )
            // History list remains rollback-able per transaction.
            val remaining = executor.history().single { it.status == DuplicateExecutor.COMPLETED }
            check(executor.canRollback(remaining), "remaining transaction rollback-able")
        } finally {
            f.cleanup()
        }
    }

    test("Step 5: after EXECUTE summary requires re-scan, stale plan buttons disabled") {
        val f = Fixture()
        try {
            val content = "x".repeat(100)
            f.file("Download/keep.bin", content)
            f.file("Documents/copy.bin", content)
            val group = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            ).exactGroups.single()
            val executor = step4Executor(f)
            val report = executor.execute(
                executor.createGroupPlan(group, "group 1"), approved = true
            )
            checkEquals(DuplicateExecutor.COMPLETED, report.status, "executed")
            val state = executor.postExecuteState(report)
            check(!state.planButtonsEnabled, "stale plan buttons disabled")
            check(
                state.summaryText.contains("re-scan required"),
                "summary requires re-scan: ${state.summaryText}"
            )
            check(
                state.summaryText.contains("Groups remaining: unknown"),
                "groups remaining not guessed: ${state.summaryText}"
            )
        } finally {
            f.cleanup()
        }
    }

    test("Step 5: REVIEW_REQUIRED similar group has no EXECUTE path, moves nothing") {
        val f = Fixture()
        try {
            // Same size, different content: similar, NOT exact.
            val a = f.file("Download/report-a.bin", "a".repeat(100))
            val b = f.file("Documents/report-b.bin", "b".repeat(100))
            val result = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            )
            check(result.exactGroups.isEmpty(), "no exact groups")
            check(result.reviewRequiredGroups.isNotEmpty(), "review group present")
            check(
                result.reviewRequiredGroups.all { it.label == "REVIEW_REQUIRED" },
                "labelled REVIEW_REQUIRED"
            )
            checkEquals(
                0,
                DuplicateFinder.quarantineOperations(result.exactGroups).size,
                "no quarantine operations for REVIEW_REQUIRED"
            )
            check(a.exists() && b.exists(), "nothing moved or quarantined")
        } finally {
            f.cleanup()
        }
    }

    test("Step 5 KEEP: e-Aadhaar PDF in /Download preferred over JioSphere temp copy") {
        val pdf = DuplicateFinder.ScannedFile(
            "/storage/emulated/0/Download/e-Aadhaar.pdf", 200, 9_000
        )
        val jioTemp = DuplicateFinder.ScannedFile(
            "/storage/emulated/0/Documents/JioSphere/.org.chromium.555111", 200, 1_000
        )
        val jioBare = DuplicateFinder.ScannedFile(
            "/storage/emulated/0/Documents/JioSphere/987654321", 200, 500
        )
        val group = DuplicateFinder.ExactDuplicateGroup(
            "d".repeat(64), 200, listOf(jioBare, jioTemp, pdf)
        )
        checkEquals(pdf.path, group.keep.path, "e-Aadhaar PDF is KEEP, temp copies never KEEP")
        check(group.executable, "executable with named KEEP")
        check(
            group.candidates.map { it.path }.containsAll(listOf(jioTemp.path, jioBare.path)),
            "only temp copies are candidates"
        )
        check(DuplicateFinder.isTempOrHidden(jioTemp.path), "JioSphere chromium temp detected")
        check(DuplicateFinder.isTempOrHidden(jioBare.path), "JioSphere bare temp detected")
    }


    // ---- Step 6: persistence / recovery ----

    test("Step 6: manifest in quarantine folder survives index wipe, history rebuilt") {
        val f = Fixture()
        try {
            val content = "m".repeat(120)
            val keep = f.file("Download/keep.bin", content)
            f.file("Documents/copy.bin", content)
            val group = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            ).exactGroups.single()
            val executor = step4Executor(f)
            val plan = executor.createGroupPlan(group, "group 1")
            checkEquals(
                DuplicateExecutor.COMPLETED,
                executor.execute(plan, approved = true).status, "executed"
            )
            // Manifest format inside the folder itself.
            val manifestFile = File(
                File(File(f.root, ".grok_quarantine"), plan.transactionId), "manifest.json"
            )
            check(manifestFile.exists(), "manifest.json inside quarantine folder")
            val text = manifestFile.readText()
            for (field in listOf(
                "\"transactionId\"", "\"planId\"", "\"status\"", "\"createdAt\"",
                "\"groupHash\"", "\"keepPath\"", "\"keepHash\"", "\"candidates\"",
                "\"originalPath\"", "\"quarantinePath\"", "\"sizeBytes\"", "\"sha256\""
            )) {
                check(text.contains(field), "manifest contains $field")
            }
            val document = f.quarantineManager.readManifestDocument(plan.transactionId)!!
            checkEquals(plan.transactionId, document.planId, "planId == transactionId")
            checkEquals(DuplicateExecutor.COMPLETED, document.status, "manifest status COMPLETED")
            checkEquals(group.sha256, document.groupHash, "manifest groupHash")
            checkEquals(keep.absolutePath, document.keepPath, "manifest keepPath")
            checkEquals(group.sha256, document.keepHash, "manifest keepHash")
            check(document.createdAtEpochMs > 0, "manifest createdAt present")

            // Simulate uninstall: app-private index/audit wiped.
            File(f.root, "transactions.tsv").delete()
            File(f.root, "audit.log").delete()
            val rebuilt = step4Executor(f)
            val history = rebuilt.history()
            checkEquals(1, history.size, "history rebuilt from manifest after cache wipe")
            checkEquals(plan.transactionId, history.single().id, "rebuilt id")
            checkEquals(DuplicateExecutor.COMPLETED, history.single().status, "rebuilt status")
            val summary = rebuilt.historySummary()
            checkEquals(1, summary.completedCount, "summary completed after wipe")
            checkEquals(0, summary.orphanedCount, "no orphans")
            checkEquals(1, summary.candidatesInQuarantine, "candidate counted after wipe")
            checkEquals(120L, summary.bytesInQuarantine, "bytes counted after wipe, not 0")
            check(summary.oldestTransactionEpochMs != null, "oldest date after wipe")
            // Rollback still works from the rebuilt manifest alone.
            check(rebuilt.canRollback(history.single()), "rebuilt transaction rollback-able")
            checkEquals(
                DuplicateExecutor.ROLLED_BACK,
                rebuilt.rollback(plan.transactionId).status, "rollback after reinstall"
            )
            // And ROLLED_BACK itself survives another wipe.
            File(f.root, "transactions.tsv").delete()
            val afterRollback = step4Executor(f).historySummary()
            checkEquals(0, afterRollback.completedCount, "completed 0 after rollback+wipe")
            checkEquals(1, afterRollback.rolledBackCount, "rolled back counted after wipe")
            checkEquals(0, afterRollback.candidatesInQuarantine, "no candidates after rollback")
            checkEquals(0L, afterRollback.bytesInQuarantine, "no bytes after rollback")
        } finally {
            f.cleanup()
        }
    }

    test("Step 6: orphan folder without manifest counted, never deleted or auto-rolled back") {
        val f = Fixture()
        try {
            // Existing pre-Step-6 style folder: files, no manifest.
            val orphanDir = File(
                File(f.root, ".grok_quarantine"), "2752dc8b-cc4c-46ab-a4d1-000000000000"
            )
            orphanDir.mkdirs()
            File(orphanDir, "duplicate.bin").writeText("o".repeat(500))
            val executor = step4Executor(f)
            val summary = executor.historySummary()
            checkEquals(0, summary.completedCount, "orphan is not completed")
            checkEquals(1, summary.orphanedCount, "orphan counted, summary not all zero")
            checkEquals(1, summary.candidatesInQuarantine, "orphan file counted")
            checkEquals(500L, summary.bytesInQuarantine, "orphan bytes counted, not 0")
            check(summary.oldestTransactionEpochMs != null, "orphan oldest from modified time")
            check(executor.history().isEmpty(), "orphan not invented as a transaction")
            val orphans = executor.orphanedFolders()
            checkEquals(1, orphans.size, "one orphan listed")
            checkEquals(
                "2752dc8b-cc4c-46ab-a4d1-000000000000",
                orphans.single().transactionId, "orphan id listed"
            )
            checkEquals(1, orphans.single().files.size, "orphan files listed")
            // No auto-rollback, no guessed restore, nothing deleted.
            val report = executor.rollback(orphans.single().transactionId)
            checkEquals(DuplicateExecutor.FAILED, report.status, "orphan rollback refused")
            check(report.message.contains("ORPHANED"), "orphan refusal honest: ${report.message}")
            check(File(orphanDir, "duplicate.bin").exists(), "orphan file untouched")
            check(orphanDir.exists(), "orphan folder not deleted")
            // Summary scan itself is read-only.
            executor.historySummary(); executor.orphanedFolders()
            check(File(orphanDir, "duplicate.bin").exists(), "scan never deletes orphan")
        } finally {
            f.cleanup()
        }
    }

    test("Step 6: legacy manifest folder rebuilt as COMPLETED and rollback-able") {
        val f = Fixture()
        try {
            val content = "L".repeat(80)
            val original = File(f.root, "Documents/legacy-copy.bin")
            val txId = "11111111-2222-3333-4444-555555555555"
            val dir = File(File(f.root, ".grok_quarantine"), txId)
            dir.mkdirs()
            val quarantined = File(dir, "legacy-copy.bin")
            quarantined.writeText(content)
            val hash = Hashing.sha256File(quarantined)
            File(dir, "manifest.json").writeText(
                "{\n  \"transactionId\": \"$txId\",\n  \"entries\": [\n" +
                    "    {\"originalPath\": \"${original.absolutePath}\", " +
                    "\"quarantinePath\": \"${quarantined.absolutePath}\", " +
                    "\"sha256\": \"$hash\", \"sizeBytes\": 80, " +
                    "\"timestampEpochMs\": 1700000000000}\n  ]\n}\n"
            )
            val executor = step4Executor(f)
            val summary = executor.historySummary()
            checkEquals(1, summary.completedCount, "legacy manifest rebuilt COMPLETED")
            checkEquals(0, summary.orphanedCount, "legacy manifest is not orphan")
            checkEquals(80L, summary.bytesInQuarantine, "legacy bytes counted")
            checkEquals(1700000000000L, summary.oldestTransactionEpochMs, "legacy oldest")
            val record = executor.history().single()
            check(executor.canRollback(record), "legacy transaction rollback-able")
            checkEquals(
                DuplicateExecutor.ROLLED_BACK, executor.rollback(txId).status,
                "legacy rollback works"
            )
            check(original.exists(), "legacy file restored to original path")
            checkEquals(
                QuarantineManager.STATUS_ROLLED_BACK,
                f.quarantineManager.readManifestDocument(txId)?.status,
                "legacy manifest upgraded to ROLLED_BACK status"
            )
        } finally {
            f.cleanup()
        }
    }

    test("Step 6: mismatched planId/transactionId/folder rejected, moves nothing") {
        val f = Fixture()
        try {
            val folderId = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
            val dir = File(File(f.root, ".grok_quarantine"), folderId)
            dir.mkdirs()
            File(dir, "stuck.bin").writeText("z".repeat(64))
            File(dir, "manifest.json").writeText(
                "{\"transactionId\": \"different-tx\", \"planId\": \"different-plan\", " +
                    "\"status\": \"COMPLETED\", \"createdAt\": 1700000000000, " +
                    "\"candidates\": []}"
            )
            val executor = step4Executor(f)
            checkEquals(1, executor.historySummary().orphanedCount, "mismatch counted orphaned")
            check(executor.history().isEmpty(), "mismatched manifest not trusted as history")
            val report = executor.rollback(folderId)
            checkEquals(DuplicateExecutor.FAILED, report.status, "mismatch rollback refused")
            check(File(dir, "stuck.bin").exists(), "mismatch file untouched")
            // Quarantining into a mismatched folder also refuses first.
            val source = f.file("Download/new.bin", "n".repeat(64))
            val result = f.quarantineManager.quarantine(source, folderId)
            check(result.isFailure, "quarantine into mismatched folder rejected")
            check(source.exists(), "rejected quarantine moved nothing")
        } finally {
            f.cleanup()
        }
    }

    test("Step 6: REVIEW_REQUIRED no EXECUTE and permanent delete still disabled") {
        val f = Fixture()
        try {
            val a = f.file("Download/report-a.bin", "a".repeat(100))
            val b = f.file("Documents/report-b.bin", "b".repeat(100))
            val result = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            )
            check(result.reviewRequiredGroups.isNotEmpty(), "review group present")
            checkEquals(
                0, DuplicateFinder.quarantineOperations(result.exactGroups).size,
                "REVIEW_REQUIRED has no quarantine operations"
            )
            val delete = f.quarantineManager.deletePermanent(a)
            checkEquals(OpStatus.FAILED, delete.status, "permanent delete disabled")
            checkEquals(
                QuarantineManager.DELETE_PERMANENT_MESSAGE, delete.message,
                "permanent delete message"
            )
            check(a.exists() && b.exists(), "nothing moved or deleted")
        } finally {
            f.cleanup()
        }
    }


    // ---------------------------------------------------------------
    // Step 7 Launcher Mode: categorization, overrides, audit
    // ---------------------------------------------------------------

    test("Step 7: known packages land in their usage folders") {
        fun folder(pkg: String, label: String) =
            AppCategorizer.categorize(LauncherAppInfo(pkg, label))
        checkEquals(AppCategorizer.COMMUNICATION, folder("com.whatsapp", "WhatsApp"), "WhatsApp")
        checkEquals(AppCategorizer.BANKS, folder("com.sbi.lotusintouch", "YONO SBI"), "bank")
        checkEquals(AppCategorizer.UPI_CARDS, folder("net.one97.paytm", "Paytm"), "UPI/payments")
        checkEquals(AppCategorizer.UPI_CARDS, folder("com.phonepe.app", "PhonePe"), "PhonePe")
        checkEquals(AppCategorizer.TRADING, folder("com.zerodha.kite3", "Kite"), "Zerodha/Kite")
        checkEquals(AppCategorizer.ASTROLOGY, folder("com.astrotalk", "Astrotalk"), "Astrotalk")
        checkEquals(AppCategorizer.VIDEO, folder("com.google.android.youtube", "YouTube"), "YouTube")
        checkEquals(AppCategorizer.SOCIAL, folder("com.instagram.android", "Instagram"), "Instagram")
        checkEquals(AppCategorizer.AI, folder("com.openai.chatgpt", "ChatGPT"), "ChatGPT")
        checkEquals(AppCategorizer.UTILITIES, folder("com.grokphoneagent", "Saarthi Phone Agent"), "own app is tools, not AI")
    }

    test("Step 7: every sample app placed, missing 0, folder counts sum to total") {
        val samples = listOf(
            LauncherAppInfo("com.whatsapp", "WhatsApp"),
            LauncherAppInfo("com.zerodha.kite3", "Kite"),
            LauncherAppInfo("com.example.unknownapp", "Zqx Wobble"),
            LauncherAppInfo("com.android.settings", "Settings", isSystem = true),
            LauncherAppInfo("com.example.systemthing", "System Thing", isSystem = true),
            LauncherAppInfo("com.example.racer", "Racer", androidCategory = 0),
            LauncherAppInfo("com.example.tunes", "Tunes", androidCategory = 1),
            LauncherAppInfo("com.swiggy.android", "Swiggy"),
            LauncherAppInfo("org.telegram.messenger", "Telegram")
        )
        val grouped = AppCategorizer.categorizeAll(samples)
        checkEquals(samples.size, grouped.values.sumOf { it.size }, "counts sum = total")
        val audit = AppCategorizer.audit(samples)
        checkEquals(samples.size, audit.total, "audit total")
        checkEquals(samples.size, audit.placed, "audit placed")
        checkEquals(0, audit.missing, "audit missing must be 0")
        check(audit.line().contains("Missing 0"), "audit line shows Missing 0: ${audit.line()}")
        check(grouped.keys.all { it in AppCategorizer.FOLDERS }, "only named folders used")
        checkEquals(27, grouped.size, "all 27 groups keep stable positions")
    }

    test("Step 7: fallback only when no rule matches; system and category signals used") {
        checkEquals(
            AppCategorizer.OTHER,
            AppCategorizer.categorize(LauncherAppInfo("com.example.zqx", "Zqx Wobble")),
            "unknown non-system app falls back to Other"
        )
        checkEquals(
            AppCategorizer.SYSTEM,
            AppCategorizer.categorize(
                LauncherAppInfo("com.example.zqx", "Zqx Wobble", isSystem = true)
            ),
            "unknown system app goes to System Apps, not Other"
        )
        checkEquals(
            AppCategorizer.GAMES,
            AppCategorizer.categorize(
                LauncherAppInfo("com.example.zqx", "Zqx Wobble", androidCategory = 0)
            ),
            "Android GAME category used when no keyword matches"
        )
        checkEquals(
            AppCategorizer.CAB,
            AppCategorizer.categorize(
                LauncherAppInfo("com.example.zqx", "Zqx Wobble", androidCategory = 6)
            ),
            "Android MAPS category used when no keyword matches"
        )
    }

    test("Step 7: manual override wins over rules and survives cache wipe") {
        val f = Fixture()
        try {
            // Shared-storage stand-in: Download/grokphoneagent-app-folders.json
            val download = File(f.root, "Download").apply { mkdirs() }
            val store = FolderOverrideStore(File(download, FolderOverrideStore.FILE_NAME))
            check(store.move("com.whatsapp", AppCategorizer.SOCIAL), "override saved")
            // Simulate uninstall/reinstall + app-private cache wipe:
            // a brand-new store instance reads only the shared file.
            val reloaded = FolderOverrideStore(
                File(download, FolderOverrideStore.FILE_NAME)
            ).load()
            checkEquals(AppCategorizer.SOCIAL, reloaded["com.whatsapp"], "override reloaded")
            checkEquals(
                AppCategorizer.SOCIAL,
                AppCategorizer.categorize(
                    LauncherAppInfo("com.whatsapp", "WhatsApp"), reloaded
                ),
                "manual override wins over keyword rule"
            )
            // Invalid folder names in the file are ignored, not trusted.
            File(download, FolderOverrideStore.FILE_NAME).writeText(
                "{\"version\":1,\"overrides\":{\"com.whatsapp\":\"No Such Folder\"}}"
            )
            check(store.load().isEmpty(), "invalid override folder ignored")
            checkEquals(
                AppCategorizer.COMMUNICATION,
                AppCategorizer.categorize(
                    LauncherAppInfo("com.whatsapp", "WhatsApp"), store.load()
                ),
                "rule applies again after invalid override dropped"
            )
        } finally {
            f.cleanup()
        }
    }

    test("Step 7.2: 27 groups, three 3x3 group pages, exact order") {
        checkEquals(27, AppCategorizer.FOLDERS.size, "27 groups")
        checkEquals(27, AppCategorizer.FOLDERS.toSet().size, "group names unique")
        checkEquals(3, AppCategorizer.PAGE_GROUPS.size, "Daily/Life/Work pages")
        check(
            AppCategorizer.PAGE_GROUPS.all { it.size == 9 },
            "9 cards per group page"
        )
        checkEquals(
            listOf(
                "Communication", "Banks", "UPI & Cards",
                "Trading", "Astrology & Vedic", "Social Media",
                "Audio & Bhajan", "Video & OTT", "Shopping & Food"
            ),
            AppCategorizer.PAGE_GROUPS[0], "Page2 Daily order"
        )
        checkEquals(
            listOf(
                "Travel & Hotels", "Cab & Transport", "Health & Medicine",
                "News Apps", "Photos & Camera", "AI Apps",
                "Education & Reading", "Govt & ID", "Browsers & Utilities"
            ),
            AppCategorizer.PAGE_GROUPS[1], "Page3 Life order"
        )
        checkEquals(
            listOf(
                "Documents & PDF", "Notes & Office", "Work & Business",
                "Loans & Insurance", "Home & Services", "Recipes & Kitchen",
                "Games", "Development", "System & Other"
            ),
            AppCategorizer.PAGE_GROUPS[2], "Page4 Work order"
        )
        checkEquals(9, AppCategorizer.FOLDERS_PER_PAGE, "3x3 cards")
    }

    test("Step 7 regression: permanent delete disabled, REVIEW_REQUIRED no EXECUTE") {
        val f = Fixture()
        try {
            val a = f.file("Download/report-a.bin", "a".repeat(100))
            val b = f.file("Documents/report-b.bin", "b".repeat(100))
            val result = DuplicateFinder.scan(
                roots = listOf(File(f.root, "Download"), File(f.root, "Documents")),
                minFileSizeBytes = 10
            )
            check(result.reviewRequiredGroups.isNotEmpty(), "review group present")
            checkEquals(
                0, DuplicateFinder.quarantineOperations(result.exactGroups).size,
                "REVIEW_REQUIRED still has no quarantine operations"
            )
            val delete = f.quarantineManager.deletePermanent(a)
            checkEquals(OpStatus.FAILED, delete.status, "permanent delete still disabled")
            check(a.exists() && b.exists(), "nothing moved or deleted")
        } finally {
            f.cleanup()
        }
    }


    test("Step 7 name: label is Saarthi Phone Agent, package unchanged") {
        // Source assertion (works from repo root and from app/ module
        // dir under Gradle): display label changed, applicationId
        // did not, so the APK still installs over v0.6.0.
        fun readFirst(candidates: List<String>): String {
            for (candidate in candidates) {
                val file = File(candidate)
                if (file.isFile) return file.readText()
            }
            throw AssertionError("none of $candidates found from ${File(".").absolutePath}")
        }
        val manifest = readFirst(
            listOf(
                "app/src/main/AndroidManifest.xml",
                "src/main/AndroidManifest.xml",
                "../app/src/main/AndroidManifest.xml"
            )
        )
        check(
            manifest.contains("android:label=\"Saarthi Phone Agent\""),
            "manifest label is Saarthi Phone Agent"
        )
        check(
            manifest.contains(".app.LauncherActivity"),
            "LauncherActivity still declared"
        )
        // Step 7.2 WITHOUT launcher: no HOME category anywhere,
        // no set-as-Home flow; widget provider declared instead.
        check(
            !manifest.contains("android.intent.category.HOME"),
            "manifest has NO HOME category: vivo launcher stays default"
        )
        check(
            manifest.contains(".app.GroupsWidgetProvider") &&
                manifest.contains("android.appwidget.action.APPWIDGET_UPDATE") &&
                manifest.contains("@xml/appwidget_saarthi_groups"),
            "Saarthi Groups widget provider declared"
        )
        check(
            manifest.contains("android:label=\"Saarthi Groups\""),
            "groups entry label is Saarthi Groups"
        )
        val buildGradle = readFirst(
            listOf("app/build.gradle.kts", "build.gradle.kts", "../app/build.gradle.kts")
        )
        check(
            buildGradle.contains("applicationId = \"com.grokphoneagent\""),
            "applicationId unchanged: installs over v0.6.0"
        )
        checkEquals(
            AppCategorizer.UTILITIES,
            AppCategorizer.categorize(
                LauncherAppInfo("com.grokphoneagent", "Saarthi Phone Agent")
            ),
            "own app package unchanged, still Utilities & Phone Tools"
        )
        checkEquals(
            "grokphoneagent-app-folders.json", FolderOverrideStore.FILE_NAME,
            "override filename unchanged"
        )
    }


    // ---------------------------------------------------------------
    // Step 7.1 Categorizer fix + solid folder cards
    // ---------------------------------------------------------------

    test("Step 7.1: 60+ Indian apps categorize correctly") {
        // package, label, expected folder
        val samples = listOf(
            Triple("com.whatsapp", "WhatsApp", AppCategorizer.COMMUNICATION),
            Triple("org.telegram.messenger", "Telegram", AppCategorizer.COMMUNICATION),
            Triple("com.google.android.gm", "Gmail", AppCategorizer.COMMUNICATION),
            Triple("com.truecaller", "Truecaller", AppCategorizer.COMMUNICATION),
            Triple("us.zoom.videomeetings", "Zoom", AppCategorizer.COMMUNICATION),
            Triple("com.hdfcbank.mobilebanking", "HDFC Bank", AppCategorizer.BANKS),
            Triple("com.sbi.lotusintouch", "YONO SBI", AppCategorizer.BANKS),
            Triple("net.one97.paytm", "Paytm", AppCategorizer.UPI_CARDS),
            Triple("com.phonepe.app", "PhonePe", AppCategorizer.UPI_CARDS),
            Triple("com.google.android.apps.nbu.paisa.user", "Google Pay", AppCategorizer.UPI_CARDS),
            Triple("com.dreamplug.androidapp", "CRED", AppCategorizer.UPI_CARDS),
            Triple("com.zerodha.kite3", "Kite by Zerodha", AppCategorizer.TRADING),
            Triple("com.nextbillion.groww", "Groww", AppCategorizer.TRADING),
            Triple("in.upstox.app", "Upstox", AppCategorizer.TRADING),
            Triple("com.msf.angelmobile", "Angel One", AppCategorizer.TRADING),
            Triple("com.dhan.live", "Dhan", AppCategorizer.TRADING),
            Triple("com.astrotalk", "Astrotalk", AppCategorizer.ASTROLOGY),
            Triple("com.example.kundli", "Janam Kundli", AppCategorizer.ASTROLOGY),
            Triple("com.example.panchang", "Daily Panchang", AppCategorizer.ASTROLOGY),
            Triple("com.example.horoscope", "Daily Horoscope Rashifal", AppCategorizer.ASTROLOGY),
            Triple("com.example.vastu", "Vastu Shastra", AppCategorizer.ASTROLOGY),
            Triple("com.example.mantra", "Mantra Sadhana", AppCategorizer.ASTROLOGY),
            Triple("com.instagram.android", "Instagram", AppCategorizer.SOCIAL),
            Triple("com.facebook.katana", "Facebook", AppCategorizer.SOCIAL),
            Triple("com.linkedin.android", "LinkedIn", AppCategorizer.SOCIAL),
            Triple("in.mohalla.sharechat", "ShareChat", AppCategorizer.SOCIAL),
            Triple("com.spotify.music", "Spotify", AppCategorizer.AUDIO),
            Triple("com.gaana", "Gaana", AppCategorizer.AUDIO),
            Triple("com.jio.media.jiobeats", "JioSaavn", AppCategorizer.AUDIO),
            Triple("com.example.bhajan", "Bhajan Songs", AppCategorizer.AUDIO),
            Triple("com.google.android.apps.youtube.music", "YouTube Music", AppCategorizer.AUDIO),
            Triple("com.google.android.youtube", "YouTube", AppCategorizer.VIDEO),
            Triple("in.startv.hotstar", "Disney+ Hotstar", AppCategorizer.VIDEO),
            Triple("com.netflix.mediaclient", "Netflix", AppCategorizer.VIDEO),
            Triple("com.zee5", "ZEE5", AppCategorizer.VIDEO),
            Triple("com.sonyliv", "Sony LIV", AppCategorizer.VIDEO),
            Triple("com.openai.chatgpt", "ChatGPT", AppCategorizer.AI),
            Triple("com.google.android.apps.bard", "Gemini", AppCategorizer.AI),
            Triple("ai.perplexity.app.android", "Perplexity", AppCategorizer.AI),
            Triple("com.amazon.mshop.android.shopping", "Amazon", AppCategorizer.SHOPPING),
            Triple("com.flipkart.android", "Flipkart", AppCategorizer.SHOPPING),
            Triple("com.meesho.supply", "Meesho", AppCategorizer.SHOPPING),
            Triple("in.swiggy.android", "Swiggy", AppCategorizer.SHOPPING),
            Triple("com.grofers.customerapp", "Blinkit", AppCategorizer.SHOPPING),
            Triple("com.paytmmall", "Paytm Mall", AppCategorizer.SHOPPING),
            Triple("cris.org.in.prs.ima", "IRCTC Rail Connect", AppCategorizer.CAB),
            Triple("com.makemytrip", "MakeMyTrip", AppCategorizer.TRAVEL),
            Triple("com.ubercab", "Uber", AppCategorizer.CAB),
            Triple("com.olacabs.customer", "Ola", AppCategorizer.CAB),
            Triple("com.example.incredibleindia", "Incredible India", AppCategorizer.TRAVEL),
            Triple("com.google.android.apps.maps", "Maps", AppCategorizer.CAB),
            Triple("com.google.android.apps.photos", "Google Photos", AppCategorizer.PHOTOS),
            Triple("com.canva.editor", "Canva", AppCategorizer.PHOTOS),
            Triple("com.google.android.apps.docs", "Google Drive", AppCategorizer.DOCUMENTS),
            Triple("com.digilocker.android", "DigiLocker", AppCategorizer.GOVT),
            Triple("in.gov.umang.negd.g2c", "UMANG", AppCategorizer.GOVT),
            Triple("com.adobe.reader", "Adobe Acrobat PDF Reader", AppCategorizer.DOCUMENTS),
            Triple("com.example.news", "Telugu News Samachar", AppCategorizer.NEWS),
            Triple("com.tv9", "TV9 Telugu News", AppCategorizer.NEWS),
            Triple("com.apollo.patientapp", "Apollo 24|7", AppCategorizer.HEALTH),
            Triple("com.pharmeasy", "PharmEasy", AppCategorizer.HEALTH),
            Triple("com.peat.gartenbank", "Plantix", AppCategorizer.HEALTH),
            Triple("com.example.yoga", "Yoga Meditation", AppCategorizer.HEALTH),
            Triple("com.udemy.android", "Udemy Courses", AppCategorizer.EDUCATION),
            Triple("com.duolingo", "Duolingo Learn", AppCategorizer.EDUCATION),
            Triple("com.android.chrome", "Chrome", AppCategorizer.UTILITIES),
            Triple("com.brave.browser", "Brave Browser", AppCategorizer.UTILITIES),
            Triple("org.mozilla.firefox", "Firefox", AppCategorizer.UTILITIES),
            Triple("com.opera.browser", "Opera Browser", AppCategorizer.UTILITIES),
            Triple("com.github.android", "GitHub", AppCategorizer.DEVELOPMENT),
            Triple("com.termux", "Termux Terminal", AppCategorizer.DEVELOPMENT),
            Triple("com.ludo.king", "Ludo King Game", AppCategorizer.GAMES),
            Triple("com.dream11", "Dream11 Fantasy", AppCategorizer.GAMES)
        )
        check(samples.size >= 60, "60+ samples, was ${samples.size}")
        for ((pkg, label, expected) in samples) {
            checkEquals(
                expected,
                AppCategorizer.categorize(LauncherAppInfo(pkg, label)),
                "$label [$pkg]"
            )
        }
        // Browsers are never Social, even if category says SOCIAL.
        for ((pkg, label) in listOf(
            "com.android.chrome" to "Chrome",
            "com.brave.browser" to "Brave",
            "org.mozilla.firefox" to "Firefox",
            "com.opera.browser" to "Opera"
        )) {
            checkEquals(
                AppCategorizer.UTILITIES,
                AppCategorizer.categorize(
                    LauncherAppInfo(pkg, label, androidCategory = 4)
                ),
                "browser $label not Social"
            )
        }
        val infos = samples.map { LauncherAppInfo(it.first, it.second) }
        val audit = AppCategorizer.audit(infos)
        checkEquals(0, audit.missing, "missing 0 on 60+ samples")
        checkEquals(
            infos.size,
            AppCategorizer.categorizeAll(infos).values.sumOf { it.size },
            "counts sum = total"
        )
    }

    test("Step 7.1: rule order, category fallback, display names, audit text") {
        // Manual override wins over exact package + keywords, and a
        // display-name override (short card label) still resolves.
        checkEquals(
            AppCategorizer.SOCIAL,
            AppCategorizer.categorize(
                LauncherAppInfo("com.whatsapp", "WhatsApp"),
                mapOf("com.whatsapp" to "Social Media")
            ),
            "override wins"
        )
        checkEquals(
            AppCategorizer.UPI_CARDS,
            AppCategorizer.categorize(
                LauncherAppInfo("com.example.zqx", "Zqx"),
                mapOf("com.example.zqx" to "Finance & UPI")
            ),
            "legacy override name maps to new group"
        )
        // Specific before generic.
        checkEquals(
            AppCategorizer.SHOPPING,
            AppCategorizer.categorize(
                LauncherAppInfo("com.example.paytmmall2", "Paytm Mall")
            ),
            "Paytm Mall Shopping before Paytm Finance"
        )
        checkEquals(
            AppCategorizer.AUDIO,
            AppCategorizer.categorize(
                LauncherAppInfo("com.example.ytm", "YouTube Music")
            ),
            "YouTube Music Audio before YouTube Video"
        )
        // Label keyword beats Android category; undefined category
        // falls back to keywords before Other.
        checkEquals(
            AppCategorizer.ASTROLOGY,
            AppCategorizer.categorize(
                LauncherAppInfo(
                    "com.example.zqx", "Kundli Jyotish",
                    androidCategory = 4
                )
            ),
            "label keyword before SOCIAL category"
        )
        checkEquals(
            AppCategorizer.CAB,
            AppCategorizer.categorize(
                LauncherAppInfo(
                    "com.example.zqx", "Train Booking",
                    androidCategory = -1
                )
            ),
            "CATEGORY_UNDEFINED keyword fallback"
        )
        // Every category constant mapped when no keyword matches.
        val byCategory = mapOf(
            0 to AppCategorizer.GAMES, 1 to AppCategorizer.AUDIO,
            2 to AppCategorizer.VIDEO, 3 to AppCategorizer.PHOTOS,
            4 to AppCategorizer.SOCIAL, 5 to AppCategorizer.NEWS,
            6 to AppCategorizer.CAB, 8 to AppCategorizer.UTILITIES
        )
        for ((category, expected) in byCategory) {
            checkEquals(
                expected,
                AppCategorizer.categorize(
                    LauncherAppInfo(
                        "com.example.zqx", "Zqx Wobble",
                        androidCategory = category
                    )
                ),
                "android category $category"
            )
        }
        // PRODUCTIVITY alone never means Documents (Step 7.2:
        // broad category fallback caused Documents = 152).
        checkEquals(
            AppCategorizer.OTHER,
            AppCategorizer.categorize(
                LauncherAppInfo(
                    "com.example.zqx", "Zqx Wobble",
                    androidCategory = 7
                )
            ),
            "PRODUCTIVITY category alone is not Documents"
        )
        // Short display names, canonical identity unchanged.
        checkEquals(
            "Astrology & Vedic",
            AppCategorizer.displayName(AppCategorizer.ASTROLOGY),
            "short display name"
        )
        checkEquals(
            AppCategorizer.ASTROLOGY,
            AppCategorizer.canonicalFolder("Astrology & Vedic"),
            "display -> canonical"
        )
        checkEquals(
            AppCategorizer.OTHER,
            AppCategorizer.canonicalFolder("Other Apps - Check & Move"),
            "canonical passthrough"
        )
        // Audit export: every folder, counts, label + package,
        // Other complete.
        val text = AppCategorizer.auditText(
            listOf(
                LauncherAppInfo("com.whatsapp", "WhatsApp"),
                LauncherAppInfo("com.example.zqx", "Zqx Wobble")
            )
        )
        check(text.contains("Missing 0"), "audit text missing 0")
        check(
            text.contains("Communication — 1 apps"),
            "audit folder header with count"
        )
        check(
            text.contains("WhatsApp  [com.whatsapp]"),
            "audit label + package"
        )
        check(
            text.contains("Other Apps") && text.contains("Zqx Wobble"),
            "audit Other complete"
        )
        check(
            text.contains("Documents & PDF: 0") &&
                text.contains("Other (inside System & Other): 1"),
            "audit shows Documents and Other counts"
        )
        checkEquals(
            28, text.lines().count { it.contains(" — ") && it.endsWith(" apps") },
            "audit lists all 27 groups plus complete Other list"
        )
    }

    test("Step 7.1: card opacity setting defaults Solid, survives reinstall") {
        val f = Fixture()
        try {
            val download = File(f.root, "Download").apply { mkdirs() }
            val file = File(download, LauncherSettingsStore.FILE_NAME)
            checkEquals(
                CardOpacity.SOLID,
                LauncherSettingsStore(file).loadOpacity(),
                "default Solid"
            )
            check(
                LauncherSettingsStore(file).saveOpacity(CardOpacity.MEDIUM),
                "opacity saved to shared storage"
            )
            // New instance = reinstall / cache wipe: shared file only.
            checkEquals(
                CardOpacity.MEDIUM,
                LauncherSettingsStore(file).loadOpacity(),
                "opacity survives reinstall"
            )
            checkEquals(
                CardOpacity.TRANSPARENT, CardOpacity.MEDIUM.next(),
                "cycle Medium -> Transparent"
            )
            checkEquals(
                CardOpacity.SOLID, CardOpacity.TRANSPARENT.next(),
                "cycle Transparent -> Solid"
            )
            checkEquals(235, CardOpacity.SOLID.alpha, "solid = 92% opacity")
        } finally {
            f.cleanup()
        }
    }


    test("Step 7.1 news: RSS parser, cache, chips, time-ago, failed feed") {
        val feed = NewsFeedDef("Sakshi", NewsFeeds.TELUGU, "https://example.invalid/rss")
        val xml = """
            <?xml version="1.0"?><rss><channel>
            <item><title><![CDATA[క్రికెట్ వార్త &amp; స్కోరు]]></title>
            <link>https://example.com/a1</link>
            <pubDate>Sun, 27 Dec 2026 03:40:01 +0000</pubDate>
            <media:content url="https://example.com/img1.jpg" medium="image"/>
            <description>&lt;p&gt;summary&lt;/p&gt;</description></item>
            <item><title>Second &lt;Headline&gt;</title>
            <link>https://example.com/a2</link>
            <pubDate>Sun, 27 Dec 2026 01:40:01 +0000</pubDate>
            <enclosure url="https://example.com/img2.png" type="image/png"/></item>
            <item><title>No link item</title></item>
            </channel></rss>
        """.trimIndent()
        val items = RssParser.parse(xml, feed)
        checkEquals(2, items.size, "parsed items, linkless skipped")
        check(items[0].title.contains("క్రికెట్"), "Telugu title kept: ${items[0].title}")
        check(items[0].title.contains("&"), "entity decoded")
        checkEquals("https://example.com/img1.jpg", items[0].imageUrl, "media image")
        checkEquals("https://example.com/img2.png", items[1].imageUrl, "enclosure image")
        check(items[0].publishedMillis > items[1].publishedMillis, "dates parsed")
        checkEquals("Sakshi", items[0].source, "source from feed")
        // Failed / malformed feed: empty, never crash.
        check(RssParser.parse("", feed).isEmpty(), "empty feed hidden")
        check(RssParser.parse("<html>not rss</html>", feed).isEmpty(), "html hidden")
        check(RssParser.parse("<rss><item><title>x", feed).isEmpty(), "truncated hidden")
        // Chips + filtering; every chip has a verified feed.
        val mixed = items + NewsItem(
            "Match report", "https://example.com/s1", "Hindu Sport",
            NewsFeeds.SPORTS, items[0].publishedMillis
        )
        checkEquals(3, NewsFeeds.filterByChip(mixed, NewsFeeds.ALL).size, "All chip")
        checkEquals(2, NewsFeeds.filterByChip(mixed, NewsFeeds.TELUGU).size, "Telugu chip")
        checkEquals(1, NewsFeeds.filterByChip(mixed, NewsFeeds.SPORTS).size, "Sports chip")
        checkEquals(
            NewsFeeds.CHIPS, NewsFeeds.availableChips(),
            "all chips have feeds"
        )
        check(
            NewsFeeds.FEEDS.all { it.url.startsWith("https://") },
            "public https RSS only"
        )
        // Time ago.
        val now = 1_800_000_000_000L
        checkEquals("just now", NewsFeeds.timeAgo(now - 10_000, now), "just now")
        checkEquals("14h ago", NewsFeeds.timeAgo(now - 14 * 3_600_000L, now), "14h")
        checkEquals("2d ago", NewsFeeds.timeAgo(now - 50 * 3_600_000L, now), "2d")
        checkEquals("", NewsFeeds.timeAgo(0L, now), "unknown date blank")
        // Cache round-trip in shared storage (offline + reinstall).
        val f = Fixture()
        try {
            val download = File(f.root, "Download").apply { mkdirs() }
            val store = NewsCacheStore(File(download, NewsCacheStore.FILE_NAME))
            check(store.load().items.isEmpty(), "cache starts empty")
            check(store.isStale(now), "empty cache stale")
            check(store.save(mixed, now), "cache saved")
            val reloaded = NewsCacheStore(
                File(download, NewsCacheStore.FILE_NAME)
            ).load()
            checkEquals(now, reloaded.updatedMillis, "cache updated time")
            checkEquals(mixed.size, reloaded.items.size, "cache items")
            checkEquals(mixed[0].title, reloaded.items[0].title, "cache Telugu title")
            checkEquals(mixed[0].imageUrl, reloaded.items[0].imageUrl, "cache image metadata")
            check(!store.isStale(now + 60_000L), "fresh cache not stale")
            check(store.isStale(now + 31 * 60_000L), "old cache stale")
        } finally {
            f.cleanup()
        }
    }


    test("Step 7.2: every named regroup example, narrow Documents, counts") {
        val samples = listOf(
            Triple("com.example.stoxkart", "Stoxkart", AppCategorizer.TRADING),
            Triple("com.example.tradebazaar", "Trade Bazaar", AppCategorizer.TRADING),
            Triple("com.example.tradetron", "Tradetron", AppCategorizer.TRADING),
            Triple("com.example.tribe", "Tribe", AppCategorizer.TRADING),
            Triple("com.example.univest", "Univest", AppCategorizer.TRADING),
            Triple("com.example.wintwealth", "Wint Wealth", AppCategorizer.TRADING),
            Triple("com.example.zavo", "Zavo", AppCategorizer.LOANS),
            Triple("com.example.genspark", "Genspark", AppCategorizer.AI),
            Triple("com.example.gamma", "Gamma", AppCategorizer.AI),
            Triple("com.example.kimi", "Kimi", AppCategorizer.AI),
            Triple("com.example.manus", "Manus", AppCategorizer.AI),
            Triple("com.example.miviai", "Mivi AI", AppCategorizer.AI),
            Triple("com.example.qwen", "Qwen", AppCategorizer.AI),
            Triple("com.example.roar", "Roar", AppCategorizer.AI),
            Triple("com.example.maadhaar", "mAadhaar", AppCategorizer.GOVT),
            Triple("com.example.mygov", "MyGov", AppCategorizer.GOVT),
            Triple("com.example.mypan", "MyPAN", AppCategorizer.GOVT),
            Triple("com.example.umang", "UMANG", AppCategorizer.GOVT),
            Triple("com.example.digilocker", "DigiLocker", AppCategorizer.GOVT),
            Triple("com.example.ecourts", "eCourts", AppCategorizer.GOVT),
            Triple("com.example.nextgenparivahan", "NextGen Parivahan", AppCategorizer.GOVT),
            Triple("com.example.voterhelpline", "Voter Helpline", AppCategorizer.GOVT),
            Triple("com.example.meeseva", "MeeSeva", AppCategorizer.GOVT),
            Triple("com.example.tgspdcl", "TGSPDCL", AppCategorizer.GOVT),
            Triple("com.example.skyscanner", "Skyscanner", AppCategorizer.TRAVEL_HOTELS),
            Triple("com.example.longdrivecars", "Long Drive Cars", AppCategorizer.TRAVEL_HOTELS),
            Triple("com.example.spicejet", "SpiceJet", AppCategorizer.TRAVEL_HOTELS),
            Triple("com.example.trivago", "Trivago", AppCategorizer.TRAVEL_HOTELS),
            Triple("com.example.easemytrip", "EaseMyTrip", AppCategorizer.TRAVEL_HOTELS),
            Triple("com.example.bharatyatra", "BharatYatra", AppCategorizer.TRAVEL_HOTELS),
            Triple("com.example.bookmyshow", "BookMyShow", AppCategorizer.TRAVEL_HOTELS),
            Triple("com.example.justickets", "Justickets", AppCategorizer.TRAVEL_HOTELS),
            Triple("com.example.pvrinox", "PVR INOX", AppCategorizer.TRAVEL_HOTELS),
            Triple("com.example.ticketnew", "TicketNew", AppCategorizer.TRAVEL_HOTELS),
            Triple("com.example.packinglist", "Packing List", AppCategorizer.TRAVEL_HOTELS),
            Triple("com.example.patanjali", "Patanjali", AppCategorizer.HEALTH),
            Triple("com.example.fitelo", "Fitelo", AppCategorizer.HEALTH),
            Triple("com.example.heartrate", "Heart Rate", AppCategorizer.HEALTH),
            Triple("com.example.homeo", "Homeo", AppCategorizer.HEALTH),
            Triple("com.example.hqr", "HQR", AppCategorizer.HEALTH),
            Triple("com.example.indianjadibooti", "Indian Jadibooti", AppCategorizer.HEALTH),
            Triple("com.example.janaushadhi", "Jan Aushadhi", AppCategorizer.HEALTH),
            Triple("com.example.medlife", "Medlife", AppCategorizer.HEALTH),
            Triple("com.example.mycure", "MY CURE", AppCategorizer.HEALTH),
            Triple("com.example.noisefit", "NoiseFit", AppCategorizer.HEALTH),
            Triple("com.example.oklifecare", "Ok Life Care", AppCategorizer.HEALTH),
            Triple("com.example.peaklife", "PeakLife", AppCategorizer.HEALTH),
            Triple("com.example.pratilipi", "Pratilipi", AppCategorizer.EDUCATION),
            Triple("com.example.todoist", "Todoist", AppCategorizer.NOTES),
            Triple("com.example.notion", "Notion", AppCategorizer.NOTES),
            Triple("com.example.obsidian", "Obsidian", AppCategorizer.NOTES),
            Triple("com.example.keepnotes", "Keep Notes", AppCategorizer.NOTES),
            Triple("com.example.notebook", "Notebook", AppCategorizer.NOTES),
            Triple("com.example.notes", "Notes", AppCategorizer.NOTES),
            Triple("com.example.fedex", "FedEx", AppCategorizer.WORK),
            Triple("com.example.delhivery", "Delhivery", AppCategorizer.WORK),
            Triple("com.example.tclhome", "TCL Home", AppCategorizer.HOME_SERVICES),
            Triple("com.example.miracast", "Miracast", AppCategorizer.HOME_SERVICES),
            Triple("com.example.ather", "Ather", AppCategorizer.CAB),
            Triple("com.example.bharattaxi", "Bharat Taxi", AppCategorizer.CAB),
            Triple("com.example.cardekho", "CarDekho", AppCategorizer.CAB),
            Triple("com.example.bikedekho", "BikeDekho", AppCategorizer.CAB),
            Triple("com.example.driveu", "DriveU", AppCategorizer.CAB),
            Triple("com.example.gomechanic", "Gomechanic", AppCategorizer.CAB),
            Triple("com.example.park", "Park+", AppCategorizer.CAB),
            Triple("com.example.railone", "RailOne", AppCategorizer.CAB),
            Triple("com.example.railmadad", "Rail Madad", AppCategorizer.CAB),
            Triple("com.example.tsavaari", "TSavaari", AppCategorizer.CAB),
            Triple("com.example.toracabs", "Tora Cabs", AppCategorizer.CAB),
            Triple("com.example.revv", "Revv", AppCategorizer.CAB),
            Triple("com.example.savaari", "Savaari", AppCategorizer.CAB),
            Triple("com.example.discovery", "discovery+", AppCategorizer.VIDEO),
            Triple("com.example.dramabox", "DramaBox", AppCategorizer.VIDEO),
            Triple("com.example.flixfox", "FlixFox", AppCategorizer.VIDEO),
            Triple("com.example.jojo", "JOJO", AppCategorizer.VIDEO),
            Triple("com.example.lionsgateplay", "Lionsgate Play", AppCategorizer.VIDEO),
            Triple("com.example.livmobile", "LivMobile", AppCategorizer.VIDEO),
            Triple("com.example.ottplay", "OTTplay", AppCategorizer.VIDEO),
            Triple("com.example.quicktv", "QuickTV", AppCategorizer.VIDEO),
            Triple("com.example.vanced", "Vanced", AppCategorizer.VIDEO),
            Triple("com.example.vega", "Vega", AppCategorizer.VIDEO),
            Triple("com.example.zee5", "Zee5", AppCategorizer.VIDEO),
            Triple("com.example.hebbarskitchen", "Hebbars Kitchen", AppCategorizer.RECIPES),
            Triple("com.example.hindirecipes", "Hindi Recipes", AppCategorizer.RECIPES),
            Triple("com.example.kannammacooks", "Kannamma Cooks", AppCategorizer.RECIPES),
            Triple("com.example.rajshrifood", "Rajshri Food", AppCategorizer.RECIPES),
            Triple("com.example.skrecipes", "sk_recipes", AppCategorizer.RECIPES),
            Triple("com.example.tadka", "Tadka", AppCategorizer.RECIPES),
            Triple("com.example.yumrecipes", "Yum Recipes", AppCategorizer.RECIPES),
            Triple("com.example.wonderchef", "Wonderchef", AppCategorizer.RECIPES),
            Triple("com.example.ttdevasthanams", "TTDEVASTHANAMS", AppCategorizer.ASTROLOGY),
            Triple("com.example.rajved", "Rajved", AppCategorizer.ASTROLOGY),
            Triple("com.example.shanticlub", "Shanti Club", AppCategorizer.ASTROLOGY),
            Triple("com.example.twilight", "Twilight", AppCategorizer.BROWSERS_UTILITIES),
            Triple("com.example.turboscan", "TurboScan", AppCategorizer.DOCUMENTS),
            Triple("com.example.rar", "RAR", AppCategorizer.DOCUMENTS),
            Triple("com.example.zipextractor", "ZIP Extractor", AppCategorizer.DOCUMENTS),
            Triple("com.example.dropbox", "Dropbox", AppCategorizer.DOCUMENTS),
            Triple("com.example.googlesheets", "Google Sheets", AppCategorizer.DOCUMENTS),
            Triple("com.example.googleslides", "Google Slides", AppCategorizer.DOCUMENTS),
            Triple("com.example.microsoftword", "Microsoft Word", AppCategorizer.DOCUMENTS),
        )
        check(samples.size >= 90, "90+ named examples: ${samples.size}")
        for ((pkg, label, expected) in samples) {
            checkEquals(
                expected,
                AppCategorizer.categorize(LauncherAppInfo(pkg, label)),
                "Step 7.2 $label"
            )
        }
        // Documents narrow: productivity-ish apps are not Documents.
        for (label in listOf("Todoist", "Notion", "Gamma", "FedEx", "MyGov")) {
            check(
                AppCategorizer.categorize(
                    LauncherAppInfo("com.example.x", label, androidCategory = 7)
                ) != AppCategorizer.DOCUMENTS,
                "$label with PRODUCTIVITY category is not Documents"
            )
        }
        // Counts logic: exactly once in group pages, Missing 0,
        // Other list separate, Documents only from narrow rules.
        val infos = samples.map { (pkg, label, _) ->
            LauncherAppInfo(pkg, label)
        } + LauncherAppInfo("com.example.zqx", "Zqx Wobble")
        val grouped = AppCategorizer.categorizeAll(infos)
        checkEquals(27, grouped.size, "27 groups incl. empty positions")
        checkEquals(infos.size, grouped.values.sumOf { it.size },
            "every app exactly once in group pages")
        checkEquals(0, AppCategorizer.audit(infos).missing, "Missing 0")
        checkEquals(1, AppCategorizer.otherApps(infos).size,
            "only the unknown app is Other")
        check(
            grouped.getValue(AppCategorizer.SYSTEM_OTHER)
                .any { it.label == "Zqx Wobble" },
            "Other shown inside System & Other card"
        )
        val audit = AppCategorizer.auditText(infos)
        check(audit.contains("Other Apps - Check & Move (complete list) — 1 apps"),
            "audit Other list complete")
        check(audit.contains("Documents & PDF — 7 apps"),
            "audit Documents count narrow")
    }

    println("----")
    println("$passed passed, $failed failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
