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

    fun refresh(adapter: Any?): Boolean {
        val mvvmList = findMvvmList(adapter) ?: return false
        val method = refreshMethod ?: return false
        return runCatching {
            method.isAccessible = true
            if (method.parameterCount == 4) {
                method.invoke(null, mvvmList, null, 1, null)
            } else {
                method.invoke(mvvmList, null)
            }
            true
        }.onFailure { MoodLog.e("MOMENTS_LABEL_FILTER_REFRESH_FAILED", it) }.getOrDefault(false)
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
