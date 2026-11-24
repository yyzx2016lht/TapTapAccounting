# 疑似逻辑问题清单（SUSPECTED-LOGIC-ISSUES）

> 本清单仅记录重构期间发现的疑似逻辑问题，均已严格按原版本行为保真保留，待用户统一拍板后再决定是否修复。
> 基准：合并提交 `cd5cb38`（`archive/tap-20261124-merged`）。合并冲突本身未遇到需要二选一业务权衡的情况（见 STAGE1-SUMMARY），下表为合并与只读审计期间注意到的剩余疑点。

| ID | 位置 (`file:line`) | 现版行为（原样保留） | 疑似问题与风险 | 建议改法（待拍板） |
|---|---|---|---|---|
| SL-01 | `app/src/main/java/com/taostudio/tapaccounting/capture/ui/DataRuleViews.kt`（合并前 tap 侧 `RuleCategory` 枚举区；现版 L70–80） | 现版取 ui-b 形式：`enum class RuleCategory(val id: String, val title: String)` + 2 参条目，`matches()` 与 chip 渲染（`text = "${cat.title} ($count)"`）与两侧一致。 | tap 归档提交（`1860ef4`）中的同一枚举体声明 2 参、条目却传 3 参（emoji，如 `ALL("all", "全部", "📋")`），按 Kotlin 规则无法编译；且 emoji 从未被任何渲染代码使用（chip 只用 `title`）。疑为 WIP 半成品。若直接保留 tap 侧写法，编译即失败。 | 保持现版（ui-b 形式）不变；若产品希望分类 chip 带图标，应另起需求：在构造器补 `val icon: String = ""` 并在 chip 渲染处使用，附截图验收。 |
| SL-02 | `app/src/main/java/com/taostudio/tapaccounting/AiAssistant.kt:670` | `formatMoneyWithSymbol` 用 `if (amount % 1.0 == 0.0)` 决定显示整数还是两位小数，原样保留。 | Double 取模判整有浮点误差风险（如 `10.0000000001` 会走小数分支），仅影响悬浮预览文案多显示 `.00`，不影响记账金额。 | 待拍板：改为 epsilon 比较（如 `abs(amount - round(amount)) < 1e-9`）或在调用侧传 minor units；需补 `BillPreviewFormatterTest` 覆盖整数/小数/负数/大额。暂不改。 |
| SL-03 | `app/src/main/java/com/taostudio/tapaccounting/capture/notify/CaptureBubbleManager.kt:2140`（现委托 `BubbleImportMapper.humanizeSplitError`，行为一字未动） | 精确错误码 `"category_not_found"` / `"asset_not_found"`（不带冒号后缀）命中前缀分支，`removePrefix("…:")` 无事发生，`name` 回退为原始码本身，最终用户看到「敲敲记账中不存在分类「category_not_found」，请改备注或先建分类」（`humanizeImportError` 侧同理仅 `missing_category` 精确分支正常）。`BubbleImportMapperTest` 已按现版行为锁定该输出。 | 用户看到英文原始码，可读性差；且与 `message.ifEmpty` 回退分支的意图（无名时给通用文案）不一致，疑为分支条件笔误（应为仅 `startsWith("…:")`，或精确码走通用分支）。 | 待拍板：精确码改走通用分支（「…没有对应分类/账户…」）；`BubbleImportMapperTest` 对应两处断言需同步更新。暂不改。 |
| SL-04 | `app/src/main/java/com/taostudio/tapaccounting/logic/AccountingFormController.kt`（`convertAmountBetweenCurrencies`，现委托 `TransferConstraintGuard.convertAmountBetweenCurrencies`） | 该私有方法全仓零调用（仅定义；同名调用均为 `MoneyConversionService` / `BillAssetImpactService` 的各自实现）。Slice 1 仅做搬迁 + 委托，原样保留死代码，未删除。 | 死代码：后续切片若确认无反射/XML 调用，应直接删除 AFC 内委托方法（`TransferConstraintGuard` 侧保留纯函数供单测/复用）。 | 待拍板：确认无反射调用后删除 AFC 私有委托方法。暂不改。 |

（其余审计发现的风险点均为“拆分时需锁定的不变量”，已写入 `REFACTOR-BLUEPRINT.md` 各切片与禁碰区，不在此重复。）
