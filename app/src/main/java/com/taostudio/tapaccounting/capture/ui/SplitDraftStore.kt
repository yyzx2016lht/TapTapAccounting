package com.taostudio.tapaccounting.capture.ui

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

    companion object {
        /** Prefs 键格式（与既有落盘数据兼容，禁止改名）。 */
        fun keyFor(captureId: String): String = "split_draft_$captureId"

        /** 编码：空分类写 `""`，解码时回 null（原 `put/get` 口径）。 */
        fun encode(items: List<SplitItem>): String {
            val arr = JSONArray()
            items.forEach { sub ->
                arr.put(
                    JSONObject().apply {
                        put("name", sub.name)
                        put("amountCents", sub.amountCents)
                        put("categoryName", sub.categoryName ?: "")
                        put("inferred", sub.inferred)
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
                            ),
                        )
                    }
                }
            }.getOrElse { mutableListOf() }
        }
    }
}
