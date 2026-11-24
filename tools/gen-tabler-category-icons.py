#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Generate unified Design System B Tabler Outline PNG icons (128x128) for:
  Part A: All generic A-class category PNGs in tools/icon-map-v2.json (387 entries,
          skipping asset_icon_cash.png) + 4 missed generic category PNGs in
          res/raw/category.json & default_category.json (391 total).
  Part B: Curated expansion of 131 modern everyday life-icon entries
          (tabler_<slug>.png), appended to app/src/main/res/raw/category.json
          and registered in app/src/main/assets/icons/icon_map.json.

All SVGs are fetched from @tabler/icons@3.52.0 (MIT License), cached under
$TEMP/tabler-outline-3.52-cache/, normalized to:
  stroke="#18181B" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"
  fill="none" viewBox="0 0 24 24"
and rendered to 128x128 RGBA transparent PNGs via cairosvg, then validated
with Pillow (128x128 RGBA, transparent corners, 2.5%-45% opaque pixels).

NEVER overwrites asset_* / assetv2_* or C-class third-party brand logos.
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
V2_MAP_PATH = os.path.join(ROOT, "tools", "icon-map-v2.json")
FULL_MAP_PATH = os.path.join(ROOT, "tools", "icon-map-tabler-full.json")
ICONS_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "icons")
ICON_MAP_PATH = os.path.join(ICONS_DIR, "icon_map.json")
CATEGORY_JSON_PATH = os.path.join(ROOT, "app", "src", "main", "res", "raw", "category.json")
DEFAULT_CATEGORY_JSON_PATH = os.path.join(ROOT, "app", "src", "main", "res", "raw", "default_category.json")

TABLER_VERSION = "3.52.0"
UNPKG_SVG_URL = f"https://unpkg.com/@tabler/icons@{TABLER_VERSION}/icons/outline/{{}}.svg"
JSDELIVR_SVG_URL = f"https://cdn.jsdelivr.net/npm/@tabler/icons@{TABLER_VERSION}/icons/outline/{{}}.svg"
LOCAL_URL_PREFIX = "https://local.tabler.icons/"

CACHE_DIR = os.path.join(os.environ.get("TEMP") or os.environ.get("TMP") or "/tmp", "tabler-outline-3.52-cache")

STROKE_COLOR = "#18181B"
STROKE_WIDTH = "1.9"
VIEW_BOX = "0 0 24 24"
PNG_SIZE = 128

# ---------------------------------------------------------------------------
# Part A: Mapping tables from icon-map-v2.json -> Tabler 3.52.0 Outline
# ---------------------------------------------------------------------------

