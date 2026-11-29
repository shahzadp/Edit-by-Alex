# Template curation tools

## `curate_template.py`

Turns a public CapCut template link into a starter **recipe** for the app.
CapCut exposes the cover, preview video and metadata on the share page, but
not the private draft with its keyframes, so the generated structure is a
starting point — always review it against the official preview.

```powershell
# Fetch the link, download its assets and write a recipe
python tools/curate_template.py "https://www.capcut.com/tv2/XXXX/" --write

# Print the recipe only (no downloads)
python tools/curate_template.py "https://www.capcut.com/tv2/XXXX/" --dry-run

# Work from a saved share page (no network)
python tools/curate_template.py --html saved.html --dry-run
```

Files are written to `app/src/main/assets/templates/`. Override with
`--assets <dir>`. The script needs Python 3.9+ and `ffmpeg`/`ffprobe` on PATH;
it installs nothing.

It reads the title, author, canvas, duration and segment count from the page,
downloads the cover and preview, extracts the preview's audio, detects scene
cuts with ffmpeg, and infers where the grid hands over to the solo sequence.
The output uses the recipe format below.

## Recipe format

Templates with a `blocks` array are compiled by `RecipeCompiler` into the
low-level `TemplateSpec`. Old hand-authored specs with `tracks` still load
unchanged. Available blocks:

| `kind` | Purpose | Key fields |
|---|---|---|
| `grid` | N pictures baked into one grid clip | `materials`, `durationUs`, `columns`, `segments`, `pushIn`, `transitionIn` |
| `sequence` | pictures one after another | `materials`, `startUs`, `durationUs` (per clip), `transitions` |
| `text` | a title | `text`, `startUs`, `durationUs` |
| `audio` | bundled soundtrack | `asset` |

Transitions use engine package IDs, e.g. `capcraft.fade-white`,
`capcraft.split`, `concat.diamond` (`capcraft.diamond`),
`concat.light-leak-flash`, `concat.glitch-warp`.
