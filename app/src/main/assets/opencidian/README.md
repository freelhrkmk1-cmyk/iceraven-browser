# OpenCidian dataset (vendored)

Offline Chinese ↔ Vietnamese dictionary data used by the YX Chinese-learning
feature (long-press lookup, vocabulary notebook, flashcards).

## Pinned version

- **Release:** `data-2026-11-10-dc2df3f`
  (`https://github.com/OpenCidian/opencidian-data/releases/tag/data-2026-11-10-dc2df3f`)
- **Dataset version (from `meta.json`):** `2026-11-10+dc2df3f`
- **Built:** 2026-11-10T10:10:44.499Z, commit `dc2df3feb6ece6d6585c3492225c9bd31ebb96b0`
- **Contents:** 125,397 entries, 14,534 characters, 2 corrections

## Files

| File | Size | Contents |
| --- | --- | --- |
| `entries.jsonl.gz` | 11,958,262 B | One JSON object per line: simplified, traditional, pinyin (tone marks + numbers), Hán Việt readings per character, Vietnamese senses (CVDICT), English senses (CC-CEDICT), HSK 2.0 / 3.0 levels |
| `chars.jsonl.gz` | 606,822 B | One JSON object per line: Hán Việt readings, pinyin, English gloss, stroke count, radical, decomposition, etymology |
| `meta.json` | 3,637 B | Version, licence, full source list with pinned versions and checksums |
| `SHA256SUMS` | 240 B | SHA-256 checksums of the files above (verified on vendoring: all OK) |

## Licence and attribution

The dataset is **CC BY-SA 4.0** (`https://creativecommons.org/licenses/by-sa/4.0/`).
The full attribution line (from `meta.json`) is:

> OpenCidian by Perxel (github.com/OpenCidian), built from CC-CEDICT, published
> by MDBG; CEDICT © 1997, 1998 Paul Andrew Denisowski; CVDICT by Phong Phan;
> Unicode Han Database (Unihan), © Unicode, Inc.; Make Me a Hanzi by Shaunak
> Kishore (dictionary.txt, derived from Unihan and CJKlib); Complete HSK
> Vocabulary by Yanis Zafirópulos (drkameleon); Thiều Chửu, Hán Việt tự điển
> (1942); digital edition proofread by Đặng Thế Kiệt, Lê Văn Đặng, Nguyễn Hữu
> Vinh; file by Phan Cát Tú (catusf/tudien, CC0)

Upstream sources (pinned in `meta.json`):

| Source | Gives | Licence |
| --- | --- | --- |
| CC-CEDICT (2026-11-09) | words, pinyin, English, classifiers | CC BY-SA 4.0 |
| CVDICT (main@c379d909, 2025-02-09) | Vietnamese meanings | CC BY-SA 4.0 |
| Unihan (Unicode 18.0.0) | Hán Việt fallback, strokes, variants | Unicode-3.0 |
| Make Me a Hanzi (dictionary.txt, master@bddc96d4) | breakdown, radical, meaning/sound parts | LGPL-3.0-or-later |
| Complete HSK Vocabulary (main@7ac65bf1) | HSK 2.0 and 3.0 levels | MIT |
| Thiều Chửu, Hán Việt tự điển (via catusf/tudien, master@a7dd918e) | Hán Việt readings (first choice) | CC0-1.0 |

## How YX uses it

- The files are read **lazily**: nothing is loaded at app startup. The index is
  built on the first lookup only (see
  `org.mozilla.fenix.chinese.OpenCidianDictionary`).
- `entries.jsonl.gz` is decompressed once into the app cache directory
  (`cacheDir/opencidian/entries.jsonl`) and indexed by byte offset, so a lookup
  reads a single line instead of keeping all 125,397 entries in memory.
- `chars.jsonl.gz` is only parsed if a looked-up character has no word entry.
- The dataset is data, not code: no upstream code is vendored or executed.
- To update: download the newer `data-<date>-<commit>` release assets from
  `https://github.com/OpenCidian/opencidian-data/releases`, verify with
  `SHA256SUMS`, replace the files here, and update the pinned version above
  (and `OpenCidianDictionary.DATASET_VERSION`).
