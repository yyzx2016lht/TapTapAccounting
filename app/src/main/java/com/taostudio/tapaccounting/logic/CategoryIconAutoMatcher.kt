package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.BuiltInCategory
import com.taostudio.tapaccounting.CategoryIcons
import com.taostudio.tapaccounting.TextIconRenderer

data class AutoIconMatchResult(
    val bestIconUrl: String?,
    val matchedItem: BuiltInCategory?,
    val recommendations: List<BuiltInCategory>
)

/**
 * 0ms 离线分类图标自动匹配器（纯 Kotlin，不依赖 Android 框架）。
 *
 * 按 4 层优先级从内置图标库中匹配最贴合的名称：
 * 1. 精确匹配（忽略大小写）
 * 2. 直接子串匹配（优先「输入包含图标名」，其次「图标名包含输入」；单字仅允许精确匹配或同义词表）
 * 3. 生活高频口语/品牌同义词典（180+ 条映射，按关键词长度与匹配优先级排序）
 * 4. 子分类沿用父分类图标兜底（放进推荐列表首位或紧随命中项后，不强行覆盖无命中时的首字图标）
 */
object CategoryIconAutoMatcher {

    private const val MAX_RECOMMENDATIONS = 6
    private const val PARENT_RECOMMENDATION_SLOT_LIMIT = 4

    private data class SynonymRule(
        val keywords: List<String>,
        val targets: List<String>
    )

    private data class ScoredHit(
        val item: BuiltInCategory,
        val tier: Int,
        val primaryScore: Int,
        val secondaryScore: Int,
        val listIndex: Int
    )

