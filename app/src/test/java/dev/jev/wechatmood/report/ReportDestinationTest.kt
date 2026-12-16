package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ThinkingEffort
import org.junit.Assert.*
import org.junit.Test

class ReportDestinationTest {
    private val reply = ReplySettings.fromInput("https://example.org/v1", "reply-key", "same-model")
    private fun memory(key: String, effort: ThinkingEffort = ThinkingEffort.MINIMAL) =
        ReplySettings.fromInput("https://example.org/v1", key, "same-model", effort).withConfigurationScope("memory")

    @Test fun destinationSeparatesDifferentSecretsEffortAndConfigSourcesWithoutExposingCredentials() {
        val destination = ReportJobs.destination(memory("memory-key"))
        assertNotEquals(destination, ReportJobs.destination(reply))
        assertNotEquals(destination, ReportJobs.destination(memory("rotated-key")))
        assertNotEquals(destination, ReportJobs.destination(memory("memory-key", ThinkingEffort.HIGH)))
        assertFalse(destination.contains("memory-key"))
        assertFalse(destination.contains("reply-key"))
    }

    @Test fun reportRunsRejectChangedConnectionOrEffortAndRequireTheCurrentFingerprint() {
        val destination = ReportJobs.destination(memory("memory-key"))
        assertTrue(ReportJobs.destinationMatches(memory("memory-key"), destination))
        assertFalse(ReportJobs.destinationMatches(memory("rotated-key"), destination))
        assertFalse(ReportJobs.destinationMatches(memory("memory-key", ThinkingEffort.HIGH), destination))
        assertFalse(ReportJobs.destinationMatches(reply,
            dev.jev.wechatmood.core.AnalysisCacheKey.digest(reply.endpoint, reply.model)))
    }
}
