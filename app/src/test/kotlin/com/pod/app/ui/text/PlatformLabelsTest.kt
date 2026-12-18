package com.pod.app.ui.text

import com.pod.app.feature.podsystem.PodSystemCopy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** F10：平台标签/设备名兜底单一来源（PlatformLabels）。 */
class PlatformLabelsTest {
    @Test
    fun platformLabelsCoverKnownBlankAndUnknown() {
        assertEquals("未知平台", PlatformLabels.platformLabel(null).resolveForTest())
        assertEquals("未知平台", PlatformLabels.platformLabel("  ").resolveForTest())
        assertEquals("Windows", PlatformLabels.platformLabel(" Windows ").resolveForTest())
        assertEquals("Android", PlatformLabels.platformLabel("android").resolveForTest())
        assertEquals("iOS", PlatformLabels.platformLabel("ios").resolveForTest())
        assertEquals("macOS", PlatformLabels.platformLabel("macos").resolveForTest())
        assertEquals("Linux", PlatformLabels.platformLabel("linux").resolveForTest())
        val unknown = PlatformLabels.platformLabel("plan9")
        assertIs<UiMessage.Raw>(unknown)
        assertEquals("plan9", unknown.text)
    }

    @Test
    fun deviceDisplayNameFallsBackAndTrims() {
        assertEquals("未命名设备", PlatformLabels.deviceDisplayName(null).resolveForTest())
        assertEquals("未命名设备", PlatformLabels.deviceDisplayName("   ").resolveForTest())
        val name = PlatformLabels.deviceDisplayName("  iPad Air  ")
        assertIs<UiMessage.Raw>(name)
        assertEquals("iPad Air", name.text)
    }

    @Test
    fun podSystemCopyDelegatesToPlatformLabels() {
        for (platform in listOf(null, "", "windows", "android", "ios", "macos", "linux", "plan9")) {
            assertEquals(PlatformLabels.platformLabel(platform), PodSystemCopy.platformLabel(platform))
        }
    }
}
