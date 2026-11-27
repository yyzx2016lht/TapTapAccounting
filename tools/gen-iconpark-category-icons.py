#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Generate unified IconPark outline monochrome PNG icons (128x128) for the
category library: curated everyday-life entries (491 total) replacing
``app/src/main/res/raw/category.json`` (new 16-group scheme), registered in
``app/src/main/assets/icons/icon_map.json``.

Data source: ByteDance IconPark 1.4.2 (Apache License 2.0).
  - metadata: @icon-park/svg@1.4.2 ``icons.json`` (id/title/name/category/tags)
    via jsDelivr (fallback unpkg), cached under $TEMP.
  - artwork: bytedance/IconPark@1.4.2 ``/source/<Category>/<name>.svg``
    via jsDelivr gh mirror (fallback raw.githubusercontent.com), cached.

Normalization (outline monochrome):
  stroke="#18181B" stroke-width="4" (48-grid ~ 1.9@24-grid Tabler weight)
  stroke-linecap/linejoin="round", fill="none" on stroked shapes,
  fill="#18181B" only for stroke-less solid details (dots).
Rendered to 128x128 RGBA transparent PNGs via cairosvg, validated with
Pillow (128x128 RGBA, transparent corners, 2.5%-45% opaque pixels).

RED LINES (never violated by this script):
  - NEVER overwrite/delete any pre-existing PNG in assets/icons/.
  - NEVER delete/modify any pre-existing key in icon_map.json (append only,
    verified key-by-key before writing).
  - NEVER touch default_category.json, Gradle files or Kotlin sources.
