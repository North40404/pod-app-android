package com.pod.app.feature.profile

import com.pod.app.ui.text.resolveForTest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileRulesTest {
    @Test
    fun nicknameRulesTrimAndCountUnicodeCodePoints() {
        assertEquals("新昵称", ProfileRules.normalizeNickname("  新昵称  "))
        assertEquals("昵称不能为空", ProfileRules.validateNickname("   ")?.resolveForTest())
        assertNull(ProfileRules.validateNickname("a".repeat(32)))
        assertTrue(ProfileRules.validateNickname("a".repeat(33)) != null)
        assertTrue(ProfileRules.validateNickname("😀".repeat(32)) == null)
        assertTrue(ProfileRules.validateNickname("😀".repeat(33)) != null)
        assertTrue(ProfileRules.validateNickname("a\u0001b") != null)
        assertTrue(ProfileRules.validateNickname("a".repeat(33))?.resolveForTest()?.contains("32") == true)
    }

    @Test
    fun avatarDataUrlParsesBase64AndRejectsNonImage() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val url = AvatarDataUrl.JPEG_PREFIX + Base64.getEncoder().encodeToString(bytes)

        assertTrue(AvatarDataUrl.isDataImageUrl(url))
        assertEquals(bytes.toList(), AvatarDataUrl.decodeBytes(url)?.toList())

        assertFalse(AvatarDataUrl.isDataImageUrl(null))
        assertFalse(AvatarDataUrl.isDataImageUrl(""))
        assertFalse(AvatarDataUrl.isDataImageUrl("🤖"))
        assertFalse(AvatarDataUrl.isDataImageUrl("data:text/plain;base64,SGk="))
        assertFalse(AvatarDataUrl.isDataImageUrl("data:image/png;base64,"))
        assertNull(AvatarDataUrl.decodeBytes("data:image/png;base64,%%%"))
        assertNull(AvatarDataUrl.decodeBytes(null))
    }

    @Test
    fun avatarDataUrlNeverExceedsServerByteLimit() {
        val within = AvatarDataUrl.JPEG_PREFIX + "a".repeat(AvatarDataUrl.MAX_BYTES - AvatarDataUrl.JPEG_PREFIX.length)
        val over = within + "a"

        assertTrue(ProfileRules.isWithinAvatarLimit(within))
        assertFalse(ProfileRules.isWithinAvatarLimit(over))
    }

    @Test
    fun avatarCodecOutputContractMatchesSpec() {
        assertEquals(128, AvatarImageCodec.OUTPUT_SIZE)
        assertEquals(85, AvatarImageCodec.INITIAL_QUALITY)
        assertEquals(65535, AvatarDataUrl.MAX_BYTES)
        assertTrue(AvatarDataUrl.JPEG_PREFIX.startsWith("data:image/jpeg;base64,"))
    }

    @Test
    fun avatarFallbackInitialUsesWholeUnicodeCodePoint() {
        assertEquals("小", AvatarDataUrl.initial("  小明"))
        assertEquals("🚀", AvatarDataUrl.initial("🚀abc"))
        assertEquals("?", AvatarDataUrl.initial(""))
        assertEquals("?", AvatarDataUrl.initial(null))
    }
}
