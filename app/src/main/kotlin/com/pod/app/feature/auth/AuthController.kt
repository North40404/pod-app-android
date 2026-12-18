package com.pod.app.feature.auth

import com.pod.app.R
import com.pod.app.bridge.AuthSession
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.DeviceRequestFailures
import com.pod.app.bridge.LoginResult
import com.pod.app.bridge.NewDeviceEnrollment
import com.pod.app.bridge.NewDeviceEnrollmentState
import com.pod.app.bridge.PendingRequest
import com.pod.app.bridge.PodCoreClient
import com.pod.app.platform.AppPrefs
import com.pod.app.platform.InMemoryAppPrefs
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText
import java.security.SecureRandom
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 登录前流程（登录 / 注册 / 找回 / 新设备等待批准）的全部业务逻辑。
 *
 * # 职责边界
 *
 * - 所有 [PodCoreClient] 调用都在构造时注入的 [scope] 里执行（生产用 `viewModelScope`，
 *   单测用 `CoroutineScope(Dispatchers.Unconfined)`），**Compose 不在 composition 里调 FFI**；
 * - 对外只暴露 [state]（`StateFlow<AuthUiState>`）与事件方法（编辑表单 / 提交 / 取消 / 返回）；
 * - 错误统一经 [authMessage] 映射成资源化文案（[UiMessage]）；不 `catch (Exception)` 静默，只处理 [CoreException]
 *   与取消；
 * - 恢复种子只在内存里存活到用户完成 6 位数字本地确认，确认后立即丢弃、绝不落盘/写日志。
 *
 * # 线程
 *
 * [scope] 需要是主线程/单线程上下文（生产 `viewModelScope`）。core 的 `suspend` 命令自带上报
 * 线程边界，本类不额外切线程；[state] 的写入都通过 [MutableStateFlow.update] 完成。
 *
 * # 设备名（M4 设备名规则）
 *
 * 设备名**不在认证表单里、不作为认证参数上传**：认证页（登录/注册/找回）只读展示本地缓存
 * `appPrefs.deviceName`（`null` → 平台默认名 `Pod移动端`；`""` 原样显示空），由 `AuthFlow` 解析后
 * 传入三页。本类只在 `wipe` 成功时清掉本地缓存（`appPrefs.setDeviceName(null)`）；登录同步刷新缓存
 * 由根路由在进入 `Authenticated` 后调用 `syncDeviceNameCache` 完成。
 *
 * # 登录自动转新设备入网（M4 §0.2）
 *
 * `login()` 遇到 `LoginResult.DeviceNotRegistered`（本机没有可用设备密钥）时不再只报错，而是
 * 自动调用 `beginNewDeviceEnrollment(accountId, password)` → 进入等待老设备批准页（指纹/设备名）；
 * 登录页没有独立的新设备入口/填表页。`LoginResult.PendingApproval` 仍保留为 Fake-only 兼容分支。
 *
 * # P0 恢复种子门禁 / 清空本机数据（M2）
 *
 * - `register`/`recover` 成功时 core 已 `sessionState=Authenticated`，但种子确认弹窗还没关；
 *   根路由在种子确认完成前保持 `AuthFlow`（见 `navigation.PodApp` 的 `shouldKeepAuthFlow`）。
 *   [consumeAuthenticatedAndReset] 一次性把会话交接给 `onAuthenticated` 并复位登录前状态；
 * - 登录/注册页提供「清空本机数据」二次确认入口（[requestWipeLocalData] / [wipeLocalData]），
 *   对应 D7：本机已绑定其他账号时 `register` 会返回 `NotReady`，而登录前进不了设置页。
 */
