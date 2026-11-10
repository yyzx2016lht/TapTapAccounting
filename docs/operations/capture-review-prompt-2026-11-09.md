# 自动记账功能：变更清单与外部审查提示词

> 用途：把这份文件连同仓库一起交给另一个 AI，让它审查「自动记账（支付捕获）」功能。
> 基线：`a3d8dd0`（2026-10-30，加入自动记账之前的最后一个提交）
> 当前：`tap` 分支 `294ec47`
> 本文不含结论，只含范围、地图、已知取舍和审查要求。

---

## 0. 怎么用

1. 把整个仓库（或 `a3d8dd0..HEAD` 的 diff + 工作区）交给审查方。
2. 复制第 1 节的「主提示词」整段发送。
3. 需要深挖时，再补第 2 节的专项提示词。
4. 附录 A/B/C 不要删——它们是审查方判断「哪里该看、哪里是已知取舍」的依据。

如果审查方看不到 git 历史，至少让它能读到当前工作区，并告诉它对照点可以用
`git diff a3d8dd0..HEAD -- <路径>` 自行取。

---

## 1. 主提示词（可直接复制）

```text
你是一名资深 Android 应用评审，专长是「系统级 hook + 跨进程数据链路 + 记账/支付数据正确性」。
请审查我仓库里的「自动记账（支付捕获）」功能。目标不是夸奖，也不是重写架构，
而是找出会导致：丢账、重复记账、记错金额/时间/账户、隐私泄露、后台失效、升级即崩的问题。

【项目背景】
- 个人自用 Android 记账 App「敲敲记账」，minSdk 24 / targetSdk 34，真机 ColorOS（Android 14/15），
  root + LSPosed，非应用商店分发。
- 功能目标：微信/支付宝/银行短信/系统通知发生支付时自动留痕成「待记」，
  用户稍后确认后才写成正式账单。产品原则是「不静默写账单」。
- 配套一个 LSPosed 插件 APK（capture-plugin），主应用（app）持有待记数据、规则、UI、写账逻辑。

【对照基线】
- 加入自动记账之前：commit a3d8dd0（2026-10-30）。
- 当前：tap 分支 HEAD（294ec47）。
- 审查对象主要是 a3d8dd0..HEAD 的新增与修改，尤其是下面【必须优先读的代码】。
- 不要把这个范围之外的历史问题算进来（例如既有的首页/统计/备份设计）。

【数据流（当前架构，先按这个理解，再验证是否与代码一致）】
微信/支付宝/短信/系统通知
  → capture-plugin 的 Xposed hook（ProbeHooker / WechatEnvelope / SmsHooker / SystemNotificationHooker）
  → CaptureForwarder / RelayServer（含 com.android.phone 常驻 relay、TCP 直连、广播）
  → 主应用 CaptureIngestReceiver / CaptureIngestProvider（token 鉴权）
  → CaptureIngestCoordinator（规则解析 → 去重 → 落库 → 气泡/通知）
  → Room：payment_captures / capture_events / asset_mapping_rules / category_rules /
          rule_learning_tasks / external_imports
  → 待记 UI（PendingListActivity、气泡、通知）
  → CaptureImportService（幂等写入 bills + external_imports）
  → BillMutationService（资产余额、共享同步、周期账单匹配）

【必须优先读的代码】
1. 契约与入口
   - capture-contract/src/main/kotlin/.../CaptureContract.kt、CapturePayload.kt、LocalBillType.kt
   - app/src/main/AndroidManifest.xml（capture 相关 provider/receiver/activity 的 exported 与 permission）
   - capture-plugin/src/main/AndroidManifest.xml
2. 采集侧（插件）
   - capture-plugin/.../hook/ProbeHooker.kt、WechatEnvelope.kt、DataFilter.kt、ProbeText.kt
   - .../hook/SmsHooker.kt、SystemNotificationHooker.kt、WechatRichCache.kt、RawContentFingerprint.kt
   - .../hook/CaptureForwarder.kt、relay/RelayServer.kt
3. 接收与解析（主应用）
   - app/.../capture/ingest/CaptureIngestCoordinator.kt、CaptureIngestProvider.kt、
     CaptureIngestReceiver.kt、CapturePayloadParser.kt、RefundAssetInheritance.kt
   - app/.../capture/parse/AutoAccountingRuleEngine.kt、CaptureRuleMatcher.kt、RuleJsBuilder.kt
   - app/.../capture/rules/AccountingRuleEngine.kt
4. 去重与落库
   - app/.../capture/dedup/DuplicateDetector.kt、CaptureContentFingerprint.kt
   - app/.../capture/data/CaptureRepository.kt、PaymentCaptureDao.kt、CaptureEventDao.kt
   - app/.../capture/ingest/CaptureBillMatch.kt
5. 写账单
   - app/.../capturebridge/CaptureImportService.kt、CaptureBridgeProvider.kt
   - app/.../capturebridge/OverlayPendingCaptureController.kt
   - app/.../logic/BillMutationService.kt（只看与 import 相关的调用契约）
6. 设置与生命周期
   - app/.../capture/data/CapturePrefs.kt、CaptureEntryGate.kt
   - app/.../OverlayService.kt、OverlayManager.kt（与气泡相关的部分）
   - app/.../capture/notify/CaptureBubbleManager.kt、CaptureNotifier.kt、NotificationActionReceiver.kt
7. 数据库
   - app/.../data/local/AppDatabase.kt、MigrationManager.kt、DatabaseDowngradeHelper.kt
   - app/schemas/.../42.json ~ 45.json
8. 测试
   - app/src/test/java/.../capture/**（重点 DuplicateDetectorTest、CaptureBillMatchTest、
     PendingImportPlannerTest、AccountingRuleEngineTest）
   - capture-plugin/src/test/**、capture-contract/src/test/**

【文档怎么用】
- docs/operations/capture-migration-plan-2026-11-05.md：现架构最接近的说明，可信。
- docs/pending-expense-capture.md 与 docs/pending-expense-capture-handoff.md：是 v2 方案，
  其中「插件持有待记收件箱 / 不迁移到主应用」已被 11-05 的迁移推翻，别把旧方案当现状。
- docs/operations/autoaccounting-wechat-alipay-hooks.md：第三方 AutoAccounting 的 hook 调研，仅作参考。
- 文档与代码冲突时，以代码为准，并在报告里指出文档过时。

【审查维度与必须回答的问题】

A. 数据正确性（最高优先级）
1. 金额：分/元转换、Long 溢出、负数、优惠/立减、组合支付、退款部分金额，是否存在记错或截断。
2. 时间：hook 时间 vs 支付时间 vs 到账时间、时区、跨天归属、毫秒/秒混用。
3. 类型：支出/收入/转账/退款/红包/群收款/亲属卡/提现，是否存在误判；「只记支出」的约束是否真的成立。
4. 账户与账本：资产映射失败、同名资产、已归档资产、多账本、默认账本切换、币种与汇率。
5. 去重：DuplicateDetector 的窗口、金额、渠道、订单号、指纹组合，分别找出「会漏合并」和「会误合并」的
   具体输入；重点验证同价连续支付、跨渠道（微信+银行短信）、提现到账、退款与原单。
6. 幂等：external_imports + withTransaction 是否覆盖批量部分成功、重试、并发重复投递、
   进程在事务前后被杀；是否存在「账单已写但 external_imports 没写」或反之。
7. 规则：QuickJS 规则引擎的输入输出边界、规则优先级、冲突、AI 学习回写、规则包更新失败时的行为。

B. 链路可靠性
1. 从 hook 到落库的每一跳，分别可能丢什么：进程被杀、relay 未启动、广播被拦截、provider 超时、
   token 不匹配、Doze/ColorOS 冻结、开机未初始化、插件升级后旧 payload 不兼容。
2. 多进程/多渠道重复：微信主进程与 :appbrand、通知与 hook 同时到达、短信与银行推送同时到达。
3. 顺序错乱：收入先到、转账后到；退款先到、原单后到；规则包晚于事件到达。
4. 容量与清理：capture_events 保留策略、payment_captures 无限增长、数据库体积、备份/恢复。

C. 安全与隐私
1. 鉴权边界：CAPTURE_BRIDGE 的 signature 权限、CAPTURE_INGEST 的 token、exported provider/receiver、
   debug receiver 是否只在 debug 生效、token 默认值 dev-token 在 release 构建里的实际风险。
2. 数据暴露：原始报文（含商户、卡号后四位、订单号）落库、日志、备份、导出、分享是否脱敏。
3. 供应链：quickjs-android.aar 的来源、许可证、native 库风险；AutoAccounting 规则/JS 的 GPL 影响；
   导入外部 JSON 规则时是否存在脚本注入或资源耗尽。
4. 权限最小化：短信/通知/无障碍/悬浮窗/FGS 类型是否必要，是否存在越权读取与长期驻留。

D. 生命周期与系统兼容
1. Android 12~15 的前台服务限制、广播限制、包可见性、精确闹钟、通知权限。
2. LSPosed 作用域、微信/支付宝版本升级、类名/方法名硬编码失效后的降级路径。
3. 主应用被停用/强制停止/换机后，插件的行为；重新安装、签名变化、token 变化。
4. 数据库升级/降级：v41→v45 的迁移、降级备份、与共享同步/备份文件的兼容。

E. 产品契约
1. 「不自动入账、必须人工确认」是否被气泡的「直接计入」破坏；默认开关是否安全。
2. 待记与已有账单的边界：用户手动记了同一笔，会不会双记；待记忽略/删除是否可恢复。
3. 错误可见性：用户能否知道「这条没抓全 / 这条是猜的 / 这条没写进去」，而不是静默失败。

F. 可维护性与测试
1. 哪些关键分支没有任何测试；现有测试是否只测了 happy path。
2. 4k 行级 Activity（PendingListActivity、CaptureBubbleManager）里是否存在状态机死锁/内存泄漏
   （Handler、协程作用域、监听器、WindowManager view 泄漏）。
3. 是否存在与主应用既有逻辑重复的第二套实现（规则、分类、金额格式化、来源注册表）。

【审查方法要求】
- 先读代码与测试，再下结论；每条结论必须能落到 `文件:行号` 或 `git show <commit>`。
- 对每个疑点，写出「触发输入/操作序列 → 预期 → 实际（按代码推演）」。
- 区分三类：确定的 bug、设计取舍（说明代价即可）、需要真机/日志才能确认。
- 不要以「个人自用」为由放过鉴权、隐私、数据丢失问题；可以据此降低严重度，但必须写出来。
- 不要提纯 UI 审美、命名风格、注释多少；除非它直接导致功能错误。
- 不要复述代码。不要给「建议增加测试」这种没有具体测试点的空话。
- 如果发现文档与代码不一致，单独列一节。

【严重度定义】
- P0：会丢账/重复记账/记错金额或账户/泄露敏感数据/功能整体不可用，且现有代码路径可触发。
- P1：特定常见场景下出错，或安全边界可被同设备应用绕过，或升级后大概率失效。
- P2：边缘场景、可观测性/可维护性问题，或需要用户操作异常才触发。
- P3：改进建议，不影响正确性。

【输出格式】
1. 一段 5 行以内的总体判断：这套实现目前处于什么水平，最该先修什么。
2. Top Findings 表（最多 10 条），列：
   ID | 严重度 | 一句话结论 | 证据（文件:行号） | 触发路径 | 影响 | 建议修法 | 置信度
3. 按 A~F 维度分组的完整 findings（同样字段，可合并同类项）。
4. 「需要真机/日志确认」清单：写清要抓什么日志、复现步骤、判定标准。
5. 「设计取舍，不建议改」清单：说明为什么现在的做法可以接受。
6. 「文档过时/缺失」清单。
7. 最后给一个按投入产出排序的修复路线（最多 8 项），标注哪些能在一个提交内完成。

输出用中文。不要写客套话。
```

