#!/usr/bin/env python3
"""生成 Ar 眼镜手机版 / 平板版设计稿（SVG，不依赖 Figma）。

一条命令出全部产物：
  design-svg/M01–M13*.svg        手机版 13 屏
  design-svg/P01–P12*.svg        平板版 12 屏
  design-svg/index.html          四段分组的浏览页
  design-svg/Ar眼镜-设计稿-总览.svg   25 屏合一，供一次性拖入 Figma

用法：python3 design-svg/build_svg.py [--no-board]
规格来源：G520-MVP-开发与对接文档.md 第 5 章
照片取仓库 photo/ 目录，base64 内嵌，SVG 自包含。
"""
import base64
import io
import math
import re
import sys
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "design-svg"
OUT.mkdir(exist_ok=True)

# ---------- Material 3 令牌（与 Figma 文件中绑定的变量一致）----------
SURFACE = "#FEF7FF"
ON_SURFACE = "#1D1B20"
ON_SURFACE_VARIANT = "#49454F"
OUTLINE_VARIANT = "#CAC4D0"
SURFACE_LOW = "#F7F2FA"
SURFACE_CONTAINER = "#F3EDF7"
SURFACE_HIGH = "#ECE6F0"
SURFACE_HIGHEST = "#E6E0E9"
PRIMARY = "#6750A4"
PRIMARY_CONTAINER = "#EADDFF"
ON_PRIMARY_CONTAINER = "#21005D"
ERROR_CONTAINER = "#F9DEDC"
ON_ERROR_CONTAINER = "#410E0B"
INVERSE_SURFACE = "#322F35"
INVERSE_ON_SURFACE = "#F5EFF7"
TEAL = "#1F7A6B"
GREEN = "#1E7A3C"
GREEN_BG = "#E3F3E6"
INK = "#49454F"
MUTE = "#8A858C"

FONT = "'Noto Sans SC','PingFang SC','Helvetica Neue',Arial,sans-serif"


