package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class VisibleScanGateTest {
    private fun message(id: Long, content: String = "text") = MessageMetadata(1, 0, content, "chat", id, id * 100)
    private fun stamp(vararg messages: MessageMetadata) = VisibleScanGate.Stamp(
        VisibleScanGate.fingerprint(messages.toList()), 1, 1, "settings", "account", "chat", "adapter", 0)

    @Test fun identicalVisibleFingerprintDoesNotRepeatTraversal() {
        val gate = VisibleScanGate()
        var traversals = 0
        repeat(100) { gate.scan(stamp(message(1), message(2))) { traversals++ } }
        assertEquals(1, traversals)
    }

    @Test fun changedMessageIdsAndReboundContentTriggerNormalScan() {
        val gate = VisibleScanGate()
        var traversals = 0
        for (stamp in listOf(stamp(message(1)), stamp(message(1), message(2)), stamp(message(2)), stamp(message(2, "edited")))) {
            assertTrue(gate.scan(stamp) { traversals++ })
        }
        assertEquals(4, traversals)
    }

    @Test fun visibleSetFingerprintIgnoresEnumerationOrderAndDuplicateBindings() {
        assertEquals(stamp(message(1), message(2)).messages, stamp(message(2), message(1), message(2)).messages)
    }

    @Test fun layoutBindingSettingsAccountAndAnalysisChangesInvalidateScan() {
        val gate = VisibleScanGate()
        val base = stamp(message(1))
        var traversals = 0
        for (next in listOf(base, base.copy(layout = 2), base.copy(bindings = 2), base.copy(settings = "new"),
            base.copy(account = "other"), base.copy(talker = "other"), base.copy(adapterState = "new"), base.copy(analysisState = 1))) {
            assertTrue(gate.scan(next) { traversals++ })
            assertFalse(gate.scan(next) { traversals++ })
        }
        assertEquals(8, traversals)
    }

    @Test fun explicitRefreshRetriesSameFingerprintAndFailuresDoNotPoisonCache() {
        val gate = VisibleScanGate()
        val stamp = stamp(message(1))
        assertThrows(IllegalStateException::class.java) { gate.scan(stamp) { error("scan failed") } }
        var traversals = 0
        assertTrue(gate.scan(stamp) { traversals++ })
        gate.invalidate()
        assertTrue(gate.scan(stamp) { traversals++ })
        assertEquals(2, traversals)
    }
}
