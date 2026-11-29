#!/usr/bin/env python3
"""Turn a public CapCut template link into a starter Edit-by-Alex recipe.

CapCut's share page exposes the cover, preview video and metadata, but not
the private draft with its keyframes. This tool takes what is public,
downloads the assets, scans the preview for cuts, and writes a recipe that
the app's recipe compiler can build. The generated blocks are a starting
point: review the preview and adjust timings, layouts and transitions.

Usage:
    python tools/curate_template.py "https://www.capcut.com/tv2/XXXX/" \
        --write
    python tools/curate_template.py --html saved.html --dry-run

Only the Python standard library and ffmpeg/ffprobe are used.
"""

from __future__ import annotations

import argparse
import json
import re
import shutil
import subprocess
import sys
import urllib.request
from pathlib import Path

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0 Safari/537.36"
)

# Transitions with a CPU-renderer shape, so they do not degrade to a plain
# dissolve on devices without a GPU.
VISIBLE_TRANSITIONS = [
    "capcraft.fade-white",
    "capcraft.split",
    "concat.light-leak-flash",
    "concat.glitch-warp",
    "capcraft.diamond",
    "concat.whip-pan",
]


def fetch_html(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8", errors="replace")


def template_detail(html: str) -> dict:
    """Find the embedded loaderData script and return its templateDetail."""
    for match in re.finditer(r"<script[^>]*>(.*?)</script>", html, re.S):
        raw = match.group(1).strip()
        if "loaderData" not in raw:
            continue
        try:
            root = json.loads(raw)
        except json.JSONDecodeError:
            continue
        detail = root.get("loaderData", {}).get("$", {}).get("templateDetail")
        if isinstance(detail, dict):
            return detail
    raise ValueError("No templateDetail found in the page (layout may have changed)")


def download(url: str, path: Path) -> None:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=180) as response, path.open("wb") as out:
        shutil.copyfileobj(response, out)


def scene_cuts(ffmpeg: str, video: Path) -> list[float]:
    """Timestamps where the picture changes sharply, as detected by ffmpeg."""
    if not ffmpeg:
        return []
    command = [
        ffmpeg, "-hide_banner", "-nostats", "-i", str(video),
        "-vf", "select='gt(scene,0.25)',showinfo", "-an", "-f", "null", "-",
    ]
    result = subprocess.run(command, capture_output=True, text=True, errors="replace")
    return [float(value) for value in re.findall(r"pts_time:([\d.]+)", result.stderr)]


def slugify(text: str) -> str:
    slug = re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")
    return slug[:48] or "capcut-template"


def regular_sequence_start(cuts: list[float], duration_s: float):
    """Find the first cut of a regularly spaced run late in the preview.

    CapCut's "one subject at a time" tails cut on a beat (every 2-3 s).
    Detecting that run gives the real hand-off from the grid to the solos
    instead of guessing at half the duration.
    """
    late = sorted(cut for cut in cuts if duration_s * 0.35 <= cut <= duration_s)
    best = None
    for i in range(len(late) - 1):
        spacing = late[i + 1] - late[i]
        run = [late[i], late[i + 1]]
        for following in late[i + 2:]:
            if abs((following - run[-1]) - spacing) > 0.35:
                break
            run.append(following)
        if best is None or len(run) > len(best[0]):
            best = (run, spacing)
    if best and len(best[0]) >= 2:
        return best[0]
    return []


