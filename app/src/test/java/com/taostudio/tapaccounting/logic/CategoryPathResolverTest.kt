package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.data.local.entity.Category
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「宠物 - 药品 / 医疗 - 药品」这类同名二级分类的回归测试：
 * 路径必须带父级才认，裸叶子名重名时一律判不了。
 */
class CategoryPathResolverTest {

    private val medical = Category(id = 10, name = "医疗", type = 0)
    private val pet = Category(id = 20, name = "宠物", type = 0)
    private val medicalDrug = Category(id = 11, name = "药品", type = 0, parentId = 10)
    private val petDrug = Category(id = 21, name = "药品", type = 0, parentId = 20)
    private val food = Category(id = 30, name = "吃的", type = 0)
    private val fruit = Category(id = 31, name = "水果", type = 0, parentId = 30)
    private val wifi = Category(id = 40, name = "Wi-Fi", type = 0)
    private val salary = Category(id = 50, name = "工资", type = 1)
    private val all = listOf(medical, pet, medicalDrug, petDrug, food, fruit, wifi, salary)

    @Test
    fun `duplicate leaf names resolve by parent`() {
        assertEquals(petDrug, CategoryPathResolver.resolve(all, 0, "宠物 - 药品"))
        assertEquals(medicalDrug, CategoryPathResolver.resolve(all, 0, "医疗 - 药品"))
        assertEquals(petDrug, CategoryPathResolver.resolve(all, 0, "宠物/药品"))
        assertEquals(medicalDrug, CategoryPathResolver.resolve(all, 0, "医疗 > 药品"))
    }

    @Test
    fun `bare duplicate leaf is ambiguous`() {
        assertNull(CategoryPathResolver.resolve(all, 0, "药品"))
    }

    @Test
    fun `unique leaf resolves without parent`() {
        assertEquals(fruit, CategoryPathResolver.resolve(all, 0, "水果"))
        assertEquals(fruit, CategoryPathResolver.resolve(all, 0, "吃的 - 水果"))
        assertEquals(fruit, CategoryPathResolver.resolve(all, 0, "吃的-水果"))
    }

    @Test
    fun `unknown parent falls back to unique leaf`() {
        assertEquals(fruit, CategoryPathResolver.resolve(all, 0, "不存在的父 - 水果"))
    }

    @Test
    fun `unknown parent with duplicate leaf stays unresolved`() {
        assertNull(CategoryPathResolver.resolve(all, 0, "不存在的父 - 药品"))
    }

    @Test
    fun `hyphenated name is not split`() {
        assertEquals(wifi, CategoryPathResolver.resolve(all, 0, "Wi-Fi"))
    }

    @Test
    fun `type mismatch returns null`() {
        assertNull(CategoryPathResolver.resolve(all, 1, "宠物 - 药品"))
        assertNull(CategoryPathResolver.resolve(all, 0, "工资"))
    }

    @Test
    fun `blank input returns null`() {
        assertNull(CategoryPathResolver.resolve(all, 0, ""))
        assertNull(CategoryPathResolver.resolve(all, 0, null))
    }

    @Test
    fun `refund prefix is ignored`() {
        assertEquals(fruit, CategoryPathResolver.resolve(all, 0, "退款：吃的 - 水果"))
    }

    @Test
    fun `display path includes parent`() {
        assertEquals("宠物 - 药品", CategoryPathResolver.displayPath(all, petDrug))
        assertEquals("吃的", CategoryPathResolver.displayPath(all, food))
    }
}
