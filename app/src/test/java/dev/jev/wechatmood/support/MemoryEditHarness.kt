@file:Suppress("UNUSED_PARAMETER")

package dev.jev.wechatmood.support

import android.content.SharedPreferences
import dev.jev.wechatmood.memory.MemoryBackend
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/** Executes the production edit/dispatch methods with real storage and an in-memory Bundle. */
internal class MemoryEditHarness(backend: MemoryBackend, enabled: Boolean = true) {
    private val loader = object : ClassLoader(MemoryEditHarness::class.java.classLoader) {
        private val replacements = mapOf(
            "android/os/Bundle" to EditBundle::class.java.name.replace('.', '/'),
            "android/content/Context" to EditContext::class.java.name.replace('.', '/'),
        )
        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
            if (name != STORAGE && !name.startsWith("$STORAGE\$")) return super.loadClass(name, resolve)
            val result = findLoadedClass(name) ?: run {
                val original = requireNotNull(parent.getResourceAsStream(name.replace('.', '/') + ".class")).use { it.readBytes() }
                val writer = ClassWriter(0)
                ClassReader(original).accept(ClassRemapper(writer, object : Remapper() {
                    override fun map(internalName: String) = replacements[internalName] ?: internalName
                }), 0)
                val bytes = writer.toByteArray()
                defineClass(name, bytes, 0, bytes.size)
            }
            if (resolve) resolveClass(result)
            result
        }
    }
    private val type = loader.loadClass(STORAGE)
    private val instance = type.getField("INSTANCE").get(null)
    private val context = EditContext(enabled)

    init { type.getDeclaredField("backend").apply { isAccessible = true }.set(null, backend) }

    fun edit(key: String, method: String, args: EditBundle): EditBundle = invoke("edit", context, key, method, args, { null })
    fun dispatch(uid: Int, account: String, method: String, args: EditBundle): EditBundle =
        invoke("dispatchEdit", context, uid, account, method, args)

    private fun invoke(name: String, vararg args: Any): EditBundle = try {
        type.declaredMethods.single { it.name.startsWith("$name$") && !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.parameterCount == args.size }
            .invoke(instance, *args) as EditBundle
    } catch (error: InvocationTargetException) { throw error.targetException }

    companion object { private const val STORAGE = "dev.jev.wechatmood.memory.MemoryStorage" }
}

class EditBundle {
    private val values = mutableMapOf<String, Any?>()
    fun putString(key: String, value: String?) { values[key] = value }
    fun putBoolean(key: String, value: Boolean) { values[key] = value }
    fun putInt(key: String, value: Int) { values[key] = value }
    fun getString(key: String) = values[key] as? String
    @JvmOverloads fun getBoolean(key: String, fallback: Boolean = false) = values[key] as? Boolean ?: fallback
    fun getInt(key: String) = values[key] as? Int ?: 0
}

class EditContext(private val enabled: Boolean) {
    fun getSharedPreferences(name: String, mode: Int): SharedPreferences = Proxy.newProxyInstance(
        SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
        when (method.name) {
            "getLong" -> if (enabled) 1L else 0L
            else -> error("Unexpected preference read: ${method.name}")
        }
    } as SharedPreferences
}
