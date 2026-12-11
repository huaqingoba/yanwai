package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class MessageExplorerResolutionTest {
    private fun resolve(name: String, loader: ClassLoader): Class<*>? = MessageExplorer::class.java
        .getDeclaredMethod("resolveClass", String::class.java, ClassLoader::class.java)
        .apply { isAccessible = true }.invoke(MessageExplorer, name, loader) as Class<*>?

    @Test fun optionalExplorerUsesTheProvidedHostLoader() {
        val requested = mutableListOf<String>()
        val host = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String): Class<*> {
                requested += name
                return super.loadClass(name)
            }
        }
        assertSame(String::class.java, resolve("java.lang.String", host))
        assertTrue(requested.contains("java.lang.String"))
    }

    @Test fun absentHostClassRemainsAnOptionalMiss() {
        val host = object : ClassLoader(null) {
            override fun loadClass(name: String): Class<*> = throw ClassNotFoundException(name)
        }
        assertNull(resolve("com.tencent.mm.storage.changed", host))
    }

    @Test fun resolvingAnAnchorDoesNotRunItsStaticInitializer() {
        var initialized = false
        ExplorerInitializer.callback = { initialized = true }
        try {
            val name = javaClass.packageName + ".ExplorerAnchor"
            val anchor = resolve(name, requireNotNull(javaClass.classLoader))
            assertNotNull(anchor)
            assertFalse(initialized)
            Class.forName(name, true, javaClass.classLoader)
            assertTrue(initialized)
        } finally { ExplorerInitializer.callback = {} }
    }
}

object ExplorerInitializer { var callback: () -> Unit = {} }
class ExplorerAnchor { companion object { init { ExplorerInitializer.callback() } } }
