package com.grokphoneagent.app

import org.junit.Test

/**
 * Runs the pure-Kotlin Phone Tools test suite (v1 tests plus the
 * Step 2 stale-snapshot / permission-missing tests) under Gradle.
 * The suite's main() exits non-zero on failure and returns normally
 * when every test passes.
 */
class PhoneToolsCoreTest {

    @Test
    fun phoneToolsCoreSuite() {
        com.grokphoneagent.tools.main()
    }
}
