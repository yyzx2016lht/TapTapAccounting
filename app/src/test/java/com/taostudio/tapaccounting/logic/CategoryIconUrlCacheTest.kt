package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.CategoryIcons
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Wave 3 第 2 项：图标 URL 缓存收口。
 *
 * 不变量：
 * - `key` 全仓统一为 `type|name`，首页/资产详情/统计页共用同一缓存；
 * - [CategoryIcons.bumpRevision] 后整表失效，下一次 get 即返回 null 并触发重解析，
 *   换图标后各页实时刷新。
 */
class CategoryIconUrlCacheTest {

    @Test
    fun `key format is type pipe name`() {
        assertEquals("0|餐饮", CategoryIconUrlCache.key("餐饮", 0))
        assertEquals("1|工资", CategoryIconUrlCache.key("工资", 1))
    }

    @Test
    fun `put then get round trips`() {
        val key = CategoryIconUrlCache.key("单测-缓存往返-${System.nanoTime()}", 0)
        assertNull(CategoryIconUrlCache.get(key))
        CategoryIconUrlCache.put(key, "assets://icons/food.png")
        assertEquals("assets://icons/food.png", CategoryIconUrlCache.get(key))
    }

    @Test
    fun `overwrite returns latest`() {
        val key = CategoryIconUrlCache.key("单测-覆盖-${System.nanoTime()}", 1)
        CategoryIconUrlCache.put(key, "old")
        CategoryIconUrlCache.put(key, "new")
        assertEquals("new", CategoryIconUrlCache.get(key))
    }

    @Test
    fun `bumpRevision invalidates everything`() {
        val key = CategoryIconUrlCache.key("单测-失效-${System.nanoTime()}", 0)
        CategoryIconUrlCache.put(key, "cached-icon")
        assertEquals("cached-icon", CategoryIconUrlCache.get(key))
        CategoryIcons.bumpRevision()
        assertNull(CategoryIconUrlCache.get(key))
    }
}
