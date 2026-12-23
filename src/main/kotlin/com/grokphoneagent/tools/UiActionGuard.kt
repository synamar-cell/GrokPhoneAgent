package com.grokphoneagent.tools

/**
 * Pure-Kotlin guards for the Android layer (Step 2), kept free of
 * Android APIs so the safety decisions are unit-testable anywhere:
 *
 *  - A UI action is refused when the AccessibilityService is not
 *    enabled, when the snapshotId is stale/unknown, or when the op is
 *    not UI_TAP/UI_TYPE (UI_SCROLL is not implemented in Step 2).
 *  - Permission-missing reads return null, never a partial or
 *    fabricated result presented as complete.
 *  - After a UI action, the screen must actually have changed;
 *    [screenFingerprint] makes that check explicit.
 */
object UiActionGuard {

    const val SERVICE_NOT_ENABLED: String = "AccessibilityService not enabled"

    /**
     * Returns an error message when the UI action must be refused,
     * or null when it may proceed.
     */
    fun validate(
        serviceEnabled: Boolean,
        latestSnapshotId: String?,
        requestedSnapshotId: String,
        op: Operation
    ): String? {
        if (!serviceEnabled) return SERVICE_NOT_ENABLED
        if (op.type != OpType.UI_TAP && op.type != OpType.UI_TYPE) {
            return "executeUiAction in Step 2 only accepts UI_TAP or UI_TYPE, not ${op.type}"
        }
        if (latestSnapshotId == null || latestSnapshotId != requestedSnapshotId) {
            return "stale or unknown snapshotId '$requestedSnapshotId': " +
                "capture a fresh screen state before UI actions"
        }
        return null
    }

    /** Stable textual fingerprint of a snapshot's visible content. */
    fun screenFingerprint(snapshot: ScreenSnapshot?): String {
        if (snapshot == null) return "<no-snapshot>"
        val builder = StringBuilder()
        builder.append(snapshot.packageName).append('|').append(snapshot.activityName)
        fun walk(node: UiNode?) {
            if (node == null) return
            builder.append('\n')
                .append(node.id).append('|')
                .append(node.text).append('|')
                .append(node.contentDescription).append('|')
                .append(node.className).append('|')
                .append(node.bounds).append('|')
                .append(node.clickable)
            node.children.forEach(::walk)
        }
        walk(snapshot.root)
        return builder.toString()
    }

    fun screenChanged(before: ScreenSnapshot?, after: ScreenSnapshot?): Boolean =
        screenFingerprint(before) != screenFingerprint(after)
}

/** Permission-missing reads: honest null, never fabricated state. */
object PermissionGuards {

    /**
     * App list only when full package visibility is actually in
     * effect. [visibilityEffective] is decided by the Android layer
     * (QUERY_ALL_PACKAGES declared and more than just this app
     * visible); when false the caller gets null, not a partial list.
     */
    fun appsOrNull(
        visibilityEffective: Boolean,
        includeSystem: Boolean,
        load: () -> List<AppEntry>
    ): List<AppEntry>? {
        if (!visibilityEffective) return null
        val apps = load()
        return if (includeSystem) apps else apps.filter { !it.isSystem }
    }

    /** Screen state only when the AccessibilityService is enabled. */
    fun screenOrNull(
        serviceEnabled: Boolean,
        capture: () -> ScreenSnapshot?
    ): ScreenSnapshot? = if (serviceEnabled) capture() else null
}
