# Translation stability and the next batch

## Goal

Make translation behave the same way wherever it is asked about: the settings screen, the queue, both readers and the library should agree on whether a chapter can be translated, whether it costs money, and what state it is in. Alongside that, finish the roadmap's "Next batch": the local volumes choices, manga page quality, the translation audit leftovers, and page pipeline speed and memory on low-end phones.

## Why

The audit's leftover findings are symptoms of five design flaws. Each flaw is a fact decided in several places with nothing binding the copies, so they drift:

1. **No resolved setup.** Engine and page-reader facts are worked out again at each call site. `EngineSelection.pageReader()` returns null both for "the phone reads" and for "the picked engine is not set up". With the page reader set to Same as text engine and DeepL as the text engine, the plan says no engine, while settings shows Check readings and the model download fetches the check models. Check readings applicability is decided four ways. `runsLocally` drives both the qwen sampling fields and whether the phone leads page reading. `translateMangaPages` is both the manga series default and "manga translation is offered at all", while novels are always offered. Browse titles check for a free engine once per batch, then call `inUse()` again for each language group.
2. **No single replan signal.** The manga reader fixes `paid` when it plans a chapter and replans only on `changes` and the models state, so a key typed mid-read lets a run in flight keep paying. Neither reader reacts to the master switch going from off to on.
3. **Chapter state is decided by each component.** A reader cannot see that the queue was asked for a chapter, and never replans when the queue finishes one. Merged manga counts a chapter as on the device if any copy is, but the run checks only the picked copy and drops it silently. Manga maps a settings change to Failed where novels retry.
4. **Storage writes outside the session.** Manga page writes bypass `TranslationStorage`'s session with no key check, so a late write from an old run deletes the new page and a write after Clear translations survives the clear. Fully cached units are never filed in the folder. The series epoch is written to the database, then the folder, and the folder is mended only when empty. Repository change signals fire inside transactions. `TranslatedSeries` is built at nine sites.
5. **Model resources have no single owner.** ONNX sessions are opened three ways and closed by four copies; `Onnx.opening` closes only on `Exception` and `ReadingCheck.openIf` swallows an `Error`. The model download renames its file with no cancel check while Delete waits only for WorkManager's cancelled state. An ML Kit or Gemini Nano download failure only logs, so chapters wait on Downloading for good.

## Approach

The rework gives each fact one owner, in the order its readers depend on it.

**Storage first (R3).** It touches durable data and nothing else depends on it. A manga page is written through the run's `TranslationStorage` session, which drops it after Clear translations and, under the folder lock, unless its decision is still the chapter's latest plan (plans are stamped before they read the settings, so the latest begun wins); a refused page counts as not done. Units waiting to be filed are always filed. A series row carries a folder-behind mark: set before the database's epochs change, cleared once the folder holds them, so while it is set the database wins and the folder is written again; while it is clear the folder wins key by key, since epochs are random and neither side is "newer", and each side takes the keys only the other holds. The migration sets the mark on every existing series, since the old code made the folder a copy that could only lag. Repositories emit their change signals after commit (`afterCommit`, beside the `afterRollback` `SqlDelightTransactions` already uses). `TranslatedSeries.manga` and `.novel` build a series' identity for every site.

**Model availability (R4).** `PagePipeline.sessions` already opens and closes sessions in a `finally`; it becomes the only way a reader gets a session, `Onnx.opening`, `OpenSessions` and the four close copies go, and `openIf` rethrows an `Error`. The one-model-at-a-time `work` lock stays. `ModelDownloader` holds a lock per file across the write and the rename that `deleteAll` also takes, checks for cancel before the rename, and stops at the model's size. ML Kit and Nano get the availability state page models already have (`PageModelsState`), with Failed, and a held chapter wakes on any change of the state it waits on.

**One setup (R1).** `TranslationPlanning.Global` already snapshots preferences and engines for every plan; it grows the derived facts instead of a new type beside it: the page reader as a sealed answer (the phone, an engine with whether it leads and whether Check readings is off, on or waiting for models, or unavailable with its reason), whether a type is offered, and the engines' charge and prompt facts. Per-series inputs (the source language that makes a page a cleaned scanlation, the series' Improve wording) stay arguments to one roles function, so billing is never a global field. It is exposed as a flow that builds no engine while translation is off and that callers wait on, never a placeholder value. Every current site reads it, and `pageReader()` stops being public. The spend gate reads the live setup at each part, not the plan-time `paid`. `runsLocally` is split into two named facts with today's values, so neither meaning changes by accident.

