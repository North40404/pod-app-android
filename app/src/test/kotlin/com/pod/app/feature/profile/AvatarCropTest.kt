package com.pod.app.feature.profile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AvatarCropTest {
    private fun assertClose(expected: Float, actual: Float) {
        assertEquals(expected, actual, 0.001f)
    }

    @Test
    fun landscapeImageCoversCircularViewportAndStartsCentered() {
        val crop = AvatarCropTransform(naturalWidth = 400, naturalHeight = 200, viewport = 200f)
        assertClose(1f, crop.baseScale)
        assertClose(1f, crop.scale)
        val rect = crop.cropRect()!!
        assertClose(100f, rect.left)
        assertClose(0f, rect.top)
        assertClose(200f, rect.size)
    }

    @Test
    fun dragClampsOffsetAndConvertsBackToSourceRect() {
        val crop = AvatarCropTransform(400, 200, viewport = 200f)
        val dragged = crop.movedBy(1_000f, 1_000f)
        assertClose(100f, dragged.offsetX)
        assertClose(0f, dragged.offsetY)
        val rect = dragged.cropRect()!!
        assertClose(0f, rect.left)
        assertClose(0f, rect.top)
        assertClose(200f, rect.size)
    }

    @Test
    fun zoomIsClampedToWebRangeAndUsesVisibleCenter() {
        val crop = AvatarCropTransform(400, 200, viewport = 200f)
        val zoomed = crop.zoomedTo(2f)
        assertClose(2f, zoomed.zoom)
        assertClose(2f, zoomed.scale)
        val rect = zoomed.cropRect()!!
        assertClose(150f, rect.left)
        assertClose(50f, rect.top)
        assertClose(100f, rect.size)

        assertClose(4f, crop.zoomedTo(99f).zoom)
        assertClose(1f, crop.zoomedTo(-5f).zoom)

        val extreme = zoomed.movedBy(-99_999f, 99_999f)
        assertClose(-300f, extreme.offsetX)
        assertClose(100f, extreme.offsetY)
        val extremeRect = extreme.cropRect()!!
        assertClose(300f, extremeRect.left)
        assertClose(0f, extremeRect.top)
        assertClose(100f, extremeRect.size)
    }

    @Test
    fun portraitUsesVerticalCenteredSquareAndInvalidDimensionsHaveNoCrop() {
        val portrait = AvatarCropTransform(200, 400, viewport = 200f)
        val rect = portrait.cropRect()!!
        assertClose(0f, rect.left)
        assertClose(100f, rect.top)
        assertClose(200f, rect.size)

        assertNull(AvatarCropTransform(0, 200, 200f).cropRect())
        assertNull(AvatarCropTransform(200, 200, 0f).cropRect())
    }
}