    private val SYNONYM_RULES: List<SynonymRule> = listOf(
        // 餐饮 / 咖啡 / 茶饮 / 酒水
        SynonymRule(
            keywords = listOf(
                "瑞幸", "星巴克", "库迪", "拿铁", "美式", "手冲",
                "咖啡", "咖啡豆", "雀巢", "manner", "seesaw", "mstand",
                "蓝瓶", "卡布奇诺", "摩卡", "生椰", "冰美式", "espresso", "coffee"
            ),
            targets = listOf("咖啡", "饮料", "奶茶")
        ),
        SynonymRule(
            keywords = listOf(
                "喜茶", "霸王茶姬", "蜜雪", "蜜雪冰城", "一点点", "古茗", "茶百道",
                "奈雪", "果茶", "柠檬茶", "奶茶", "沪上阿姨", "书亦", "coco", "都可",
                "茶颜悦色", "益禾堂", "乐乐茶", "茉酸奶", "杨枝甘露", "珍珠奶茶"
            ),
            targets = listOf("奶茶", "茶饮", "饮料", "茶", "咖啡")
        ),
        SynonymRule(
            keywords = listOf("绿茶", "红茶", "乌龙茶", "普洱茶", "茶叶", "喝茶", "茶具", "茶馆", "茶"),
            targets = listOf("茶", "奶茶", "饮料")
        ),
        SynonymRule(
            keywords = listOf(
                "干饭", "食堂", "聚餐", "拼好饭", "盒饭", "快餐", "便当", "沙县",
                "冒菜", "麻辣烫", "螺蛳粉", "米线", "拉面", "面条", "黄焖鸡", "猪脚饭",
                "盖浇饭", "炒饭", "拌饭", "麻辣香锅", "酸菜鱼", "重庆小面", "米粉", "肠粉",
                "煎饼", "肉夹馍", "包子", "吃饭", "三餐", "美食", "下馆子", "餐饮",
                "自助餐", "日料", "寿司", "韩料", "川菜", "粤菜", "湘菜", "外卖",
                "饿了么", "美团", "美团外卖", "早饭", "午饭", "晚饭", "宵夜"
            ),
            targets = listOf("外卖", "面食", "餐饮", "饮食", "午餐", "晚餐", "早餐", "夜宵")
        ),
        SynonymRule(
            keywords = listOf("火锅", "海底捞", "串串", "巴奴", "呷哺", "小龙坎", "毛肚", "涮肉", "寿喜烧", "椰子鸡"),
            targets = listOf("火锅", "餐饮", "饮食")
        ),
        SynonymRule(
            keywords = listOf("烧烤", "烤肉", "撸串", "炸鸡", "烤串", "大排档", "小龙虾", "烤鱼", "铁板烧", "鸡排"),
            targets = listOf("烧烤", "餐饮", "饮食")
        ),
        SynonymRule(
            keywords = listOf(
                "麦当劳", "肯德基", "汉堡王", "塔斯汀", "披萨", "汉堡",
                "kfc", "金拱门", "华莱士", "达美乐", "必胜客", "德克士", "赛百味", "薯条"
            ),
            targets = listOf("汉堡", "食品", "餐饮", "饮食")
        ),
        SynonymRule(
            keywords = listOf(
                "甜品", "蛋糕", "面包", "烘焙", "糕点", "吐司", "好利来", "鲍师傅",
                "巴黎贝甜", "蛋挞", "可颂", "提拉米苏", "泡芙", "马卡龙", "慕斯",
                "月饼", "饼干", "甜食", "下午茶"
            ),
            targets = listOf("烘焙", "甜点", "蛋糕", "面包")
        ),
        SynonymRule(
            keywords = listOf("轻食", "沙拉", "减脂餐", "鸡胸肉", "波奇饭", "代餐", "蛋白棒"),
            targets = listOf("轻食", "蔬菜", "餐饮", "饮食")
        ),
        SynonymRule(
            keywords = listOf(
                "买菜", "菜市场", "生鲜", "叮咚", "朴朴", "盒马", "山姆",
                "沃尔玛", "永辉", "大润发", "小象超市", "多多买菜", "超市", "便利店",
                "全家", "711", "罗森", "菜篮子"
            ),
            targets = listOf("买菜", "蔬菜", "超市", "盒马鲜生", "购物", "柴米油盐")
        ),
        SynonymRule(
            keywords = listOf(
                "微醺", "精酿", "啤酒", "红酒", "白酒", "清吧", "蹦迪",
                "洋酒", "威士忌", "鸡尾酒", "梅子酒", "起泡酒", "夜店", "酒吧",
                "小酒馆", "喝酒", "茅台", "五粮液", "酒"
            ),
            targets = listOf("酒类", "酒吧")
        ),
        SynonymRule(
            keywords = listOf("水果", "车厘子", "草莓", "西瓜", "榴莲", "苹果", "香蕉", "葡萄", "芒果", "百果园"),
            targets = listOf("水果", "零食")
        ),
        SynonymRule(
            keywords = listOf("零食", "薯片", "辣条", "瓜子", "坚果", "三只松鼠", "良品铺子", "冰淇淋", "雪糕", "哈根达斯"),
            targets = listOf("零食", "雪糕", "巧克力")
        ),
        SynonymRule(
            keywords = listOf("矿泉水", "纯净水", "农夫山泉", "怡宝", "气泡水", "苏打水", "元气森林", "可乐", "雪碧", "红牛", "饮料"),
            targets = listOf("饮料", "矿泉水", "水")
        ),

        // 交通 / 出行 / 养车
        SynonymRule(
            keywords = listOf(
                "滴滴", "高德", "网约车", "顺风车", "花小猪", "出租",
                "出租车", "打的", "的士", "专车", "快车", "叫车", "打车", "t3出行", "曹操出行"
            ),
            targets = listOf("打车", "交通", "拼车", "代驾")
        ),
        SynonymRule(
            keywords = listOf("高铁", "动车", "12306", "车票", "火车票", "铁路", "火车"),
            targets = listOf("火车", "交通")
        ),
        SynonymRule(
            keywords = listOf("机票", "航班", "登机", "航司", "机场大巴", "机场快线", "值机", "托运", "飞机"),
            targets = listOf("飞机", "旅行", "交通")
        ),
        SynonymRule(
            keywords = listOf("地铁", "轻轨", "公交", "巴士", "乘车码", "交通卡", "一卡通", "八达通", "通勤", "出行", "路费"),
            targets = listOf("地铁", "公交", "交通")
        ),
        SynonymRule(
            keywords = listOf("etc", "过路费", "高速", "油费", "中石化", "中石油", "加油", "汽油", "柴油", "高速费", "通行费"),
            targets = listOf("汽车加油", "高速ETC", "汽车")
        ),
        SynonymRule(
            keywords = listOf("洗车", "保养", "修车", "4s", "4s店", "打蜡", "贴膜", "换胎", "补胎", "机油", "年检", "审车"),
            targets = listOf("洗车", "养车", "汽车", "汽车保险")
        ),
        SynonymRule(
            keywords = listOf("充电桩", "电车充电", "特来电", "星星充电", "超充", "换电", "新能源充电"),
            targets = listOf("汽车充电", "充电桩", "汽车")
        ),
        SynonymRule(
            keywords = listOf("停车", "车位", "地库", "临停"),
            targets = listOf("汽车停车费", "汽车")
        ),
        SynonymRule(
            keywords = listOf("停车费"),
            targets = listOf("汽车停车费", "物业费", "汽车")
        ),
        SynonymRule(
            keywords = listOf("单车", "哈啰", "美团单车", "青桔", "小蓝车", "骑车", "电动车"),
            targets = listOf("共享单车", "骑行", "自行车")
        ),

        // 住房 / 生活账单 / 家政
        SynonymRule(
            keywords = listOf("房贷", "按揭", "月供", "还贷", "商贷", "组合贷"),
            targets = listOf("房贷", "住房")
        ),
        SynonymRule(
            keywords = listOf("租房", "房租", "押金", "合租", "整租", "公寓", "自如", "贝壳", "民宿"),
            targets = listOf("房租", "租房", "押金", "住房")
        ),
        SynonymRule(
            keywords = listOf("物业", "宽带", "光纤", "物业费", "wifi", "路由器", "网费"),
            targets = listOf("物业费", "网费", "网络", "住房")
        ),
        SynonymRule(
            keywords = listOf("水电煤", "电费", "水费", "燃气", "暖气", "天然气", "煤气", "供暖", "水电费", "水电"),
            targets = listOf("水电", "水电煤", "电费", "水费", "燃气", "取暖")
        ),
        SynonymRule(
            keywords = listOf("快递", "顺丰", "菜鸟", "邮寄", "运费", "中通", "圆通", "申通", "韵达", "邮政", "ems", "丰巢", "寄件", "闪送", "跑腿"),
            targets = listOf("快递", "日用", "日用品")
        ),
        SynonymRule(
            keywords = listOf("搬家", "家政", "保洁", "维修", "开锁", "通下水道", "钟点工", "疏通", "家电维修", "换锁", "干洗"),
            targets = listOf("搬家", "维修", "清洁", "居家", "货拉拉", "服务费")
        ),
        SynonymRule(
            keywords = listOf("话费", "充话费", "流量", "手机卡", "电信", "移动", "联通"),
            targets = listOf("电话", "网络")
        ),
        SynonymRule(
            keywords = listOf("日用", "杂物", "牙刷", "毛巾", "拖把", "洗洁精", "垃圾袋", "抽纸", "卷纸", "卫生纸"),
            targets = listOf("日用品", "纸巾", "清洁剂", "洗衣液")
        ),

        // 宠物 / 育儿
        SynonymRule(
            keywords = listOf(
                "猫粮", "狗粮", "猫砂", "铲屎", "驱虫", "绝育", "猫罐头",
                "宠物美容", "撸猫", "猫咪", "小猫", "狗狗", "小狗", "猫条", "冻干", "猫", "狗"
            ),
            targets = listOf("宠物", "猫粮", "狗粮", "猫砂")
        ),
        SynonymRule(
            keywords = listOf(
                "尿不湿", "纸尿裤", "奶粉", "早教", "托班", "幼儿园", "母婴",
                "宝宝", "婴儿", "辅食", "童装", "绘本", "儿童乐园", "育儿"
            ),
            targets = listOf("育儿", "奶粉", "纸尿裤", "早教", "孩子", "奶瓶", "儿童")
        ),

        // 丽人 / 服饰 / 个护
        SynonymRule(
            keywords = listOf("理发", "剪头", "剃头", "烫发", "染发", "造型", "洗剪吹", "tony", "理发店"),
            targets = listOf("理发", "美发")
        ),
        SynonymRule(
            keywords = listOf("美甲", "美睫", "脱毛", "皮肤管理", "医美", "做指甲", "穿戴甲", "种睫毛", "光子嫩肤", "水光"),
            targets = listOf("美甲", "美睫", "医美", "美容", "水光针")
        ),
        SynonymRule(
            keywords = listOf("按摩", "足疗", "洗脚", "采耳", "spa", "汗蒸", "泡澡", "推拿", "正骨", "艾灸", "温泉", "汤泉", "足浴"),
            targets = listOf("桑拿", "SPA", "洗浴用品", "美容")
        ),
        SynonymRule(
            keywords = listOf("配镜", "隐形眼镜", "美瞳", "近视镜", "太阳镜", "墨镜", "验光"),
            targets = listOf("眼镜", "配镜")
        ),
        SynonymRule(
            keywords = listOf("穿搭", "买衣服", "上衣", "t恤", "卫衣", "衬衫", "牛仔裤", "羽绒服", "风衣", "西装", "运动服", "优衣库", "zara"),
            targets = listOf("服饰", "服装", "女装", "外套", "裤子")
        ),
        SynonymRule(
            keywords = listOf("球鞋", "运动鞋", "高跟鞋", "帆布鞋", "拖鞋", "皮鞋", "买鞋"),
            targets = listOf("鞋类", "球鞋", "运动鞋")
        ),
        SynonymRule(
            keywords = listOf("护肤", "护肤品", "化妆品", "彩妆", "底妆", "气垫", "遮瑕", "散粉", "卸妆", "水乳", "防晒霜"),
            targets = listOf("美妆", "美容", "面膜", "精华", "口红", "乳液")
        ),

        // 娱乐 / 订阅 / 数码 / 运动 / 户外
        SynonymRule(
            keywords = listOf(
                "steam", "王者", "王者荣耀", "原神", "崩铁", "抽卡", "皮肤", "点券",
                "switch", "ps5", "xbox", "电竞", "网吧", "网咖", "英雄联盟", "绝区零",
                "黑神话", "塞尔达", "任天堂", "氪金", "手游", "端游", "游戏"
            ),
            targets = listOf("游戏", "游戏主机", "娱乐")
        ),
        SynonymRule(
            keywords = listOf("剧本杀", "密室", "密室逃脱", "桌游", "ktv", "唱k", "看电影", "影院", "电影票", "抓娃娃", "电玩城"),
            targets = listOf("桌游", "电影", "K歌", "麻将", "台球", "娱乐")
        ),
        SynonymRule(
            keywords = listOf("演唱会", "音乐节", "话剧", "livehouse", "脱口秀", "展览", "博物馆", "音乐会", "漫展", "美术馆", "大麦", "猫眼"),
            targets = listOf("演唱会", "演出", "展览", "门票", "博物馆", "娱乐")
        ),
        SynonymRule(
            keywords = listOf(
                "会员", "vip", "b站", "大会员", "爱奇艺", "腾讯视频", "优酷", "芒果",
                "网易云", "qq音乐", "spotify", "apple", "apple music", "icloud",
                "网盘", "百度网盘", "夸克", "阿里云盘", "88vip", "plus会员", "netflix", "disney"
            ),
            targets = listOf("会员订阅", "会员", "会员服务", "网络", "云存储", "百度网盘", "iCloud", "哔哩哔哩", "爱奇艺", "腾讯视频", "优酷", "芒果TV")
        ),
        SynonymRule(
            keywords = listOf(
                "chatgpt", "claude", "openai", "gemini", "cursor", "ai", "api",
                "梯子", "机场", "vpn", "服务器", "域名", "vps",
                "copilot", "midjourney", "deepseek", "kimi", "豆包", "云服务", "翻墙", "代理"
            ),
            targets = listOf("AI工具", "云服务", "网络", "腾讯云", "数码")
        ),
        SynonymRule(
            keywords = listOf("手办", "盲盒", "泡泡玛特", "谷子", "周边", "乐高", "拼图", "popmart", "潮玩", "吃谷", "高达"),
            targets = listOf("盲盒", "手办", "玩具")
        ),
        SynonymRule(
            keywords = listOf("摄影", "胶卷", "相机", "镜头", "无人机", "拍立得", "富士", "佳能", "大疆", "dji", "约拍"),
            targets = listOf("摄影", "相机", "无人机", "数码")
        ),
        SynonymRule(
            keywords = listOf("普拉提", "撸铁", "私教", "健身卡", "健身", "举铁", "跑步", "马拉松", "帕梅拉", "蛋白粉"),
            targets = listOf("瑜伽", "健身", "健身房", "健身器材", "运动")
        ),
        SynonymRule(
            keywords = listOf("爬山", "徒步", "露营", "帐篷", "钓鱼", "野餐", "天幕", "登山", "溯溪", "路亚"),
            targets = listOf("露营", "徒步", "钓鱼", "户外装备")
        ),
        SynonymRule(
            keywords = listOf("鲜花", "花束", "买花", "绿植", "多肉", "玫瑰", "盆栽", "花店", "花"),
            targets = listOf("鲜花", "花卉", "绿植")
        ),
        SynonymRule(
            keywords = listOf("旅游", "度假", "出游", "自驾游", "游乐场", "迪士尼", "环球影城", "宾馆"),
            targets = listOf("旅行", "酒店", "门票")
        ),
        SynonymRule(
            keywords = listOf("电子产品", "笔记本", "macbook", "ipad", "平板", "显示器", "显卡", "硬盘", "内存"),
            targets = listOf("电脑", "数码", "手机", "电器")
        ),

        // 医疗 / 社交 / 职场 / 理财 / 学习 / 公益 / 税罚
        SynonymRule(
            keywords = listOf(
                "牙科", "看牙", "拔牙", "洗牙", "正畸", "补牙", "种植牙", "牙套",
                "体检", "挂号", "买药", "药店", "配药", "中药", "西药", "布洛芬",
                "看病", "门诊", "急诊", "住院", "医院"
            ),
            targets = listOf("牙科", "体检", "药品", "挂号", "就诊", "医疗")
        ),
        SynonymRule(
            keywords = listOf(
                "份子钱", "随礼", "彩礼", "红包", "发红包", "压岁钱", "孝敬",
                "给爸妈", "请客", "送礼", "婚礼", "伴手礼", "礼物", "孝顺"
            ),
            targets = listOf("人情", "红包", "压岁钱", "父母", "朋友", "请客", "发红包")
        ),
        SynonymRule(
            keywords = listOf("发薪", "薪水", "月薪", "底薪", "工资条", "发工资", "薪资", "基本工资"),
            targets = listOf("工资")
        ),
        SynonymRule(
            keywords = listOf("年终奖", "绩效", "提成", "分红", "季度奖", "全勤奖", "十三薪", "加班费", "津贴", "餐补", "房补"),
            targets = listOf("奖金", "提成", "分红", "补贴", "理财")
        ),
        SynonymRule(
            keywords = listOf("兼职", "副业", "私活", "外快", "接单", "稿费", "闲鱼", "二手", "转卖", "回血", "出闲置"),
            targets = listOf("兼职", "外快", "副业", "闲鱼", "转让")
        ),
        SynonymRule(
            keywords = listOf(
                "股票", "基金", "黄金", "定投", "理财", "国债", "利息", "收益",
                "a股", "美股", "港股", "etf", "余额宝", "零钱通", "存款", "金条", "积存金", "币圈"
            ),
            targets = listOf("理财", "基金", "股票", "黄金", "利息", "债券", "积存")
        ),
        SynonymRule(
            keywords = listOf("报销", "差旅", "垫付", "出差", "报销款"),
            targets = listOf("报销", "差旅", "发票", "应收")
        ),
        SynonymRule(
            keywords = listOf(
                "学费", "课程", "网课", "考证", "书本", "买书", "电子书",
                "补习", "辅导班", "雅思", "托福", "考研", "考公", "驾照", "驾校", "kindle", "书"
            ),
            targets = listOf("学习", "培训", "课程", "考试", "书籍", "书本")
        ),
        SynonymRule(
            keywords = listOf("捐款", "公益", "慈善", "寺庙", "香火", "水滴筹", "上香", "拜佛", "功德"),
            targets = listOf("捐款", "捐赠", "公益", "祈福")
        ),
        SynonymRule(
            keywords = listOf("罚款", "违章", "滞纳金", "税费", "个税", "违停", "扣分", "交税", "纳税", "个人所得税", "税"),
            targets = listOf("汽车罚款", "罚款", "税费", "退税", "关税", "手续费")
        ),
        SynonymRule(
            keywords = listOf("社保", "医保", "养老金", "重疾险", "医疗险", "意外险"),
            targets = listOf("保险", "医保", "汽车保险")
        ),
        SynonymRule(
            keywords = listOf("车险", "交强险", "商业险"),
            targets = listOf("汽车保险", "保险", "汽车")
        )
    )

