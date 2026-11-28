# TapTapAccounting（敲敲记账）

TapTapAccounting 是一款以敲击手势为核心入口的 AI 驱动 Android 记账应用，支持自然语言、语音、图片和截图记账，并在本地完成规则校验、账单处理与 Room 数据持久化。

## 当前架构

`settings.gradle.kts` 引入 3 个 Gradle 模块：

- `:app` —— 主应用。包含 Android UI、业务逻辑、Room 本地数据、外部 AI Provider 接入，以及支付捕获截图的服务端接收入口。
- `:capture-plugin` —— 可选的支付捕获插件（Xposed 模块，独立 `applicationId`）。默认不随主应用打包，只有需要自动捕获支付页面时才单独安装。
- `:capture-contract` —— 主应用与插件共享的纯 Kotlin JVM 契约库（无 Android 依赖），保证两侧的 hook 与广播协议一致。

当前没有独立部署的后端：数据与规则校验都在设备本地完成，AI 请求直连外部 Provider。

`archive/legacy-server/` 是从旧工程保留下来的 Android 内嵌服务器源码，从未被当前 `settings.gradle.kts` 引入，不参与任何模块的构建或运行。

## 主要功能

- 自然语言、语音、OCR 和截图记账
- 多账本、预算、资产、退款和周期账单
- 对话式账单修正
- 本地备份、WebDAV 与共享账本同步
- 敲击/翻转手势和悬浮窗快速记账

## 目录

```text
app/                         主应用模块（:app）
  src/main/                  生产源码与 Android 资源
  src/test/                  JVM 单元测试
  schemas/                   Room schema 历史

capture-plugin/              可选支付捕获插件（:capture-plugin，Xposed 模块）
capture-contract/            主应用与插件共享的 Kotlin JVM 契约（:capture-contract）

docs/
  operations/                发布与设备运维说明
  archive/                   仅供追溯的旧需求、计划和审计

tools/android/kernelsu/      可选的 Root/KernelSU 保活工具
tools/bump-version.ps1       版本号递增脚本
version.properties           版本号唯一来源（major/minor/patch）
store-assets/                应用商店素材，不进入 APK
archive/legacy-server/       不参与构建的旧服务器源码
.agents/                     本仓库使用的 Agent skills
gradle/                      Gradle wrapper 与版本目录
```

## 构建与验证

Windows PowerShell：

```powershell
.\gradlew.bat testDebugUnitTest          # JVM 单元测试
.\gradlew.bat assembleDebug              # 主应用 debug 包
.\gradlew.bat :capture-plugin:assembleDebug   # 可选：支付捕获插件
.\gradlew.bat assembleRelease            # 主应用 release 包（需本地签名配置）
```

版本号管理：唯一来源是根目录 `version.properties`（`VERSION_MAJOR` / `VERSION_MINOR` / `VERSION_PATCH`），`app/build.gradle.kts` 据此派生 `versionName` 与 `versionCode`。递增请用脚本，不要手改：

```powershell
.\tools\bump-version.ps1           # patch +1
.\tools\bump-version.ps1 minor     # minor +1
.\tools\bump-version.ps1 major     # major +1（需先确认）
```

文档入口见 [`docs/README.md`](docs/README.md)。领域术语见 [`CONTEXT.md`](CONTEXT.md)。

## 本地文件

`local.properties`、签名配置、API 配置和 `.tmp_adb_stats/` 真机数据均属于本地文件，不应提交到 Git。
