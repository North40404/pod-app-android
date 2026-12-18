package com.pod.app.feature.conversations

import com.pod.app.bridge.Message
import com.pod.app.bridge.MessagePage
import com.pod.app.bridge.MessageState

/**
 * 聊天消息窗口的纯逻辑：幂等合并、排序、分页边界。
 *
 * 无协程 / 无 Compose / 无 Android 依赖，JVM 单测直接覆盖（`ChatMessageLogicTest`）。
 *
 * 不变量（`docs/pod-app-android/02-UI与页面.md` §3、`tmp/.../bridge-usage.md` §4.7/§4.8）：
 * 1. 身份键用 [Message.listKey]（`messageId ?: clientMsgId ?: rowId`）；乐观行结算后
 *    `clientMsgId` 保留、`messageId` 由空变有，所以**合并必须同时看 messageId 与 clientMsgId**，
 *    只按 messageId 会把同一行当两条。
 * 2. 顺序：已确认（`seq > 0`）按 `seq` 升序；乐观行（`seq <= 0`）排在末尾并保持本地创建顺序。
 * 3. 事件可能补发/乱序（`replay`）：已 `SYNCED` 的行不允许被 `PENDING` 覆盖（否则会闪一下
 *    「发送中」）；`ABANDONED` 是终止态，不再变化。
 * 4. 前插分页只做「合并 + 去重」，重复页/重叠页不会产生重复行。
 */
object ChatMessageLogic {

    /**
     * 窗口排序：已确认按 `seq` 升序，乐观行按 `rowId` 升序排在末尾。
     *
     * 乐观行的 `rowId` 由调用方分配（聊天页用递减的临时负数 id），排序保持发送顺序。
     */
    fun sortWindow(messages: List<Message>): List<Message> = messages.sortedWith(
        compareBy<Message>({ if (it.seq > 0L) 0 else 1 }, { if (it.seq > 0L) it.seq else it.rowId })
    )

    /**
     * 单条消息合并（`MessageAppended` / `MessageUpdated` / 发送返回值都走这里）。
     *
     * FLOW-PERF-07：窗口增量有序合并——不再 `toMutableList` + `sortedWith` 全量排序，也
     * 不再对每条已确认消息 `indexOfFirst` 全表扫描：
     * - 已确认（seq>0）incoming 先在 confirmed 区的 seq 等值段**二分**查找同行；
     * - 乐观行（seq<=0）只在末尾 pending 段找人；带 clientMsgId 时按 clientMsgId 查。
     * 未命中时按窗口排序键二分找插入点（稳定插入：在键相等元素之后，等价于旧
     * `append + sortedWith` 的稳定排序）；命中时同位置替换，排序键变了（pending→synced）
     * 才 remove+有序插入。乐观/结算/状态前进规则 [canReplace] 与 `isSameRow` 完全不变。
     *
     * 前提：`current` 已按 [sortWindow] 的顺序（confirmed seq ASC 在前，pending rowId ASC
     * 在后）——每次 merge 的输出都保持该不变量。
     */
    fun mergeMessage(current: List<Message>, incoming: Message): List<Message> {
        if (current.isEmpty()) return listOf(incoming)
        val index = findSameRowIndex(current, incoming)
        if (index < 0) {
            val at = insertionIndex(current, incoming)
            val out = ArrayList<Message>(current.size + 1)
            out.addAll(current)
            out.add(at, incoming)
            return out
        }
        val existing = current[index]
        if (!canReplace(existing.state, incoming.state)) return current
        val merged = incoming.copy(
            messageId = incoming.messageId ?: existing.messageId,
            clientMsgId = incoming.clientMsgId ?: existing.clientMsgId,
        )
        if (merged.seq == existing.seq && merged.rowId == existing.rowId) {
            // 典型 MessageUpdated（文本/状态同 seq）/PENDING→PENDING 回显：同位置替换。
            val out = current.toMutableList()
            out[index] = merged
            return out
        }
        // 排序键变了（PENDING seq=0 → SYNCED seq=N 的结算）：移出旧位，按序插回新位。
        val out = current.toMutableList()
        out.removeAt(index)
        out.add(insertionIndex(out, merged), merged)
        return out
    }

    /** 与 [sortWindow] 等价的排序比较（confirmed 组在前按 seq；pending 组按 rowId）。 */
    private fun compareOrder(a: Message, b: Message): Int {
        val aConfirmed = a.seq > 0L
        val bConfirmed = b.seq > 0L
        if (aConfirmed != bConfirmed) return if (aConfirmed) -1 else 1
        return if (aConfirmed) a.seq.compareTo(b.seq) else a.rowId.compareTo(b.rowId)
    }