**One signal and one chapter state (R2).** The setup, the per-series changes and the finished-chapter changes form one flow that the queue's wake, both readers and the details and library verbs subscribe to; a reader replans only for a chapter it shows. A reader counts a chapter the queue holds as asked, read from the queue, so a reader tap still never becomes background permission to pay. One outcome rule in `TranslationRun` serves both queue subjects, with a settings change carried per part. One on-device-copy rule serves the merged manga listing and the run. One queued-message rule serves both snackbars.

The batch items sit around the rework: the local volumes step needs nothing from it, the tests that cannot fail come before any pixel or behaviour change, and the page pipeline steps come last because they touch the page image files the rework leaves alone.

## Key files

- `app/src/main/java/reikai/translate/TranslationPlanning.kt` (`Global`, `MangaGlobal`, `epochOf`)
- `app/src/main/java/reikai/translate/engine/TranslationEngines.kt` (`EngineSelection`, `pageReader`)
- `app/src/main/java/reikai/translate/engine/AiEngine.kt` (`runsLocally`, `samplingOf`, `chargesPerUse`)
- `app/src/main/java/reikai/translate/page/MangaPageTranslator.kt` (`plan`, `keep`, `sampleOf`, `PIPELINE_VERSION`)
- `app/src/main/java/reikai/translate/TranslationRun.kt` (`translate`, `work`)
- `app/src/main/java/reikai/translate/AskedChapters.kt`
- `app/src/main/java/reikai/translate/page/MangaQueueSubject.kt`, `app/src/main/java/reikai/translate/NovelQueueSubject.kt` (`toOutcome`)
- `app/src/main/java/reikai/presentation/reader/MangaReaderPages.kt` (`replan`, `statusOf`)
- `app/src/main/java/reikai/translate/TranslationFolder.kt` (`writePage`, `read`, `write`)
- `app/src/main/java/reikai/translate/SeriesTranslationSettings.kt` (`keepingEpochs`, `fill`)
- `app/src/main/java/reikai/translate/ChapterTranslator.kt` (`unfiled`, `unitKey`)
- `data/src/main/java/reikai/data/translate/TranslationRepositoriesImpl.kt`, `data/src/main/java/reikai/data/db/SqlDelightTransactions.kt`
- `app/src/main/java/reikai/translate/page/PagePipeline.kt` (`sessions`), `app/src/main/java/reikai/translate/page/free/Onnx.kt`, `app/src/main/java/reikai/translate/page/ReadingCheck.kt` (`openIf`)
- `app/src/main/java/reikai/translate/page/model/ModelDownloader.kt`, `app/src/main/java/reikai/translate/page/model/PageModels.kt`, `app/src/main/java/reikai/translate/page/model/PageModelWorker.kt`
- `app/src/main/java/reikai/translate/page/image/ShapeOps.kt` (`median`), `app/src/main/java/reikai/translate/page/image/TextBlocks.kt`, `app/src/main/java/reikai/translate/page/free/Sam.kt`, `app/src/main/java/reikai/translate/page/letter/Lettering.kt` (`floor`, `layout`), `app/src/main/java/reikai/translate/page/image/Raster.kt` (`Box`)
- `app/src/main/java/reikai/data/local/CombineLocalVolumes.kt` (`deleteVolumes`, `relist`, `removeManga`), `app/src/main/java/reikai/presentation/details/EntryVolumeViews.kt` (`VolumeHeader`)

## Decisions & tradeoffs

- **Local volumes (owner rulings).** Deleting every volume takes the series out of the library, through the existing remove path, since an empty listing reads the same as a failed one and the refresh refuses it. A volume collapses from its header and the state is kept for the screen, not stored. Volume actions stay in the ⋮ menu; no chip menu. A combined series keeps its own `details.json` and `ComicInfo.xml`, a member's stay with its volume, and Organize files sets a spent folder aside.
- **Manga is offered as novels are (owner ruling).** Translate manga pages becomes only the default for new manga series; a series switched on by hand keeps its Translate verbs and settings with it off, so neither type needs a named exception.
- **Other keeps the preset rule for sampling (owner ruling).** Other counts as the user's own server, so a qwen model there gets `top_k` and `repeat_penalty`; a hosted server behind Other may refuse them, which shows as an error. A "runs on my network" switch is added only if someone meets it; guessing from the address is out, since a Tailscale address or a proxy name would read as hosted.
- **Tall strips are measured first (owner ruling).** If a real strip fits on the A22 after step 7, nothing changes; if not, strips get a lower pixel cap first, and tiling the erase and fill comes only if strip quality is then poor.
- **Lettering parity is re-recorded** when step 9 changes lettering, rather than holding the lettering to the spike.
- **A folder that will not take an epoch (owner ruling).** The database keeps the new epoch and marks the folder behind, so Translate again still works and the old epoch cannot win back while the database holds the new one; refusing the renew was declined. Only losing the database (Clear database, a reinstall) brings the old epoch back, and then the old files are the only ones kept.
- **A page refused as stale counts as not done**, so the chapter is not marked finished by a run whose pages a later plan replaced; how the run then ends stays with step 6.
- **No new setup type.** `TranslationPlanning.Global` is extended, since it is already the one snapshot every plan reads.
- **Reader asks stay per reader.** The reader reads the queue's asks, not the reverse, so "spends only on a tap" keeps its meaning.
- **`unitKey` is not changed.** Changing it would orphan every paid file, which cannot be re-keyed without the source text.
- **The `work` lock stays.** One model's sessions at a time is what keeps a 4 GB phone alive.
- **Page-only changes are manga only by mechanism:** a novel chapter has no page images. The merged-copy fix is manga only because a novel's run fetches its text online when no copy is on the device.

