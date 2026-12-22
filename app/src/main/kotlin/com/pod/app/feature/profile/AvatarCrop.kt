package com.pod.app.feature.profile

/** 源图坐标系内的正方形裁剪区域。 */
data class AvatarCropRect(val left: Float, val top: Float, val size: Float)

/**
 * 与旧 Web 头像裁剪器同口径的状态与几何：
 * - `baseScale = max(viewport / naturalWidth, viewport / naturalHeight)`（cover，短边铺满）；
 * - `zoom ∈ [1, 4]`，默认 1；`offset` 是相对视口中心的像素偏移；
 * - 拖动时把 offset 限制在 `±(缩放后尺寸 - viewport)/2`，圆形取景内不露空白；
 * - 导出时把当前取景反向映射回原图正方形坐标（120×120 视口只是尺寸单位，公式无关）。
 */
data class AvatarCropTransform(
    val naturalWidth: Int,
    val naturalHeight: Int,
    val viewport: Float,
    val zoom: Float = MIN_ZOOM,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
) {
    val safeZoom: Float get() = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)

    private val valid: Boolean
        get() = naturalWidth > 0 && naturalHeight > 0 && viewport > 0f

    /** 铺满视口所需的基础缩放（只在 [valid] 时有意义）。 */
    val baseScale: Float
        get() = if (!valid) 0f else maxOf(viewport / naturalWidth, viewport / naturalHeight)

    val scale: Float get() = baseScale * safeZoom

    fun clamped(): AvatarCropTransform {
        if (!valid) return copy(zoom = safeZoom, offsetX = 0f, offsetY = 0f)
        val z = safeZoom
        val halfW = maxOf(0f, (naturalWidth * baseScale * z - viewport) / 2f)
        val halfH = maxOf(0f, (naturalHeight * baseScale * z - viewport) / 2f)
        return copy(
            zoom = z,
            offsetX = offsetX.coerceIn(-halfW, halfW),
            offsetY = offsetY.coerceIn(-halfH, halfH),
        )
    }

    fun movedBy(dx: Float, dy: Float): AvatarCropTransform {
        val c = clamped()
        return c.copy(offsetX = c.offsetX + dx, offsetY = c.offsetY + dy).clamped()
    }

    fun zoomedTo(newZoom: Float): AvatarCropTransform =
        copy(zoom = newZoom.coerceIn(MIN_ZOOM, MAX_ZOOM)).clamped()

    /** 当前取景对应的原图正方形；非法尺寸返回 null。 */
    fun cropRect(): AvatarCropRect? {
        if (!valid) return null
        val c = clamped()
        val s = c.scale
        val visible = viewport / s
        val centerX = naturalWidth / 2f - c.offsetX / s
        val centerY = naturalHeight / 2f - c.offsetY / s
        val maxLeft = maxOf(0f, naturalWidth - visible)
        val maxTop = maxOf(0f, naturalHeight - visible)
        return AvatarCropRect(
            left = (centerX - visible / 2f).coerceIn(0f, maxLeft),
            top = (centerY - visible / 2f).coerceIn(0f, maxTop),
            size = visible,
        )
    }

    companion object {
        const val MIN_ZOOM: Float = 1f
        const val MAX_ZOOM: Float = 4f
    }
}
