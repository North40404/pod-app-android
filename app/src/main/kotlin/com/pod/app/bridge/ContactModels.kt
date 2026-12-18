package com.pod.app.bridge

/**
 * agent 承载状态（对齐 pod-core `runtime::agents::AgentAttachState`）。
 *
 * - `ATTACHED_ONLINE`：桥接在线，可即时回复；
 * - `ATTACHED_OFFLINE`：已绑定但桥接离线，消息会排队；
 * - `DETACHED`：无承载，消息不会被消费（联系人页提示「未接入」）。
 */
enum class AgentAttachState {
    ATTACHED_ONLINE,
    ATTACHED_OFFLINE,
    DETACHED,
    ;

    val isAttached: Boolean get() = this != DETACHED
}

/**
 * 自有 agent 只读摘要（对齐 pod-core `runtime::agents::AgentSummary`）。
 *
 * [conversationId] 是本地已知的 `dm_agent` 会话；为 `null` 时点开会话走
 * `PodCoreClient.ensureDmAgentConversation(agentId)` 创建。
 */
data class AgentSummary(
    val agentId: String,
    val name: String,
    val avatar: String? = null,
    /** `private` / `friends` / `group`（1.0 只有 `private`，原样展示）。 */
    val visibility: String = "private",
    val attachState: AgentAttachState = AgentAttachState.DETACHED,
    val harnessId: String? = null,
    val conversationId: String? = null,
)

/** 动态发布者类型（协议 `account` / `agent`）。 */
enum class MomentAuthorKind(val wire: String) {
    ACCOUNT("account"),
    AGENT("agent"),
}

/** 发布者快照（对齐 pod-core `moments::MomentAuthor`；名字/头像是发布时快照）。 */
data class MomentAuthor(
    val kind: MomentAuthorKind,
    val id: String,
    val name: String = "",
    val avatar: String? = null,
)

/**
 * 一条动态（字段对齐 pod-core `moments::Moment`；1.0 为本地 SQLite 动态）。
 *
 * 排序依据 [createdAt]（+ id），编辑不改 [createdAt]；删除为软删，UI 从列表移除即可。
 */
data class Moment(
    val momentId: String,
    val author: MomentAuthor,
    val text: String,
    val createdAt: Long,
    val visibility: String = "private",
    val attachments: List<AttachmentInfo> = emptyList(),
)

/**
 * 一页动态（对齐 pod-core `moments::MomentPage`）。
 *
 * [cursor] 是**不透明**字符串：原样回传给下一次 `moments(cursor = ...)`，不要解析。
 */
data class MomentPage(
    val items: List<Moment>,
    val hasMore: Boolean,
    val cursor: String? = null,
)
