package com.taostudio.tapaccounting.capture.ui

import android.content.Context
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient.SplitItem
import org.json.JSONArray
import org.json.JSONObject

/**
 * 分账草稿的两级存储（内存 + SharedPreferences），可脱离 Activity 单测。
 *
 * 由 `PendingListActivity` 抽取，行为一字不差平移：
 * - 内存命中优先，未命中时从落盘恢复并回填内存（原 `getOrPut + loadPersistedSplitDraft` 口径）；
 * - 落盘为空/缺失/损坏时一律视为空草稿，不抛异常（原 `runCatching … getOrElse` 口径）；
 * - 空草稿落盘 = 删键（原 `persistSplitDraft` 空分支口径）；
 * - 移除 = 清内存 + 删键（原 `splitDrafts.remove + clearPersistedSplitDraft` 口径）；
 * - 键格式 `split_draft_<captureId>` 与既有落盘数据兼容，不迁移。
 *
 * 气泡（无 Activity 实例）通过 [saveDirect] / [clearDirect] / [loadDirect] 直接读写同一份
 * prefs，App 侧 `PendingListActivity` 在 `onResume` 调 [invalidateMemory] 丢弃旧缓存，
 * 保证「气泡拆单 → 进 App 细调」读到的一定是最新草稿。
 *
 * @param prefsRead 按完整 prefs 键读取原始字符串（Activity 侧接 `splitPrefs().getString`）。
 * @param prefsWrite 按完整 prefs 键写入；value 为 null 表示删键（Activity 侧接 `edit().putString/remove`）。
 */
class SplitDraftStore(
    private val prefsRead: (key: String) -> String?,
    private val prefsWrite: (key: String, value: String?) -> Unit,
) {

    private val memory: MutableMap<String, MutableList<SplitItem>> = mutableMapOf()

    /** 取草稿可变列表：内存命中优先，否则从落盘恢复（空/坏数据 → 空列表并回填内存）。 */
    fun drafts(captureId: String): MutableList<SplitItem> =
        memory.getOrPut(captureId) { decode(prefsRead(keyFor(captureId))) }

    /** 仅看内存是否有缓存（落盘用；不触发磁盘加载，原 `splitDrafts[captureId]` 口径）。 */
    fun cached(captureId: String): MutableList<SplitItem>? = memory[captureId]

    /** 落盘单条：空草稿删键（原 `persistSplitDraft` 口径）。 */
    fun persist(captureId: String) {
        val items = memory[captureId]
        prefsWrite(keyFor(captureId), if (items.isNullOrEmpty()) null else encode(items))
    }

    /** 落盘全部内存草稿（原 `persistAllSplitDrafts` 口径）。 */
    fun persistAll() {
        memory.keys.toList().forEach { persist(it) }
    }

    /** 移除：清内存 + 删键（原 `remove + clearPersistedSplitDraft` 口径）。 */
    fun remove(captureId: String) {
        memory.remove(captureId)
        prefsWrite(keyFor(captureId), null)
    }

    /**
     * 从磁盘重新读取并刷新内存缓存；磁盘为空/损坏时回空列表。
     * 供 App 侧在气泡写过草稿后强制对齐磁盘（[invalidateMemory] 的按需版本）。
     */
    fun reload(captureId: String): MutableList<SplitItem> {
        val loaded = decode(prefsRead(keyFor(captureId)))
        memory[captureId] = loaded
        return loaded
    }

    /**
     * 清空内存缓存但不动磁盘。
     * `PendingListActivity.onResume` 调用：气泡刚写入的最新草稿必须在下次 `drafts()` 时从磁盘读回，
     * 不能被进程内旧缓存盖住。
     */
    fun invalidateMemory() {
        memory.clear()
    }

    companion object {
        /** 拆分草稿所在 prefs 文件名（与既有落盘完全一致，禁止改名）。 */
        const val PREFS_NAME = "capture_plugin_prefs"

        /** Prefs 键格式（与既有落盘数据兼容，禁止改名）。 */
        fun keyFor(captureId: String): String = "split_draft_$captureId"

        /** 气泡/App 共用的 prefs 入口。 */
        fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        /** 气泡侧保存：空列表删键，`apply()` 异步落盘。 */
        fun saveDirect(context: Context, captureId: String, items: List<SplitItem>) =
            writeDraft(prefsWriteFor(context), captureId, items)

        /** 气泡侧清理（入账成功 / 用户主动放弃）：删键。 */
        fun clearDirect(context: Context, captureId: String) =
            writeDraft(prefsWriteFor(context), captureId, emptyList())

        /** 气泡侧读取（无内存缓存），返回可变列表便于复用编辑逻辑。 */
        fun loadDirect(context: Context, captureId: String): MutableList<SplitItem> =
            readDraft({ key -> prefs(context).getString(key, null) }, captureId)

        /** 写入器工厂：Activity 侧也可复用，避免两套 prefs 口径。 */
        fun prefsWriteFor(context: Context): (key: String, value: String?) -> Unit {
            val prefs = prefs(context)
            return { key, value ->
                if (value == null) prefs.edit().remove(key).apply()
                else prefs.edit().putString(key, value).apply()
            }
        }

        /** 写入草稿（空列表 = 删键）；抽成静态函数便于单测覆盖 `saveDirect` / `clearDirect` 口径。 */
        internal fun writeDraft(writer: (key: String, value: String?) -> Unit, captureId: String, items: List<SplitItem>) {
            writer(keyFor(captureId), if (items.isEmpty()) null else encode(items))
        }

        /** 读取草稿；抽成静态函数便于单测覆盖 `loadDirect` 口径。 */
        internal fun readDraft(reader: (key: String) -> String?, captureId: String): MutableList<SplitItem> =
            decode(reader(keyFor(captureId)))

        /** 编码：空分类写 `""`，解码时回 null（原 `put/get` 口径）；source 缺省不写键。 */
        fun encode(items: List<SplitItem>): String {
            val arr = JSONArray()
            items.forEach { sub ->
                arr.put(
                    JSONObject().apply {
                        put("name", sub.name)
                        put("amountCents", sub.amountCents)
                        put("categoryName", sub.categoryName ?: "")
                        put("inferred", sub.inferred)
                        sub.source?.takeIf { it.isNotBlank() }?.let { put("source", it) }
                    },
                )
            }
            return arr.toString()
        }

        /** 解码：null/空串/损坏 JSON → 空列表，不抛异常（原 `runCatching` 口径）。 */
        fun decode(raw: String?): MutableList<SplitItem> {
            if (raw.isNullOrBlank()) return mutableListOf()
            return runCatching {
                val arr = JSONArray(raw)
                mutableListOf<SplitItem>().apply {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        add(
                            SplitItem(
                                name = obj.optString("name"),
                                amountCents = obj.optLong("amountCents", 0L),
                                categoryName = obj.optString("categoryName").takeIf { it.isNotBlank() },
                                inferred = obj.optBoolean("inferred", false),
                                // 旧 JSON 没有 source 键 → optString 返回 "" → null，保持兼容。
                                source = obj.optString("source").takeIf { it.isNotBlank() },
                            ),
                        )
                    }
                }
            }.getOrElse { mutableListOf() }
        }
    }
}
