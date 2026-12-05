# Translation

## Purpose

Read a novel in your own language. Chapters, chapter titles, and the titles and descriptions in browse and on a details page are translated on the device with Google's ML Kit (standard builds) or through an engine the user picks: an OpenAI-compatible AI model (OpenAI, DeepSeek, NVIDIA NIM, Ollama, OpenRouter, Gemini, or any other server such as LM Studio), DeepL, Google Cloud Translation or LibreTranslate. The engines, queue, prompts and screens are ported from [Tsundoku](https://github.com/tsundoku-otaku/tsundoku) (Apache-2.0); what was taken and changed is recorded in [feature-ports.md](../feature-ports.md). Manga chapters are not translated, since they are images; manga titles and descriptions are.

## How it works

### One way text reaches an engine

`TranslationSegments` turns a chapter's HTML into units: each paragraph-like run of text, its inline formatting written as numbered tags (`<b1>…</b1>`) so a translation can carry it back. `rebuild` puts translations back in place, wrapping each translated stretch in `<span data-rk-src="N">`, where `N` indexes `Rebuilt.originals`, the markup it came from. An answer that loses or mangles a unit's tags (`accepts`) is retried alone, then sent plain run by run (`fallbackTexts`), which drops a run's formatting only when its words were reordered. ML Kit takes no tags (`TagHandling.NONE`), so every unit goes the fallback way.

### Engines

Every engine answers `TranslationEngine.translate(TranslationRequest)`. The network engines share `NetworkTranslationEngine`: batching by count and size, the engine's own tag markup (`TagMarkup`: XML for DeepL, HTML for Google and LibreTranslate, as written for AI), and a batch answered with the wrong count, or unreadably, sent again one text at a time. `TranslationHttp` retries a 429 or 5xx twice and spaces two requests to one engine by Delay between requests. An AI preset keeps its own address, key and model, so switching provider never sends one's key to another. `AiEngine` sends the units as a JSON array under a contract appended after the user's prompt (`CONTRACT`), so no prompt can break the answer's shape, and lists the glossary terms its batch holds. `MlKitEngine` answers `readiness`: a missing language model is fetched in the background and the chapter shown as its original (`DOWNLOADING`) until `modelsReady` fires. `ClaudeEngine` sends the same prompt, contract and glossary to Anthropic's Messages API (raw HTTP on `TranslationHttp`, so it is paced and retried with the rest), its context and units in one user turn, server-side fallbacks on, and a refusal failing the batch rather than retrying it unit by unit. `GeminiNanoEngine` runs Gemini Nano through ML Kit's GenAI Prompt API on AICore, only where the phone has it (`isAvailable`, so the picker hides it elsewhere): one plain prompt per paragraph, since the small model keeps neither tags nor the JSON contract. Each engine declares its own settings (`EngineSetting`), which Settings -> Translation draws under the engine picker. `TranslationEngines.selected()` is the picked engine, or none until it is set up.

### One job per chapter

`ChapterTranslationService.plan` decides whether and how a chapter is translated: the novel's own switch over the global one (`translates`, from `NovelTranslation` in the viewer flags, shared by a merged series' members), the source's language (`engineLanguage`; a source of several languages is read for its own by ML Kit's identifier where the build has it, else sent as `auto`), the same-language skip, the engine's readiness, and the prompt. The chapter's name rides along as one more unit, so the reader can show it translated. `ChapterTranslator` runs one job per chapter and settings key (`ChapterJobSpec.jobKey`), which the reader, a warm, read aloud, the background queue and export all join. A job reads the cache, then the chapter's file in the storage folder, then sends the rest chunk by chunk in reading order, storing each chunk as it lands; it stops at the next chunk once no caller wants it. A caller that may not pay (`TranslationCaller.canTranslate`, a capped read-ahead) joins no job and gets what is stored.

### The cache and the storage folder

`translation_segment` holds units by a key of engine and model, the prompt's hash, kernel version, languages, the unit's text, the user's glossary terms it holds (`GlossarySwap.keyPart`) and the epoch (`unitKey`): the novel's, the same for every novel until Retranslate gives it one of its own, so a fresh install keys units as the files were written, followed by the chapter's own once its translation was deleted (`novel_chapter_translation`, by chapter url, carried in backups). It is evicted least recently used past its cap. `TranslationFolder` keeps a file per chapter and target language in the storage folder's `translations`, in folders named as novel downloads are, each file named by the chapter and always its url's hash, so two chapters of one name, or two novels of one title from one source, which share a folder, share no file; a reinstall pointed at the same folder keeps what an engine was paid for; it is never evicted, and a file there but unreadable is left alone rather than merged into and replaced. Both translators reach the two only through `TranslationStorage`: a read and each chunk sent take the session of the generation then current, and Clear translations deletes both, saying so when a file in the folder stays, and then starts a new generation, so what was read or sent before the clear ended is never stored after it, while a chunk sent after it is kept. Deleting chapters' translations (`ChapterTranslationService.forget`) gives each its own epoch first, stops the jobs running for them, tells the reader and the queue, then deletes only those chapters' files (`TranslationFolder.isChapterFile`), never a folder, since another novel may be writing into it.

