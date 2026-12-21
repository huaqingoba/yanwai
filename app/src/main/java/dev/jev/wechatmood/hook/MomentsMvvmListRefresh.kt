package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.MoodLog
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap

internal object MomentsMvvmListRefresh {
    private const val MVVM_LIST = "com.tencent.mm.plugin.mvvmlist.MvvmList"
    private const val CONCAT_ADAPTER = "androidx.recyclerview.widget.ConcatAdapter"
    private val refreshNames = setOf("submitRefreshAll", "refreshAll", "reloadAll", "refresh", "reload")

    @Volatile private var refreshMethod: Method? = null

    fun locate(bridge: DexKitBridge, loader: ClassLoader): Method? = runCatching {
        val candidates = listOf("submitRefreshAll", "submitRefreshAll\$default").flatMap { name ->
            bridge.findMethod { matcher { this.name = name } }
                .mapNotNull { data -> runCatching { data.getMethodInstance(loader) }.getOrNull() }
        }.distinct()
        val staticRefreshes = candidates.filter { method ->
            val listArgument = method.parameterTypes.firstOrNull()?.name == MVVM_LIST
            Modifier.isStatic(method.modifiers) && method.parameterCount == 4 && listArgument
        }
        staticRefreshes.singleOrNull() ?: candidates.singleOrNull { method ->
            !Modifier.isStatic(method.modifiers) && method.declaringClass.name == MVVM_LIST && method.parameterCount == 1
        }
    }.onFailure { MoodLog.e("MOMENTS_LABEL_FILTER_REFRESH_LOCATE_FAILED", it) }.getOrNull()

    fun install(methods: Collection<Method>) {
        refreshMethod = methods.distinct().singleOrNull()
        val method = refreshMethod
        if (method == null) {
            MoodLog.w("MOMENTS_LABEL_FILTER_REFRESH_LOCATE_FAILED method=submitRefreshAll")
        } else {
            MoodLog.i("MOMENTS_LABEL_FILTER_REFRESH_READY signature=${method.declaringClass.name}.${method.name}/${method.parameterCount}")
        }
    }

    fun refresh(adapter: Any?, recycler: Any? = null, scrollToTop: Boolean = true): Boolean {
        val mvvmList = findMvvmList(adapter)
        val located = refreshMethod
        if (mvvmList != null && located != null) {
            val refreshed = runCatching {
                located.isAccessible = true
                if (located.parameterCount == 4) {
                    located.invoke(null, mvvmList, null, 1, null)
                } else {
                    located.invoke(mvvmList, null)
                }
                true
            }.onFailure { MoodLog.e("MOMENTS_FILTER_REFRESH_FAILED", it) }.getOrDefault(false)
            if (refreshed) {
                MoodLog.i("MOMENTS_FILTER_REFRESH method=${located.name} ok=true")
                return true
            }
        }
        if (mvvmList != null) {
            val structured = findStructuredRefresh(mvvmList)
            if (structured != null && invokeStructuredRefresh(structured, mvvmList)) {
                MoodLog.i("MOMENTS_FILTER_REFRESH method=${structured.name}/${structured.parameterCount} ok=true")
                return true
            }
        }
        if (mvvmList != null) {
            val reflected = findNamedRefresh(mvvmList)
            if (reflected != null && runCatching { reflected.isAccessible = true; reflected.invoke(mvvmList); true }.getOrDefault(false)) {
                MoodLog.i("MOMENTS_FILTER_REFRESH method=${reflected.name} ok=true")
                return true
            }
        }
        val notified = invokeNoArgSuccessfully(adapter, "notifyDataSetChanged")
        val scrolled = scrollToTop && invokeIntSuccessfully(recycler, "scrollToPosition", 0)
        val ok = notified || scrolled
        MoodLog.i("MOMENTS_FILTER_REFRESH method=adapter-notify+scroll ok=$ok")
        return ok
    }

    private fun findStructuredRefresh(mvvmList: Any): Method? {
        val type = mvvmList.javaClass
        return type.declaredMethods.firstOrNull { method ->
            val parameters = method.parameterTypes
            Modifier.isStatic(method.modifiers) && parameters.size == 6 &&
                parameters[0] == type && parameters[1].isEnum && parameters[2].isInstanceOfField(type) &&
                parameters[3] == Int::class.javaPrimitiveType && parameters[4] == Int::class.javaPrimitiveType &&
                parameters[5] == Any::class.java && method.returnType != Void.TYPE
        }
    }

    private fun Class<*>.isInstanceOfField(owner: Class<*>): Boolean = owner.declaredFields.any { field ->
        field.type == this && !Modifier.isStatic(field.modifiers)
    }

    private fun invokeStructuredRefresh(method: Method, mvvmList: Any): Boolean = runCatching {
        val parameters = method.parameterTypes
        val refreshMode = parameters[1].getDeclaredField("h").let { field ->
            field.isAccessible = true
            field.get(null)
        }
        val initConfigField = generateSequence(mvvmList.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .first { it.type == parameters[2] && !Modifier.isStatic(it.modifiers) }
        initConfigField.isAccessible = true
        method.isAccessible = true
        method.invoke(null, mvvmList, refreshMode, initConfigField.get(mvvmList), 0, 4, null)
        true
    }.onFailure { MoodLog.e("MOMENTS_FILTER_REFRESH_REFLECTION_FAILED", it) }.getOrDefault(false)

    private fun findNamedRefresh(mvvmList: Any): Method? = generateSequence(mvvmList.javaClass as Class<*>?) { it.superclass }
        .flatMap { it.declaredMethods.asSequence() }
        .firstOrNull { method -> method.name in refreshNames && method.parameterCount == 0 && !Modifier.isStatic(method.modifiers) }

    private fun invokeNoArgSuccessfully(receiver: Any?, name: String): Boolean {
        receiver ?: return false
        val method = generateSequence(receiver.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name == name && it.parameterCount == 0 } ?: return false
        return runCatching { method.isAccessible = true; method.invoke(receiver); true }.getOrDefault(false)
    }

    private fun invokeIntSuccessfully(receiver: Any?, name: String, value: Int): Boolean {
        receiver ?: return false
        val method = generateSequence(receiver.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull {
                it.name == name && it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
            } ?: return false
        return runCatching { method.isAccessible = true; method.invoke(receiver, value); true }.getOrDefault(false)
    }

    private fun findMvvmList(adapter: Any?): Any? {
        adapter ?: return null
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        fun find(candidate: Any): Any? {
            if (!visited.add(candidate)) return null
            if (candidate.javaClass.name == MVVM_LIST) return candidate
            if (candidate.javaClass.name == CONCAT_ADAPTER) {
                val children = invokeNoArg(candidate, "getAdapters") as? Iterable<*>
                children?.forEach { child -> child?.let(::find)?.let { return it } }
            }
            val fields = generateSequence(candidate.javaClass as Class<*>?) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .filter { it.type.name == MVVM_LIST }
            fields.forEach { field ->
                val value = runCatching {
                    field.isAccessible = true
                    field.get(candidate)
                }.getOrNull()
                if (value != null) return value
            }
            return null
        }
        return find(adapter)
    }

    private fun invokeNoArg(receiver: Any, name: String): Any? {
        val method = generateSequence(receiver.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name == name && it.parameterCount == 0 } ?: return null
        return runCatching {
            method.isAccessible = true
            method.invoke(receiver)
        }.getOrNull()
    }
}