    /** confirmed 区末尾（首个 seq<=0 的下标）：窗口不变量下 confirmed 是前缀。 */
    private fun confirmedEnd(messages: List<Message>): Int {
        var lo = 0
        var hi = messages.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (messages[mid].seq > 0L) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** 稳定有序插入点（键相等时放在已有元素之后，等价旧 append+sortedWith）。 */
    private fun insertionIndex(messages: List<Message>, incoming: Message): Int {
        var lo = 0
        var hi = messages.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (compareOrder(messages[mid], incoming) <= 0) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /**
     * 查找 incoming 对应的已有行（`isSameRow` 语义），命中返回下标，否则 -1。
     *
     * 热路径（别人/agent 的已确认新消息：seq>0 且无 clientMsgId）：只在 confirmed 区的
     * seq 等值段二分定位并比较，O(log n)；不再全表 indexOfFirst。
     * 带 clientMsgId 的己方消息（乐观回显/结算）先在 pending 末尾段按 clientMsgId 找，
     * 未命中再看 confirmed 段的同 clientMsgId（回放/重放）。pending incoming 的
     * clientMsgId/rowId 匹配回退到既有 isSameRow 扫描（发送/重试低频）。
     */
    private fun findSameRowIndex(current: List<Message>, incoming: Message): Int {
        val end = confirmedEnd(current)
        if (incoming.seq > 0L) {
            var lo = 0
            var hi = end
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (current[mid].seq < incoming.seq) lo = mid + 1 else hi = mid
            }
            var i = lo
            while (i < end && current[i].seq == incoming.seq) {
                if (isSameRow(current[i], incoming)) return i
                i += 1
            }
            val clientMsgId = incoming.clientMsgId ?: return -1
            for (j in current.size - 1 downTo end) {
                if (current[j].clientMsgId == clientMsgId) return j
            }
            for (j in 0 until end) {
                if (current[j].clientMsgId == clientMsgId) return j
            }
            // 极少数兜底（如回放里 messageId 在不同 seq 段）：保持旧 isSameRow 全语义。
            return current.indexOfFirst { isSameRow(it, incoming) }
        }
        val clientMsgId = incoming.clientMsgId
        if (clientMsgId != null) {
            for (j in current.indices.reversed()) {
                if (current[j].clientMsgId == clientMsgId) return j
            }
        }
        return current.indexOfFirst { isSameRow(it, incoming) }
    }

    /** 一页消息合并（首屏 `messagesLatest` / 上滑 `messagesBefore`），按 key 去重后重排。 */
    fun mergePage(current: List<Message>, page: MessagePage): List<Message> {
        val merged = current.toMutableList()
        for (incoming in page.messages) {
            mergeInto(merged, incoming)
        }
        return sortWindow(merged)
    }

    /** 窗口内最小已确认 `seq`（下一次 `messagesBefore(beforeSeq=...)` 的锚点；无已确认消息为 null）。 */
    fun headSeq(messages: List<Message>): Long? =
        messages.asSequence().filter { it.seq > 0L }.minOfOrNull { it.seq }

    /** 窗口内最大已确认 `seq`（`markRead` 用）。 */
    fun maxConfirmedSeq(messages: List<Message>): Long =
        messages.asSequence().filter { it.seq > 0L }.maxOfOrNull { it.seq } ?: 0L

    /**
     * 是否还能上滑加载更早：`hasMore` 由 core 给出，`headSeq == 1` 表示已到本地最早
     * （`messagesBefore` 要求 `beforeSeq >= 1`，传 1 是无效请求）。
     */
    fun canLoadOlder(hasMore: Boolean, headSeq: Long?): Boolean =
        hasMore && headSeq != null && headSeq > 1L

    /**
     * 两个快照是否表示同一行（`existing` 可能还是本地乐观行，`incoming` 可能已结算）。
     */
    fun isSameRow(existing: Message, incoming: Message): Boolean {
        if (existing.rowId == incoming.rowId) return true
        val existingMessageId = existing.messageId
        val incomingMessageId = incoming.messageId
        if (existingMessageId != null && incomingMessageId != null && existingMessageId == incomingMessageId) {
            return true
        }
        val existingClientMsgId = existing.clientMsgId
        val incomingClientMsgId = incoming.clientMsgId
        return existingClientMsgId != null && existingClientMsgId == incomingClientMsgId
    }

    private fun mergeInto(acc: MutableList<Message>, incoming: Message) {
        val index = acc.indexOfFirst { isSameRow(it, incoming) }
        if (index < 0) {
            acc += incoming
            return
        }
        val existing = acc[index]
        if (!canReplace(existing.state, incoming.state)) return
        acc[index] = incoming.copy(
            messageId = incoming.messageId ?: existing.messageId,
            clientMsgId = incoming.clientMsgId ?: existing.clientMsgId,
        )
    }

    /**
     * 状态只能前进：`SYNCED` 不回退到 `PENDING/FAILED`；`ABANDONED` 不再变化。
     * `FAILED → PENDING`（重试）与 `FAILED → SYNCED`（重试成功）允许。
     */
    private fun canReplace(existing: MessageState, incoming: MessageState): Boolean = when (existing) {
        MessageState.ABANDONED -> false
        MessageState.SYNCED -> incoming == MessageState.SYNCED
        MessageState.PENDING, MessageState.FAILED -> true
    }
}
