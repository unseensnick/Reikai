# Novel translation

## Goal

Read a novel in your own language: chapters, chapter titles, and the titles and descriptions in browse and on the details page, translated on the device for free with Google's ML Kit, or through an engine of your choice. A translated chapter can be read aloud, exported as an EPUB (translated, original, or both), and prepared while it downloads.

## Why

Requested in unseensnick/Reikai#107 and unseensnick/Reikai#86, the second asking for saved prompts and a name list the AI keeps itself. Tsundoku ships translation on the same Mihon base, so it is ported rather than written again (owner ruling), with its defects fixed on the way in and Reikai's asks built on top.

## Approach

### What is ported from Tsundoku

From tsundoku `d73638cd0`, Apache-2.0, re-typed from Injekt to Metro and from Tsundoku's novels-as-manga onto Reikai's novel engine (`NovelSource`, `NovelChapterTextLoader`):

- **The engine contract**: `TranslationEngine` (id, name, needs a key, rate limited, offline, languages, `translate(texts, from, to)`, `isConfigured`) and `TranslationResult` with its `ErrorCode` list, from `domain/.../translation/model/TranslationEngine.kt`.
- **The engines**: LibreTranslate, DeepL, Google Cloud Translation and Gemini as they are, and the OpenAI, DeepSeek, NVIDIA NIM and Ollama engines folded into one OpenAI-compatible engine with a preset per provider (base URL, default model), since the four are near-copies of one request and the duplicate check rejects the clones.
- **The prompt defaults**: `TranslationPromptDefaults` (`{SOURCE_LANG}`, `{TARGET_LANG}`, `{TEXT}`) becomes the built-in Translate prompt.
- **The queue**: `TranslationService`'s priority queue (manual read first, then read-ahead, download, batch), pause and resume, the queue saved across restarts (`TranslationStore`), the delay between requests (`rateLimitDelayMs`), chunking by paragraph count (`translationChunkSize`), two retries per chunk, resume from the last finished chunk, and contextual anchoring (the previous chunk's original and translation sent as context to an AI engine, `contextualAnchoringEnabled`, with its echo stripped by `stripContextLeakage`). `TranslationJob` runs it as a foreground WorkManager job with a progress notification.
- **The screens**: the settings screen (`SettingsTranslationScreen`), the queue list (`TranslationQueueContent`), the reader's language picker (`TranslationLanguageSelectDialog`) and the details page's translate dialog (`TranslateMangaDetailsDialog`), each rebuilt on Reikai's route and ViewModel conventions.
- **Where to start reading Tsundoku**: `TranslationService`'s `translateDocument`, `pollHighestPriority` and `buildContextualAnchoringPrompt`, then `TranslationJob`, `TranslationStore`, the `engine/` package and `TranslationPreferences`.
- **Key storage**: Tsundoku's `secret()` keys, backed up only with sensitive settings, map onto `Preference.privateKey`, the rule tracker logins use (`TrackPreferences`), so a backup carries them only when Private settings is ticked.

### What is fixed on the way in

- **One path to an engine.** Tsundoku's reader translates a whole chapter in one unchunked call (`translateChapterContent`) while the queue chunks (`translateDocument`). Here the reader enqueues its chapter at manual-read priority and waits on the queue, so every surface runs the chunked path.
- **The cache key.** Tsundoku names a stored chapter by chapter name and URL hash under the target language only, and serves any stored file whatever engine made it (`TranslatedChapterRepositoryImpl`, `TranslationCachePolicy`). The unit cache below keys on engine, model, prompt, source and target language.
- **No engine that cannot be picked.** HuggingFace and SYSTRAN share id 5 there, so SYSTRAN is never selected; neither is taken (Not taken below).
- **No hard-coded model, one request per batch.** Tsundoku's OpenAI engine fixes `gpt-3.5-turbo` and makes one HTTP call per text; here the model is a setting and a batch is one request (Engines below).
- **One HTTP layer.** Each Tsundoku engine maps status codes and retries on its own; here one status-to-error mapping and one retry rule serve every engine.
- **The foreground job's time limit.** A `dataSync` foreground service is stopped after about six hours a day on Android 15, so the job handles `onTimeout` by saving the queue and stopping.

