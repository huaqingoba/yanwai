package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisAccountAccess
import dev.jev.wechatmood.core.AnalysisInput

/** Stateless host adapter. Every lookup keeps the existing visible-anchor/database verification. */
internal object ReplyDrawerAccountBridge : AnalysisAccountAccess {
    override fun analysisAccount(talker: String?) = MessageSniffer.analysisAccount(talker)
    override fun accountScope(input: AnalysisInput) = ReplyDatabaseHistory.accountScope(input)
    override fun pendingAccountScope() = ReplyDatabaseHistory.pendingAccountScope()
}