# Direct Material Symbols -> Tabler 3.52.0 Outline
MSYMBOLS_TO_TABLER = {
    "accessibility-new": "walk",
    "airport-shuttle": "bus",
    "apartment": "building-community",
    "apps": "apps",
    "baby-changing-station": "diaper",
    "backpack": "backpack",
    "badge": "id-badge-2",
    "bakery-dining": "bread",
    "battery-charging-full": "battery-charging",
    "book": "book",
    "breakfast-dining": "egg-fried",
    "build": "tools",
    "business-center": "briefcase",
    "cable": "usb",
    "cake": "cake",
    "call": "phone",
    "car-repair": "car-lifter",
    "card-membership": "crown",
    "casino": "dice",
    "celebration": "confetti",
    "chair": "armchair",
    "checkroom": "shirt",
    "child-care": "baby-carriage",
    "child-friendly": "horse-toy",
    "cleaning-services": "wash-eco",
    "commute": "car",
    "computer": "device-laptop",
    "confirmation-number": "ticket",
    "content-cut": "scissors",
    "cookie": "cookie",
    "coronavirus": "test-pipe",
    "currency-bitcoin": "currency-bitcoin",
    "currency-exchange": "currency-dollar",
    "currency-yuan": "currency-yuan",
    "devices": "devices",
    "dinner-dining": "tools-kitchen-2",
    "directions-boat": "ship",
    "directions-bus": "bus",
    "directions-car": "car",
    "directions-run": "run",
    "downhill-skiing": "snowboarding",
    "download": "arrow-down-left",
    "eco": "plant-2",
    "edit": "pencil",
    "egg": "egg",
    "elderly": "users-heart",
    "electric-bolt": "bolt",
    "electrical-services": "plug",
    "emoji-food-beverage": "cup",
    "engineering": "tool",
    "ev-station": "charging-pile",
    "event-repeat": "repeat",
    "eyeglasses": "eyeglass-2",
    "face-retouching-natural": "sparkles",
    "family-restroom": "users-group",
    "fastfood": "burger",
    "favorite": "heart",
    "featured-seasonal-and-gifts": "gift",
    "female": "woman",
    "fireplace": "flame",
    "fitness-center": "barbell",
    "flag": "flag",
    "flight": "plane",
    "front-hand": "hand-finger",
    "gamepad": "device-gamepad-2",
    "gas-meter": "flame",
    "gavel": "gavel",
    "golf-course": "golf",
    "group": "users",
    "handshake": "heart-handshake",
    "headphones": "headphones",
    "health-and-safety": "shield-check",
    "hiking": "trekking",
    "home": "home",
    "hot-tub": "bath",
    "hotel": "bed",
    "house": "home-dollar",
    "how-to-reg": "clipboard-check",
    "ice-skating": "ice-skating",
    "icecream": "ice-cream-2",
    "ink-pen": "ballpen",
    "insert-chart": "chart-candle",
    "inventory-2": "gift",
    "kayaking": "kayak",
    "kebab-dining": "meat",
    "keyboard": "keyboard",
    "king-bed": "bed",
    "kitchen": "salt",
    "library-music": "music",
    "liquor": "beer",
    "live-tv": "device-tv",
    "local-activity": "ticket",
    "local-cafe": "coffee",
    "local-drink": "bottle",
    "local-florist": "flower",
    "local-gas-station": "gas-station",
    "local-hospital": "building-hospital",
    "local-laundry-service": "wash-machine",
    "local-parking": "parking",
    "local-shipping": "package",
    "local-taxi": "car",
    "lock": "lock",
    "luggage": "luggage",
    "lunch-dining": "tools-kitchen-2",
    "medical-mask": "face-mask",
    "medical-services": "stethoscope",
    "medication": "pill",
    "menu-book": "book",
    "monitor-heart": "heart-rate-monitor",
    "more-horiz": "dots",
    "movie": "movie",
    "moving": "truck-delivery",
    "museum": "building-pavilion",
    "music-note": "music",
    "nightlife": "glass-cocktail",
    "nutrition": "apple",
    "outdoor-grill": "grill",
    "palette": "palette",
    "payments": "cash",
    "pedal-bike": "bike",
    "percent": "percentage",
    "pets": "paw",
    "photo-camera": "camera",
    "piano": "piano",
    "play-circle": "player-play",
    "play-lesson": "school",
    "podcasts": "microphone-2",
    "pool": "swimming",
    "pregnant-woman": "baby-carriage",
    "print": "printer",
    "public": "world",
    "quiz": "certificate",
    "ramen-dining": "bowl-chopsticks",
    "real-estate-agent": "home-key",
    "receipt": "receipt",
    "receipt-long": "receipt-2",
    "recycling": "recycle",
    "redeem": "gift",
    "request-quote": "cash-banknote",
    "rice-bowl": "bowl",
    "roller-skating": "roller-skating",
    "room-service": "bell",
    "router": "router",
    "sanitizer": "bottle",
    "savings": "pig-money",
    "school": "school",
    "scuba-diving": "scuba-diving",
    "self-care": "brush",
    "self-improvement": "yoga",
    "sell": "tag",
    "set-meal": "fish",
    "shield": "shield",
    "shopping-bag": "shopping-bag",
    "shopping-basket": "carrot",
    "shopping-cart": "shopping-cart",
    "show-chart": "chart-line",
    "shower": "bath",
    "skateboarding": "skateboarding",
    "smartphone": "device-mobile",
    "smoking-rooms": "smoking",
    "soap": "spray",
    "soup-kitchen": "soup",
    "speed": "gauge",
    "sports-baseball": "ball-baseball",
    "sports-basketball": "ball-basketball",
    "sports-esports": "device-gamepad-2",
    "sports-mma": "karate",
    "sports-soccer": "ball-football",
    "sports-tennis": "ball-tennis",
    "storefront": "building-store",
    "subway": "train",
    "surfing": "wave-sine",
    "swap-horiz": "arrows-exchange",
    "syringe": "vaccine",
    "takeout-dining": "package",
    "temple-buddhist": "flame",
    "theater-comedy": "masks-theater",
    "thumb-up": "thumb-up",
    "toll": "coin",
    "toys": "horse-toy",
    "train": "train",
    "tram": "train",
    "trending-up": "trending-up",
    "trophy": "trophy",
    "two-wheeler": "motorbike",
    "vaccines": "vaccine",
    "verified-user": "shield-check",
    "video-library": "device-tv",
    "visibility": "eye",
    "volunteer-activism": "heart-handshake",
    "watch": "device-watch",
    "water-drop": "droplet",
    "wb-sunny": "sun-high",
    "weekend": "sofa",
    "work": "briefcase",
    "workspace-premium": "award",
}

# Refinements for existing Tabler entries in icon-map-v2.json that were deprecated/renamed or imprecise
TABLER_FIXES = {
    "scarf": "hanger",
    "watch": "device-watch",
    "syringe": "vaccine",
}

