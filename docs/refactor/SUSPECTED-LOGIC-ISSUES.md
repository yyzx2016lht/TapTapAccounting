# 疑似逻辑问题清单（SUSPECTED-LOGIC-ISSUES）

> 本清单仅记录重构期间发现的疑似逻辑问题，均已严格按原版本行为保真保留，待用户统一拍板后再决定是否修复。
> 基准：合并提交 `cd5cb38`（`archive/tap-20261124-merged`）。合并冲突本身未遇到需要二选一业务权衡的情况（见 STAGE1-SUMMARY），下表为合并与只读审计期间注意到的剩余疑点。

| ID | 位置 (`file:line`) | 现版行为（原样保留） | 疑似问题与风险 | 建议改法（待拍板） |
|---|---|---|---|---|
| SL-01 | `app/src/main/java/com/taostudio/tapaccounting/capture/ui/DataRuleViews.kt`（合并前 tap 侧 `RuleCategory` 枚举区；现版 L70–80） | 现版取 ui-b 形式：`enum class RuleCategory(val id: String, val title: String)` + 2 参条目，`matches()` 与 chip 渲染（`text = "${cat.title} ($count)"`）与两侧一致。 | tap 归档提交（`1860ef4`）中的同一枚举体声明 2 参、条目却传 3 参（emoji，如 `ALL("all", "全部", "📋")`），按 Kotlin 规则无法编译；且 emoji 从未被任何渲染代码使用（chip 只用 `title`）。疑为 WIP 半成品。若直接保留 tap 侧写法，编译即失败。 | 保持现版（ui-b 形式）不变；若产品希望分类 chip 带图标，应另起需求：在构造器补 `val icon: String = ""` 并在 chip 渲染处使用，附截图验收。 |
| SL-02 | `app/src/main/java/com/taostudio/tapaccounting/AiAssistant.kt:670` | `formatMoneyWithSymbol` 用 `if (amount % 1.0 == 0.0)` 决定显示整数还是两位小数，原样保留。 | Double 取模判整有浮点误差风险（如 `10.0000000001` 会走小数分支），仅影响悬浮预览文案多显示 `.00`，不影响记账金额。 | 待拍板：改为 epsilon 比较（如 `abs(amount - round(amount)) < 1e-9`）或在调用侧传 minor units；需补 `BillPreviewFormatterTest` 覆盖整数/小数/负数/大额。暂不改。 |

（其余审计发现的风险点均为“拆分时需锁定的不变量”，已写入 `REFACTOR-BLUEPRINT.md` 各切片与禁碰区，不在此重复。）
