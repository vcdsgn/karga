#!/usr/bin/env python3
"""Walk a Figma frame from a node export and print the node tree with
geometry, fills, strokes and text styles.

usage: figma_dump.py <node.json> <frame node id>

<node.json> is a file as the Figma REST API answers `GET /v1/files/:key/nodes`
(one exported node), or one raw node document. <frame node id> picks the child
of it to walk (for example "77:2516").
"""
import json
import sys


def root_document(path):
    """The exported node's document: a `/nodes` answer wraps it, a raw node is itself."""
    try:
        with open(path) as fh:
            loaded = json.load(fh)
    except (OSError, json.JSONDecodeError) as exc:
        sys.exit(f"figma_dump: cannot read {path}: {exc}")
    nodes = loaded.get("nodes") if isinstance(loaded, dict) else None
    if not nodes:
        return loaded
    if len(nodes) != 1:
        sys.exit(f"figma_dump: {path} holds {len(nodes)} nodes; export the one to walk")
    node = next(iter(nodes.values()))
    return node.get("document") or node


def hexa(c, op=1.0):
    return f"#{round(c['r'] * 255):02x}{round(c['g'] * 255):02x}{round(c['b'] * 255):02x}@{op:.2f}"


def fills(n):
    out = []
    for f in n.get("fills") or []:
        k = f.get("type")
        if k == "SOLID":
            out.append(hexa(f["color"], f.get("opacity", 1)))
        elif k:
            out.append(k)
    return out


def strokes(n):
    s = n.get("strokes") or []
    if not s:
        return ""
    w = (n.get("strokeWeight"), n.get("individualStrokeWeights"))
    parts = [hexa(st["color"], st.get("opacity", 1)) for st in s if st.get("type") == "SOLID"]
    return f" stroke={parts} w={w}"


def txt(n):
    ch = n.get("characters")
    if ch is None:
        return ""
    st = n.get("style", {})
    fp = st.get("fontPostScriptName") or st.get("fontFamily")
    segs = n.get("characterStyleOverrides")
    col = ""
    fl = n.get("fills") or []
    if fl and fl[0].get("type") == "SOLID":
        col = " " + hexa(fl[0]["color"], fl[0].get("opacity", 1))
    lh = st.get("lineHeight")
    lh_s = "None" if lh is None else round(lh, 2)
    extra = f" overrides={segs}" if segs and len(segs) > 1 else ""
    return (
        f" TEXT {ch!r} {fp} {st.get('fontSize')}/{lh_s}"
        f" w{st.get('fontWeight')} align={st.get('textAlignHorizontal')}{col}{extra}"
    )


def walk(n, depth=0):
    bb = n.get("absoluteBoundingBox") or {}
    pad = "  " * depth
    vis = "" if n.get("visible", True) else " HIDDEN"
    rad = n.get("rectangleCornerRadii")
    extra = f" r={rad}" if rad and any(rad) else ""
    x = bb.get("x")
    y = bb.get("y")
    w = bb.get("width")
    h = bb.get("height")
    x_s = "None" if x is None else round(x, 2)
    y_s = "None" if y is None else round(y, 2)
    w_s = "None" if w is None else round(w, 2)
    h_s = "None" if h is None else round(h, 2)
    line = f"{pad}{n['type']:<14} {n['name'][:34]:<34} {x_s} {y_s} {w_s}x{h_s}"
    line += f" fill={fills(n)}{strokes(n)}{extra}"
    line += txt(n) + vis
    print(line)
    for c in n.get("children") or []:
        walk(c, depth=depth + 1)


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: figma_dump.py <node.json> <frame node id>")
    document = root_document(sys.argv[1])
    try:
        frames = {c["id"]: c for c in document["children"]}
        walk(frames[sys.argv[2]])
    except (KeyError, TypeError) as exc:
        sys.exit(f"figma_dump: {sys.argv[2]} is not a child frame of {sys.argv[1]} ({exc!r})")