### What Reikai adds

Saved prompts with a per-novel choice and a rewrite mode, a glossary with learned names, ML Kit on the device, a per-novel switch, a paragraph's original on long-press, read aloud in the target language, export modes, and browse titles. None of these is in Tsundoku.

### What the spikes measured

On a Galaxy Z Fold6 (Android 16) and an emulator, through instrumented spikes in the `spike/translation` worktree (`MlKitTranslateSpike`):

- **Download and size.** Korean, Japanese, Chinese and Indonesian models download in 3 to 5 s each and take about 40 MB apiece (200 MB with English). The library adds `libtranslate_jni.so` (16.4 MB, 7.2 MB compressed) and `liblanguage_id_l2c_jni.so` (1.0 MB) per ABI; native libraries are extracted at install (`useLegacyPackaging`), so arm64 grows by about 7.7 MB to download and 17 MB installed.
- **Speed.** An 8-paragraph Korean chapter takes 0.94 s paragraph by paragraph and 0.54 s with the paragraphs in flight together. 4,000 characters in one call returned complete in 1.2 s, linear in length.
- **No Play services needed.** With `com.google.android.gms` disabled, language identification, model download and translation all ran.
- **Plain text only.** Paragraphs joined by newlines came back as one line, every time. Inline markers (`<b>`, brackets, double square brackets, hash-wrapped numbers) came back mangled, and one wrapped word was dropped.
- **Names drift.** Plain translation spelled one Korean name three ways and one Japanese name two ways across eight sentences. Swapping the chosen spelling into the source first came back intact 21 of 24 times, and the 3 misses differed only in letter case.
- **Language identification.** Confidence 1.00 for Korean, Japanese, Chinese and English chapter text, 0.63 for Indonesian (still right); undetermined for a two-letter string.
- **Lifecycle.** A closed `Translator` throws `IllegalStateException`; another client for the same pair keeps working.

### The kernel: one way text reaches an engine

Tsundoku's `TranslationHtmlUtils` keeps pictures as placeholders and turns everything else into plain paragraphs rewrapped in `<p>`, so headings, lists, quotes, ruby and code lose their shape. Reikai's `TranslationSegments` replaces its extract and rebuild steps and feeds the ported chunker.

