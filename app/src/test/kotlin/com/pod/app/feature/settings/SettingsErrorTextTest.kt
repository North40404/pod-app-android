package com.pod.app.feature.settings

import com.pod.app.R
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 设置页错误映射补充（lead 要求）：`CoreFailure.Local` 按 [LocalFailureKind] 分支，
 * 不再一律「本地数据异常，请重启应用后重试」。
 */
class SettingsErrorTextTest {

    @Test
    fun `local failures map by kind`() {
        assertEquals(
            uiText(R.string.auth_error_local_crypto).resolveForTest(),
            CoreFailure.Local(LocalFailureKind.CRYPTO, "keystore invalidated")
                .toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            uiText(R.string.auth_error_local_config).resolveForTest(),
            CoreFailure.Local(LocalFailureKind.CONFIG, "bad base url")
                .toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            uiText(R.string.settings_error_local).resolveForTest(),
            CoreFailure.Local(LocalFailureKind.STORAGE, "disk full")
                .toSettingsMessage()?.resolveForTest(),
        )
    }

    @Test
    fun `purge protocol codes map to local error resources`() {
        assertEquals(
            "该设备尚未被吊销，不能删除",
            protocolFailure(CoreErrorCodes.DEVICE_NOT_REVOKED)
                .toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            "不能删除当前设备",
            protocolFailure(CoreErrorCodes.CANNOT_PURGE_CURRENT_DEVICE)
                .toSettingsMessage()?.resolveForTest(),
        )
        // 既有设备错误码保持原映射。
        assertEquals(
            "该设备不存在或已被移除",
            protocolFailure(CoreErrorCodes.DEVICE_NOT_FOUND)
                .toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            "该设备已被吊销",
            protocolFailure(CoreErrorCodes.DEVICE_REVOKED)
                .toSettingsMessage()?.resolveForTest(),
        )
        // 未知 code 仍走默认分支，不展示服务端原文。
        val unknown = protocolFailure("some_purge_code", serverMessage = "server raw text")
            .toSettingsMessage()?.resolveForTest()
        assertEquals("操作失败，请稍后重试（some_purge_code）", unknown)
        assertFalse(unknown.orEmpty().contains("server raw text"))
    }

    @Test
    fun `trusted device title and purge copy come from string resources`() {
        // 名词统一「信任设备」；「待批准请求」保持单列标题。
        assertEquals("信任设备", uiText(R.string.settings_devices_title).resolveForTest())
        assertEquals(
            "账号与信任设备",
            uiText(R.string.settings_section_account_devices).resolveForTest(),
        )
        assertEquals("待批准请求", uiText(R.string.settings_pending_title).resolveForTest())
        assertEquals("删除已吊销设备", uiText(R.string.settings_device_purge).resolveForTest())
        assertEquals("删除中…", uiText(R.string.settings_device_purging).resolveForTest())
        assertEquals(
            "已删除已吊销设备记录：旧手机",
            uiText(R.string.settings_purge_notice, UiMessage.Raw("旧手机")).resolveForTest(),
        )

        val message = uiText(R.string.settings_purge_dialog_message, UiMessage.Raw("旧手机"))
            .resolveForTest()
        assertTrue(message.contains("旧手机"), "确认文案应带设备名：$message")
        assertTrue(message.contains("永久删除"), "应说明永久删除：$message")
        assertTrue(
            message.contains("记录") && message.contains("凭证"),
            "应说明删除记录和凭证：$message",
        )
        assertTrue(
            message.contains("历史消息") && message.contains("保留"),
            "应说明历史消息保留：$message",
        )
        assertTrue(message.contains("当前设备不可删除"), "应说明当前设备不可删除：$message")
        assertFalse(
            message.contains("确认码") || message.contains("数字"),
            "删除已吊销设备是普通确认，不应要求输入数字：$message",
        )

        val hint = uiText(R.string.settings_devices_revoke_hint).resolveForTest()
        assertTrue(hint.contains("当前设备不可吊销或删除"), "应说明当前设备不可删除：$hint")
        assertTrue(hint.contains("历史消息"), "应说明历史消息保留：$hint")
    }

    @Test
    fun `device rename error code and visible copy come from string resources`() {
        assertEquals(
            "设备名需为 1–32 个字符，且不能包含控制字符",
            protocolFailure(CoreErrorCodes.INVALID_DEVICE_NAME)
                .toSettingsMessage()?.resolveForTest(),
        )
        assertFalse(
            protocolFailure(CoreErrorCodes.INVALID_DEVICE_NAME, serverMessage = "server raw text")
                .toSettingsMessage()?.resolveForTest().orEmpty().contains("server raw text"),
            "不得展示服务端原文",
        )
        assertEquals(
            "只能重命名当前设备",
            uiText(R.string.settings_error_rename_current_only).resolveForTest(),
        )
        assertEquals("重命名", uiText(R.string.settings_device_rename).resolveForTest())
        assertEquals("重命名设备", uiText(R.string.settings_rename_dialog_title).resolveForTest())
        assertEquals("设备名", uiText(R.string.settings_rename_field_label).resolveForTest())
        assertEquals(
            "1/32 字符",
            uiText(
                R.string.settings_rename_name_counter,
                1,
                DeviceNameRules.MAX_NAME_CHARS,
            ).resolveForTest(),
        )
        assertEquals(
            "设备已重命名为：新手机",
            uiText(R.string.settings_rename_notice, UiMessage.Raw("新手机")).resolveForTest(),
        )
        val message = uiText(R.string.settings_rename_dialog_message).resolveForTest()
        assertTrue(message.contains("仅可重命名当前设备"), "应说明只能改当前设备：$message")
        assertTrue(message.contains("服务端"), "应说明同步到服务端：$message")

        // 本地校验文案与服务端 invalid_device_name 映射同源（均为 1–32 字符口径）。
        assertEquals("设备名不能为空", DeviceNameRules.validateName("   ")?.resolveForTest())
        assertEquals(
            "设备名最多 32 个字符",
            DeviceNameRules.validateName("a".repeat(33))?.resolveForTest(),
        )
        assertEquals(
            "设备名不能包含控制字符",
            DeviceNameRules.validateName("a\u0001b")?.resolveForTest(),
        )
        assertNull(DeviceNameRules.validateName("  新手机  "))
        // 长度按 Unicode 码点（与 Go utf8.RuneCountInString 一致）：32 个 emoji 合法，
        // 虽然其 UTF-16 length 为 64。
        assertNull(DeviceNameRules.validateName("😀".repeat(32)))
        assertEquals(64, "😀".repeat(32).length)
        assertEquals(
            "设备名最多 32 个字符",
            DeviceNameRules.validateName("😀".repeat(33))?.resolveForTest(),
        )
    }

    private fun protocolFailure(
        code: String,
        serverMessage: String = "server says",
    ): CoreFailure.Protocol = CoreFailure.Protocol(
        code = code,
        httpStatus = 400,
        serverMessage = serverMessage,
        retryable = false,
    )
}
