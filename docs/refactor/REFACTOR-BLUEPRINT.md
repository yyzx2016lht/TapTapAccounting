# FlipAccounting-AI Clean Architecture 重构蓝图（Phase 2A）

> 基准分支：`refactor/clean-arch`（源自合并提交 `cd5cb38`，即标签 `archive/tap-20261124-merged`）。
> 行号均以合并提交 `cd5cb38` 为准，后续漂移请按函数名定位。
> 原则：零行为变更。每个切片独立、可验证；先纯函数，后状态机，最后大编排。
> 状态：**Phase 2A 全部 6 切片已完成并通过独立只读终审（0 BLOCKER）**。

## Phase 2A 执行完成记录

| 顺序 | 切片 | Commit | 交付概要 |
|---|---|---|---|
| 0 | 文档基线 | `52c3bc2` | 提交本蓝图与疑似逻辑问题台账 |
| 1 | 切片 1：纯决策/映射/预览/AI 后处理 | `8cbdcb6` | 拆出 `TransferConstraintGuard`、`BubbleImportMapper`、`BillPreviewFormatter`、`AccountingResponsePostProcessor` + 56 项单测 |
| 2 | 切片 6：死代码删除 | `04e6b4c` | 删不可达 `BackupHomeActivity` + 3 孤儿资源（确认 `ImportOnboarding` 仍有活入口） |
| 3 | 切片 5：颜色 Token 与视图助手收敛 | `8a26c71` | 删除 `OverlayPending` 重复 helpers，收敛高频 `Color.parseColor` 为成对 `R.color.*` |
| 4 | 切片 2：退款链状态机 | `e0ad0b2` | 拆出 `RefundModeController`、`RefundLinkController` + 13 项单测 |
| 5 | 切片 3：待记批量编排 + 分账草稿 | `15d9952` | 拆出 `BatchImportOrchestrator`、`SplitDraftStore` + 20 项单测 |
| 6 | 切片 4：气泡 Peek 与窗口管理 | `0087c5b` | 拆出 `BubblePeekController`、`BubbleWindowManager` + 14 项单测 |

> 说明：本阶段严守“零行为变更 / 不碰 View 闭包”策略，三大类内 View 构建闭包与其余拆分候选留待 Phase 2B（详见终审非阻塞观察）。

文件规模（合并后实测，约数）：
- `logic/AccountingFormController.kt` 约 4300 行
- `capture/ui/PendingListActivity.kt` 约 4700 行
- `AIService.kt` 约 2400 行 / `AiAssistant.kt` 约 2000 行
- `capture/notify/CaptureBubbleManager.kt` 约 3000 行
- `BackupActivity.kt` 约 2700 行
- `capturebridge/OverlayPendingCaptureController.kt` 约 2100 行

---

## 切片 1 — 纯决策 / 纯函数先行抽取（热身）

**目标文件**
- `logic/AccountingFormController.kt`（`enforceTransferAssetConstraintIfNeeded` L4314、`convertAmountBetweenCurrencies` L4005、companion 纯函数 L4348–4454）
- `capture/notify/CaptureBubbleManager.kt`（`buildPrefill` L2086、`toImportBill` L2120、`humanizeSplitError/humanizeImportError` L2140–2182）
- `AiAssistant.kt`（`formatOverlayFinalBillPreview/formatOverlayBillPreviewLine/formatMoneyWithSymbol` L621–676、`captureTotalDiffCents/captureTotalPreviewLine` L586–600、`buildMultiBillSummary/buildMultiBillAssetSummary` L871–881）
- `AIService.kt`（`extractAccountingAssistantReply` L2088、`parseAnalyzeResult` L2263、`enforceExpenseForReceiptSummaries/looksLikeReceiptExpenseSummary` L2285–2298、`normalizeAccountingWithLocalRules` L2187、`applyLocalRuleOverrideOnResult` L2223）

**拟拆出的类 / 文件与单一职责**
- `logic/TransferConstraintGuard.kt`：只做转账资产约束判定与币种换算（纯函数）。
- `capture/notify/BubbleImportMapper.kt`：只做落账映射与错误文案（纯映射/文案）。
- `BillPreviewFormatter.kt`：只做悬浮账单预览文案格式化（纯函数；对照已有 `StreamingBillPreview.formatOverlayPreview` 范例）。
- `AccountingResponsePostProcessor.kt`：只做 AI 响应的解析→本地规则覆盖→小票强制支出后处理（纯 JSON 变换）。

**绝不能变的行为不变量**
1. 转账约束判定真值表不变；换算金额口径与现有单测一致。
2. `toImportBill` 字段映射一字不差（含 `asNormalIncome` 独立分支）。
3. 小票结果强制支出：`parseAnalyzeResult` 之后必须先 `enforceExpenseForReceiptSummaries`，再 `normalizeAccountingWithLocalRules` → `applyLocalRuleOverrideOnResult`，顺序不可调换。
4. `markVisualAccountingReviewDraft` 的 `requires_review / source_kind` 标记缺一不可（下游待记/气泡依赖）。

