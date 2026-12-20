package dev.jev.wechatmood.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogLevelPolicyTest {
    @Test fun debugIncludesDetailedAndStandardMessages() {
        assertTrue(LogLevelPolicy.shouldWrite(LogLevelPolicy.Level.DEBUG, LogLevelPolicy.Kind.DEBUG))
        assertTrue(LogLevelPolicy.shouldWrite(LogLevelPolicy.Level.DEBUG, LogLevelPolicy.Kind.INFO))
    }

    @Test fun infoSkipsDebugButKeepsStandardMessages() {
        assertFalse(LogLevelPolicy.shouldWrite(LogLevelPolicy.Level.INFO, LogLevelPolicy.Kind.DEBUG))
        assertTrue(LogLevelPolicy.shouldWrite(LogLevelPolicy.Level.INFO, LogLevelPolicy.Kind.INFO))
    }

    @Test fun offKeepsOnlyLifecycleInfoWarningsAndErrors() {
        assertFalse(LogLevelPolicy.shouldWrite(LogLevelPolicy.Level.OFF, LogLevelPolicy.Kind.DEBUG))
        assertFalse(LogLevelPolicy.shouldWrite(LogLevelPolicy.Level.OFF, LogLevelPolicy.Kind.INFO))
        assertTrue(LogLevelPolicy.shouldWrite(LogLevelPolicy.Level.OFF, LogLevelPolicy.Kind.INFO, lifecycleEvent = true))
        assertTrue(LogLevelPolicy.shouldWrite(LogLevelPolicy.Level.OFF, LogLevelPolicy.Kind.WARN))
        assertTrue(LogLevelPolicy.shouldWrite(LogLevelPolicy.Level.OFF, LogLevelPolicy.Kind.ERROR))
    }

    @Test fun lifecycleDetectionMatchesKnownPrefixesAndUnknownLevelsDefaultToInfo() {
        assertTrue(LogLevelPolicy.isLifecycleMessage("PROCESS_START package=com.tencent.mm"))
        assertTrue(LogLevelPolicy.isLifecycleMessage("ENVIRONMENT device=test"))
        assertFalse(LogLevelPolicy.isLifecycleMessage("MESSAGE_SCAN count=20"))
        assertTrue(LogLevelPolicy.Level.parse("not-a-level") == LogLevelPolicy.Level.INFO)
    }
}
