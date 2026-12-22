# 测试

## 自动测试

在仓库根（Windows）：

```powershell
.\gradlew.bat :app:compileDebugKotlin :app:testDebugUnitTest --offline --console=plain
```

Linux/macOS 把 `gradlew.bat` 换成 `./gradlew`。只需要某一组测试时可加过滤：

```powershell
.\gradlew.bat :app:testDebugUnitTest --offline --console=plain --tests 'com.pod.app.feature.conversations.*'
```

报告与 XML 在 `app/build/reports/tests/testDebugUnitTest/`、`app/build/test-results/testDebugUnitTest/`。当前快照的本地全量基线是 **117 个测试套件 / 795 条测试 / 0 失败**（以实际运行 XML 为准）。

## 覆盖范围

自动测试全部是 JVM 单元测试，不依赖设备、真实网络或 Android Keystore：

- **桥接层 / 生命周期**：UniFFI DTO/错误映射、事件泵与事件顺序、生命周期/epoch 取消、会话偏好事件、历史引用上下文无门 IO（阻塞 context 不占普通命令门、取消/停止时的租约与旧 core 延迟销毁、独立 context 串行）、同步维护调度、通知 gate 输入、下载订阅调度、附件上传绑定。
- **会话与聊天**：消息合并/分页、乐观发送/重试、已读与 typing、隐藏/清空、迟到事件隔离、状态机与 ViewModel；会话标题与返回行为；置顶/免打扰写入、in-flight、列表更新与灰点/未读总数；群聊创建/信息/owner 权限与群聊消息、菜单。
- **引用与消息操作菜单**：引用目标与摘要（空白折叠、80 Unicode scalar、附件-only、原文不可用）、own isMine→「我」、发送/附件发送/重试的 `replyToId`/`replyToSeq`、本地命中与 transient 只读窗口、after 部分失败重试、target 缺失/认证失效/SYSTEM 拒绝、只读禁止发送/已读、回最新；长按菜单项计算（引用资格、failed/pending/readOnly/transient 仅复制、text-empty 无复制）、复制原文载荷、文案资源、纯附件不创建空文本节点规则（由状态/纯逻辑覆盖）。
- **附件**：缓存命中/校验、下载进度/取消、预览/流式阅读器、图片/文本查看器、保存位置、缓存 LRU/清理、分享/打开；选择/staging（大小/类型/超限/清理）、上传门与顺序、上传进度/取消/自动重试状态映射、发送失败气泡、同 `clientMsgId` 重试、草稿配额；服务器附件清理预览/范围/确认。
- **认证与设备**：登录/注册/邀请码/恢复种子、新设备入网轮询与批准、设备管理/重命名、清空本机数据、服务器切换、个人资料昵称/头像规则。
- **Pod 系统与通知**：设备请求合并/去重、pending 对账、清空历史、按账号持久化、通知内容/去重/点击；免打扰取消/抑制/恢复、置顶不影响通知、当前会话/应用可见时抑制、设备请求仍通知、通知权限状态。
- **设置、联系人与动态**：设置页状态与校验、下载位置、服务器附件清理、联系人/群聊分组与 CRUD、动态 CRUD、本地动态隔离。
- **UI/资源与富内容**：字符串资源覆盖、错误文案映射、富 Markdown 解析与渲染规则、可访问语义 id 的纯逻辑测试、复制/引用/群聊等新增文案资源；长按菜单视觉、DropdownMenu 与真实剪贴板未在 JVM 层做 UI 树断言。
- **导航与配置保持**：路由纯函数、会话 ViewModelStore 的跨重建复用/关闭清理。

测试使用 `FakePodCoreClient`、`FakeFfiGateway`、临时目录、内存偏好与内存 KeyStore；不会读取真实账号、设备密钥、服务器数据或设备存储。

## FFI/core 变更时的附加验证

- 改了 `rust/core` 或 FFI DTO/方法：重新生成 Kotlin 绑定和 `.so` 后，再跑本仓库的 `:app:testDebugUnitTest`，并运行 core 快照自带的 Rust 测试（含 `ffi` feature）。
- 当前快照基线应同时满足：协议 **v4**、FFI interface **19**、core 本地 **schema v5**；核对对应 bridge mapping 测试、Fake 实现与真实 FFI 契约。
- 改了通知/上传/下载/同步调度/引用上下文等跨层逻辑：同时检查 core 测试、bridge epoch/ordering 与 ViewModel 行为，不把业务规则复制回 Android。
- 测试必须离线、可重复；不得为通过测试依赖真实服务器、真实密钥或真实账号。

## 真机 / 验收（手动）

自动 JVM 单测不能替代以下 Android 侧行为，发布前需在设备上检查：

- 全新安装、登录、注册/邀请码、恢复种子确认、自动登录；新设备入网由老设备批准；个人资料昵称/头像保存。
- 真实 Keystore 的登录/重启、清空本机数据、退出登录、切换服务器后的重新认证。
- 私聊与群聊：发起群聊（含/不含 agent）、群信息改群名、邀请/移除 agent、群设置开关、群主解散；群聊发送/引用/复制/附件/已读与群消息展示。
- 置顶/免打扰：菜单切换、列表图钉/免打扰图标、免打扰未读灰点且总未读仍计、取消后再通知；重复点击/失败恢复；群聊与只读 DM 的菜单差异。
- 引用：长按菜单打开「引用」（不直接进入）、composer 预览与取消、发送/失败重试指针；quote block sender（自己→「我」）；本地滚动高亮；窗口外只读上下文（before/after）、after 失败重试、回最新；SYSTEM/缺失/401 不打开 transient。
- 消息操作菜单：长按气泡/系统文本弹出「引用 / 复制文本」；点外/返回关闭；失败/只读 DM/transient 的仅复制；纯附件无文字无复制；复制 Markdown 原文到系统剪贴板与「已复制」提示；聊天内无文本选区/框选。
- 附件：选择器多选、staging、上传进度/取消/失败重试/发送门；纯附件气泡无空文本；下载进度/取消、图片查看与保存、文本阅读器、分享/用其他应用打开、自定义下载位置、清缓存、服务器附件清理。
- 通知权限请求/开关/点击跳转（仅进程存活）、免打扰取消与抑制、设备请求、Pod 系统处理设备请求、深色/浅色主题、下载位置保存。
- 旋转屏幕/配置变更后聊天页与在途附件状态保持；系统返回键/手势、键盘 insets 与全屏菜单行为。

真机结果以发布验收记录为准；本仓库不包含真机日志或个人数据。