# Per-filename semantic overrides for higher precision in Tabler 3.52.0
FILENAME_OVERRIDES = {
    "cateic_other.png": "dots",
    "cateic_richang2.png": "dots",
    "cateic_naicha.png": "bubble-tea-2",
    "cateic_huoguo.png": "soup",
    "cateic_shaokao.png": "grill",
    "cate_mian.png": "bowl-chopsticks",
    "ic_cate2_yexiao.png": "bowl-chopsticks",
    "cate_xbk.png": "burger",
    "cateic_yinshi.png": "tools-kitchen-2",
    "cateic_canju.png": "tools-kitchen-2",
    "cate_seafood.png": "fish",
    "cateic_meat.png": "meat",
    "cate_egg.png": "egg",
    "cate_shucai.png": "carrot",
    "cate_shuiguo.png": "apple",
    "cateic_niunai.png": "milk",
    "cateic_cha.png": "cup",
    "cateic_coffee.png": "coffee",
    "cate_ruixing.png": "coffee",
    "cateic_eleme.png": "package",
    "cateic_meituan.png": "package",
    "ic_cate2_waimai.png": "package",
    "cateic_wangluo.png": "wifi",
    "cateic_tengxunjiasu.png": "gauge",
    "cateic_uujiasuqi.png": "gauge",
    "cateic_yundong.png": "run",
    "cateic_qixing.png": "bike",
    "cateic_gongxiangdc.png": "bike",
    "ic_cate2_zixingche.png": "bike",
    "ic_cate2_qichebaoxian.png": "car-4wd",
    "ic_cate2_qichechongdian.png": "charging-pile",
    "ic_cate2_qichejiayou.png": "gas-station",
    "ic_cate2_qichetingchefei.png": "parking",
    "ic_cate2_qichefakuan.png": "receipt-2",
    "ic_cate2_dache.png": "car",
    "cateic_qiche.png": "car",
    "cateic3_pinli.png": "users-group",
    "cateic_qingke.png": "bus",
    "ic_cate2_gongjiao.png": "bus",
    "ic_cate2_ditie2.png": "train",
    "cateic_huoche.png": "train",
    "cate_cixuanfu.png": "train",
    "ic_cate2_feiji.png": "plane",
    "cateic_lunchuan.png": "ferry",
    "ic_cate2_fangzu.png": "home-key",
    "ic_cate2_fangdai.png": "home-dollar",
    "ic_cate2_zujin.png": "home",
    "ic_cate2_shuidianmei.png": "home-heart",
    "cateic_shuifei.png.png": "droplet",
    "cateic_dianfei.png": "bolt",
    "cateic_ranqi.png": "flame",
    "cateic_qunuan.png": "flame",
    "cate_wyf.png": "building-community",
    "cateic3_jiaju.png": "sofa",
    "cate_ljd.png": "device-tv",
    "ic_cate3_qingjie.png": "wash-eco",
    "cate_xjj.png": "spray",
    "cateic_xizao.png": "bath",
    "cateic_xiyiye.png": "wash-machine",
    "cateic_shouban.png": "lego",
    "cateic_manghe.png": "lego",
    "cateic_wanju.png": "horse-toy",
    "cateic_jianshenfang.png": "barbell",
    "cateic_jianshenqicai.png": "barbell",
    "cateic_yujia2.png": "yoga",
    "cateic_youyong.png": "swimming",
    "cateic_paobu.png": "run",
    "cateic_lanqiu.png": "ball-basketball",
    "cateic_zuqiu.png": "ball-football",
    "cateic_yumaoqiu.png": "ball-tennis",
    "cateic_wangqiu.png": "ball-tennis",
    "cateic_pingpang.png": "ping-pong",
    "cateic_bangqiu.png": "ball-baseball",
    "cateic_gaoerfu.png": "golf",
    "cateic_boji.png": "karate",
    "cateic_huaxue.png": "snowboarding",
    "cateic_huabing.png": "ice-skating",
    "cateic_huaban.png": "skateboarding",
    "cateic_lunhua.png": "roller-skating",
    "cateic_chonglang.png": "wave-sine",
    "cateic_qianshui.png": "scuba-diving",
    "cateic_piaoliu.png": "kayak",
    "cateic_tubu.png": "trekking",
    "cateic_luying.png": "tent",
    "cateic_gupiao.png": "chart-candle",
    "cateic_jijin.png": "chart-line",
    "cateic_huangjin.png": "coin",
    "ic_cate2_baoxian.png": "shield-check",
    "ic_cate2_gongjijin.png": "pig-money",
    "cateic_jicun.png": "pig-money",
    "ic_cate2_linghuaqian.png": "coin-yuan",
    "cateic_shenghuofei.png": "currency-yuan",
    "cateic_gongzi.png": "cash",
    "ic_cate2_gongzi.png": "cash",
    "ic_cate2_jiangjin.png": "trophy",
    "ic_cate2_ticheng.png": "percentage",
    "ic_cate2_jiangxuejin.png": "award",
    "ic_cate3_butie.png": "cash-banknote",
    "cateic_fahongbao.png": "gift",
    "cateic_yasuiqian.png": "gift",
    "cateic_lixi.png": "trending-up",
    "ic_cate2_shouxufei.png": "receipt-2",
    "cate_fuwufei.png": "receipt",
    "cate_nianfei.png": "repeat",
    "cate_guanshui.png": "receipt-tax",
    "cate_fapiao.png": "receipt",
    "ic_cate3_zhuanrang.png": "recycle",
    "cateic_zhihuan.png": "arrows-exchange",
    "ic_cate3_yingshou.png": "arrow-down-left",
    "cate_yajin.png": "lock",
    "cateic_renqing.png": "heart-handshake",
    "ic_cate2_juanzeng.png": "heart-handshake",
    "ic_cate2_juhui.png": "confetti",
    "cateic_pengyou.png": "users",
    "cateic_jiaren.png": "users-group",
    "ic_cate2_fumu.png": "users-heart",
    "ic_cate2_lianai.png": "heart",
    "cateic_dangfei.png": "flag",
    "cateic_tuanfei.png": "flag",
    "cateic_lvxing.png": "luggage",
    "cateic3_jiudian.png": "bed",
    "cate_qianzheng.png": "e-passport",
    "ic_cate2_kuaidi.png": "package",
    "cate_huolala.png": "truck-delivery",
    "cate_lvshifei1.png": "gavel",
    "cate_lvshifei2.png": "gavel",
    "cateic_zhongjie.png": "home-key",
    "ic_cate2_apphuiyuan.png": "crown",
    "cate_tool.png": "tools",
    "cate_rengongfei.png": "tool",
    "cateic_chongdianbao.png": "battery-charging",
    "cateic_diannao.png": "device-laptop",
    "cate_dianpc.png": "device-laptop",
    "cateic_erji.png": "headphones",
    "cateic_jianpan.png": "keyboard",
    "cate_phone.png": "device-mobile",
    "ic_cate2_shouijpeijian.png": "usb",
    "cateic_shuma.png": "devices",
    "cate_piano.png": "piano",
    "cate_guitar.png": "guitar-pick",
    "cateic_zhanlan.png": "building-pavilion",
    "cateic_yanchu.png": "masks-theater",
    "ic_cate2_menpiao.png": "ticket",
    "ic_cate2_dianying.png": "movie",
    "cateic_disney.png": "movie",
    "cateic_hbo.png": "device-tv",
    "cateic_majiang.png": "dice",
    "cateic_caipiao.png": "ticket",
    "ic_cate2_xiangji.png": "camera",
    "cateic_wenju.png": "pencil",
    "ic_cate2_shuji.png": "book",
    "cateic_xuexi.png": "book",
    "ic_cate2_kaoshi.png": "certificate",
    "cate_kecheng.png": "book",
    "cateic_baomingfei.png": "clipboard-check",
    "cateic_peixun.png": "school",
    "cate_shufa.png": "ballpen",
    "cate_meishu.png": "palette",
    "cate_fuyin.png": "printer",
    "cateic_gongzuo.png": "briefcase",
    "cate_microsoft.png": "apps",
    "cate_yanjing.png": "eyeglass-2",
    "cateic_toushi.png": "eyeglass-2",
    "cate_awatch.png": "device-watch",
    "cate_watch.png": "device-watch",
    "cateic_baobao.png": "briefcase",
    "cate_yinxiang.png": "luggage",
    "cateic_yifu.png": "shirt",
    "cateic_fushi.png": "shirt",
    "cateic_neiyi.png": "shirt",
    "cate_wenxiong.png": "shirt",
    "cate_qqny.png": "shirt",
    "cate_qiuku.png": "shirt",
    "cate_hanfu.png": "shirt",
    "cateic_qunzi.png": "shirt",
    "cateic_kuzi.png": "shirt",
    "cate_miumiu.png": "shirt",
    "cate_ochirly.png": "shirt",
    "cate_only.png": "shirt",
    "cate_hm.png": "shirt",
    "cate_primark.png": "shirt",
    "cate_uniqlo.png": "shirt",
    "cate_vm.png": "shirt",
    "cate_zara.png": "shirt",
    "cate_arcteryx.png": "backpack",
    "cate_northface.png": "backpack",
    "cateic_meifa.png": "scissors",
    "cate_meifa.png": "scissors",
    "ic_cate2_lifa.png": "scissors",
    "cateic_sangna.png": "bath",
    "cateic_yimei.png": "sparkles",
    "cateic_shuiguangzhen.png": "vaccine",
    "ic_cate2_yibao.png": "shield-check",
    "cateic_yiliao.png": "stethoscope",
    "ic_cate2_jiuzhen.png": "building-hospital",
    "cate_jiuzhen.png": "building-hospital",
    "ic_cate2_guahao.png": "clipboard-plus",
    "cateic_jiuzhenka.png": "id-badge-2",
    "ic_cate2_yaoping.png": "pill",
    "ic_cate2_baojian.png": "heart-rate-monitor",
    "ic_cate2_zhuyuan.png": "bed",
    "cate_chanjian.png": "baby-carriage",
    "ic_cate_hesuan.png": "test-pipe",
    "cate_vaccine.png": "vaccine",
    "cateic_yimiao.png": "vaccine",
    "ic_cate_kouzhao.png": "face-mask",
    "cate_hua.png": "flower",
    "cateic_lvzhi.png": "plant-2",
    "cateic_pet.png": "paw",
    "cate_pet_jiyang.png": "paw",
    "cate_petbed.png": "paw",
    "cat_petpill.png": "pill",
    "cate_petwater.png": "droplet",
    "cate_qifu.png": "flame",
    "cate_wsj.png": "woman",
    "cate_tampon.png": "woman",
    "cate_condom.png": "shield",
    "cate_yan.png": "smoking",
    "cate_yanjiu.png": "smoking",
    "cateic_gouwu2.png": "shopping-cart",
    "ic_cate2_appgoumai.png": "shopping-cart",
    "cateic_jingdong.png": "building-store",
    "cateic_riyongpin.png": "shopping-bag",
    "cateic_zaojiao.png": "horse-toy",
    "cate_erke.png": "baby-carriage",
    "cateic_haizi.png": "baby-carriage",
    "cateic_qinziyou.png": "users-group",
    "cateic_zhiniaoku.png": "diaper",
}

