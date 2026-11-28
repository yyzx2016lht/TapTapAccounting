package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient.SplitItem
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient.SplitItemSource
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

    @Test
    fun `encode decode keeps source for new data`() {
        val items = mutableListOf(
            SplitItem("火锅", 12000L, "餐饮", false, SplitItemSource.AI),
            SplitItem("打车", 1500L, "交通", false, SplitItemSource.RULE),
        )
        val decoded = SplitDraftStore.decode(SplitDraftStore.encode(items))
        assertEquals(items, decoded)
        assertEquals(SplitItemSource.AI, decoded[0].source)
    }

    @Test
    fun `decode old json without source stays compatible`() {
        val legacy = "[{\"name\":\"火锅\",\"amountCents\":12000,\"categoryName\":\"餐饮\",\"inferred\":false}]"
        val decoded = SplitDraftStore.decode(legacy)
        assertEquals(1, decoded.size)
        assertEquals("火锅", decoded[0].name)
        assertNull(decoded[0].source)
    }

    @Test
    fun `invalidateMemory picks up drafts written externally by the bubble`() {
        val (store, backing) = memoryBacked()
        // App 侧先缓存旧草稿。
        store.drafts("cap-1").add(SplitItem("旧", 100L, null, false))
        assertEquals(1, store.drafts("cap-1").size)

        // 气泡侧（无 Activity，直接写同一个 prefs 文件）落盘新草稿。
        backing[SplitDraftStore.keyFor("cap-1")] = SplitDraftStore.encode(sampleItems())

        // 不失效内存 → 仍是旧值；失效后 → 读到气泡最新的两条。
        assertEquals(1, store.drafts("cap-1").size)
        store.invalidateMemory()
        assertEquals(sampleItems(), store.drafts("cap-1"))
    }

    @Test
    fun `reload refreshes memory from disk`() {
        val (store, backing) = memoryBacked()
        store.drafts("cap-1").add(SplitItem("旧", 100L, null, false))

        backing[SplitDraftStore.keyFor("cap-1")] =
            SplitDraftStore.encode(listOf(SplitItem("新", 900L, "餐饮", false, SplitItemSource.AI)))

        val reloaded = store.reload("cap-1")
        assertEquals("新", reloaded.first().name)
        assertEquals(900L, reloaded.first().amountCents)
        // 内存已被刷新，后续 drafts() 不再返回旧值。
        assertEquals("新", store.drafts("cap-1").first().name)
    }

    @Test
    fun `save and clear direct-style writes remove key when empty`() {
        val backing = mutableMapOf<String, String?>()
        val writer = prefsWriter(backing)

        SplitDraftStore.writeDraft(writer, "cap-1", sampleItems())
        assertTrue(backing.containsKey(SplitDraftStore.keyFor("cap-1")))
        assertEquals(2, SplitDraftStore.readDraft({ key -> backing[key] }, "cap-1").size)

        // 空列表 = 删键（saveDirect 空草稿 / clearDirect 同一口径）。
        SplitDraftStore.writeDraft(writer, "cap-1", emptyList())
        assertFalse(backing.containsKey(SplitDraftStore.keyFor("cap-1")))
        assertTrue(SplitDraftStore.readDraft({ key -> backing[key] }, "cap-1").isEmpty())
    }

    @Test
    fun `remove still clears memory and key after external write`() {
        val (store, backing) = memoryBacked()
        store.drafts("cap-1").addAll(sampleItems())
        store.persist("cap-1")
        store.remove("cap-1")
        store.invalidateMemory()
        assertFalse(backing.containsKey(SplitDraftStore.keyFor("cap-1")))
        assertTrue(store.drafts("cap-1").isEmpty())
    }

    private fun prefsWriter(backing: MutableMap<String, String?>): (String, String?) -> Unit =
        { key, value -> if (value == null) backing.remove(key) else backing[key] = value }
}
