package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient.SplitItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 切片 3：分账草稿两级存储（内存 + prefs 落盘往返）。
 *
 * 口径与 `PendingListActivity` 原实现一字对齐：键格式、空分类 `""` 互转、
 * 空草稿删键、损坏 JSON 吞错置空。prefs 后端用内存 Map 伪造，不依赖 Activity。
 */
class SplitDraftStoreTest {

    private fun memoryBacked(): Pair<SplitDraftStore, MutableMap<String, String?>> {
        val backing = mutableMapOf<String, String?>()
        val store = SplitDraftStore(
            prefsRead = { key -> backing[key] },
            prefsWrite = { key, value ->
                if (value == null) backing.remove(key) else backing[key] = value
            },
        )
        return store to backing
    }

    private fun sampleItems() = mutableListOf(
        SplitItem(name = "火锅", amountCents = 12000L, categoryName = "餐饮", inferred = false),
        SplitItem(name = "差额调整", amountCents = 500L, categoryName = null, inferred = true),
    )

    @Test
    fun `key format stays compatible with existing persisted data`() {
        assertEquals("split_draft_cap-1", SplitDraftStore.keyFor("cap-1"))
    }

    @Test
    fun `encode decode round trip preserves fields`() {
        val items = sampleItems()
        val decoded = SplitDraftStore.decode(SplitDraftStore.encode(items))
        assertEquals(items, decoded)
    }

    @Test
    fun `blank category decodes to null`() {
        val decoded = SplitDraftStore.decode(
            SplitDraftStore.encode(listOf(SplitItem("x", 100L, null, false))),
        )
        assertEquals(1, decoded.size)
        assertNull(decoded[0].categoryName)
    }

    @Test
    fun `decode tolerates null blank and corrupt input`() {
        assertTrue(SplitDraftStore.decode(null).isEmpty())
        assertTrue(SplitDraftStore.decode("").isEmpty())
        assertTrue(SplitDraftStore.decode("   ").isEmpty())
        assertTrue(SplitDraftStore.decode("not-json{{{").isEmpty())
        assertTrue(SplitDraftStore.decode("[{\"name\":").isEmpty())
    }

    @Test
    fun `persist then cold load restores drafts`() {
        val (store, backing) = memoryBacked()
        store.drafts("cap-1").addAll(sampleItems())
        store.persist("cap-1")
        assertTrue(backing.containsKey(SplitDraftStore.keyFor("cap-1")))

        // 新实例（空内存）从落盘恢复。
        val (cold, _) = memoryBacked()
        // 共用同一后端：把引用换过去模拟同一 prefs 文件。
        val coldStore = SplitDraftStore(
            prefsRead = { key -> backing[key] },
            prefsWrite = { key, value ->
                if (value == null) backing.remove(key) else backing[key] = value
            },
        )
        assertEquals(sampleItems(), coldStore.drafts("cap-1"))
        // 无关 id 互不干扰。
        assertTrue(cold.drafts("unrelated").isEmpty())
    }

    @Test
    fun `persist empty drafts removes pref key`() {
        val (store, backing) = memoryBacked()
        backing[SplitDraftStore.keyFor("cap-1")] = "[{\"name\":\"x\",\"amountCents\":1}]"
        store.drafts("cap-1") // 加载进内存
        store.drafts("cap-1").clear()
        store.persist("cap-1")
        assertFalse(backing.containsKey(SplitDraftStore.keyFor("cap-1")))
    }

    @Test
    fun `remove clears memory and pref key`() {
        val (store, backing) = memoryBacked()
        store.drafts("cap-1").addAll(sampleItems())
        store.persist("cap-1")
        store.remove("cap-1")
        assertFalse(backing.containsKey(SplitDraftStore.keyFor("cap-1")))
        // 移除后重新取 → 空（不会从已删的落盘复活）。
        assertTrue(store.drafts("cap-1").isEmpty())
        assertFalse(backing.containsKey(SplitDraftStore.keyFor("cap-1")))
    }

    @Test
    fun `persistAll writes every cached draft`() {
        val (store, backing) = memoryBacked()
        store.drafts("a").add(SplitItem("a1", 100L, "餐饮", false))
        store.drafts("b").add(SplitItem("b1", 200L, null, true))
        store.persistAll()
        assertTrue(backing.containsKey(SplitDraftStore.keyFor("a")))
        assertTrue(backing.containsKey(SplitDraftStore.keyFor("b")))
    }

    @Test
    fun `different captureIds are isolated`() {
        val (store, _) = memoryBacked()
        store.drafts("a").add(SplitItem("a1", 100L, "餐饮", false))
        assertTrue(store.drafts("b").isEmpty())
        assertEquals(1, store.drafts("a").size)
    }

    @Test
    fun `cached does not trigger disk load`() {
        val (_, backing) = memoryBacked()
        backing[SplitDraftStore.keyFor("cap-9")] = "[{\"name\":\"x\",\"amountCents\":1}]"
        val (store, _) = memoryBacked()
        // 新 store 共用后端：cached 只看内存，不读盘。
        val isolated = SplitDraftStore(
            prefsRead = { key -> backing[key] },
            prefsWrite = { key, value ->
                if (value == null) backing.remove(key) else backing[key] = value
            },
        )
        assertNull(isolated.cached("cap-9"))
        assertEquals(1, isolated.drafts("cap-9").size)
        assertEquals(store.cached("nothing"), null)
    }
}
