#!/usr/bin/env python3
"""Generates the Karga brand assets in the Android app from the design's own exports.

The source of truth is the Android Figma file named at the top of docs/DESIGN.md. The SVG files there are those nodes
exactly as Figma exported them. This script copies their path data verbatim and renders them with resvg where
a raster is needed; it draws nothing itself.

Stages (default: all):
  vector   KargaCrowPaths.kt (the crow's twelve paths, per-style detail strengths, dissolve axes)
           and res/drawable/karga_wordmark.xml
  field    assets/splash_dither.json, the splash emblem's tone coverage per 2 dp cell, plus
           brand/splash_geometry.json and brand/dither_preview.png
  rasters  the launcher foreground, the legacy launcher mipmaps, the launch-window icon (light and
           night; the Android 12+ splash shows no icon), the small icon of every notice
           (res/drawable-<density>/karga_notice.png), and a check of karga-client-android/store/play-icon-512.png
           against the listing's definition

Needs a Python with resvg-py, Pillow and numpy (pip install resvg-py pillow numpy). --dry-dir writes the
same files elsewhere, for inspection.
"""
from __future__ import annotations

import argparse
import importlib
import io
import json
import re
import sys
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parent.parent
BRAND = ROOT / "karga-client-android" / "brand"
APP = ROOT / "karga-client-android" / "app" / "src" / "main"
STORE_ICON = ROOT / "karga-client-android" / "store" / "play-icon-512.png"
DRY: Path | None = None

# Geometry in dp (px for the 512 store artwork), each read from the design. README.md names the nodes.
FIGMA = "9Ah4uCUulQZCO7b2hxwNXL"
TILE_DP = 320.0                # Logo / App icon (22:58) frame
CROW_IN_TILE_DP = 300.0        # karga/crow instance inside the tile (195:85), sitting at:
CROW_IN_TILE_OFFSET = (14.0, 6.0)
TILE_RADIUS_DP = 72.0          # tile corner radius at 320
TILE_BORDER = "#E3E3E3"        # Logo / App icon Mode=Light border (gray/150), 1 px at 320
ADAPTIVE_CANVAS_DP = 108.0     # Android adaptive-icon canvas: 72 dp visible, the 66 dp circle always safe
SAFE_RADIUS_DP = 33.0
SAFE_TILE_DP = 66.0            # the tile is mapped onto the safe circle
SPLASH_ICON_DP = 240.0         # launch-window icon canvas (before Android 12); the emblem is 160 dp inside it
SPLASH_EMBLEM_DP = 260.0       # F00.01 emblem box
SPLASH_EMBLEM_IN_ICON_DP = 160.0
NOTICE_ICON_DP = 24.0         # the status-bar small icon's canvas (BL-13); Android draws it from its alpha alone
NOTICE_CROW_DP = 22.0         # the crow inside it, centred
CELL_DP = 2.0                  # one dither cell
PLAY_TILE_PX = 512.0           # Play listing / Release (137:1204)
PLAY_CROW_PX = 480.0
DENSITY = {48: "mdpi", 72: "hdpi", 96: "xhdpi", 144: "xxhdpi", 192: "xxxhdpi"}


def require(ok: bool, message: str) -> None:
    """A guard that survives `python -O`: the generator stops instead of writing a wrong asset."""
    if not ok:
        raise SystemExit(f"gen_karga_brand: {message}")


def must(match: re.Match[str] | None, what: str) -> re.Match[str]:
    if match is None:
        raise SystemExit(f"gen_karga_brand: cannot find {what}")
    return match


def out(path: Path) -> Path:
    """Where a generated file goes: the tree, or under --dry-dir at the same relative path."""
    return path if DRY is None else DRY / path.relative_to(ROOT)


