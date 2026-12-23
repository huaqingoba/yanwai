package dev.jev.wechatmood.glass

/** Minimum draw/input surface shared by CPU live backdrops. */
internal interface LiveBackdropDrawable {
    fun setBackdrop(value: GlassBackdrop?)
    fun setLiveMaterialRefresh(refresh: (() -> Unit)?)
    fun liveBlurSigmaDp(): Float?
    fun liveCaptureBleedDp(): Float?
}