class AuthController(
    private val core: PodCoreClient,
    private val scope: CoroutineScope,
    /** 新设备入网轮询间隔（毫秒）；契约建议 2–5 秒，单测传 1–5ms。 */
    private val enrollmentPollIntervalMs: Long = DEFAULT_ENROLLMENT_POLL_INTERVAL_MS,
    /** 6 位确认数字生成器；单测注入固定值，生产用 [SeedConfirmCodes.next]。 */
    private val seedConfirmCodeGenerator: () -> String = { SeedConfirmCodes.next() },
    /**
     * App 级偏好（M4 设备名缓存）：`wipe` 成功时清掉本地设备名缓存。单测/预览默认
     * [InMemoryAppPrefs]；生产由 `AuthViewModel` 注入 `PodApp` 的 `AndroidAppPrefs`。
     */
    private val appPrefs: AppPrefs = InMemoryAppPrefs(),
) {

    private val _state = MutableStateFlow(AuthUiState())

    /** 登录前流程的唯一状态快照。 */
    val state: StateFlow<AuthUiState> = _state.asStateFlow()

    /**
     * 注册/找回成功、但用户还没确认抄写恢复种子时的会话（**已去掉种子**）。
     *
     * 只存在于本类内存字段里，确认后交给 `AuthFlow` 的 `onAuthenticated`；不写进
     * [AuthUiState]，避免种子残留。
     */
    private var pendingSession: AuthSession? = null

    private var enrollmentPollJob: Job? = null

    /**
     * `complete` 连续遇到 409 `request_not_pending` 的自动恢复次数（EX-4）。
     *
     * 最多自动恢复 [MAX_COMPLETE_NOT_PENDING_RESUMES] 次；再遇到就给阻塞错误 + 手动重试，
     * 避免「poll=approved ↔ complete=request_not_pending」无限自动循环。
     */
    private var completeNotPendingStreak: Int = 0

    // -----------------------------------------------------------------
    // 表单编辑（Compose → 事件 → 状态）
    // -----------------------------------------------------------------

    fun editServerUrl(value: String) = updateLogin { copy(serverUrl = value) }

    fun editAccountId(value: String) = updateLogin { copy(accountId = value) }

    fun editLoginPassword(value: String) = updateLogin { copy(password = value) }

    fun editRegisterPassword(value: String) = updateRegister { copy(password = value) }

    fun editRegisterNickname(value: String) = updateRegister { copy(nickname = value) }

    fun editRegisterInviteCode(value: String) = updateRegister { copy(inviteCode = value) }

    fun editRecoverySeed(value: String) = updateRecover { copy(recoverySeed = value) }

    fun editRecoverPassword(value: String) = updateRecover { copy(newPassword = value) }

    /** 清掉当前页面错误（用户开始修改输入时可选调用）。 */
    fun clearError() = _state.update { it.copy(errorText = null) }

    /** 清掉一次性提示（如复制成功）。 */
    fun clearNotice() = _state.update { it.copy(noticeText = null) }

    /** 展示一条一次性提示（如「恢复种子已复制」）。 */
    fun noteNotice(text: UiMessage) = _state.update { it.copy(noticeText = text) }

    // -----------------------------------------------------------------
    // 页面切换（不接 Navigation）
    // -----------------------------------------------------------------

    /** 回到登录页；会停掉入网轮询、清掉 pending/错误。 */
    fun showLogin() {
        cancelEnrollmentPolling()
        _state.update {
            it.copy(
                screen = AuthScreen.LOGIN,
                pendingApproval = null,
                submitting = false,
                errorText = null,
            )
        }
    }

    /** 进入注册页（服务器地址为空也可进入，页内可填写）。 */
    fun showRegister() = navigateTo(AuthScreen.REGISTER)

    /** 进入找回页（服务器地址为空也可进入，页内可填写）。 */
    fun showRecover() = navigateTo(AuthScreen.RECOVER)

    /**
     * 切到注册 / 找回页。
     *
     * **不要求服务器地址已填**（真机反馈：全新安装时登录页地址为空，点「注册新账号 / 用恢复种子找回」
     * 应能直接进入对应页面）。两页都提供可编辑的 [AuthServerUrlField]（绑定同一份
     * `state.login.serverUrl`），用户在页内填写后提交；空地址的「必填」校验保留在提交时
     * （`AuthFormRules`），不在这里拦截。
     *
     * 登录成功 / 清空本机数据后 [consumeAuthenticatedAndReset] / [wipeLocalData] 会整份复位状态；
     * 这里只切页并清 `errorText` / `noticeText`。
     */
    private fun navigateTo(screen: AuthScreen) {
        _state.update {
            it.copy(
                screen = screen,
                submitting = false,
                errorText = null,
                noticeText = null,
            )
        }
    }

    // -----------------------------------------------------------------
    // 登录
    // -----------------------------------------------------------------

    /** Compose 入口：在 [scope] 里发起登录，立即返回。 */
    fun submitLogin() {
        scope.launch { login() }
    }

    /**
     * 登录（可被单测直接 `suspend` 调用）。
     *
     * 顺序固定为：本地校验 → `configureServer` → `login`；`LoginResult` 三分支：
     * - `Authenticated`：回调登录；
     * - `DeviceNotRegistered`（本机没有可用设备密钥）：**自动发起新设备入网**（对齐桌面，M4 §0.2）——
     *   调 `beginNewDeviceEnrollment(accountId, password)` → 进入等待老设备批准页（展示指纹/设备名）
     *   → 由协程轮询；`begin` 失败仍 `fail(authMessage())`（留在登录页展示错误）；
     * - `PendingApproval`：Fake-only，切等待页。
     *
     * @return `true` 表示已登录或已进入等待批准（流程可继续）；`false` 表示本次失败。
     */
    suspend fun login(): Boolean {
        val snapshot = _state.value
        if (snapshot.submitting) return false
        val form = snapshot.login
        val serverUrl = form.serverUrl.trim()
        val accountId = AuthFormRules.normalizeAccountId(form.accountId)
        val password = form.password

        AuthFormRules.validateLogin(serverUrl, accountId, password)?.let { return fail(it) }

        _state.update { it.copy(submitting = true, errorText = null, noticeText = null) }
        return try {
            core.configureServer(serverUrl)
            when (val result = core.login(accountId, password)) {
                is LoginResult.Authenticated -> {
                    completeAuthentication(result.session)
                    true
                }

                LoginResult.DeviceNotRegistered -> {
                    // M4 §0.2：登录入口对齐桌面 —— 本机无可用设备密钥时自动发起新设备入网，
                    // 成功后进入「等待老设备批准」页；不再只弹错误、也没有独立的新设备入口。
                    startEnrollment(accountId = accountId, password = password)
                }

                is LoginResult.PendingApproval -> {
                    // Fake-only：真实 core 不产生 PendingApproval（FFI 契约 D5），保留兼容 Fake 与现有测试。
                    showLoginPendingApproval(result.request)
                    true
                }
            }
        } catch (e: CoreException) {
            fail(e.failure.authMessage())
        }
    }

    /**
     * 登录返回 `PendingApproval` 时进入等待页（**Fake-only**，真实 core 不产生；`pendingApproval`
     * 页面本身也用于真实的新设备自动入网等待，见 [startEnrollment]）。
     */
    private fun showLoginPendingApproval(request: PendingRequest) {
        _state.update {
            it.copy(
                submitting = false,
                errorText = null,
                screen = AuthScreen.NEW_DEVICE_PENDING,
                pendingApproval = PendingApprovalUi(
                    fingerprint = request.fingerprint,
                    deviceName = request.deviceName,
                    state = request.state.ifBlank { NewDeviceEnrollmentState.PENDING },
                    source = ApprovalSource.LOGIN,
                    requestId = request.requestId,
                    expiresAt = request.expiresAt,
                    polling = false,
                ),
            )
        }
    }

    /**
     * 等待页「重新检查」：重新走一次登录（老设备批准后 login 会返回 Authenticated）。
     *
     * 仅用于 Fake 的 `LoginResult.PendingApproval` 路径；真实新设备由 `poll` 自动推进。
     */
    fun recheckLoginApproval() {
        scope.launch { login() }
    }

    // -----------------------------------------------------------------
    // 注册
    // -----------------------------------------------------------------

    fun submitRegister() {
        scope.launch { register() }
    }

    /**
     * 注册账号（成功即已登录；返回的恢复种子经 [RecoverySeedPrompt] 一次性展示）。
     *
     * 邀请码可选：trim 后为空 → `null`（不上送空串）；非空 → trim 后原样传给 core。
     * 成功与密码一起清空；失败保留表单。
     *
     * @return `true` 表示注册成功并已弹出恢复种子确认。
     */
    suspend fun register(): Boolean {
        val snapshot = _state.value
        if (snapshot.submitting) return false
        val form = snapshot.register
        val serverUrl = snapshot.login.serverUrl.trim()
        val nickname = form.nickname.trim()
        val inviteCode = form.inviteCode.trim().ifEmpty { null }

        AuthFormRules.validateRegister(serverUrl, form.password, nickname)?.let { return fail(it) }

        _state.update { it.copy(submitting = true, errorText = null, noticeText = null) }
        return try {
            core.configureServer(serverUrl)
            val session = core.register(
                password = form.password,
                nickname = nickname.ifEmpty { null },
                inviteCode = inviteCode,
            )
            _state.update {
                it.copy(register = it.register.copy(password = "", inviteCode = ""))
            }
            applyIssuedRecoverySeed(session)
            true
        } catch (e: CoreException) {
            fail(e.failure.authMessage())
        }
    }

    // -----------------------------------------------------------------
    // 找回
    // -----------------------------------------------------------------

    fun submitRecover() {
        scope.launch { recover() }
    }

    /**
     * 用恢复种子找回账号（成功即已登录，并返回**新**恢复种子）。
     *
     * 失败时**保留表单**（用户不用重输），只在当前页展示映射后的中文错误。
     *
     * @return `true` 表示找回成功并已弹出新恢复种子确认。
     */
    suspend fun recover(): Boolean {
        val snapshot = _state.value
        if (snapshot.submitting) return false
        val form = snapshot.recover
        val serverUrl = snapshot.login.serverUrl.trim()
        val seed = AuthFormRules.normalizeRecoverySeed(form.recoverySeed)

        AuthFormRules.validateRecover(serverUrl, seed, form.newPassword)?.let { return fail(it) }

        _state.update { it.copy(submitting = true, errorText = null, noticeText = null) }
        return try {
            core.configureServer(serverUrl)
            val session = core.recover(recoverySeed = seed, newPassword = form.newPassword)
            _state.update {
                it.copy(recover = it.recover.copy(recoverySeed = "", newPassword = ""))
            }
            applyIssuedRecoverySeed(session)
            true
        } catch (e: CoreException) {
            fail(e.failure.authMessage())
        }
    }

    // -----------------------------------------------------------------
    // 一次性恢复种子
    // -----------------------------------------------------------------

    /**
     * 注册/找回成功后进入「恢复种子必须本地确认」状态。
     *
     * 把会话里的种子拆出来放进 [RecoverySeedPrompt]，会话本身去掉种子后暂存在 [pendingSession]；
     * 用户完成 6 位数字确认（[confirmRecoverySeed]）后才写 [AuthUiState.authenticated]。
     */
    private fun applyIssuedRecoverySeed(session: AuthSession) {
        // 展示统一为 26 字符大写（Fake 假种子本就大写；Real 映射层已 uppercase，这里再兜底一次）。
        val seed = session.recoverySeed?.trim()?.uppercase(Locale.ROOT)
        if (seed.isNullOrBlank()) {
            // bridge 契约要求 register/recover 一次性返回种子；缺失时不静默吞掉：先放行登录并提示。
            completeAuthentication(session)
            _state.update {
                it.copy(
                    errorText = uiText(R.string.auth_error_seed_missing),
                )
            }
            return
        }
        pendingSession = session.withoutRecoverySeed()
        _state.update {
            it.copy(
                submitting = false,
                errorText = null,
                noticeText = null,
                recoverySeedPrompt = RecoverySeedPrompt(
                    seed = seed,
                    confirmCode = seedConfirmCodeGenerator(),
                ),
            )
        }
    }

    /** 确认数字输入：只收数字，最多 [SEED_CONFIRM_CODE_LENGTH] 位。 */
    fun editSeedConfirmInput(value: String) {
        val digits = value.filter { it.isDigit() }.take(SEED_CONFIRM_CODE_LENGTH)
        _state.update { state ->
            val prompt = state.recoverySeedPrompt ?: return@update state
            state.copy(recoverySeedPrompt = prompt.copy(input = digits, inputError = null))
        }
    }

    /**
     * 本地 6 位数字确认（**只防误触，不是安全边界**）。
     *
     * 校验通过后：清空弹窗与种子 → 把不含种子的会话写入 [AuthUiState.authenticated]，
     * 由 `AuthFlow` 一次性回调 `onAuthenticated`。
     */
    fun confirmRecoverySeed() {
        val prompt = _state.value.recoverySeedPrompt ?: return
        if (prompt.input.length != SEED_CONFIRM_CODE_LENGTH || prompt.input != prompt.confirmCode) {
            _state.update {
                it.copy(
                    recoverySeedPrompt = prompt.copy(
                        inputError = uiText(R.string.auth_seed_confirm_mismatch),
                    ),
                )
            }
            return
        }
        val session = pendingSession
        if (session == null) {
            _state.update {
                it.copy(
                    recoverySeedPrompt = null,
                    errorText = uiText(R.string.auth_error_session_expired),
                )
            }
            return
        }
        pendingSession = null
        _state.update {
            it.copy(
                recoverySeedPrompt = null,
                errorText = null,
                noticeText = null,
                authenticated = session.withoutRecoverySeed(),
            )
        }
    }

    // -----------------------------------------------------------------
    // 新设备入网：begin → 指纹 → poll(2s) → complete
    // （M4 §0.2：登录 DeviceNotRegistered 自动进入本流程；没有独立填表入口）
    // -----------------------------------------------------------------

    /**
     * 发起新设备入网并进入等待批准页（`login` 的 `DeviceNotRegistered` 分支使用；服务器已配置）。
     *
     * 调 `beginNewDeviceEnrollment(accountId, password)`（无 deviceName：服务端按 platform 分配默认名，
     * 响应里的 `deviceName` 仅作展示）→ `applyEnrollment` → 切 `NEW_DEVICE_PENDING` → 启动轮询。
     * `begin` 失败（`CoreException`）：留在登录页并 `fail(authMessage())`，不进入等待页。
     *
     * @return `true` 表示已进入等待批准状态。
     */
    private suspend fun startEnrollment(accountId: String, password: String): Boolean {
        val enrollment = try {
            core.beginNewDeviceEnrollment(accountId, password)
        } catch (e: CoreException) {
            return fail(e.failure.authMessage())
        }
        applyEnrollment(enrollment)
        _state.update { it.copy(screen = AuthScreen.NEW_DEVICE_PENDING) }
        startEnrollmentPolling(enrollment.requestId)
        return true
    }

    /**
     * 等待页终态/阻塞错误后的「重新发起入网」（没有独立填表页，复用登录表单里保留的账号/密码/服务器）。
     *
     * 先停掉旧轮询并回登录页清掉旧 pending（`submitting` 期间登录页显示进度）；校验通过后
     * `configureServer` → `beginNewDeviceEnrollment(accountId, password)` → 再次进入等待页。
     * 校验失败或 `begin` 失败：留在登录页展示映射后的错误（登录表单保留，可修改后重新点「登录」）。
     */
    fun restartNewDeviceEnrollment() {
        scope.launch { restartEnrollment() }
    }

    private suspend fun restartEnrollment(): Boolean {
        val snapshot = _state.value
        if (snapshot.submitting) return false
        val form = snapshot.login
        val serverUrl = form.serverUrl.trim()
        val accountId = AuthFormRules.normalizeAccountId(form.accountId)
        val password = form.password

        cancelEnrollmentPolling()
        _state.update {
            it.copy(
                screen = AuthScreen.LOGIN,
                pendingApproval = null,
                submitting = false,
                errorText = null,
                noticeText = null,
            )
        }
        AuthFormRules.validateLogin(serverUrl, accountId, password)?.let { return fail(it) }

        _state.update { it.copy(submitting = true, errorText = null, noticeText = null) }
        return try {
            core.configureServer(serverUrl)
            startEnrollment(accountId = accountId, password = password)
        } catch (e: CoreException) {
            fail(e.failure.authMessage())
        }
    }

    /**
     * 轮询循环（在 [scope] 的协程里跑）：每 [enrollmentPollIntervalMs] 调一次
     * `pollNewDeviceEnrollment`。
     *
     * EX-4：只有 `pending` 才继续轮询；`approved` 进 `complete`；其它（`rejected` / `expired` /
     * `invalidated` / **未知 state**）全部停机并进入终态（未知 state 走 `terminalStateText` 的
     * 默认文案）；404/409 已结束错误也在这里停机进终态，不再自动重试。
     */
    suspend fun pollEnrollmentLoop(requestId: String) {
        while (currentCoroutineContext().isActive) {
            delay(enrollmentPollIntervalMs)
            val enrollment = try {
                core.pollNewDeviceEnrollment(requestId)
            } catch (e: CoreException) {
                if (!applyEnrollmentPollFailure(e.failure)) return
                continue
            }
            applyEnrollment(enrollment)
            when {
                enrollment.isApproved -> {
                    if (runCompleteEnrollment(requestId) == CompleteOutcome.DONE) return
                    // RESUME_POLLING：complete 返回 request_not_pending，已把状态置回 pending，继续轮询。
                }

                enrollment.isPending -> Unit // 继续等待老设备批准

                else -> return // rejected / expired / invalidated / 未知 state：终态停机
            }
        }
    }

    /**
     * 用户点「重试」：已批准（complete 失败但状态仍是 approved）则重试 complete；否则重启轮询。
     *
     * 终态（轮询到的 rejected/expired/invalidated/未知 state，或 404/409 已结束）不显示重试按钮
     * （见 [PendingApprovalUi.canRetry]），因此不会出现「已结束仍无限 Retry」。
     */
    fun retryEnrollmentCheck() {
        val pending = _state.value.pendingApproval ?: return
        val requestId = pending.requestId ?: return
        scope.launch {
            _state.update { state ->
                val current = state.pendingApproval ?: return@update state
                state.copy(pendingApproval = current.copy(errorText = null, message = null))
            }
            if (pending.isApproved) {
                if (runCompleteEnrollment(requestId) == CompleteOutcome.RESUME_POLLING) {
                    startEnrollmentPolling(requestId)
                }
            } else {
                startEnrollmentPolling(requestId)
            }
        }
    }

    /**
     * 老设备已批准后完成入网（成功即登录）。
     *
     * 保留公共入口供外部/测试直接调用；轮询循环与重试走 [runCompleteEnrollment] 以拿到是否需要
     * 恢复轮询的结果。
     */
    suspend fun completeEnrollment(requestId: String) {
        runCompleteEnrollment(requestId)
    }

    /**
     * `completeNewDeviceEnrollment` 的结果。
     *
     * - [DONE]：已登录 / 已进终态 / 已给出阻塞错误（调用方结束轮询）；
     * - [RESUME_POLLING]：服务端说 `request_not_pending`，状态已置回 `pending`，调用方继续轮询。
     */
    private enum class CompleteOutcome {
        DONE,
        RESUME_POLLING,
    }

    /**
     * 完成入网（EX-4 错误语义）。
     *
     * - 成功 → 登录（同 login 收尾）；
     * - 404 `device_request_not_found` / 409 `device_request_already_resolved` → 终态（不保留可循环
     *   的 Retry；409 尽量从 `details.reason` 还原 `rejected/expired/invalidated`）；
     * - 409 `request_not_pending` → 回到等待并恢复轮询（自动恢复次数有上限，见
     *   [handleCompleteNotPending]）；
     * - 其它错误（网络 / 5xx / …）→ 保留可重试的阻塞错误（状态仍是 approved，重试时再 complete）。
     */
    private suspend fun runCompleteEnrollment(requestId: String): CompleteOutcome {
        _state.update { state ->
            val current = state.pendingApproval ?: return@update state
            state.copy(
                pendingApproval = current.copy(
                    checking = true,
                    polling = false,
                    message = null,
                    errorText = null,
                ),
            )
        }
        return try {
            val session = core.completeNewDeviceEnrollment(requestId)
            completeNotPendingStreak = 0
            completeAuthentication(session)
            CompleteOutcome.DONE
        } catch (e: CoreException) {
            when {
                isEnrollmentResolved(e.failure) -> {
                    completeNotPendingStreak = 0
                    applyEnrollmentResolvedTerminal(e.failure)
                    CompleteOutcome.DONE
                }

                isEnrollmentRequestNotPending(e.failure) -> handleCompleteNotPending(e.failure)

                else -> {
                    completeNotPendingStreak = 0
                    _state.update { state ->
                        val current = state.pendingApproval ?: return@update state
                        state.copy(
                            pendingApproval = current.copy(
                                checking = false,
                                polling = false,
                                errorText = e.failure.authMessage(),
                            ),
                        )
                    }
                    CompleteOutcome.DONE
                }
            }
        }
    }

    /**
     * `complete` 返回 409 `request_not_pending`（服务端说还没批准 / 状态回退）：
     * 回到 `pending` 并恢复轮询（非阻塞提示「老设备还没有批准，请稍候再试。」）；
     * 连续自动恢复超过 [MAX_COMPLETE_NOT_PENDING_RESUMES] 次后改为阻塞错误 + 手动重试，
     * 避免 `poll=approved ↔ complete=not_pending` 的无限自动循环。
     */
    private fun handleCompleteNotPending(failure: CoreFailure): CompleteOutcome {
        completeNotPendingStreak += 1
        val resumePolling = completeNotPendingStreak <= MAX_COMPLETE_NOT_PENDING_RESUMES
        if (!resumePolling) completeNotPendingStreak = 0
        _state.update { state ->
            val current = state.pendingApproval ?: return@update state
            state.copy(
                pendingApproval = current.copy(
                    state = NewDeviceEnrollmentState.PENDING,
                    checking = false,
                    polling = resumePolling,
                    message = if (resumePolling) failure.authMessage() else null,
                    errorText = if (resumePolling) null else failure.authMessage(),
                ),
            )
        }
        return if (resumePolling) CompleteOutcome.RESUME_POLLING else CompleteOutcome.DONE
    }

    /** 用户放弃等待（可被单测直接 `suspend` 调用）。 */
    fun cancelNewDeviceEnrollment() {
        scope.launch { cancelNewDeviceEnrollmentNow() }
    }

    /**
     * 取消等待：先停轮询，再尽力通知 core 清理**本地**入网记录 / 暂存密钥，随后回登录页。
     *
     * `cancelNewDeviceEnrollment` 不撤销服务端请求（服务端 pending 由 TTL 到期或老设备拒绝清理，
     * EX-4），所以清理失败时的提示是「本地入网记录清理失败…（服务端请求会过期失效）」，而不是
     * 「撤销服务端请求失败」。404/409（请求已结束）视为已清理完成，不提示错误。
     */
    suspend fun cancelNewDeviceEnrollmentNow() {
        val requestId = _state.value.pendingApproval?.requestId
        cancelEnrollmentPolling()
        var notice: UiMessage = uiText(R.string.auth_notice_cancel_waiting)
        if (requestId != null) {
            try {
                core.cancelNewDeviceEnrollment(requestId)
            } catch (e: CoreException) {
                val alreadyEnded = isEnrollmentResolved(e.failure) ||
                    isEnrollmentRequestNotPending(e.failure)
                if (!alreadyEnded) {
                    notice = uiText(
                        R.string.auth_notice_cancel_cleanup_failed,
                        e.failure.authMessage(),
                    )
                }
            }
        }
        completeNotPendingStreak = 0
        _state.update {
            it.copy(
                screen = AuthScreen.LOGIN,
                pendingApproval = null,
                submitting = false,
                errorText = null,
                noticeText = notice,
            )
        }
    }

    // -----------------------------------------------------------------
    // 清空本机数据（D7：登录前进不了设置，登录/注册页提供低干扰入口 + 二次确认）
    // -----------------------------------------------------------------

    /**
     * 打开「清空本机数据」二次确认弹窗（登录页 / 注册页底部入口）。
     *
     * 只改 UI 状态，不调用 core；确认走 [confirmWipeLocalData] / [wipeLocalData]。
     */
    fun requestWipeLocalData() {
        if (_state.value.submitting) return
        _state.update {
            it.copy(wipeConfirmVisible = true, errorText = null, noticeText = null)
        }
    }

    /** 关闭二次确认弹窗（用户取消）；不调用 core。 */
    fun dismissWipeLocalData() {
        _state.update { it.copy(wipeConfirmVisible = false) }
    }

    /** Compose 入口：确认后清空本机数据（在 [scope] 里执行）。 */
    fun confirmWipeLocalData() {
        scope.launch { wipeLocalData() }
    }

    /**
     * 清空本机数据（`core.wipe()`）：清本地账号绑定、密钥、本地库（服务端账号不受影响）。
     *
     * 登录页已经 `core.start()`，所以未登录态也能调用 `wipe`（Fake 与 Real 均要求 running）。
     * 成功后还清掉**本地设备名缓存**（`appPrefs.setDeviceName(null)` → 下次显示平台默认名），
     * 与设置页的 wipe 行为一致（M4 设备名规则）；`logout` 不清缓存。
     * 成功后回登录页、清掉所有表单/种子/pending、保留服务器地址，并给出一次性提示；
     * 失败留在当前页并展示映射后的错误（`auth_error_wipe_failed` 嵌套 `authMessage`）。
     *
     * @return `true` 表示清空成功。
     */
    suspend fun wipeLocalData(): Boolean {
        if (_state.value.submitting) return false
        cancelEnrollmentPolling()
        _state.update {
            it.copy(
                wipeConfirmVisible = false,
                submitting = true,
                errorText = null,
                noticeText = null,
            )
        }
        return try {
            core.wipe()
            // M4 设备名规则：wipe 清掉本地设备名缓存（`null` → 认证页回落到平台默认名 `Pod移动端`）。
            appPrefs.setDeviceName(null)
            pendingSession = null
            _state.update { state ->
                // 回到初始登录页：清掉所有表单/种子/pending，只保留服务器地址（core.wipe 也保留 server）。
                AuthUiState(
                    login = LoginForm(serverUrl = state.login.serverUrl),
                    noticeText = uiText(R.string.auth_notice_wipe_done),
                )
            }
            true
        } catch (e: CoreException) {
            _state.update {
                it.copy(
                    submitting = false,
                    errorText = uiText(R.string.auth_error_wipe_failed, e.failure.authMessage()),
                )
            }
            false
        }
    }

    // -----------------------------------------------------------------
    // 一次性认证结果与登录前状态复位
    // -----------------------------------------------------------------

    /**
     * 一次性交接：消费 [AuthUiState.authenticated] 并把登录前状态复位成干净登录页，返回应回调
     * 给根路由的会话。
     *
     * - `AuthFlow` 的 `LaunchedEffect` 在 `authenticated != null` 时调用，然后才回调
     *   `onAuthenticated`；再次调用返回 `null`（保证回调只发生一次）；
     * - 复位后下一次登出/清空重新进入 `AuthFlow` 时从登录页开始（服务器地址由
     *   [prefillServerUrlIfBlank] 从 `core.serverBaseUrl` 预填）。
     */
    fun consumeAuthenticatedAndReset(): AuthSession? {
        val session = _state.value.authenticated ?: return null
        cancelEnrollmentPolling()
        pendingSession = null
        _state.update { AuthUiState() }
        return session
    }

    /**
     * 登录页服务器地址预填（M2 `client-contract.md` §5.2-6）：仅当表单为空且 core 已配置服务器
     * 时填入，**不覆盖**用户输入。来源是 `core.serverBaseUrl`（Real 为持久化 `server_base_url`；
     * Fake 为开发默认值）。
     */
    fun prefillServerUrlIfBlank(serverUrl: String) {
        val normalized = serverUrl.trim()
        if (normalized.isEmpty()) return
        _state.update { state ->
            if (state.login.serverUrl.isNotBlank()) {
                state
            } else {
                state.copy(login = state.login.copy(serverUrl = normalized))
            }
        }
    }

    /** 停掉后台轮询协程（ViewModel `onCleared` / 页面销毁时）。不写状态。 */
    fun close() {
        cancelEnrollmentPolling()
        pendingSession = null
    }

    // -----------------------------------------------------------------
    // 内部：状态与校验
    // -----------------------------------------------------------------

    private fun updateLogin(transform: LoginForm.() -> LoginForm) =
        _state.update { it.copy(login = it.login.transform()) }

    private fun updateRegister(transform: RegisterForm.() -> RegisterForm) =
        _state.update { it.copy(register = it.register.transform()) }

    private fun updateRecover(transform: RecoverForm.() -> RecoverForm) =
        _state.update { it.copy(recover = it.recover.transform()) }

    /** 设置错误并结束 loading；返回 `false` 方便在 `let`/`return` 里串用。 */
    private fun fail(message: UiMessage): Boolean {
        _state.update { it.copy(submitting = false, errorText = message) }
        return false
    }

    /** 登录成功的统一收尾：停轮询、清敏感输入、写入一次性会话（已去种子）。 */
    private fun completeAuthentication(session: AuthSession) {
        cancelEnrollmentPolling()
        pendingSession = null
        _state.update {
            it.copy(
                submitting = false,
                errorText = null,
                noticeText = null,
                pendingApproval = null,
                recoverySeedPrompt = null,
                login = it.login.copy(password = ""),
                authenticated = session.withoutRecoverySeed(),
            )
        }
    }

    /**
     * 用一次成功的 begin/poll 快照更新等待页。
     *
     * 成功拿到快照即视为「网络已恢复」：清掉上一次轮询失败的 [PendingApprovalUi.message]。
     */
    private fun applyEnrollment(enrollment: NewDeviceEnrollment) {
        _state.update {
            it.copy(
                submitting = false,
                errorText = null,
                pendingApproval = PendingApprovalUi(
                    fingerprint = enrollment.fingerprint,
                    deviceName = enrollment.deviceName,
                    state = enrollment.state,
                    source = ApprovalSource.ENROLLMENT,
                    requestId = enrollment.requestId,
                    expiresAt = enrollment.expiresAt,
                    polling = enrollment.isPending,
                    checking = enrollment.isApproved,
                    message = null,
                    errorText = null,
                ),
            )
        }
    }

    /**
     * 轮询失败处理（EX-4）。
     *
     * - 404 `device_request_not_found` / 409 `device_request_already_resolved` → 终态（[applyEnrollmentResolvedTerminal]），
     *   停机且不再显示「重试」；
     * - `Cancelled` → 静默停轮询（不弹错误），停掉等待动画；
     * - 其它：`retryable` 的传输/服务端错误继续轮询并给非阻塞提示；不可重试错误停止轮询并显示
     *   阻塞错误（可手动重试 / 返回登录）。
     *
     * @return `true` 表示继续轮询；`false` 表示停止轮询。
     */
    private fun applyEnrollmentPollFailure(failure: CoreFailure): Boolean {
        if (failure is CoreFailure.Cancelled) {
            _state.update { state ->
                val current = state.pendingApproval ?: return@update state
                state.copy(pendingApproval = current.copy(polling = false))
            }
            return false
        }
        if (isEnrollmentResolved(failure)) {
            applyEnrollmentResolvedTerminal(failure)
            return false
        }
        val keepPolling = failure.retryable
        _state.update { state ->
            val current = state.pendingApproval ?: return@update state
            state.copy(
                pendingApproval = current.copy(
                    polling = keepPolling,
                    message = if (keepPolling) {
                        uiText(R.string.auth_pending_poll_retrying)
                    } else {
                        null
                    },
                    errorText = if (keepPolling) null else failure.authMessage(),
                ),
            )
        }
        return keepPolling
    }

    /**
     * 404 `device_request_not_found` / 409 `device_request_already_resolved`：入网请求已结束。
     *
     * 这是终态（不是可重试错误）：`errorText = null`（→ `canRetry == false`，不显示 Retry）、
     * `polling = false`、`checking = false`。
     */
    private fun isEnrollmentResolved(failure: CoreFailure): Boolean =
        DeviceRequestFailures.isResolved(failure)

    /**
     * 409 `request_not_pending`：老设备尚未批准（可重试 / 重新轮询，**不是**终态）。
     *
     * 与 [isEnrollmentResolved] 拆开：`complete` 遇到它要恢复轮询而不是进终态；只有 `cancel`
     * 把它当「请求已结束」静默处理。
     */
    private fun isEnrollmentRequestNotPending(failure: CoreFailure): Boolean =
        DeviceRequestFailures.isNotPending(failure)

    /**
     * poll / complete 遇到「请求已结束」错误时进入终态（EX-4）：
     * - 404 `device_request_not_found` → [PendingApprovalUi.terminalTextOverride] 用
     *   「入网请求已失效，请重新发起新设备入网。」；
     * - 409 `device_request_already_resolved` → 尽量从 `details.reason` 还原
     *   `rejected/expired/invalidated` 并映射对应终态文案；解析失败/未知 reason 回落到通用
     *   「入网请求已结束」文案。
     *
     * 统一清掉 `errorText`（→ 不显示 Retry）与 `message`，并停 `polling`/`checking`。
     */
    private fun applyEnrollmentResolvedTerminal(failure: CoreFailure) {
        val protocol = failure as? CoreFailure.Protocol
        val notFound = protocol?.code == CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND
        val resolvedReason = if (protocol?.code == CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED) {
            extractEnrollmentResolvedReason(protocol.details)
        } else {
            null
        }
        val resolvedState = when (resolvedReason) {
            NewDeviceEnrollmentState.REJECTED,
            NewDeviceEnrollmentState.EXPIRED,
            NewDeviceEnrollmentState.INVALIDATED,
            -> resolvedReason

            else -> null
        }
        _state.update { state ->
            val current = state.pendingApproval ?: return@update state
            state.copy(
                pendingApproval = current.copy(
                    state = resolvedState ?: current.state,
                    polling = false,
                    checking = false,
                    message = null,
                    errorText = null,
                    terminalTextOverride = when {
                        resolvedState != null -> null
                        notFound -> uiText(R.string.auth_pending_terminal_not_found)
                        else -> uiText(R.string.auth_pending_terminal_resolved_unknown)
                    },
                ),
            )
        }
    }

    /**
     * 从 `device_request_already_resolved` 的 `details` JSON（白名单结构
     * `{"reason":"rejected|expired|invalidated"}`）提取 `reason`。
     *
     * 不引入 JSON 依赖（`org.json` 在 JVM 单测里是桩、不可用）；解析失败返回 `null`，由调用方
     * 回落通用「请求已结束」文案。
     */
    private fun extractEnrollmentResolvedReason(details: String?): String? {
        if (details.isNullOrBlank()) return null
        val match = ENROLLMENT_REASON_PATTERN.find(details) ?: return null
        return match.groupValues[1].lowercase(Locale.ROOT)
    }

    private fun startEnrollmentPolling(requestId: String) {
        cancelEnrollmentPolling()
        completeNotPendingStreak = 0
        enrollmentPollJob = scope.launch { pollEnrollmentLoop(requestId) }
    }

    private fun cancelEnrollmentPolling() {
        enrollmentPollJob?.cancel()
        enrollmentPollJob = null
    }

    private fun AuthSession.withoutRecoverySeed(): AuthSession =
        if (recoverySeed == null) this else copy(recoverySeed = null)

    /** 6 位确认数字生成器（内存态；不落盘、不进日志）。 */
    private object SeedConfirmCodes {
        private val random = SecureRandom()

        fun next(): String = random.nextInt(SEED_CONFIRM_CODE_LIMIT).toString()
            .padStart(SEED_CONFIRM_CODE_LENGTH, '0')
    }

    companion object {
        /** 新设备入网轮询间隔：契约建议 2–5 秒，这里固定 2 秒。 */
        const val DEFAULT_ENROLLMENT_POLL_INTERVAL_MS: Long = 2_000L

        /** 恢复种子本地确认的数字位数。 */
        const val SEED_CONFIRM_CODE_LENGTH: Int = 6

        /**
         * 设备名长度上限（与 core 协议一致）。
         *
         * 认证页不再收集/校验设备名（M4 设备名规则：只读本地缓存、不上传）；本常量仅用于
         * `invalid_device_name`（服务端仍可能返回）的文案参数，以及改名等其它入口的参考。
         */
        const val MAX_DEVICE_NAME_CHARS: Int = 32

        /** 表单字段规则常量的对外别名（单一来源见 [AuthFormRules]），供 UI / 文案映射引用。 */
        const val MAX_NICKNAME_CHARS: Int = AuthFormRules.MAX_NICKNAME_CHARS
        const val MIN_PASSWORD_LENGTH: Int = AuthFormRules.MIN_PASSWORD_LENGTH
        const val MAX_PASSWORD_LENGTH: Int = AuthFormRules.MAX_PASSWORD_LENGTH
        const val RECOVERY_SEED_LENGTH: Int = AuthFormRules.RECOVERY_SEED_LENGTH

        private const val SEED_CONFIRM_CODE_LIMIT = 1_000_000

        /**
         * complete 遇 409 `request_not_pending` 时最多自动恢复轮询的次数（EX-4）；超过即给阻塞错误 +
         * 手动重试，避免 `poll=approved ↔ complete=request_not_pending` 死循环。
         */
        private const val MAX_COMPLETE_NOT_PENDING_RESUMES = 1

        /**
         * `device_request_already_resolved` 的 `details` JSON 里 `reason` 字段的极简提取
         * （白名单结构 `{"reason":"rejected|expired|invalidated"}`；不引入 JSON 依赖）。
         */
        private val ENROLLMENT_REASON_PATTERN =
            Regex("\"reason\"\\s*:\\s*\"([A-Za-z0-9_:-]{1,64})\"")
    }
}
