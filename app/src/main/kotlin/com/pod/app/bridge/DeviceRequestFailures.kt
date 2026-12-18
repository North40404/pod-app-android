package com.pod.app.bridge

/**
 * F05：设备请求「已结束」协议错误码的共享分类。
 *
 * - [isResolved]：请求已有终态（404 device_request_not_found / 409 device_request_already_resolved）。
 *   入网轮询应停止；批准/拒绝也视为 stale。
 * - [isNotPending]：409 request_not_pending。设置页/Pod 系统视为 stale，但入网轮询的 `complete`
 *   遇到它要恢复轮询，不是终态，因此单独暴露。
 * - [isStale]：上面两者之和；只用于「重新拉取对账 / 请求已不在待批准」的提示路径。
 */
object DeviceRequestFailures {
    fun isResolved(failure: CoreFailure): Boolean {
        val code = (failure as? CoreFailure.Protocol)?.code ?: return false
        return code == CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND ||
            code == CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED
    }

    fun isNotPending(failure: CoreFailure): Boolean =
        failure is CoreFailure.Protocol && failure.code == CoreErrorCodes.REQUEST_NOT_PENDING

    fun isStale(failure: CoreFailure): Boolean = isResolved(failure) || isNotPending(failure)
}
