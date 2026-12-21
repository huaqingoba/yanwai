package dev.jev.wechatmood.hook

internal object MomentsFilterInstallPolicy {
    fun shouldContinue(adapterAttached: Boolean, buttonsAttached: Boolean): Boolean =
        !adapterAttached || !buttonsAttached

    fun slotSize(measuredSize: Int, layoutParamSize: Int?, fallbackSize: Int): Int =
        measuredSize.takeIf { it > 0 }
            ?: layoutParamSize?.takeIf { it > 0 }
            ?: fallbackSize

    fun <Resources, Resource> resolveModuleResource(
        resId: Int,
        moduleResources: Resources,
        resolve: (Resources, Int) -> Resource,
    ): Resource = resolve(moduleResources, resId)
}