# Text-only musical instruments in icon-map-v2.json -> Tabler Outline icons (eliminates #5C6BC0 indigo!)
TEXT_TO_TABLER = {
    "二胡": "music",
    "口琴": "music",
    "古筝": "music",
    "大提琴": "music",
    "小号": "music",
    "小提琴": "music",
    "手风琴": "music",
    "琵琶": "guitar-pick",
    "竖琴": "music",
    "萨克斯": "music",
    "长号": "music",
    "长笛": "music",
    "阮": "guitar-pick",
}

# 4 generic A-class category PNGs in category.json / default_category.json missed in icon-map-v2.json
MISSED_GENERIC_CATEGORY = {
    "cateic_licai.png": {"tabler": "chart-line", "name": "理财"},
    "cateic_spa.png": {"tabler": "massage", "name": "SPA"},
    "ic_cate2_kge.png": {"tabler": "microphone-2", "name": "K歌"},
    "ic_cate2_wancan.png": {"tabler": "tools-kitchen-2", "name": "晚餐"},
}

# ---------------------------------------------------------------------------
# Part B: Curated +131 Life Icon Expansion (zero duplicate names in category.json)
# Tuple: (slug, chinese_name, tabler_icon, type)
# ---------------------------------------------------------------------------
EXTRA_LIFE_ICONS = [
    ("tabler_dining", "餐饮", "tools-kitchen-2", "支出"),
    ("tabler_grocery", "买菜", "carrot", "支出"),
    ("tabler_bubble_tea", "茶饮", "bubble-tea-2", "支出"),
    ("tabler_dessert", "甜品", "ice-cream-2", "支出"),
    ("tabler_bakery", "烘焙", "baguette", "支出"),
    ("tabler_light_meal", "轻食", "salad", "支出"),
    ("tabler_salad", "沙拉", "avocado", "支出"),
    ("tabler_fast_food", "快餐", "burger", "支出"),
    ("tabler_pizza", "披萨", "pizza", "支出"),
    ("tabler_craft_beer", "精酿", "beer", "支出"),
    ("tabler_cocktail", "微醺", "glass-cocktail", "支出"),
    ("tabler_champagne", "聚餐", "glass-champagne", "支出"),
    ("tabler_treat_meal", "请客", "chef-hat", "支出"),
    ("tabler_milkshake", "饮品", "milkshake", "支出"),
    ("tabler_supermarket", "超市", "basket", "支出"),
    ("tabler_convenience_store", "便利店", "building-store", "支出"),
    ("tabler_high_speed_rail", "高铁", "train", "支出"),
    ("tabler_flight_ticket", "机票", "plane-departure", "支出"),
    ("tabler_transit", "出行", "route", "支出"),
    ("tabler_car_wash", "洗车", "wash-eco", "支出"),
    ("tabler_car_maintenance", "汽车保养", "car-lifter", "支出"),
    ("tabler_car_care", "养车", "car-4wd", "支出"),
    ("tabler_ev_charger", "充电桩", "charging-pile", "支出"),
    ("tabler_highway_etc", "高速ETC", "road", "支出"),
    ("tabler_housing", "住房", "home", "支出"),
    ("tabler_home_living", "居家", "home-heart", "支出"),
    ("tabler_rent_house", "租房", "home-key", "支出"),
    ("tabler_moving", "搬家", "home-move", "支出"),
    ("tabler_home_repair", "家政维修", "home-cog", "支出"),
    ("tabler_housekeeping", "家政保洁", "home-hand", "支出"),
    ("tabler_repair", "维修", "tools", "支出"),
    ("tabler_utilities", "水电", "bolt", "支出"),
    ("tabler_internet_fee", "网费", "wifi", "支出"),
    ("tabler_daily_use", "日用", "shopping-bag", "支出"),
    ("tabler_online_shopping", "网购", "package", "支出"),
    ("tabler_window_shopping", "逛街", "shopping-cart", "支出"),
    ("tabler_mail_post", "邮寄", "mail", "支出"),
    ("tabler_express_delivery", "同城闪送", "truck-delivery", "支出"),
    ("tabler_parenting", "育儿", "baby-carriage", "支出"),
    ("tabler_maternity", "母婴", "diaper", "支出"),
    ("tabler_pet_vet", "宠物医疗", "first-aid-kit", "支出"),
    ("tabler_pet_grooming", "宠物美容", "scissors", "支出"),
    ("tabler_pet_bowl", "宠物用品", "dog-bowl", "支出"),
    ("tabler_dog_walk", "遛狗", "dog", "支出"),
    ("tabler_skincare", "护肤", "droplet", "支出"),
    ("tabler_personal_care", "洗护", "wash", "支出"),
    ("tabler_dry_clean", "干洗", "hanger", "支出"),
    ("tabler_accessories", "饰品", "diamond", "支出"),
    ("tabler_sunglasses", "墨镜", "sunglasses", "支出"),
    ("tabler_optometry", "配镜", "eyeglass-2", "支出"),
    ("tabler_subscription", "会员订阅", "repeat", "支出"),
    ("tabler_ai_tools", "AI工具", "ai", "支出"),
    ("tabler_cloud_service", "云服务", "cloud", "支出"),
    ("tabler_server_domain", "域名服务器", "server", "支出"),
    ("tabler_tech_accessories", "数码配件", "usb", "支出"),
    ("tabler_tablet", "平板", "device-tablet", "支出"),
    ("tabler_smartwatch", "智能手表", "device-watch", "支出"),
    ("tabler_laptop", "笔记本", "device-laptop", "支出"),
    ("tabler_projector", "投影仪", "device-projector", "支出"),
    ("tabler_game_topup", "游戏充值", "device-gamepad-2", "支出"),
    ("tabler_drama_game", "剧本杀", "masks-theater", "支出"),
    ("tabler_board_game", "桌游", "meeple", "支出"),
    ("tabler_designer_toy", "潮玩", "lego", "支出"),
    ("tabler_puzzle", "拼图", "puzzle", "支出"),
    ("tabler_chess", "棋牌", "chess", "支出"),
    ("tabler_bowling", "保龄球", "bowling", "支出"),
    ("tabler_ping_pong", "桌球", "ping-pong", "支出"),
    ("tabler_photography", "摄影", "camera", "支出"),
    ("tabler_drone", "无人机", "drone", "支出"),
    ("tabler_instrument", "乐器", "music", "支出"),
    ("tabler_vinyl", "黑胶唱片", "vinyl", "支出"),
    ("tabler_concert", "演唱会", "microphone-2", "支出"),
    ("tabler_theater_show", "话剧", "theater", "支出"),
    ("tabler_museum", "博物馆", "building-pavilion", "支出"),
    ("tabler_theme_park", "游乐园", "building-carousel", "支出"),
    ("tabler_flowers", "鲜花", "flower", "支出"),
    ("tabler_floristry", "花艺", "plant-2", "支出"),
    ("tabler_pilates", "普拉提", "stretching", "支出"),
    ("tabler_personal_trainer", "私教", "exercise-ball", "支出"),
    ("tabler_mountaineering", "登山", "mountain", "支出"),
    ("tabler_campsite", "野营", "campfire", "支出"),
    ("tabler_scuba_tank", "潜水装备", "scuba-diving-tank", "支出"),
    ("tabler_helmet", "骑行装备", "helmet", "支出"),
    ("tabler_health_checkup", "体检", "heart-rate-monitor", "支出"),
    ("tabler_dental", "牙科", "dental", "支出"),
    ("tabler_eye_care", "眼科", "eye", "支出"),
    ("tabler_counseling", "心理咨询", "brain", "支出"),
    ("tabler_medicine_fee", "医药费", "pills", "支出"),
    ("tabler_tcm", "保健按摩", "massage", "支出"),
    ("tabler_office", "办公", "briefcase", "支出"),
    ("tabler_stationery", "办公文具", "pencil", "支出"),
    ("tabler_books", "书本", "books", "支出"),
    ("tabler_reading", "阅读", "book", "支出"),
    ("tabler_ebook", "电子书", "notebook", "支出"),
    ("tabler_certification", "考证", "file-certificate", "支出"),
    ("tabler_language_study", "外语", "language", "支出"),
    ("tabler_investment", "投资", "trending-up", "通用"),
    ("tabler_dividend", "分红", "chart-pie", "收入"),
    ("tabler_auto_invest", "定投", "chart-area-line", "通用"),
    ("tabler_saving_pig", "攒钱", "pig-money", "通用"),
    ("tabler_part_time", "兼职", "coin-yuan", "收入"),
    ("tabler_side_hustle", "副业", "briefcase-2", "收入"),
    ("tabler_side_income", "外快", "cash-banknote", "收入"),
    ("tabler_royalty", "稿费", "ballpen", "收入"),
    ("tabler_reimburse", "报销", "receipt-yuan", "收入"),
    ("tabler_secondhand", "二手", "recycle", "通用"),
    ("tabler_cash_gift", "礼金", "gift-card", "通用"),
    ("tabler_send_red_packet", "发红包", "gift", "支出"),
    ("tabler_wedding_gift", "随礼", "heart-handshake", "支出"),
    ("tabler_parents_care", "孝敬父母", "users-heart", "支出"),
    ("tabler_donation", "捐款", "heart-plus", "支出"),
    ("tabler_charity", "公益", "ribbon-health", "支出"),
    ("tabler_business_trip", "差旅", "luggage", "通用"),
    ("tabler_taxes", "税费", "receipt-tax", "支出"),
    ("tabler_income_tax", "个税", "percentage", "支出"),
    ("tabler_fine", "罚款", "receipt-refund", "支出"),
    ("tabler_legal_advice", "法律咨询", "scale", "支出"),
    ("tabler_notary", "公证", "gavel", "支出"),
    ("tabler_borrow_in", "借入", "arrow-down-left", "通用"),
    ("tabler_lend_out", "借出", "arrow-up-right", "通用"),
    ("tabler_repayment", "还款", "credit-card-pay", "通用"),
    ("tabler_refund", "退款", "credit-card-refund", "收入"),
    ("tabler_return_goods", "退货", "package-export", "收入"),
    ("tabler_installment", "分期", "calendar-dollar", "支出"),
    ("tabler_balance", "余额", "wallet", "通用"),
    ("tabler_team_building", "团建", "confetti", "支出"),
    ("tabler_birthday_party", "庆生", "balloon", "支出"),
    ("tabler_bookmark", "书签", "bookmark", "通用"),
    ("tabler_starred", "星标", "star", "通用"),
    ("tabler_tag", "标签", "tags", "通用"),
    ("tabler_wishlist", "心愿", "sparkles", "通用"),
]


