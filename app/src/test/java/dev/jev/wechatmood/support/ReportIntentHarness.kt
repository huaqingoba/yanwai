package dev.jev.wechatmood.support

import dev.jev.wechatmood.report.ReportId
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.net.URI

/** Runs the real reader Intent factory bytecode with recording Android constructors, entirely offline. */
class ReportIntentHarness {
    private val loader = object : ClassLoader(ReportIntentHarness::class.java.classLoader) {
        private val replacements = mapOf(
            "android/content/Context" to ReportIntentContext::class.java,
            "android/content/Intent" to ReportIntent::class.java,
            "android/net/Uri" to ReportIntentUri::class.java,
            "android/net/Uri\$Builder" to ReportIntentUri.Builder::class.java,
            "dev/jev/wechatmood/ui/ReportViewActivity" to ReportIntentActivity::class.java,
        ).mapValues { it.value.name.replace('.', '/') }

        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
            if (name != "dev.jev.wechatmood.ui.ReportViewActivity\$Companion") return super.loadClass(name, resolve)
            val type = findLoadedClass(name) ?: run {
                val original = requireNotNull(parent.getResourceAsStream(name.replace('.', '/') + ".class")).use { it.readBytes() }
                val writer = ClassWriter(0)
                ClassReader(original).accept(ClassRemapper(writer, object : Remapper() {
                    override fun map(internalName: String) = replacements[internalName] ?: internalName
                }), 0)
                val bytes = writer.toByteArray()
                defineClass(name, bytes, 0, bytes.size)
            }
            if (resolve) resolveClass(type)
            type
        }
    }

    internal fun intent(id: ReportId): ReportIntent {
        val type = loader.loadClass("dev.jev.wechatmood.ui.ReportViewActivity\$Companion")
        val companion = type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val factory = type.declaredMethods.single { it.name.startsWith("intent") }
        return factory.invoke(companion, ReportIntentContext("dev.jev.wechatmood"), id) as ReportIntent
    }
}

class ReportIntentContext(val packageName: String)
class ReportIntentActivity
class ReportIntent(context: ReportIntentContext, val target: Class<*>) {
    val packageName = context.packageName
    var data: ReportIntentUri? = null
        private set
    fun setData(value: ReportIntentUri) = apply { data = value }
}

class ReportIntentUri(private val value: URI) {
    val scheme get() = value.scheme
    val authority get() = value.authority
    val path get() = value.path
    override fun toString() = value.toString()

    class Builder {
        private var scheme = ""
        private var authority = ""
        private val segments = mutableListOf<String>()
        fun scheme(value: String) = apply { scheme = value }
        fun authority(value: String) = apply { authority = value }
        fun appendPath(value: String) = apply { segments += value }
        fun build() = ReportIntentUri(URI(scheme, authority, "/" + segments.joinToString("/"), null, null))
    }
}
