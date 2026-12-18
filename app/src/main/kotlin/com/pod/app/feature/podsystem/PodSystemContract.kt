package com.pod.app.feature.podsystem

import com.pod.app.ui.text.PlatformLabels

import com.pod.app.bridge.DeviceRequestState

/**
 * 「Pod系统」本地合成会话与设备请求事件的稳定常量（纯 Kotlin，JVM 单测可直接引用）。
 *
 * 定位（M4 契约 §4.2）：Pod系统是**本地合成、只读、普通会话**——不写入服务端
 * `conversations` / `messages`，不置顶，按普通会话的最后活动时间参与排序。
 * 会话 id 是客户端保留的合成 id（`pod_system`），不会与 core 生成的 `c{n}` 会话冲突；
 * 通知点击（`EXTRA_OPEN_CONVERSATION_ID=pod_system`）沿用既有会话深链，由 `MainShell`
 * 在进入聊天覆盖层前分支到 [PodSystemScreen][com.pod.app.feature.podsystem.PodSystemScreen]。
 */
object PodSystemContract {
    /** 合成会话 id（通知标签/深链 extra/`activeConversationId` 抑制判定共用）。 */
    const val CONVERSATION_ID: String = "pod_system"

    /** 会话标题/发送者名（**无空格**；用户已确认固定叫「Pod系统」，不再叫「服务器」）。 */
    const val TITLE: String = "Pod系统"

    /** 发送者身份（官方系统身份）；展示层固定显示该名字。 */
    const val SENDER_NAME: String = "Pod系统"

    /** 无任何系统通知时的会话预览/详情空态文案。 */
    const val EMPTY_PREVIEW: String = "暂无系统通知"

    /** 未携带设备名时的展示兜底（与 `strings_podsystem.xml` 的 `pod_system_unknown_device` 一致）。 */
    const val UNKNOWN_DEVICE: String = PlatformLabels.UNKNOWN_DEVICE_NAME

    // ---- `CoreEvent.DeviceRequest.event` 线上串 ----
    const val EVENT_CREATED: String = "created"
    const val EVENT_RESOLVED: String = "resolved"

    // ---- `CoreEvent.DeviceRequest.state` 线上串（F07 统一来自 bridge.DeviceRequestState） ----
    val STATE_PENDING: String = DeviceRequestState.PENDING.wire
    val STATE_APPROVED: String = DeviceRequestState.APPROVED.wire
    val STATE_REJECTED: String = DeviceRequestState.REJECTED.wire
    val STATE_EXPIRED: String = DeviceRequestState.EXPIRED.wire
    val STATE_INVALIDATED: String = DeviceRequestState.INVALIDATED.wire

    /**
     * 客户端本地合成的终态：本地曾见过 pending 的记录在 `pendingRequests()` 重建时已不在服务端
     * 待批准列表里（可能被其它设备批准/拒绝/清理），但我们拿不到具体终态 → 统一显示「已结束」。
     */
    const val STATE_ENDED: String = "ended"

    /** 该会话 id 是否为本地合成的 Pod系统 会话。 */
    fun isPodSystemConversation(conversationId: String?): Boolean =
        conversationId == CONVERSATION_ID

    /** 状态串是否为「待批准」（大小写/首尾空白不敏感；未知取值返回 false）。 */
    fun isPending(state: String?): Boolean = DeviceRequestState.isPending(state)
}
