//! Pod App Android 的 UniFFI 绑定生成器（**只做 CLI 转发**，不承载业务）。
//!
//! 业务接口全部在 `pod-core` 的 `ffi` feature 里（proc-macro 描述，不维护 `.udl`），
//! 本 crate 只保证「生成器与运行期同版本」并暴露 `uniffi-bindgen` 的 CLI
//! （android/05 §4.3；等价 app-services 的 embedded-uniffi-bindgen）。
//!
//! 用法（由 `build-rust.ps1` 封装；library 模式，源文件是交叉编译出的 `.so`）：
//!
//! ```powershell
//! # 在 project-dev/pod-app-android/rust 目录执行
//! cargo run -- generate <libpod_core.so> --crate pod_core --language kotlin `
//!   --out-dir <app/src/main/java> --no-format --config <本目录>/uniffi-global.toml
//! ```
//!
//! - `--config` 里的 `[crate-roots]` 让生成器找到 `pod-core` 的 crate root（不依赖 cwd 的
//!   `cargo metadata` 结果），`pod-core/uniffi.toml` 才是 Kotlin 配置的唯一来源；
//! - `--no-format`：不依赖 ktlint，生成物可 diff、可复现（android/05 §4.3/§6.3）；
//! - 生成物（Kotlin 与 `.so`）都**不入库**，由构建脚本/CI 生成。

#![forbid(unsafe_code)]

fn main() {
    uniffi::uniffi_bindgen_main()
}