### Prompts, glossary and learned names

Saved prompts are a preference (`TranslationPreferences.prompts`): Translate and Polish machine translation built in, the user's own beside them, each with `{SOURCE_LANG}` and `{TARGET_LANG}`. A novel can pick its own (`novel_translation_settings.prompt_id`). A rewrite prompt polishes a novel already in the target language, only for a novel whose own switch is on, and never as the global prompt; the line then says Polished. The glossary is per entry and per member of a merged series (`manga_translation_glossary`, `novel_translation_glossary`): the user's own terms (written or locked) are swapped into the source before it goes out and the chosen spelling restored after. With an AI engine and learning on (per novel, on by default), each request asks for the proper names it met; more than the request could hold (twenty, or one per text) is taken as a model listing everything and teaches none; a new one is added as learned (`GlossaryRepository.learn`, insert-if-absent) and only ever listed in an AI engine's prompt. A user's glossary edit, a restore included, is announced by the repository (`GlossaryRepository.userTermsChanged`) and, like any setting that decides answers, reaches the open reader through `ChapterTranslationService.changes`; the queue compares a version counted per novel (`settingsVersion`), so another novel's own change leaves its chapter running. Retranslate this novel gives it a new epoch, so its units miss.

### In the reader

`NovelChapterTextLoader.load` runs the pipeline's `prepare`, the translation, then `finish`. While a chapter waits on its job, the spinner and the loading dialog say how many paragraphs are done (`ChapterTranslator.progress`, per chunk, through `ReaderEngine.translationProgress`). `ReaderTranslationLine` under the top bar says Translated from a language by an engine, Polished by one, or why a chapter is shown as its original, with Show original, Translate, Retry or Change language. The settings sheet's Translation tab (`ReaderTranslationPage`, over the provider's `ReaderTranslation`) has the series' own choice and the global target language. Settings -> Translation groups the rest by job: the switch and language, the engine with what it declares (`EngineSetting`) and a test, what translates without asking, request pacing, and the translations kept. A long press on a translated stretch shows its original (`ReaderDialog.TranslationOriginal`): the native renderer keeps the index as `OriginalSpan` (`NovelChapterTags`), the WebView page reads `data-rk-src` (`reader.js`, `NovelWebBridge.onOriginalAsked`). Read aloud speaks a translated chapter in its language when the chosen voice is another one's (`NovelTtsEngine.speakIn`); `ReadAloudController` takes the language with a chapter's paragraphs, so it holds after the reader closes.

### Downloads, export, browse and details

With Translate downloaded chapters on, a chapter a download saves for a translated novel joins the background queue (`PretranslateDownloads` through `NovelChapterSaved`, off the download's own lane), which saves itself behind its edits in one step, is read when the downloads screen opens, and holds a chapter whose language model is downloading until the next change (`TranslationQueue.wake`); `TranslationJob` runs it as a foreground job only while there is work, and the downloads screen shows what waits (`TranslationQueueSection`, novels only). Export as EPUB offers Original, Translated or Both when the novel is translated (`EpubTextMode`), pins the target language as it begins and prepares each translation from the copy it read, so nothing is fetched; Both puts each translation after its original in the same block. `TitleTranslator` translates browse titles and a details page's title and description for display only, one request per batch of a source's texts, cached by engine, languages and text (`BrowseTitlesModel` batches a page of rows, sixty at most; an unanswered row is asked once more with the next batch, and every unanswered row again when a language model lands or the target language changes; a row whose title changes on screen is asked for the new one).

## Key files

- `reikai/novel/translate/`: `TranslationSegments`, `ChapterTranslator`, `ChapterTranslationService`, `NovelChapterTranslation`, `GlossarySwap`, `TranslationStorage`, `TranslationFolder`, `TranslationQueue`, `TranslationJob`, `PreparedChapters`, `PretranslateDownloads`, `TitleTranslator`.
- `reikai/novel/translate/engine/`: `TranslationEngine`, `NetworkTranslationEngine`, `TranslationHttp`, `AiEngine`, `DeepLEngine`, `GoogleCloudEngine`, `LibreTranslateEngine`, `MlKitEngine`, `TranslationEngines`, `TagMarkup`.
- `translate-mlkit/`: `MlKitTranslator` in an `mlkit` and a `noop` source set, picked by `Config.includeMlKit`.
- `reikai/domain/translate/`: `TranslationPreferences`, `TranslationPrompt`, `TranslationStores.kt` (the repositories and `carryGlossary`).
- `data/src/main/sqldelight/tachiyomi/data/translation.sq`, `reikai/data/translate/TranslationRepositoriesImpl.kt`.
- `reikai/presentation/translate/`: `SettingsTranslationScreen`, `GlossaryScreen` and `GlossaryModel` (the novel's Translation page), `PromptListScreen`, `TranslationLanguages`, `TranslationQueueSection`, `BrowseTitlesModel`, `DetailsTranslationDialog`.
- `reikai/presentation/reader/ReaderTranslationLine.kt`, `reikai/novel/export/EpubTextMode.kt`.

## Invariants and traps

- **Nothing translated is ever stored as the entry's own.** Titles and descriptions are display only; a download keeps its original file; the cache and the folder hold units.
- **Every key part is in both keys.** A setting that changes an answer (engine, model, prompt, languages, epoch, a user's glossary term) must be in `jobKey` and `unitKey`, or a changed setting serves stale units.
- **A learned name never changes an entry or a source text.** It is the model's guess and stays out of the cache key, so it is only listed to the AI engine; a spelling the glossary swapped in is not learned back as a name (`ChapterTranslator`'s filter), or the next chapter's prompt lists the user's spelling as the source.
- **Every stored write goes through a `TranslationStorage` session**, or Clear translations can be undone by work that was running across it.
- **A delete names files, never a folder.** Same-titled novels from one source share a novel folder, and a storage-framework folder delete takes everything in it.
- **Every setting `plan` reads comes from one snapshot**, which is also what `changes` compares on any translation setting written; reading a preference directly in `plan` is how a setting ends up not watched.
- **The queue's stale check is `changes`**, the reader's own signal counted per novel, never a list of its own: a setting that decides answers and is missing from `changes` leaves the queue paying under the old one.
- **Raw-HTML mode is never translated.**
- **AICore answers one Gemini Nano prompt at a time** and refuses a second as busy, which failed a chapter whenever the next one's read-ahead overlapped it. The engine holds a lock around each prompt, and `GeminiNano.generate` waits out another app's prompt a few times.
- **Small local models answer outside the contract sometimes.** An unreadable answer takes the unit-at-a-time retry rather than failing the chapter, and the engine's reason goes to the log (`ChapterTranslator`).
- **On the WebView page a long press is Chrome's too.** The page prevents the context menu over a translated stretch, as it does over a picture, or the long press never reaches the page's own handler.

## Decisions

- **Inline formatting is kept**, unlike Tsundoku, which flattens every paragraph to text.
- **The chapter is the unit of sharing**: one context, one glossary and one answer per chapter; two chapters at once are paced together by the HTTP layer.
- **Translations are kept twice**, in the table for lookups and in the storage folder as the durable copy.
- **A merged series' glossaries and prompt settings stay per member**, as its notes do.
- **A migration (under its notes option) and a local Combine carry the glossary and a novel's own settings** (`CarryTranslation`), as they carry the character sheet; the epoch stays the other novel's.
- **API keys follow tracker logins into backups**, carried only with Private settings ticked.
- **The context an AI engine reads is not in the cache key**, as the chunk size is not: the units before a chunk in reading order, sent or stored, with their translations where whole (`contextBefore`, Earlier paragraphs sent along, 0 to 10). Changing it shapes new answers only, so stored chapters are not paid for again.
- **A backup engine runs as its own job**, never inside the failed one: the plan builds the chapter's spec again for it (`ChapterJobSpec.backup`, its own cache key, the novel's prompt only if it reads prompts), `ChapterTranslator.translate` runs it when the main job fails, and the line names whichever engine answered. IReader's silent fallback was declined: it hides which engine answered and would store one engine's text under another's key.
- **Read-ahead pays only for the next chapter with a network engine**; ML Kit, which costs nothing, warms every neighbour (`readAheadIsFree`).
- **The glossary page is offered for novels only** until a manga glossary has something to act on.
- **The background queue is filled only by pre-translation on download**; an opened chapter joins its own job directly.

## Tests

`ChapterTranslatorTest`, `ChapterTranslationServiceTest`, `TranslationQueueTest`, `TranslationEnginesTest`, `TitleTranslatorTest`, `GlossaryGroupsTest`, `GlossaryContentTest` (Compose), `ReaderTranslationLineTest` (Compose), `OriginalSpanTest`, `NovelReaderTranslationTest`, `EpubTextModeTest`, `TranslationRepositoriesTest` (data).

## Related

[novel-reader-rendering.md](novel-reader-rendering.md), [reader.md](reader.md), [downloads.md](downloads.md), [local-novels.md](local-novels.md), [details.md](details.md), [browse-and-sources.md](browse-and-sources.md), [data-and-backup.md](data-and-backup.md).
