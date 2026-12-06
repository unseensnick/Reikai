# Translation rework

## Goal

Translation that is easy to set up and control, with the engines, actions and reader features Tsundoku and IReader offer (where they actually work), and translation of manga pages, including pages where a scanlation left the original text under the English.

## Why

A comparison against Tsundoku and IReader found gaps: more engines, a model list, request timeout and parallel chapters, a source language choice, cleanup presets, a bilingual view, per-chapter and library actions, and tag translation. The settings are spread over seven places and nested under the novel reader. Manga chapters are not translated at all. Adding all of this on the current shape would repeat the drift the review rounds kept finding, so the foundation changes first.

## Approach

Six phases, in order. Each phase lands with tests checked by mutation, its CHANGELOG entry and the subsystem doc.

**Phase 0, the foundation.**

- 0a: every setting that changes an answer lives in one snapshot (`TranslationSettings`), and the job key, the unit cache key and the change signal are all derived from it, rather than three lists kept by hand.
- 0b: translations are deleted by file, never by folder. A chapter's delete removes its own files (one per target language) and removes the novel folder only once it is empty; two novels with one title from one source share that folder. "Forget this novel" deletes its chapters' files and renews its epoch, so its cached units go unused.
- 0c: glossary restore matches at word edges when the target language spaces its words.
- 0d: each engine declares what it is (needs a key, lists models, takes context, reads images, runs on the device) and brings its own settings items, so the settings screen holds no per-engine branch.
- 0e: the translation status and the reader line are content-neutral, so manga shows the same line.

**Phase 1, settings.** A Translation row on the main Settings list (the link under Novel reader goes), the page grouped as Basics, Engine, Quality, Speed, Automatic and Storage, and a Translation tab in the reader sheet, whose tab row scrolls.

**Phase 2, engines and requests.** Claude, Google free and Custom HTTP (plain text only: no tags, glossary or learned names); a model list for presets that serve `/models`; a backup engine that runs as its own job and is named in the reader line; a request timeout; a context slider (0 to 10 paragraphs, source and translated); several chapters translated at once by the background queue. HuggingFace and Gemini Nano are spiked first (Nano in a separate test app on a supporting phone) and dropped if they do not work.

**Phase 3, actions (landed).** On the details page, Translate downloaded, and Translate, Translate again and Delete translation for selected chapters, in the selection overflow. In the library, Translate for selected novels (downloaded chapters, plus an opt-in for the rest with a cost warning) and a Translated chapters box in the delete dialog. All go through `TranslationActions`, with the ask before a billing engine queues more than 50 chapters.

**Phase 4, reader and text (landed).** A source language, global with a per-novel override on the novel's Translation page; cleanup preset rules in Find and replace; a bilingual view stacked on every screen, which read aloud skips; Translate on selected text in both reading modes; translated tags in Translate details for manga and novels.

**Phase 5, manga pages (spiked, build not started).** One pipeline does two jobs: translate a raw page, and clean a scanlated page whose English was lettered over the original text without erasing it, optionally fixing broken English. It touches only the lettering: it erases text pixels and letters the English back, and never redraws an outline, reshapes a bubble or repaints art beyond the erased pixels (owner ruling). Steps:

1. A vision model lists the page's text regions: a box, whether the region holds the original language, and its English (a translation on a raw page, the English already lettered on an overlaid one). Each region's English is then read again from a full-resolution crop, since the whole page shrunk to the model's size blurs tangled lettering into wrong words.
2. A text detector (PaddleOCR's PP-OCRv5 mobile, Apache-2.0) marks where the lettering is, and SAM 2.1 tiny (Apache-2.0), given a point on the bubble's blank paper, cuts out the bubble's exact shape. Inside a bubble everything but paper is erased, kept inside the outline, while ink that joins the outline and is not text (a joined bubble's dividing line) stays; a caption on art loses the box around all its lettering, both languages, which the close-up read gives since a scanlator's English often runs well past the original, plus every detected text line lying mostly inside that box.
3. An inpainting model (LaMa) fills the erased pixels from what surrounds them.
4. The English is lettered back. In a bubble each line takes the bubble's width at its own height; sizes are capped near the page's typical bubble size; lines side by side (two name plates) share one size; a caption on art gets a white outline.

