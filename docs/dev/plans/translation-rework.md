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

**Phase 5, manga pages.** A spike compares a self-hosted translation server that repaints under the text, a vision AI model and on-device text recognition, on real problem chapters. The translated or cleaned page replaces the page image before the high quality renderer decodes it, so wide pages, crop and colour filters keep working, and Show original swaps one page back. Each series' switch, prompt and source language live in a manga translation settings table. The build plan for this phase is written from the spike's results.

## Key files

- `app/src/main/java/reikai/novel/translate/ChapterTranslator.kt`: `ChapterJobSpec`, `jobKey`, `unitKey`.
- `app/src/main/java/reikai/novel/translate/ChapterTranslationService.kt`: `plan`, `changes`, `engineChanges`.
- `app/src/main/java/reikai/novel/translate/TranslationStorage.kt`, `TranslationFolder.kt`: the storage owner and the folder copy.
- `app/src/main/java/reikai/novel/translate/GlossarySwap.kt`: `restore`.
- `app/src/main/java/reikai/presentation/translate/SettingsTranslationScreen.kt`: `engineGroup`.
- `app/src/main/java/reikai/presentation/reader/ReaderTranslationLine.kt`: the reader line.
- `app/src/main/java/eu/kanade/tachiyomi/ui/reader/viewer/webgpu/WebGpuViewer.kt`: `decodeReaderPage`, where a manga page's image would be replaced.

## Open questions

None open. Settled: the old link is removed; parallel means several chapters, each still in reading order; manga's per-series settings get their own table; Gemini Nano is spiked in a separate app.

## Decisions & tradeoffs

- Not taken: SYSTRAN; IReader's silent engine fallback (it hides which engine answered and would store one engine's text under another's key); Tsundoku's chunk-level parallelism setting, which nothing reads.
- From a contributor's fork, only the word-edge glossary restore is taken; its kernel flattens formatting and its schema collides with ours.
- Custom HTTP sends plain text, since an arbitrary service's handling of tags is unknown.
