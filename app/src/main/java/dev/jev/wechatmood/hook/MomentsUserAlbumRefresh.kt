package dev.jev.wechatmood.hook

import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Reuse SnsUserUI's asynchronous cursor loader; never inspect rows or query the DB here. */
internal object MomentsUserAlbumRefresh {
    private const val ADAPTER_CLASS = "com.tencent.mm.plugin.sns.ui.vp"

    fun refresh(activity: Any, onFailure: (Throwable) -> Unit = {}): Boolean = runCatching {
        val fields = generateSequence(activity.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .filterNot { Modifier.isStatic(it.modifiers) }
            .toList()
        val field = fields.firstOrNull { it.type.name == ADAPTER_CLASS }
            ?: fields.firstOrNull { it.name == "d" }
            ?: return@runCatching missing(onFailure, "SnsUserUI adapter field d/vp not found")
        field.isAccessible = true
        val adapter = field.get(activity)
            ?: return@runCatching missing(onFailure, "SnsUserUI adapter field d is null")
        val load = findMethod(adapter, "O", String::class.java)
        if (load != null) {
            load.invoke(adapter, "")
        } else {
            val reset = findMethod(adapter, "P", Boolean::class.javaPrimitiveType!!)
                ?: return@runCatching missing(onFailure, "SnsUserUI adapter P(boolean) not found")
            val notify = findMethod(adapter, "notifyDataSetChanged")
                ?: return@runCatching missing(onFailure, "SnsUserUI adapter notifyDataSetChanged() not found")
            reset.invoke(adapter, true)
            notify.invoke(adapter)
        }
        true
    }.onFailure(onFailure).getOrDefault(false)

    private fun missing(onFailure: (Throwable) -> Unit, message: String): Boolean {
        onFailure(NoSuchMethodException(message))
        return false
    }

    private fun findMethod(receiver: Any, name: String, vararg parameters: Class<*>): Method? =
        generateSequence(receiver.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull {
                it.name == name && !Modifier.isStatic(it.modifiers) && it.parameterTypes.contentEquals(parameters)
            }?.apply { isAccessible = true }
}