## Steps

One session each unless noted. Mark a step done with its commit when it lands.

1. **Local volumes.** Done. Delete-all removes the series from the library; collapse on the volume header for details and the reader sheet; the dialog says when every volume is picked. Verify: a test that deleting every volume leaves the series out of the library for both types; device check on the A22.
2. **Tests that cannot fail.** Done. `LetteringParityTest` compares at least one page, and so do its siblings `PageEraseParityTest` and `PageFillParityTest`, which had the same hole; `PageFillTest` gets a case only bubble paper can fill (paper darker than the plain-paper cut); the queue's "failed during the last run" case is seeded with an earlier run's failure; the backup round trip uses distinct `learnNames` and `fixEnglish`, and a locked term that is not learned, on the wire as well as through the restore. Each verified by mutation.
3. **R3 storage** (two sessions, full data-loss treatment). Done. Page writes through the session with the key check, always file unfiled units, one identity, the folder-behind mark (migration 100) with folder-wins sync, and glossary signals after commit. Not fixed here: a backup restore holds a database transaction while it takes a series' folder lock, and a sync holds that lock while it writes the database, which can block each other on a single-writer driver (the shape predates this step). Verify: tests for a late old-key page write, a write after Clear translations, a crash between the epoch writes, and a carry rolled back emitting nothing.
4. **R4 model availability** (one to two sessions). Sessions only through `PagePipeline.sessions`, `openIf` rethrows `Error`, downloader lock, cancel check and size cap, ML Kit and Nano availability with Failed, held chapters wake on it. Verify: tests for an `Error` while opening, Delete during a finishing download, and a failed language model download waking its chapter.
5. **R1 one setup** (two to three sessions). Extend `Global`, move every site onto it, split `runsLocally`, the spend gate reads the live setup, browse titles call the engine they checked. Verify: one parameterized test over the reader choices (phone, same as a text engine that reads images, same as one that does not, own engine, own engine not set up) that settings, the model download, the ask dialog and the plan all agree.
6. **R2 one signal and chapter state** (three to four sessions). One replan flow, readers read the queue's asks, one outcome rule, one on-device-copy rule, one queued message. `ReaderViewModel` changes stay inside `// RK` islands. Verify: a key typed mid-read stops a paid run; turning translation on reaches an open reader; a chapter the queue finishes shows in an open reader; a merged manga chapter on the device only as another copy is translated.
7. **Pixel-identical speedups.** A running median, box-local group masks built from `Components.pixelsOf`, SAM keeps only the winning mask, `Box` grow and union helpers with the clamp bound per call site. Verify: the parity tests and `ShapeOpsTest` green; time on the A22 on a release-type build.
8. **Tall strips, measure first.** Heap on the A22 with a real strip at the decode cap, then lower the cap for strips if it does not fit, and tile only if strip quality is then poor. Raise `PIPELINE_VERSION` if strip pixels change.
9. **Page quality.** Lettering judges every row of a line, and `floor` uses the shape's own area before today's fallback; find which drop removes small sound effects and fix that one; the sound-effect wording goes into the manga units path; measure a romaji check on the proxy dumps before building it; raise `PIPELINE_VERSION`; four A22 runs of the reading vote. Re-record lettering parity.
10. **What a user meets, the rest.** Custom HTTP requests go through a client without the logging interceptor; glossary writes serialised; the glossary and prompt editors save an id so rotation keeps them; prompt delete asks first, and deleting Improve's prompt sets it back to the built-in wording; a deleted learned name stays deleted (migration 101, only the user's delete marks it, `putTerm` clears it, carried in backups; full data-loss treatment). The remaining open low findings are listed in the memories repo, `handoff/translation-audit/findings.md`, triaged against this tree before this plan.

Next: step 4.