    private val KEYWORD_ENTRY_COMPARATOR = compareByDescending<KeywordMatch> { it.isExact }
        .thenByDescending { it.keyword.length }
        .thenBy { it.matchIndex }

    private data class KeywordMatch(
        val keyword: String,
        val targets: List<String>,
        val isExact: Boolean,
        val matchIndex: Int
    )

    fun match(
        rawName: String,
        builtInIcons: List<BuiltInCategory>,
        parentIconUrl: String? = null,
        parentName: String? = null
    ): AutoIconMatchResult {
        val cleanName = rawName.trim()
        if (cleanName.isEmpty()) {
            return AutoIconMatchResult(bestIconUrl = null, matchedItem = null, recommendations = emptyList())
        }

        val validCandidates = builtInIcons.filter { item ->
            item.name.isNotBlank() &&
                item.icon.isNotBlank() &&
                item.icon != CategoryIcons.OTHER_ICON &&
                !CategoryIcons.isPlaceholder(item.icon) &&
                !TextIconRenderer.isTextIcon(item.icon)
        }

        val candidatesByLowerName = validCandidates
            .withIndex()
            .groupBy { it.value.name.trim().lowercase() }
        val scoredHits = mutableListOf<ScoredHit>()

        // Tier 1 & Tier 2: Exact and direct substring matches against built-in icons
        validCandidates.forEachIndexed { index, item ->
            val itemName = item.name.trim()
            if (itemName.equals(cleanName, ignoreCase = true)) {
                scoredHits += ScoredHit(
                    item = item,
                    tier = 1,
                    primaryScore = itemName.length,
                    secondaryScore = 0,
                    listIndex = index
                )
            } else if (cleanName.length >= 2 && itemName.length >= 2) {
                val forwardIdx = indexOfWithAsciiBoundary(cleanName, itemName)
                if (forwardIdx >= 0) {
                    // Prefer longer matched icon name, then earlier occurrence in input
                    scoredHits += ScoredHit(
                        item = item,
                        tier = 2,
                        primaryScore = 10_000 + itemName.length,
                        secondaryScore = -forwardIdx,
                        listIndex = index
                    )
                } else {
                    val reverseIdx = indexOfWithAsciiBoundary(itemName, cleanName)
                    if (reverseIdx >= 0) {
                        // Reverse match scores strictly below forward match; prefer shorter (closer) icon names
                        scoredHits += ScoredHit(
                            item = item,
                            tier = 2,
                            primaryScore = 1_000 - itemName.length,
                            secondaryScore = -reverseIdx,
                            listIndex = index
                        )
                    }
                }
            }
        }

        // Tier 3: Rich Chinese colloquial / brand synonym dictionary
        val keywordMatches = mutableListOf<KeywordMatch>()
        SYNONYM_RULES.forEach { rule ->
            rule.keywords.forEach { keyword ->
                val isExact = cleanName.equals(keyword, ignoreCase = true)
                val matchIndex = when {
                    isExact -> 0
                    keyword.length >= 2 -> indexOfWithAsciiBoundary(cleanName, keyword)
                    else -> -1
                }
                if (matchIndex >= 0) {
                    keywordMatches += KeywordMatch(
                        keyword = keyword,
                        targets = rule.targets,
                        isExact = isExact,
                        matchIndex = matchIndex
                    )
                }
            }
        }

        keywordMatches.sortedWith(KEYWORD_ENTRY_COMPARATOR).forEachIndexed { ruleOrder, match ->
            match.targets.forEachIndexed { targetOrder, targetName ->
                val resolved = candidatesByLowerName[targetName.lowercase()].orEmpty()
                resolved.forEach { (listIndex, item) ->
                    scoredHits += ScoredHit(
                        item = item,
                        tier = 3,
                        primaryScore = (if (match.isExact) 10_000 else 0) + match.keyword.length * 100 - ruleOrder,
                        secondaryScore = -targetOrder,
                        listIndex = listIndex
                    )
                }
            }
        }

        val orderedHits = scoredHits
            .sortedWith(
                compareBy<ScoredHit> { it.tier }
                    .thenByDescending { it.primaryScore }
                    .thenByDescending { it.secondaryScore }
                    .thenBy { it.listIndex }
            )
            .map { it.item }
            .distinctBy { it.icon }

        val topMatch = orderedHits.firstOrNull()
        val recommendations = buildRecommendations(
            orderedHits = orderedHits,
            parentIconUrl = parentIconUrl,
            parentName = parentName
        )

        return AutoIconMatchResult(
            bestIconUrl = topMatch?.icon,
            matchedItem = topMatch,
            recommendations = recommendations
        )
    }