---

## 2. 专项提示词（需要深挖时追加）

### 2.1 只查去重与幂等

```text
只审查「重复记账 / 漏记账」这一个问题，不要扩散到 UI 和架构。

输入：
- app/.../capture/dedup/DuplicateDetector.kt、CaptureContentFingerprint.kt
- app/.../capture/data/CaptureRepository.kt、PaymentCaptureDao.kt
- app/.../capture/ingest/CaptureBillMatch.kt
- app/.../capturebridge/CaptureImportService.kt（importBills / importBillGroup）
- app/.../data/local/entity/ExternalImport.kt、dao/ExternalImportDao.kt
- DuplicateDetectorTest.kt、DuplicateDetectorTransferMergeTest.kt、CaptureBillMatchTest.kt

要求：
1. 列一张「输入组合 → 判定」矩阵，至少覆盖：
   同渠道同价 1 分钟内两笔、同渠道同价 3 分钟两笔、跨渠道同价 4 分钟、跨渠道同价 6 分钟、
   微信支付 + 银行短信、提现 + 到账、退款 + 原单、部分退款、同商户连续两笔、金额相同但币种不同。
2. 对每个组合标注：现有代码会合并还是分开，是否正确，依据哪一行。
3. 找出 3 个最可能造成真实损失的组合，给出最小复现数据（JSON 或测试用例）。
4. 检查 external_imports 的写入是否与账单写入严格同事务；批量导入中途失败会留下什么状态；
   同一 captureId 并发导入两次会发生什么。
5. 不要建议「换个算法」，先判断现有规则是否自洽。
```