def resolve_part_a():
    v2 = json.load(open(V2_MAP_PATH, encoding="utf-8"))
    part_a = {}
    for fname, info in sorted(v2.items()):
        # CRITICAL: Never touch asset icons
        if fname.startswith(("asset_", "assetv2_", "bank_", "ic_bank_")):
            continue
        name = info["name"]
        if fname in FILENAME_OVERRIDES:
            tabler = FILENAME_OVERRIDES[fname]
        elif info["type"] == "text":
            tabler = TEXT_TO_TABLER.get(name, "music")
        elif info["type"] == "tabler":
            raw_t = info["icon"]
            tabler = TABLER_FIXES.get(raw_t, raw_t)
        elif info["type"] == "msymbols":
            raw_m = info["icon"]
            if raw_m not in MSYMBOLS_TO_TABLER:
                raise KeyError(f"Unmapped MSymbols icon {raw_m!r} for {fname} ({name})")
            tabler = MSYMBOLS_TO_TABLER[raw_m]
        else:
            raise ValueError(f"Unknown type {info['type']!r} for {fname}")
        part_a[fname] = {"tabler": tabler, "name": name, "source": "icon-map-v2"}

    for fname, meta in sorted(MISSED_GENERIC_CATEGORY.items()):
        if fname not in part_a:
            part_a[fname] = {
                "tabler": meta["tabler"],
                "name": meta["name"],
                "source": "raw-category-generic",
            }
    return part_a