**需新增 / 保留的单元测试**
- 新增：`TransferConstraintGuardTest`、`BubbleImportMapperTest`（映射 + 文案全分支）、`BillPreviewFormatterTest`（整数/小数/负数/空币种）、`AccountingResponsePostProcessorTest`（顺序断言：用 mock JSON 验证调用链顺序）。
- 保留并全绿：`MoneyConversionServiceTest`、`SplitBillTest`、`BubbleRecordPolicyTest`、`AIServiceCategoryClassifyTest`。

**风险等级**：低（纯函数搬迁，无 Android 依赖）。

**预估改动规模**：新增 4 文件约 600 行；原文件删减约 500 行；测试约 400 行。

---

## 切片 2 — 退款链状态机收敛

**目标文件**
- `logic/AccountingFormController.kt`（`enterRefundMode/showRefundSourcePicker/interceptUnlinkedRefundIfNeeded/applyRefundSource/clearRefundSource/isInRefundMode/exitRefundMode` L2272–2400，companion `shouldInterceptUnlinkedRefund` L4430）
- `capture/ui/PendingListActivity.kt`（`showRefundSourcePicker` L3156、`convertRefundToNormalIncome` L3428、`isLinkedRefund/isRefundCapture` L4882–4885）
- 复用 `BubbleRecordPolicy.kt`（已抽取，有 `BubbleRecordPolicyTest`）

**拟拆出的类 / 文件与单一职责**
- `logic/RefundModeController.kt`：只维护“退款模式 ↔ 原账单”状态机（进入/链源/清除/退出）。
- `capture/ui/RefundLinkController.kt`：只做退款链判定（是否已链、是否退款捕获、转普通收入的前置条件）。

**绝不能变的行为不变量**
1. P0-4：退款模式无原账单，禁止按普通收入落账（AFC L2916–2917 + companion L4430–4433）。
2. `convertRefundToNormalIncome` 必须经用户确认路径，不得静默落账。
3. 气泡侧 `fineTuneAsNormalIncome` / `importAsNormalIncome` 走独立 prefill（`toImportBill(asNormalIncome)`），不得与退款链混用（与 PendingList 同一条红线）。

**需新增 / 保留的单元测试**
- 新增：`RefundModeControllerTest`（进入/链源/清除/退出的状态转换表）、`RefundLinkControllerTest`（已链/未链/普通收入三种判定）。
- 保留并全绿：`RefundSaveInterceptTest`、`RefundReconciliationPolicyTest`、`BubbleRecordPolicyTest`（第 81–164 行分支锁死）。

**风险等级**：中（跨 AFC / 待记页 / 气泡三处同语义，搬迁时需三处同改同测）。

**预估改动规模**：新增 2 文件约 300 行；原文件删减约 250 行；测试约 200 行。

---

## 切片 3 — 待记批量导入编排抽取

**目标文件**
- `capture/ui/PendingListActivity.kt`（`confirmAndBatchImport` L3450、`classifyPendingWithAi` L3508、`batchImportWithChildren` L3574–3820、`showBatchResultCard/showBatchResultPanel` L3832–4006、`promptMissingCategories/promptMissingCategoryAt` L4006–4064、`directImport` L4244、`performDirectImport` L4483、`correctedImportItem` L4476）

**拟拆出的类 / 文件与单一职责**
- `capture/ui/BatchImportOrchestrator.kt`：只负责“确认 → 缺分类提示 → 分组导入 → 结果面板”的批量编排；决策内核继续用已有的 `PendingImportPlanner`（有 `PendingImportPlannerTest`）。
- `capture/ui/SplitDraftStore.kt`：只负责分账草稿的内存 + 持久化两级存储（接管 L3353–3405 + `splitDrafts/splitPrefs`）。

**绝不能变的行为不变量**
1. P1-3 计数口径：悬浮窗批量计数必须与 `PendingImportPlanner.plan/isTransferBatchReady` 同口径（`OverlayBatchReadyTest` 锁死）。
2. P1-4 缺分类拦截：`directImport / performDirectImport / correctedImportItem` 三处“备注不能替代分类”，与 AFC 的 `isPendingSaveBlockedByCategory` 同口径。
3. 备注防抖保存时序：`noteSaveJobs` 按卡片防抖 + `refreshSinglePendingCard` 局部刷新，“备注实时保存并秒级重分类”不得丢时序（类注释 L86–88 即契约）。

