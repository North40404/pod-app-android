package com.pod.app.bridge

/**
 * F07：设备请求（新设备入网 / 批准列表 / Pod 系统）的状态 wire 值唯一来源。
 *
 * 归一化口径：先 trim，再忽略 ASCII 大小写匹配；未知/空值返回 null（调用方保留原文显示）。
 */
enum class DeviceRequestState(val wire: String) {
    PENDING("pending"),
    APPROVED("approved"),
    REJECTED("rejected"),
    EXPIRED("expired"),
    INVALIDATED("invalidated"),
    ;

    companion object {
        fun fromWire(raw: String?): DeviceRequestState? {
            val trimmed = raw?.trim() ?: return null
            return entries.firstOrNull { it.wire.equals(trimmed, ignoreCase = true) }
        }

        fun isPending(raw: String?): Boolean = fromWire(raw) == PENDING
    }
}