def fetch_svg(tabler_name: str) -> str:
    os.makedirs(CACHE_DIR, exist_ok=True)
    cache_path = os.path.join(CACHE_DIR, f"{tabler_name}.svg")
    if os.path.isfile(cache_path) and os.path.getsize(cache_path) > 0:
        with open(cache_path, encoding="utf-8") as fh:
            return fh.read()

    urls = [UNPKG_SVG_URL.format(tabler_name), JSDELIVR_SVG_URL.format(tabler_name)]
    last_err = None
    for attempt in range(4):
        url = urls[attempt % len(urls)]
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "tapaccounting-tabler-gen/1.0"})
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
    raise RuntimeError(f"Failed to fetch Tabler icon '{tabler_name}': {last_err}")


def normalize_svg(svg_text: str) -> bytes:
    ET.register_namespace("", "http://www.w3.org/2000/svg")
    root = ET.fromstring(svg_text)
    root.set("width", str(PNG_SIZE))
    root.set("height", str(PNG_SIZE))
    root.set("viewBox", VIEW_BOX)
    root.set("stroke", STROKE_COLOR)
    root.set("stroke-width", STROKE_WIDTH)
    root.set("stroke-linecap", "round")
    root.set("stroke-linejoin", "round")
    root.set("fill", "none")

    to_remove = []
    for el in list(root):
        d = (el.get("d") or "").replace(" ", "")
        if d in ("M00h24v24H0z", "M0,0h24v24H0z") and el.get("stroke") == "none":
            to_remove.append(el)
            continue

        fill = el.get("fill")
        stroke = el.get("stroke")
        if fill and fill.lower() != "none":
            el.set("fill", STROKE_COLOR)
            if stroke == "none":
                el.set("stroke", "none")
            else:
                el.set("stroke", STROKE_COLOR)
                el.set("stroke-width", STROKE_WIDTH)
                el.set("stroke-linecap", "round")
                el.set("stroke-linejoin", "round")
        else:
            el.set("fill", "none")
            el.set("stroke", STROKE_COLOR)
            el.set("stroke-width", STROKE_WIDTH)
            el.set("stroke-linecap", "round")
            el.set("stroke-linejoin", "round")

    for el in to_remove:
        root.remove(el)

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
    if not (2.5 <= opaque_pct <= 45.0):
        raise ValueError(f"{label}: opaque pixel ratio {opaque_pct:.2f}% outside [2.5%, 45%]")

    return {"opaque_pct": round(opaque_pct, 2), "bbox": im.getbbox()}


