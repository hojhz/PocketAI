# 应用内在线更新

> 状态：已实现并随 PocketAI `0.1.7`（`versionCode 8`）发布（2026-12-28）。
> 在线更新从 `0.1.7` 起生效：`0.1.6` 及更早版本没有检查逻辑，需手动安装 `0.1.7`；
> 后续发布更高版本（如 `0.1.8`）时，`0.1.7` 用户打开应用会提示更新。

## 1. 用户体验

1. **打开应用自动检查**：`MainActivity` 冷启动（`savedInstanceState == null`）时请求
   `https://api.github.com/repos/hojhz/PocketAI/releases/latest`，不阻塞界面。
   无更新、离线、GitHub 限流或发布信息不完整时静默结束，不弹提示、不影响使用。
2. **有更新时弹窗**：仅当远端正式版本（非 draft、非 prerelease）的数字版本严格大于本机
   `BuildConfig.VERSION_NAME` 时弹出「发现新版本 vX.Y.Z」：
   - 显示当前版本 → 新版本、更新说明（最多显示 3000 字，完整内容见 GitHub Release）、更新包大小；
   - 按钮：**下载并安装** / **稍后**。
3. **下载**：点击「下载并安装」后：
   - 先检查 `canRequestPackageInstalls()`；未授权时跳到系统「安装未知应用」页（`ACTION_MANAGE_UNKNOWN_APP_SOURCES`），
     返回应用且已授权后自动重新弹窗并继续下载；未授权则 Toast 提示并取消；
   - 弹窗内显示横向进度条与「已下载/总大小」；下载中按钮变为「取消下载」，取消会中断协程并删除 `.part` 临时文件；
   - 下载完成后再校验 SHA-256 与文件大小；失败在弹窗内显示原因，可点「重试下载」。
4. **安装**：校验通过后，用 `FileProvider` 把 `cacheDir/updates/PocketAI-x.y.z.apk` 以
   `application/vnd.android.package-archive` 交给系统安装器（`ACTION_VIEW` + `FLAG_GRANT_READ_URI_PERMISSION`）；
   用户在系统安装器确认后覆盖安装（同签名才允许覆盖）。应用不静默安装。

## 2. 更新源与校验

| 项目 | 规则 |
|---|---|
| Release 接口 | `GET https://api.github.com/repos/hojhz/PocketAI/releases/latest`（`Accept: application/vnd.github+json`，`X-GitHub-Api-Version: 2022-11-28`） |
| 版本比较 | `AppUpdateParser.normalizeVersion` 取 `v` 前缀与 `-`/`+` 后缀之前的数字核心版本（最多 4 段），逐段数字比较；`0.1.10 > 0.1.9`、`1.0 > 0.9.9`；相同/更小不提示 |
| 忽略项 | `draft=true`、`prerelease=true`；版本号无法解析的 release；无 APK 资产或无有效 SHA-256 的 release |
| APK 选择 | 仅 `.apk` 且 `0..200 MB`；优先 `PocketAI-<version>.apk`，其次名称包含版本号的 .apk，最后第一个 .apk |
| 地址安全 | 资产 URL 必须是 `https://`、无 userinfo、主机为 `github.com` / `api.github.com` / `objects.githubusercontent.com` / `release-assets.githubusercontent.com`；下载重定向后再次校验最终 URL 的协议与主机 |
| SHA-256 来源 | 优先 GitHub API 资产 `digest`（`sha256:<64hex>`）；缺失时读取同一 release 的 `SHA256SUMS.txt` 资产并按 APK 文件名匹配；两者都没有则视为无可用更新 |
| 下载 | `DownloadHttp.open`（`User-Agent: PocketMoE/<version>`，跟随重定向）；流式写入 `cacheDir/updates/<name>.part` 同时计算 SHA-256；限制 200 MB 与发布资产大小；校验失败/大小不符删除临时文件并抛 `UpdateException` |
| 安装权限 | Manifest 新增 `REQUEST_INSTALL_PACKAGES`；`FileProvider` 的 `file_paths.xml` 新增 `updates` 缓存路径 |

相关代码：
- `app/src/main/kotlin/com/pocketmoe/app/core/update/AppUpdate.kt` — 纯 Kotlin 解析/版本比较/校验值/URL 白名单；
- `app/src/main/kotlin/com/pocketmoe/app/core/update/UpdateManager.kt` — 检查、下载与校验（协程 + `Dispatchers.IO`）；
- `app/src/main/kotlin/com/pocketmoe/app/MainActivity.kt` — 启动检查、更新弹窗、进度、取消、权限页返回后续装、系统安装器 Intent；
- `app/src/test/kotlin/com/pocketmoe/app/core/update/AppUpdateParserTest.kt` — 11 项 JVM 单测。

## 3. 测试覆盖与验证

- `AppUpdateParserTest` 11 项：版本归一化与数字比较、`digest` 解析、`SHA256SUMS.txt` 文件名匹配、仅信任 GitHub HTTPS 主机、
  release 解析与更新解析（资产 digest / SHA256SUMS 回退）、忽略 draft/prerelease/非更新版本、无校验值拒绝、
  APK 选择优先级、拒绝 HTTP/非 GitHub/超大资产、坏 JSON/缺字段。
- 全量 `testCpuDebugUnitTest`：305 项通过，0 失败；`lintCpuDebug`：0 error / 21 warning（新增 warning 为既有风格的硬编码中文 i18n 提示）。
- 未执行真机验证（启动弹窗、安装未知应用授权页、系统安装器、覆盖安装待真机回归）。
- 已随 `0.1.7` 打包；`0.1.6` 及更早版本不含在线更新逻辑，需手动安装 `0.1.7`，从 `0.1.7` 起后续版本可自动收到更新弹窗。

## 4. 已知限制与后续

- 只在冷启动检查一次；从后台恢复不会重复检查，暂无设置页「手动检查更新」入口与关闭开关。
- 依赖 GitHub API（未认证 60 次/小时/IP）；被限流或网络不可达时静默跳过，下次启动再试。
- 不做后台下载/断点续传；取消或进程被杀会删除未完成临时文件，下次从头下载（APK 约 36 MB）。
- 下载完成到系统安装器确认之间，应用进程需保持缓存文件可用；系统清理缓存目录属于极端情况。
- 同一签名是 Android 覆盖安装的前提；若未来更换签名，用户需卸载重装。