def write_text(path: Path, text: str) -> Path:
    path = out(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    return path


def need() -> None:
    for module in ("numpy", "PIL.Image", "resvg_py"):
        try:
            importlib.import_module(module)
        except ImportError as e:
            sys.exit(f"gen_karga_brand: missing {e.name}; pip install resvg-py pillow numpy")


def libs() -> tuple[Any, Any, Any]:
    """numpy, PIL.Image and resvg_py, loaded on request (resvg_py is a venv-only tool dependency)."""
    import numpy as np
    from PIL import Image

    return np, Image, importlib.import_module("resvg_py")


# ── SVG reading: attributes only, never a redraw ─────────────────────────────────────────────────────

PATH = re.compile(r"<path\b([^>]*?)/?>", re.S)
NUM = re.compile(r"-?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?")


def attr(attrs: str, key: str, default: str | None = None) -> str | None:
    match = re.search(r"(?:^|\s)" + re.escape(key) + r'="([^"]*)"', attrs)
    return match.group(1) if match else default


def strength(attrs: str) -> float:
    """A path's effective strength. Figma writes it as the layer's opacity in some exports and as the fill's own
    opacity in others (Logo / Mark vs the crow tones), so both are read."""
    return float(attr(attrs, "opacity") or "1") * float(attr(attrs, "fill-opacity") or "1")


def svg_paths(svg: str) -> list[dict[str, Any]]:
    paths = []
    for attrs in PATH.findall(svg):
        paths.append({
            "id": attr(attrs, "id", ""),
            "d": attr(attrs, "d", ""),
            "fill": attr(attrs, "fill", ""),
            "rule": attr(attrs, "fill-rule", "nonzero"),
            "opacity": strength(attrs),
        })
    return paths


def inner(svg: str) -> str:
    """What sits between the root <svg> tag and </svg>."""
    return svg[svg.index(">", svg.index("<svg")) + 1:svg.rindex("</svg>")]


def floats(d: str) -> list[float]:
    try:
        return [float(t) for t in NUM.findall(d)]
    except ValueError:
        raise SystemExit("gen_karga_brand: a number in the path data does not parse") from None


def plain(d: str) -> str:
    """Path data without exponent notation: Android's and Compose's parsers take plain decimals."""
    def fix(match: re.Match[str]) -> str:
        tok = match.group(0)
        return tok if "e" not in tok.lower() else format(float(tok), ".8f").rstrip("0").rstrip(".")
    return NUM.sub(fix, d)


def same_geometry(a: list[dict[str, Any]], b: list[dict[str, Any]], scale: float, what: str) -> None:
    """Two exports must be one drawing: same twelve paths, same coordinates once put in one frame."""
    require(len(a) == len(b) == 12, f"{what}: {len(a)} vs {len(b)} paths")
    for pa, pb in zip(a, b, strict=True):
        fa, fb = floats(pa["d"]), [v * scale for v in floats(pb["d"])]
        require(len(fa) == len(fb) > 0, f"{what}: path {pa['id']!r} differs in shape")
        worst = max(abs(x - y) for x, y in zip(fa, fb, strict=True))
        require(worst < 0.05, f"{what}: path data differs by up to {worst}")


def render(svg: str, w: int, h: int, background: str | None = None) -> Any:
    np, Image, resvg_py = libs()
    png = bytes(resvg_py.svg_to_bytes(svg_string=svg, width=w, height=h, background=background))
    return np.asarray(Image.open(io.BytesIO(png)).convert("RGBA"), dtype=np.float32) / 255.0


def stage(content: str, w: float, h: float, scale: int, transform: str | None = None, pre: str = "", post: str = "", background: str | None = None) -> Any:
    """Render a design export placed on a w x h frame, supersampled by [scale]."""
    t = f' transform="{transform}"' if transform else ""
    svg = (
        f'<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" '
        f'width="{round(w * scale)}" height="{round(h * scale)}" viewBox="0 0 {w} {h}">'
        f"{pre}<g{t}>{content}</g>{post}</svg>"
    )
    return render(svg, round(w * scale), round(h * scale), background)


def downsample(arr: Any, w: int, h: int) -> Any:
    np, Image, _ = libs()
    planes = [np.asarray(Image.fromarray(arr[..., c], mode="F").resize((w, h), Image.Resampling.LANCZOS)) for c in range(arr.shape[-1])]
    return np.stack(planes, axis=-1)


def ink_alpha(arr: Any) -> Any:
    """How much ink a pixel carries: coverage x darkness. Paper details carry none, as on a paper tile."""
    return arr[..., 3] * (1.0 - arr[..., :3].mean(axis=-1))


def paper_alpha(arr: Any) -> Any:
    """How much paper a pixel carries, for a drawing made of paper and ink only."""
    return arr[..., 3] * arr[..., :3].mean(axis=-1)


def premultiply(arr: Any) -> Any:
    out = arr.copy()
    out[..., :3] *= arr[..., 3:4]
    return out


def unpremultiply(arr: Any) -> Any:
    np, _, _ = libs()
    out = arr.copy()
    a = arr[..., 3:4]
    out[..., :3] = np.where(a > 0, arr[..., :3] / np.maximum(a, 1e-6), 0.0)
    return out


def save(img: Any, path: Path) -> Path:
    target = out(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    img.save(target, optimize=True)
    return target


def save_rgba(colour: int, alpha: Any, path: Path) -> Path:
    np, Image, _ = libs()
    u = (alpha.clip(0.0, 1.0) * 255).round().astype(np.uint8)
    return save(Image.fromarray(np.dstack([np.full(u.shape + (3,), colour, dtype=np.uint8), u]), "RGBA"), path)


def farthest(alpha: Any, cx: float, cy: float) -> float:
    """Distance from (cx, cy) of the farthest pixel at least half covered."""
    np, _, _ = libs()
    ys, xs = np.nonzero(alpha >= 0.5)
    return float(np.hypot(xs - cx, ys - cy).max())


# ── stage: vector ──────────────────────────────────────────────────────────────────────────────────

def kf(x: float) -> str:
    return f"{float(x)!r}f"


def stage_vector() -> None:
    names = ("crow-ink.svg", "crow-paper.svg", "logo-mark.svg", "crow-ink-dissolve.svg")
    ink, paper, mark, light = ((BRAND / n).read_text() for n in names)
    pi, pp, pm, pl = (svg_paths(s) for s in (ink, paper, mark, light))

    # One drawing, four frames. Logo / Mark is 256 units, the splash emblem 260, the crow 512.
    same_geometry(pi, pm, 2.0, "Logo / Mark")
    same_geometry(pi, pp, 1.0, "tone=Paper")
    same_geometry(pi, pl, 512.0 / 260.0, "splash light emblem")

    # The same four paths take the tone's own colour in every export; the other eight take the other tone.
    body = {p["id"] for p in pi if p["fill"] == "black"}
    require(body == {p["id"] for p in pp if p["fill"] != "black"}, "tone=Paint paints different paths in the tone")
    require(body == {p["id"] for p in pm if p["fill"] == "#0A0A0A"}, "Logo / Mark paints different paths in ink")
    require(body == {"branch", "silhouette", "tongue + bristles", "pupil"}, f"unexpected body paths: {sorted(body)}")
    require(all(a["rule"] == b["rule"] for a, b in zip(pi, pp, strict=True)), "fill rules differ between tones")
    require(all(a["opacity"] == b["opacity"] for a, b in zip(pp, pl, strict=True)), "the light emblem's detail strengths differ from tone=Paper")
    require(all(re.fullmatch(r"[MCLVZHmclvzh0-9.,;\s-]+", p["d"]) for p in pi), "unexpected character in path data")

    # The dissolve: the paper tone paints the branch and the bird along two linear gradients, paper to nothing.
    grads = {
        m.group(1): [float(m.group(i)) for i in (2, 3, 4, 5)]
        for m in re.finditer(r'<linearGradient id="([^"]+)"[^>]*?x1="([^"]+)" y1="([^"]+)" x2="([^"]+)" y2="([^"]+)"', paper)
    }

    def axis(path_id: str) -> list[float]:
        fill = next(p["fill"] for p in pp if p["id"] == path_id) or ""
        gid = must(re.fullmatch(r"url\(#([^)]+)\)", fill), f"the gradient on {path_id}").group(1)
        stops = must(re.search(r'<linearGradient id="' + re.escape(gid) + r'".*?</linearGradient>', paper, re.S), gid).group(0)
        require('stop-color="white"/>' in stops and 'stop-opacity="0"' in stops, f"{gid} is not paper fading out")
        return grads[gid]

    axes = {"branch": axis("branch"), "silhouette": axis("silhouette")}

    lines = [
        "// GENERATED by tools/gen_karga_brand.py (stage: vector) from karga-client-android/brand/crow-ink.svg, crow-paper.svg,",
        "// logo-mark.svg and wordmark.svg. DO NOT EDIT: change the design, export again, re-run the generator.",
        "//",
        f"// The Karga crow (Figma file {FIGMA}, `karga/crow` 195:56): twelve paths in one 512-unit frame,",
        "// copied verbatim from the design's export. `Logo / Mark` (22:38) is the same drawing at the same place in",
        "// a 256-unit frame and the splash emblem (201:419) the same in a 260-unit frame, so one geometry serves",
        "// them all. The paths are in paint order and the builder must keep it: the eye is paper, then an ink",
        "// pupil, then a paper catchlight.",
        "package com.karga.android.ui.karga.brand",
        "",
        "import androidx.compose.ui.graphics.vector.PathNode",
        "import androidx.compose.ui.graphics.vector.addPathNodes",
        "",
        "/**",
        " * One painted path of the crow. [body] paths take the tone's own colour (the bird, its tongue and the",
        " * branch); the others take the other tone. The three alphas are the path's opacity in each style the",
        " * design defines (see [KargaCrowStyle]); they differ only in the sheen and the eye.",
        " */",
        "internal class CrowPath(",
        "    val name: String,",
        "    val body: Boolean,",
        "    val evenOdd: Boolean,",
        "    val alphaMark: Float,",
        "    val alphaFlat: Float,",
        "    val alphaDissolve: Float,",
        "    val data: String,",
        ")",
        "",
        "internal object KargaCrowPaths {",
        "    /** The side of the frame [CrowPath.data] is drawn in. */",
        "    const val VIEWPORT = 512f",
        "",
        "    /** Where the branch dissolves in the paper tone: x1, y1 at full strength, x2, y2 where it is gone. */",
        f"    val DISSOLVE_BRANCH = floatArrayOf({', '.join(kf(v) for v in axes['branch'])})",
        "",
        "    /** Where the bird itself dissolves: from the head toward a point past the tail. */",
        f"    val DISSOLVE_SILHOUETTE = floatArrayOf({', '.join(kf(v) for v in axes['silhouette'])})",
        "",
        "    /** Every path, in paint order. */",
        "    val PATHS: List<CrowPath> = listOf(",
    ]
    for i, p in enumerate(pi):
        name = p["id"] or f"path {i + 1}"
        lines.append(
            f"        CrowPath(\"{name}\", body = {str(p['id'] in body).lower()}, evenOdd = {str(p['rule'] == 'evenodd').lower()},"
            f" alphaMark = {kf(pm[i]['opacity'])}, alphaFlat = {kf(p['opacity'])}, alphaDissolve = {kf(pp[i]['opacity'])},\n"
            f"            data = \"{p['d']}\"),"
        )
    lines += [
        "    )",
        "",
        "    /** [CrowPath.data] parsed once per process, in the order of [PATHS]. */",
        "    val nodes: List<List<PathNode>> by lazy { PATHS.map { addPathNodes(it.data) } }",
        "}",
        "",
    ]
    kotlin = write_text(APP / "java" / "com" / "karga" / "android" / "ui" / "karga" / "brand" / "KargaCrowPaths.kt", "\n".join(lines))

    word_svg = (BRAND / "wordmark.svg").read_text()
    word = svg_paths(word_svg)
    require(len(word) == 1 and word[0]["rule"] == "nonzero", "the wordmark is one nonzero-filled path")
    box = [float(v) for v in must(re.search(r'viewBox="([^"]+)"', word_svg), "the wordmark's viewBox").group(1).split()]
    require(box == [0.0, 0.0, 115.0, 41.0], f"the wordmark's frame is {box}, not 115 x 41")
    xml = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<!-- GENERATED by tools/gen_karga_brand.py from karga-client-android/brand/wordmark.svg: the F00.01 wordmark \"karga\"\n"
        "     (Figma 137:1171, Geist SemiBold 46 px, -4% tracking) as outlines, 115 x 41. Painted white; tinted at\n"
        "     runtime with the splash's wordmark colour. -->\n"
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        '    android:width="115dp"\n    android:height="41dp"\n'
        '    android:viewportWidth="115"\n    android:viewportHeight="41">\n'
        f'    <path\n        android:name="wordmark"\n        android:pathData="{plain(word[0]["d"])}"\n'
        '        android:fillColor="#FFFFFFFF" />\n'
        "</vector>\n"
    )
    drawable = write_text(APP / "res" / "drawable" / "karga_wordmark.xml", xml)
    print(f"vector: {kotlin} ({kotlin.stat().st_size} B), {drawable}")


# ── stage: field ───────────────────────────────────────────────────────────────────────────────────

def stage_field() -> None:
    need()
    np, Image, _ = libs()

    paper = inner((BRAND / "crow-paper.svg").read_text())
    cells = round(SPLASH_EMBLEM_DP / CELL_DP)          # 130 cells of 2 dp make the 260 dp emblem
    per = 16                                            # 16 x 16 source pixels per cell
    px = cells * per
    arr = render(
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{px}" height="{px}" viewBox="0 0 512 512">{paper}</svg>',
        px, px, background="#000000",
    )
    # Over black, a pixel's luminance is exactly how much paper it carries: the dissolve and the ink details included.
    amount = arr[..., 3] * arr[..., :3].mean(axis=-1)
    v = amount.reshape(cells, per, cells, per).mean(axis=(1, 3))
    gy, gx = np.gradient(v)
    edges = np.clip(np.hypot(gx, gy), 0.0, 1.0)

    data = {
        "emblem": "karga/crow tone=Paper",
        "figma": f"file {FIGMA}, node 195:70 as instanced at 201:406 (F00.01 splash-dark)",
        "cellSize": int(CELL_DP),
        "columns": cells,
        "rows": cells,
        "chars": ["1" if x >= 0.5 else "0" for x in v.ravel()],
        "values": [round(float(x), 3) for x in v.ravel()],
        "edges": [round(float(x), 3) for x in edges.ravel()],
    }
    target = write_text(APP / "assets" / "splash_dither.json", json.dumps(data, separators=(",", ":")))

    on = v >= 0.5
    ys, xs = np.nonzero(on)
    geometry = {
        "frame": {"node": "137:1149", "width": 412, "height": 915},
        "emblem": {
            "node": "201:406 (dark) / 201:419 (light)",
            "box": [76, 276.5, 260, 260],
            "columns": cells, "rows": cells, "cellDp": CELL_DP,
            "inkBox": {"left": int(xs.min()), "top": int(ys.min()), "right": int(xs.max()), "bottom": int(ys.max())},
        },
        "wordmark": {"node": "137:1171", "textBox": [147, 548.5, 118, 54], "inkBox": [148.5, 558.5, 115, 41]},
    }
    write_text(BRAND / "splash_geometry.json", json.dumps(geometry, indent=2) + "\n")
    save(Image.fromarray((v * 255).round().astype(np.uint8), "L").resize((cells * 4, cells * 4), Image.Resampling.NEAREST), BRAND / "dither_preview.png")
    print(f"field: {target} ({target.stat().st_size} B), {cells}x{cells} cells, ink {int(on.sum()) * 100 / (cells * cells):.1f}%, "
          f"ink box x {xs.min()}..{xs.max()} y {ys.min()}..{ys.max()}")


# ── stage: rasters ────────────────────────────────────────────────────────────────────────────────

def launcher_foreground(ink: str) -> float:
    """The ink crow of the Light app icon, alone, with the tile mapped onto the 66 dp safe circle."""
    k = SAFE_TILE_DP / TILE_DP
    box = CROW_IN_TILE_DP * k
    cx = ADAPTIVE_CANVAS_DP / 2 + (CROW_IN_TILE_OFFSET[0] + CROW_IN_TILE_DP / 2 - TILE_DP / 2) * k
    cy = ADAPTIVE_CANVAS_DP / 2 + (CROW_IN_TILE_OFFSET[1] + CROW_IN_TILE_DP / 2 - TILE_DP / 2) * k
    arr = stage(ink, ADAPTIVE_CANVAS_DP, ADAPTIVE_CANVAS_DP, 8, f"translate({cx - box / 2} {cy - box / 2}) scale({box / 512})")
    a = downsample(ink_alpha(arr)[..., None], 432, 432)[..., 0]
    r = farthest(a, 215.5, 215.5) / 4
    require(r <= SAFE_RADIUS_DP, f"launcher foreground: solid ink reaches {r:.1f} dp from centre (max {SAFE_RADIUS_DP})")
    save_rgba(0, a, APP / "res" / "drawable-xxxhdpi" / "karga_launch_foreground.png")
    return r


def legacy_tile(ink: str, px: int, round_tile: bool) -> Path:
    """The Light app icon at one legacy density: paper tile, ink crow, the 1 px border unless it is a circle."""
    np, Image, _ = libs()

    k = px / TILE_DP
    box = CROW_IN_TILE_DP * k
    tx, ty = (v * k for v in CROW_IN_TILE_OFFSET)
    r = TILE_RADIUS_DP * k
    clip = f'<circle cx="{px / 2}" cy="{px / 2}" r="{px / 2}"/>' if round_tile else f'<rect width="{px}" height="{px}" rx="{r}"/>'
    pre = f'<defs><clipPath id="tile">{clip}</clipPath></defs><g clip-path="url(#tile)"><rect width="{px}" height="{px}" fill="#FFFFFF"/>'
    post = "</g>" if round_tile else (
        f'</g><rect x="0.5" y="0.5" width="{px - 1}" height="{px - 1}" rx="{r - 0.5}" fill="none" stroke="{TILE_BORDER}" stroke-width="1"/>'
    )
    arr = stage(ink, float(px), float(px), 8, f"translate({tx} {ty}) scale({box / 512})", pre=pre, post=post)
    # Judged on the saved 8-bit pixel, as AdaptiveIconTest reads it: a Lanczos downsample leaves a trace at the corner.
    img = (unpremultiply(downsample(premultiply(arr), px, px)).clip(0, 1) * 255).round().astype(np.uint8)
    require(img[0, 0, 3] == 0 and img[px // 2, px // 2, 3] == 255, f"legacy tile {px}px round={round_tile}: corner or centre alpha")
    return save(Image.fromarray(img, "RGBA"),
                APP / "res" / f"mipmap-{DENSITY[px]}" / ("ic_launcher_round.png" if round_tile else "ic_launcher.png"))


def splash_icon(content: str, frame: float, tone: str, target: Path) -> float:
    """The F00.01 emblem alone, 160 dp in the 240 dp launch-window icon: ink for paper grounds, paper for ink."""
    off = (SPLASH_ICON_DP - SPLASH_EMBLEM_IN_ICON_DP) / 2
    arr = stage(content, SPLASH_ICON_DP, SPLASH_ICON_DP, 2, f"translate({off} {off}) scale({SPLASH_EMBLEM_IN_ICON_DP / frame})")
    a = downsample((ink_alpha if tone == "ink" else paper_alpha)(arr)[..., None], 960, 960)[..., 0]
    r = farthest(a, 479.5, 479.5) / 4
    require(r <= 80.0, f"splash icon ({tone}): solid tone reaches {r:.1f} dp from centre (max 80)")
    save_rgba(0 if tone == "ink" else 255, a, target)
    return r


def notice_icon(ink: str) -> list[Path]:
    """The small icon of every notice (BL-13): the ink crow, white, 22 dp centred in a 24 dp canvas, one PNG per
    density. Android shows a small icon as its shape alone (the alpha, tinted by the system), so the icon is the
    crow's ink coverage and nothing else."""
    np, _, _ = libs()
    off = (NOTICE_ICON_DP - NOTICE_CROW_DP) / 2
    arr = stage(ink, NOTICE_ICON_DP, NOTICE_ICON_DP, 16, f"translate({off} {off}) scale({NOTICE_CROW_DP / 512})")
    alpha = ink_alpha(arr)[..., None]
    made = []
    for tile_px, density in DENSITY.items():
        side = tile_px // 2  # the launcher tile is 48 dp; the icon's canvas is 24
        a = downsample(alpha, side, side)[..., 0]
        # Judged on the saved 8-bit pixel: at this size a thin or dithered source could fade away unnoticed.
        u = (a.clip(0.0, 1.0) * 255).round().astype(np.uint8)
        require(u[0, 0] == 0 and u[0, -1] == 0 and u[-1, 0] == 0 and u[-1, -1] == 0, f"notice icon ({density}): a corner carries ink")
        solid = float((u >= 128).mean())
        require(0.12 <= solid <= 0.5, f"notice icon ({density}): {solid:.0%} of the pixels are over half opaque")
        made.append(save_rgba(255, a, APP / "res" / f"drawable-{density}" / "karga_notice.png"))
    return made


def verify_store(ink: str) -> float:
    """The committed store icon must be the Play listing's Release artwork: white, shaded 24% to 8%, ink crow 480 centred."""
    np, Image, _ = libs()

    pre = (
        '<defs><linearGradient id="shade" x1="0" y1="0" x2="0" y2="1">'
        '<stop offset="0" stop-color="#000000" stop-opacity="0.24"/><stop offset="1" stop-color="#000000" stop-opacity="0.08"/>'
        '</linearGradient></defs>'
        f'<rect width="{PLAY_TILE_PX:.0f}" height="{PLAY_TILE_PX:.0f}" fill="#FFFFFF"/>'
        f'<rect width="{PLAY_TILE_PX:.0f}" height="{PLAY_TILE_PX:.0f}" fill="url(#shade)"/>'
    )
    off = (PLAY_TILE_PX - PLAY_CROW_PX) / 2
    arr = stage(ink, PLAY_TILE_PX, PLAY_TILE_PX, 2, f"translate({off} {off}) scale({PLAY_CROW_PX / 512})", pre=pre)
    mine = downsample(arr, 512, 512)[..., :3]
    theirs = np.asarray(Image.open(STORE_ICON).convert("RGB"), dtype=np.float32) / 255.0
    diff = float(np.abs(mine - theirs).mean() * 255)
    require(diff < 2.0, f"karga-client-android/store/play-icon-512.png differs from the Play listing's definition by {diff:.2f}/255 on average")
    return diff


def stage_rasters() -> None:
    need()
    ink = inner((BRAND / "crow-ink.svg").read_text())
    r = launcher_foreground(ink)
    made = [legacy_tile(ink, px, rt) for px in DENSITY for rt in (False, True)]
    light = splash_icon(inner((BRAND / "crow-ink-dissolve.svg").read_text()), 260.0, "ink", APP / "res" / "drawable-xxxhdpi" / "karga_splash_icon.png")
    night = splash_icon(inner((BRAND / "crow-paper.svg").read_text()), 512.0, "paper", APP / "res" / "drawable-night-xxxhdpi" / "karga_splash_icon.png")
    notices = notice_icon(ink)
    diff = verify_store(ink)
    print(f"rasters: foreground solid ink reaches {r:.1f} dp (max {SAFE_RADIUS_DP}); {len(made)} legacy tiles; "
          f"splash icons light {light:.1f} dp / night {night:.1f} dp (max 80); {len(notices)} notice icons; "
          f"store icon differs by {diff:.2f}/255")


def stage_mac() -> None:
    """The Mac draws the exports themselves: its asset catalog takes SVG."""
    crow = ROOT / "karga-client-macos" / "App" / "Assets.xcassets" / "Crow.imageset"
    for name in ("crow-ink.svg", "crow-paper.svg"):
        write_text(crow / name, (BRAND / name).read_text())
    print("mac: the crow, ink and paper")


def main() -> None:
    global DRY
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--stage", choices=("vector", "field", "rasters", "mac", "all"), default="all")
    parser.add_argument("--dry-dir", type=Path, help="write the same files under this directory instead of the tree")
    args = parser.parse_args()
    DRY = args.dry_dir
    stages = {"vector": stage_vector, "field": stage_field, "rasters": stage_rasters, "mac": stage_mac}
    for name, run in stages.items():
        if args.stage in ("all", name):
            run()


if __name__ == "__main__":
    main()
