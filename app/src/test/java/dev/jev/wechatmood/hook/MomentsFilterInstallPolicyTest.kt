package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsFilterInstallPolicyTest {
    @Test fun `adapter attached without buttons keeps ensure polling`() {
        assertTrue(MomentsFilterInstallPolicy.shouldContinue(adapterAttached = true, buttonsAttached = false))
    }

    @Test fun `both adapter and buttons attached stop ensure polling`() {
        assertFalse(MomentsFilterInstallPolicy.shouldContinue(adapterAttached = true, buttonsAttached = true))
    }

    @Test fun `buttons attached without adapter keeps ensure polling`() {
        assertTrue(MomentsFilterInstallPolicy.shouldContinue(adapterAttached = false, buttonsAttached = true))
    }

    @Test fun `unmeasured button group falls back to layout size then default slot`() {
        assertEquals(48, MomentsFilterInstallPolicy.slotSize(measuredSize = 0, layoutParamSize = 48, fallbackSize = 56))
        assertEquals(56, MomentsFilterInstallPolicy.slotSize(measuredSize = 0, layoutParamSize = 0, fallbackSize = 56))
        assertEquals(64, MomentsFilterInstallPolicy.slotSize(measuredSize = 64, layoutParamSize = 48, fallbackSize = 56))
    }

    @Test fun `resource id resolves through supplied module resources`() {
        val resourceId = 0x7f080099
        val hostResources = mapOf(resourceId to "host-chevron")
        val moduleResources = mapOf(resourceId to "module-filter-funnel")

        val resolved = MomentsFilterInstallPolicy.resolveModuleResource(resourceId, moduleResources) { resources, id ->
            resources.getValue(id)
        }

        assertEquals("module-filter-funnel", resolved)
        assertEquals("host-chevron", hostResources.getValue(resourceId))
    }
}
