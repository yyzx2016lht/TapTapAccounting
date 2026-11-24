#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 Lucide 官方静态资源生成统一风格的线性图标.

24dp 网格 / 1.8dp 描边 / 圆角端点, 兼容 Android VectorDrawable.
颜色策略(保持现有 tint 兼容):
  - ic_set_* / ic_capture: stroke #FFFFFF (外层 badge 提供底色; ic_capture 原 48dp
    绿底白字改为 24dp 白色描边, 更符合通知栏小图标规范)
  - nav 4 件 + ic_screenshot + ic_picture_button: 原为 PNG, 布局中经 tint 着色,
    故用 #000000 可着色基色生成矢量
  - 其余面板图标: 沿用各自现有主色 (见 TINT 表)
"""

import os
import re
import urllib.request
import xml.etree.ElementTree as ET

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                   "..", "app", "src", "main", "res", "drawable")

LUCIDE_BASE = "https://unpkg.com/lucide-static@latest/icons/{}.svg"

HEAD = '''<?xml version="1.0" encoding="utf-8"?>\n<vector xmlns:android="http://schemas.android.com/apk/res/android"\n    android:width="24dp"\n    android:height="24dp"\n    android:viewportWidth="24"\n    android:viewportHeight="24">\n'''
TAIL = "</vector>\n"

WHITE = "#FFFFFF"
BLACK = "#000000"

# name -> (lucide candidates, stroke color or list per-path, note)
ICONS = {
    # Settings (stroke #FFFFFF, 与旧脚本一致)
    "ic_set_category": (["tags"], WHITE, "lucide tags"),
    "ic_set_bill_display": (["receipt-text"], WHITE, "lucide receipt-text"),
    "ic_set_trend": (["trending-up"], WHITE, "lucide trending-up"),
    "ic_set_book": (["book-open"], WHITE, "lucide book-open"),
    "ic_set_widget": (["layout-grid"], WHITE, "lucide layout-grid"),
    "ic_set_asset": (["wallet"], WHITE, "lucide wallet"),
    "ic_set_currency": (["circle-dollar-sign"], WHITE, "lucide circle-dollar-sign"),
    "ic_set_ai": (["sparkles"], WHITE, "lucide sparkles"),
    "ic_set_quick_entry": (["zap"], WHITE, "lucide zap"),
    "ic_set_gesture": (["vibrate"], WHITE, "lucide vibrate"),
    "ic_set_backup": (["archive-restore", "database-backup"], WHITE, "lucide archive-restore"),
    "ic_set_trash": (["trash-2"], WHITE, "lucide trash-2"),
    "ic_set_storage": (["hard-drive"], WHITE, "lucide hard-drive"),
    "ic_set_sync": (["refresh-cw"], WHITE, "lucide refresh-cw"),
    "ic_set_shizuku_mode": (["terminal"], WHITE, "lucide terminal"),
    "ic_set_shizuku_guard": (["shield-check"], WHITE, "lucide shield-check"),
    "ic_set_devlog": (["square-terminal"], WHITE, "lucide square-terminal"),
    "ic_set_bell": (["bell"], WHITE, "lucide bell"),
    "ic_capture": (["radar", "bell-ring"], WHITE, "lucide radar"),
    # Bottom nav (原 PNG, tint 着色; 用黑色基色保持可着色)
    "ic_nav_bills": (["receipt-text"], BLACK, "lucide receipt-text"),
    "ic_nav_stats": (["chart-pie", "pie-chart"], BLACK, "lucide chart-pie"),
    "ic_nav_assets": (["wallet"], BLACK, "lucide wallet"),
    "ic_nav_settings": (["settings"], BLACK, "lucide settings"),
    "ic_plus": (["plus"], BLACK, "lucide plus"),
    # Accounting panel (沿用各自现有主色)
    "ic_clock_outline": (["clock"], BLACK, "lucide clock"),
    "ic_book_outline": (["book-open"], BLACK, "lucide book-open"),
    "ic_fee_coin": (["coins"], "#FF6B7280", "lucide coins"),
    "ic_swap_arrows": (["arrow-left-right"], "#FF000000", "lucide arrow-left-right"),
    "ic_expand_remark": (["maximize-2"], WHITE, "lucide maximize-2"),
    "ic_screenshot": (["scan-line"], BLACK, "lucide scan-line"),
    "ic_picture_button": (["image"], BLACK, "lucide image"),
    "ic_mic": (["mic"], BLACK, "lucide mic"),
    "ic_ai_robot": (["sparkles"], ["@color/text_primary", "@color/ai_accent"],
                    "lucide sparkles, 双色沿用现有 token"),
}


def fmt(n):
    s = ("%.4f" % float(n)).rstrip("0").rstrip(".")
    return "0" if s in ("-0", "") else s


def circle_path(cx, cy, r):
    cx, cy, r = float(cx), float(cy), float(r)
    return ("M%s,%s a%s,%s 0 1,0 %s,0 a%s,%s 0 1,0 -%s,0"
            % (fmt(cx - r), fmt(cy), fmt(r), fmt(r), fmt(2 * r),
               fmt(r), fmt(r), fmt(2 * r)))


def rect_path(x, y, w, h, rx=0, ry=None):
    x, y, w, h = map(float, (x, y, w, h))
    rx = float(rx or 0)
    ry = float(ry) if ry not in (None, "") else rx
    if rx <= 0 or ry <= 0:
        return ("M%s,%s H%s V%s H%s Z"
                % (fmt(x), fmt(y), fmt(x + w), fmt(y + h), fmt(x)))
    rx, ry = min(rx, w / 2.0), min(ry, h / 2.0)
    return ("M%s,%s H%s A%s,%s 0 0 1 %s,%s V%s A%s,%s 0 0 1 %s,%s "
            "H%s A%s,%s 0 0 1 %s,%s V%s A%s,%s 0 0 1 %s,%s Z"
            % (fmt(x + rx), fmt(y), fmt(x + w - rx),
               fmt(rx), fmt(ry), fmt(x + w), fmt(y + ry),
               fmt(y + h - ry),
               fmt(rx), fmt(ry), fmt(x + w - rx), fmt(y + h),
               fmt(x + rx),
               fmt(rx), fmt(ry), fmt(x), fmt(y + h - ry),
               fmt(y + ry),
               fmt(rx), fmt(ry), fmt(x + rx), fmt(y)))


def line_path(x1, y1, x2, y2):
    return "M%s,%s L%s,%s" % (fmt(x1), fmt(y1), fmt(x2), fmt(y2))


def points_path(points, close=False):
    pts = re.split(r"[\s,]+", points.strip())
    pts = [p for p in pts if p != ""]
    xy = [(float(pts[i]), float(pts[i + 1])) for i in range(0, len(pts) - 1, 2)]
    if not xy:
        return ""
    d = "M%s,%s" % (fmt(xy[0][0]), fmt(xy[0][1]))
    for (px, py) in xy[1:]:
        d += " L%s,%s" % (fmt(px), fmt(py))
    return d + (" Z" if close else "")


_NUM_RE = re.compile(r"[\s,]*(?:[-+]?(?:\d*\.\d+|\d+\.?)(?:[eE][-+]?\d+)?)")
_FLAG_RE = re.compile(r"[\s,]*([01])")
_CMD_ARG_COUNTS = {
    "M": 2, "m": 2, "L": 2, "l": 2, "T": 2, "t": 2,
    "H": 1, "h": 1, "V": 1, "v": 1,
    "S": 4, "s": 4, "Q": 4, "q": 4,
    "C": 6, "c": 6,
    "A": 7, "a": 7,
    "Z": 0, "z": 0,
}


def _normalize_num(tok):
    tok = tok.strip(" ,")
    if tok.startswith("."):
        return "0" + tok
    if tok.startswith("-."):
        return "-0." + tok[2:]
    if tok.startswith("+."):
        return "0." + tok[2:]
    return tok


def normalize_svg_path(d):
    """Expand compact SVG arc flags (e.g. '0022', '01.471') and space-separate tokens for Android PathParser."""
    s = d.strip()
    pos = 0
    n = len(s)
    out = []
    while pos < n:
        while pos < n and s[pos] in " \t\r\n,":
            pos += 1
        if pos >= n:
            break
        cmd = s[pos]
        if cmd not in _CMD_ARG_COUNTS:
            raise ValueError("Unexpected SVG path command %r in %r" % (cmd, d))
        pos += 1
        out.append(cmd)
        argc = _CMD_ARG_COUNTS[cmd]
        if argc == 0:
            continue
        first_tuple = True
        while True:
            while pos < n and s[pos] in " \t\r\n,":
                pos += 1
            if pos >= n or s[pos].isalpha():
                if first_tuple:
                    raise ValueError("Missing arguments for %r in %r" % (cmd, d))
                break
            first_tuple = False
            if cmd in ("A", "a"):
                for _ in range(3):
                    m = _NUM_RE.match(s, pos)
                    if not m:
                        raise ValueError("Invalid arc radius/rotation in %r" % d)
                    out.append(_normalize_num(m.group(0)))
                    pos = m.end()
                for _ in range(2):
                    m = _FLAG_RE.match(s, pos)
                    if not m:
                        raise ValueError("Invalid arc flag in %r" % d)
                    out.append(m.group(1))
                    pos = m.end()
                for _ in range(2):
                    m = _NUM_RE.match(s, pos)
                    if not m:
                        raise ValueError("Invalid arc endpoint in %r" % d)
                    out.append(_normalize_num(m.group(0)))
                    pos = m.end()
            else:
                for _ in range(argc):
                    m = _NUM_RE.match(s, pos)
                    if not m:
                        raise ValueError("Invalid arg for %r in %r" % (cmd, d))
                    out.append(_normalize_num(m.group(0)))
                    pos = m.end()
    return " ".join(out)


def local(tag):
    return tag.rsplit("}", 1)[-1]


def svg_shapes_to_pathdata(svg_text):
    root = ET.fromstring(svg_text)
    out = []
    for el in root.iter():
        t = local(el.tag)
        if t == "path":
            d = (el.get("d") or "").strip()
            if d:
                out.append(normalize_svg_path(d))
        elif t == "circle":
            out.append(normalize_svg_path(circle_path(el.get("cx", "0"), el.get("cy", "0"),
                                   el.get("r", "0"))))
        elif t == "rect":
            out.append(normalize_svg_path(rect_path(el.get("x", "0"), el.get("y", "0"),
                                 el.get("width", "0"), el.get("height", "0"),
                                 el.get("rx", "0"), el.get("ry"))))
        elif t == "line":
            out.append(normalize_svg_path(line_path(el.get("x1", "0"), el.get("y1", "0"),
                                 el.get("x2", "0"), el.get("y2", "0"))))
        elif t == "polyline":
            d = points_path(el.get("points", ""), close=False)
            if d:
                out.append(normalize_svg_path(d))
        elif t == "polygon":
            d = points_path(el.get("points", ""), close=True)
            if d:
                out.append(normalize_svg_path(d))
    return out


def fetch_lucide(candidates):
    last_err = None
    for name in candidates:
        url = LUCIDE_BASE.format(name)
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
            with urllib.request.urlopen(req, timeout=30) as r:
                return name, r.read().decode("utf-8")
        except Exception as e:  # noqa: BLE001 - 尝试下一个候选名
            last_err = e
    raise RuntimeError("lucide fetch failed %s: %s" % (candidates, last_err))


def stroke_path(d, color):
    return ('    <path\n        android:fillColor="#00000000"\n'
            '        android:strokeColor="%s"\n'
            '        android:strokeWidth="1.8"\n'
            '        android:strokeLineCap="round"\n'
            '        android:strokeLineJoin="round"\n'
            '        android:pathData="%s" />\n' % (color, d))


def write_icon(name, pathdata_list, colors):
    if isinstance(colors, str):
        colors = [colors] * len(pathdata_list)
    body = HEAD
    for i, d in enumerate(pathdata_list):
        body += stroke_path(d, colors[i % len(colors)])
    body += TAIL
    p = os.path.join(OUT, name + ".xml")
    with open(p, "w", encoding="utf-8", newline="\n") as f:
        f.write(body)


def validate_icon(name):
    p = os.path.join(OUT, name + ".xml")
    root = ET.parse(p).getroot()
    assert root.tag.endswith("vector"), "root is not vector"
    assert root.get("{http://schemas.android.com/apk/res/android}viewportWidth") == "24"
    assert root.get("{http://schemas.android.com/apk/res/android}viewportHeight") == "24"
    paths = [e for e in root.iter() if local(e.tag) == "path"]
    assert paths, "no path elements"
    android = "{http://schemas.android.com/apk/res/android}"
    for e in paths:
        d = e.get(android + "pathData")
        assert d, "empty pathData"
        for _, args_str in re.findall(r"([aA])([^a-zA-Z]*)", d):
            toks = re.findall(r"[-+]?(?:\d*\.\d+|\d+\.?)(?:[eE][-+]?\d+)?", args_str)
            assert toks and len(toks) % 7 == 0, "bad arc arg count in %s: %r" % (name, args_str)
            for k in range(0, len(toks), 7):
                assert toks[k + 3] in ("0", "1") and toks[k + 4] in ("0", "1"), (
                    "compact/invalid arc flags in %s: %r" % (name, args_str)
                )
    return len(paths)


def normalize_existing_icons():
    """Offline fallback: normalize pathData in already-generated XML files."""
    android = "{http://schemas.android.com/apk/res/android}"
    for name in ICONS:
        p = os.path.join(OUT, name + ".xml")
        if not os.path.exists(p):
            continue
        with open(p, "r", encoding="utf-8") as f:
            text = f.read()
        def _repl(m):
            return 'android:pathData="%s"' % normalize_svg_path(m.group(1))
        updated = re.sub(r'android:pathData="([^"]+)"', _repl, text)
        if updated != text:
            with open(p, "w", encoding="utf-8", newline="\n") as f:
                f.write(updated)
            print("normalized existing %s.xml" % name)
        validate_icon(name)


def main():
    rows = []
    for name, (candidates, colors, note) in ICONS.items():
        lucide_name, svg = fetch_lucide(candidates)
        shapes = svg_shapes_to_pathdata(svg)
        assert shapes, "no shapes parsed for %s" % name
        write_icon(name, shapes, colors)
        n_paths = validate_icon(name)
        color_str = colors if isinstance(colors, str) else "|".join(colors)
        rows.append((name, lucide_name, len(shapes), n_paths, color_str, "OK", note))
        print("wrote %s from lucide:%s (%d shapes)" % (name, lucide_name, len(shapes)))
    print("\n%-20s %-18s %-7s %-7s %-40s %-4s %s"
          % ("icon", "lucide", "shapes", "paths", "strokeColor", "xml", "note"))
    for r in rows:
        print("%-20s %-18s %-7d %-7d %-40s %-4s %s" % r)
    print("\nvalidated %d/%d XML files with ElementTree: ALL OK" % (len(rows), len(ICONS)))


if __name__ == "__main__":
    main()