**需新增 / 保留的单元测试**
- 新增：`BatchImportOrchestratorTest`（分组/缺分类提示决策，与 `PendingImportPlanner` 口径对齐）、`SplitDraftStoreTest`（序列化往返）。
- 保留并全绿：`PendingImportPlannerTest`、`OverlayBatchReadyTest`、`SplitBillTest`、`SplitItemSourceTest`。

**风险等级**：中（Activity 本体零单测，全靠外围 planner 测试锁口径；抽取时只搬编排，不碰 View 构建）。

**预估改动规模**：新增 2 文件约 500 行；原文件删减约 400 行；测试约 250 行。

---

## 切片 4 — 气泡 Peek 生命周期抽取

**目标文件**
- `capture/notify/CaptureBubbleManager.kt`（peek 调度 L2226–2259、挂起/恢复 L2266–2335、picker 超时 L2352–2364、peek 构建与拖拽 L2370–3010、消退/强关 L3010–3069）

**拟拆出的类 / 文件与单一职责**
- `capture/notify/BubblePeekController.kt`：只负责 peek 生命周期（调度 / 挂起计数 / 拖拽 / 徽标 / 消退）；几何计算继续用已有的 `BubbleWindowGeometry`（有 `BubbleWindowGeometryTest`）。
- `capture/notify/BubbleWindowManager.kt`：只负责窗口增删与旋转适配（`removeWindow/sweepStaleWindows` L329–350、`ensureConfigCallbacks` L260–274）。

**绝不能变的行为不变量**
1. 合并语义：`tryMergeNewCapture` L458–467（peeking 无条件合并；非 peeking 仅 SUMMARY 态合并）+ `isActive` 旧会话失效；新捕获单不得覆盖 CLASSIFYING / INPUT 中的会话。
2. 落账守卫序列：`classifyThenResult` 内 `bridge.pingDetail → persistNote → preClassificationBlock → 退款源回填 → 分类` 顺序不变（本切片不碰该函数，只要求回归单测覆盖）。
3. 窗口泄漏防护：`removeWindow/sweepStaleWindows + dismissImmediate` 的“能关尽关”语义；抽取后 `currentView/peekView` 的唯一 owner 仍是 manager，旋转/重复 showBubble 不泄漏窗口。

**需新增 / 保留的单元测试**
- 新增：`BubblePeekControllerTest`（deadline / 挂起计数决策，剥离 WindowManager 后纯 JVM）。
- 保留并全绿：`BubbleWindowGeometryTest`、`CaptureBubbleSplitTest`、`BubbleRecordPolicyTest`。

**风险等级**：中（`object` 单例 ~20 个可变状态 + `peekSuppressors` 多路挂起计数，拆分时只搬 peek 相关，不碰 `showBubbleOnMain` 主卡闭包）。

**预估改动规模**：新增 2 文件约 450 行；原文件删减约 350 行；测试约 200 行。

---

## 切片 5 — 颜色 Token 与视图重复收敛（零行为）

**目标文件**
- `capturebridge/OverlayPendingCaptureController.kt`（`Color.parseColor` 52 次，全仓最多）
- `capture/notify/CaptureBubbleManager.kt`（47 次，多为 `parseColor(BubbleStyle.*)` + 两处分支字面量 L2871 `#FFFFFF` / L2873）
- `ui/dialog/OverlayDialogs.kt`、`ui/activity/BillDetailActivity.kt`、`ui/billdetail/BillDetailSheetBinder.kt`、`ui/dialog/InvestmentLotSplitDialog.kt`、`ChatSessionController.kt`、`AiAssistant.kt`
- `capture/ui/CaptureUi.kt`（`roundedBg/rippleBg/chip` 已有 helper）、`capture/ui/DataRuleViews.kt`（手工 chip 约 15 处）

**拟拆出的类 / 文件与单一职责**
- 不新增类。收敛到已有：`CaptureUi.textPrimary/textSecondary/textMuted/bgSurface/bgSegment/border/roundedBg/rippleBg/chip` + `R.color.*`（`values/colors.xml` 与 `values-night/colors.xml` 昼夜成对）。
- 删除 `OverlayPendingCaptureController.kt:1528–1564` 的私有 `roundedBg/rippleBg/smallChipButton` 三件套（与 `CaptureUi` 完全重复实现），转调 `CaptureUi`。
- `BubbleStyle` 字符串常量 1:1 对到语义色（`WECHAT/ALIPAY/SUCCESS/DANGER/AI_TEAL` → `R.color.wechat_brand/alipay_brand/income_color/danger_color/ai_accent`）；`CARD_*/CHIP_*/INPUT_*/PEEK_*` 维持悬浮窗固定暗主题并在注释标明“故意不跟随 night”。

**绝不能变的行为不变量**
1. 只换颜色来源，不改任何布局参数数值（padding / 圆角 / 字号 / stroke 宽度原值平移）。
2. 白天肉眼一致；夜晚由 `values-night` 接管（当前夜晚多处直接错乱，收敛后反而修复）。
3. 悬浮窗（`BubbleStyle`）配色外观不变，仅消灭分支内字面量为命名常量。

