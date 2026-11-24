package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.BuiltInCategory
import com.taostudio.tapaccounting.CategoryIcons
import com.taostudio.tapaccounting.JsonUtils
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryIconAutoMatcherTest {

    private val sampleIcons = listOf(
        BuiltInCategory("其他", CategoryIcons.PLACEHOLDER_URL),
        BuiltInCategory("日常", "http://res3.qianjiapp.com/cateic_richang2.png"),
        BuiltInCategory("空图标", ""),
        BuiltInCategory("文字图标", "text://文"),
        BuiltInCategory("四格", CategoryIcons.OTHER_ICON),
        BuiltInCategory("咖啡", "https://example.com/coffee.png"),
        BuiltInCategory("奶茶", "https://example.com/milktea.png"),
        BuiltInCategory("茶", "https://example.com/tea.png"),
        BuiltInCategory("水", "https://example.com/water.png"),
        BuiltInCategory("饮料", "https://example.com/drink.png"),
        BuiltInCategory("外卖", "https://example.com/takeout.png"),
        BuiltInCategory("面食", "https://example.com/noodle.png"),
        BuiltInCategory("饮食", "https://example.com/food.png"),
        BuiltInCategory("火锅", "https://example.com/hotpot.png"),
        BuiltInCategory("烧烤", "https://example.com/bbq.png"),
        BuiltInCategory("汉堡", "https://example.com/burger.png"),
        BuiltInCategory("蛋糕", "https://example.com/cake.png"),
        BuiltInCategory("面包", "https://example.com/bread.png"),
        BuiltInCategory("甜点", "https://example.com/dessert.png"),
        BuiltInCategory("蔬菜", "https://example.com/veggie.png"),
        BuiltInCategory("购物", "https://example.com/shopping.png"),
        BuiltInCategory("水果", "https://example.com/fruit.png"),
        BuiltInCategory("酒类", "https://example.com/alcohol.png"),
        BuiltInCategory("打车", "https://example.com/taxi.png"),
        BuiltInCategory("火车", "https://example.com/train.png"),
        BuiltInCategory("飞机", "https://example.com/flight.png"),
        BuiltInCategory("旅行", "https://example.com/travel.png"),
        BuiltInCategory("交通", "https://example.com/transit.png"),
        BuiltInCategory("汽车", "https://example.com/car.png"),
        BuiltInCategory("汽车加油", "https://example.com/fuel.png"),
        BuiltInCategory("汽车充电", "https://example.com/ev_charge.png"),
        BuiltInCategory("汽车停车费", "https://example.com/parking.png"),
        BuiltInCategory("汽车保险", "https://example.com/car_ins.png"),
        BuiltInCategory("汽车罚款", "https://example.com/car_fine.png"),
        BuiltInCategory("共享单车", "https://example.com/bike.png"),
        BuiltInCategory("房贷", "https://example.com/mortgage.png"),
        BuiltInCategory("房租", "https://example.com/rent.png"),
        BuiltInCategory("物业费", "https://example.com/property.png"),
        BuiltInCategory("网络", "https://example.com/network.png"),
        BuiltInCategory("水电煤", "https://example.com/utilities.png"),
        BuiltInCategory("电费", "https://example.com/electric.png"),
        BuiltInCategory("快递", "https://example.com/express.png"),
        BuiltInCategory("清洁", "https://example.com/clean.png"),
        BuiltInCategory("宠物", "https://example.com/pet.png"),
        BuiltInCategory("猫粮", "https://example.com/catfood.png"),
        BuiltInCategory("纸尿裤", "https://example.com/diaper.png"),
        BuiltInCategory("奶粉", "https://example.com/milkpowder.png"),
        BuiltInCategory("理发", "https://example.com/haircut.png"),
        BuiltInCategory("美发", "https://example.com/hair.png"),
        BuiltInCategory("美甲", "https://example.com/nail.png"),
        BuiltInCategory("医美", "https://example.com/med_beauty.png"),
        BuiltInCategory("美容", "https://example.com/beauty.png"),
        BuiltInCategory("桑拿", "https://example.com/sauna.png"),
        BuiltInCategory("SPA", "https://example.com/spa.png"),
        BuiltInCategory("眼镜", "https://example.com/glasses.png"),
        BuiltInCategory("游戏", "https://example.com/game.png"),
        BuiltInCategory("电影", "https://example.com/movie.png"),
        BuiltInCategory("K歌", "https://example.com/ktv.png"),
        BuiltInCategory("演出", "https://example.com/show.png"),
        BuiltInCategory("会员", "https://example.com/vip.png"),
        BuiltInCategory("iCloud", "https://example.com/icloud.png"),
        BuiltInCategory("数码", "https://example.com/digital.png"),
        BuiltInCategory("手机", "https://example.com/phone.png"),
        BuiltInCategory("手机配件", "https://example.com/phone_acc.png"),
        BuiltInCategory("盲盒", "https://example.com/blindbox.png"),
        BuiltInCategory("相机", "https://example.com/camera.png"),
        BuiltInCategory("健身房", "https://example.com/gym.png"),
        BuiltInCategory("健身器材", "https://example.com/gym_gear.png"),
        BuiltInCategory("瑜伽", "https://example.com/yoga.png"),
        BuiltInCategory("露营", "https://example.com/camping.png"),
        BuiltInCategory("花卉", "https://example.com/flower.png"),
        BuiltInCategory("药品", "https://example.com/medicine.png"),
        BuiltInCategory("医疗", "https://example.com/medical.png"),
        BuiltInCategory("人情", "https://example.com/social.png"),
        BuiltInCategory("红包", "https://example.com/redpacket.png"),
        BuiltInCategory("工资", "https://example.com/salary.png"),
        BuiltInCategory("奖金", "https://example.com/bonus.png"),
        BuiltInCategory("闲鱼", "https://example.com/xianyu.png"),
        BuiltInCategory("理财", "https://example.com/finance.png"),
        BuiltInCategory("基金", "https://example.com/fund.png"),
        BuiltInCategory("发票", "https://example.com/invoice.png"),
        BuiltInCategory("学习", "https://example.com/study.png"),
        BuiltInCategory("书籍", "https://example.com/book.png"),
        BuiltInCategory("捐赠", "https://example.com/donate.png"),
        BuiltInCategory("祈福", "https://example.com/pray.png"),
        BuiltInCategory("手续费", "https://example.com/fee.png")
    )

    @Test
    fun `blank input returns empty match and no recommendations`() {
        val result = CategoryIconAutoMatcher.match("   ", sampleIcons, "https://example.com/food.png", "餐饮")
        assertNull(result.bestIconUrl)
        assertNull(result.matchedItem)
        assertTrue(result.recommendations.isEmpty())
    }

    @Test
    fun `placeholders empty and text icons are excluded from matching`() {
        assertNull(CategoryIconAutoMatcher.match("其他", sampleIcons).bestIconUrl)
        assertNull(CategoryIconAutoMatcher.match("日常", sampleIcons).bestIconUrl)
        assertNull(CategoryIconAutoMatcher.match("空图标", sampleIcons).bestIconUrl)
        assertNull(CategoryIconAutoMatcher.match("文字图标", sampleIcons).bestIconUrl)
        assertNull(CategoryIconAutoMatcher.match("四格", sampleIcons).bestIconUrl)
    }

    @Test
    fun `tier 1 exact match handles case insensitivity and single character names`() {
        val spa = CategoryIconAutoMatcher.match("spa", sampleIcons)
        assertEquals("https://example.com/spa.png", spa.bestIconUrl)
        assertEquals("SPA", spa.matchedItem?.name)

        val tea = CategoryIconAutoMatcher.match("茶", sampleIcons)
        assertEquals("https://example.com/tea.png", tea.bestIconUrl)
        assertEquals("茶", tea.matchedItem?.name)
    }

    @Test
    fun `tier 2 prefers longer forward substring and prefers forward over reverse`() {
        val phoneAcc = CategoryIconAutoMatcher.match("买手机配件", sampleIcons)
        assertEquals("https://example.com/phone_acc.png", phoneAcc.bestIconUrl)
        assertTrue(phoneAcc.recommendations.any { it.name == "手机" })

        val applePhone = CategoryIconAutoMatcher.match("苹果手机", sampleIcons)
        assertEquals("https://example.com/phone.png", applePhone.bestIconUrl)

        val gym = CategoryIconAutoMatcher.match("健身", sampleIcons)
        assertEquals("https://example.com/gym.png", gym.bestIconUrl)

        val utilities = CategoryIconAutoMatcher.match("水电", sampleIcons)
        assertEquals("https://example.com/utilities.png", utilities.bestIconUrl)
    }

    @Test
    fun `single character items do not cause false substring matches`() {
        val singleChar = CategoryIconAutoMatcher.match("电", sampleIcons)
        assertNull(singleChar.bestIconUrl)

        val boiledFish = CategoryIconAutoMatcher.match("水煮鱼", sampleIcons)
        assertNull(boiledFish.bestIconUrl)

        val chabaidao = CategoryIconAutoMatcher.match("茶百道", sampleIcons)
        assertEquals("https://example.com/milktea.png", chabaidao.bestIconUrl)
    }

    @Test
    fun `tier 3 colloquial and brand dictionary matches across daily categories`() {
        val expected = mapOf(
            "瑞幸" to "咖啡",
            "星巴克冰拿铁" to "咖啡",
            "霸王茶姬" to "奶茶",
            "拼好饭" to "外卖",
            "海底捞" to "火锅",
            "撸串" to "烧烤",
            "塔斯汀" to "汉堡",
            "山姆" to "蔬菜",
            "微醺" to "酒类",
            "滴滴" to "打车",
            "高铁" to "火车",
            "特来电" to "汽车充电",
            "哈啰" to "共享单车",
            "月供" to "房贷",
            "宽带" to "物业费",
            "顺丰" to "快递",
            "铲屎" to "宠物",
            "Tony剪头" to "理发",
            "采耳" to "桑拿",
            "隐形眼镜" to "眼镜",
            "原神抽卡" to "游戏",
            "剧本杀" to "电影",
            "Livehouse" to "演出",
            "ChatGPT" to "网络",
            "泡泡玛特" to "盲盒",
            "普拉提" to "瑜伽",
            "买花" to "花卉",
            "洗牙" to "药品",
            "份子钱" to "人情",
            "发薪" to "工资",
            "年终奖" to "奖金",
            "定投" to "理财",
            "报销" to "发票",
            "考证" to "学习",
            "寺庙香火" to "捐赠",
            "违章" to "汽车罚款"
        )

        expected.forEach { (input, targetName) ->
            val result = CategoryIconAutoMatcher.match(input, sampleIcons)
            assertEquals("Expected '$input' to match '$targetName'", targetName, result.matchedItem?.name)
        }
    }

    @Test
    fun `ascii word boundary prevents unrelated English words from matching short keys`() {
        assertNull(CategoryIconAutoMatcher.match("Wait", sampleIcons).bestIconUrl)
        assertNull(CategoryIconAutoMatcher.match("Email", sampleIcons).bestIconUrl)

        val aiTool = CategoryIconAutoMatcher.match("AI助手", sampleIcons)
        assertEquals("https://example.com/network.png", aiTool.bestIconUrl)
    }

    @Test
    fun `richer builtInIcons with extra life icons takes precedence in synonym target order`() {
        val enriched = sampleIcons + listOf(
            BuiltInCategory("AI工具", "https://example.com/ai_tool.png"),
            BuiltInCategory("烘焙", "https://example.com/bakery.png"),
            BuiltInCategory("牙科", "https://example.com/dental.png")
        )

        assertEquals("AI工具", CategoryIconAutoMatcher.match("ChatGPT", enriched).matchedItem?.name)
        assertEquals("烘焙", CategoryIconAutoMatcher.match("吐司", enriched).matchedItem?.name)
        assertEquals("牙科", CategoryIconAutoMatcher.match("正畸", enriched).matchedItem?.name)
    }

    @Test
    fun `recommendations are deduplicated capped at 6 and include parent icon thoughtfully`() {
        val carResult = CategoryIconAutoMatcher.match(
            rawName = "汽车",
            builtInIcons = sampleIcons,
            parentIconUrl = "https://example.com/transit.png",
            parentName = "交通出行"
        )
        assertEquals("https://example.com/car.png", carResult.bestIconUrl)
        assertEquals(6, carResult.recommendations.size)
        assertEquals(
            carResult.recommendations.size,
            carResult.recommendations.map { it.icon }.toSet().size
        )
        assertTrue(carResult.recommendations.any { it.name == "交通出行（沿用）" && it.icon == "https://example.com/transit.png" })

        val noMatchWithParent = CategoryIconAutoMatcher.match(
            rawName = "完全未知分类XYZ",
            builtInIcons = sampleIcons,
            parentIconUrl = "https://example.com/food.png",
            parentName = "餐饮"
        )
        assertNull(noMatchWithParent.bestIconUrl)
        assertNull(noMatchWithParent.matchedItem)
        assertEquals(1, noMatchWithParent.recommendations.size)
        assertEquals("餐饮（沿用）", noMatchWithParent.recommendations.first().name)
        assertEquals("https://example.com/food.png", noMatchWithParent.recommendations.first().icon)
    }

    @Test
    fun `parent icon is omitted when invalid or already present in recommendations`() {
        val duplicateParent = CategoryIconAutoMatcher.match(
            rawName = "瑞幸",
            builtInIcons = sampleIcons,
            parentIconUrl = "https://example.com/coffee.png",
            parentName = "咖啡馆"
        )
        assertFalse(duplicateParent.recommendations.any { it.name.endsWith("（沿用）") })
        assertEquals(1, duplicateParent.recommendations.count { it.icon == "https://example.com/coffee.png" })

        val placeholderParent = CategoryIconAutoMatcher.match(
            rawName = "完全未知分类XYZ",
            builtInIcons = sampleIcons,
            parentIconUrl = CategoryIcons.PLACEHOLDER_URL,
            parentName = "其他"
        )
        assertTrue(placeholderParent.recommendations.isEmpty())

        val textParent = CategoryIconAutoMatcher.match(
            rawName = "完全未知分类XYZ",
            builtInIcons = sampleIcons,
            parentIconUrl = "text://测",
            parentName = "测试"
        )
        assertTrue(textParent.recommendations.isEmpty())
    }

    @Test
    fun `matches cleanly against real res raw category json`() {
        val rawFile = listOf(File("src/main/res/raw/category.json"), File("app/src/main/res/raw/category.json"))
            .firstOrNull { it.isFile }
        assertNotNull("Cannot find res/raw/category.json", rawFile)

        val realIcons = rawFile!!.reader(Charsets.UTF_8).use(JsonUtils::parseBuiltInCategories)
        assertTrue(realIcons.isNotEmpty())

        assertEquals("咖啡", CategoryIconAutoMatcher.match("瑞幸", realIcons).matchedItem?.name)
        assertEquals("奶茶", CategoryIconAutoMatcher.match("霸王茶姬", realIcons).matchedItem?.name)
        assertEquals("打车", CategoryIconAutoMatcher.match("滴滴", realIcons).matchedItem?.name)
        assertEquals("汽车充电", CategoryIconAutoMatcher.match("特来电", realIcons).matchedItem?.name)
        assertEquals("汽车停车费", CategoryIconAutoMatcher.match("停车费", realIcons).matchedItem?.name)
        assertEquals("宠物", CategoryIconAutoMatcher.match("猫罐头", realIcons).matchedItem?.name)
        assertEquals("工资", CategoryIconAutoMatcher.match("发薪", realIcons).matchedItem?.name)
        assertNull(CategoryIconAutoMatcher.match("其他", realIcons).bestIconUrl)
    }
}
