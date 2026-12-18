# 测试

## 自动测试

在仓库根（Windows）：

```powershell
.\gradlew.bat :app:compileDebugKotlin :app:testDebugUnitTest --offline --console=plain
```

Linux/macOS 把 `gradlew.bat` 换成 `./gradlew`。只需要某一组测试时可加过滤：

```powershell
.\gradlew.bat :app:testDebugUnitTest --offline --console=plain --tests 'com.pod.app.feature.attachments.*'
```

报告与 XML 在 `app/build/reports/tests/testDebugUnitTest/`、`app/build/test-results/testDebugUnitTest/`。1.0.0 发布快照的本地全量结果是 **73 个测试类 / 567 条测试 / 0 失败**（以实际运行报告为准）。

## 覆盖范围

自动测试全部是 JVM 单元测试，不依赖设备、真实网络或 Android Keystore：

- **桥接层**：UniFFI DTO/错误映射、事件泵与事件顺序、生命周期/epoch 取消、附件可取消下载、回填队列、SSE 状态。
- **会话与聊天**：消息合并/分页、乐观发送/重试、已读与 typing、隐藏/清空、清空后的迟到事件隔离、状态机与 ViewModel。
- **附件**：缓存命中/校验、共享传输仲裁、下载进度/取消、预览/流式阅读器、文本/图片查看器、保存位置、缓存 LRU/清理、分享/打开线程。
- **认证与设备**：登录/注册/邀请码/恢复种子、新设备入网轮询与批准、设备管理/重命名、清空本机数据、服务器切换。
- **Pod 系统与通知**：设备请求合并/去重、pending 对账、清空历史、按账号持久化、通知内容/去重/点击。
- **设置、联系人与动态**：设置页状态与校验、通知权限状态、下载位置、联系人/动态 CRUD 与状态。
- **UI/资源**：字符串资源覆盖、错误文案映射、富 Markdown 解析与渲染规则、可访问语义 id 的纯逻辑测试。
- **导航与配置保持**：路由纯函数、会话 ViewModelStore 的跨重建复用/关闭清理。

测试使用 `FakePodCoreClient`、`FakeFfiGateway`、临时目录与内存偏好；不会读取真实账号、设备密钥、服务器数据或设备存储。

## FFI/core 变更时的附加验证

- 改了 `rust/core` 或 FFI DTO/方法：重新生成 Kotlin 绑定和 `.so` 后，再跑本仓库的 `:app:testDebugUnitTest`，并运行 core 快照自带的 Rust 测试（含 `ffi` feature）。
- 改了协议/事件/错误码：核对协议 v4 与 FFI interface 9 的断言、对应的 bridge mapping 测试和模拟实现（Fake）。
- 测试应离线、可重复；不得为通过测试而依赖真实服务器或真实密钥。

## 真机/验收（手动）

自动 JVM 单测不能替代以下 Android 侧行为，发布前需在设备上检查：

- 全新安装、登录、注册/邀请码、恢复种子确认与自动登录；新设备入网由老设备批准。
- 真实 Keystore 的登录/重启、清空本机数据、退出登录、切换服务器后的重新认证。
- 发消息/重试/已读、滚动加载历史、断网/重连/回填、隐藏/清空/清空所有聊天。
- 附件下载进度/取消、图片查看与保存、文本预览、分享/用其他应用打开、自定义下载位置、清缓存。
- 通知权限请求/开关/点击跳转（仅进程存活）、Pod 系统处理设备请求、深色/浅色主题。
- 旋转屏幕/配置变更后聊天页与在途附件状态保持；系统返回键/手势和键盘 insets。

真机结果以发布验收记录为准；本仓库不包含真机日志或个人数据。
