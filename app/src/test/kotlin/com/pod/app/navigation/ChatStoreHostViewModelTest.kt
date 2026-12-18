package com.pod.app.navigation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** AND-06：会话级 ViewModelStore owner 必须跨配置重建存活，只有关闭/切会话才清空。 */
class ChatStoreHostViewModelTest {

    private class ProbeViewModel : ViewModel() {
        var value: Int = 0
        var cleared: Boolean = false
        override fun onCleared() {
            cleared = true
        }
    }

    private val factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = ProbeViewModel() as T
    }

    private fun probe(owner: ViewModelStoreOwner): ProbeViewModel =
        ViewModelProvider(owner, factory)[ProbeViewModel::class.java]

    @Test
    fun sameConversationOwnerReusesViewModelAcrossCompositionRecreation() {
        val host = ChatStoreHostViewModel()
        val firstOwner = host.ownerFor("c1")
        val first = probe(firstOwner).apply { value = 7 }

        // 旋转：MainShell 组合重建，但同一个 Activity ViewModel host 再取 c1 → 同 owner/同 VM。
        val secondOwner = host.ownerFor("c1")
        val second = probe(secondOwner)

        assertSame(firstOwner, secondOwner)
        assertSame(first, second)
        assertFalse(first.cleared, "配置变更不得 clear 会话 ViewModel")
        assertTrue(second.value == 7)
    }

    @Test
    fun closingConversationClearsItsViewModelAndNextOwnerIsFresh() {
        val host = ChatStoreHostViewModel()
        val firstOwner = host.ownerFor("c1")
        val first = probe(firstOwner)

        host.closeCurrent()
        assertTrue(first.cleared, "关闭会话必须清理 Chat/Attachment ViewModel")
        val nextOwner = host.ownerFor("c1")
        assertNotSame(firstOwner, nextOwner)
        assertNotSame(first, probe(nextOwner))
    }

    @Test
    fun switchingConversationClearsPreviousOwner() {
        val host = ChatStoreHostViewModel()
        val firstOwner = host.ownerFor("c1")
        val first = probe(firstOwner)

        val secondOwner = host.ownerFor("c2")
        val second = probe(secondOwner)

        assertTrue(first.cleared, "切会话必须清掉前一个会话的附件传输/reader")
        assertNotSame(firstOwner, secondOwner)
        assertNotSame(first, second)
    }
}