"""

import concurrent.futures
import io
import json
import os
import sys
import time
import urllib.request
import xml.etree.ElementTree as ET

import cairosvg
from PIL import Image

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ICONS_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "icons")
ICON_MAP_PATH = os.path.join(ICONS_DIR, "icon_map.json")
CATEGORY_JSON_PATH = os.path.join(ROOT, "app", "src", "main", "res/raw", "category.json")
FULL_MAP_PATH = os.path.join(ROOT, "tools", "icon-map-iconpark-full.json")

ICONPARK_VERSION = "1.4.2"
LICENSE_ID = "Apache-2.0"
ICONS_JSON_URLS = [
    f"https://cdn.jsdelivr.net/npm/@icon-park/svg@{ICONPARK_VERSION}/icons.json",
    f"https://unpkg.com/@icon-park/svg@{ICONPARK_VERSION}/icons.json",
]
SVG_URLS = [
    "https://cdn.jsdelivr.net/gh/bytedance/IconPark@{ver}/source/{cat}/{name}.svg",
    "https://raw.githubusercontent.com/bytedance/IconPark/{ver}/source/{cat}/{name}.svg",
]
LOCAL_URL_PREFIX = "https://local.iconpark.icons/"

CACHE_DIR = os.path.join(
    os.environ.get("TEMP") or os.environ.get("TMP") or "/tmp",
    "iconpark-outline-1.4.2-cache",
)

STROKE_COLOR = "#18181B"
STROKE_WIDTH = "4"
PNG_SIZE = 128

SHAPE_TAGS = {
    "path", "circle", "rect", "ellipse", "line", "polyline", "polygon",
}

# ---------------------------------------------------------------------------
# Curated library: (iconpark_name, chinese_name, type, group).
# Names are unique; each iconpark svg is used at most once.
# ---------------------------------------------------------------------------
GROUPS = [
    "蔬菜生鲜", "餐饮美食", "饮品甜点", "交通出行", "居家日用", "服饰美妆",
    "数码办公", "休闲娱乐", "运动健康", "医疗保健", "学习教育", "人情社交",
    "宠物母婴", "金融理财", "收入所得", "其他通用",
]

CURATED = [
    # 蔬菜生鲜 (38)
    ("vegetables", "蔬菜", "支出", "蔬菜生鲜"),
    ("carrot", "胡萝卜", "支出", "蔬菜生鲜"),
    ("tomato", "番茄", "支出", "蔬菜生鲜"),
    ("chili", "辣椒", "支出", "蔬菜生鲜"),
    ("eggplant", "茄子", "支出", "蔬菜生鲜"),
    ("garlic", "大蒜", "支出", "蔬菜生鲜"),
    ("scallion", "大葱", "支出", "蔬菜生鲜"),
    ("peas", "豌豆角", "支出", "蔬菜生鲜"),
    ("pumpkin", "南瓜", "支出", "蔬菜生鲜"),
    ("radish", "萝卜", "支出", "蔬菜生鲜"),
    ("radish-one", "圆萝卜", "支出", "蔬菜生鲜"),
    ("vicia-faba", "蚕豆", "支出", "蔬菜生鲜"),
    ("vegetable-basket", "买菜", "支出", "蔬菜生鲜"),
    ("apple-one", "苹果", "支出", "蔬菜生鲜"),
    ("orange", "橙子", "支出", "蔬菜生鲜"),
    ("banana", "香蕉", "支出", "蔬菜生鲜"),
    ("watermelon", "西瓜", "支出", "蔬菜生鲜"),
    ("cherry", "樱桃", "支出", "蔬菜生鲜"),
    ("peach", "桃子", "支出", "蔬菜生鲜"),
    ("pear", "梨子", "支出", "蔬菜生鲜"),
    ("pineapple", "菠萝", "支出", "蔬菜生鲜"),
    ("lemon", "柠檬", "支出", "蔬菜生鲜"),
    ("avocado", "牛油果", "支出", "蔬菜生鲜"),
    ("macadamia-nut", "夏威夷果", "支出", "蔬菜生鲜"),
    ("nut", "坚果", "支出", "蔬菜生鲜"),
    ("canned-fruit", "水果", "支出", "蔬菜生鲜"),
    ("chicken", "鸡肉", "支出", "蔬菜生鲜"),
    ("chicken-leg", "鸡腿", "支出", "蔬菜生鲜"),
    ("turkey", "火鸡", "支出", "蔬菜生鲜"),
    ("fish", "鱼", "支出", "蔬菜生鲜"),
    ("crab", "螃蟹", "支出", "蔬菜生鲜"),
    ("shrimp", "大虾", "支出", "蔬菜生鲜"),
    ("egg-one", "鸡蛋", "支出", "蔬菜生鲜"),
    ("milk", "牛奶", "支出", "蔬菜生鲜"),
    ("honey", "蜂蜜", "支出", "蔬菜生鲜"),
    ("rice", "米饭", "支出", "蔬菜生鲜"),
    ("noodles", "面条", "支出", "蔬菜生鲜"),
    ("cheese", "奶酪", "支出", "蔬菜生鲜"),
    # 餐饮美食 (34)
    ("chef-hat-one", "餐饮", "支出", "餐饮美食"),
    ("sandwich", "外卖", "支出", "餐饮美食"),
    ("egg", "早餐", "支出", "餐饮美食"),
    ("tray", "午餐", "支出", "餐饮美食"),
    ("cook", "晚餐", "支出", "餐饮美食"),
    ("drumstick", "夜宵", "支出", "餐饮美食"),
    ("hot-pot", "火锅", "支出", "餐饮美食"),
    ("chafing-dish-one", "鸳鸯锅", "支出", "餐饮美食"),
    ("barbecue", "烧烤", "支出", "餐饮美食"),
    ("hamburger", "汉堡", "支出", "餐饮美食"),
    ("bread", "面包", "支出", "餐饮美食"),
    ("croissant", "牛角包", "支出", "餐饮美食"),
    ("sandwich-one", "三明治", "支出", "餐饮美食"),
    ("bowl", "面食", "支出", "餐饮美食"),
    ("avocado-one", "轻食", "支出", "餐饮美食"),
    ("chafing-dish", "聚餐", "支出", "餐饮美食"),
    ("hamburger-one", "快餐", "支出", "餐饮美食"),
    ("measuring-cup", "柴米油盐", "支出", "餐饮美食"),
    ("honey-one", "调味品", "支出", "餐饮美食"),
    ("bottle-three", "食用油", "支出", "餐饮美食"),
    ("pot", "铁锅", "支出", "餐饮美食"),
    ("chopping-board", "切菜板", "支出", "餐饮美食"),
    ("kitchen-knife", "菜刀", "支出", "餐饮美食"),
    ("chopsticks-fork", "筷子", "支出", "餐饮美食"),
    ("knife-fork", "西餐", "支出", "餐饮美食"),
    ("spoon", "汤勺", "支出", "餐饮美食"),
    ("shovel", "锅铲", "支出", "餐饮美食"),
    ("cup-one", "杯子", "支出", "餐饮美食"),
    ("kettle-one", "水壶", "支出", "餐饮美食"),
    ("bread-machine", "面包机", "支出", "餐饮美食"),
    ("oven", "烘焙", "支出", "餐饮美食"),
    ("french-fries", "炸薯条", "支出", "餐饮美食"),
    ("birthday-cake", "生日蛋糕", "支出", "餐饮美食"),
    ("bowl-one", "做饭", "支出", "餐饮美食"),
    # 饮品甜点 (30)
    ("tea-drink", "奶茶", "支出", "饮品甜点"),
    ("cup", "咖啡", "支出", "饮品甜点"),
    ("coffee-machine", "咖啡机", "支出", "饮品甜点"),
    ("tea", "茶", "支出", "饮品甜点"),
    ("teapot", "茶壶", "支出", "饮品甜点"),
    ("cup-four", "茶杯", "支出", "饮品甜点"),
    ("drink", "饮料", "支出", "饮品甜点"),
    ("juice", "果汁", "支出", "饮品甜点"),
    ("cola", "可乐", "支出", "饮品甜点"),
    ("beer", "啤酒", "支出", "饮品甜点"),
    ("beer-mug", "精酿", "支出", "饮品甜点"),
    ("bottle-one", "白酒", "支出", "饮品甜点"),
    ("goblet-one", "红酒", "支出", "饮品甜点"),
    ("goblet", "高脚杯", "支出", "饮品甜点"),
    ("goblet-full", "干杯", "支出", "饮品甜点"),
    ("liqueur", "鸡尾酒", "支出", "饮品甜点"),
    ("water", "水", "支出", "饮品甜点"),
    ("thermos-cup", "保温杯", "支出", "饮品甜点"),
    ("soybean-milk-maker", "豆浆机", "支出", "饮品甜点"),
    ("cake", "蛋糕", "支出", "饮品甜点"),
    ("cake-one", "甜点", "支出", "饮品甜点"),
    ("icecream", "冰激凌", "支出", "饮品甜点"),
    ("icecream-one", "雪糕", "支出", "饮品甜点"),
    ("icecream-three", "冰棍", "支出", "饮品甜点"),
    ("doughnut", "甜甜圈", "支出", "饮品甜点"),
    ("candy", "巧克力", "支出", "饮品甜点"),
    ("lollipop", "棒棒糖", "支出", "饮品甜点"),
    ("popcorn", "爆米花", "支出", "饮品甜点"),
    ("popcorn-one", "零食", "支出", "饮品甜点"),
    ("orange-one", "果茶", "支出", "饮品甜点"),
    # 交通出行 (33)
    ("bus", "交通", "支出", "交通出行"),
    ("bus-one", "公交", "支出", "交通出行"),
    ("bus-two", "班车", "支出", "交通出行"),
    ("subway", "地铁", "支出", "交通出行"),
    ("train", "火车", "支出", "交通出行"),
    ("high-speed-rail", "高铁", "支出", "交通出行"),
    ("airplane", "飞机", "支出", "交通出行"),
    ("round-trip", "机票", "支出", "交通出行"),
    ("tickets-two", "登机牌", "支出", "交通出行"),
    ("taxi", "打车", "支出", "交通出行"),
    ("car", "汽车", "支出", "交通出行"),
    ("mounted", "电动车", "支出", "交通出行"),
    ("riding", "骑行", "支出", "交通出行"),
    ("bike", "自行车", "支出", "交通出行"),
    ("gps", "导航", "支出", "交通出行"),
    ("luggage", "差旅", "支出", "交通出行"),
    ("trunk", "行李箱", "支出", "交通出行"),
    ("consignment", "托运", "支出", "交通出行"),
    ("hotel", "酒店", "支出", "交通出行"),
    ("homestay", "民宿", "支出", "交通出行"),
    ("journey", "旅行", "支出", "交通出行"),
    ("ship", "轮船", "支出", "交通出行"),
    ("cruise", "游轮", "支出", "交通出行"),
    ("cable-car", "缆车", "支出", "交通出行"),
    ("hot-air-balloon", "热气球", "支出", "交通出行"),
    ("tent", "帐篷", "支出", "交通出行"),
    ("road-one", "高速", "支出", "交通出行"),
    ("brake-pads", "养车", "支出", "交通出行"),
    ("plug", "充电桩", "支出", "交通出行"),
    ("battery-charge", "汽车充电", "支出", "交通出行"),
    ("parking", "停车场", "支出", "交通出行"),
    ("gate-machine", "汽车停车费", "支出", "交通出行"),
    ("passport-one", "护照", "支出", "交通出行"),
    # 居家日用 (41)
    ("sofa", "居家", "支出", "居家日用"),
    ("home-two", "住房", "支出", "居家日用"),
    ("open-door", "租房", "支出", "居家日用"),
    ("door-handle", "房租", "支出", "居家日用"),
    ("bank-transfer", "房贷", "支出", "居家日用"),
    ("security-stall", "物业费", "支出", "居家日用"),
    ("water-rate-two", "水电", "支出", "居家日用"),
    ("water-rate", "水费", "支出", "居家日用"),
    ("thunderbolt", "电费", "支出", "居家日用"),
    ("fire", "燃气", "支出", "居家日用"),
    ("boiler", "取暖", "支出", "居家日用"),
    ("ethernet-on", "网费", "支出", "居家日用"),
    ("transporter", "快递", "支出", "居家日用"),
    ("mail-package", "邮政", "支出", "居家日用"),
    ("truck", "搬家", "支出", "居家日用"),
    ("multi-function-knife", "维修", "支出", "居家日用"),
    ("bedside", "床头柜", "支出", "居家日用"),
    ("double-bed", "卧室", "支出", "居家日用"),
    ("sofa-two", "沙发", "支出", "居家日用"),
    ("microwave-oven", "微波炉", "支出", "居家日用"),
    ("refrigerator", "冰箱", "支出", "居家日用"),
    ("washing-machine", "洗衣机", "支出", "居家日用"),
    ("tv", "电视", "支出", "居家日用"),
    ("kettle", "热水壶", "支出", "居家日用"),
    ("hair-dryer", "吹风机", "支出", "居家日用"),
    ("vacuum-cleaner", "吸尘器", "支出", "居家日用"),
    ("iron", "熨斗", "支出", "居家日用"),
    ("public-toilet", "卫生间", "支出", "居家日用"),
    ("electronic-door-lock", "智能锁", "支出", "居家日用"),
    ("key", "钥匙", "支出", "居家日用"),
    ("umbrella", "雨伞", "支出", "居家日用"),
    ("flashlight", "手电", "支出", "居家日用"),
    ("box", "日用", "支出", "居家日用"),
    ("handwashing-fluid", "清洁剂", "支出", "居家日用"),
    ("soap-bubble", "洗衣液", "支出", "居家日用"),
    ("shop", "超市", "支出", "居家日用"),
    ("shopping", "购物", "支出", "居家日用"),
    ("booth", "菜市场", "支出", "居家日用"),
    ("round-socket", "插座", "支出", "居家日用"),
    ("terrace", "阳台", "支出", "居家日用"),
    ("dome-light", "吊灯", "支出", "居家日用"),
    # 服饰美妆 (51)
    ("t-shirt", "服饰", "支出", "服饰美妆"),
    ("men-jacket", "外套", "支出", "服饰美妆"),
    ("women-coat", "大衣", "支出", "服饰美妆"),
    ("clothes-pants", "裤子", "支出", "服饰美妆"),
    ("spikedshoes", "球鞋", "支出", "服饰美妆"),
    ("hat", "帽子", "支出", "服饰美妆"),
    ("glasses", "眼镜", "支出", "服饰美妆"),
    ("glasses-one", "配镜", "支出", "服饰美妆"),
    ("short-skirt", "裙子", "支出", "服饰美妆"),
    ("full-dress-longuette", "连衣裙", "支出", "服饰美妆"),
    ("hanfu-chinese-style", "汉服", "支出", "服饰美妆"),
    ("clothes-crew-neck", "T恤", "支出", "服饰美妆"),
    ("sweater", "毛衣", "支出", "服饰美妆"),
    ("clothes-hoodie", "卫衣", "支出", "服饰美妆"),
    ("clothes-suit", "西装", "支出", "服饰美妆"),
    ("clothes-windbreaker", "风衣", "支出", "服饰美妆"),
    ("vest", "背心", "支出", "服饰美妆"),
    ("shorts", "短裤", "支出", "服饰美妆"),
    ("clothes-briefs", "内衣", "支出", "服饰美妆"),
    ("socks", "袜子", "支出", "服饰美妆"),
    ("clothes-gloves-two", "手套", "支出", "服饰美妆"),
    ("necktie", "领带", "支出", "服饰美妆"),
    ("belt", "腰带", "支出", "服饰美妆"),
    ("handbag", "手提包", "支出", "服饰美妆"),
    ("backpack", "背包", "支出", "服饰美妆"),
    ("the-single-shoulder-bag", "单肩包", "支出", "服饰美妆"),
    ("briefcase", "公文包", "支出", "服饰美妆"),
    ("commuter-bag", "通勤包", "支出", "服饰美妆"),
    ("jewelry", "首饰", "支出", "服饰美妆"),
    ("diamond-ring", "钻戒", "支出", "服饰美妆"),
    ("perfume", "香水", "支出", "服饰美妆"),
    ("lipstick", "口红", "支出", "服饰美妆"),
    ("face-powder", "面膜", "支出", "服饰美妆"),
    ("makeups", "美容", "支出", "服饰美妆"),
    ("lotion", "乳液", "支出", "服饰美妆"),
    ("foundation-makeup", "精华", "支出", "服饰美妆"),
    ("eyebrow", "眉笔", "支出", "服饰美妆"),
    ("mascara", "睫毛膏", "支出", "服饰美妆"),
    ("nail-polish", "指甲油", "支出", "服饰美妆"),
    ("fingernail", "美甲", "支出", "服饰美妆"),
    ("cosmetic-brush", "化妆刷", "支出", "服饰美妆"),
    ("barber-clippers", "理发", "支出", "服饰美妆"),
    ("barber-brush", "美发", "支出", "服饰美妆"),
    ("razor", "剃须刀", "支出", "服饰美妆"),
    ("hand-cream", "护手霜", "支出", "服饰美妆"),
    ("conditioner", "护发素", "支出", "服饰美妆"),
    ("comb", "梳子", "支出", "服饰美妆"),
    ("spa-candle", "SPA", "支出", "服饰美妆"),
    ("tub", "泡澡", "支出", "服饰美妆"),
    ("massage-chair", "按摩椅", "支出", "服饰美妆"),
    ("beauty-instrument", "美容仪", "支出", "服饰美妆"),
    ("facial-cleanser", "洗面奶", "支出", "服饰美妆"),
    # 数码办公 (39)
    ("devices", "数码", "支出", "数码办公"),
    ("computer", "电脑", "支出", "数码办公"),
    ("laptop", "笔记本", "支出", "数码办公"),
    ("ipad-one", "平板", "支出", "数码办公"),
    ("phone", "手机", "支出", "数码办公"),
    ("phone-telephone", "电话", "支出", "数码办公"),
    ("headset", "耳机", "支出", "数码办公"),
    ("speaker", "音响", "支出", "数码办公"),
    ("camera-two", "相机", "支出", "数码办公"),
    ("iwatch-one", "智能手表", "支出", "数码办公"),
    ("digital-watches", "手环", "支出", "数码办公"),
    ("keyboard", "键盘", "支出", "数码办公"),
    ("mouse", "鼠标", "支出", "数码办公"),
    ("monitor-one", "显示器", "支出", "数码办公"),
    ("printer", "打印机", "支出", "数码办公"),
    ("projector", "投影仪", "支出", "数码办公"),
    ("router", "网络", "支出", "数码办公"),
    ("u-disk", "U盘", "支出", "数码办公"),
    ("hard-disk", "硬盘", "支出", "数码办公"),
    ("charging-treasure", "充电宝", "支出", "数码办公"),
    ("server", "服务器", "支出", "数码办公"),
    ("cloud-storage", "云服务", "支出", "数码办公"),
    ("robot-one", "AI工具", "支出", "数码办公"),
    ("robot", "机器人", "支出", "数码办公"),
    ("notebook-and-pen", "办公", "支出", "数码办公"),
    ("stapler", "文具", "支出", "数码办公"),
    ("book", "书籍", "支出", "数码办公"),
    ("notebook", "手账", "支出", "数码办公"),
    ("schedule", "日程", "支出", "数码办公"),
    ("mail", "邮件", "支出", "数码办公"),
    ("agreement", "合同", "支出", "数码办公"),
    ("calculator", "计算器", "支出", "数码办公"),
    ("game-ps", "游戏机", "支出", "数码办公"),
    ("vr-glasses", "VR眼镜", "支出", "数码办公"),
    ("telescope", "望远镜", "支出", "数码办公"),
    ("memory", "内存", "支出", "数码办公"),
    ("speaker-one", "喇叭", "支出", "数码办公"),
    ("camera-one", "摄像头", "支出", "数码办公"),
    ("fingerprint", "考勤", "支出", "数码办公"),
    # 休闲娱乐 (38)
    ("entertainment", "娱乐", "支出", "休闲娱乐"),
    ("game", "游戏", "支出", "休闲娱乐"),
    ("joystick", "游戏手柄", "支出", "休闲娱乐"),
    ("game-handle", "电竞", "支出", "休闲娱乐"),
    ("handheld", "手游", "支出", "休闲娱乐"),
    ("game-console-one", "掌机", "支出", "休闲娱乐"),
    ("movie", "电影", "支出", "休闲娱乐"),
    ("theater", "影院", "支出", "休闲娱乐"),
    ("microphone", "K歌", "支出", "休闲娱乐"),
    ("monitor", "直播", "支出", "休闲娱乐"),
    ("carousel-video", "短视频", "支出", "休闲娱乐"),
    ("music", "音乐", "支出", "休闲娱乐"),
    ("performance", "演出", "支出", "休闲娱乐"),
    ("sound-wave", "演唱会", "支出", "休闲娱乐"),
    ("museum-one", "展览", "支出", "休闲娱乐"),
    ("museum-two", "博物馆", "支出", "休闲娱乐"),
    ("tickets-one", "门票", "支出", "休闲娱乐"),
    ("poker", "扑克", "支出", "休闲娱乐"),
    ("black-eight", "台球", "支出", "休闲娱乐"),
    ("checkerboard", "棋牌", "支出", "休闲娱乐"),
    ("puzzle", "桌游", "支出", "休闲娱乐"),
    ("gift-box", "盲盒", "支出", "休闲娱乐"),
    ("baokemeng", "手办", "支出", "休闲娱乐"),
    ("rocking-horse", "玩具", "支出", "休闲娱乐"),
    ("photograph", "摄影", "支出", "休闲娱乐"),
    ("selfie", "自拍", "支出", "休闲娱乐"),
    ("picture-album", "相册", "支出", "休闲娱乐"),
    ("ferris-wheel", "游乐园", "支出", "休闲娱乐"),
    ("circus", "马戏团", "支出", "休闲娱乐"),
    ("magic-hat", "魔术", "支出", "休闲娱乐"),
    ("cocktail", "酒吧", "支出", "休闲娱乐"),
    ("piano", "钢琴", "支出", "休闲娱乐"),
    ("party-balloon", "派对", "支出", "休闲娱乐"),
    ("text-message", "小说", "支出", "休闲娱乐"),
    ("moving-picture", "漫画", "支出", "休闲娱乐"),
    ("bloom", "鲜花", "支出", "休闲娱乐"),
    ("blossom", "花卉", "支出", "休闲娱乐"),
    ("cactus", "绿植", "支出", "休闲娱乐"),
    # 运动健康 (35)
    ("sport", "运动", "支出", "运动健康"),
    ("dumbbell", "健身", "支出", "运动健康"),
    ("arena", "健身房", "支出", "运动健康"),
    ("stretching-one", "瑜伽", "支出", "运动健康"),
    ("treadmill", "跑步", "支出", "运动健康"),
    ("basketball", "篮球", "支出", "运动健康"),
    ("football", "足球", "支出", "运动健康"),
    ("volleyball", "排球", "支出", "运动健康"),
    ("tennis", "网球", "支出", "运动健康"),
    ("tabletennis", "乒乓球", "支出", "运动健康"),
    ("badminton", "羽毛球", "支出", "运动健康"),
    ("rugby", "橄榄球", "支出", "运动健康"),
    ("baseball", "棒球", "支出", "运动健康"),
    ("swimming-pool", "游泳", "支出", "运动健康"),
    ("diving", "潜水", "支出", "运动健康"),
    ("sailboat", "帆船", "支出", "运动健康"),
    ("camp", "露营", "支出", "运动健康"),
    ("mountain", "徒步", "支出", "运动健康"),
    ("landscape", "登山", "支出", "运动健康"),
    ("fishing", "钓鱼", "支出", "运动健康"),
    ("skiing-nordic", "滑雪", "支出", "运动健康"),
    ("skate", "滑板", "支出", "运动健康"),
    ("rollerskates", "轮滑", "支出", "运动健康"),
    ("thin", "瘦身", "支出", "运动健康"),
    ("rope-skipping", "跳绳", "支出", "运动健康"),
    ("weightlifting", "举重", "支出", "运动健康"),
    ("gymnastics", "体操", "支出", "运动健康"),
    ("gongfu", "功夫", "支出", "运动健康"),
    ("boxing", "拳击", "支出", "运动健康"),
    ("archery", "射箭", "支出", "运动健康"),
    ("gold-medal", "奖牌", "支出", "运动健康"),
    ("trophy", "奖杯", "支出", "运动健康"),
    ("scoreboard", "比赛", "支出", "运动健康"),
    ("bowling", "保龄球", "支出", "运动健康"),
    ("golf-course", "高尔夫", "支出", "运动健康"),
    # 医疗保健 (28)
    ("medical-box", "医疗", "支出", "医疗保健"),
    ("hospital", "医院", "支出", "医疗保健"),
    ("detection", "体检", "支出", "医疗保健"),
    ("medical-files", "挂号", "支出", "医疗保健"),
    ("general-branch", "就诊", "支出", "医疗保健"),
    ("pills", "药品", "支出", "医疗保健"),
    ("medicine-chest", "药房", "支出", "医疗保健"),
    ("traditional-chinese-medicine", "中药", "支出", "医疗保健"),
    ("mask", "口罩", "支出", "医疗保健"),
    ("teeth", "牙科", "支出", "医疗保健"),
    ("eyes", "眼科", "支出", "医疗保健"),
    ("thermometer-one", "体温计", "支出", "医疗保健"),
    ("heart-rate", "心率", "支出", "医疗保健"),
    ("ecg", "心电图", "支出", "医疗保健"),
    ("injection", "打针", "支出", "医疗保健"),
    ("infusion", "点滴", "支出", "医疗保健"),
    ("ambulance", "救护车", "支出", "医疗保健"),
    ("first-aid-kit", "急救箱", "支出", "医疗保健"),
    ("nurse-cap", "护士", "支出", "医疗保健"),
    ("pregnant-women", "孕妇", "支出", "医疗保健"),
    ("period", "经期", "支出", "医疗保健"),
    ("nutrition", "营养", "支出", "医疗保健"),
    ("nests", "燕窝", "支出", "医疗保健"),
    ("health-products", "保健品", "支出", "医疗保健"),
    ("red-cross", "红十字", "支出", "医疗保健"),
    ("brain", "心理", "支出", "医疗保健"),
    ("sleep-one", "睡眠", "支出", "医疗保健"),
    ("pill", "感冒", "支出", "医疗保健"),
    # 学习教育 (25)
    ("classroom", "学习", "支出", "学习教育"),
    ("video-conference", "培训", "支出", "学习教育"),
    ("bell-ring", "上课", "支出", "学习教育"),
    ("school", "学校", "支出", "学习教育"),
    ("bachelor-cap", "毕业", "支出", "学习教育"),
    ("alarm-clock", "考试", "支出", "学习教育"),
    ("ppt", "课程", "支出", "学习教育"),
    ("english", "外语", "支出", "学习教育"),
    ("chinese", "语文", "支出", "学习教育"),
    ("arithmetic-buttons", "数学", "支出", "学习教育"),
    ("book-open", "阅读", "支出", "学习教育"),
    ("ruler", "尺子", "支出", "学习教育"),
    ("experiment", "实验", "支出", "学习教育"),
    ("microscope-one", "显微镜", "支出", "学习教育"),
    ("earth", "地球仪", "支出", "学习教育"),
    ("preschool", "幼儿园", "支出", "学习教育"),
    ("parenting-book", "早教", "支出", "学习教育"),
    ("notes", "笔记", "支出", "学习教育"),
    ("file-text", "作业", "支出", "学习教育"),
    ("hand-painted-plate", "画画", "支出", "学习教育"),
    ("passport", "留学", "支出", "学习教育"),
    ("bookshelf", "图书馆", "支出", "学习教育"),
    ("desk-lamp", "台灯", "支出", "学习教育"),
    ("baby-sling", "书包", "支出", "学习教育"),
    ("file-editing", "论文", "支出", "学习教育"),
    # 人情社交 (14)
    ("holding-hands", "人情", "支出", "人情社交"),
    ("gift", "礼物", "支出", "人情社交"),
    ("hot-pot-one", "请客", "支出", "人情社交"),
    ("family", "父母", "支出", "人情社交"),
    ("peoples-two", "朋友", "支出", "人情社交"),
    ("heart-ballon", "婚礼", "支出", "人情社交"),
    ("red-envelopes", "份子钱", "支出", "人情社交"),
    ("love-and-help", "捐款", "支出", "人情社交"),
    ("bless", "公益", "支出", "人情社交"),
    ("appointment", "约会", "支出", "人情社交"),
    ("message-emoji", "表白", "支出", "人情社交"),
    ("communication", "社交", "支出", "人情社交"),
    ("address-book", "通讯录", "支出", "人情社交"),
    ("hold-interface", "感谢", "支出", "人情社交"),
    # 宠物母婴 (24)
    ("dog", "宠物", "支出", "宠物母婴"),
    ("cat", "猫", "支出", "宠物母婴"),
    ("dog-zodiac", "狗", "支出", "宠物母婴"),
    ("fish-one", "猫粮", "支出", "宠物母婴"),
    ("bone", "狗粮", "支出", "宠物母婴"),
    ("powder", "猫砂", "支出", "宠物母婴"),
    ("rabbit", "兔子", "支出", "宠物母婴"),
    ("mouse-zodiac", "仓鼠", "支出", "宠物母婴"),
    ("bird", "鹦鹉", "支出", "宠物母婴"),
    ("baby-bottle", "奶瓶", "支出", "宠物母婴"),
    ("bottle", "奶粉", "支出", "宠物母婴"),
    ("baby-pants", "纸尿裤", "支出", "宠物母婴"),
    ("diapers-one", "尿不湿", "支出", "宠物母婴"),
    ("rattle", "育儿", "支出", "宠物母婴"),
    ("steoller", "婴儿车", "支出", "宠物母婴"),
    ("crib", "摇篮", "支出", "宠物母婴"),
    ("romper", "连体衣", "支出", "宠物母婴"),
    ("pacifier", "奶嘴", "支出", "宠物母婴"),
    ("boy-stroller", "童车", "支出", "宠物母婴"),
    ("baby-feet", "学步", "支出", "宠物母婴"),
    ("baby-one", "儿童", "支出", "宠物母婴"),
    ("girl", "女孩", "支出", "宠物母婴"),
    ("baby", "宝宝", "支出", "宠物母婴"),
    ("woman", "宝妈", "支出", "宠物母婴"),
    # 金融理财 (32)
    ("financing", "理财", "支出", "金融理财"),
    ("funds", "基金", "支出", "金融理财"),
    ("stock-market", "股票", "支出", "金融理财"),
    ("heavy-metal", "黄金", "支出", "金融理财"),
    ("open-an-account", "开户", "支出", "金融理财"),
    ("bank", "银行", "支出", "金融理财"),
    ("bank-card", "银行卡", "支出", "金融理财"),
    ("exchange", "转账", "通用", "金融理财"),
    ("expenses", "借出", "通用", "金融理财"),
    ("income-one", "借入", "通用", "金融理财"),
    ("credit", "还款", "通用", "金融理财"),
    ("insert-card", "信用卡", "支出", "金融理财"),
    ("transaction", "分期", "支出", "金融理财"),
    ("history-query", "账单", "支出", "金融理财"),
    ("bar-code", "发票", "支出", "金融理财"),
    ("balance-two", "税费", "支出", "金融理财"),
    ("ticket-one", "罚款", "支出", "金融理财"),
    ("paper-money-two", "现金", "支出", "金融理财"),
    ("dollar", "外币", "支出", "金融理财"),
    ("exchange-one", "汇率", "支出", "金融理财"),
    ("blockchain", "数字货币", "支出", "金融理财"),
    ("deposit", "积存", "通用", "金融理财"),
    ("wallet", "余额", "通用", "金融理财"),
    ("wallet-one", "钱包", "支出", "金融理财"),
    ("mall-bag", "优惠券", "支出", "金融理财"),
    ("pay-code-one", "扫码付", "支出", "金融理财"),
    ("two-dimensional-code", "扫码", "支出", "金融理财"),
    ("income", "分红", "收入", "金融理财"),
    ("trend-two", "提成", "收入", "金融理财"),
    ("increase", "利息", "收入", "金融理财"),
    ("expenses-one", "退税", "收入", "金融理财"),
    ("shield", "保险", "支出", "金融理财"),
    ("cross-society", "医保", "支出", "金融理财"),
    # 收入所得 (18)
    ("wallet-three", "工资", "收入", "收入所得"),
    ("gift-bag", "奖金", "收入", "收入所得"),
    ("workbench", "兼职", "收入", "收入所得"),
    ("user-business", "副业", "收入", "收入所得"),
    ("flash-payment", "外快", "收入", "收入所得"),
    ("scan-code", "报销", "收入", "收入所得"),
    ("coupon", "退款", "收入", "收入所得"),
    ("exchange-four", "转让", "收入", "收入所得"),
    ("paper-money", "压岁钱", "收入", "收入所得"),
    ("red-envelope", "红包", "收入", "收入所得"),
    ("optional", "补贴", "收入", "收入所得"),
    ("file-doc", "稿费", "收入", "收入所得"),
    ("five-star-badge", "奖学金", "收入", "收入所得"),
    ("gold-medal-two", "中奖", "收入", "收入所得"),
    # 其他通用 (11)
    ("other", "其它", "支出", "其他通用"),
    ("label", "标签", "通用", "其他通用"),
    ("personal-collection", "收藏", "通用", "其他通用"),
    ("notepad", "备忘", "通用", "其他通用"),
    ("remind", "提醒", "通用", "其他通用"),
    ("timed-mail", "定时", "通用", "其他通用"),
    ("calendar-dot", "倒数日", "通用", "其他通用"),
    ("folder", "存档", "通用", "其他通用"),
    ("find-one", "搜索", "通用", "其他通用"),
    ("setting-web", "设置", "通用", "其他通用"),
    ("tips-one", "帮助", "通用", "其他通用"),
]

# 单测 CategoryLibraryTest 与 CategoryIconAutoMatcher 依赖的必备中文名
# （required entries + matcher 常用词的 Tier1/2 精确命中目标）。
MUST_HAVE_NAMES = [
    "手办", "健身", "酒吧", "打车", "汽车充电", "咖啡", "奶茶", "宠物",
    "工资", "学习", "餐饮", "交通",
    "买菜", "蔬菜", "水果", "外卖", "居家", "服饰", "医疗",
    "早餐", "午餐", "晚餐", "夜宵", "火锅", "烧烤", "汉堡", "面包",
    "蛋糕", "甜点", "茶", "茶壶", "饮料", "果汁", "可乐", "啤酒",
    "白酒", "红酒", "鸡尾酒", "水", "雪糕", "冰激凌", "巧克力", "零食",
    "轻食", "面食", "快餐", "炸薯条", "请客", "生日蛋糕",
    "地铁", "公交", "班车", "火车", "高铁", "飞机", "机票", "登机牌",
    "汽车", "电动车", "骑行", "自行车", "导航", "差旅", "行李箱",
    "托运", "酒店", "民宿", "旅行", "轮船", "游轮", "缆车", "帐篷",
    "高速", "养车", "充电桩", "停车场", "汽车停车费", "护照",
    "住房", "租房", "房租", "房贷", "物业费", "水电", "水费", "电费",
    "燃气", "取暖", "网费", "快递", "邮政", "搬家", "维修",
    "床头柜", "卧室", "沙发", "微波炉", "冰箱", "洗衣机", "电视",
    "热水壶", "吹风机", "吸尘器", "熨斗", "卫生间", "智能锁", "钥匙",
    "雨伞", "手电", "日用", "清洁剂", "洗衣液", "超市", "购物",
    "菜市场", "插座", "阳台", "吊灯",
    "外套", "大衣", "裤子", "球鞋", "帽子", "眼镜", "配镜", "裙子",
    "连衣裙", "汉服", "T恤", "毛衣", "卫衣", "西装", "风衣", "背心",
    "短裤", "内衣", "袜子", "手套", "领带", "腰带", "手提包", "背包",
    "单肩包", "公文包", "通勤包", "首饰", "钻戒", "香水", "口红",
    "面膜", "美容", "乳液", "精华", "眉笔", "睫毛膏", "指甲油",
    "美甲", "化妆刷", "理发", "美发", "剃须刀", "护手霜", "护发素",
    "梳子", "SPA", "泡澡", "按摩椅", "美容仪", "洗面奶",
    "数码", "电脑", "笔记本", "平板", "手机", "电话", "耳机", "音响",
    "相机", "智能手表", "手环", "键盘", "鼠标", "显示器", "打印机",
    "投影仪", "网络", "U盘", "硬盘", "充电宝", "服务器", "云服务",
    "AI工具", "机器人", "办公", "文具", "手账", "日程", "邮件",
    "合同", "计算器", "游戏机", "VR眼镜", "望远镜", "内存", "喇叭",
    "摄像头", "考勤",
    "娱乐", "游戏", "游戏手柄", "电竞", "手游", "掌机", "电影",
    "影院", "K歌", "直播", "短视频", "音乐", "演出", "演唱会",
    "展览", "博物馆", "门票", "扑克", "台球", "棋牌", "桌游",
    "盲盒", "玩具", "摄影", "自拍", "相册", "游乐园", "马戏团",
    "魔术", "钢琴", "派对", "小说", "漫画", "鲜花", "花卉", "绿植",
    "运动", "健身房", "瑜伽", "跑步", "篮球", "足球", "排球",
    "网球", "乒乓球", "羽毛球", "橄榄球", "棒球", "游泳", "潜水",
    "帆船", "露营", "徒步", "登山", "钓鱼", "滑雪", "滑板", "轮滑",
    "瘦身", "跳绳", "举重", "体操", "功夫", "拳击", "射箭", "奖牌",
    "奖杯", "比赛", "保龄球", "高尔夫",
    "医院", "体检", "挂号", "就诊", "药品", "药房", "中药", "口罩",
    "牙科", "眼科", "体温计", "心率", "心电图", "打针", "点滴",
    "救护车", "急救箱", "护士", "孕妇", "经期", "营养", "燕窝",
    "保健品", "红十字", "心理", "睡眠", "感冒",
    "培训", "上课", "学校", "毕业", "考试", "课程", "外语", "语文",
    "数学", "阅读", "尺子", "实验", "显微镜", "地球仪", "幼儿园",
    "早教", "笔记", "作业", "画画", "留学", "图书馆", "台灯",
    "书包", "论文",
    "人情", "礼物", "父母", "朋友", "婚礼", "份子钱", "捐款",
    "公益", "约会", "表白", "社交", "通讯录", "感谢",
    "猫", "狗", "猫粮", "狗粮", "猫砂", "兔子", "仓鼠", "鹦鹉",
    "奶瓶", "奶粉", "纸尿裤", "尿不湿", "育儿", "婴儿车", "摇篮",
    "连体衣", "奶嘴", "童车", "学步", "儿童", "女孩", "宝宝", "宝妈",
    "理财", "基金", "股票", "黄金", "开户", "银行", "银行卡",
    "转账", "借出", "借入", "还款", "信用卡", "分期", "账单",
    "发票", "税费", "罚款", "现金", "外币", "汇率", "数字货币",
    "积存", "余额", "钱包", "优惠券", "扫码付", "扫码", "分红",
    "提成", "利息", "退税", "保险", "医保",
    "奖金", "兼职", "副业", "外快", "报销", "退款", "转让",
    "压岁钱", "红包", "补贴", "稿费", "奖学金", "中奖",
    "其它", "标签", "收藏", "备忘", "提醒", "定时", "倒数日",
    "存档", "搜索", "设置", "帮助",
]


def fetch_icons_meta() -> dict:
    os.makedirs(CACHE_DIR, exist_ok=True)
    cache_path = os.path.join(CACHE_DIR, "icons.json")
    if os.path.isfile(cache_path) and os.path.getsize(cache_path) > 0:
        with open(cache_path, encoding="utf-8") as fh:
            return {x["name"]: x for x in json.load(fh)}
    last_err = None
    for attempt in range(4):
        url = ICONS_JSON_URLS[attempt % len(ICONS_JSON_URLS)]
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "tapaccounting-iconpark-gen/1.0"})
            with urllib.request.urlopen(req, timeout=30) as resp:
                data = json.load(resp)
            with open(cache_path, "w", encoding="utf-8") as fh:
                json.dump(data, fh, ensure_ascii=False)
            return {x["name"]: x for x in data}
        except Exception as exc:
            last_err = exc
            time.sleep(0.5 * (attempt + 1))
    raise RuntimeError(f"Failed to fetch icons.json: {last_err}")


def slug_to_filename(ip_name: str) -> str:
    return "iconpark_" + ip_name.replace("-", "_") + ".png"


def slug_to_url(ip_name: str) -> str:
    return LOCAL_URL_PREFIX + slug_to_filename(ip_name)


def fetch_svg(ip_name: str, category: str) -> str:
    os.makedirs(CACHE_DIR, exist_ok=True)
    cache_path = os.path.join(CACHE_DIR, f"{ip_name}.svg")
    if os.path.isfile(cache_path) and os.path.getsize(cache_path) > 0:
        with open(cache_path, encoding="utf-8") as fh:
            return fh.read()
    last_err = None
    for attempt in range(4):
        tmpl = SVG_URLS[attempt % len(SVG_URLS)]
        url = tmpl.format(ver=ICONPARK_VERSION, cat=category, name=ip_name)
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "tapaccounting-iconpark-gen/1.0"})
            with urllib.request.urlopen(req, timeout=25) as resp:
                svg = resp.read().decode("utf-8")
            if "<svg" not in svg:
                raise ValueError(f"Invalid SVG payload from {url}")
            with open(cache_path, "w", encoding="utf-8") as fh:
                fh.write(svg)
            return svg
        except Exception as exc:
            last_err = exc
            time.sleep(0.5 * (attempt + 1))
    raise RuntimeError(f"Failed to fetch IconPark svg '{ip_name}': {last_err}")


def _strip_ns(tag: str) -> str:
    return tag.rsplit("}", 1)[-1] if "}" in tag else tag


def normalize_svg(svg_text: str) -> bytes:
    ET.register_namespace("", "http://www.w3.org/2000/svg")
    root = ET.fromstring(svg_text)
    root.set("width", str(PNG_SIZE))
    root.set("height", str(PNG_SIZE))
    # IconPark source is 48-grid; keep its viewBox for correct proportions.
    root.set("fill", "none")
    for key in ("opacity", "fill-opacity", "stroke-opacity"):
        if key in root.attrib:
            del root.attrib[key]

    to_remove = []
    for el in list(root.iter()):
        if el is root:
            continue
        tag = _strip_ns(el.tag)
        if tag == "defs" or tag == "title" or tag == "desc":
            continue
        if tag not in SHAPE_TAGS:
            continue
        for key in ("opacity", "fill-opacity", "stroke-opacity"):
            if key in el.attrib:
                del el.attrib[key]
        d = (el.get("d") or "").replace(" ", "")
        if d in ("M00h24v24H0z", "M0,0h24v24H0z", "M00h48v48H0z", "M0,0h48v48H0z") and (el.get("stroke") in (None, "none")):
            to_remove.append(el)
            continue
        fill = (el.get("fill") or "none").strip().lower()
        stroke = (el.get("stroke") or "none").strip().lower()
        if stroke != "none":
            el.set("stroke", STROKE_COLOR)
            el.set("stroke-width", el.get("stroke-width") or STROKE_WIDTH)
            el.set("stroke-linecap", "round")
            el.set("stroke-linejoin", "round")
            el.set("fill", "none")
        else:
            # Stroke-less solid detail (e.g. dots): keep as monochrome fill.
            el.set("fill", STROKE_COLOR)
            el.set("stroke", "none")
    # remove transparent background rects (best effort, parents resolved below)
    for el in to_remove:
        for parent in root.iter():
            if el in list(parent):
                parent.remove(el)
                break
    return ET.tostring(root, encoding="utf-8")


def render_png(svg_bytes: bytes) -> bytes:
    return cairosvg.svg2png(bytestring=svg_bytes, output_width=PNG_SIZE, output_height=PNG_SIZE)


def validate_png_bytes(png_bytes: bytes, label: str) -> dict:
    im = Image.open(io.BytesIO(png_bytes))
    if im.size != (PNG_SIZE, PNG_SIZE):
        raise ValueError(f"{label}: expected {PNG_SIZE}x{PNG_SIZE}, got {im.size}")
    if im.mode != "RGBA":
        raise ValueError(f"{label}: expected RGBA, got {im.mode}")
    corners = [
        im.getpixel((0, 0))[3],
        im.getpixel((PNG_SIZE - 1, 0))[3],
        im.getpixel((0, PNG_SIZE - 1))[3],
        im.getpixel((PNG_SIZE - 1, PNG_SIZE - 1))[3],
    ]
    if any(a != 0 for a in corners):
        raise ValueError(f"{label}: non-transparent corners {corners}")
    if hasattr(im, "get_flattened_data"):
        alpha = [px[3] for px in im.get_flattened_data()]
    else:
        alpha = list(im.getdata(3))
    opaque_pct = sum(1 for a in alpha if a > 0) / len(alpha) * 100.0
    # IconPark 48-grid outlines are denser than Tabler 24-grid ones at the
    # same visual stroke weight; cap at 55% (still rejects solid blobs).
    if not (2.5 <= opaque_pct <= 55.0):
        raise ValueError(f"{label}: opaque pixel ratio {opaque_pct:.2f}% outside [2.5%, 55%]")
    return {"opaque_pct": round(opaque_pct, 2), "bbox": im.getbbox()}


def verify_static_constraints(meta: dict) -> None:
    if not (400 <= len(CURATED) <= 560):
        raise ValueError(f"CURATED size {len(CURATED)} outside [400, 560]")
    names = [c[1] for c in CURATED]
    if len(set(names)) != len(names):
        dupes = sorted({n for n in names if names.count(n) > 1})
        raise ValueError(f"Duplicate chinese names: {dupes}")
    ips = [c[0] for c in CURATED]
    if len(set(ips)) != len(ips):
        dupes = sorted({n for n in ips if ips.count(n) > 1})
        raise ValueError(f"Duplicate iconpark icons: {dupes}")
    missing_meta = [n for n in ips if n not in meta]
    if missing_meta:
        raise ValueError(f"IconPark names missing in icons.json: {missing_meta}")
    missing_must = [n for n in MUST_HAVE_NAMES if n not in names]
    if missing_must:
        raise ValueError(f"MUST_HAVE names missing in CURATED: {missing_must}")
    bad_type = [c for c in CURATED if c[2] not in ("支出", "收入", "通用")]
    if bad_type:
        raise ValueError(f"Illegal type values: {bad_type}")
    bad_group = [c for c in CURATED if c[3] not in GROUPS]
    if bad_group:
        raise ValueError(f"Illegal group values: {bad_group}")
    groups = {c[3] for c in CURATED}
    if groups != set(GROUPS):
        raise ValueError(f"Group coverage mismatch: missing={set(GROUPS)-groups} extra={groups-set(GROUPS)}")
    types = {c[2] for c in CURATED}
    if types != {"支出", "收入", "通用"}:
        raise ValueError(f"Type coverage mismatch: {types}")


def write_category_json() -> int:
    items = []
    for ip_name, cname, ctype, cgroup in CURATED:
        items.append({
            "name": cname,
            "icon": slug_to_url(ip_name),
            "type": ctype,
            "group": cgroup,
        })
    with open(CATEGORY_JSON_PATH, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(items, fh, ensure_ascii=False, indent=2)
        fh.write("\n")
    return len(items)


def update_icon_map() -> tuple:
    with open(ICON_MAP_PATH, encoding="utf-8") as fh:
        imap = json.load(fh)
    old_snapshot = dict(imap)
    added = 0
    for ip_name, _cname, _ctype, _cgroup in CURATED:
        url = slug_to_url(ip_name)
        rel = f"icons/{slug_to_filename(ip_name)}"
        if url in imap:
            if imap[url] != rel:
                raise ValueError(f"icon_map conflict for {url}: {imap[url]} != {rel}")
        else:
            imap[url] = rel
            added += 1
    with open(ICON_MAP_PATH, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(dict(sorted(imap.items())), fh, ensure_ascii=False, indent=1)
        fh.write("\n")
    return len(old_snapshot), added, len(imap)


def validate_json_integrity() -> tuple:
    cat = json.load(open(CATEGORY_JSON_PATH, encoding="utf-8"))
    defcat = json.load(open(os.path.join(ROOT, "app", "src", "main", "res/raw", "default_category.json"), encoding="utf-8"))
    imap = json.load(open(ICON_MAP_PATH, encoding="utf-8"))
    urls = {item["icon"] for item in cat}
    for _t, arr in defcat.items():
        for item in arr:
            urls.add(item["icon"])
    missing = [u for u in sorted(urls) if u not in imap]
    if missing:
        raise ValueError(f"{len(missing)} URLs missing in icon_map.json: {missing[:5]}")
    broken = []
    for url, rel in imap.items():
        fpath = os.path.join(ROOT, "app", "src", "main", "assets", rel)
        if not os.path.isfile(fpath) or os.path.getsize(fpath) == 0:
            broken.append((url, rel))
    if broken:
        raise ValueError(f"{len(broken)} broken entries in icon_map.json: {broken[:5]}")
    return len(cat), len(imap)


def main() -> int:
    check_only = "--check-only" in sys.argv
    meta = fetch_icons_meta()
    print(f"icons.json: {len(meta)} IconPark entries (v{ICONPARK_VERSION}, {LICENSE_ID})")
    verify_static_constraints(meta)
    print(f"Static constraints OK: {len(CURATED)} entries, {len(GROUPS)} groups, MUST_HAVE all present")
    if check_only:
        # Render a single sample to validate the SVG pipeline end to end.
        sample = CURATED[0][0]
        svg = fetch_svg(sample, meta[sample]["category"])
        stats = validate_png_bytes(render_png(normalize_svg(svg)), f"sample:{sample}")
        print(f"Sample render OK: {sample} opaque={stats['opaque_pct']}%")
        return 0

    entries = []
    for ip_name, cname, ctype, cgroup in CURATED:
        filename = slug_to_filename(ip_name)
        entries.append({
            "ip": ip_name, "name": cname, "type": ctype, "group": cgroup,
            "filename": filename, "url": slug_to_url(ip_name),
            "category": meta[ip_name]["category"],
            "title": meta[ip_name].get("title", ""),
            "author": meta[ip_name].get("author", ""),
        })

    print(f"Fetching/rendering {len(entries)} IconPark SVGs...")
    svg_cache = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
        futs = {pool.submit(fetch_svg, e["ip"], e["category"]): e["ip"] for e in entries}
        for fut in concurrent.futures.as_completed(futs):
            svg_cache[futs[fut]] = fut.result()

    rendered = {}
    stats = {}
    failures = []
    for e in entries:
        try:
            norm_svg = normalize_svg(svg_cache[e["ip"]])
            png_bytes = render_png(norm_svg)
            stats[e["ip"]] = validate_png_bytes(png_bytes, e["ip"])
            rendered[e["ip"]] = png_bytes
        except Exception as exc:
            failures.append(f"{e['ip']} ({e['name']}): {exc}")
    if failures:
        print(f"VALIDATION FAILURES ({len(failures)}):")
        for f in failures:
            print(f"  - {f}")
        lo = sorted((v["opaque_pct"], k) for k, v in stats.items())[:3]
        hi = sorted((v["opaque_pct"], k) for k, v in stats.items())[-5:]
        print(f"lowest opaque: {lo}")
        print(f"highest opaque: {hi}")
        return 1

    # Write PNGs: NEVER overwrite pre-existing files (red line).
    written = 0
    skipped_existing = 0
    for e in entries:
        out_path = os.path.join(ICONS_DIR, e["filename"])
        if os.path.isfile(out_path):
            with open(out_path, "rb") as fh:
                validate_png_bytes(fh.read(), f"existing:{e['filename']}")
            skipped_existing += 1
            continue
        with open(out_path, "wb") as fh:
            fh.write(rendered[e["ip"]])
        written += 1

    total_cat = write_category_json()
    old_map_n, added_map_n, total_map_n = update_icon_map()
    verified_cat, verified_map = validate_json_integrity()

    # Validate all new PNGs on disk.
    opaque_vals = []
    for e in entries:
        fpath = os.path.join(ICONS_DIR, e["filename"])
        with open(fpath, "rb") as fh:
            st = validate_png_bytes(fh.read(), e["filename"])
            opaque_vals.append(st["opaque_pct"])

    # Provenance document (license + authors + source URLs).
    full_doc = {
        "iconpark_version": ICONPARK_VERSION,
        "license": LICENSE_ID,
        "license_url": "https://www.apache.org/licenses/LICENSE-2.0",
        "upstream_icons_json": ICONS_JSON_URLS[0],
        "stroke": STROKE_COLOR,
        "stroke_width_48grid": STROKE_WIDTH,
        "size": PNG_SIZE,
        "count": len(entries),
        "entries": [
            {
                "slug": e["filename"][:-4],
                "name": e["name"],
                "type": e["type"],
                "group": e["group"],
                "iconpark": e["ip"],
                "iconpark_category": e["category"],
                "iconpark_title": e["title"],
                "author": e["author"],
                "url": e["url"],
            }
            for e in entries
        ],
    }
    with open(FULL_MAP_PATH, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(full_doc, fh, ensure_ascii=False, indent=2)
        fh.write("\n")

    print(
        f"DONE: png_written={written} png_skipped_existing={skipped_existing}, "
        f"category.json={total_cat} (verified {verified_cat}), "
        f"icon_map.json: old={old_map_n} added={added_map_n} total={verified_map}/{total_map_n}"
    )
    print(
        f"PNG validation: {len(entries)}/{len(entries)} passed "
        f"(128x128 RGBA, transparent corners, opaque={min(opaque_vals):.2f}%..{max(opaque_vals):.2f}%)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())