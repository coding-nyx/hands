# Bundled Studio typography and symbols

Geist and Geist Mono use the exact supplied TTF files, unmodified. Android resource
filenames are `res/font/geist.ttf` and `res/font/geist_mono.ttf`; font name tables
are unchanged. Compose explicitly selects the variable `wght` axis at 400, 500,
600 and 700. Both SIL OFL 1.1 notices ship in `assets/licenses/`.

- Geist SHA256: `39fb61a385b9bbac6ff86c03a948d32f6d5626cd993e4a7e1a62d73d3a54bc79`
- Geist Mono SHA256: `e8acfc9d5331733427582e4c906174dde5fe57af8f82cdaf906e80d729ff2b18`
- Both OFL notices SHA256: `1781d2806a07d91c4edf4740b88449fab7d0eadad53f7c351b94cd4d4eb8c00f`

Material Symbols Outlined is an Apache-2.0 source dependency vendored from
[Google's material-design-icons repository](https://github.com/google/material-design-icons).
`material-symbols-source.json` retains each official SVG (`upstream` path) and its Git blob
SHA. All glyphs are optical size 24, weight 400, FILL 0; mic, error and check-circle
additionally include FILL=1 variants. No new icon geometry is designed here.

`python3 core-design/tools/build_symbols.py` writes the SVG path data into
`src/main/java/app/hermes/companion/design/SymbolPaths.kt`, without runtime network access
or third-party Python packages. `MaterialSymbol` draws each path as a cached `ImageVector`
with non-zero fill, so outlined glyphs keep their hollow interiors (the earlier TrueType
packaging drew several of them solid). Glyph semantics belong to parent controls. The
Apache-2.0 notice ships as `assets/licenses/Apache-2.0-MaterialSymbols.txt`.

The launcher icons (`app/.../ic_launcher_*`, `hands-app/.../ic_hands_*`) use Material Symbols
Rounded `chat_bubble` and `touch_app` (FILL 1) on a cream tile, under the same licence. They are
kept out of `material-symbols-source.json` because that file is the list of in-app symbols.

| Glyph | Upstream path (google/material-design-icons) | Git blob SHA of the source SVG | Used in |
| --- | --- | --- | --- |
| `chat_bubble` FILL 1 | `symbols/web/chat_bubble/materialsymbolsrounded/chat_bubble_fill1_24px.svg` | `4fc41e385c4e48353960b0f65d8842d8d955b162` | Companion launcher and status-bar icon (the bubble path, verbatim) |
| `touch_app` FILL 1 | `symbols/web/touch_app/materialsymbolsrounded/touch_app_fill1_24px.svg` | `55af3668423b39de838c64822aa75a7666de98d4` | Hands launcher icon (hand path verbatim; the ripple is the same subpath with its first move written absolute so it can take its own colour) |

The blob SHAs are computed from the SVG copies saved when the icons were designed (2026-11-26);
the SVG paths were compared with the launcher XML to confirm they match. The eye cut-outs in
Companion's icon are not from the symbol: they are two rounded rectangles added in the bubble's
960-unit space.