The processed page replaces the page image before the high quality renderer decodes it, so wide pages, crop and colour filters keep working, and Show original swaps one page back. Each series' switch, prompt and source language live in a manga translation settings table.

## Key files

- `app/src/main/java/reikai/novel/translate/ChapterTranslator.kt`: `ChapterJobSpec`, `jobKey`, `unitKey`.
- `app/src/main/java/reikai/novel/translate/ChapterTranslationService.kt`: `plan`, `changes`, `engineChanges`.
- `app/src/main/java/reikai/novel/translate/TranslationStorage.kt`, `TranslationFolder.kt`: the storage owner and the folder copy.
- `app/src/main/java/reikai/novel/translate/GlossarySwap.kt`: `restore`.
- `app/src/main/java/reikai/presentation/translate/SettingsTranslationScreen.kt`: `engineGroup`.
- `app/src/main/java/reikai/presentation/reader/ReaderTranslationLine.kt`: the reader line.
- `app/src/main/java/eu/kanade/tachiyomi/ui/reader/viewer/webgpu/WebGpuViewer.kt`: `decodeReaderPage`, where a manga page's image would be replaced.

## Open questions

Phases 0 to 4 have none. Phase 5 has three, all blocking its build:

1. **Where the vision model runs by default.** The model that worked needs a 32 GB GPU through LM Studio, and no phone-sized model read the pages well. Options: a cloud vision model on the user's own key, LM Studio, or both. Of the cloud models tested, Claude Sonnet 5.5 read about as well as Qwen3-VL 32B in 6 to 11 s a page, and better on the raw page; GPT-5.5 and Claude Opus 5.5 invented words on a degraded page, and Gemini went untested: a free key allows 20 Flash requests a day and no Pro, about two pages with the close-up read. Recommended: a cloud model on the user's key by default, Sonnet first, with LM Studio as an option, so most users need no server.
2. **The models on a phone.** Measured with ONNX Runtime 1.32 on a Galaxy A22 (3.7 GB, 8 cores): text detector 0.6 s a page, SAM 2.1 tiny's image step 4.2 s compressed (int8) or 6.9 s full, its bubble step 0.14 s a bubble, LaMa 13.7 s per 512 px patch, with a peak of about 1.2 GB over the app's own 0.4 GB. A 2-core, 2 GB emulator ran it all but made Android kill background apps to make room. A page of bubbles only, which LaMa never touches, takes about 5 s; a caption on art adds about 14 s. NNAPI (the GPU or AI chip) gained nothing, since most of the work fell back to the CPU, and XNNPACK ran out of memory, so the plain CPU path stays; memory also built up across sessions in one process. MI-GAN (MIT, 28 MB) fills a whole page in 1.8 s against LaMa's 13.7 s per patch, but its fills were visibly worse on the test pages (a colour blotch, a pale band along a bubble edge). ONNX Runtime 1.32 carries a telemetry channel an app build must switch off. Making MI-GAN match LaMa took routing: bubble paper filled from itself, smooth backgrounds split by colour, MI-GAN for the rest, and LaMa for any hole an outline crosses or two backgrounds meet in. That came within a few hundred pixels of LaMa on clean pages, but every page still kept a LaMa hole, so the saving is small. Fewer LaMa patches did work: erased bubble paper filled from the bubble's own paper first, and the thin strip along an outline by classic inpainting (OpenCV's Telea), leave LaMa 1 to 3 patches a page instead of 3 to 8, with the same output. The A22 then needs about 20 s for a page with one caption on art and 5 s for one of bubbles only. Quantised LaMa was faster (int8 8.4 s a patch) but every version tried came out grey, washed or speckled, and the thread count moved a patch only from 14.3 s (2 threads) to 12.7 s (8). Recommended: clean a chapter in the background ahead of reading, one model loaded at a time, the compressed SAM, and LaMa on the fewest patches; MI-GAN stays a candidate.
3. **Fixing broken English.** Options: always keep the scanlator's wording, or rewrite it when the model judges it poor. Recommended: keep it by default, with a per-series switch to rewrite.

Settled for Phases 0 to 4: the old link is removed; parallel means several chapters, each still in reading order; manga's per-series settings get their own table; Gemini Nano is spiked in a separate app.

## Decisions & tradeoffs

- Not taken: SYSTRAN; IReader's silent engine fallback (it hides which engine answered and would store one engine's text under another's key); Tsundoku's chunk-level parallelism setting, which nothing reads.
- From a contributor's fork, only the word-edge glossary restore is taken; its kernel flattens formatting and its schema collides with ours.
- Custom HTTP sends plain text, since an arbitrary service's handling of tags is unknown.
- The Phase 5 spike (2026-12-06) used a raw Japanese chapter, a scanlation with Chinese left in, two pages of The Top Assassin in Another World chapter 155 (Manganato) with English over Japanese, a copy of one with the English lettered again in bold over the Japanese, and a degraded copy (double print, blur, heavy JPEG).
- Vision model: Qwen3-VL 32B Instruct found every region with tight boxes in 1 to 10 s a page on a 5090. Qwen3-VL 30B-A3B was faster but misplaced boxes and took the wrong bubble's English; Gemma 4 31B was right but slow (about 55 s) with loose boxes; Qwen 3.6 35B, a reasoning model, looped until it ran out of tokens; Gemma 4 E4B placed 3 of 10 boxes. In the cloud, on the same two reads: Claude Sonnet 5.5 read every overlaid page's English right but for one bubble it never listed, and translated the raw page more naturally than Qwen; GPT-5.5 invented sentences on a degraded page and its loose boxes on the raw page erased art; Claude Opus 5.5 invented a word; Claude Haiku 5.5 and GPT-5.4 mini broke up a degraded page; Gemini Flash and Pro were refused on the key tried, a free one. A region the model never lists keeps its lettering, even in a bubble joined to a listed one: the bubble is split into its round parts (cores of its inside, every pixel to the nearest) and each region wipes only the parts its boxes fall in.
- Not taken: manga-image-translator. It is a 23 GB Python server (CPU only on a 5090, since its torch lacks that GPU), its text fit is poor, and on an overlaid page it takes the English for an existing translation and fails, so it needs self-hosting and still misses the main case.
- Not taken as a reader: ML Kit text recognition. It boxes text tightly in 0.3 to 1 s on a device but misreads kanji, splits bubbles into columns and missed a stylised sound effect; at most a fallback box finder.
- Dropped after the spike: pixel rules that find a bubble by flood fill, wipe its whole inside and redraw its outline. Each round fixed one page and broke another, and redrawing outlines alters the artist's page.
- Not taken: comic-text-detector (GPL-3.0, idle since 2023), replaced by PP-OCRv5; MobileSAM, whose shapes leaked into a white page gutter where SAM 2.1 tiny's did not; SAM 3, under Meta's own licence rather than Apache-2.0. A point on the bubble's paper beats a box as SAM's prompt, since a box over dense lettering returns the text block. MI-GAN (MIT, built for phones) is still to be compared with LaMa.
- Erased bubble paper is filled from the bubble's own untouched paper, blended smooth, not by LaMa, which draws faint strokes into a large blank patch; LaMa fills art only. The fill runs before LaMa, so LaMa never reads the erased lettering as context, and paper too deep in an erased block for the blend stays with LaMa: a flat median there painted white wherever a bubble's shape had leaked onto art. A strip piece touching a caption's hole also stays with LaMa, which carries the outline through it. Two lines stacked in one bubble (a name over an age) split it straight across and centre on its full width; two lobes of a joined bubble split by nearest text.
- Known faults left at the end of the spike: on a degraded scan, residue of a ghosted double print beside a caption, where a ghost stroke touches a bubble's outline from inside (pixel rules cannot tell it from an art line touching the outline: a skeleton spur rule removed it but also cut art lines, so it was not taken); an outline stretch that overprinted lettering covers goes with the lettering. The close-up read is trusted for its box only: on a degraded crop its English once invented a sentence.
- From Koharu (Apache-2.0 / MIT code), the ideas taken are the tiered erase and the page-wide text size; its models' licences are unstated, so none are used.