`TranslationSegments` cuts a chapter into the prose an engine translates and rebuilds it from the answers. A stretch of inline text between block edges, breaks, pictures, rules and blank lines is one unit; a stretch over 1,000 characters is cut into sentence groups by `TextSegments.sentences`, and the groups are joined back with a space, or with nothing for an unspaced target language (Japanese, Chinese, Thai, Lao, Khmer, Burmese). Formatting inside a stretch is flattened, since no engine can be trusted with a marker; a single wrapper around the whole stretch is kept. Letterless marks (a footnote's `<sup>1</sup>`, an empty anchor) never reach the engine and are put back after the text. Ruby readings are never sent and leave with their base text. `pre`, `code`, `style`, `script`, `textarea` and `noscript` are never sent; neither is text without letters. Units are deduplicated, and a stretch with any piece unanswered keeps its original whole.

Each rebuilt stretch is wrapped in `<span data-rk-src="N">`, N indexing the originals the chapter result carries, so either renderer can show a paragraph's original. Auto-split inserts its breaks inside the span and both sanitizers keep the attribute (`SourceMarkSurvivesPipelineSpike`).

**A plain-text chapter is translated as HTML.** Plain text skips the sanitizer and is escaped whole by `plainTextToHtml` after the pipeline, which would print a mark as text, and its auto-split starts a new paragraph inside a mark. So when a `.txt` chapter is translated, `prepare` ends by turning it into its escaped HTML form (one `<p>` per blank-line paragraph, hard wraps joined) and `finish` treats it as HTML. One kernel path serves both kinds; the visible cost is that auto-split's breaks in a translated `.txt` chapter are line breaks rather than new paragraphs.

Engines receive only `List<String>`, so no engine handles markup and no engine has a rule of its own about what to send. The ported chunker groups units by count, and contextual anchoring sends the previous chunk's units.

### The seam

`NovelContentPipeline.process` splits into `prepare` (title strip, normalize, extra spacing, regex rules) and `finish` (auto-split, lowercase, bare paragraphs, sanitize), with `process` kept as `finish(prepare())`. `NovelChapterTextLoader.load` runs `prepare`, hands the chapter to the queue and waits for its units, then runs `finish`, so a user's rules match the source language and auto-split counts the translation's words. Both renderers and read aloud take the result unchanged. Raw-HTML mode skips translation.

`load` returns its `NovelChapterText` with a translation status beside it: `Off`, `Translated(engine, from)`, or `Original(reason)` (engine failed, model downloading, language unknown). The reader caches `Off` and `Translated` as today; `Original` is shown with its reason and a Retry, and is not cached as final, so a failure cannot stick until a setting changes. `cacheIfCurrent` answers stored, stale or not cacheable, and `warmNeighbour`'s retry loop runs again only on stale, so an `Original` neighbour is warmed once rather than in a loop. A finished model download reloads every chapter in the window that showed `Original(downloading)`, through the same generation bump a settings change uses.

### Engines

The ported contract, with `translate` sending one batch per request through one shared HTTP layer: one status-to-error mapping onto the ported `ErrorCode`s, one retry rule (429 and 5xx, backoff, at most two, the count the queue already uses per chunk), and one request-size batcher. Shipped engines:

- **ML Kit**, standard builds only, new. One `Translator` per language pair held for the session and closed with it; calls in flight together per chapter; the model is checked with `RemoteModelManager.getDownloadedModels` before use, so a missing model returns `Original(downloading)` and the chapter reloads when the download ends, never a load that waits on Wi-Fi. Not rate limited, so the queue skips its delay.
- **OpenAI-compatible chat**: base URL, key and model, with presets for OpenAI, DeepSeek, NVIDIA NIM, Ollama, OpenRouter and Gemini (`v1beta/openai/`). Units go out as a numbered JSON array and the answer is one JSON object, `{translations: [...], names: [...]}`, since the providers' JSON modes require an object at the top; code fences around it are stripped. Only `translations` is judged: it must have the same length, or the batch is retried one unit at a time. A malformed `names` drops the names, never the translation; names from a per-unit retry are merged, the first spelling winning for a source seen twice, and a name is kept only if its source occurs in the units sent and is two characters at least. Message content is read as a string or as an array of text parts, since Gemini returns either.
- **DeepL**, **Google Cloud Translation**, **LibreTranslate** (any instance, key optional), ported. Each is asked for plain text (`format=text` for Google Cloud, whose default is HTML), so no answer arrives entity-escaped and is escaped again by the kernel; each engine's request and response are pinned by fixtures.

**Not taken from Tsundoku:** the Google web scraper (against Google's terms and broken by any page change), HuggingFace and SYSTRAN (the id clash, and SYSTRAN is a paid enterprise API nobody asked for), Custom HTTP (the OpenAI-compatible and LibreTranslate engines cover its shapes), the separate Gemini engine (its OpenAI-compatible endpoint covers it), and the stored-file cache with its partial files and storage migrator (the unit cache replaces it).

### Prompts (AI engines)

Tsundoku keeps one editable prompt per engine. Here the OpenAI-compatible engine's instruction is a prompt the user picks from a saved list and can edit: two come built in (Translate, from Tsundoku's default, and Polish machine translation), and the user adds their own (Korean to English, Japanese to English, a house style), with the same `{SOURCE_LANG}` and `{TARGET_LANG}` placeholders. Settings holds the list and the global default; a novel can pick its own. A novel's prompt, its learning switch and its translation epoch (below) live in `novel_translation_settings`, cascading with the novel and travelling in backups as field 711 on `BackupNovel`. A merged series keeps them per member, as its notes are kept (owner ruling); manga has no such table, since a manga chapter has no text and its titles use the global prompt with learning off; the saved prompt list is a preference, carried in backups as app settings are. The engine appends the response contract and the names request after the user's text, outside what can be edited and versioned with the kernel, so no prompt can break the answer's shape. The engine key carries the SHA-256 of the user's prompt text rather than a version number, so editing a prompt misses only that prompt's units.

**Polish machine translation is a rewrite, not a translation.** A source already in the target language is skipped (Language below), which would skip an English machine translation entirely. A prompt marked as a rewrite runs even when source and target match, only on an AI engine, and only for a novel whose own switch is On (never one following the global switch); a rewrite prompt cannot be the global default, so a global setting can never send every English novel through a paid model. The reader line says Polished by the engine instead of Translated from a language.

### Glossary

Per entry, manga or novel (keyed by `EntryId`, since details and chapter titles translate for both), a list of source term to chosen spelling. Before translating, terms are replaced longest first, two characters at least, at word boundaries in a spaced script; after, a case variant of a spelling is restored to it exactly, only in a unit where a swap happened and no more times than it swapped, so an ordinary "will" or "rose" elsewhere is never rewritten. The same mechanism serves every engine. **A merged series keeps a glossary per member, as notes are kept** (owner ruling): a chapter is translated with the glossary of the member it comes from, and names learned from it go to that member. It lives in per-type tables, `manga_translation_glossary` and `novel_translation_glossary`, each cascading with its entry (SQLite cannot point one foreign key at two parents, as the character sheet's tables also follow), and travels in backups as field 710 on `BackupManga` and `BackupNovel`, declared once in a shared interface as `BackupLocalVolumeFields` is (an RK island only in `BackupManga`, since `BackupNovel` is Reikai's own file). A unit's cache key includes a hash of the user's own glossary entries (added, edited or locked by the user) whose source occurs in the unit's text before the swap (substring match, the rule the prompt listing uses), never the whole list, so a user's change misses only the units holding that term. Learned entries the user has not touched stay out of the key, so the chapter a name was learned from still hits its own cache. The manga details page and the novel one both reach the glossary from the overflow, since titles and descriptions translate for both types.

**Learned names (AI engines).** With an AI engine and learning on (per novel, on by default with an AI engine), each request also asks for the proper names it met: characters, places, families and households, organisations and events, each as source spelling, chosen spelling and kind. A name not yet in the glossary is added as learned; one already there is never changed, so a user's own entry always wins, and a learned one can be edited, locked or deleted from the glossary screen, which groups by kind and searches both spellings. From then on the glossary reaches an AI engine twice: swapped into the source where it matches, and listed in the prompt for the terms that occur in the batch, since a Korean particle or a Japanese inflection attached to a name defeats a whole-word swap. Listing only the terms present keeps the prompt short, and since a unit's key covers only the entries it contains (above), a unit without them still hits its cache. Learning needs chapters in reading order: a chapter's chunks run in order, read-ahead asks for the next chapter only, and the queue enqueues a novel's chapters by source order, since downloads finish out of order. EPUB export already writes chapters in order in its one worker (`NovelEpubExportWorker`), so it translates inline there. Opening chapter 300 first translates it at once with the glossary as it stands, and learns from it. A batch that comes back with a name spelled against the glossary is not retried, since the next chapter reads the corrected list. Learning is off for browse and details titles.

**Chapters translated before a name was learned keep the spelling they were translated with**, since retranslating them silently would spend the user's money and mix spellings within a chapter. The glossary screen and the reader's translation line offer Retranslate this novel, which bumps the novel's translation epoch, a number in its settings row that is part of every unit's key (units are shared by content hash, so there is no novel column to delete by); each chapter is translated again as it is opened or queued, and the old rows age out under the cache cap.

### Cache

A SQLDelight table `translation_segment` keyed by engine key (engine, model, and for an AI engine the SHA-256 of the prompt text), kernel version, source and target language, and the SHA-256 of the unit as sent, holding the translation and a last-used time. One lookup per chapter with an `IN` list (the bundled SQLite takes 32,766 variables), one `INSERT OR REPLACE` transaction per finished chunk, so the reader, a download and an export writing one unit never conflict, and a chunk that finished is never sent again: this is how a chapter resumes after a failure, a kill or a pause, replacing Tsundoku's partial files. A running total of stored bytes is kept beside it, and eviction of the least recently used runs past the cap, never a scan per insert. Cleared from settings, never in backups. Not on `ChapterCache`'s disk cache, which `NovelChapterTextCache` uses for whole chapters: units are looked up by the hundred across five surfaces, which is a query, not a file per key. A change of engine, model, prompt or language misses by itself, and a glossary change misses only the units holding the changed term. The reader, the queue, export, browse and details all share it.

### Language

From the entry: a local novel's own language, else `NovelSource.lang` through `toLangCode` (the rule `entryLanguage` already applies for export), and for manga `Source.lang`, normalised to the engines' codes by one mapper (`zh-Hant` and the like). When the source says `all`, ML Kit's language identification reads the chapter on standard builds; FOSS builds leave it to the engine (DeepL, Google Cloud and LibreTranslate detect, an LLM is told to). A source already in the target language is not translated, per chapter, which covers a novel in your language with no setting; this is Tsundoku's `smartAutoTranslate` made the only behaviour.

### Settings and the per-novel switch

Global, in the ported settings screen under Settings, Reader, novels: translate novels not in your language (off by default), engine and its settings (keys as `Preference.privateKey`), target language (device language by default), chunk size, delay between requests and contextual anchoring (ported), translate titles and descriptions in browse and details, pre-translate on download, and for ML Kit a model manager (downloaded languages, sizes, delete), Wi-Fi-only downloads, and the note that ML Kit sends usage data to Google. Clear translations sits beside them.

Per novel: follow the global switch, on, or off, in `viewerFlags` bits 0xC00. Written through the reader's `GroupViewerFlags` writer, as orientation and rendering mode are, so a merged series shares it as it is set, with the mask added to `GatherGroupViewerFlags` so members a restore left disagreeing are reconciled; reloading through the route a rendering-mode change takes. With both at their defaults nothing is translated until asked.

### In the reader

- A line at the top of a translated chapter: the engine and the source language, with Show original, which flips the novel's switch. The reader sheet's toggle writes the same switch, so there is one state. The ported language picker opens from the line.
- Long-press a paragraph for its original in a sheet. When text selection is on, long-press is selection's, so the selection menu carries Show original instead; neither renderer customises that menu today, so this is new work on both. The WebView reads `data-rk-src`; the native renderer has `NovelChapterTags.prepare` rewrite each mark into a numbered tag its handler turns into a span, the way it numbers anchors.
- The chapter title is translated as one more unit and shown in the reader. The details chapter list, shared by both types, shows a cached title translation where one exists and translates the titles on screen in one batch when titles translation is on, manga and novels alike; novel chapters whose text was translated carry a mark, which manga hides (a manga chapter has no text). A whole list is never translated on open.
- A toggle reloads by percent, and the line position kept for a rebuilt Activity is dropped with the old text.
- Read aloud: a chapter shown translated is spoken by the engine's voice for the target language when the chosen voice is another language, and split by that language's sentence rules; a chapter shown in the original keeps the chosen voice. Decided per chapter, so a window mixing both switches as it crosses.
- Read-ahead queues every neighbour with ML Kit and only the next chapter with a network engine, since those calls cost money.

### Downloads, export, browse and details

- **Pre-translate on download**: a stored chapter of a novel set to translate is queued at download priority, outside the download lane and its save lock. A translation failure never fails a download. The ported queue list sits in the downloads screen as a novels-only section, hidden for manga, since a manga chapter has no text. With a paid network engine, queueing a download of more than 50 chapters of a novel set to translate asks once, at the moment of queueing, before any is translated. The file stays the original.
- **EPUB export**: Original, Translated, or Both. Translated and Both run each chapter through `prepare` (so the user's regex rules apply, as they do in the reader, where an Original export keeps the stored text untouched as today), the kernel and the cache, translating what the cache lacks; a chapter that cannot be translated goes in as its original and the finished notice counts them. The book's language becomes the target language. Both puts each stretch's translation after its original, inside the same block, marked as the translation.
- **Browse and details**, for manga and novels alike (both surfaces are shared): browse rows are mapped one at a time, so a shared title translator in the catalogue engine collects the visible rows' titles, debounced, into one batch keyed by `EntryBrowseRow.key`, across the per-source grids and the four multi-source lists. A details page sends its title and description through the ported translate dialog's flow. Translations are display only: they never reach the stored title, duplicate checks, tracker search, or the Edit info and tracker-autofill prefill.

### Builds

A `translate-mlkit` module with `src/mlkit` and `src/noop` source sets, as `telemetry` has, gated by a new `BuildConfig.includeMlKit` (`flag("include-mlkit") ?: distribution != FOSS`). `includeTelemetry` cannot serve, because it is false for local builds. On FOSS the ML Kit choice, the model manager, the Wi-Fi option and the usage note are hidden, there is no default engine, and turning translation on opens engine setup.

## Key files

- `TranslationSegments` and `TranslationSegmentsTest`, on the spike/translation branch until the kernel moves in.
- `reikai/novel/content/NovelContentPipeline.kt`, `process`.
- `reikai/novel/source/NovelChapterTextLoader.kt`, `load`.
- `reikai/presentation/reader/NovelReaderViewModel.kt`, `cacheIfCurrent`, `warmNeighbour`, `latestTopLine`.
- `reikai/presentation/reader/text/NovelChapterTags.kt`, `prepare`, `ANCHOR_TAG`.
- `app/src/main/assets/novel-web/reader.js`, the `touchstart` long-press.
- `reikai/domain/merge/GatherGroupViewerFlags.kt`.
- `reikai/data/novel/tts/SystemTtsEngine.kt`, `pieces`.
- `reikai/novel/export/NovelEpubExportWorker.kt`, `export`.
- `reikai/domain/novel/text/TextSegments.kt`, `sentences`.
- `eu/kanade/domain/track/service/TrackPreferences.kt`, the `privateKey` pattern the keys follow.
- `gradle/build-logic/src/main/kotlin/mihon/gradle/BuildConfig.kt`, `telemetry/build.gradle.kts`.

## Build order

Each step ends green on its check before the next starts. A ported file keeps a header naming the Tsundoku file and SHA it came from, and the port gets a row in `docs/dev/feature-ports.md`.

1. **Kernel.** Move `TranslationSegments` and its tests in, drop `ofPlainText` for the HTML route, add the `data-rk-src` marks. Check: the 26 tests plus mark tests and a `.txt` chapter case, every rule mutation-checked.
2. **Port the contract, the engines and the HTTP layer.** The engine interface and result codes, LibreTranslate, DeepL, Google Cloud and the folded OpenAI-compatible engine, on one HTTP layer. Check: request and response fixtures per engine against their documented shapes, a count-mismatch and a retry test on a fake.
3. **Cache and glossary.** The unit table, the glossary tables and the settings table take the next migrations after the character sheet's 90 and 91: 92 for the tables and 93 for their indexes. Check: the glossary round trip, and cache keys missing on each key part.
4. **Port the queue.** `TranslationService` and `TranslationJob` onto Metro, chunking over kernel units, resume from the cache, `onTimeout`, source order per novel. Check: a fake engine test that a killed run resumes without resending a finished chunk, that a manual-read task jumps a batch, and that a novel's chapters run in source order.
5. **Seam, status and language.** Split the pipeline, the loader result waiting on the queue, the reader's cache rule, the language mapper and the same-language skip. `prepare` carries the chapter's kind (plain text or HTML) to `finish` and `load` drops its own escape, since a `.txt` chapter is HTML after `prepare`. An `Original` result is cached as replaceable (dropped on Retry or a generation bump) so the window can show it, and an engine failure goes through `warmFailures`' cooldown, so `settleNeighbours` does not call a paid engine again for a chapter that just failed. Check: `NovelContentPipelineTest` unchanged and green, a fake engine test that a failed chapter is not cached and Retry reloads it, and that a neighbour returning `Original` is warmed once.
6. **ML Kit module and build gate.** Check: a FOSS APK listing has no `com/google/mlkit` classes and no `libtranslate_jni.so`; the standard build translates on device.
7. **Port the screens; per-novel switch, reader line, sheet toggle, prompt list, glossary screen.** The settings screen, the queue section and the language picker ported; the glossary screen groups by kind, searches both spellings, edits, locks and deletes, and carries Retranslate this novel; the prompt list edits and marks a rewrite. Check: the switch reloads, a merged series shares it, the toggle lands by percent, and a Compose UI test of the glossary screen's search and lock. Then one live call per engine with a key the owner enters in settings.
8. **Prompts and learned names**, after the switch and the language skip it depends on. Check: a fake AI engine test that an edited prompt misses the cache, that the contract survives a prompt asking for prose, that a rewrite prompt runs on an English novel and a plain one does not, that a learned name never overwrites a user's entry, that a merged series' member learns into its own glossary, and that only the batch's terms are listed; then one live run over ten chapters of a Korean novel with one name spelled the same throughout.
9. **Long-press original, chapter titles, chapter list mark, read aloud voice, read-ahead cap.** Check: long-press on both renderers on device; read aloud speaks a translated Korean chapter in English.
10. **Download pre-translation, EPUB export modes.** Check: a pre-translated chapter opens with no engine call; an exported Both book opens in an EPUB reader.
11. **Browse and details for both types.** Check: one batch call per page, manga and novel alike.
12. **Docs.** A subsystem doc folding this plan, CHANGELOG entries crediting Tsundoku, ROADMAP, the parked entry removed.

## Open questions

Ruled: port Tsundoku; the engines above, ML Kit on standard builds, off by default per novel, the spikes before building; keys as tracker logins are kept; a merged series keeps its glossary and prompt settings per member, as notes are kept.

1. **Do learned names apply at once or wait for review?** Options: apply at once, marked learned; or hold as suggestions until accepted. Recommendation: at once, since the point is a consistent name from the next chapter without any setup, and every learned entry stays editable. Non-blocking.
2. **Should a learned character feed the character sheet?** Options: never; offer to add it from the glossary screen; add automatically. Recommendation: offer, so the sheet holds only what the user chose; built in step 8 once the sheet has landed ([character-sheet.md](character-sheet.md)). Non-blocking.
3. **Take Tsundoku's option to save a translated title?** Tsundoku can replace the stored title or add the translation as an alternative title (`UpdateManga`). Options: display only; offer the alternative-title save. Recommendation: display only, since a stored translation reaches duplicate checks and tracker search. Non-blocking.

## Decisions & tradeoffs

- **Ported, not rewritten.** Tsundoku's engines, queue, prompts and screens are taken; its stored-file cache, its HTML flattening and its unchunked reader path are replaced, since those are where its defects live.
- **Formatting inside a sentence is lost in translation**, as in Tsundoku. Bold, italics and links inside a paragraph come back as plain text, because the engines cannot keep markers and translating each formatted piece alone breaks the sentence. A paragraph wrapped whole keeps its wrapper, and headings, lists, quotes, ruby and code keep their shape, which Tsundoku's rebuild does not.
- **The reader waits on the queue.** One runner serves every surface, so an opened chapter waits for the chapter in progress to finish before it starts; it jumps everything queued behind that.
- **Translations live in the app's database**, so they are lost on uninstall, where Tsundoku keeps its files in the storage folder. They are a cache, and a paid engine's cost on a reinstall is the tradeoff.
- **A merged series' glossaries stay apart**, as its notes do, so two sources of one series can spell a name differently until the user edits one.
- **Manga chapters are not translated.** A manga chapter is images with no text for an engine to read; text recognition is out of scope. Browse and details translation covers manga, since their titles and descriptions are text.
- **The cache stores units, not chapters**, so every surface shares one store and nothing needs renaming when a chapter moves.
- **A FOSS build reading an `all`-language source sends an English chapter to an AI engine to find out**, since it has no on-device language identification; the model is told to return a text already in the target language unchanged, but the call is billed.
- **One glossary for every engine**, applied by swap-and-restore everywhere, since it measured exact for ML Kit, the hardest case. An AI engine also gets the batch's terms in its prompt, because only it can read them there, and DeepL's own glossary API is still not used.
- **API keys follow tracker logins into backups**: carried only when Private settings is ticked, since a user restoring onto a new phone may want them, and an app-state key would make that impossible.
- **A translated `.txt` chapter is finished as HTML**, trading paragraph breaks for line breaks at auto-split points, so marks and the kernel have one path.
- **A download keeps the original file.** Translations live in the cache, so changing the engine or the language never rewrites a download.
