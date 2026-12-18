# 安全边界

本文件描述 Android 客户端在 1.0 中的安全相关实现约定与边界，不是合规认证声明。

## 身份、密钥与认证

- 每个账号的设备有独立设备身份。私钥材料的落盘记录位于应用私有 `filesDir/identity/`，由 Android Keystore 中的主密钥以 AES-256-GCM 包裹；明文只由 core 在内存中使用。
- token 只在 `pod-core` 的内存会话中，不暴露给 Kotlin UI/ViewModel；进程重启依赖设备挑战签名自动登录，或用户重新输入密码 + 设备签名。
- 单机单账号守卫：本地完整身份属于其他账号时，注册/找回/入网被本地拒绝，不覆盖旧库或旧密钥。
- 新设备入网：老设备需核对完整指纹与权限并通过二次确认批准；请求有过期与取消/拒绝终态。
- 恢复种子只在注册/找回完成的一次性界面中展示并经确认抄写；不写入数据库、日志或偏好。

## 本地存储

- 普通会话、消息、游标、出站队列、设备/动态等由 `pod-core` 的 `filesDir/profile.db`（SQLite）保存；该数据库受 Android 应用沙箱保护，**没有额外的应用层整库加密**。
- 附件缓存位于 `filesDir/cache/attachments`，内容未加密；截图、其他应用通过 FileProvider 读取的 `share/` 副本也是应用私有目录中的文件。
- `SharedPreferences`（`pod_prefs`、`pod_core`、`pod_system`）是明文应用私有偏好，不存 token、密码或私钥。Pod 系统历史按账号键保存，只有设备名/平台/指纹等请求展示字段。
- `android:allowBackup="false"`；清空本机数据（wipe）会清理 core 的数据库、缓存、身份材料和 App 侧必要本地状态；普通退出登录不清设备密钥与本地历史。

## 权限与系统边界

| 权限/配置 | 用途/边界 |
|---|---|
| `INTERNET`、`ACCESS_NETWORK_STATE` | 与配置的 Pod 服务端通信、判断网络状态 |
| `POST_NOTIFICATIONS` | Android 13+ 本地通知（运行时按需申请） |
| `WRITE_EXTERNAL_STORAGE`（maxSdkVersion=28） | 仅旧系统保存图片到相册的兜底；Android 10+ 用 MediaStore |
| `FileProvider`（exported=false，grantUriPermissions） | 仅为附件缓存目录提供临时只读 URI；不暴露 identity、profile.db、accounts |

- 未声明明文 HTTP 例外（无 `usesCleartextTraffic=true`）；发布服务应使用 HTTPS。
- 应用不启用 WebView 渲染消息富内容；Markdown/公式/代码通过 Compose 与第三方渲染器在本地处理。
- Spring/锁屏之外的系统行为（通知仅在进程存活）属于功能限制，不是安全保证。

## 输入与文件安全

- 附件 `fileId` 必须是 32 位小写十六进制，缓存路径仅由校验后的 fileId 组合，拒绝路径穿越；下载字节由 core 走受控临时文件/重命名提交，大小校验不通过会删除半成品。
- 附件文件名来自外部时仅用于展示或经过字符净化后进入 `share/` 子目录，不直接把未净化路径拼到私有文件路径。
- 系统分享/打开只使用 `FileProvider` URI 与临时读权限，不授予外部应用整个目录访问。
- 屏幕文本与错误只使用资源化消息/分类码，不直接显示堆栈、服务器细节或密钥。

## 信任边界与不保证事项

- 设备处于已 root、被恶意系统组件控制或调试密钥被泄露时，本客户端不能提供可靠的本机机密保护。
- 不把本客户端描述为端到端加密聊天：服务端仍是消息与账号数据的权威存储，传输安全与协议签名依赖 HTTPS 和设备密钥体系。
- 本地没有“隐藏内容防截图/屏幕录制”机制；界面中的敏感内容由 Android 系统的锁屏和应用沙箱保护。
- 若发现安全问题，请通过发布渠道私下联系维护者；不要在公开 issue 中附带 token、设备密钥、真实账号或服务器私有地址。