**需新增 / 保留的单元测试**
- 无需新增逻辑单测；以编译 + 存量单测全绿为准：`testDebugUnitTest` + `assembleDebug`。
- 回归验证（需上机，不在本阶段执行）：昼/夜各进一次待记速清面板、气泡展开/收起/拖拽关闭、账单详情，对比截图。

**风险等级**：低（纯来源替换；`Color.parseColor` 在 `app/src/main/java` 共 260 行 / 39 文件，本切片先做最高频：待记链 slate 系、两处 ripple `#1A0F172A` → `R.color.ripple_soft`、账单灰阶 4 色）。

**预估改动规模**：约 15 文件，原地替换约 300 行；零新增文件。

---

## 切片 6 — 死代码删除：`BackupHomeActivity` + 孤儿资源

**目标文件**
- 删除：`app/src/main/java/com/taostudio/tapaccounting/BackupHomeActivity.kt`（136 行）、`app/src/main/res/layout/activity_backup_home.xml`（244 行）、`AndroidManifest.xml` 中 `.BackupHomeActivity` 注册段（L158–162）。
- 删除（经 lint 确认零引用后）：`app/src/main/res/layout/activity_cloud_backup.xml`（`CloudBackupActivity` 不存在，明确孤儿）、`app/src/main/res/drawable/bg_backup_tip.xml`（全仓零引用）。
- 保留：`BackupActivity.kt`（仍有 3 条活链路，见下）。

**绝不能变的行为不变量**
1. `BackupActivity` 的 3 条可达链路不受影响：① `ProfileFragment.kt:247–249` 个人中心主入口；② `ImportOnboardingActivity.kt:52,59` 迁移/CSV 导入；③ 备份加解密/WebDAV/CSV/模块化恢复全量逻辑。
2. `ManifestSecurityTest.kt:59–62` 断言继续通过（不 export、无 pathPattern）。
3. `BackupHomeActivity.kt:66–68` 独有的 `ImportOnboardingActivity` 跳转按钮，需先确认别处已有等价入口，否则删 Home 时把该按钮迁移到 `BackupActivity`。

**需新增 / 保留的单元测试**
- 保留并全绿：`ManifestSecurityTest`、备份相关单测（`PrefsBackupSupport` 方向）。
- 验证：`assembleDebug` + 从个人中心进备份页一次（上机时）。

**风险等级**：低（纯删除；先决条件是产品确认不需要“备份中心”分流页——当前 Profile 直达 `BackupActivity`，删除 Home 不改变任何可达路径）。

**预估改动规模**：删除约 400 行 + 1 布局 + manifest 5 行。

---

## 禁碰区（Do Not Touch）

1. **保存单次语义**：`AccountingFormController.performSaveWithLock` L2957–3574 内部顺序、`isSaving + SaveReentryLock` 双重门（L2905/2947–2954）、DIRECT 结果条可见时保存键只做 `dismissDirectResultBar`（L2907–2910）。重复入账是最高危红线。
2. **待记缺分类拦截口径 P1-4**：待记模式收支缺分类一律拦截弹分类器，备注不能替代分类（AFC L2930–2942 + companion `isPendingSaveBlockedByCategory`；PendingList 三处同口径）。
3. **退款未链拦截 P0-4**：退款无源单禁止按普通收入落账；三处（AFC / PendingList / 气泡 `toImportBill(asNormalIncome)` 独立分支）同属一条红线。
4. **气泡会话合并与落账守卫序列**：`tryMergeNewCapture` 合并条件、`classifyThenResult/importFromResult` 的 `pingDetail → persistNote → earlyBlock → 退款回填 → 分类 → importBlock` 顺序；`importBlock` 各分支由 `BubbleRecordPolicyTest:81–164` 锁死。
5. **小票强制支出与本地规则覆盖顺序**：`parseAnalyzeResult` 后 `enforceExpenseForReceiptSummaries → normalizeAccountingWithLocalRules → applyLocalRuleOverrideOnResult`；`requires_review/source_kind` 标记。
6. **capture-plugin 的 Xposed hook 点**：`PluginXposed / DataFilter / SystemNotificationHooker`，任何改动需真机回归，本阶段只读。
7. **签名与本地配置**：`key.properties`、`release-keystore.jks`、`local.properties`、`build/` 产物，绝不触碰。
8. **数据库 schema 与 AI prompt 行为契约**：新增依赖、改 schema、改 AI prompt 语义均需先提案审批；本蓝图内均不涉及。
9. **`archive/` 目录**：构建期死代码（`settings.gradle.kts` 未 include），与 APK 无关，不删除、不引用、不纳入重构。