# ---------- 照片素材 ----------
def build_photos():
    """每张原图取居中 / 左上 / 右下三个方图，共 15 张，base64 内嵌。"""
    out = []
    for p in sorted((ROOT / "photo").glob("*.jpeg")):
        im = Image.open(p).convert("RGB")
        w, h = im.size
        s = min(w, h)
        for ox, oy in [((w - s) // 2, (h - s) // 2), (0, 0), (w - s, h - s)]:
            crop = im.crop((ox, oy, ox + s, oy + s)).resize((224, 224), Image.LANCZOS)
            buf = io.BytesIO()
            crop.save(buf, "JPEG", quality=72, optimize=True)
            out.append(base64.b64encode(buf.getvalue()).decode())
    return out


PHOTOS = build_photos()


# ---------- 基础绘制 ----------
def esc(s):
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def tw(s, size):
    """粗略文字宽度，用于右对齐与胶囊换行判断。"""
    w = 0.0
    for ch in s:
        if ord(ch) > 0x2E80:
            w += size
        elif ch == " ":
            w += size * 0.28
        elif ch.isdigit():
            w += size * 0.56
        elif ch.isupper():
            w += size * 0.66
        else:
            w += size * 0.52
    return w


WEIGHT = {"Regular": "400", "Medium": "500", "Bold": "700"}


def T(x, y, s, size=13, weight="Regular", fill=ON_SURFACE, anchor="start"):
    """y 为基线。"""
    return (
        f'<text x="{x:.1f}" y="{y:.1f}" font-family="{FONT}" font-size="{size}" '
        f'font-weight="{WEIGHT[weight]}" fill="{fill}" text-anchor="{anchor}">{esc(s)}</text>'
    )


def TV(x, cy, s, size=13, weight="Regular", fill=ON_SURFACE, anchor="start"):
    """按垂直中心放置。"""
    return T(x, cy + size * 0.36, s, size, weight, fill, anchor)


def R(x, y, w, h, fill, r=0, stroke=None, sw=1, opacity=None):
    st = f' stroke="{stroke}" stroke-width="{sw}"' if stroke else ""
    op = f' opacity="{opacity}"' if opacity is not None else ""
    return (
        f'<rect x="{x:.1f}" y="{y:.1f}" width="{w:.1f}" height="{h:.1f}" rx="{r}" '
        f'fill="{fill}"{st}{op}/>'
    )


def ICON(d, x, y, size=24, color=INK, sw=2, fill="none", vb=24):
    k = size / vb
    return (
        f'<g transform="translate({x:.1f},{y:.1f}) scale({k:.4f})">'
        f'<path d="{d}" fill="{fill}" stroke="{color}" stroke-width="{sw}" '
        f'stroke-linecap="round" stroke-linejoin="round"/></g>'
    )


P = {
    "back": "M15 19l-7-7 7-7",
    "chevron": "m9 6 6 6-6 6",
    "refresh": "M20.5 12a8.5 8.5 0 1 1-2.49-6.01 M21 3.5v6h-6",
    "wave": "M2 12h3l2-6 3 12 3-9 2 5h2l2-3h3",
    "heart": "M12 20s-7-4.4-7-9a3.8 3.8 0 0 1 7-2.1A3.8 3.8 0 0 1 19 11c0 4.6-7 9-7 9z",
    "bt": "M8 8l8 8-4 3.5V4.5L16 8l-8 8",
    "image": "M6 4h12a3 3 0 0 1 3 3v10a3 3 0 0 1-3 3H6a3 3 0 0 1-3-3V7a3 3 0 0 1 3-3z",
    "check": "M5 12.5l4.5 4.5L19 7",
    "sparkle": "M12 4l1.7 4.6L18.3 10l-4.6 1.7L12 16.3l-1.7-4.6L5.7 10l4.6-1.4z",
    "calendar": "M6 5h12a2 2 0 0 1 2 2v11a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2z M4 10h16 M8 3v4 M16 3v4",
    "album": "M4 7a2 2 0 0 1 2-2h3l1.5 2H20a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2z",
}


def photo(x, y, w, h, idx, r=12):
    """内嵌照片，圆角裁切。"""
    cid = f"c{abs(hash((x, y, w, h, idx))) % 100000}"
    return (
        f'<defs><clipPath id="{cid}"><rect x="{x:.1f}" y="{y:.1f}" '
        f'width="{w:.1f}" height="{h:.1f}" rx="{r}"/></clipPath></defs>'
        f'<image x="{x:.1f}" y="{y:.1f}" width="{w:.1f}" height="{h:.1f}" '
        f'clip-path="url(#{cid})" preserveAspectRatio="xMidYMid slice" '
        f'href="data:image/jpeg;base64,{PHOTOS[idx % len(PHOTOS)]}"/>'
    )


def status_pill(x, cy, label, state):
    """状态胶囊：state in offline / scanning / online"""
    palette = {
        "offline": (SURFACE_HIGHEST, MUTE, ON_SURFACE_VARIANT),
        "scanning": (PRIMARY_CONTAINER, INK, ON_PRIMARY_CONTAINER),
        "online": (GREEN_BG, GREEN, "#14532D"),
    }[state]
    bg, dot, fg = palette
    h = 28
    txt_w = tw(label, 13)
    w = 12 + 8 + 8 + txt_w + 12
    y = cy - h / 2
    out = [R(x, y, w, h, bg, r=h / 2)]
    out.append(f'<circle cx="{x + 16:.1f}" cy="{cy:.1f}" r="4" fill="{dot}"/>')
    out.append(TV(x + 28, cy, label, 13, "Medium", fg))
    return "".join(out), w


def phone_status_bar(w=393):
    out = [TV(20, 12, "9:41", 12, "Medium", ON_SURFACE)]
    # 信号 / Wi-Fi / 电池（简化为几何图形）
    bx = w - 78
    for i, h in enumerate([4, 6, 8, 10]):
        out.append(R(bx + i * 5, 12 - h / 2 + 2, 3, h, INK, r=1))
    out.append(
        f'<g transform="translate({bx + 24:.1f},6)" fill="none" stroke="{INK}" '
        f'stroke-width="1.4" stroke-linecap="round">'
        f'<path d="M0 .4a8 8 0 0 1 10 0"/><path d="M2 3a5 5 0 0 1 6 0"/>'
        f'<path d="M4.3 5.6a2 2 0 0 1 1.4 0"/></g>'
    )
    out.append(
        f'<g transform="translate({bx + 40:.1f},6)" fill="none" stroke="{INK}" stroke-width="1.2">'
        f'<rect x="0" y="0" width="18" height="7" rx="2.2"/>'
        f'<rect x="2" y="2" width="12" height="3" rx="1" fill="{INK}" stroke="none"/>'
        f'<rect x="19.2" y="2.3" width="1.6" height="2.4" rx="0.8" fill="{INK}" stroke="none"/></g>'
    )
    return "".join(out)


def doc(w, h, body, bg=SURFACE, r=30):
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" '
        f'width="{w}" height="{h}" viewBox="0 0 {w} {h}">'
        f'<rect width="{w}" height="{h}" rx="{r}" fill="{bg}"/>{body}</svg>'
    )


# ---------- 曲线 ----------
def clamp(v, a, b):
    return max(a, min(b, v))


def points(series, w, h, lo, hi):
    n = len(series)
    return [
        (i / (n - 1) * w, h - (clamp(v, lo, hi) - lo) / (hi - lo) * h)
        for i, v in enumerate(series)
    ]


def polyline(pts):
    return "M" + " L".join(f"{x:.1f} {y:.1f}" for x, y in pts)


def smooth_path(pts):
    d = f"M {pts[0][0]:.1f} {pts[0][1]:.1f}"
    for i in range(len(pts) - 1):
        p0 = pts[i - 1] if i > 0 else pts[i]
        p1, p2 = pts[i], pts[i + 1]
        p3 = pts[i + 2] if i + 2 < len(pts) else pts[i + 1]
        c1 = (p1[0] + (p2[0] - p0[0]) / 6, p1[1] + (p2[1] - p0[1]) / 6)
        c2 = (p2[0] - (p3[0] - p1[0]) / 6, p2[1] - (p3[1] - p1[1]) / 6)
        d += f" C {c1[0]:.1f} {c1[1]:.1f}, {c2[0]:.1f} {c2[1]:.1f}, {p2[0]:.1f} {p2[1]:.1f}"
    return d


def eeg_display(n):
    """眼镜端下发的脑电展示值（µV）。

    手机端不参与任何合成或换算，拿到什么画什么；这里只是造一段像样的示例数据。
    """
    return [
        38 * math.sin(i / (n - 1) * 30 * 1.05 + 0.2)
        + 17 * math.sin(i / (n - 1) * 30 * 3.3 + 1.1)
        + 8 * math.sin(i / (n - 1) * 30 * 7.4 + 0.4)
        for i in range(n)
    ]


def emotion_series(n):
    return [
        60 + 12 * math.sin(i / (n - 1) * 2.2 - 1) + 6 * math.sin(i / (n - 1) * 4.4 + 0.6)
        + i / (n - 1) * 9
        for i in range(n)
    ]


def grid_lines(w, h, x0, y0):
    return "".join(
        f'<line x1="{x0:.1f}" y1="{y0 + h * t:.1f}" x2="{x0 + w:.1f}" y2="{y0 + h * t:.1f}" '
        f'stroke="#79747E" stroke-opacity="0.22" stroke-width="1"/>'
        for t in (0, 0.5, 1)
    )


# =====================================================================
# 手机版共用件
# =====================================================================
def phone_app_bar(pill_state=None, title="脑电监测", counter=None, back=False, refresh=True):
    out = []
    x = 20
    if back:
        out.append(ICON(P["back"], 20, 44, 24))
        x = 64
    out.append(TV(x, 56, title, 22, "Medium", ON_SURFACE))
    if counter:
        out.append(TV(x + tw(title, 22) + 8, 56, counter, 13, "Regular", ON_SURFACE_VARIANT))
    if pill_state:
        pill, _ = status_pill(x + tw(title, 22) + (tw(counter, 13) + 16 if counter else 10), 56, pill_state[0], pill_state[1])
        out.append(pill)
    out.append(ICON(P["refresh"], 333, 44, 24, INK if refresh else "#C4BFC7"))
    return "".join(out)


def button(x, y, label, style="filled"):
    w = tw(label, 15) + 48
    h = 42
    if style == "filled":
        bg, fg = PRIMARY_CONTAINER, ON_PRIMARY_CONTAINER
    else:
        bg, fg = None, PRIMARY
    out = []
    if bg:
        out.append(R(x, y, w, h, bg, r=h / 2))
    out.append(TV(x + w / 2, y + h / 2, label, 15, "Medium", fg, "middle"))
    return "".join(out), w


def conn_card(y, badge_path, badge_bg, badge_fg, title, desc, action=None, trailing=None, error=False):
    """返回 (svg, 高度)。action 为通栏按钮标签，trailing 为右上文字按钮标签。"""
    x, w = 16, 361
    pad = 16
    row_h = 52
    h = 14 + row_h + 14
    if action:
        h += 12 + 42 - 6
    bg = ERROR_CONTAINER if error else SURFACE_LOW
    stroke = "#F2B8B5" if error else OUTLINE_VARIANT
    tcolor = "#8C1D18" if error else ON_SURFACE
    out = [R(x, y, w, h, bg, r=20, stroke=stroke)]
    out.append(f'<circle cx="{x + pad + 20}" cy="{y + 14 + 26}" r="20" fill="{badge_bg}"/>')
    out.append(ICON(badge_path, x + pad + 10, y + 14 + 16, 20, badge_fg))
    out.append(TV(x + pad + 52, y + 14 + 18, title, 15, "Medium", tcolor))
    out.append(TV(x + pad + 52, y + 14 + 38, desc, 12, "Regular", ON_SURFACE_VARIANT))
    if trailing:
        bsvg, bw = button(x + w - pad - tw(trailing, 15) - 8, y + 14 + 5, trailing, "text")
        out.append(bsvg)
    if action:
        asvg, _ = button(x + pad, y + 14 + row_h + 7, action, "filled")
        out.append(R(x + pad, y + 14 + row_h + 7, w - 2 * pad, 42, PRIMARY_CONTAINER, r=21))
        out.append(TV(x + pad + (w - 2 * pad) / 2, y + 14 + row_h + 7 + 21, action, 15, "Medium", ON_PRIMARY_CONTAINER, "middle"))
    return "".join(out), h


def phone_chart_card(y, title, mode="empty", tag=None, value=None, delta=None,
                     foot_l="", foot_r=""):
    """mode: empty / filled / skeleton"""
    x, w = 16, 361
    pad = 16
    inner = w - 2 * pad
    chart_h = 120
    h = 14 + 22 + 12 + chart_h + 12 + 16 + 14
    out = [R(x, y, w, h, SURFACE_LOW, r=20, stroke=OUTLINE_VARIANT)]
    cy = y + pad
    out.append(TV(x + pad, cy + 11, title, 15, "Medium", ON_SURFACE))
    if value:
        vw = tw(value, 22)
        out.append(TV(x + w - pad - (tw(delta, 12) + 8 if delta else 0) - vw, cy + 11, value, 22, "Medium", ON_SURFACE))
        if delta:
            out.append(TV(x + w - pad, cy + 12, delta, 12, "Medium", TEAL, "end"))
    elif tag:
        out.append(TV(x + w - pad, cy + 11, tag, 12, "Medium", ON_SURFACE_VARIANT, "end"))

    chy = cy + 22 + 12
    cx = x + pad
    if mode == "empty":
        out.append(R(cx, chy, inner, chart_h, SURFACE_CONTAINER, r=12))
        out.append(ICON(P["wave"] if "脑电" in title else P["heart"], cx + inner / 2 - 12, chy + chart_h / 2 - 26, 24, MUTE))
        txt = "连接后显示实时脑电曲线" if "脑电" in title else "等待算法输出"
        out.append(T(cx + inner / 2, chy + chart_h / 2 + 14, txt, 12, "Regular", ON_SURFACE_VARIANT, "middle"))
    elif mode == "skeleton":
        out.append(R(cx, chy, inner, chart_h, SURFACE_CONTAINER, r=12))
        for i, wd in enumerate([inner - 40, inner - 130, inner - 80]):
            out.append(R(cx + 20, chy + 26 + i * 30, wd, 12, SURFACE_HIGHEST, r=6))
    else:
        out.append(grid_lines(inner, chart_h, cx, chy))
        if "脑电" in title:
            merged = eeg_display(90)
            out.append(f'<path d="{smooth_path(points(merged, inner, chart_h, -90, 90))}" transform="translate({cx},{chy})" fill="none" stroke="{PRIMARY}" stroke-width="1.8" stroke-linejoin="round"/>')
        else:
            d = smooth_path(points(emotion_series(24), inner, chart_h, 30, 95))
            out.append(f'<g transform="translate({cx},{chy})"><path d="{d} L {inner} {chart_h} L 0 {chart_h} Z" fill="{PRIMARY}" fill-opacity="0.10"/><path d="{d}" fill="none" stroke="{PRIMARY}" stroke-width="2.2" stroke-linejoin="round"/></g>')

    fy = y + h - 14
    out.append(T(x + pad, fy, foot_l, 12, "Regular", ON_SURFACE_VARIANT))
    if foot_r:
        out.append(T(x + w - pad, fy, foot_r, 12, "Regular", ON_SURFACE_VARIANT, "end"))
    return "".join(out), h


def album_entry(y, count=15, dates=3):
    """首页底部的相册入口。"""
    x, w, h = 16, 361, 64
    out = [R(x, y, w, h, PRIMARY_CONTAINER, r=18)]
    out.append(ICON(P["album"], x + 16, y + 20, 24, ON_PRIMARY_CONTAINER))
    out.append(TV(x + 52, y + 26, "相册", 16, "Medium", ON_PRIMARY_CONTAINER))
    out.append(TV(x + 52, y + 45, f"眼镜拍下的照片 · {count} 张 · {dates} 个日期",
                  12, "Regular", ON_PRIMARY_CONTAINER))
    out.append(ICON(P["chevron"], x + w - 32, y + 21, 22, ON_PRIMARY_CONTAINER))
    return "".join(out)


def phone_screen(body, h=852, w=393, bg=SURFACE):
    return doc(w, h, body, bg=bg, r=30)


def phone_content_shell(state, extra_bar=""):
    """通用：背景 + 状态栏 + 顶栏"""
    return [R(0, 0, 393, 852, SURFACE, r=30), phone_status_bar(393), phone_app_bar(state), extra_bar]


# =====================================================================
# 手机版：首页 M01–M06（脑电纯展示）
# =====================================================================
ENTRY_Y = 736
CHART1_Y = 234
CHART2_Y = 458


def phone_home(state_pill, conn_svg, charts_svg):
    body = phone_content_shell(state_pill)
    body.append(conn_svg)
    body.append(charts_svg)
    body.append(album_entry(ENTRY_Y))
    return phone_screen("".join(body))


def m01():
    conn, _ = conn_card(100, P["bt"], SURFACE_HIGHEST, MUTE,
                        "眼镜尚未连接", "连接 Jove-S1 后开始接收脑电数据", action="连接眼镜")
    c1, _ = phone_chart_card(CHART1_Y, "脑电信号", "empty", tag="µV",
                             foot_l="30 秒窗口", foot_r="—")
    c2, _ = phone_chart_card(CHART2_Y, "情绪指数", "empty", tag="0–100",
                             foot_l="由脑电数据计算", foot_r="—")
    return phone_home(("未连接", "offline"), conn, c1 + c2)


def m02():
    conn, _ = conn_card(100, P["bt"], PRIMARY_CONTAINER, INK,
                        "正在搜索 Jove-S1…", "请确认眼镜已开机并在 10 米内", trailing="取消")
    c1, _ = phone_chart_card(CHART1_Y, "脑电信号", "empty", tag="µV",
                             foot_l="30 秒窗口", foot_r="—")
    c2, _ = phone_chart_card(CHART2_Y, "情绪指数", "empty", tag="0–100",
                             foot_l="由脑电数据计算", foot_r="—")
    return phone_home(("正在搜索 Jove-S1…", "scanning"), conn, c1 + c2)


def m03():
    conn, _ = conn_card(100, P["check"], GREEN_BG, GREEN,
                        "已连接 Jove-S1", "每 1 秒拉取一次 · 0.8 秒前更新", trailing="断开")
    c1, h = phone_chart_card(CHART1_Y, "脑电信号", "filled", tag="µV",
                             foot_l="30 秒窗口 · 眼镜端下发", foot_r="38 µV")
    c2, _ = phone_chart_card(CHART2_Y, "情绪指数", "filled", value="74", delta="+6",
                             foot_l="由脑电数据计算 · 30 分钟", foot_r="平静 · 愉悦")
    return phone_home(("已连接 Jove-S1", "online"), conn, c1 + c2)


def m04():
    conn, _ = conn_card(100, P["check"], GREEN_BG, GREEN,
                        "已连接 Jove-S1", "正在拉取脑电数据…", trailing="断开")
    c1, _ = phone_chart_card(CHART1_Y, "脑电信号", "skeleton", tag="µV",
                             foot_l="30 秒窗口", foot_r="—")
    c2, _ = phone_chart_card(CHART2_Y, "情绪指数", "skeleton", tag="0–100",
                             foot_l="由脑电数据计算", foot_r="—")
    return phone_home(("已连接 Jove-S1", "online"), conn, c1 + c2)


def m05():
    conn, _ = conn_card(100, P["bt"], "#F9DEDC", "#8C1D18",
                        "未找到 Jove-S1", "请确认眼镜已开机，并在 10 米范围内重试",
                        action="重新搜索", error=True)
    c1, _ = phone_chart_card(CHART1_Y, "脑电信号", "empty", tag="µV",
                             foot_l="30 秒窗口", foot_r="—")
    c2, _ = phone_chart_card(CHART2_Y, "情绪指数", "empty", tag="0–100",
                             foot_l="由脑电数据计算", foot_r="—")
    return phone_home(("未连接", "offline"), conn, c1 + c2)


def m06():
    """蓝牙权限引导：压在首页未连接态之上。"""
    base = m01()
    inner = base[base.index(">") + 1: base.rindex("</svg>")]
    overlay = [f'<rect width="393" height="852" fill="#000000" opacity="0.45" rx="30"/>']
    dw, dh = 340, 232
    dx, dy = (393 - dw) / 2, (852 - dh) / 2
    overlay.append(R(dx, dy, dw, dh, SURFACE_HIGH, r=28))
    overlay.append(T(dx + 24, dy + 46, "需要蓝牙权限", 20, "Medium", ON_SURFACE))
    for i, ln in enumerate(["连接 Jove-S1 并接收脑电数据，", "需要允许本应用使用蓝牙。"]):
        overlay.append(T(dx + 24, dy + 82 + i * 24, ln, 14, "Regular", ON_SURFACE_VARIANT))
    by = dy + dh - 46
    overlay.append(T(dx + dw - 24 - tw("去设置", 15) - 48 - 12, by + 5, "稍后", 15, "Medium", PRIMARY, "end"))
    fw = tw("去设置", 15) + 48
    overlay.append(R(dx + dw - 24 - fw, by - 16, fw, 42, PRIMARY_CONTAINER, r=21))
    overlay.append(TV(dx + dw - 24 - fw / 2, by + 5, "去设置", 15, "Medium", ON_PRIMARY_CONTAINER, "middle"))
    return phone_screen(inner + "".join(overlay))


# =====================================================================
# 手机版：相册（M07–M10）
# =====================================================================
ALBUM_COLS = 3
ALBUM_TILE = 112
ALBUM_GAP = 12
ALBUM_X0 = 16
ALBUM_RIGHT = ALBUM_X0 + ALBUM_COLS * ALBUM_TILE + (ALBUM_COLS - 1) * ALBUM_GAP
DATE_HEAD_H = 32
DATE_TAIL = 8
ALBUM_TOP = 132

# 相册：按拍摄日期分组，共 15 张
ALBUM_GROUPS = [
    ("11月27日 周五", 6, 2),
    ("11月26日 周四", 6, 2),
    ("11月25日 周三", 3, 1),
]
# 高光筛选结果：只有两天各 3 张
HIGHLIGHT_GROUPS = [
    ("11月27日 周五", 3, 1),
    ("11月26日 周四", 3, 1),
]


def album_bar(title, counter=None, refresh=True):
    """相册 / 高光页顶栏：返回 + 标题 + 张数 + 刷新。"""
    out = [R(0, 0, 393, 852, SURFACE, r=30), phone_status_bar(393)]
    out.append(ICON(P["back"], 20, 44, 24))
    out.append(TV(64, 56, title, 22, "Medium", ON_SURFACE))
    if counter:
        out.append(TV(64 + tw(title, 22) + 8, 56, counter, 13, "Regular", ON_SURFACE_VARIANT))
    out.append(ICON(P["refresh"], 333, 44, 24, INK if refresh else "#C4BFC7"))
    return out


def highlight_chip(cy, enabled=True, label="高光时刻"):
    """相册内的「高光时刻」按钮：点击后才跑筛选算法。"""
    w = tw(label, 13) + 52
    h = 34
    x = ALBUM_RIGHT - w
    bg = PRIMARY_CONTAINER if enabled else SURFACE_HIGH
    fg = ON_PRIMARY_CONTAINER if enabled else MUTE
    out = [R(x, cy - h / 2, w, h, bg, r=h / 2)]
    out.append(ICON(P["sparkle"], x + 12, cy - 9, 18, fg))
    out.append(TV(x + 34, cy, label, 13, "Medium", fg))
    return "".join(out)


def album_subheader(y, left_text, chip_enabled=True, chip_label="高光时刻"):
    out = [T(ALBUM_X0, y + 30, left_text, 13, "Regular", ON_SURFACE_VARIANT)]
    out.append(highlight_chip(y + 24, chip_enabled, chip_label))
    return "".join(out)


def date_group(y, label, count, rows, k0):
    """一个日期分组：标题行 + 若干排缩略图。返回 (svg, 下一张序号, 总高)。"""
    out = [T(ALBUM_X0, y + 21, label, 14, "Medium", ON_SURFACE)]
    out.append(T(ALBUM_RIGHT, y + 21, f"{count} 张", 12, "Regular", ON_SURFACE_VARIANT, "end"))
    k = k0
    gy = y + DATE_HEAD_H
    for r in range(rows):
        for c in range(ALBUM_COLS):
            out.append(photo(ALBUM_X0 + c * (ALBUM_TILE + ALBUM_GAP),
                             gy + r * (ALBUM_TILE + ALBUM_GAP),
                             ALBUM_TILE, ALBUM_TILE, k, r=12))
            k += 1
    height = DATE_HEAD_H + rows * ALBUM_TILE + (rows - 1) * ALBUM_GAP + DATE_TAIL
    return "".join(out), k, height


def place_groups(y, groups, k0=0):
    """按顺序放置多个日期分组，返回 (svg, 累计高)。"""
    out, k, total = [], k0, 0
    for label, count, rows in groups:
        svg, k, h = date_group(y + total, label, count, rows, k)
        out.append(svg)
        total += h
    return "".join(out), total


def m07():
    body = album_bar("相册", "共 15 张")
    body.append(album_subheader(88, "全部照片 · 按拍摄日期"))
    g, _ = place_groups(ALBUM_TOP, ALBUM_GROUPS)
    body.append(g)
    return phone_screen("".join(body))


def m08():
    """进入相册：先取数组，再以 3 个并发逐张下载。"""
    body = album_bar("相册", "共 15 张 · 12 张已到", refresh=False)
    body.append(album_subheader(88, "全部照片 · 按拍摄日期"))

    # 进度条：一条主标题 + 一条并发说明
    bar_h = 56
    body.append(R(ALBUM_X0, ALBUM_TOP, 361, bar_h, SURFACE_HIGH, r=12))
    body.append(ICON(P["refresh"], ALBUM_X0 + 14, ALBUM_TOP + 14, 20, ON_PRIMARY_CONTAINER))
    body.append(TV(ALBUM_X0 + 42, ALBUM_TOP + 20, "正在下载 12 / 15 张", 13, "Medium", ON_SURFACE))
    body.append(TV(ALBUM_X0 + 42, ALBUM_TOP + 39, "单张请求 · 3 个并发", 11, "Regular", ON_SURFACE_VARIANT))
    # 进度条线
    body.append(R(ALBUM_X0 + 12, ALBUM_TOP + bar_h - 7, 337, 3, SURFACE_HIGHEST, r=2))
    body.append(R(ALBUM_X0 + 12, ALBUM_TOP + bar_h - 7, 337 * 12 / 15, 3, PRIMARY, r=2))

    # 已到达的两组照片 + 一个「下载中」占位组
    g, gh = place_groups(ALBUM_TOP + bar_h + 12,
                         [("11月27日 周五", 6, 2), ("11月26日 周四", 6, 2)])
    body.append(g)
    return phone_screen("".join(body))


def m09():
    body = album_bar("相册", "0 张")
    body.append(album_subheader(88, "全部照片 · 按拍摄日期", chip_enabled=False))
    cx = 196.5
    body.append(f'<circle cx="{cx}" cy="300" r="44" fill="{SURFACE_CONTAINER}"/>')
    body.append(ICON(P["album"], cx - 19, 281, 38, MUTE))
    body.append(T(cx, 386, "相册还是空的", 18, "Medium", ON_SURFACE, "middle"))
    body.append(T(cx, 414, "眼镜拍照后会自动同步到这里", 14, "Regular", ON_SURFACE_VARIANT, "middle"))
    bsvg, _ = button(cx - (tw("刷新", 15) + 48) / 2, 444, "刷新", "text")
    body.append(bsvg)
    return phone_screen("".join(body))


def m10():
    body = album_bar("相册", "15 张")
    body.append(album_subheader(88, "全部照片 · 按拍摄日期"))
    bx, by, bw, bh = ALBUM_X0, ALBUM_TOP, 361, 56
    body.append(R(bx, by, bw, bh, ERROR_CONTAINER, r=12))
    body.append(f'<circle cx="{bx + 26}" cy="{by + bh / 2}" r="9" fill="{ON_ERROR_CONTAINER}"/>')
    body.append(T(bx + 26, by + bh / 2 + 4.6, "!", 13, "Bold", ERROR_CONTAINER, "middle"))
    body.append(TV(bx + 44, by + bh / 2, "获取照片列表超时", 13, "Regular", ON_ERROR_CONTAINER))
    body.append(TV(bx + bw - 16, by + bh / 2, "重试", 13, "Medium", ON_ERROR_CONTAINER, "end"))
    g, gh = place_groups(by + bh + 12, [("11月27日 周五", 6, 2), ("11月26日 周四", 6, 2)])
    body.append(g)
    ny = by + bh + 12 + gh + 6
    body.append(R(ALBUM_X0, ny, 361, 58, SURFACE_CONTAINER, r=14))
    body.append(ICON(P["calendar"], ALBUM_X0 + 16, ny + 17, 22, ON_SURFACE_VARIANT))
    body.append(TV(ALBUM_X0 + 48, ny + 22, "当前显示本地缓存的 12 张", 13, "Medium", ON_SURFACE))
    body.append(TV(ALBUM_X0 + 48, ny + 40, "连上眼镜后点「重试」再取一次", 12, "Regular", ON_SURFACE_VARIANT))
    return phone_screen("".join(body))


# =====================================================================
# 手机版：高光时刻（M11–M13）
# =====================================================================
def m11():
    body = album_bar("高光时刻", "筛选 15 张")
    body.append(album_subheader(88, "全部照片 · 按拍摄日期", chip_enabled=False))
    g, _ = place_groups(ALBUM_TOP, ALBUM_GROUPS)
    body.append(g)
    body.append('<rect width="393" height="852" fill="#000000" opacity="0.45" rx="30"/>')
    cw, ch = 300, 196
    cx, cy = (393 - cw) / 2, (852 - ch) / 2
    body.append(R(cx, cy, cw, ch, SURFACE_HIGH, r=28))
    r = 26
    circ = 2 * math.pi * r
    frac = 9 / 15
    body.append(f'<circle cx="{cx + cw / 2}" cy="{cy + 62}" r="{r}" fill="none" '
                f'stroke="{SURFACE_HIGHEST}" stroke-width="6"/>')
    body.append(f'<g transform="translate({cx + cw / 2},{cy + 62}) rotate(-90)">'
                f'<circle r="{r}" fill="none" stroke="{PRIMARY}" stroke-width="6" stroke-linecap="round" '
                f'stroke-dasharray="{circ * frac:.1f} {circ:.1f}"/></g>')
    body.append(TV(cx + cw / 2, cy + 62, "9/15", 13, "Medium", ON_SURFACE, "middle"))
    body.append(T(cx + cw / 2, cy + 118, "正在筛选高光时刻…", 16, "Medium", ON_SURFACE, "middle"))
    body.append(T(cx + cw / 2, cy + 144, "按情绪峰值匹配照片时间", 12, "Regular", ON_SURFACE_VARIANT, "middle"))
    body.append(T(cx + cw / 2, cy + 172, "预计还需 2 秒", 12, "Regular", ON_SURFACE_VARIANT, "middle"))
    return phone_screen("".join(body))


def m12():
    body = album_bar("高光时刻", "6 张")
    body.append(album_subheader(88, "按拍摄日期分组 · 算法 v0.3", chip_label="重新筛选"))
    g, gh = place_groups(ALBUM_TOP, HIGHLIGHT_GROUPS)
    body.append(g)
    ny = ALBUM_TOP + gh + 12
    body.append(R(ALBUM_X0, ny, 361, 96, SURFACE_CONTAINER, r=16))
    body.append(ICON(P["sparkle"], ALBUM_X0 + 16, ny + 16, 22, PRIMARY))
    body.append(TV(ALBUM_X0 + 48, ny + 27, "筛选依据", 13, "Medium", ON_SURFACE))
    body.append(TV(ALBUM_X0 + 48, ny + 48, "情绪指数处于峰值时段内的照片", 12, "Regular", ON_SURFACE_VARIANT))
    body.append(TV(ALBUM_X0 + 48, ny + 68, "共分析 15 张，命中 6 张（40%）", 12, "Regular", ON_SURFACE_VARIANT))
    return phone_screen("".join(body))


def m13():
    body = album_bar("高光时刻", "0 张")
    body.append(album_subheader(88, "按拍摄日期分组 · 算法 v0.3", chip_label="重新筛选"))
    cx = 196.5
    body.append(f'<circle cx="{cx}" cy="320" r="44" fill="{SURFACE_CONTAINER}"/>')
    body.append(ICON(P["sparkle"], cx - 19, 301, 38, MUTE))
    body.append(T(cx, 406, "这批照片没有明显的高光", 18, "Medium", ON_SURFACE, "middle"))
    body.append(T(cx, 434, "拍摄时的情绪波动较平缓", 14, "Regular", ON_SURFACE_VARIANT, "middle"))
    body.append(T(cx, 456, "换一天或更多照片再试", 14, "Regular", ON_SURFACE_VARIANT, "middle"))
    bsvg, _ = button(cx - (tw("返回相册", 15) + 48) / 2, 486, "返回相册", "text")
    body.append(bsvg)
    return phone_screen("".join(body))


# =====================================================================
# 手机版：大图（M14–M15）
# =====================================================================
def m14():
    out = [R(0, 0, 393, 852, "#000000", r=30)]
    out.append(ICON(P["back"], 20, 44, 24, "#FFFFFF"))
    out.append(TV(56, 56, "IMG_20261127_093512.jpg", 13, "Regular", "#FFFFFF"))
    out.append(TV(56, 76, "11月27日 周五 09:35", 11, "Regular", "#B9B4BD"))
    out.append(TV(373, 56, "3 / 15", 14, "Medium", "#FFFFFF", "end"))
    out.append(photo((393 - 360) / 2, (852 - 480) / 2, 360, 480, 0, r=4))
    return phone_screen("".join(out), bg="#000000")


def m15():
    body = [R(0, 0, 393, 852, "#000000", r=30)]
    body.append('<defs><clipPath id="zoomClip"><rect x="0" y="0" width="393" height="852" rx="30"/></clipPath></defs>')
    body.append(f'<g clip-path="url(#zoomClip)">{photo(-163.5, -54, 720, 960, 0, r=0)}</g>')
    label = "缩放 200% · 双击还原"
    w = tw(label, 13) + 32
    body.append(R((393 - w) / 2, 852 - 40 - 37, w, 37, "#FFFFFF", r=18.5, opacity="0.15"))
    body.append(TV(393 / 2, 852 - 40 - 18.5, label, 13, "Medium", "#FFFFFF", "middle"))
    return phone_screen("".join(body), bg="#000000")


# =====================================================================
# M16 · 首页 / 小屏滚动（360×640）
# =====================================================================
def m16():
    W, H = 360, 640
    b = [R(0, 0, W, H, SURFACE, r=30)]
    b.append(phone_status_bar(W))
    b.append(TV(16, 56, "脑电监测", 20, "Medium", ON_SURFACE))
    pill, pw = status_pill(16 + tw("脑电监测", 20) + 10, 56, "已连接 Jove-S1", "online")
    b.append(pill)
    b.append(ICON(P["refresh"], W - 56, 44, 24, INK))

    inner = W - 32
    content = []

    cy = 36
    content.append(R(16, cy, inner, 226, SURFACE_LOW, r=20, stroke=OUTLINE_VARIANT))
    content.append(T(32, cy + 34, "脑电信号", 15, "Medium", ON_SURFACE))
    content.append(T(16 + inner - 16, cy + 34, "µV", 12, "Medium", ON_SURFACE_VARIANT, "end"))
    cx, cw, ch = 32, inner - 32, 150
    chy = cy + 58
    content.append(grid_lines(cw, ch, cx, chy))
    content.append(
        f'<path d="{smooth_path(points(eeg_display(120), cw, ch, -90, 90))}" '
        f'transform="translate({cx},{chy})" fill="none" stroke="{PRIMARY}" stroke-width="1.8" stroke-linejoin="round"/>'
    )
    content.append(T(32, cy + 226 - 16, "30 秒窗口 · 眼镜端下发", 12, "Regular", ON_SURFACE_VARIANT))
    content.append(T(16 + inner - 16, cy + 226 - 16, "38 µV", 12, "Regular", ON_SURFACE_VARIANT, "end"))

    ey = cy + 226 + 12
    content.append(R(16, ey, inner, 226, SURFACE_LOW, r=20, stroke=OUTLINE_VARIANT))
    content.append(T(32, ey + 34, "情绪指数", 15, "Medium", ON_SURFACE))
    head_cy = ey + 27
    content.append(TV(16 + inner - 52, head_cy, "74", 22, "Medium", ON_SURFACE, "end"))
    content.append(TV(16 + inner - 16, head_cy, "+6", 12, "Medium", TEAL, "end"))
    ech = 150
    d = smooth_path(points(emotion_series(32), cw, ech, 30, 95))
    content.append(grid_lines(cw, ech, cx, ey + 58))
    content.append(
        f'<g transform="translate({cx},{ey + 58})">'
        f'<path d="{d} L {cw} {ech} L 0 {ech} Z" fill="{PRIMARY}" fill-opacity="0.10"/>'
        f'<path d="{d}" fill="none" stroke="{PRIMARY}" stroke-width="2.4" stroke-linejoin="round"/></g>'
    )
    content.append(T(32, ey + 226 - 16, "由脑电数据计算 · 近 30 分钟", 12, "Regular", ON_SURFACE_VARIANT))
    content.append(T(16 + inner - 16, ey + 226 - 16, "平静 · 愉悦", 12, "Regular", ON_SURFACE_VARIANT, "end"))

    hy = ey + 226 + 12
    content.append(R(16, hy, inner, 64, PRIMARY_CONTAINER, r=18))
    content.append(ICON(P["album"], 32, hy + 20, 24, ON_PRIMARY_CONTAINER))
    content.append(TV(68, hy + 26, "相册", 16, "Medium", ON_PRIMARY_CONTAINER))
    content.append(TV(68, hy + 45, "15 张 · 3 个日期", 12, "Regular", ON_PRIMARY_CONTAINER))
    content.append(ICON(P["chevron"], 16 + inner - 32, hy + 20, 22, ON_PRIMARY_CONTAINER))

    fy = hy + 64 + 12
    content.append(T(32, fy + 16, "数据每 1 秒从眼镜拉取一次", 12, "Regular", ON_SURFACE_VARIANT))
    content.append(T(32, fy + 38, "算法版本 v0.3 · 仅供演示", 12, "Regular", ON_SURFACE_VARIANT))
    content.append(T(32, fy + 60, "更多设置见「关于本机」", 12, "Regular", ON_SURFACE_VARIANT))

    b.append(f'<g clip-path="url(#contentClip)">{"".join(content)}</g>')
    b.append(f'<defs><clipPath id="contentClip"><rect x="0" y="88" width="{W}" height="{H - 88}"/></clipPath></defs>')
    b.append(
        '<defs><linearGradient id="scrollShadow" x1="0" y1="0" x2="0" y2="1">'
        f'<stop offset="0" stop-color="#1D1B20" stop-opacity="0.12"/>'
        '<stop offset="1" stop-color="#1D1B20" stop-opacity="0"/></linearGradient></defs>'
    )
    b.append(f'<rect x="0" y="88" width="{W}" height="8" fill="url(#scrollShadow)"/>')
    b.append(R(0, 87, W, 1, OUTLINE_VARIANT))
    return doc(W, H, "".join(b))


# =====================================================================
# 平板版共用件
# =====================================================================
PAD_W, PAD_H = 1280, 800
PAD_CARD_W, PAD_CARD_H = 596, 466
PAD_CHART_H = 372


def state_tone(state):
    if state.startswith("已连接"):
        return "online"
    if state.startswith("正在"):
        return "scanning"
    return "offline"


def pad_app_bar(state=None, title="脑电监测", counter=None, back=False, refresh=True):
    out = []
    x = 32
    if back:
        out.append(ICON(P["back"], 20, 20, 24))
        x = 64
    out.append(TV(x, 32, title, 24, "Medium", ON_SURFACE))
    if counter:
        out.append(TV(x + tw(title, 24) + 8, 32, counter, 13, "Regular", ON_SURFACE_VARIANT))
    if state:
        px = x + tw(title, 24) + (tw(counter, 13) + 16 if counter else 12)
        pill_svg, _ = status_pill(px, 32, state, state_tone(state))
        out.append(pill_svg)
    out.append(ICON(P["refresh"], PAD_W - 76, 20, 24, INK if refresh else "#C4BFC7"))
    out.append(R(0, 64, PAD_W, 1, OUTLINE_VARIANT))
    return "".join(out)


def pad_conn_strip(y, badge_path, badge_bg, badge_fg, title, desc, action=None, trailing=None, error=False):
    x, w, h = 32, PAD_W - 64, 72
    bg = ERROR_CONTAINER if error else SURFACE_LOW
    stroke = "#F2B8B5" if error else OUTLINE_VARIANT
    tcolor = "#8C1D18" if error else ON_SURFACE
    cy = y + h / 2
    out = [R(x, y, w, h, bg, r=18, stroke=stroke)]
    out.append(f'<circle cx="{x + 40}" cy="{cy}" r="22" fill="{badge_bg}"/>')
    out.append(ICON(badge_path, x + 28, cy - 12, 24, badge_fg))
    out.append(TV(x + 76, cy - 10, title, 16, "Medium", tcolor))
    out.append(TV(x + 76, cy + 12, desc, 13, "Regular", ON_SURFACE_VARIANT))
    if action:
        bw = tw(action, 15) + 48
        bx = x + w - 18 - bw
        out.append(R(bx, cy - 21, bw, 42, PRIMARY_CONTAINER, r=21))
        out.append(TV(bx + bw / 2, cy, action, 15, "Medium", ON_PRIMARY_CONTAINER, "middle"))
    if trailing:
        out.append(TV(x + w - 22, cy, trailing, 15, "Medium", PRIMARY, "end"))
    return "".join(out)


def pad_chart_card(x, y, title, mode="empty", tag=None, value=None, delta=None,
                   foot_l="", foot_r=""):
    w, h = PAD_CARD_W, PAD_CARD_H
    pad = 16
    inner = w - 2 * pad
    out = [R(x, y, w, h, SURFACE_LOW, r=20, stroke=OUTLINE_VARIANT)]

    head_cy = y + pad + 11
    out.append(TV(x + pad, head_cy, title, 16, "Medium", ON_SURFACE))
    if value:
        vw = tw(value, 22)
        vx = x + w - pad - (tw(delta, 13) + 10 if delta else 0) - vw
        out.append(TV(vx, head_cy, value, 22, "Medium", ON_SURFACE))
        if delta:
            out.append(TV(x + w - pad, head_cy, delta, 13, "Medium", TEAL, "end"))
    elif tag:
        out.append(TV(x + w - pad, head_cy, tag, 12, "Medium", ON_SURFACE_VARIANT, "end"))

    chy = y + pad + 22 + 14
    ch = PAD_CHART_H
    cx = x + pad

    if mode == "empty":
        out.append(R(cx, chy, inner, ch, SURFACE_CONTAINER, r=12))
        out.append(ICON(P["wave"] if "脑电" in title else P["heart"],
                        cx + inner / 2 - 14, chy + ch / 2 - 34, 28, MUTE))
        txt = "连接后显示实时脑电曲线" if "脑电" in title else "等待算法输出"
        out.append(T(cx + inner / 2, chy + ch / 2 + 12, txt, 13, "Regular", ON_SURFACE_VARIANT, "middle"))
    elif mode == "skeleton":
        out.append(R(cx, chy, inner, ch, SURFACE_CONTAINER, r=12))
        for i, wd in enumerate([inner - 80, inner - 260, inner - 160]):
            out.append(R(cx + 40, chy + 96 + i * 58, wd, 20, SURFACE_HIGHEST, r=10))
    else:
        out.append(grid_lines(inner, ch, cx, chy))
        if "脑电" in title:
            out.append(f'<path d="{smooth_path(points(eeg_display(180), inner, ch, -90, 90))}" '
                       f'transform="translate({cx},{chy})" fill="none" stroke="{PRIMARY}" '
                       f'stroke-width="2" stroke-linejoin="round"/>')
        else:
            d = smooth_path(points(emotion_series(46), inner, ch, 30, 95))
            out.append(f'<g transform="translate({cx},{chy})">'
                       f'<path d="{d} L {inner} {ch} L 0 {ch} Z" fill="{PRIMARY}" fill-opacity="0.10"/>'
                       f'<path d="{d}" fill="none" stroke="{PRIMARY}" stroke-width="2.6" stroke-linejoin="round"/></g>')

    fy = y + h - 14
    out.append(T(x + pad, fy, foot_l, 12, "Regular", ON_SURFACE_VARIANT))
    if foot_r:
        out.append(T(x + w - pad, fy, foot_r, 12, "Regular", ON_SURFACE_VARIANT, "end"))
    return "".join(out)


def pad_album_entry(y, count=15, dates=3):
    """平板首页底部的相册入口。"""
    x, w, h = 32, PAD_W - 64, 88
    out = [R(x, y, w, h, PRIMARY_CONTAINER, r=18)]
    out.append(ICON(P["album"], x + 20, y + 30, 28, ON_PRIMARY_CONTAINER))
    out.append(TV(x + 64, y + 38, "相册", 18, "Medium", ON_PRIMARY_CONTAINER))
    out.append(TV(x + 64, y + 61, f"查看眼镜拍下的照片 · 共 {count} 张 · {dates} 个日期",
                  13, "Regular", ON_PRIMARY_CONTAINER))
    out.append(ICON(P["chevron"], x + w - 44, y + 32, 24, ON_PRIMARY_CONTAINER))
    return "".join(out)


def pad_home(state, conn, charts):
    body = [R(0, 0, PAD_W, PAD_H, SURFACE, r=8), pad_app_bar(state)]
    body.append(pad_conn_strip(88, **conn))
    body.append(charts)
    body.append(pad_album_entry(662))
    return doc(PAD_W, PAD_H, "".join(body), r=8)


# =====================================================================
# 平板版：首页 P01–P06
# =====================================================================
def p01():
    return pad_home(
        "未连接",
        dict(badge_path=P["bt"], badge_bg=SURFACE_HIGHEST, badge_fg=MUTE,
             title="眼镜尚未连接", desc="连接 Jove-S1 后开始接收脑电数据", action="连接眼镜"),
        pad_chart_card(32, 180, "脑电信号", "empty", tag="µV",
                       foot_l="30 秒窗口", foot_r="—")
        + pad_chart_card(32 + PAD_CARD_W + 24, 180, "情绪指数", "empty", tag="0–100",
                         foot_l="由脑电数据计算", foot_r="—"),
    )


def p02():
    return pad_home(
        "正在搜索 Jove-S1…",
        dict(badge_path=P["bt"], badge_bg=PRIMARY_CONTAINER, badge_fg=INK,
             title="正在搜索 Jove-S1…", desc="请确认眼镜已开机，并处于可被发现状态", trailing="取消"),
        pad_chart_card(32, 180, "脑电信号", "empty", tag="µV",
                       foot_l="30 秒窗口", foot_r="—")
        + pad_chart_card(32 + PAD_CARD_W + 24, 180, "情绪指数", "empty", tag="0–100",
                         foot_l="由脑电数据计算", foot_r="—"),
    )


def p03():
    return pad_home(
        "已连接 Jove-S1",
        dict(badge_path=P["check"], badge_bg=GREEN_BG, badge_fg=GREEN,
             title="已连接 Jove-S1", desc="每 1 秒拉取一次 · 0.8 秒前更新", trailing="断开"),
        pad_chart_card(32, 180, "脑电信号", "filled", tag="µV",
                       foot_l="30 秒窗口 · 眼镜端下发", foot_r="38 µV")
        + pad_chart_card(32 + PAD_CARD_W + 24, 180, "情绪指数", "filled", value="74", delta="+6",
                         foot_l="由脑电数据计算 · 近 30 分钟", foot_r="平静 · 愉悦"),
    )


def p04():
    return pad_home(
        "已连接 Jove-S1",
        dict(badge_path=P["check"], badge_bg=GREEN_BG, badge_fg=GREEN,
             title="已连接 Jove-S1", desc="正在拉取脑电数据…", trailing="断开"),
        pad_chart_card(32, 180, "脑电信号", "skeleton", tag="µV",
                       foot_l="30 秒窗口", foot_r="—")
        + pad_chart_card(32 + PAD_CARD_W + 24, 180, "情绪指数", "skeleton", tag="0–100",
                         foot_l="由脑电数据计算", foot_r="—"),
    )


def p05():
    return pad_home(
        "未连接",
        dict(badge_path=P["bt"], badge_bg="#F9DEDC", badge_fg="#8C1D18",
             title="未找到 Jove-S1", desc="请确认眼镜已开机，并在 10 米范围内重试",
             action="重新搜索", error=True),
        pad_chart_card(32, 180, "脑电信号", "empty", tag="µV",
                       foot_l="30 秒窗口", foot_r="—")
        + pad_chart_card(32 + PAD_CARD_W + 24, 180, "情绪指数", "empty", tag="0–100",
                         foot_l="由脑电数据计算", foot_r="—"),
    )


def p06():
    """首页 / 蓝牙权限引导。"""
    b = [R(0, 0, PAD_W, PAD_H, SURFACE, r=8), pad_app_bar("未连接")]
    b.append(pad_conn_strip(88, P["bt"], SURFACE_HIGHEST, MUTE,
                            "眼镜尚未连接", "连接 Jove-S1 后开始接收脑电数据", action="连接眼镜"))
    b.append(pad_chart_card(32, 180, "脑电信号", "empty", tag="µV",
                            foot_l="30 秒窗口", foot_r="—"))
    b.append(pad_chart_card(32 + PAD_CARD_W + 24, 180, "情绪指数", "empty", tag="0–100",
                            foot_l="由脑电数据计算", foot_r="—"))
    b.append(pad_album_entry(662))

    b.append(f'<rect width="{PAD_W}" height="{PAD_H}" fill="#000000" opacity="0.45" rx="8"/>')
    dw, dh = 420, 232
    dx, dy = (PAD_W - dw) / 2, (PAD_H - dh) / 2
    b.append(R(dx, dy, dw, dh, SURFACE_HIGH, r=28))
    b.append(T(dx + 24, dy + 46, "需要蓝牙与附近设备权限", 20, "Medium", ON_SURFACE))
    for i, ln in enumerate(["连接 Jove-S1 并接收脑电数据，", "需要允许本应用使用蓝牙和附近设备。"]):
        b.append(T(dx + 24, dy + 82 + i * 24, ln, 15, "Regular", ON_SURFACE_VARIANT))
    by = dy + dh - 46
    b.append(T(dx + dw - 24 - tw("去设置", 15) - 48 - 12, by + 5, "稍后", 15, "Medium", PRIMARY, "end"))
    fw = tw("去设置", 15) + 48
    b.append(R(dx + dw - 24 - fw, by - 16, fw, 42, PRIMARY_CONTAINER, r=21))
    b.append(TV(dx + dw - 24 - fw / 2, by + 5, "去设置", 15, "Medium", ON_PRIMARY_CONTAINER, "middle"))
    return doc(PAD_W, PAD_H, "".join(b), r=8)


# =====================================================================
# 平板版：相册（P07–P10）
# =====================================================================
PAD_ALBUM_COLS = 6
PAD_ALBUM_TILE = 176
PAD_ALBUM_GAP = 12
PAD_ALBUM_X0 = 32
PAD_ALBUM_RIGHT = PAD_ALBUM_X0 + PAD_ALBUM_COLS * PAD_ALBUM_TILE + (PAD_ALBUM_COLS - 1) * PAD_ALBUM_GAP
PAD_DATE_HEAD_H = 32
PAD_DATE_TAIL = 8
PAD_ALBUM_TOP = 112

PAD_ALBUM_GROUPS = [
    ("11月27日 周五", 6, 1),
    ("11月26日 周四", 6, 1),
    ("11月25日 周三", 3, 1),
]
PAD_HIGHLIGHT_GROUPS = [
    ("11月27日 周五", 3, 1),
    ("11月26日 周四", 3, 1),
]


def pad_album_bar(title, counter=None, refresh=True):
    out = [R(0, 0, PAD_W, PAD_H, SURFACE, r=8),
           ICON(P["back"], 20, 20, 24),
           TV(64, 32, title, 24, "Medium", ON_SURFACE)]
    if counter:
        out.append(TV(64 + tw(title, 24) + 8, 32, counter, 13, "Regular", ON_SURFACE_VARIANT))
    out.append(ICON(P["refresh"], PAD_W - 76, 20, 24, INK if refresh else "#C4BFC7"))
    out.append(R(0, 64, PAD_W, 1, OUTLINE_VARIANT))
    return out


def pad_highlight_chip(cy, enabled=True, label="高光时刻"):
    w = tw(label, 14) + 64
    h = 40
    x = PAD_ALBUM_RIGHT - w
    bg = PRIMARY_CONTAINER if enabled else SURFACE_HIGH
    fg = ON_PRIMARY_CONTAINER if enabled else MUTE
    out = [R(x, cy - h / 2, w, h, bg, r=h / 2)]
    out.append(ICON(P["sparkle"], x + 16, cy - 11, 22, fg))
    out.append(TV(x + 46, cy, label, 14, "Medium", fg))
    return "".join(out)


def pad_album_subheader(y, left_text, chip_enabled=True, chip_label="高光时刻"):
    out = [T(PAD_ALBUM_X0, y + 33, left_text, 14, "Regular", ON_SURFACE_VARIANT)]
    out.append(pad_highlight_chip(y + 24, chip_enabled, chip_label))
    return "".join(out)


def pad_date_group(y, label, count, rows, k0):
    out = [T(PAD_ALBUM_X0, y + 21, label, 15, "Medium", ON_SURFACE)]
    out.append(T(PAD_ALBUM_RIGHT, y + 21, f"{count} 张", 13, "Regular", ON_SURFACE_VARIANT, "end"))
    k = k0
    gy = y + PAD_DATE_HEAD_H
    for r in range(rows):
        for c in range(PAD_ALBUM_COLS):
            out.append(photo(PAD_ALBUM_X0 + c * (PAD_ALBUM_TILE + PAD_ALBUM_GAP),
                             gy + r * (PAD_ALBUM_TILE + PAD_ALBUM_GAP),
                             PAD_ALBUM_TILE, PAD_ALBUM_TILE, k, r=12))
            k += 1
    height = PAD_DATE_HEAD_H + rows * PAD_ALBUM_TILE + (rows - 1) * PAD_ALBUM_GAP + PAD_DATE_TAIL
    return "".join(out), k, height


def pad_place_groups(y, groups, k0=0):
    out, k, total = [], k0, 0
    for label, count, rows in groups:
        svg, k, h = pad_date_group(y + total, label, count, rows, k)
        out.append(svg)
        total += h
    return "".join(out), total


def p07():
    b = pad_album_bar("相册", "共 15 张")
    b.append(pad_album_subheader(64, "全部照片 · 按拍摄日期"))
    g, _ = pad_place_groups(PAD_ALBUM_TOP, PAD_ALBUM_GROUPS)
    b.append(g)
    return doc(PAD_W, PAD_H, "".join(b), r=8)


def p08():
    b = pad_album_bar("相册", "共 15 张 · 12 张已到", refresh=False)
    b.append(pad_album_subheader(64, "全部照片 · 按拍摄日期"))
    bar_h = 76
    b.append(R(PAD_ALBUM_X0, PAD_ALBUM_TOP, PAD_W - 64, bar_h, SURFACE_HIGH, r=14))
    b.append(ICON(P["refresh"], PAD_ALBUM_X0 + 20, PAD_ALBUM_TOP + 26, 24, ON_PRIMARY_CONTAINER))
    b.append(TV(PAD_ALBUM_X0 + 56, PAD_ALBUM_TOP + 26, "正在下载 12 / 15 张", 15, "Medium", ON_SURFACE))
    b.append(TV(PAD_ALBUM_X0 + 56, PAD_ALBUM_TOP + 49, "单张请求 · 3 个并发", 12, "Regular", ON_SURFACE_VARIANT))
    b.append(TV(PAD_ALBUM_RIGHT, PAD_ALBUM_TOP + 26, "80%", 14, "Medium", PRIMARY, "end"))
    b.append(R(PAD_ALBUM_X0 + 20, PAD_ALBUM_TOP + bar_h - 12, PAD_W - 104, 4, SURFACE_HIGHEST, r=2))
    b.append(R(PAD_ALBUM_X0 + 20, PAD_ALBUM_TOP + bar_h - 12, (PAD_W - 104) * 12 / 15, 4, PRIMARY, r=2))
    g, gh = pad_place_groups(PAD_ALBUM_TOP + bar_h + 16,
                             [("11月27日 周五", 6, 1), ("11月26日 周四", 6, 1)])
    b.append(g)
    return doc(PAD_W, PAD_H, "".join(b), r=8)


def p09():
    b = pad_album_bar("相册", "0 张")
    b.append(pad_album_subheader(64, "全部照片 · 按拍摄日期", chip_enabled=False))
    cx = PAD_W / 2
    b.append(f'<circle cx="{cx}" cy="320" r="52" fill="{SURFACE_CONTAINER}"/>')
    b.append(ICON(P["album"], cx - 24, 296, 48, MUTE))
    b.append(T(cx, 430, "相册还是空的", 20, "Medium", ON_SURFACE, "middle"))
    b.append(T(cx, 460, "眼镜拍照后会自动同步到这里", 14, "Regular", ON_SURFACE_VARIANT, "middle"))
    bsvg, bw = button(cx - (tw("刷新", 15) + 48) / 2, 492, "刷新", "text")
    b.append(bsvg)
    return doc(PAD_W, PAD_H, "".join(b), r=8)


def p10():
    b = pad_album_bar("相册", "15 张")
    b.append(pad_album_subheader(64, "全部照片 · 按拍摄日期"))
    bx, by, bw, bh = PAD_ALBUM_X0, PAD_ALBUM_TOP, PAD_W - 64, 64
    b.append(R(bx, by, bw, bh, ERROR_CONTAINER, r=14))
    b.append(f'<circle cx="{bx + 30}" cy="{by + bh / 2}" r="10" fill="{ON_ERROR_CONTAINER}"/>')
    b.append(T(bx + 30, by + bh / 2 + 5, "!", 14, "Bold", ERROR_CONTAINER, "middle"))
    b.append(TV(bx + 52, by + bh / 2, "获取照片列表超时", 14, "Regular", ON_ERROR_CONTAINER))
    b.append(TV(bx + bw - 20, by + bh / 2, "重试", 14, "Medium", ON_ERROR_CONTAINER, "end"))
    g, gh = pad_place_groups(by + bh + 12, [("11月27日 周五", 6, 1), ("11月26日 周四", 6, 1)])
    b.append(g)
    ny = by + bh + 12 + gh + 8
    b.append(R(PAD_ALBUM_X0, ny, PAD_W - 64, 64, SURFACE_CONTAINER, r=16))
    b.append(ICON(P["calendar"], PAD_ALBUM_X0 + 20, ny + 20, 24, ON_SURFACE_VARIANT))
    b.append(TV(PAD_ALBUM_X0 + 56, ny + 24, "当前显示本地缓存的 12 张", 14, "Medium", ON_SURFACE))
    b.append(TV(PAD_ALBUM_X0 + 56, ny + 44, "连上眼镜后点「重试」再取一次", 12, "Regular", ON_SURFACE_VARIANT))
    return doc(PAD_W, PAD_H, "".join(b), r=8)


# =====================================================================
# 平板版：高光时刻（P11–P13）
# =====================================================================
def p11():
    b = pad_album_bar("高光时刻", "筛选 15 张")
    b.append(pad_album_subheader(64, "全部照片 · 按拍摄日期", chip_enabled=False))
    g, _ = pad_place_groups(PAD_ALBUM_TOP, PAD_ALBUM_GROUPS)
    b.append(g)
    b.append(f'<rect width="{PAD_W}" height="{PAD_H}" fill="#000000" opacity="0.45" rx="8"/>')
    cw, ch = 380, 220
    cx, cy = (PAD_W - cw) / 2, (PAD_H - ch) / 2
    b.append(R(cx, cy, cw, ch, SURFACE_HIGH, r=28))
    r = 30
    circ = 2 * math.pi * r
    frac = 9 / 15
    b.append(f'<circle cx="{cx + cw / 2}" cy="{cy + 68}" r="{r}" fill="none" '
             f'stroke="{SURFACE_HIGHEST}" stroke-width="6"/>')
    b.append(f'<g transform="translate({cx + cw / 2},{cy + 68}) rotate(-90)">'
             f'<circle r="{r}" fill="none" stroke="{PRIMARY}" stroke-width="6" stroke-linecap="round" '
             f'stroke-dasharray="{circ * frac:.1f} {circ:.1f}"/></g>')
    b.append(TV(cx + cw / 2, cy + 68, "9/15", 14, "Medium", ON_SURFACE, "middle"))
    b.append(T(cx + cw / 2, cy + 130, "正在筛选高光时刻…", 18, "Medium", ON_SURFACE, "middle"))
    b.append(T(cx + cw / 2, cy + 158, "按情绪峰值匹配照片时间", 13, "Regular", ON_SURFACE_VARIANT, "middle"))
    b.append(T(cx + cw / 2, cy + 188, "预计还需 2 秒", 13, "Regular", ON_SURFACE_VARIANT, "middle"))
    return doc(PAD_W, PAD_H, "".join(b), r=8)


def p12():
    b = pad_album_bar("高光时刻", "6 张")
    b.append(pad_album_subheader(64, "按拍摄日期分组 · 算法 v0.3", chip_label="重新筛选"))
    g, gh = pad_place_groups(PAD_ALBUM_TOP, PAD_HIGHLIGHT_GROUPS)
    b.append(g)
    ny = PAD_ALBUM_TOP + gh + 16
    b.append(R(PAD_ALBUM_X0, ny, 640, 96, SURFACE_CONTAINER, r=16))
    b.append(ICON(P["sparkle"], PAD_ALBUM_X0 + 20, ny + 18, 24, PRIMARY))
    b.append(TV(PAD_ALBUM_X0 + 56, ny + 30, "筛选依据", 14, "Medium", ON_SURFACE))
    b.append(TV(PAD_ALBUM_X0 + 56, ny + 54, "情绪指数处于峰值时段内的照片", 13, "Regular", ON_SURFACE_VARIANT))
    b.append(TV(PAD_ALBUM_X0 + 56, ny + 76, "共分析 15 张，命中 6 张（40%）", 13, "Regular", ON_SURFACE_VARIANT))
    return doc(PAD_W, PAD_H, "".join(b), r=8)


def p13():
    b = pad_album_bar("高光时刻", "0 张")
    b.append(pad_album_subheader(64, "按拍摄日期分组 · 算法 v0.3", chip_label="重新筛选"))
    cx = PAD_W / 2
    b.append(f'<circle cx="{cx}" cy="300" r="52" fill="{SURFACE_CONTAINER}"/>')
    b.append(ICON(P["sparkle"], cx - 24, 276, 48, MUTE))
    b.append(T(cx, 410, "这批照片没有明显的高光", 20, "Medium", ON_SURFACE, "middle"))
    b.append(T(cx, 442, "拍摄时的情绪波动较平缓", 14, "Regular", ON_SURFACE_VARIANT, "middle"))
    b.append(T(cx, 466, "换一天或更多照片再试", 14, "Regular", ON_SURFACE_VARIANT, "middle"))
    bsvg, bw = button(cx - (tw("返回相册", 15) + 48) / 2, 498, "返回相册", "text")
    b.append(bsvg)
    return doc(PAD_W, PAD_H, "".join(b), r=8)


# =====================================================================
# 平板版：大图（P14–P15）
# =====================================================================
def p14():
    b = [R(0, 0, PAD_W, PAD_H, "#000000", r=8)]
    b.append(ICON(P["back"], 20, 20, 24, "#FFFFFF"))
    b.append(TV(56, 32, "IMG_20261127_093512.jpg", 14, "Regular", "#FFFFFF"))
    b.append(TV(56, 54, "11月27日 周五 09:35", 12, "Regular", "#B9B4BD"))
    b.append(TV(PAD_W - 40, 32, "3 / 15", 15, "Medium", "#FFFFFF", "end"))
    b.append(photo((PAD_W - 1024) / 2, 76 + (PAD_H - 76 - 576) / 2, 1024, 576, 0, r=4))
    return doc(PAD_W, PAD_H, "".join(b), bg="#000000", r=8)


def p15():
    b = [R(0, 0, PAD_W, PAD_H, "#000000", r=8)]
    b.append('<defs><clipPath id="padZoomClip"><rect x="0" y="0" width="1280" height="800" rx="8"/></clipPath></defs>')
    b.append(f'<g clip-path="url(#padZoomClip)">{photo(-384, -176, 2048, 1152, 0, r=0)}</g>')
    label, tw_ = "缩放 200% · 双击还原", tw("缩放 200% · 双击还原", 14) + 36
    b.append(R((PAD_W - tw_) / 2, PAD_H - 80, tw_, 40, "#FFFFFF", r=20, opacity="0.15"))
    b.append(TV(PAD_W / 2, PAD_H - 60, label, 14, "Medium", "#FFFFFF", "middle"))
    return doc(PAD_W, PAD_H, "".join(b), bg="#000000", r=8)


# =====================================================================
# 总览图：把已生成的单屏 SVG 拼成一张，便于一次性拖进 Figma
# =====================================================================
BOARD_NAME = "Ar眼镜-设计稿-总览.svg"
BOARD_GAP_X, BOARD_GAP_Y = 64, 88
BOARD_LABEL_H = 26
BOARD_MARGIN = 80
BOARD_TITLE_H = 130
BOARD_SECTION_TITLE_H = 60


def _inner_of(svg_text):
    return svg_text[svg_text.index(">") + 1: svg_text.rindex("</svg>")]


def _namespace_ids(inner, prefix):
    for i in set(re.findall(r'id="([^"]+)"', inner)):
        inner = inner.replace(f'id="{i}"', f'id="{prefix}-{i}"')
        inner = inner.replace(f"url(#{i})", f"url(#{prefix}-{i})")
    return inner


def _svg_size(path):
    head = path.read_text(encoding="utf-8")[:400]
    w = re.search(r'width="([\d.]+)"', head)
    h = re.search(r'height="([\d.]+)"', head)
    return float(w.group(1)), float(h.group(1))


def _section_height(items, cols, row_h):
    rows = (len(items) + cols - 1) // cols
    return BOARD_SECTION_TITLE_H + rows * (BOARD_LABEL_H + row_h) + (rows - 1) * BOARD_GAP_Y


def build_board(groups):
    layout = []
    for title, cols, items in groups:
        if not items:
            continue
        layout.append((title, cols, items,
                       max(w for _, w, _ in items),
                       max(h for _, _, h in items)))

    board_w = max(
        BOARD_MARGIN * 2 + cols * col_w + (cols - 1) * BOARD_GAP_X
        for _, cols, _, col_w, _ in layout
    )
    total_h = BOARD_TITLE_H + BOARD_MARGIN + sum(
        _section_height(items, cols, row_h) for _, cols, items, _, row_h in layout
    )
    total_screens = sum(len(items) for _, _, items, _, _ in layout)

    parts = [
        f'<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" '
        f'width="{board_w:.0f}" height="{total_h:.0f}" viewBox="0 0 {board_w:.0f} {total_h:.0f}">',
        f'<rect width="{board_w:.0f}" height="{total_h:.0f}" fill="#F5F0F8"/>',
        f'<text x="{BOARD_MARGIN}" y="78" font-family="{FONT}" font-size="36" font-weight="700" '
        f'fill="{ON_SURFACE}">Ar 眼镜 · 设计稿总览</text>',
        f'<text x="{BOARD_MARGIN}" y="112" font-family="{FONT}" font-size="15" fill="{ON_SURFACE_VARIANT}">'
        f'首页脑电监测（纯展示）+ 相册（按日期）+ 高光时刻筛选 · 共 {total_screens} 屏 · 2026-12-01</text>',
    ]

    y_cursor = BOARD_TITLE_H + BOARD_MARGIN
    for title, cols, items, col_w, row_h in layout:
        parts.append(
            f'<text x="{BOARD_MARGIN}" y="{y_cursor + 26:.1f}" font-family="{FONT}" '
            f'font-size="18" font-weight="500" fill="{ON_SURFACE}">{title}</text>'
        )
        base_y = y_cursor + BOARD_SECTION_TITLE_H
        for idx, (fname, w, h) in enumerate(items):
            r, c = divmod(idx, cols)
            x = BOARD_MARGIN + c * (col_w + BOARD_GAP_X) + (col_w - w) / 2
            y = base_y + r * (BOARD_LABEL_H + row_h + BOARD_GAP_Y) + BOARD_LABEL_H
            label = fname[:-4]
            parts.append(
                f'<text x="{x:.1f}" y="{y - 10:.1f}" font-family="{FONT}" font-size="14" '
                f'fill="{ON_SURFACE_VARIANT}">{label}</text>'
            )
            body = _namespace_ids(_inner_of((OUT / fname).read_text(encoding="utf-8")),
                                  label.split("-")[0])
            parts.append(f'<g transform="translate({x:.1f},{y:.1f})">{body}</g>')
        y_cursor += _section_height(items, cols, row_h)

    parts.append("</svg>")
    path = OUT / BOARD_NAME
    path.write_text("".join(parts), encoding="utf-8")
    print(f"{BOARD_NAME}  {path.stat().st_size / 1024:.0f} KB  {board_w:.0f}×{total_h:.0f}")


# =====================================================================
# 页面清单
# =====================================================================
GROUPS = [
    ("手机版 · 首页（393 × 852）", "phone", 6, [
        ("M01-首页-未连接.svg", m01),
        ("M02-首页-搜索中.svg", m02),
        ("M03-首页-已连接实时.svg", m03),
        ("M04-首页-数据拉取中.svg", m04),
        ("M05-首页-连接失败.svg", m05),
        ("M06-权限引导.svg", m06),
        ("M16-首页-小屏滚动.svg", m16),
    ]),
    ("手机版 · 相册与高光时刻（393 × 852）", "phone", 5, [
        ("M07-相册-按日期分组.svg", m07),
        ("M08-相册-刷新中.svg", m08),
        ("M09-相册-空相册.svg", m09),
        ("M10-相册-刷新超时.svg", m10),
        ("M11-高光时刻-筛选计算中.svg", m11),
        ("M12-高光时刻-结果.svg", m12),
        ("M13-高光时刻-无结果.svg", m13),
        ("M14-大图.svg", m14),
        ("M15-缩放.svg", m15),
    ]),
    ("平板版 · 首页（1280 × 800）", "pad", 3, [
        ("P01-首页-未连接.svg", p01),
        ("P02-首页-搜索中.svg", p02),
        ("P03-首页-已连接实时.svg", p03),
        ("P04-首页-数据拉取中.svg", p04),
        ("P05-首页-连接失败.svg", p05),
        ("P06-权限引导.svg", p06),
    ]),
    ("平板版 · 相册与高光时刻（1280 × 800）", "pad", 3, [
        ("P07-相册-按日期分组.svg", p07),
        ("P08-相册-刷新中.svg", p08),
        ("P09-相册-空相册.svg", p09),
        ("P10-相册-刷新超时.svg", p10),
        ("P11-高光时刻-筛选计算中.svg", p11),
        ("P12-高光时刻-结果.svg", p12),
        ("P13-高光时刻-无结果.svg", p13),
        ("P14-大图.svg", p14),
        ("P15-缩放.svg", p15),
    ]),
]


def main():
    sections = ""
    total = 0
    board_sections = []

    for title, kind, cols, items in GROUPS:
        cards = ""
        produced = []
        for name, fn in items:
            svg = fn()
            (OUT / name).write_text(svg, encoding="utf-8")
            print(f"{name}  {len(svg) / 1024:6.1f} KB")
            w, h = _svg_size(OUT / name)
            produced.append((name, w, h))
            cards += (
                f'<figure><figcaption>{name[:-4]}</figcaption>'
                f'<img class="{kind}" src="{name}" alt="{name}"></figure>'
            )
            total += 1
        sections += f"<h2>{title}</h2><div class='row'>{cards}</div>"
        board_sections.append((title, cols, produced))

    (OUT / "index.html").write_text(
        "<!doctype html><meta charset='utf-8'><title>Ar眼镜 · 设计稿</title>"
        "<style>"
        "body{margin:0;padding:32px 40px;background:#E6E0E9;font-family:'Noto Sans SC',sans-serif}"
        "h1{font-size:22px;color:#1D1B20;margin:0 0 6px}"
        "h2{font-size:14px;color:#49454F;margin:36px 0 12px;font-weight:500}"
        ".row{display:flex;flex-wrap:wrap;gap:24px;align-items:flex-start}"
        "figure{margin:0}figcaption{font-size:12px;color:#49454F;margin-bottom:6px}"
        "img{display:block;width:auto;border-radius:10px;box-shadow:0 4px 16px rgba(0,0,0,.14)}"
        "img.phone{height:520px}img.pad{height:290px}"
        "</style>"
        "<h1>Ar眼镜 · 设计稿（SVG）</h1>"
        f"<p style='color:#49454F;font-size:13px;margin:0'>共 {total} 屏，点开单张可看矢量原图</p>"
        + sections,
        encoding="utf-8",
    )
    print(f"index.html  共 {total} 屏")

    if "--no-board" not in sys.argv:
        build_board(board_sections)


if __name__ == "__main__":
    main()
