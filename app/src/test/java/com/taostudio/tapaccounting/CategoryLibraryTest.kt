package com.taostudio.tapaccounting

import com.taostudio.tapaccounting.logic.CategoryIconAutoMatcher
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryLibraryTest {

    private val moduleRoot: File by lazy {
        listOf(File("."), File("app"), File(".."))
            .map { it.absoluteFile }
            .firstOrNull { File(it, "src/main/res/raw").isDirectory }
            ?: error("找不到 app 模块根目录，当前目录=${File(".").absolutePath}")
    }
    private val rawDir: File get() = File(moduleRoot, "src/main/res/raw")
    private val iconDir: File get() = File(moduleRoot, "src/main/assets/icons")
    private val mapFile: File get() = File(iconDir, "icon_map.json")

    private fun loadBuiltIn(): List<BuiltInCategory> {
        val f = File(rawDir, "category.json")
        assertTrue("缺少 category.json", f.isFile)
        return f.reader(Charsets.UTF_8).use(JsonUtils::parseBuiltInCategories)
    }

    private fun iconMap(): Map<String, String> {
        val json = JSONObject(mapFile.readText(Charsets.UTF_8))
        val m = mutableMapOf<String, String>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            m[k] = json.getString(k)
        }
        return m
    }

    private fun md5(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("MD5").digest(bytes)
        return d.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `parse group and type`() {
        val list = JsonUtils.parseBuiltInCategories(
            java.io.StringReader("""[{"name":"咖啡","icon":"https://example.com/a.png","type":"支出","group":"餐饮饮品"}]""")
        )
        assertEquals(1, list.size)
        assertEquals("支出", list[0].type)
        assertEquals("餐饮饮品", list[0].group)
    }

    @Test
    fun `category library size groups types are valid`() {
        val list = loadBuiltIn()
        assertTrue("新库应在 400~560 条，实际 ${list.size}", list.size in 400..560)
        val groups = list.map { it.group }.toSet()
        assertTrue("应有 14~16 个大组，实际 $groups", groups.size in 14..16)
        val expected = setOf(
            "蔬菜生鲜", "餐饮美食", "饮品甜点", "交通出行", "居家日用", "服饰美妆",
            "数码办公", "休闲娱乐", "运动健康", "医疗保健", "学习教育", "人情社交",
            "宠物母婴", "金融理财", "收入所得", "其他通用"
        )
        assertTrue("分组应为 14 大组子集，缺失=${expected - groups} 多余=${groups - expected}", groups.all { it in expected })
        for (g in expected) {
            assertTrue("分组 $g 不应为空", list.any { it.group == g })
        }
        val types = list.map { it.type }.toSet()
        assertTrue("type 应包含支出/收入/通用，实际 $types", types.containsAll(setOf("支出", "收入", "通用")))
        assertTrue(list.all { it.type in setOf("支出", "收入", "通用") })
        assertTrue(list.all { it.group.isNotBlank() && it.name.isNotBlank() && it.icon.isNotBlank() })
        assertEquals(list.size, list.map { it.name }.toSet().size)
        assertEquals(list.size, list.map { it.icon }.toSet().size)
    }

    @Test
    fun `category library visual md5 zero duplicate`() {
        val list = loadBuiltIn()
        val map = iconMap()
        val md5ToNames = mutableMapOf<String, MutableList<String>>()
        for (item in list) {
            val rel = map[item.icon] ?: error("图标缺映射：${item.name} -> ${item.icon}")
            val f = File(moduleRoot, "src/main/assets/$rel")
            assertTrue("图标文件缺失：$rel", f.isFile && f.length() > 0)
            val md = md5(f.readBytes())
            md5ToNames.getOrPut(md) { mutableListOf() }.add(item.name)
        }
        val dups = md5ToNames.filterValues { it.size > 1 }
        assertTrue("视觉 MD5 应 100% 不重复，重复组=${dups.entries.take(5).joinToString { it.key + "=" + it.value.toString() }}", dups.isEmpty())
    }

    @Test
    fun `required entries and matcher 100 percent hit`() {
        val list = loadBuiltIn()
        val names = list.map { it.name }.toSet()
        for (must in listOf("手办", "健身", "酒吧", "打车", "汽车充电", "咖啡", "奶茶", "宠物", "工资", "学习", "餐饮", "交通")) {
            assertTrue("新库缺必需条目：$must", must in names)
        }
        val keywords = listOf(
            "瑞幸", "霸王茶姬", "拼好饭", "海底捞", "撸串", "塔斯汀", "山姆", "微醺",
            "滴滴", "高铁", "特来电", "哈啰", "月供", "宽带", "顺丰", "铲屎",
            "Tony剪头", "采耳", "隐形眼镜", "原神抽卡", "剧本杀", "Livehouse", "ChatGPT",
            "泡泡玛特", "手办", "普拉提", "健身", "买花", "洗牙", "份子钱",
            "发薪", "年终奖", "定投", "报销", "考证", "寺庙香火", "违章", "停车费"
        )
        val missing = keywords.filter { kw ->
            CategoryIconAutoMatcher.match(kw, list).bestIconUrl == null
        }
        assertTrue("自动推荐应对常用词 100% 命中，缺失=$missing", missing.isEmpty())
    }

    @Test
    fun `old http fallback to first glyph`() {
        // 三个点/空仍走首字
        assertEquals("text://日", CategoryIcons.fallback(CategoryIcons.PLACEHOLDER_URL, "日常"))
        assertEquals("text://测", CategoryIcons.fallback("", "测试"))
        assertEquals(CategoryIcons.OTHER_ICON, CategoryIcons.fallback("", "其他"))
        assertNotNull(TextIconRenderer.urlFor("手办"))
        assertTrue(TextIconRenderer.isTextIcon(TextIconRenderer.urlFor("手办")))
        // 版本标记仅做标记，不覆盖 DB
        assertEquals(2, PrefsGeneralSupport.CATEGORY_SCHEMA_VERSION)
    }

    @Test
    fun `default category icons all bundled`() {
        val map = iconMap()
        val root = JSONObject(File(rawDir, "default_category.json").readText(Charsets.UTF_8))
        for (key in listOf("支出", "收入")) {
            val arr = root.optJSONArray(key)
            assertNotNull("default_category.json 缺 $key", arr)
            assertTrue("$key 不应为空", arr!!.length() > 0)
            for (i in 0 until arr.length()) {
                val icon = arr.getJSONObject(i).getString("icon")
                assertTrue("默认分类图标缺映射：$icon", map.containsKey(icon))
            }
        }
    }
}