### 2.2 只查安全与隐私

```text
只审查安全边界与隐私，不评价功能设计。

范围：
- app/src/main/AndroidManifest.xml 与 capture-plugin/src/main/AndroidManifest.xml 的所有 exported 组件
- CaptureBridgeProvider / CaptureIngestProvider / CaptureIngestReceiver / CaptureSyncReceiver /
  NotificationActionReceiver / CaptureDebugReceiver
- capture-plugin 的 RelayServer（TCP 监听、token 校验、绑定地址）
- CapturePrefs（开关默认值、敏感数据存储）
- capture_events / payment_captures 的字段与保留策略
- RuleBundleStore / AutoAccountingRuleImporter（外部 JSON、JS 执行）
- app/libs/quickjs-android.aar

要求：
1. 画一张「谁能调用什么」的表：调用方身份（同签名/任意应用/adb/shell/root）、入口、鉴权方式、
   最坏后果。逐项判断 token 与 signature 是否真的成立。
2. 明确回答：同设备上的恶意应用能否注入假账单、读取待记/原始报文、触发 AI 调用消耗 key、
   修改规则、伪造退款关联。
3. 检查日志与崩溃上报是否带商户名、金额、卡号、订单号。
4. 检查 debug-only 的入口在 release 构建里是否真的不可达（不是只看 BuildConfig.DEBUG 一行，
   还要看 R8/变体/反射）。
5. 给出可执行的验证命令（adb / 一个小 APK 的调用代码），不要只给结论。
```

