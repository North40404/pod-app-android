# 签名与发布

## 版本与产物

- `applicationId = com.pod.app`；debug 变体加 `.dev` 后缀，可与正式包并存。
- `versionName = 1.0.0`，`versionCode = 1`；应用协议 **v4**，FFI interface **19**，core 本地 **schema v5**。
- release 启用 R8 混淆与资源压缩，`abiFilters` 只保留 `arm64-v8a`；`CORE_BACKEND` 在 release 中固定为 `real`。
- APK 产物位于 `app/build/outputs/apk/`（debug 或 release 子目录）。生成绑定与 `.so` 为构建产物，不随仓库提交。
- 当前快照的自动测试基线：**117 个测试套件 / 795 条测试 / 0 失败**；发布前重新运行并以实际报告为准。

## 签名环境变量

正式 release 的签名信息**只从环境变量读取**；源码和仓库不包含 keystore、alias 或口令（也不接收命令行明文参数）：

| 环境变量 | 作用 |
|---|---|
| `POD_RELEASE_STORE_FILE` | 签名 keystore 文件路径（由发布执行环境提供） |
| `POD_RELEASE_STORE_PASSWORD` | keystore 口令 |
| `POD_RELEASE_KEY_ALIAS` | 签名密钥 alias |
| `POD_RELEASE_KEY_PASSWORD` | 签名密钥口令 |

四个变量**全部非空**时 `app/build.gradle.kts` 才创建并选用 release signingConfig；缺任何一个都会得到未签名的 release 包，只用于构建校验，**不是正式候选**。请在受控的发布环境中注入这些变量，不要在日志、CI 输出或提交中打印它们。

## 发布步骤

1. 将 keystore 放在仓库外、受访问控制的位置，由发布环境设置上表四个环境变量。
2. 在干净的发布快照中确认 FFI 绑定/原生库与 core 同批，并执行：

   ```powershell
   .\gradlew.bat :app:compileDebugKotlin :app:testDebugUnitTest --offline --console=plain
   .\gradlew.bat :app:assembleRelease
   ```

3. 用 Android SDK 的签名校验工具核对 APK（签名方案、证书指纹）；确认包名 `com.pod.app`、versionName 1.0.0、versionCode 1、协议 v4 / FFI interface 19，以及 core 本地 schema 与快照版本信息一致。
4. 记录产物 SHA-256 与体积；在受控发布清单中保存，不把密钥或签名口令写入仓库。
5. 随 APK 提供 `LICENSE` 与 `THIRD_PARTY_NOTICES.md`（以及上游许可文本）；第三方清单按最终 APK 的实际依赖树重新核对。

## 可选开发/验证开关

- `-PpodReleaseIdSuffix=.r8check`：仅用于发布包并行安装验证的包名后缀，**不是正式候选**；正式发布不要传该参数。
- `-PpodCoreBackend=fake`：仅调试/预览，release 构建无条件使用真实 core，不生效。
- `-PpodCoreBackend=real`：debug 默认值；验证真实 FFI 后端时使用。

## 发布前检查单

- [ ] `:app:compileDebugKotlin :app:testDebugUnitTest --offline --console=plain` 全绿（当前基线 117 suites / 795 tests）。
- [ ] release 使用正式 `applicationId`，未添加验证用后缀，未误用 debug key。
- [ ] 已设置四项 `POD_RELEASE_*` 签名变量；签名校验通过。
- [ ] 仓库不含 `*.jks` / `*.keystore` / keystore 属性、口令、真实账号/设备标识或 token。
- [ ] `rust/core` 快照、jniLibs 原生库与生成 Kotlin 绑定来自同一 core 版本；CORE_REV/版本信息齐全（协议 v4、FFI interface 19、schema v5）。
- [ ] 权限只包含网络/网络状态、通知及 API≤28 保存所需项；没有 `usesCleartextTraffic` 例外。
- [ ] 构建产物附许可证与第三方 notices；按最终依赖树核对 `THIRD_PARTY_NOTICES.md`。