def update_category_json(part_b_entries: list) -> tuple[int, int]:
    existing = json.load(open(CATEGORY_JSON_PATH, encoding="utf-8"))
    # Remove any previous local.tabler.icons entries if re-running so script is idempotent
    base = [
        item for item in existing
        if not str(item.get("icon", "")).startswith(LOCAL_URL_PREFIX)
    ]
    existing_names = {item["name"].strip() for item in base}

    added = 0
    for item in part_b_entries:
        if item["name"] in existing_names:
            raise ValueError(f"Duplicate category name in category.json: {item['name']}")
        base.append({
            "name": item["name"],
            "icon": item["url"],
            "type": item["type"],
        })
        existing_names.add(item["name"])
        added += 1

    with open(CATEGORY_JSON_PATH, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(base, fh, ensure_ascii=False, indent=2)
        fh.write("\n")
    return len(existing) - (len(existing) - (len(base) - added)), added


def update_icon_map(part_b_entries: list) -> int:
    imap = json.load(open(ICON_MAP_PATH, encoding="utf-8"))
    for item in part_b_entries:
        imap[item["url"]] = f"icons/{item['filename']}"
    with open(ICON_MAP_PATH, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(dict(sorted(imap.items())), fh, ensure_ascii=False, indent=1)
        fh.write("\n")
    return len(imap)


def validate_json_integrity() -> tuple[int, int]:
    cat = json.load(open(CATEGORY_JSON_PATH, encoding="utf-8"))
    defcat = json.load(open(DEFAULT_CATEGORY_JSON_PATH, encoding="utf-8"))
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
    part_a = resolve_part_a()
    part_b = {}
    part_b_list = []
    for slug, cname, tabler, btype in EXTRA_LIFE_ICONS:
        filename = f"{slug}.png"
        url = f"{LOCAL_URL_PREFIX}{filename}"
        entry = {
            "slug": slug,
            "filename": filename,
            "name": cname,
            "tabler": tabler,
            "type": btype,
            "url": url,
        }
        part_b[filename] = entry
        part_b_list.append(entry)

    # Write full mapping document
    full_doc = {
        "tabler_version": TABLER_VERSION,
        "stroke": STROKE_COLOR,
        "stroke_width": STROKE_WIDTH,
        "viewBox": VIEW_BOX,
        "size": PNG_SIZE,
        "part_a_count": len(part_a),
        "part_b_count": len(part_b),
        "part_a": part_a,
        "part_b": part_b,
    }
    with open(FULL_MAP_PATH, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(full_doc, fh, ensure_ascii=False, indent=2)
        fh.write("\n")

    unique_tabler_names = sorted(
        {v["tabler"] for v in part_a.values()} | {v["tabler"] for v in part_b.values()}
    )
    print(f"Part A: {len(part_a)} generic category PNGs")
    print(f"Part B: {len(part_b)} curated life PNGs")
    print(f"Unique Tabler icons to fetch/render: {len(unique_tabler_names)}")

    # Concurrent SVG fetch + cache
    svg_cache = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
        futs = {pool.submit(fetch_svg, name): name for name in unique_tabler_names}
        for fut in concurrent.futures.as_completed(futs):
            name = futs[fut]
            svg_cache[name] = fut.result()

    # Normalize & render each unique Tabler icon once, validate with Pillow
    rendered_pngs = {}
    stats = {}
    for name in unique_tabler_names:
        norm_svg = normalize_svg(svg_cache[name])
        png_bytes = render_png(norm_svg)
        stats[name] = validate_png_bytes(png_bytes, name)
        rendered_pngs[name] = png_bytes

    # Write Part A PNGs (overwrite generic category PNGs only)
    for fname, meta in part_a.items():
        if fname.startswith(("asset_", "assetv2_", "bank_", "ic_bank_")):
            raise RuntimeError(f"Safety guard tripped on {fname}")
        out_path = os.path.join(ICONS_DIR, fname)
        with open(out_path, "wb") as fh:
            fh.write(rendered_pngs[meta["tabler"]])

    # Write Part B PNGs
    for item in part_b_list:
        out_path = os.path.join(ICONS_DIR, item["filename"])
        with open(out_path, "wb") as fh:
            fh.write(rendered_pngs[item["tabler"]])

    base_count, added_count = update_category_json(part_b_list)
    total_imap = update_icon_map(part_b_list)
    total_cat, verified_imap = validate_json_integrity()

    # Validate all written PNGs on disk
    all_written = list(part_a.keys()) + [x["filename"] for x in part_b_list]
    opaque_vals = []
    for fname in all_written:
        fpath = os.path.join(ICONS_DIR, fname)
        with open(fpath, "rb") as fh:
            st = validate_png_bytes(fh.read(), fname)
            opaque_vals.append(st["opaque_pct"])

    print(
        f"DONE: replaced={len(part_a)}, added={added_count}, "
        f"category.json={total_cat} (base={base_count}), icon_map.json={verified_imap}/{total_imap}"
    )
    print(
        f"PNG validation: {len(all_written)}/{len(all_written)} passed "
        f"(128x128 RGBA, transparent corners, opaque={min(opaque_vals):.2f}%..{max(opaque_vals):.2f}%)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
