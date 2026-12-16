package dev.jev.wechatmood.support

import dev.jev.wechatmood.core.AesGcmCipher
import dev.jev.wechatmood.core.RuntimeSettings
import dev.jev.wechatmood.core.IntentSettings
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.core.SettingsConnectionUnavailableException
import dev.jev.wechatmood.reply.ContactBackground
import dev.jev.wechatmood.reply.ReplyContactKey
import kotlinx.coroutines.runBlocking
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.Properties
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/** Real bridge/cache bytecode, real encrypted disk; doubles replace IPC, Android prefs and Keystore. */
class ReplyBridgeHarness(directory: File) : AutoCloseable {
    val context = BridgeContext(directory)
    private val loader = object : ClassLoader(javaClass.classLoader) {
        private val types = mapOf(
            "android/content/Context" to BridgeContext::class.java,
            "android/content/SharedPreferences" to BridgePreferences::class.java,
            "android/content/SharedPreferences\$Editor" to BridgePreferences.Editor::class.java,
            "android/os/Bundle" to BridgeBundle::class.java,
            "dev/jev/wechatmood/core/ModulePrefs" to BridgeSettings::class.java,
            "dev/jev/wechatmood/core/SettingsTransport" to BridgeTransport::class.java,
            "dev/jev/wechatmood/core/SettingsSnapshotCache" to BridgeSealing::class.java,
            "dev/jev/wechatmood/core/MoodLog" to BridgeLog::class.java,
        ).mapValues { it.value.name.replace('.', '/') }
        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
            if (!name.startsWith("dev.jev.wechatmood.core.ReplyIdentityBridge") &&
                !name.startsWith("dev.jev.wechatmood.core.ReplySnapshotCache")) return super.loadClass(name, resolve)
            val result = findLoadedClass(name) ?: run {
                val original = requireNotNull(parent.getResourceAsStream(name.replace('.', '/') + ".class")).use { it.readBytes() }
                val writer = ClassWriter(0)
                ClassReader(original).accept(ClassRemapper(writer, object : Remapper() {
                    override fun map(internalName: String) = types[internalName] ?: internalName
                    override fun mapMethodName(owner: String, name: String, descriptor: String): String =
                        if (owner == "dev/jev/wechatmood/core/SettingsSnapshotCache") name.substringBefore('$') else name
                }), 0)
                val bytes = writer.toByteArray()
                defineClass(name, bytes, 0, bytes.size)
            }
            if (resolve) resolveClass(result)
            result
        }
    }
    private val cache = loader.loadClass("dev.jev.wechatmood.core.ReplySnapshotCache")
    private val bridge = loader.loadClass("dev.jev.wechatmood.core.ReplyIdentityBridge")
    private val instance = bridge.getField("INSTANCE").get(null)
    var current: RuntimeSettings
        get() = requireNotNull(BridgeSettings.current)
        set(value) { BridgeSettings.current = value }
    var request: () -> BridgeBundle?
        get() = BridgeTransport.request
        set(value) { BridgeTransport.request = value }

    init {
        current = settings()
        request = { throw SettingsConnectionUnavailableException(IllegalStateException("IPC disconnected")) }
    }
    fun seed(key: ReplyContactKey, value: ContactBackground, version: String = "install:3") {
        cache.getMethod("save", BridgeContext::class.java, String::class.java, String::class.java, String::class.java, String::class.java)
            .invoke(cache.getField("INSTANCE").get(null), context, key.value, "bg", value.encode(), version)
    }
    fun background(key: ReplyContactKey): ContactBackground = runBlocking {
        suspendCoroutine { continuation ->
            try {
                val returned = bridge.getMethod("loadBackground", BridgeContext::class.java, ReplyContactKey::class.java,
                    kotlin.coroutines.Continuation::class.java).invoke(instance, context, key, continuation)
                if (returned !== COROUTINE_SUSPENDED) continuation.resume(returned as ContactBackground)
            } catch (error: InvocationTargetException) { continuation.resumeWithException(error.targetException) }
        }
    }
    override fun close() {
        val executor = bridge.getDeclaredField("worker").apply { isAccessible = true }.get(null) as ExecutorService
        executor.shutdown()
        check(executor.awaitTermination(5, TimeUnit.SECONDS))
        BridgeSettings.current = null
    }
    companion object {
        fun settings(revision: Long = 7, roles: Long = 3, generation: String = "install") = RuntimeSettings(
            revision, false, generation, intent = IntentSettings(ReplySettings.fromInput(
                "https://analysis.test/v1", "test-key", "analysis-model")), rolesRevision = roles)
    }
}

class BridgeContext(private val directory: File) {
    val applicationContext get() = this
    private val files = mutableMapOf<String, BridgePreferences>()
    fun getSharedPreferences(name: String, mode: Int): BridgePreferences = files.getOrPut(name) { DiskPreferences(File(directory, "$name.properties")) }
}
interface BridgePreferences {
    val all: Map<String, *>
    fun getString(name: String, fallback: String?): String?
    fun edit(): Editor
    interface Editor {
        fun putString(name: String, value: String?): Editor
        fun remove(name: String): Editor
        fun apply()
    }
}
private class DiskPreferences(private val file: File) : BridgePreferences {
    private val values = Properties().apply { if (file.isFile) file.inputStream().use(::load) }
    override val all get() = values.stringPropertyNames().associateWith(values::getProperty)
    override fun getString(name: String, fallback: String?) = values.getProperty(name, fallback)
    override fun edit() = object : BridgePreferences.Editor {
        private val pending = linkedMapOf<String, String?>()
        override fun putString(name: String, value: String?) = apply { pending[name] = value }
        override fun remove(name: String) = apply { pending[name] = null }
        override fun apply() {
            pending.forEach { (key, value) -> if (value == null) values.remove(key) else values.setProperty(key, value) }
            file.outputStream().use { values.store(it, null) }
        }
    }
}
class BridgeBundle {
    private val fields = mutableMapOf<String, Any?>()
    fun putString(key: String, value: String?) { fields[key] = value }
    fun getString(key: String) = fields[key] as? String
    fun putLong(key: String, value: Long) { fields[key] = value }
    fun getLong(key: String) = fields[key] as? Long ?: 0L
    fun getBoolean(key: String) = fields[key] as? Boolean ?: false
    @Suppress("UNCHECKED_CAST") fun getStringArrayList(key: String) = fields[key] as? ArrayList<String>
}
object BridgeSettings {
    var current: RuntimeSettings? = null
    fun analysisSettings() = current
    fun backgroundChanged(talker: String) {}
    fun reload(force: Boolean) {}
}
object BridgeTransport {
    var request: () -> BridgeBundle? = { null }
    fun call(context: BridgeContext, method: String, arg: String?, extras: BridgeBundle?) = request()
}
object BridgeSealing {
    private val cipher = AesGcmCipher { SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES") }
    fun sealText(value: String): String? = cipher.seal(value.toByteArray(Charsets.UTF_8))
    fun unsealText(value: String): String? = runCatching { cipher.unseal(value).toString(Charsets.UTF_8) }.getOrNull()
}
object BridgeLog {
    fun w(message: String) {}
}