### 2.3 只查 hook 与真机可靠性

```text
只审查「抓不到 / 抓到一半 / 抓错」的链路问题。

范围：
- capture-plugin/.../hook/ProbeHooker.kt、WechatEnvelope.kt、DataFilter.kt、ProbeText.kt
- SmsHooker.kt、SystemNotificationHooker.kt、WechatRichCache.kt、RawContentFingerprint.kt
- CaptureForwarder.kt、relay/RelayServer.kt
- 主应用 CaptureIngestCoordinator 的失败分支

要求：
1. 按「微信支付、支付宝支付、银行短信、系统通知」四条来源，各画一条从触发到落库的时序，
   标出每一个可能返回 null / 抛异常 / 超时 / 被系统杀死的点。
2. 逐条判断：hook 点是否依赖具体类名/方法签名/字段名；微信或支付宝升级后哪些会静默失效；
   失效后用户能否察觉。
3. 找出「重复投递」和「顺序颠倒」的具体路径，以及现有代码如何兜底。
4. 检查 relay 在 com.android.phone 进程里的行为：端口、并发、队列上限、失败重试、重启恢复。
5. 给出真机验证清单：每一步的 adb 命令、预期日志、判定失败的标准。
```

---

## 附录 A：改动范围（`a3d8dd0..HEAD`）

- 提交：80 个（其中约 50 个直接与 capture/规则/退款/气泡相关）
- 文件：280 个，+60,676 / −4,191
- 核心模块规模：

| 模块 | 文件数 | 新增行 | 说明 |
| --- | ---: | ---: | --- |
| `capture-contract/` | 10 | +887 | 跨进程契约、来源注册表、账单类型 |
| `capture-plugin/` | 25 | +3,397 | Xposed hook、relay、插件壳 |
| `app/.../capture/` | 57 | +20,961 | 待记数据、规则、去重、气泡、UI |
| `app/.../capturebridge/` | 4 | +4,131 | 桥接、导入账单、悬浮窗待记 |
| `app/src/test/` | 37 | +5,191 | 单测 |
| 既有文件修改 | 约 68 | — | 见下方「回归风险」 |

### A.1 新增的主要数据表（DB v45）

- `payment_captures`：待记主体（金额分、时间毫秒、来源、渠道、资产、状态）
- `capture_events`：原始报文历史（有保留条数上限）
- `asset_mapping_rules`、`category_rules`、`rule_learning_tasks`
- `external_imports`：`capture_id → bill_id` 幂等与对账
- `accounting_rules`：11-06 起成为唯一规则源（替代旧规则表）

### A.2 被修改的既有文件（回归风险最高，重点看）

这些不是新功能，而是为了接入自动记账改了老逻辑，最容易影响原有记账：