    private fun buildRecommendations(
        orderedHits: List<BuiltInCategory>,
        parentIconUrl: String?,
        parentName: String?
    ): List<BuiltInCategory> {
        val validParentIcon = parentIconUrl?.trim()?.takeIf {
            it.isNotEmpty() &&
                it != CategoryIcons.OTHER_ICON &&
                !CategoryIcons.isPlaceholder(it) &&
                !TextIconRenderer.isTextIcon(it)
        }

        val base = orderedHits.take(MAX_RECOMMENDATIONS)
        if (validParentIcon == null || base.any { it.icon == validParentIcon }) {
            return base
        }

        val label = "${parentName?.trim()?.takeIf { it.isNotEmpty() } ?: "父分类"}（沿用）"
        val parentItem = BuiltInCategory(name = label, icon = validParentIcon, type = "")

        if (base.isEmpty()) {
            return listOf(parentItem)
        }

        // Insert right after top exact/synonym hits (capped within first row) so it's immediately visible
        val insertIndex = minOf(base.size, PARENT_RECOMMENDATION_SLOT_LIMIT)
        return (base.take(insertIndex) + parentItem + base.drop(insertIndex)).take(MAX_RECOMMENDATIONS)
    }

    /**
     * 查找子串首次出现位置（忽略大小写）。
     * 若关键词包含纯 ASCII 字母/数字边界，要求其前后不被紧邻的 ASCII 字母/数字粘连，
     * 避免例如 `"Wait"` 误命中 `"AI"`。
     */
    private fun indexOfWithAsciiBoundary(haystack: String, needle: String): Int {
        if (needle.isEmpty()) return -1
        var searchFrom = 0
        val checkStartBoundary = needle.first().isAsciiAlphaNum()
        val checkEndBoundary = needle.last().isAsciiAlphaNum()

        while (searchFrom <= haystack.length - needle.length) {
            val idx = haystack.indexOf(needle, startIndex = searchFrom, ignoreCase = true)
            if (idx < 0) return -1

            val startOk = !checkStartBoundary || idx == 0 || !haystack[idx - 1].isAsciiAlphaNum()
            val endPos = idx + needle.length
            val endOk = !checkEndBoundary || endPos == haystack.length || !haystack[endPos].isAsciiAlphaNum()
            if (startOk && endOk) return idx

            searchFrom = idx + 1
        }
        return -1
    }

    private fun Char.isAsciiAlphaNum(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
}
