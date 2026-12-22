package com.pod.app.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Android 网络恢复信号：注册 default network callback，只把 onAvailable 转成事件。
 *
 * - 该权限在 AndroidManifest 已声明（ACCESS_NETWORK_STATE）；onAvailable 在主线程回调。
 * - 注册时若当前网络已可用会立刻收到一次 onAvailable；调用方（AutoLoginRecoveryController）
 *   在没有失败态时忽略它，state 不会因此陷入重试循环。
 * - collector 结束后 unregister；注册失败静默结束（不阻塞启动/不崩溃）。
 */
internal class AndroidNetworkAvailability(context: Context) {
    private val appContext = context.applicationContext

    fun availableEvents(): Flow<Unit> = callbackFlow {
        val manager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (manager == null) {
            close()
            return@callbackFlow
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(Unit)
            }
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
        } catch (_: RuntimeException) {
            close()
            return@callbackFlow
        }
        awaitClose {
            runCatching { manager.unregisterNetworkCallback(callback) }
        }
    }
}