- `logic/AccountingFormController.kt`、`logic/BillMutationService.kt`
- `data/local/AppDatabase.kt`、`MigrationManager.kt`、`DatabaseDowngradeHelper.kt`
- `data/sync/SharedLedgerService.kt`、`SharedSyncEngine.kt`
- `AIService.kt`、`AiAssistant.kt`、`AIPrompts.kt`、`AIAccountingPromptBuilder.kt`
- `OverlayService.kt`、`OverlayManager.kt`、`ui/dialog/OverlayDialogs.kt`
- `ui/main/home/*`（首页、多选、账单详情、搜索）
- `ui/activity/EditBillActivity.kt`、`BillDetailActivity.kt`
- `AndroidManifest.xml`、`Prefs*.kt`、`strings.xml`、`colors.xml`、`themes.xml`

### A.3 文档与调研（只作背景，不作事实来源）

- `docs/pending-expense-capture.md`、`docs/pending-expense-capture-handoff.md`（v2 旧方案）
- `docs/operations/capture-migration-plan-2026-11-05.md`（最接近现架构）
- `docs/operations/capture-p1-dual-write-test.md`、`capture-plugin-p0-test.md`、
  `capture-plugin-session-summary-2026-11-03.md`、`device-testing-*.md`
- `docs/operations/autoaccounting-wechat-alipay-hooks.md`（第三方参考）
- `排查微信和支付宝支出-hook-失败问题-2026-11-04.md`（已知问题现场记录）
- `docs/capture-ui-guide.md`、`docs/operations/capture-ui-guide.md`

---

## 附录 B：已知设计取舍（审查方不要当 bug 报，但可以质疑其代价）

1. **个人自用、非商店分发**：接受固定微信/支付宝版本，接受 root + LSPosed 门槛。
2. **token 不是强安全边界**：`CAPTURE_INGEST_TOKEN` 两边 `BuildConfig` 同值，debug 默认 `dev-token`；
   设计上只防「误调用」，不防同设备恶意应用。审查时请评估这个取舍在 release 下的实际影响，
   而不是简单要求改成非对称签名。
3. **hook→广播/Provider→主应用** 而不是插件常驻：11-05 迁移后插件只做采集与转发，
   待记数据、规则、UI 都在主应用。旧文档里的「插件持有收件箱」已废弃。
4. **不做自动入账**：所有路径最终都应经过用户确认；气泡有「直接计入」是显式点击，不是静默写入。
5. **退款当前是「纯手动关联」**（294ec47）：自动识别退款信号存在，但最终关联由用户操作。
6. **规则来自 AutoAccounting（GPL-3.0）**：只把规则 JSON/JS 当数据参考，不复制其代码；
   许可证影响需要审查方单独评估。
7. **不追求覆盖所有支付场景**：付款码、免密代扣、小程序、App 内支付属于已知缺口，
   可以提，但要标注「已知未覆盖」，不要当回归。

---

## 附录 C：审查方可以自己跑的验证

```powershell
# 只看自动记账主干的 diff
git diff --stat a3d8dd0..HEAD -- capture-contract capture-plugin `
  app/src/main/java/com/taostudio/tapaccounting/capture `
  app/src/main/java/com/taostudio/tapaccounting/capturebridge

# 看某个文件从无到有的过程
git log --diff-filter=A --format="%h %ad %s" --date=short -- <path>

# 只跑与 capture 相关的单测（Windows）
.\gradlew.bat testDebugUnitTest --tests "com.taostudio.tapaccounting.capture.*"

# 全量单测
.\gradlew.bat testDebugUnitTest

# 插件构建
.\gradlew.bat :capture-plugin:assembleDebug
```

真机验证不属于本次静态审查；如果审查方要求，请让它输出「要抓的日志 + 复现步骤 + 判定标准」，
由我这边决定是否上机。

---

## 附录 D：本轮审查最值得先回答的 8 个问题

如果审查方时间有限，让它优先回答：

1. 同价连续两笔（同渠道 1 分钟内）会不会被误合并？
2. 微信支付 + 银行短信这种跨渠道重复，合并条件和误合并边界是什么？
3. `external_imports` 与账单写入是否真的同事务？批量失败会留下什么？
4. 同设备恶意应用能否伪造一条待记或直接写账单？需要什么前提？
5. 微信/支付宝升级后，哪一处会最先静默失效，用户能否发现？
6. 退款/转账/提现/收入四类，各自在什么条件下会被记成错误类型？
7. 原始报文里的敏感信息会进日志、备份或导出吗？
8. 数据库 v41→v45 升级失败或降级时，待记数据和既有账单会不会丢？
