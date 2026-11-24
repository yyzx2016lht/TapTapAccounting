#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Batch-2 Secondary/Tertiary Icons -> Unified 1.8dp Lucide Outline VectorDrawables (+ ic_transfer.png).

Follows the exact same pipeline and PathParser normalization as tools/gen-settings-icons.py:
  - 24dp x 24dp default (preserving original width/height for small-size specialized icons),
    viewportWidth="24", viewportHeight="24", strokeWidth="1.8",
    strokeLineCap="round", strokeLineJoin="round", fillColor="#00000000"
    (except tiny dot primitives in grip-vertical / ellipsis-vertical which also set fillColor
     to avoid subpixel pinholes).
  - ic_transfer.png stays a 128x128 transparent RGBA PNG (stroke #18181B, stroke-width 1.9)
    because CategoryIconHelper / BillDetailActivity pass android.resource:// URI to Glide.
  - All SVG pathData goes through normalize_svg_path() so Android PathParser &
    VectorDrawableValidationTest pass 100%.
"""

import concurrent.futures
import io
import os
import re
import urllib.request
import xml.etree.ElementTree as ET

import cairosvg
from PIL import Image

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES_DIR = os.path.join(ROOT, "app", "src", "main", "res")
DRAWABLE_DIR = os.path.join(RES_DIR, "drawable")
DRAWABLE_ANYDPI_DIR = os.path.join(RES_DIR, "drawable-anydpi")

TEMP_ROOT = os.environ.get("TEMP") or os.environ.get("TMP") or "/tmp"
CACHE_DIR = os.path.join(TEMP_ROOT, "tapaccounting-icon-svg-cache", "lucide")
BACKUP_DRAWABLE_DIR = os.path.join(
    TEMP_ROOT, "deleted-2026-11-24-secondary-icons", "app", "src", "main", "res", "drawable"
)

LUCIDE_BASE = "https://unpkg.com/lucide-static@latest/icons/{}.svg"

TEXT_PRIMARY = "@color/text_primary"
TEXT_SECONDARY = "@color/text_secondary"
TEXT_TERTIARY = "@color/text_tertiary"
BRAND_PRIMARY = "@color/brand_primary"
INCOME_COLOR = "@color/income_color"
EXPENSE_COLOR = "@color/expense_color"
WHITE = "#FFFFFF"

# Safety guards: never touch illustration icons or already-migrated 33 core icons
FORBIDDEN_ICONS = {
    "ic_ai_default_avatar", "ic_asset_empty", "ic_empty_bills", "ic_stats_empty",
    "ic_user_avatar_default", "ic_broken_image",
    "ic_nav_bills", "ic_nav_stats", "ic_nav_assets", "ic_nav_settings", "ic_plus",
    "ic_ai_robot", "ic_capture", "ic_mic", "ic_picture_button", "ic_screenshot",
    "ic_book_outline", "ic_calendar_outline", "ic_clock_outline", "ic_swap_arrows",
    "ic_expand_remark", "ic_fee_coin", "ic_eye_open", "ic_eye_off",
}

# Spec entry: name -> dict(candidates, color, size=24, subdir="drawable", fill_dots=False)
# All strokeWidths are 1.8dp, viewport 24x24.
VECTOR_ICONS = {
    # 1. New drag handle
    "ic_drag_handle": {
        "candidates": ["grip-vertical"],
        "color": TEXT_TERTIARY,
        "fill_dots": True,
    },
    # 2. Old PNGs converted to VectorDrawable (ic_transfer handled separately as PNG)
    "ic_switch_book": {"candidates": ["book-open"], "color": TEXT_PRIMARY},
    "ic_shaixuan": {"candidates": ["sliders-horizontal"], "color": TEXT_PRIMARY},
    "ic_arrow_down_line": {"candidates": ["arrow-down"], "color": TEXT_PRIMARY},
    # 3. Old vp1024 iconfont XMLs
    "ic_home_calendar": {
        "candidates": ["calendar"],
        "color": TEXT_PRIMARY,
        "subdir": "drawable-anydpi",
    },
    "ic_home_switch_book": {
        "candidates": ["arrow-left-right"],
        "color": TEXT_PRIMARY,
        "subdir": "drawable-anydpi",
    },
    "ic_action_delete": {"candidates": ["trash-2"], "color": TEXT_PRIMARY},
    "ic_action_share": {"candidates": ["share-2"], "color": TEXT_PRIMARY},
    "ic_ai_net_robot": {"candidates": ["bot"], "color": TEXT_PRIMARY},
    # 4. Solid Material / old icons (~27)
    "ic_settings": {"candidates": ["settings"], "color": TEXT_PRIMARY},
    "ic_search_outline": {"candidates": ["search"], "color": TEXT_TERTIARY},
    "ic_refresh_outline": {"candidates": ["refresh-cw"], "color": TEXT_PRIMARY},
    "ic_tune_outline": {"candidates": ["sliders-horizontal"], "color": TEXT_PRIMARY},
    "ic_refresh": {"candidates": ["rotate-cw", "refresh-cw"], "color": TEXT_PRIMARY},
    "ic_history": {"candidates": ["history"], "color": TEXT_PRIMARY},
    "ic_edit": {"candidates": ["pencil"], "color": WHITE},
    "ic_delete": {"candidates": ["trash-2"], "color": WHITE},
    "ic_copy": {"candidates": ["copy"], "color": WHITE},
    "ic_copy_code": {"candidates": ["copy"], "color": TEXT_SECONDARY, "size": 16},
    "ic_close": {"candidates": ["x"], "color": TEXT_SECONDARY, "size": 20},
    "ic_close_small": {"candidates": ["x"], "color": TEXT_SECONDARY, "size": 18},
    "ic_more_vert": {
        "candidates": ["ellipsis-vertical", "more-vertical"],
        "color": TEXT_PRIMARY,
        "fill_dots": True,
    },
    "ic_check_circle": {"candidates": ["circle-check", "check-circle-2"], "color": WHITE},
    "ic_error": {"candidates": ["circle-alert", "alert-circle"], "color": EXPENSE_COLOR},
    "ic_image": {"candidates": ["image"], "color": TEXT_PRIMARY},
    "ic_select_all": {"candidates": ["list-checks", "check-check"], "color": WHITE},
    "ic_volume": {"candidates": ["volume-2"], "color": WHITE},
    "ic_arrow_right": {"candidates": ["arrow-right"], "color": WHITE},
    "ic_chevrons_left": {"candidates": ["chevrons-left"], "color": TEXT_PRIMARY},
    "ic_chevrons_right": {"candidates": ["chevrons-right"], "color": TEXT_PRIMARY},
    "ic_trend_up": {"candidates": ["trending-up"], "color": TEXT_PRIMARY},
    "ic_trend_down": {"candidates": ["trending-down"], "color": TEXT_PRIMARY},
    "ic_insight_calendar": {"candidates": ["calendar"], "color": TEXT_PRIMARY},
    "ic_insight_flat": {"candidates": ["move-right", "arrow-right"], "color": TEXT_PRIMARY},
    "ic_insight_pie": {"candidates": ["chart-pie", "pie-chart"], "color": TEXT_PRIMARY},
    "ic_insight_receipt": {"candidates": ["receipt-text"], "color": TEXT_PRIMARY},
    # 5. AI chat icons (9)
    "ic_chat_add": {"candidates": ["plus"], "color": TEXT_PRIMARY},
    "ic_chat_camera": {"candidates": ["camera"], "color": TEXT_PRIMARY},
    "ic_chat_edit": {"candidates": ["square-pen", "pencil"], "color": TEXT_PRIMARY},
    "ic_chat_file": {"candidates": ["file-text"], "color": TEXT_PRIMARY},
    "ic_chat_image": {"candidates": ["image"], "color": TEXT_PRIMARY},
    "ic_chat_mic": {"candidates": ["mic"], "color": TEXT_PRIMARY},
    "ic_chat_send": {"candidates": ["send"], "color": WHITE},
    "ic_voice_play_telegram": {"candidates": ["play"], "color": TEXT_PRIMARY},
    "ic_voice_pause_telegram": {"candidates": ["pause"], "color": TEXT_PRIMARY},
    # 6. Profile icons (7)
    "ic_profile_category_tree": {"candidates": ["git-fork", "network"], "color": WHITE},
    "ic_profile_keep_alive": {"candidates": ["shield-plus", "shield-alert", "shield"], "color": WHITE},
    "ic_profile_shizuku_guard": {"candidates": ["shield-check"], "color": WHITE},
    "ic_profile_tap": {"candidates": ["mouse-pointer-click", "hand"], "color": WHITE},
    "ic_profile_book_entry": {"candidates": ["book-open"], "color": WHITE},
    "ic_profile_category": {"candidates": ["layout-grid"], "color": TEXT_PRIMARY},
    "ic_profile_logs": {"candidates": ["file-text"], "color": WHITE},
    # 7. 1.9dp #1F2937 action family (14)
    "ic_asset_action_edit": {"candidates": ["pencil"], "color": TEXT_PRIMARY},
    "ic_asset_action_search": {"candidates": ["search"], "color": TEXT_PRIMARY},
    "ic_asset_action_stats": {"candidates": ["chart-pie", "pie-chart"], "color": TEXT_PRIMARY},
    "ic_backup_action": {"candidates": ["cloud", "archive"], "color": TEXT_PRIMARY},
    "ic_backup_folder_action": {"candidates": ["folder"], "color": TEXT_PRIMARY},
    "ic_cloud_download_action": {"candidates": ["cloud-download"], "color": TEXT_PRIMARY},
    "ic_cloud_save_action": {"candidates": ["save"], "color": TEXT_PRIMARY},
    "ic_cloud_test_action": {"candidates": ["cloud-check", "wifi", "activity"], "color": TEXT_PRIMARY},
    "ic_cloud_upload_action": {"candidates": ["cloud-upload"], "color": TEXT_PRIMARY},
    "ic_csv_export_action": {"candidates": ["file-up", "file-output"], "color": TEXT_PRIMARY},
    "ic_csv_import_action": {"candidates": ["file-down", "file-input"], "color": TEXT_PRIMARY},
    "ic_policy_action": {"candidates": ["file-check-2", "file-check", "file-text"], "color": TEXT_PRIMARY},
    "ic_sort_order": {"candidates": ["arrow-up-down"], "color": TEXT_PRIMARY},
    "ic_refund_arrow": {"candidates": ["undo-2", "corner-up-left"], "color": INCOME_COLOR},
    # 8. Chevrons / checks / chart strokes unified to 1.8dp (16)
    "ic_chevron_down": {"candidates": ["chevron-down"], "color": TEXT_PRIMARY},
    "ic_chevron_down_small": {"candidates": ["chevron-down"], "color": TEXT_SECONDARY, "size": 14},
    "ic_chevron_down_home": {"candidates": ["chevron-down"], "color": TEXT_SECONDARY, "size": 16},
    "ic_chevron_left": {"candidates": ["chevron-left"], "color": TEXT_PRIMARY},
    "ic_chevron_right": {"candidates": ["chevron-right"], "color": TEXT_PRIMARY},
    "ic_chevron_up": {"candidates": ["chevron-up"], "color": TEXT_PRIMARY},
    "ic_chevron_small": {"candidates": ["chevron-down"], "color": TEXT_SECONDARY, "size": 12},
    "ic_stats_chevron_down": {"candidates": ["chevron-down"], "color": TEXT_TERTIARY, "size": 14},
    "ic_check": {"candidates": ["check"], "color": TEXT_PRIMARY},
    "ic_book_selected_check": {"candidates": ["square-check"], "color": BRAND_PRIMARY, "size": 18},
    "ic_book_unselected_box": {"candidates": ["square"], "color": TEXT_TERTIARY, "size": 18},
    "ic_fullscreen": {"candidates": ["maximize"], "color": TEXT_PRIMARY},
    "ic_chart_bar_small": {"candidates": ["chart-column", "bar-chart-2"], "color": TEXT_PRIMARY},
    "ic_overview_chart": {"candidates": ["chart-no-axes-column", "chart-column"], "color": TEXT_PRIMARY},
    "ic_add_plus": {"candidates": ["plus"], "color": WHITE},
    "ic_chip_npu": {"candidates": ["cpu"], "color": TEXT_PRIMARY},
}

OBSOLETE_PNGS = ["ic_switch_book.png", "ic_shaixuan.png", "ic_arrow_down_line.png"]


def fmt(n):
    s = ("%.4f" % float(n)).rstrip("0").rstrip(".")
    return "0" if s in ("-0", "") else s


def circle_path(cx, cy, r):
    cx, cy, r = float(cx), float(cy), float(r)
    return (
        "M%s,%s a%s,%s 0 1,0 %s,0 a%s,%s 0 1,0 -%s,0"
        % (fmt(cx - r), fmt(cy), fmt(r), fmt(r), fmt(2 * r), fmt(r), fmt(r), fmt(2 * r))
    )


def rect_path(x, y, w, h, rx=0, ry=None):
    x, y, w, h = map(float, (x, y, w, h))
    rx = float(rx or 0)
    ry = float(ry) if ry not in (None, "") else rx
    if rx <= 0 or ry <= 0:
        return "M%s,%s H%s V%s H%s Z" % (fmt(x), fmt(y), fmt(x + w), fmt(y + h), fmt(x))
    rx, ry = min(rx, w / 2.0), min(ry, h / 2.0)
    return (
        "M%s,%s H%s A%s,%s 0 0 1 %s,%s V%s A%s,%s 0 0 1 %s,%s "
        "H%s A%s,%s 0 0 1 %s,%s V%s A%s,%s 0 0 1 %s,%s Z"
        % (
            fmt(x + rx), fmt(y), fmt(x + w - rx),
            fmt(rx), fmt(ry), fmt(x + w), fmt(y + ry),
            fmt(y + h - ry),
            fmt(rx), fmt(ry), fmt(x + w - rx), fmt(y + h),
            fmt(x + rx),
            fmt(rx), fmt(ry), fmt(x), fmt(y + h - ry),
            fmt(y + ry),
            fmt(rx), fmt(ry), fmt(x + rx), fmt(y),
        )
    )


def line_path(x1, y1, x2, y2):
    return "M%s,%s L%s,%s" % (fmt(x1), fmt(y1), fmt(x2), fmt(y2))


def points_path(points, close=False):
    pts = [p for p in re.split(r"[\s,]+", points.strip()) if p != ""]
    xy = [(float(pts[i]), float(pts[i + 1])) for i in range(0, len(pts) - 1, 2)]
    if not xy:
        return ""
    d = "M%s,%s" % (fmt(xy[0][0]), fmt(xy[0][1]))
    for px, py in xy[1:]:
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
                out.append((normalize_svg_path(d), False))
        elif t == "circle":
            r = float(el.get("r", "0"))
            out.append((normalize_svg_path(circle_path(el.get("cx", "0"), el.get("cy", "0"), r)), r <= 1.05))
        elif t == "rect":
            out.append((normalize_svg_path(rect_path(
                el.get("x", "0"), el.get("y", "0"),
                el.get("width", "0"), el.get("height", "0"),
                el.get("rx", "0"), el.get("ry"),
            )), False))
        elif t == "line":
            out.append((normalize_svg_path(line_path(
                el.get("x1", "0"), el.get("y1", "0"),
                el.get("x2", "0"), el.get("y2", "0"),
            )), False))
        elif t == "polyline":
            d = points_path(el.get("points", ""), close=False)
            if d:
                out.append((normalize_svg_path(d), False))
        elif t == "polygon":
            d = points_path(el.get("points", ""), close=True)
            if d:
                out.append((normalize_svg_path(d), False))
    return out


def fetch_lucide_one(candidates):
    os.makedirs(CACHE_DIR, exist_ok=True)
    last_err = None
    for name in candidates:
        cache_path = os.path.join(CACHE_DIR, f"{name}.svg")
        if os.path.exists(cache_path):
            with open(cache_path, "r", encoding="utf-8") as f:
                return name, f.read()
        url = LUCIDE_BASE.format(name)
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
            with urllib.request.urlopen(req, timeout=20) as r:
                svg = r.read().decode("utf-8")
            with open(cache_path, "w", encoding="utf-8") as f:
                f.write(svg)
            return name, svg
        except Exception as e:  # noqa: BLE001
            last_err = e
    raise RuntimeError("lucide fetch failed %s: %s" % (candidates, last_err))


def write_vector_xml(name, shapes, spec):
    size = spec.get("size", 24)
    color = spec["color"]
    subdir = spec.get("subdir", "drawable")
    fill_dots = spec.get("fill_dots", False)

    out_dir = DRAWABLE_ANYDPI_DIR if subdir == "drawable-anydpi" else DRAWABLE_DIR
    os.makedirs(out_dir, exist_ok=True)

    lines = [
        '<?xml version="1.0" encoding="utf-8"?>\n',
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n',
        f'    android:width="{size}dp"\n',
        f'    android:height="{size}dp"\n',
        '    android:viewportWidth="24"\n',
        '    android:viewportHeight="24">\n',
    ]
    for d, is_tiny_circle in shapes:
        fill = color if (fill_dots and is_tiny_circle) else "#00000000"
        lines.append(
            f'    <path\n'
            f'        android:fillColor="{fill}"\n'
            f'        android:strokeColor="{color}"\n'
            f'        android:strokeWidth="1.8"\n'
            f'        android:strokeLineCap="round"\n'
            f'        android:strokeLineJoin="round"\n'
            f'        android:pathData="{d}" />\n'
        )
    lines.append("</vector>\n")
    out_path = os.path.join(out_dir, f"{name}.xml")
    with open(out_path, "w", encoding="utf-8", newline="\n") as f:
        f.writelines(lines)
    return out_path


def render_ic_transfer_png(svg_text):
    # Ensure backup exists first
    backup_path = os.path.join(BACKUP_DRAWABLE_DIR, "ic_transfer.png")
    if not os.path.exists(backup_path):
        raise RuntimeError(f"Missing backup for ic_transfer.png at {backup_path}")

    root = ET.fromstring(svg_text)
    root.set("width", "128")
    root.set("height", "128")
    root.set("viewBox", "0 0 24 24")
    root.set("fill", "none")
    root.set("stroke", "#18181B")
    root.set("stroke-width", "1.9")
    root.set("stroke-linecap", "round")
    root.set("stroke-linejoin", "round")
    for el in root.iter():
        if el is root:
            continue
        if el.get("fill") not in (None, "none"):
            el.set("fill", "#18181B")
        if el.get("stroke") not in (None, "none"):
            el.set("stroke", "#18181B")

    svg_bytes = ET.tostring(root, encoding="utf-8")
    png_bytes = cairosvg.svg2png(bytestring=svg_bytes, output_width=128, output_height=128)
    im = Image.open(io.BytesIO(png_bytes)).convert("RGBA")
    assert im.size == (128, 128), f"Unexpected size {im.size}"
    assert im.mode == "RGBA"
    for corner in [(0, 0), (127, 0), (0, 127), (127, 127)]:
        assert im.getpixel(corner)[3] == 0, f"Corner {corner} not transparent"
    alphas = [px[3] for px in im.getdata()]
    fg_ratio = sum(1 for a in alphas if a > 128) / len(alphas)
    assert 0.025 <= fg_ratio <= 0.45, f"Unexpected fg_ratio={fg_ratio:.4f}"

    out_path = os.path.join(DRAWABLE_DIR, "ic_transfer.png")
    im.save(out_path, format="PNG")
    return out_path, fg_ratio


def remove_obsolete_pngs():
    for png_name in OBSOLETE_PNGS:
        src = os.path.join(DRAWABLE_DIR, png_name)
        bak = os.path.join(BACKUP_DRAWABLE_DIR, png_name)
        if os.path.exists(src):
            if not os.path.exists(bak):
                raise RuntimeError(f"Refusing to delete {src} without backup at {bak}")
            os.remove(src)
            print(f"removed obsolete PNG (backup verified): {png_name}")


def validate_xml_file(path, expected_name):
    root = ET.parse(path).getroot()
    assert local(root.tag) == "vector", f"{expected_name}: root is not vector"
    android = "{http://schemas.android.com/apk/res/android}"
    assert root.get(android + "viewportWidth") == "24", f"{expected_name}: viewportWidth != 24"
    assert root.get(android + "viewportHeight") == "24", f"{expected_name}: viewportHeight != 24"
    paths = [e for e in root.iter() if local(e.tag) == "path"]
    assert paths, f"{expected_name}: no <path> elements"
    valid_color = re.compile(r"^#([0-9a-fA-F]{3}|[0-9a-fA-F]{4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
    for idx, e in enumerate(paths):
        d = e.get(android + "pathData")
        assert d, f"{expected_name} path[{idx}]: empty pathData"
        assert e.get(android + "strokeWidth") == "1.8", f"{expected_name} path[{idx}]: strokeWidth != 1.8"
        for attr in ("fillColor", "strokeColor"):
            val = e.get(android + attr) or ""
            assert valid_color.match(val) or val.startswith("@color/") or val.startswith("@android:color/"), (
                f"{expected_name} path[{idx}]: invalid {attr}={val!r}"
            )
        for _, args_str in re.findall(r"([aA])([^a-zA-Z]*)", d):
            toks = re.findall(r"[-+]?(?:\d*\.\d+|\d+\.?)(?:[eE][-+]?\d+)?", args_str)
            assert toks and len(toks) % 7 == 0, f"{expected_name}: bad arc arg count {args_str!r}"
            for k in range(0, len(toks), 7):
                assert toks[k + 3] in ("0", "1") and toks[k + 4] in ("0", "1"), (
                    f"{expected_name}: compact/invalid arc flags in {args_str!r}"
                )


def check_no_resource_name_collisions():
    seen = {}
    for d in sorted(os.listdir(RES_DIR)):
        if not d.startswith("drawable"):
            continue
        dp = os.path.join(RES_DIR, d)
        if not os.path.isdir(dp):
            continue
        for fn in sorted(os.listdir(dp)):
            if not fn.endswith((".xml", ".png", ".webp", ".jpg")):
                continue
            stem = os.path.splitext(fn)[0]
            ext = os.path.splitext(fn)[1]
            seen.setdefault((d, stem), []).append(ext)
    conflicts = {k: v for k, v in seen.items() if len(v) > 1}
    assert not conflicts, f"Duplicate drawable resource names in same dir: {conflicts}"


def main():
    overlap = set(VECTOR_ICONS.keys()) & FORBIDDEN_ICONS
    assert not overlap, f"Forbidden icons in VECTOR_ICONS: {overlap}"

    # Pre-fetch all unique Lucide SVGs concurrently
    unique_candidate_tuples = {tuple(v["candidates"]) for v in VECTOR_ICONS.values()}
    unique_candidate_tuples.add(("arrow-left-right",))
    resolved = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as ex:
        fut_map = {ex.submit(fetch_lucide_one, list(cands)): cands for cands in unique_candidate_tuples}
        for fut in concurrent.futures.as_completed(fut_map):
            cands = fut_map[fut]
            resolved[cands] = fut.result()

    # Remove obsolete PNGs before writing replacement XMLs
    remove_obsolete_pngs()

    # Write all vector XMLs
    written = []
    for name, spec in VECTOR_ICONS.items():
        lucide_name, svg_text = resolved[tuple(spec["candidates"])]
        shapes = svg_shapes_to_pathdata(svg_text)
        assert shapes, f"No shapes parsed for {name} ({lucide_name})"
        out_path = write_vector_xml(name, shapes, spec)
        validate_xml_file(out_path, name)
        written.append((name, lucide_name, spec.get("size", 24), spec["color"], spec.get("subdir", "drawable")))

    # Render ic_transfer.png
    t_name, t_svg = resolved[("arrow-left-right",)]
    t_path, fg_ratio = render_ic_transfer_png(t_svg)

    # Check resource collisions
    check_no_resource_name_collisions()

    print(f"Generated & validated {len(written)} VectorDrawable XMLs:")
    for name, lucide_name, size, color, subdir in written:
        print(f"  {subdir}/{name}.xml <- lucide:{lucide_name} ({size}dp, {color})")
    print(f"Generated & validated PNG: drawable/ic_transfer.png <- lucide:{t_name} (128x128, fg={fg_ratio:.2%})")


if __name__ == "__main__":
    main()
