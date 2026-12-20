package dev.jev.wechatmood.hook

import com.tencent.mm.plugin.sns.storage.SnsInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class MomentsSnsReflectionTest {
    @Test fun extractsSnsInfoThroughObfuscatedNestedWrappers() {
        val item = MomentsSnsReflectionFixtures.nested(SnsInfo("sns-11", "wxid-alice"))
        val post = MomentsSnsReflection.extract(item)

        assertEquals("sns-11", post?.snsId)
        assertEquals("wxid-alice", post?.author?.id)
    }

    @Test fun unwrapsAnExplicitGetSnsInfoAccessor() {
        val item = MomentsSnsReflectionFixtures.viaGetter(SnsInfo("sns-12", "wxid-bob"))
        val post = MomentsSnsReflection.extract(item)

        assertEquals("sns-12", post?.snsId)
        assertEquals("wxid-bob", post?.author?.id)
    }
}