def build_recipe(
    detail: dict, cuts: list[float], slug: str, kind: str, source_url: str
) -> dict:
    duration_ms = int(detail.get("templateDuration") or 0)
    duration_us = duration_ms * 1000
    segments = int(detail.get("segmentAmount") or 0)
    width = int(detail.get("videoWidth") or 720)
    height = int(detail.get("videoHeight") or 1280)
    author = detail.get("author")
    author_name = author.get("name", "") if isinstance(author, dict) else str(author or "")

    # An even, sizeable segment count with enough length is usually a
    # grid-first trend. Where the preview's cuts fall tells us exactly when
    # the grid hands over to the solo sequence.
    grid = segments >= 6 and segments % 2 == 0 and duration_ms >= 8000
    run = regular_sequence_start(cuts, duration_ms / 1000)
    limit = segments // 2 if grid else segments
    count = min((len(run) + 1) if run else limit, limit, 9)
    count = max(count, 2)

    materials = [
        {
            "id": f"p{i}",
            "kind": kind,
            "placeholder": True,
            "label": f"Media {i}",
        }
        for i in range(1, count + 1)
    ]
    ids = [item["id"] for item in materials]

    blocks: list[dict] = []
    if grid:
        # The tail of a detected cut run is the steady "one subject at a
        # time" part; an earlier cut can be a grid transition on the same
        # beat, which would start the solos too soon.
        internal = run[-(count - 1):] if run else []
        solo_start = int(internal[0] * 1_000_000) if internal else duration_us // 2
        blocks.append({
            "kind": "grid",
            "materials": ids,
            "startUs": 0,
            "durationUs": solo_start,
            "columns": 2,
            "segments": 2,
            "pushIn": 0.06,
            "transitionIn": {"id": VISIBLE_TRANSITIONS[4], "duration": 0.45},
        })
        solo_length = (duration_us - solo_start) // count
    else:
        solo_start = 0
        solo_length = duration_us // count

    blocks.append({
        "kind": "sequence",
        "materials": ids,
        "startUs": solo_start,
        "durationUs": solo_length,
        "transitions": [
            {"id": VISIBLE_TRANSITIONS[i % len(VISIBLE_TRANSITIONS)], "duration": 0.45}
            for i in range(count)
        ],
    })

    return {
        "id": f"capcut-{slug}",
        "name": str(detail.get("title") or slug),
        "description": "Generated from the public template page; review before shipping.",
        "canvasWidth": width,
        "canvasHeight": height,
        "fps": 30,
        "author": author_name,
        "sourceUrl": source_url or detail.get("shareUrl") or "",
        "previewAsset": f"{slug}_preview.mp4",
        "thumbAsset": f"{slug}_cover.jpg",
        "audioAsset": f"{slug}_audio.m4a",
        "materials": materials,
        "blocks": blocks,
        "_analysis": {
            "templateId": str(detail.get("templateId") or ""),
            "publishedSegments": segments,
            "detectedCuts": [round(cut, 2) for cut in cuts[:20]],
            "gridAssumed": grid,
        },
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("url", nargs="?", help="CapCut template share link")
    parser.add_argument("--html", help="Read a saved share page instead of fetching")
    parser.add_argument(
        "--assets",
        default=str(Path(__file__).resolve().parent.parent / "app/src/main/assets/templates"),
        help="Directory to write assets into",
    )
    parser.add_argument("--kind", default="image", choices=["image", "video"])
    parser.add_argument("--write", action="store_true", help="Write assets and the recipe file")
    parser.add_argument("--dry-run", action="store_true", help="Only print the recipe")
    args = parser.parse_args()

    if not args.url and not args.html:
        parser.error("provide a share link or --html")

    html = Path(args.html).read_text(encoding="utf-8", errors="replace") if args.html \
        else fetch_html(args.url)
    detail = template_detail(html)

    ffmpeg = shutil.which("ffmpeg") or ""
    assets = Path(args.assets)
    slug = slugify(str(detail.get("title") or "capcut-template"))

    preview = assets / f"{slug}_preview.mp4"
    cover = assets / f"{slug}_cover.jpg"
    audio = assets / f"{slug}_audio.m4a"
    cuts: list[float] = []

    if args.write:
        assets.mkdir(parents=True, exist_ok=True)
        if detail.get("videoUrl"):
            download(detail["videoUrl"], preview)
            cuts = scene_cuts(ffmpeg, preview)
            if ffmpeg and preview.exists():
                subprocess.run(
                    [ffmpeg, "-y", "-hide_banner", "-loglevel", "error", "-i",
                     str(preview), "-vn", "-c:a", "copy", str(audio)],
                    check=False,
                )
        if detail.get("coverUrl"):
            download(detail["coverUrl"], cover)

    recipe = build_recipe(detail, cuts, slug, args.kind, args.url or "")

    if args.write:
        output = assets / f"{slug}.recipe.json"
        output.write_text(json.dumps(recipe, indent=2, ensure_ascii=False), encoding="utf-8")
        print(f"Wrote {output}")
    else:
        print(json.dumps(recipe, indent=2, ensure_ascii=False))

    print(
        f"\n{recipe['name']}: {recipe['author']}, "
        f"{recipe['canvasWidth']}x{recipe['canvasHeight']}, "
        f"{duration_text(detail)}, {detail.get('segmentAmount')} segments, "
        f"{len(cuts)} cuts detected, grid={recipe['_analysis']['gridAssumed']}",
        file=sys.stderr,
    )
    print("Review the generated blocks against the official preview before shipping.", file=sys.stderr)
    return 0


def duration_text(detail: dict) -> str:
    ms = int(detail.get("templateDuration") or 0)
    return f"{ms / 1000:.1f}s"


if __name__ == "__main__":
    raise SystemExit(main())
