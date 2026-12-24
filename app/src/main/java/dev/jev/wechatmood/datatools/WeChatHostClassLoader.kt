package dev.jev.wechatmood.datatools

internal object WeChatHostLoader {
    @Volatile
    var classLoader: ClassLoader? = null
}

internal fun interface ClassProvider {
    fun loadClass(className: String): Class<*>
}

internal object WeChatHostClassProvider : ClassProvider {
    override fun loadClass(className: String): Class<*> {
        val loader = WeChatHostLoader.classLoader ?: throw IllegalStateException("宿主类加载器未就绪")
        return Class.forName(className, false, loader)
    }
}

internal fun resolveHostClassCandidates(
    classNames: List<String>,
    classProvider: ClassProvider,
): Class<*> = resolveHostClassMember(classNames, classProvider) { it }

internal fun <T> resolveHostClassMember(
    classNames: List<String>,
    classProvider: ClassProvider,
    member: (Class<*>) -> T,
): T {
    require(classNames.isNotEmpty())
    var lastFailure: Throwable? = null
    for (className in classNames) {
        try {
            return member(classProvider.loadClass(className))
        } catch (error: ClassNotFoundException) {
            lastFailure = error
        } catch (error: NoClassDefFoundError) {
            lastFailure = error
        } catch (error: NoSuchMethodException) {
            lastFailure = error
        }
    }
    throw ClassNotFoundException(classNames.joinToString(), lastFailure)
}
