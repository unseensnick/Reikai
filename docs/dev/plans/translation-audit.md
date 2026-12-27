# Translation audit

The work list from step 27 of [translation.md](translation.md): a read-only deep audit of the translation feature (372 files: the engines, the run and queue, page reading, erase, fill and lettering, storage, settings and strings, and the wiring into the readers, library, details and backup), run on `feat/0.6.0` at `72320c3ea3`. 331 agents in full mode: 195 finder tasks over 56 slices, 12 write/read pairs traced from both ends, 478 raw findings, 143 put to skeptics, 110 confirmed, 33 refuted (in the ledger, `bbe6bdee78`), 246 low findings listed unverified. Every task finished; the critic named five gaps (queue locking and a stop escaping a run, security on the settings screens and the custom engine's template, performance of the cache and the EPUB export, the page model files, and translation data across migrate, merge, removal and combine), each audited once more.

Each finding is fixed by the usual bar: attacked again before any edit, a test that fails without the fix, a sweep for siblings, one skeptic. Tick it here with the commit. The fix plan below is built on the root causes and their spikes.

## Fix plan

Built on the root-cause spikes (20 run, `spike/rc-1` to `spike/rc-22`, 19 and 21 not spiked). Each spike reproduced its findings as failing tests on `7221037875`, applied the structural fix and ran the suite green (54 findings red then green, 2 still red, 7 not reproducible on the JVM, 3 not JVM-testable). A fresh reviewer then attacked each one. **The reviewers rated 7 causes fixed whole (3, 13, 14, 15, 16, 18, 20) and 12 partial**, including five the spikes had called whole (9, 10, 11, 12, 17). No spike was rated a band-aid.

The spike branches are references, not merges. Each cause lands as its own change on the current tip by the usual bar (attacked again, failing test first, siblings swept, one skeptic; the full treatment for causes marked data), and the change closes every gap listed for it here. A cause whose fix would still leave a gap open goes back here with that gap, rather than landing part done.

### Two reworks under waves 2 and 3

Most partial causes share two mechanisms, so each wave would otherwise patch them cause by cause. Both reworks are spiked before the waves start; a rework replaces the cause-by-cause fixes it closes only if its spike passes those causes' own spike tests.

**Rework A, answers keyed by what was sent.** Today a unit's key (`ChapterTranslator.unitKey`) holds the series' content type, source and address and the chapter's epoch, and the manga page key holds the epoch too. So every verb that moves a chapter or renews it has to carry or bump those, and the epochs need a durable owner in two places. The rework keys a unit by what the engine is sent and nothing else: engine and model, prompt, kernel version, languages, the unit's text, and the glossary list sent with it. Consequences:

- A chapter that moves keeps its answers once its files move (root cause 1, with `spike/rc-1`'s move kernel); the "keyed as" record is not needed.
- Translate again and Delete remove the chapter's stored answers (its units file, the cache rows it lists, its pages folder) instead of renewing an epoch. An epoch survives only as an in-memory and database fence that refuses a late write (root cause 3), never in a key, so `series.json` no longer carries epochs and root cause 8's two owners go away.
- The key is built from the request itself, so no key restates the inputs (root cause 5, the glossary list included as ruled).
- Answers already stored under the old keys cannot be re-keyed, since a units file holds hashes, not text. A lookup that misses the new key tries the old one and files a hit under the new key, so nothing already paid for is asked again; the old form is read for one release and then dropped.
- Data work: the full treatment (a spike branch, several skeptics, a backup and restore check, a migration check on a database and folder from the current nightly).

**Rework B, one path for every paid request.** Today four pieces each guard part of a request: the cache check (and, for images, whether an answer is acceptable), the in-flight claim, keeping what landed, and matching answers to units. Each caller wires its own subset, which is how causes 2, 4, 12 and 22 keep reappearing at the next caller (`ShorterLines`, the led reader, seam bands, part jobs). The rework is one service every engine call goes through, novel batches, page reads, reading checks, shorter lines and titles alike: look up each unit, claim the misses, send only those, judge and store each answer as it lands, re-ask a chunk's failures once, release the claims. It also writes a spend record per request (units asked, cache hits, re-asks, and the tokens the engine reports), kept per chapter, so waste is measured rather than estimated and a paid chapter can show an estimate before the ask.

**Regression spikes.** The reviewers found regressions in the cause spikes too, so two more spikes take those fixes and close their regressions with tests before the waves: C for root causes 13, 15, 18 and 20 (the page pipeline), D for 6, 10 and 17 (storage, glossary and queue). Root cause 22's regressions are in rework B, root cause 3's in rework A. All four spikes run one at a time (`spike/rework-a` to `-d`), each attacked by two skeptics.

**What a spike must show.** Each rework spike ports the failing tests of the spikes it claims to replace (A: `spike/rc-1`, `rc-3`, `rc-5`, `rc-8`, with rc-1's characterization test flipped to the strict check; B: `rc-2`, `rc-4`, `rc-12`, `rc-22`) and the reviewers' gaps for those causes as new failing tests, then makes all of them pass with no per-test special case. A gap it cannot close is reported, and that cause keeps its cause-by-cause fix in the waves.
**Rework and regression spike results** (2026-12-22, each branch from `6403a018c3`, suite green with parity unchanged, every listed mutation red, two Opus skeptics each). All four are structural; no skeptic found a band-aid. Verdicts, cause by cause (whole means both skeptics said whole):

- **A, answers keyed by what was sent** (`spike/rework-a`, `1fda876a83`; 21 tests ported, 12 red then green, 5 replaced because rework A removes their mechanism). Cause 8 whole. Causes 1, 3 and 5 partial. Must close before it lands: `TranslationFolder.move` answers true when the target listing is unreadable or a file copy fails, so the pending carry row is deleted and the translation is paid for again; replay groups rows by owner pair and loses write order; a carry is not fenced against a forget, and cache rows keep the old chapter tag after a move, so Delete misses them; a content-keyed row names only its last chapter, and a sibling chapter's load puts a deleted chapter's shared answers back; Delete's retirement is filtered by a `keeping()` snapshot taken outside the lock; the legacy image read key's separator must be checked byte for byte against base (one skeptic read it as different, the other as the same NUL); the legacy key hashes the chapter's current series address, so an answer stored before the upgrade in a local series moved before it is reopened is paid again (fix: the carry records the old address for the legacy lookup); name units stored with stray spaces miss once; every cache and file read now waits on the one global storage lock, with SAF I/O inside (measure, or split read and write locks); the legacy lookup has no end condition, so it stays until a release that drops it after a re-file pass; the untagged put used by `ShorterLines` skips the forget fence; `TranslationRun.stop` removing stopped parts and `Session.get` waiting on the lock are unpinned. Translate again deleting first loses nothing base kept (a renewed chapter already missed under its new epoch).
- **B, one path for every paid request** (`spike/rework-b`, `721cc63a21` on the red tests `019ab520c9`; 29 ported, 24 red then green). Cause 2 whole by one skeptic, partial by the other; causes 4, 12 and 22 partial. Must close: `PaidRequests` marks a batch sent before it is judged and stored, so an error (network, rate limit, declined, charging bad answer) or a cancel inside the storage lock releases its keys as answered and a waiting job ends with nothing (store under `NonCancellable`, release as sent only what was stored); a key whose owner failed is forgotten on release, so a job claiming just after pays again; a batch dropped as settings-changed counts as sent; answers the judge refused are released as sent before the owner's re-ask; the tail rule in `AiEngine` reads a missing last id as an unreadable answer, so a genuine drop of the last unit throws away a paid batch on a charging engine (fix: keep every answered id, treat only the missing ones as gaps, and treat renumbering as unreadable only when ids repeat or fall outside the sent range); a merged answer under one id is stored as acceptable; claim keys in the Settings test tap leave out the engine; a refused engine inside a paid part ends `ShorterLines` wrongly; backup lending lets a run pay through a backup its own plan never named; the spend record misses a billed image request that then threw; the `Partial` branch is now dead and goes; `batchCount`/`batchChars` default to unbounded, so a new engine that forgets them sends one huge batch (make them required); the opt-in guard test is a string match (back it with a lint on the annotation); side-note lettering still skips the judge (`PageReader`), and the `wholeDrawings` fallback and `markChecked` caching are untested; the cut-off image retry can still reach four requests.
- **C, page pipeline regressions** (`spike/rework-c`, `b65d6a1651` on the replayed fixes for 13, 15, 18 and 20; 11 ported, 10 red then green). Causes 15 and 20 whole; 18 whole by one skeptic; 13 partial. Must close: the long-vowel fix missed three sibling sites, where a ーー! or ・・・ block is still dropped (`LedPageReader`, `MissedText.withoutInvented`, the mark check and outside-region confirm in `PageReader`), so every "is this lettering" site must ask the glyph rule; `glyphsOf` also counts 々, compatibility jamo and half-width kana, which base did not (decide each on the test pages, not by reading); the retaken band read takes `phone.due()` with no `finally` and passes no parts, so its needs are empty and a band is asked when this run's own pages failed; the band claim is taken after the kept-record check with no re-check, and a waiting run waits on the claimer's whole batch; `StripTiles` cuts 1,024 to 1,600 px wide strip windows at about 1.5 widths, so more detector runs per tile (measure on the A22); `drawnSizes` counts seams with no crossing text, shrinking strip batches; two claim tests run on real threads against testing.md's virtual-time rule. A sibling of cause 15 outside translation, `NovelPageFetcher`'s per-item emit on an 8-slot buffer, goes to the one-off list.
- **D, storage, glossary and queue regressions** (`spike/rework-d`, `643406f3ef` on the replayed fixes for 6, 10 and 17; 12 ported, 11 red then green). Cause 10 whole; 17 whole by one skeptic; 6 partial. Must close: `TranslationQueue.notSaved` is written but nothing shows it, so a queue that cannot save is invisible; the queue file's load sets the file aside on any read failure, a one-off I/O error included, and the queue comes up empty; `updateEpochs` still passes a nullable for unknown (goes with rework A); `restoreBounds` deletes a user row and upserts its one-line form, so two rows that normalise to one source lose one, and changing a user term's stored form changes the manga terms key and re-pays every kept page (fix: never rewrite a user row, rule 6 already exempts them); the glossary bounds migration advances the version when it throws; file import drops lines that fail the bounds with no count shown, and a round trip loses the user's own long names (user rows must import unbounded); `TranslationRun.nameOf` builds its request outside the key gate, so one paid request can go out under an old key; series migration copies switch bits without the switch lock; the novel reader no longer redraws a same-language chapter after a glossary respelling; `planMoved` runs a full plan per shown chapter on every replan (measure); held requests are released together past the pacing slot; a settings-version change on an unreadable folder stops a chapter instead of waiting.

**What this means for the waves.** The reworks are the right shape: each closes its causes' mechanisms, and the remaining gaps are named, local and testable. So the waves land the reworks rather than the per-cause fixes: wave 2 is rework B plus its must-close list, wave 3 is rework A plus D's storage and glossary half plus its must-close list, and wave 4 takes C plus its list. Each lands rebuilt on the branch tip by the usual bar, with every must-close item a failing test first; the spike branches stay as references until their wave lands.
### Wave 1, security (one-off defects)

Both one-off defects, no spike needed. **Done.** The key leak is fixed where requests set a key or a user header, through one helper (`TranslationHttp.userHeader`) that turns OkHttp's refusal of a stray character, whose message quotes the value for every header but four, into an API_KEY_INVALID failure naming only the header. Every key site uses it (Claude twice, Google Cloud, DeepL, the AI engines' bearer key, Custom HTTP's key and headers), so a key no longer reaches the Settings check row, the models picker or logcat. The ONNX Runtime telemetry provider is removed by a `tools:node="remove"` entry in the app manifest: it loaded the native library on the main thread at every launch and started the telemetry client (a device id, network and power listeners) before the page models turn telemetry off; the library now loads when a page model first runs. Checked: a decision-table test on the helper (red when its catch is changed), the merged manifest without the provider (and with it back when the entry is removed). Tried first and dropped: stripping messages from every exception the logging kernel logs, which a skeptic showed missed the on-screen paths and blanked source errors on the novel paths. Left for the wave 4 device pass: cold start on the A22 against 1,309 ms.


### Wave 2, paid requests and consent
**Done** (merged in `22fa576645` from `wave/2-paid-requests`): rework B rebuilt on the tip with every must-close item tested, through three skeptic rounds. The first found the merge rule still discarding correct paid answers when only the last unit was dropped, a think-block id check, a cut-off answer silently dropping a led-reader block, an unanswered shorter line read as no shorter, a dead `Partial` and the Settings image check bypassing the path; the second found the led-reader fix failing pages on a complete English-only reply, one unanswered shorter line failing every page of a draw, and the renumbered-merge cost misstated; all fixed with tests. Known limit, recorded rather than patched a third time: the merge rule keeps answers unless a merge is clear, so in a skeptic's simulation about 2.5% of correct answers are still dropped when only the last unit is missing (64 to 98% before) and about half of real in-place merges are missed, each costing one paragraph holding two paragraphs' English and the next asked again. A sturdier fix would have the model echo each unit's opening characters, at some output cost; not planned. On the A22 (benchmark build, Qwen3-VL 32B): the Syosetu chapter took 14 requests against 67 and reads fully in English (455 lines, none Japanese); Test Pages JA took 30 requests (29 to 44 before), pages 1, 3 and 4 fully lettered, page 2's sound effects still Japanese as in earlier runs (model variance). Cold start 1,163 to 1,224 ms against 1,309 ms before wave 1. Not yet seen on the phone: a led-reader page with an English-only block, and a draw with several cramped lines.

- **2 and 22, answers kept as they land** (do together, same path). Take `spike/rc-2`'s `answerInBatches` and add: `one()` goes through the same loop as single-unit batches, so a unit already answered survives a failed neighbour; `translate` becomes final on a base so an engine supplies only its batches; storing happens as each batch lands, so a plain cancel keeps what was paid for; the loop is told its engine so `SpendGate.check(engine)` applies. Root cause 22 (`spike/rc-22`, rated whole): AI engines send units as an id-to-text object and read each answer back by id, so a merged or missing unit leaves only that unit unanswered; every failed unit of a chunk is asked again once, in one request; a charging engine still asks nothing again. Its review adds: positional engines (Google Free, Custom HTTP) keep a unit-by-unit rescue for a wrong-length answer; an answer naming an id that was not sent is unattributable, and a merge followed by renumbering is detected rather than stored one unit off; a free engine's unreadable whole answer still falls back unit by unit; the length-cap retry counts as the one re-ask; titles and shorter lines share the re-ask. On the A22, the Syosetu chapter must show keyed answers and well under 67 requests.
- **4, never pay twice.** Unit claims from `spike/rc-4`, plus the layer above it: part jobs in `TranslationRun` keyed without the backup and removed from the map before their results complete, `ShorterLines` and seam bands claimed the same way (this also closes root cause 18's new duplicate seam spend), and a unit that came back blank is not asked again by a waiting job.
- **5, one key from what is sent.** The unit key and the manga page key are both derived from the built `TranslationRequest`, glossary list included (ruled: yes), so no key restates the inputs.
- **9, consent.** The `Billing` that was shown is passed to the agree, in read aloud and the novel export; the payee digest is made only inside `Payees.of`.
- **11, every verb reports.** `enqueue` reports a released hold apart from an already-queued one; the queue screen, `TranslationQueueSection` and the glossary's Retranslate go through `TranslationActions` and show their outcome; a click test per ask dialog.
- **12, one judge at the cache.** Every image ask, the led reader and `ReadingCheck.transcribe` included, goes through `readAboutImage`; the raw-string ask is deleted.
- **17, restarts by plan key.** Keep the spike's key compare, but a settings change first stops sending at once (the old per-chunk check) and the probe then decides restart or resume, so no request goes out under an old key; the probe reuses the chapter's prepared text; switch writers announce once per series write through one lock. Ruled: from the next chapter.

### Wave 3, data (full treatment: spike branch, several skeptics)

- **1, translations follow a moved chapter.** The spike's single move kernel, plus a per-chapter record of the address its answers were keyed under, kept in `translation_chapter` (column and migration), `series.json` and the backup, set on a move and cleared on a renewal; a pending-move table drained after commit and at start, so a kill mid-move replays; jobs on a moved chapter stopped before the carry.
- **3, one invalidation.** The spike's `isCurrent`, but Delete renews from the database's epochs rather than the folder listing (the reviewer's regression on a missing folder); `renewEpoch` reachable only through the invalidation, chapter-name jobs included.
- **6, three-way storage answers.** One three-way result for every `TranslationFiles` read and for `finish`, built like the spike's `KeptPage`; `dropFinished` and `renew` report an unreadable record; a queue file that fails to save is retried and reported, never held silently.
- **8, one owner of a series' epochs.** The database alone (ruled); series.json becomes a copy rewritten after each commit and read only when the database has no row, so the two-step sync and the synced cache go.
- **10, glossary bounds.** The spike's `isStorable` for learned names and file imports; a migration removes stored learned rows that fail it; user terms restored from a backup or a migration are kept, and an edit never deletes a row whose replacement it refused. User terms unbounded (ruled).

**Done for 1, 3, 5, 6, 8 and 10 (merged `7ffbf7fe0e`, branch `wave/3-data`, 2026-12-23).** Rework A rebuilt on the merged waves 2 and 4: answers keyed by what was sent, the member source added whenever the engine can carry learned names (ruling 7(c), by engine rather than by request, since by request a newly learned name would change the key and pay again), old answers found under their old keys and re-filed, migrations 103 to 107, backup fields 12 and 13. Three skeptic rounds (data loss and upgrade, paid waste and keys, concurrency and parity; then two re-attacks of the fixes) found 23 faults, all fixed with a test seen red by mutation: among them a kill mid-copy adopting a cut-off copy (carries land under `.carrying` and merge onto a taken name), a series rename replay orphaning chapters, a carry leaving a run writing at the old address (now stopped and fenced, its in-flight answer kept in the cache), Translate again deleting first and making a chapter refuse shared answers for good (now an in-memory mark read as "only what was kept since", ended by finishing whole or a delete), a chapter's own file losing to another chapter's cache row, and migration 107 deleting a one-character supplementary-plane name. Refuted: the page read key's separator (the old source joins with a literal NUL). Full suite, `verifySqlDelightMigration` and both parity sets pass; the flaky renewal test was made deterministic (20 runs, 0 failed).

Left, in order:
- **C, D and I and what the A22 checks found are done (merged `c58beb80b1`, branch `wave/3b-again`, 2026-12-23).** Translate again and Retranslate this series set a mark per language (`translation_renewal`), and what the chapter was answered since is recorded by id (`translation_renewed`: paid, owed to its units file, filed, page kept, record kept), so nothing is told by file times. The old text shows, line by line and page by page, until replaced, and never counts as new. A mark ends only once every write it owes landed, refiled from the cache at the finish. Migration 108. The reader serves kept pages while the page models or an engine's own model are away, replans without dropping drawn pages, and asks a paid engine nothing for a model landing. A renamed series folder holds a `renamed-from` record, so I needed no column. Five skeptic rounds; what they found is in the branch's commits.
- **Checked on the A22:** migration 108 over real translations, the four test chapters opening with 0 requests; Translate again with the engine failing (the old English stays, the line says so, Retry), through a force-stop; a kill the moment one of four pages was replaced (every page still English, the rest finished, only the request in flight at the kill asked twice); translated marks on a series in volumes. **Not checked on a device:** a full disk mid-retranslate, a model landing with a chapter open, a novel's Translate again.
- **Accepted as is:** the writing lock held for a whole carry's copy; image answers and shorter lines tagged with the last chapter that wrote them; a moved chapter keyed by its old series address under 7(c); the `retired` literal after a downgrade and re-upgrade.
- **Device checks, done on the A22 2026-12-23** (benchmark build of `12c1c8baaf`; model requests routed to a counting server, proven by probes):
  - **Upgrade over a phone holding translations:** Test Pages JA, KO and ZH, the 86-page webtoon chapter and the Japanese novel chapter all opened translated with 0 requests. Old pages are re-filed under their new names once, byte for byte the same (73 of 73 compared); on the webtoon that takes about 3.5 minutes at some 2.3 s a write into a 454-file folder (O12), a page still waiting its turn showing its original until then.
  - **Combine as volumes, then handed back:** the units, pages, readings, finished mark and old epoch moved with the chapter, 0 page requests. Killed while a `.carrying` copy was half made, the original stayed whole and the next start finished the move with every file at its size. A combine renames the chapter with its volume, so its new name is asked once.
  - **Translate again with the engine failing** kept every old page and reading. **Delete translation mid-run** dropped the answers in flight, stopped the requests and nothing came back in 37 s.
  - **Clean install** (the build under its own app id, a pre-wave-3 backup restored, the translations folder copied in): 431 series restored, the chapters marked translated and shown with 0 requests once the page models were there. A backup made there matches the old one field by field but for what a restore holds back and the two chapter epochs the folder keeps itself. A 0.5-era backup restored too.
  - **Found, both older than wave 3, being fixed with C, D and I on `wave/3b-again`:** a series shown in volumes draws no translated marks or names (both types); a finished manga chapter shows its originals until the page models are downloaded.
  - **Not checked:** the queue's "not saved" line (needs an unreadable queue file, which a release-like build gives no way to make).

### Wave 4, behaviour, speed and parity

**Done for 13, 15, 18 and 20** (merged in `01269adfbf` from `wave/4-page-pipeline`): rework C rebuilt on the tip with every must-close item tested. Its skeptic found two faults in the seam retake, both fixed before the merge (`d7a9622e5f`): the retake under-counted its heap share by its own page, and took no claim, so two waiting runs could each pay for one band. Kept as tradeoffs: a strip window's larger tile reads up to 1.75 widths (old tiles 1.5), so strips about 880 to 1,600 px wide may lose small lines, unmeasured since no test chapter is that wide; and a band's read stays part of its claimer's batch read. On the A22 (benchmark build, Qwen3-VL 32B): Test Pages KO 14 requests, its ㅋㅋ lettered "haha"; Test Pages JA 35 requests (29 to 44 before), every balloon in English, the 1926 captions one block each, page 2's sound effects still Japanese as in every run; 광마회귀 chapter 1 queued and opened in the reader at once, 341 requests in about 31 minutes (339 in 26 alone before), so no band paid twice, peak 347 MB. **Done for 7, 14, 16 and 19** (merged in `1e3203b602` from `wave/4b-export-settings`): one export kernel for both types (`ExportWork`, `ExportRun`, `ExportIds`, `BookCredits`), a series' language and Improve English resolved once (`SeriesLanguage`), model rows following the disk (`OnDeviceState`), and the novel-only premises retired. Two skeptics found six faults, all fixed before the merge: an export with an engine not ready sent the chapter and let a paid backup answer (it now reads what is kept and sends nothing); a failed restore over a picked file deleted the only whole copy; a partly translated novel chapter exported as its original while manga kept its pages; a failing model re-read replaced a finished download's result. Left as is: a re-export killed mid-copy leaves the picked file partial, since the picker's grant ends with the process; a local manga now reads its files' ComicInfo language, so a zh or ko one has its kept pages read again once (recorded in manga-page-translation.md). On the A22: Test Pages JA exported as a CBZ with LM Studio off came back with all four pages translated, named Translated, its ComicInfo carrying the engine and the machine-translated mark. Not yet on a device: the three checks cause 14 owes (a local Japanese novel on Detect, a local manga whose ComicInfo says English, Improve English set to Default from the reader).

- **7, export reads what the reader shows.** One export kernel for both workers (lock, ids file written and pruned, Cancel, notices); the CBZ takes the run's own pages; `Off` means the same for both types.
- **13** (whole): the glyph count sites keep counting the long-vowel mark; a handed-back Han name counts as answered on zh and ja (ruled).
- **14** (whole): a passage is identified with its chapter's text; three device checks.
- **15** (whole): the viewer subscribes undispatched; a page added and removed between reads is still redrawn.
- **16** (whole): a cancelled download is re-read when it lands; a failed re-read never replaces the change's own result.
- **18** (whole): batch grouping counts the seam bands.
- **20** (whole): a read window is capped so the detector never shrinks it; the last two copies of reading order go through `Box.inReadingOrder`; `Planes` serves LaMa and manga-ocr too.
- **19**, the novel-only premises: fixed one by one from its list.

### Wave 5, tests and the rest

Root cause 21's tests, then the one-off defects not reached above. Then step 28, the replay harness.

**Reconciled 2026-12-23 against `196dde70f8`** (read-only agents, each open item re-checked on `wave/3-data`): of cause 21's 59 tests, 55 open, 3 fixed, 1 moot; of the 107 one-off defects, 101 open, 4 fixed, 1 fixed by wave 3 (the units file deleted before its `.old` sibling), 1 moot. Ticked below. Items are named by their position in each list (T for cause 21, O for the one-off list), counted from the top.

**P1 is done (2026-12-23): merged (`0be9657d33`), with `fa4b6ca932` on top.** O104, O26, O23 with O88, O37, O106, and O97 as a test. One skeptic, nothing blocking: no stored key changes with the glossary's order. Its finding that an Undo overwrote a name entered again since is the commit on top. On the A22: a deleted prompt came back in its place and still picked; a deleted name came back the same; both Clear buttons gave back the whole queue, failures included; Clear then Undo with a request in flight kept that one request and sent no second; a settings restore whose backup held Charges per use as off left it on. Left as it is: past eight unread outside texts, one the page read left without an answer goes unsaid (never seen in 2,027 answers; `manga-page-translation.md`). Not checked on a device: a power cut. T-A to T-H are being built on `wave/5-tests`.

Work list, one group a commit, in this order:
- **P1, data and paid guards, first:** O104 (the queue's whole-file write never syncs before its rename), O23 with O88 (a prompt, a glossary name, or the whole queue removed by one tap with no confirm or undo), O26 (a restored charges flag lands without its private address, so the paid ask is off), O37 (the numbered read's outside list is uncapped and each entry is a paid check), O106 (the page cap's 100 names come from an unordered read, so the list sent, and the key, can change). Check O97 (a region read alone asked again) on a charging engine.
  - *O104:* `File.writeTextWhole` (`WholeFileWrite.kt`) forces the part file to disk before the move, which covers its three callers (the queue, the restore report, the novel download index); check `LnPluginLoader.writeWhole`, a private twin, and fold it in if it is the same rule.
  - *O23 with O88:* delete at once with an Undo on the snackbar, the pattern categories and volume moves use (`showUndo`): a prompt comes back whole and picked where it was picked, a glossary name with all its spellings, kind, lock and uses, the queue's entries in their order with their failures. Both types share these screens.
  - *O26:* the charge switches (`customHttpCharges`, `aiCharges` of every preset) join `AppPreferenceCarry.saferValues` as `true`, so a restore can turn the ask on and never off.
  - *O37:* a named cap on how many outside texts of one page are read again alone, the largest boxes first; what is past it keeps the page's own answer. Take the number from the captured runs, so none of the test pages or the webtoon chapter changes.
  - *O106:* `glossaryOf` gets an `ORDER BY`, so the names under `MAX_PAGE_TERMS` are the same ones each time; a query change, no migration.
  - *O97:* `confirmed` on a region already in `askedAlone`: show with a test whether a charging engine is asked twice or the kept answer is read back, and fix only the first.
- **Tests, done (2026-12-23), merged from `wave/5-tests`:** all 55 open items, no app code changed and no bug found by them. One skeptic: it found a lost check that a finished download is no tap (it would have given a failed model another try with each saved chapter), now restored, and three names or cases that claimed more than they showed, fixed. The groups were T-A storage, backup and migration pins (T5, T7, T8, T26, T27, T36, T57, T58, after wave 3); T-B queue, run and verbs (T2 with T13, T6, T9, T17, T46 to T49); T-C library and migration flags (T10, T11, T33); T-D reader (T1, T12, T38, T39, T40); T-E glossary (T14, T28, T41, T42); T-F settings and the task banner (T15, T16, T31, T32, T34, T35, T43, T44, T45); T-G page pipeline (T4, T20 to T25, T50, T53 to T56); T-H engines (T3, T18, T29, T30, T59).
- **Defects:** queue (O6 and its sibling in `TranslationQueue`, O32, O44, O72 with O83, O96, O107); page reading (O1, O9, O24, O92, O95, O97, O100); erase and lettering (O5, O22, O90, O102, and the duplication O19, O20, O38, O75 with O76, O77, O78, O79); reader UI, both types (O10, O16, O25, O28, O29, O36, O64, O65, O89, O91); novel text and bilingual (O11, O17, O27, O70, O98, O105); read aloud (O3, O101); settings (O14, O31, O60, O93, O94, O99); glossary (O8, O30, O39, O57 with O58); browse titles and details dialogs (O4, O15, O85); export (O81 first, a privacy leak, then O13, O42); storage (O12, measure first; O103); engines (O18, O34, O35, O45, O69, O71, O82); dead code and duplication (O21, O43's `rereads` half, O47 to O49, O51 to O56, O59, O61 to O63, O66 to O68, O73, O74, O84); build and docs (O40, O80, O86, O87).
- **A cramped line whose shorter request fails, decided:** what a page has is always shown, over the older rule that such a page waits. It is lettered with the line as laid and is unfinished, and Retry asks for that line alone. A second reply with nothing usable for the line makes the page whole, so no engine leaves a paid Retry standing.
- [ ] **A line that meets its neighbour at every size is lettered at the smallest one for nothing** (`Lettering.place` shrinks it to `HIT_MIN` and it still lands on the neighbour). Open again: the first fix, keeping the largest size there, was undone, since it took "Stop!" beside a long line from 44% covered to wholly covered. To be compared by eye on `over_zh_mnd_p1`, `raw_ja_wtan_p1` and `raw_ja_wtan_p2`, whose pinned lettering it moves.
- **Defects, second batch, merged (2026-12-24, `821874d4f8`):** O3, O4, O8, O10, O11, O14 to O17, O25, O27 to O31, O39, O57, O58, O60, O64, O65, O70, O85, O89, O91, O93, O94, O98, O99, O101, O105. The rule behind the payment ones: an agreement to pay names its engines and ends with the translation it was given for, so Delete, Clear and Translate again stop outdated work before its next paid request. Accepted limits: O28 has no test; an online chapter hides the Translate offer while its run waits for unloaded pages; 60 refused Browse rows hold back older ones; an on-device engine that never returns makes read aloud wait until Stop; a free engine in the reader waits for a tap after a mid-request Clear; an EPUB export's agreement is not bound to deletions; dismissing its second ask leaves the empty file the picker made; some Custom HTTP key shapes are not masked, and a prompt word right after a colon is; on a full disk Clear drops the saved queue list, so it is lost if the app dies before a later save.
- **Defects, first batch, merged (2026-12-24, `8c6195eadb`):** O1, O5, O6, O9, O13, O19, O20, O22, O24, O32, O38, O42, O44, O72, O75 to O79, O81, O83, O92, O95, O96, O100, O102, O107, with the payment and page faults its reviews found. The rules behind them: one tap covers a chapter in the queue and every reader, and only an answer nothing could keep spends it; every bubble ends lettered or unread with Retry; an exported book's markup is an allow-list. Full run on the merged code, 17,316 tests, 0 failed. Replayed over 1,114 saved pages: no line lost, six pages regained one. **Accepted limits:** junk of two or more characters keeps offering Retry, one character read alone as a mark is dropped; phone-led reading with a full database pays one transcription a tap; "fuller" counts regions, not text; a one-character difference in nested blocks can drop a line; an always declined line or seam keeps offering a paid Retry; a strip bubble split across batches can read differently until Retry; an unfinished page hides after a DRAW_VERSION or font change; a short line can show twice beside a joined sentence; a queue file that cannot be saved either, and an export the system restarts, can each pay once more on a full phone; O83 a renamed chapter keeps its old name while the queue is open.
- **Defects, third batch, engine part, merged (2026-12-24, `c56b65f524`):** O18, O34, O35, O40, O45, O69, O71, O80, O82, O86, O87, plus page models that no longer have to arrive within the shared client's two minutes and whose Cancel ends the request at once. Reviewed at `bbf5ea9ed1`, the two commits after it read by hand; full run at `e86acfb6d7`, 16,685 tests, 0 failed. Accepted: a joined free Google answer that merges two lines and splits another keeps its count and is paired wrong; each try of a model download starts from zero. **Left to do:** once the first batch is merged, replace the `AiContract as AiEngine` import alias in `translate/page/` with `AiContract`. The two workflow edits have not run on GitHub.
- **Defects, third batch, visible part, merged (2026-12-24, `d3354c9f9e`):** cut-off Claude page answers, a short bubble beside a longer line, empty export files, a missing font, a failed novel chapter's kept lines and the wording items below. With it the rule that one tap pays once: `TapRecord` keeps each question an engine that charges answered to no use (cut off, blank, declined, unreadable), by the chapter, its last renewal and the page's index, and only another tap asks it again. It took five versions, since each earlier key was too wide (a line shared by two pages) or too narrow (a changed font). Accepted: two taps on one chapter pay once each; an app killed loses the record; pages renumbered under one tap may be asked once more. Not checked on a phone. Under way on `wave/5-visible`: a garbled page must not cancel the queue's own network retry, and Retranslate must reopen a chapter's name.
- **Third batch, added:** when Translate again itself fails, the details page says "Already in the translation queue" (`ChapterTranslationVerbs.queueNow`, found by reading, not reproduced). Reopening a partly translated chapter on a charging engine says "Shown untranslated" over mostly English text; it should say part of it wasn't translated. Delete translation's dialog says each chapter "is translated again when you open it", which is not so on a charging engine, where it waits for a tap.
- **Third batch, added from the reviews of the first batch at `dc17053e25` (traced, not run):** a novel chapter that ends as failed shows its original although paid lines are kept, a cut-off answer and a full phone included (`TranslationPlanning.shows` leaves out `ENGINE_FAILED`; show the lines with the failure line and Retry); on manga a cut-off text answer ends only its page, so a runaway model can be paid a full cap on each later page (`BAD_ANSWER` is not in `TranslationRun.FATAL`); dismissing the second export ask leaves an empty file (`NovelDetailsViewModel.exportEpub`); Translate again on a full database does nothing and says "queued" (`TranslationStorage`, `cache.renew` throws after the runs were stopped); Clear or Delete on a full disk may free nothing, because the database is cleared before the files (needs a full data partition to confirm); `to:English` is masked in an address and `TOO_LONG` is hard-coded English.
- **Third batch, page items added (traced at `47351c29ad`):** a bare short line (え, 네) with its own page answer still goes with no Retry when the join of its two blocks is refused and the character occurs in the longer line, so a join must not cover a block whose own short answer `answered()` left out; in `PageReader`'s restore loop a copy with no English counts as saying the line, so count only a box with lettering; `Lettering.place`'s size change was reverted, compare by eye on `over_zh_mnd_p1` (10 to 17 px), `raw_ja_wtan_p1` (10 to 25) and `raw_ja_wtan_p2` (10 to 31), never covering a neighbour more than the smallest size does; O90, decided: use the bundled font's key when the chosen font file is missing.
- **Third batch, found on the A22 (build of `3420040c9c`, 2026-12-24):**
  - [x] **The names list feeds invented text into page reads.** `PageReader.numberedPrompt`, `missedPrompt` and `ReadingCheck.retranslate` list every glossary term of the series (`MangaPageTranslator.pageTerms`), since what a page holds is not known before it is read, where a novel lists only the terms its text holds (`GlossarySwap.listed`). The model also hands whole balloons back as names (`ヨワドサキ ハンウケテ オトマジョ！ オターヨダ`, `先生` = doctor), which `GlossaryTerm.isStorable` takes up to 40 characters, and then copies those lines into boxes holding other text or none ("Areare, Omi-sama!" on a skyline, on Test Pages JA page 1). Measured by asking the recorded questions of page 4 as sent and with the list cut, on the local model: the page read repeated a listed line in 7 of 17 boxes against 0, and the three single-box reads in 3 of 6 answers against 0. On Test Pages ZH and KO, whose 9 stored names are real ones (`花蓮`, `김민철`), the same comparison showed no copying: 2 of 35 single-box answers and 6 of 87 page boxes held a listed name with the list against 1 of 35 and 4 of 78 without, each where the text itself says it. So a list of real names is harmless, and the harm comes from sentences and misread lines stored as names, worst where the lettering is hard to read. Fix to weigh: (1) do not learn a name that is a whole text of the page or a sentence; (2) a single-box read lists only terms its first reading holds, and none where it had none; (3) the page read lists the user's own terms and only learned ones that pass (1), with names already stored held to the same rule when listed. A real name must still be spelled the same from page to page, so check that on the murim chapter. Done by the design below (`PageNames`). Page 4's question replayed on the local model, against its hand-read text: 43 to 49% of characters wrong and 5 to 8 boxes repeating a listed line with the whole list (3 runs), 35 to 41% and 2 to 4 with the new one (6 runs), 34 to 41% and 1 with none. The lines still repeated are short misreads no rule on the text alone tells from a name (`ナノンヨウカネ`, `サアシロニアルタベ`); deleting them is the user's. Every real name of the murim, ZH and KO pages stays in the page read's list.
  - [x] **Invented text on art stays lettered though the second look finds none.** Test Pages JA page 4: the page read gave a stretch of a pig's head (panel 20, no text in the original) a line like a caption's; the phone's recognisers doubted it, the engine read the box again and answered no text, and `ReadingCheck.checkedRegions` keeps the first reading, since `ReadingCheck.retranslate` hands back null for `RegionAnswer.NO_TEXT` and for a failed read alike. The art was erased and lettered over, and the re-read paid for and ignored. Fix: tell the two apart, and drop a region over the art (no bubble, no balloon) that both the vote and the engine's own second look say holds no text; one in a bubble keeps its first reading. Done by the design below, in the whole-page reader only. On the A22 (build of `ea5e0e9c2b`, Test Pages JA translated again with Check page readings on, 31 requests): the pig's head and page 1's skyline stay as drawn, with four single-box looks answered blank, and no line repeats another's. The katakana of pages 3 and 4 is still mostly romanised by the local model.
  - [x] **A mark read alone as a character stays.** (looked at, left as it is) The same page, panel 19: a stroke of the pig's face was read う, "Ugh", by the page read and again alone (`markChecked`). The model repeats itself, so asking again will not settle it; see whether the phone's recognisers do. They do not settle it for every language: on that stroke PP-OCRv5 reads `NyS` and manga-ocr dots, but Korean's recogniser reads nothing on 23 of the murim chapter's 29 sound effects, 10 of its 12 one-character ones, so dropping on their silence would lose real sounds. With Check page readings on, the second row of the design's lower table now covers a Japanese or Chinese one: it is read again and goes if that read finds no text (the mark's own question found none 6 times of 6, the second look read うっ or おっ some of the time, so it is not certain to go). With the check off it stays.
  - **Design for the three items above (names, invented text, marks), 2026-12-24.** Decided on 748 recorded page answers with a names list (803 names, 106 distinct), 275 names from novel answers, 86 murim pages and the test pages read by the phone's own models on the PC, and replays on the local model. Every names list sits after the point a question's key is cut at (`ImageAnswers.questionOf` drops all from `AiContract.SPELLINGS` or `NAMES`), so no stored key, `READ_VERSION` or page decision changes and nothing is asked again.

    | A name | Learned from a page | In the page read's list | In a single box's list |
    |---|---|---|---|
    | The user's own, reads as a name | n/a | yes | yes |
    | The user's own, reads as a passage | n/a | yes | yes, since a term the user typed is no model's misread |
    | Learned, reads as a name | yes | yes | only where the first reading holds it |
    | Learned, reads as a passage (stored before) | no | no, the row stays in the glossary | no |
    | A whole text of the page, one word of a kind the question asks for (`이자하`, `中華民國國防部`) | yes | yes | as above |
    | A whole text of the page, several words or another kind (`sfx`) | no | n/a | n/a |

    A drawing boxed whole is told the names its wider crop read, since its first reading holds only a part. A passage holds a sentence mark (an ASCII comma only beside Japanese, Chinese or Korean, so `Mr. Smith, Jr.` is a name), or more than 10 kana with no break, or more than two spaced words of Japanese or Chinese. Longer pure katakana gets no allowance: the recorded misreads are pure katakana of 11 and 12 too (`ヒロマニフルエテギルヒ`, 36 times), and the same lines come back with a long vowel mark on other reads, so that does not tell them apart either. The real names it costs were `パイナップルサーファー` and `サーラインストラクター`. A page the text engine translates learns by the same rule (`ChapterTranslator`). Of the 106 page names that refuses 21, none a real name, and of the 275 novel names 4 (a three-word title, a nickname and two misreads).

    A region over the art of which neither recogniser reads a character is read again too, in the whole-page reader: a silent recogniser disputes no character, so the vote passed it without a second look. That is one more request for each such region of a page with Check readings on, and 1 of the 74 true regions below.

    | The second look | Over the art, neither recogniser reads a character of it | Otherwise (in a bubble, a character heard, Korean) |
    |---|---|---|
    | Text with its translation, doubted less | takes it | takes it |
    | Both fields answered, both blank | goes | keeps its first reading |
    | Text without a usable answer, Latin letters, a field left out, garbled, failed, cut off | keeps its first reading | keeps its first reading |

    A reading of marks alone (`ーー！`) is never unheard, and drawn lettering `PageReader.wholeDrawings` read whole neither goes nor is looked at for silence, as the engine has read it twice. The led reader keeps every text: `ReadingCheck.TRANSCRIBE` never says to answer nothing where there is no text, and a thinking model can end with empty content, so its empty reply proves nothing, and its wording is part of the key.

    Korean has one recogniser, which reads nothing on 23 of the murim chapter's 29 sound effects, so its silence proves nothing. On 74 true Japanese and Chinese regions the two recognisers together missed every character of one (`ズーン`), which the second look read 8 times of 8.
  - [ ] **One word left in the original inside an English line.** 4 of about 1,540 saved novel lines (`Unfamiliar魔族, unfamiliar human beings.`), 1 of them in the 244 lines translated on this build. The line counts as answered. Measure on more chapters before deciding whether a line is worth asking again; on an engine that charges it would be paid for twice.
  - [x] **A gasp handed back as it was is refused as untranslated.** `「……っ！」` (chapter 248) has no word to translate: っ, ッ and ー are its only letters. The model returned it unchanged in 3 of 4 replays (ッ for っ in the other), `EchoedAnswers.isEcho` took that for a skipped line, and the chapter ended "Part of this chapter wasn't translated" with a paid Retry for it. Fix: a line whose only letters are such marks is answered by its punctuation, without a request where that needs no key to change, else by accepting the echo with the marks taken off.
  - [x] **A gasp answered in words before can show as its punctuation.** On an unfinished manga page, an answer in words that an earlier single-bubble read gave a gasp is no longer looked up, since `PageReader` asks nothing for such a bubble; it stays stored, but what was paid for is hidden. Traced, not run. Look for a kept answer first (`Consent.KeptOnly` asks no engine), and read the marks as punctuation only where there is none.
  - On the A22, build of `ea5e0e9c2b`: chapter 248, left unfinished by its gasp, opens as translated whole with no request; the EPUB export's options wrap; its ask reads "Export 2 translated chapters?", charged only for text with no saved translation, and Cancel sent nothing; Translate again's ask keeps its own words.
  - On the same build, Test Pages KO translated again with its first answer cut off, "Charges per use" on: page 2 finished, the queue listed the chapter as failed, opening it sent nothing and offered Translate, and that tap sent 3 requests, all for page 1. The failed row then went, and two older rows of other chapters stayed.
  - [x] **A free image reader's cut-off page is ranked as one paid for.** `chapterResultOf` and `MangaReaderPages.paidCutOff` ask whether any engine of the plan charges, so with a free reader and a text engine that charges, a cut-off page read is named before a network fault beside it, though Retry pays nothing for that read. Only the order of two reasons is wrong: the words name no charge, and such a plan is never tried again unasked. A result would have to say which engine failed it, the text engine or the reader, from the page through the run to both places, and a text cut-off on a free engine beside a reader that charges is the same fault the other way. Built as that: each part's result says whether the engine that cut it off charges (`PartResult.paidCutOff`), and the queue, the reader and a tap's end all rank by it.
  - [x] **A cut-off page read is called unreadable.** The same check's row read "the engine's answer couldn't be read", not "cut off at its length limit": `ImageAnswers.of` turns a `CUT_OFF` failure into null like any unreadable answer, and `PageReader.unreadable` (thrown by `read` and `readNumbered`) and the repeat of a question answered in this run say `BAD_ANSWER`. So the rank that names a paid cut-off first never sees one from a page read. Keep the code the question failed with and throw that. A wrong reason only; what is asked and charged is right.
  - On the same build, the queue row an older build left as "Part of this chapter wasn't translated" (the Syosetu novel's chapter 253) went on Retry with no request, and the chapter opens translated, with no note that part is missing and no request.
  - On the same build, a 93-page webtoon chapter queued before "Charges per use" was on: Retry asked for the charge first, then 232 requests over about 23 minutes, none sent twice, no crash. 92 pages finished; page 71 is the fault below. Three lines cross a page break (pages 27/28, 40/41, 56/57): joined from the kept images, each reads as one bubble with no cut letters and no Korean left.
  - On the build of `c094d70b8d`, Retry on that chapter finished it: one request for page 71's spot (answered as no text again) and one for the chapter's name. Page 71 is the only page kept with a spot mark, its fret pattern is untouched and its bubble lettered. The series' own page could not be opened: this source gives one address in its lists and another in search, so search opens a second, untranslated copy of the series, and the first is no longer listed. That split is the source's.
  - The same chapter from scratch on that build, through the copy search opens: whole on the first run, 218 requests in 20 minutes. Page 71 again kept a spot, and the reader's line reads "Translated from Korean by ..., 1 spot left as drawn" with nothing on the page.
  - [x] **Quoted speech comes back as broken JSON, and the paid lines in it are thrown away (found on the A22, 2026-12-25).** A chapter of 487 lines ended short of five, all speech in 「」, and took three Retries: the first got one of five, the second three of four, the third the last. The model writes the speech's own curly quote where JSON needs its straight one (`"5": "“…Kingdom.”}`, `"2": “Yes.”`), and `AiContract.salvaged` keeps only a line whose quotes are straight. Replayed on the local model: the Retry's five lines broke in 12 of 12 answers, with the English whole in each. A forced JSON schema is worse (the last line swallows `}, "`), a prompt rule on quotes broke 6 of 8, "keep 「」" broke 1 of 8 and left Japanese in ("Doga, desu"). **Taking the speech marks around a whole line off before it is sent, and putting the target's own back on the answer, was whole in 8 of 8.** Design: do that where a unit is sent (both types' text requests), the kept answer still found by the source text so nothing paid is asked again; and, as the backstop for quotes inside a line, salvage a line between its own id and the next where both stand in order, whichever quote closed it. Accepted answers must never move one line off. The salvage should take given keys, not only numbers, since step 30's name lists are to be keyed by name. Built as `SpeechMarks` and `AiContract.misquoted`. The same requests replayed: 048 kept 30 of 40 lines as the app was and 40 of 40 as it sends them now, 041 75 of 80 then 80 of 80, 043 80 of 80 both ways; the new salvage alone reads every line of the old answers. The salvage still takes numbers only, since "the next id in order" is a number's rule. Not checked on a phone.
    On the A22 (2026-12-26, `60325ccfee`): chapter 240 of the same novel, 507 paragraphs, finished in 25 requests with no Retry, every answer sound JSON with all its lines, none sent twice; its speech stands in “ ”. A chapter translated before the fix keeps the 「」 its model wrote, as kept text is not rewritten.
  - [x] **The same broken quote in a page answer** (checked 2026-12-26, no fix). Real in the parser: one curly quote in place of a JSON one loses every bubble of a page answer. Never seen: none of about 11,000 page answers in the local logs. A repair was tried and dropped, as it took quote marks off sound paid answers (`"“Wait,"` read as `Wait,`) and was slow on long runs of whitespace.
  - [x] **Speech of dots alone keeps its Japanese brackets** (A22, 2026-12-26). A line such as 「……」 has no letters, so it is never sent and stays as written among lines in “ ”. It now takes the reading language's marks as the chapter is rebuilt for showing (`TranslationSegments.rebuild`), in a chapter most of whose text is translated; no request, key or kept file changes. A manga bubble of dots alone is left as drawn, so it has nothing to mark. Not checked on a phone.
- [x] **A chapter's saved text can be replaced or lost in two rare cases** (executed on the JVM, 2026-12-25). A chapter move replayed over shifted chapters (1 to 2, 2 to 3) loses one's units file, and a folder listing that misses the file once lets the next write replace it. Both lose paid translations, so they get the full data-loss treatment. Failing tests are controls in the first storage review of step 30's spike.

  *Cause.* Both writers act on something they cannot check. Two moves can wait for their carry at once (relinked twice, or an Undo made while the first could not be carried), and were carried as one set of renames, though the second may start where the first ends: a replay sees only names, so `2` reads as the old chapter 2 whether or not chapter 1 has landed there (units, pages, the finished marks and `series.json` alike). A write merges with what the kept listing showed, then replaces whatever file it finds under the name, the one that listing missed included.

  *What no verb does.* No single move takes a chapter to an address another one of the same move leaves: Organize files names a volume by a name free in its folder and a series by one nothing holds (`organizePlan`, `organizePlanFor`), its Undo reverses the same two sets, both relinks go to a folder nothing holds, and a regroup changes no chapter's address. The row step moves one chapter at a time and would fold two such rows together, so one set of renames is never carried for it either.

  *The one rule, whose file is this address's now.* Answered by the pending rows alone, in the order written (`List<PendingCarry>.keptBy`), by the series' address and the chapter's, as the folder finds a file, never by the series' row. A file at an address is the chapter's that the first pending row leaving it carries; it is the chapter's there now only where no pending row leaves it. What is still on its way to an address came by the rows landing there after the last one that left it, each followed back the same way from where it started. Four things ask it:

  | Asked by | Answer used |
  |---|---|
  | Filing (units, pages, records, finished marks) | an address still being left takes nothing but what the chapter leaving it writes before its carry, told from another by the rows: any other has its own row there now, or where a later carry from there leads |
  | Delete translation | the files where the chapter's own are, and the rows bringing them |
  | Reading finished marks | none at an address still being left |
  | A clear | everything is gone, so every row goes with it |

  *Design, moves.* A run of the replay holds only rows that do not start or land where an earlier row of it did, so no run lands where it starts and one made twice finds nothing left to move. After a run that fails, only later ones sharing a series' address with it wait; the rest are carried. A delete and a clear replay what is left, since either may have removed what stood in the way.

  *Design, writes.* `TranslationFolder.replaceListed` refuses to replace a file its kept listing does not name in any letter case, one set aside by a write a kill cut off included, and forgets that listing. The units are then merged once more by a fresh listing in the same call. What is refused twice is kept in memory and goes in with the chapter's next write, and the chapter is not recorded finished until it does. A page is exempt: its key says what it holds. A carry takes a folder's files only where two listings agree on them.

  No new table, column or file format.

  Steps:

  1. The two controls ported, and sweeps over a SAF folder that dies before every write, hides a file from one listing, or refuses one rename. Check: red on the code as it was.
  2. The runs, and a failing one holding back its own series alone. Check: the sweep, and a move of another series carried past one that never holds.
  3. The rule, in the four places above. Check: a decision table of moves waiting and the chapter deleted, a second series at the address left, a mark read there, a page kept after a clear.
  4. The refused write, set aside and any letter case included, merged once more, and owed until filed. Check: `TranslationFolderListedFileTest`, `TranslationFolderSafTest`, `TranslationStorageTest`.
  5. One mutation round, then the full gate, then translation.md.

  A carry under way leaves out rows a delete or a clear dropped since the replay read them, and a delete drops its rows only once the files are gone. A kill between the two is harmless: the replay finds nothing at the old address.

  On the A22 (2026-12-26, `a2a070f60b`): none of 1,488 kept files changed on install and start, a novel chapter left part way the night before went on from where it stopped, and its write touched only its own file and the finished list. A local series moved with its translation has not been tried there.

  Left:

  - A file missed by a listing at Delete translation stays on disk, which loses nothing.
  - A carry that never holds fails the pages of a chapter at an address it leaves as not stored, and that chapter stays unfinished.
  - What is owed goes with the process, so a manga chapter whose units were refused to the end of it has them only in the cache.
  - What is owed is kept by the chapter's row id, which can be used again: another chapter given it gains only stray entries in its file.
  - What is owed has no size limit while every write is refused.
  - Delete translation and Clear translations wait for the replay after them.

  - [ ] **The series' logo is lettered with a made-up reading.** Page 1's drawn title (환생천마) got "Tan Saeng Jeon Pa Escape Heaven Demon" beside it. Low: the logo itself is left alone. Ground it with the logo-heavy page check.
  - [x] **A Korean page with a pattern read as text still never finishes.** The page stayed "Part of this chapter wasn't translated" with a Retry that could do nothing, and so did a Japanese or Chinese page with Check page readings off, or with the pattern in a bubble. The owner ruled that such a page is done, its spot left as drawn and named in the reader's menu alone (question 11 below, with its table). Nothing of it is checked on a phone yet.
  - [x] **A led block answered in Latin letters is asked again on each Retry while something else holds its page back.** `LedPageReader` read such a reply as no text but kept only a blank one, so on an engine that charges it was paid for once a Retry until the page was whole. The reply is now kept (a free engine's second one). As it can be a refusal of a real line, the block is no longer dropped unsaid: it is left as drawn and counted in the reader's menu, and Translate again asks anew. Marks or digits alone are kept too and make no spot, nor does a kind switched off. Every question that only refines a page's first reading keeps its reply by the same rule (`ReadingCheck.transcribe` and `retranslate`, `SecondReadings.refined`), that reading staying lettered; only a blank one is asked again on Retry. Where the region has no English yet, only a reply its asker uses is kept, one judge deciding both, so Retry asks each such question again, once a tap on an engine that charges, until the region is answered. English that only holds some original letters still counts as English here, so the replies about it are not bought again.
  - [x] **Each Retry asks the same question again for a page with a pattern read as text.** Page 71 of that chapter: the page read gave a wall's fret pattern as a sign, text "口 …", no translation. Asked alone, the model answered no text at all. `PageReader.reread` settles a `NO_TEXT` reply only for a region with no original, so the region stays unanswered, the reply is not kept, `MissedText.isLeftOut` holds the page back, and Retry sent that one question again for the same answer (seen once: 1 request, still "Part of this chapter wasn't translated"). Charged for each time on an engine that charges. Proposed: keep the reply, so the question is never sent again, and let the region go where a second witness agrees there is no text (the phone's own recognisers). `ReadingVote.isUnheard` is no such witness here: Korean's lone recogniser never settles it, and this page is Korean, so a rule for one recogniser is needed, or another witness. Where they do read text the page stays unfinished, but Retry must still not pay for an answer it has. Check what a Retry can then do for such a page, and the same loop for a led block, a seam band and a blank block.
  - [x] **A failed queue row outlives the chapter it is about.** A chapter that failed in the queue and is then finished by Retry in the reader stays listed as "Couldn't translate", counted in Settings too; only the queue clears it (`TranslationQueue`, `QueueState.Failed`). Its own Retry sends 0 requests and removes it. Drop a failed entry once its chapter is recorded whole, for both types.
  - [x] **The EPUB export dialog squeezes "Original and translated"** into a chip four lines tall with its words broken, since the three chips share one `Row` (`NovelExportDialog.kt`); the row should wrap (`FlowRow`), as should the chapters row for longer languages.
  - [x] **A chapter a runaway paid engine stopped is blamed on the network** (from an earlier review, confirmed in the code). `chapterResultOf` ranks a network fault above a cut-off answer, `ChapterTranslator.translate` lets a backup's fault replace the main engine's, and the manga reader keeps the last page's failure (`MangaReaderPages`, `failures`), so Retry may pay for runaway answers again with no word of why. Design below.
  - [x] **A chapter name with nothing to translate is asked for** (found on the A22). `Chapter 1` of a Japanese series read in English cost a request of its own on an engine that charges and came back `Chapter 1` (`ChapterNameTranslation.translate`).
  - [x] **`TranslationRun`: `order.associateWith(results::getValue)` throws if a part has no result** (same review). Does not hold: a part enters `order` before it is either settled as kept or sent on, every part sent on is answered or named `Failed` by the end of the run, `work` gives one result per read, and all three real `read`s give one per part (`recorded.map` in `MangaPageTranslator.read`, `List(count)` in `PagePipeline`, `NovelSubject`'s one part); a failure anywhere ends the run by its own exception before the line is reached. Left as it is.
  - [x] **The export's ask names a charge for chapters that cost nothing.** With both chapters kept whole it asked "Translate 2 chapters?" and named the charge, then sent nothing: `NovelDetailsViewModel.exportEpub` counts every chapter on the device. The ask has to stay, since a finished mark does not make a chapter free: answers are kept by engine, model and prompt, so after a change its lines are asked again, and knowing which needs every chapter's plan. Fix the wording instead: ask about exporting that many chapters translated, and say that only text with no translation kept is charged. The same line fits the Translate verbs' ask for a selection that holds finished chapters; Translate again keeps its own, as it pays for all of it. Check the manga export for the same ask.
  - [x] **The Lettering font row reads "null" when the font's file is gone.** `SettingsTranslationScreen.fontItems`: the stored value is in no entry, and `ListPreference`'s default subtitle formats the null. Name the font that is drawn instead (the bundled one, `NovelFontManager.isGone`); Drawn text font has the same default, Caption font shows a fixed summary.

  **Design for why a page read failed, and a gasp's kept words.**

  *Why.* `ImageAnswers` keeps, with each question's last answer of the run, the failure it came to (`Came`), and gives it back: thrown where an engine that charges is asked the same again, read by the page reader and the led reader (`ImageQuestions.whyUnanswered`) where both tries of a free engine came to nothing. The last try's failure is the one named, as the page ended on it. `ImageAnswers.of` still answers null for an unreadable reply, so nothing else is asked, dropped or kept.

  | Tries of one question | Named before | Named now |
  |---|---|---|
  | Charging: cut off (asked once) | unreadable | cut off |
  | Charging: garbled, or malformed | unreadable | unreadable |
  | Charging: declined, asked again by another batch | unreadable | declined |
  | Charging: network or limit, asked again by another batch | unreadable | unreadable: named as itself, `SecondReadings` would end the page's other questions on it |
  | Free: cut off twice | unreadable | cut off |
  | Free: garbled, then cut off | unreadable | cut off |
  | Free: cut off, then garbled | unreadable | unreadable |

  | Where the code is read | Effect of cut off for unreadable |
  |---|---|
  | `chapterResultOf`, a plan that charges | named before a network fault; the queue tries neither again on its own |
  | the same, a free plan | ranks with unreadable, below a network fault, so the free retry stands |
  | `TranslationRun.fatalOf`, the text engine already stopped under the tap | would end the run at that page, so it counts a text answer's cut-off alone (`PartResult.Failed.ofText`) |
  | `SecondReadings` | neither ends a page's questions; a first cut-off there still leaves the page partly blank, as before |

  *Words.* A bubble of marks the page's read left unanswered is looked up under the question `PageReader.reread` would ask (`keptAboutImage`). It keeps its own original and takes the English alone, so nothing that reads the original later asks anything new. Over the art it is asked as before.

  | Kept for the bubble's question | Lettered |
  |---|---|
  | words (`Ngh!`), whatever original they came with | the words |
  | marks alone (`...!`) | the punctuation, or the page would count it as English |
  | one character of a script the page has none of (`응` on a Japanese page) | the punctuation, as an asked reply is refused (`isForeignMark`) |
  | no text, or nothing | the punctuation |
  | anything, where the page's own read gave words | the page's words |

  A region lettered so says it (`PageRegion.keptWords`): Check page readings leaves it out, and a cramped one is never sent to be shortened, on a redraw from the page's record either. The mark is left out of a record where false, so records and their keys are as they were. A gasp the page's own read lettered is checked and shortened as any region.

  **Design for text its own read finds none in.** A region the page read gave an original but no translation is asked about alone (`PageReader.reread`). A reply with both fields answered and blank (`RegionReply.isBlank`) is an answer, so it is kept like any other, whether or not the engine charges, and is never asked again. The text then stays as drawn and holds nothing back, by question 11's table: no witness on the phone can say which of the two reads is right (its recognisers can agree on other characters than the page read's, and read no Hangul), so none takes text off a page.

  A question already kept without an answer is asked once more, then kept. No key or `READ_VERSION` changes. Translate again asks everything anew, this question too.

  The same loop elsewhere, by the code:

  | Question | Asked again for a known answer? |
  |---|---|
  | A seam band's region | was, as the band is read by the same `PageReader`; closed by the same change |
  | A block the page read left blank | no: with no original, its blank reply was already kept |
  | A led block | not for a blank reply, which is kept. A reply in Latin letters counts as no text but is not kept, so it is asked again only while something else holds the page back |
  | A cramped line's shorter English | no: refused twice when sent alone, it is kept as answered no shorter (`ShorterLines.settled`) |

  **Design for the wave of marks, failed rows, the export dialog, the cut-off and chapter names.**

  *Marks.* `SoundMarks` holds the letters that say no word: っ ッ ｯ, the long marks ー ｰ and Korean ㅡ, and the voicing marks written after them. A line is one of marks when it holds at least one and no other letter or digit. Its answer is its own punctuation: long marks become a dash, the rest go, and where nothing but brackets is left an ellipsis stands in. It is worked out when a job loads, never sent and never stored, so no key is made or changed.

  | Line | Into | Answer | Why |
  |---|---|---|---|
  | `「……っ！」`, `ッ！！` | en, zh, ko | `「……！」`, `！！` | marks only |
  | `っ`, `「ッ」` | en | `…`, `「…」` | nothing readable left |
  | `ー`, `ーー!`, `ㅡㅡ` | en | a dash for each | drawn out, or a divider |
  | `あっ`, `え`, `うん`, `ん`, `ぁ`, `네`, `ㅋㅋ`, `一` | any | asked as now | a word or a sound with letters |
  | `3ー1`, `Aっ` | any | asked as now | a digit or another letter gives the mark a meaning |
  | `っ` | ja, or a rewrite in its own language | asked as now | written in the target |
  | `~`, `〜`, `...` | any | left as now | no letter, so never sent |
  | marks with an answer in words kept (`Ngh!`) | en | the kept answer | paid for |
  | marks with marks kept or handed back (`ッ` for `っ`) | en | its punctuation | reads as no answer today |
  | marks in a page whose English is polished | en | its punctuation | not sent to be polished either |
  | after Translate again, short of whole, earlier `Ngh!` held | en | `Ngh!` until whole | a paid line stays until its replacement |
  | marks beside at least one line answered or held from before | en | its punctuation | shown with the rest |
  | marks, with nothing else answered or held | en | none, the chapter or page stays its original | punctuation alone is no translation |
  | `っ` with a zero-width space or BOM | en | `…`, the character kept | it shows nothing |

  Novel lines, titles, names and manga text go through the same `EchoedAnswers` and `Stored`. A manga page whose engine reads and translates at once is judged by `RegionAnswer`; only how the *page ends* takes the rule (`MissedText.isLeftOut`), since `PageReader` uses the old answer to tell a stroke of the art from text.

  | Marks on a page | Asked about again alone |
  |---|---|
  | in a bubble, handed back or left blank | no, their punctuation answers them |
  | over the art | as before: a stroke is often read as one, and goes where that read finds nothing |
  | in a bubble, but the phone's recognisers read another character | yes, the reading is in doubt and not its answer |

  *Failed rows.* `TranslationRun` tells of every run that ended whole (`whole`), not only of a new finished record: a rewrite records none, and reopening a chapter recorded earlier heals a row left from before.

  | Entry when its chapter is whole | Becomes |
  |---|---|
  | failed | dropped, from the count, the last run's failures and Clear's Undo |
  | queued, held | kept; its own run finds everything stored |
  | running, which then ends as failed though the chapter was whole meanwhile | dropped, not listed |
  | failed, and the run that ended whole was stopped by Clear, Delete or Translate again | kept |
  | failed, and the run that ended whole was into another language than the one read now (an export pinned to it) | kept |

  *Cut-off beside a network fault.*

  | Engines | Errors | Told as |
  |---|---|---|
  | none charges | cut-off and network | network, which the queue tries once more itself |
  | one charges | cut-off and network | cut off; the queue never retries these by itself |
  | any | storage, or a refusal every page would meet, beside either | as now, that first |
  | main charges and is cut off, backup fails on the network | both on one part | cut off |

  *Names with nothing to translate.* A manga chapter's name always goes in a request of its own, a novel's with Translate chapter names separately on, so `Chapter 1` of a Japanese series cost a request on an engine that charges and came back as it was. Such a name asks for nothing: it runs as one nobody agreed to pay for, so one kept earlier still reads as it was answered, under the same key. Letters tell the script and not the language (`Dai 1-wa: Deai` is no English), so only what is certain is left: a name with no letters, and into English a bare English label with its number.

  | Name | Into | Asked |
  |---|---|---|
  | `12`, `#3` | any | no |
  | `Chapter 1`, `Ch. 12.5`, `Vol. 2 Chapter 7`, `Episode 3`, `Ep 3`, `Part 2`, `Volume 1` | en | no |
  | the same, with an answer kept earlier | en | no, and the kept answer shows |
  | the same | es, fr, vi, uk | yes, each has its own word |
  | `Chapter 5: The Encounter` | en, es | yes, it holds more than its label |
  | `Dai 1-wa: Deai`, `Chapitre 1`, `Tập 3` | en | yes, not an English label |
  | `第1話`, `Chapter 1 出会い` | any | yes |

  A novel's name sent beside its text costs no request of its own, and a title is asked of an engine that never charges (`TitleTranslator`), so both stay as they are.

  *Export dialog.* Its two chip rows wrap (`FlowRow`), so a chip keeps its words on one line.

  *Open lows.*
  - [x] A failed row whose chapter is run as another merged copy keeps its row: the run is told under the copy's id, the row holds its own. `TranslationQueue.finished` now settles every row read from that copy (`QueueSubject.readFromCopy`), both types. A row whose own source is gone, with no copy on the device, is matched to the copy a download fetches, as the reader opens that one, and the queue's plan, the ask before a charge, Translate again and Delete now go to that copy too (`QueueSubject.translatedAs`), where the queue ran the row as its own chapter, which always failed, and could ask to pay for one translated already. The link to a copy counts by the run it was made for, so a copy finished again after an unmerge hides no failure, and a held row leaves the queue once its chapter is finished elsewhere. A row queued under a source chip is translated as that source's copy alone (`QueueEntry.ownCopy`), and a novel source that is installed but did not load keeps its rows, told from a removed one by what it was last loaded from (`LnSourceIdentity.origin`).
  - [x] A run that ends whole before the queue is created is missed (`changedKeys` names nothing of the first map it sees), so a failed row it finished stays until the chapter is next opened or tried again. `TranslationRun.whole` now starts from an empty map, so the queue is told of every run ended whole since the process began, and settles only what is older than that run (`TranslationRun.wholeRun`).
- **Accepted from the same reviews:** a strip can show a cut bubble's text twice until Retry; an answer that repeats an id or names an unknown one is discarded whole, since its lines cannot be placed; deleting the queue file before Clear or Delete can lose the list of queued chapters if the app is killed before the next save, never a translation.
- **Paid lines thrown away for tags the model invented (found on the A22, 2026-12-24; fixed in `8ab08f236e`, `4f2315d0e6`, `ffb6d3687f` and `183752268f`, the rule and its costs in `subsystems/translation.md`; on the A22, build of `65f72cd422`: chapter 250 finished with one request of its 19 missing lines, and chapter 248, never translated before, took 17 requests for 321 lines, none twice, and lost one line, the gasp below; still owed: a manga chapter):** the contract every AI request ends with describes formatting tags (`<b1>...</b1>`, `AiContract.TAGS`) though most requests hold none, and the model copies the example onto plain lines, mostly dialogue. `TranslationSegments.accepts` refuses an answer with a tag its line does not have, so a right translation is paid for, dropped and left in the original. Measured on the recorded requests of Mushoku Tensei chapter 250 (no line has a tag), local model, two runs each: 22 of 180 lines came back with invented tags, and 0 of 160 with the rule left out; on the phone the chapter ended with 35 of 551 lines missing, and still some after Retry. Manga lines go through the same contract. Fix, both halves: (1) send the tag rule only where a line of the request holds a tag; (2) take tags a line does not have off its answer before `accepts`, keeping the words, while a line's own tags stay checked as now. The contract must not enter or change a stored key, so nothing paid for is asked again. Check: the recorded requests replayed, and that chapter on the A22.
- **Dialogue handed back untranslated (found on the A22, 2026-12-24):** an AI engine returned every line of a dialogue-only request in Japanese, and Retry sent the same request, so a charging engine would be paid each time for no answer. Replayed on the local model, as sent today 100 of 100 lines came back unchanged; with the request's last message led by an instruction to translate, 0 of 195 did. A reply with one missing quote mark also lost its whole batch. Fix: the lead on every contract request, and a broken reply salvaged per id. **Merged** (`2e148fc9d0`, `6a7de65706`, `08b5d49dc0`), after two reviews that found lines stored one off and drafts stored as answers, both fixed; still to check on the A22 (Retry on the chapter with 25 Japanese lines). Accepted, since a missing line can be asked again and a misplaced one never is: an answer ending on a blank, or with a gap in the middle and short at the end, keeps about 1% fewer right lines (up to 4% with uneven lengths); lines after a misquoted one are dropped when the last ids are missing too; a merge the lengths cannot show is missed as before; a cut answer with words before its object gives nothing. For the third batch: after a cut-off answer from a charging engine the lines it kept are stored but a novel opens in the original (`TranslationPlanning.shows` takes only `NOT_ASKED` and `INCOMPLETE`); a Claude image answer cut off as a bare list can read as a page with no text (`regionsIn`).

### Device checks

Each wave ends with one A22 pass over the checks its causes list (the spikes name 30, none run yet): the reader paths on Test Pages JA, KO and ZH and the murim chapter, the novel paths on the Syosetu chapter, and the queue, export and delete paths, on a benchmark build.
## Open questions

Questions 1 to 6 were ruled by the owner on 2026-12-22, each as recommended: (1) the unit key covers the glossary list an AI engine is sent; (2) the database alone owns a series' epochs, with `series.json` rewritten from it after each commit and read only when the database has no row; (3) a manga answer that hands back a Han name counts as answered on a zh or ja target, as for novels; (4) settings outside the plan key apply from the next chapter; (5) lettering orders a mixed tall and flat pair by `Box.inReadingOrder`; (6) user-entered glossary terms get no length bound and are never dropped on a restore, while learned names and file imports are bounded.

7. **Learned names and the answer key (blocking wave 3, rework A).** Ruling 1 puts the glossary list an AI engine is sent into the key. For your own terms that holds. Learned names grow as a chapter runs, so keying them makes every reopen miss its own answers and pay again, and leaving them out (as the spike did) lets one series' learned spellings reach an identical sentence in another series now that the key holds no series. Options: (a) key learned names, accepting re-pays; (b) leave them out, as the spike did; (c) leave them out but add the series to the key whenever the request carried learned names. Recommendation: (c), because it keeps the no-re-pay property inside a series and restores the isolation between series, and a learned name you edit becomes your own term, which is keyed. **Ruled (c)** by the owner on 2026-12-22. "The series" is the member source a chapter is read from, since each member of a merged series keeps its own glossary, so two members' differing spellings never share an answer.

8. **How long one tap counts (ruled by the owner, 2026-12-25: (b)).** A tap on Translate covers that chapter until its translation is deleted or an answer cannot be stored. Two things therefore still send a request without a new tap: (i) leaving and reopening a chapter after a failed request (network, limit, declined, garbled) sends that one request again, once per return and with no limit; (ii) after a chapter finishes whole, a later settings change or files deleted outside the app translate it again under the old tap. Options: (a) keep it so; (b) a tap ends when its run finishes whole, and after a failure the engine answered (declined, garbled, left out) the reopened chapter waits for Retry, while a network or limit failure, which charges nothing, still resumes by itself; (c) a tap ends with every run, so each return needs a tap. Recommendation: (b), because it stops repeat charges without making you tap after every lost connection.
    - Ruled with it (2026-12-25): the same ask lets one tap count for more chapters, by presets or a number typed in. "This chapter" picked each time it opens, then this and the next 5, 10 or 25, or a number; only chapters of this series with no finished translation count; the agreement holds for the engine and model the ask named, and a change of either, a runaway stop or a refused key ends it; the reader's menu shows how many are left, with a way to stop; it is saved, so closing the app does not lose it. Free engines need no such ask.
    - Those chapters are translated as they are reached, the next one made ready ahead, so nothing is paid for a chapter never opened. Selecting chapters on the details page still queues them at once.

9. **What a finished chapter shows after you change the engine or model (ruled by the owner, 2026-12-25: (b), and further).** Its translation is kept, and switching back shows it again at no cost, but under the new model the chapter counts as untranslated: read aloud asked to pay for one that already had a whole translation, with the original as the only other choice. Your rule that a paid chapter stays visible until its replacement exists covers Translate again only. Options: (a) keep it so; (b) show the earlier model's translation, marked as such, until the new model's exists, with Translate offered beside it. Recommendation: (b), because changing a model is not asking to lose what you paid for.
    - The ruling: a chapter translated whole keeps showing its translation after a switch. The new engine or model works on the chapters translated after it, and on this one only when the user asks for it to be done again. Read aloud, export, the queue and the chapter list read it as translated too, and none of them asks to pay for it.
    - To settle in the design: a chapter only partly translated when the model changes, and a change of the target language or the prompt, which are not a change of engine or model.

10. **A runaway paid engine on a queued chapter (ruled by the owner, 2026-12-25: (b), the queue pauses).** An engine that charges is stopped for the tap at its second cut-off answer in a row. Options: (a) the queue goes on to its next chapter, as built, so each later chapter with its own tap may pay two caps before it stops too; (b) the queue pauses and says why, until it is resumed. Recommendation: (b), because a model that runs away on one chapter usually does so on the next.

11. **A page held back only by a spot the engine then calls empty (ruled by the owner, 2026-12-25: the chapter counts as translated, the spot stays as drawn, nothing is shown on or over the page, and only the reader's menu says so, on its translation line).** The page read gives a spot text but no translation, the engine asked about that spot alone answers that it holds none, and the phone cannot settle which is right (always so on a Korean page). Retry sends nothing for it any more, so it cannot help either. Options: (a) the chapter stays "Part of this chapter wasn't translated" until Translate again, as built; (b) the chapter counts as translated, the spot stays as drawn, and the reader says so. Ruled (b), in the menu only: (a) offers a Retry that can do nothing, and a note on the page is worse to read with than the spot is.
    - Built: `PageRegion.foundEmpty`, set by `PageReader.reread` on the kept blank reply and cleared by any answer (`PageRegion.answeredBy`), as lettering drawn into the scene is read again whole after its own read (`PageReader.wholeDrawings`). `MissedText.isLeftOut` no longer counts such a region, so its page, its seams and its chapter end whole when nothing else is missing; `PagePipeline.isLeftOut` does, so the erase leaves it alone.
    - Decision table. An *empty spot* is a region with an original and no English (`MissedText.isLeftOut`) whose own read answered both fields, blank. A line of sound marks is none, as its punctuation answers it.

      | The page holds, beside its answered text | Page ends | Retry sends | Menu |
      |---|---|---|---|
      | an empty spot in one of the page's detected boxes: any language, Check page readings on or off, in a bubble, across a page break, over the art where its text is four characters or longer | whole | nothing | counts it |
      | shorter text over the art (`PageReader.markChecked`), or text the page read gave outside every box (`confirmed`), its own read blank | whole, the text dropped, as before; no spot | nothing | nothing |
      | a spot whose English was its original handed back | whole, that lettering dropped | nothing | counts it |
      | an empty spot and a line unanswered, garbled, declined or cut off | unfinished | the other question | the reason, as now |
      | a spot whose own read is garbled, leaves a field out, or gives text with no English | unfinished | that question | the reason, as now |
      | paid English that still holds original letters (`Rumble ゴゴ`), its own read blank | whole, its English lettered, as before; no spot | nothing | nothing |
      | nothing but empty spots | whole, kept as a page left as it was, so it shows its original | nothing | counts them |
      | a spot of a kind left as drawn (Text to translate) | whole, as before | nothing | nothing |

    - The spot is left as drawn wherever the page is drawn: from the read, from its record, in a strip's tile and on a page break's band. It takes no answered text inside its box with it, as drawn lettering would. A spot across a page break is counted once, by the page above, and hides no half a page answered itself. Two small miscounts are left: a spot across a break is counted though one page lettered its own half, and two halves with no region across the break count as two.
    - After Translate again a whole new reading always takes the old page's place, so a page, its neighbours and the bands across its breaks letter one reading. Before it is lettered and recorded, each of its empty spots is looked up in what the page (or, for a spot across a break, the band) was read as before (`HeldText`). Two boxes are the *same place* where more than half of either lies in the other, the erase's own rule (`Box.overlap`); only empty spots are looked up, on a charging engine and a free one alike.

      | The old record, at the empty spot | The new reading ends with there | Menu |
      |---|---|---|
      | a line with English in the same place | the old region whole: its original, English, box and kind | nothing |
      | the same, but new English covers more than half of the old line's box, several new lines together (a line joined of two blocks, one now lettered anew and one empty) | its own English and the spot | counts it |
      | the same, new English covering half of the old line's box or less (a sound effect in the bubble's corner) | the old region beside the new one; an old line there covered over half by it stays out | nothing |
      | a line across a break that meets a line one of its pages lettered at that edge, or a page's line its seam's new line would stand in for | the new English and the spot | counts it |
      | several lines with English in the same place | each of them once, the spot gone | nothing |
      | one line in the same place as several spots | that line once, the spots gone | nothing |
      | a line with English elsewhere, where the new reading saw nothing | the spot; the old line goes, as an invented one or one Find text no longer finds must | counts it |
      | a line there with no English, its original handed back, or sound marks' punctuation alone | the spot | counts it |
      | no record, or one that does not decode | the spot | counts it |
      | the folder cannot tell | the page fails, nothing is replaced | the reason |

      Half exactly counts as not covered, so the old line comes back. A page read in another batch than its band is not known when the band is kept: there the old line is carried, and is marked (`PageRegion.carried`) so that `Seams.own` drops no line the page lettered for it; the two may then overlap. A carried line found cramped is lettered with the shorter English kept from before Translate again, asked nothing (`ShorterLines`).

      The second run and a restart ask nothing in every row but the last, as the new record holds what was carried over. A spot across a break is looked up in the band's old record alone, as the band is kept, so both pages letter it from there, each its half; one on a page never takes a line that ran across a break. A reading still short of an answer is not touched, and stays behind the old page as before. The erase needs the old marks of the lettering under a carried line where Find text has changed since, so they are added inside its box alone, and only where both masks are of one size. A carried line of a kind left as drawn is recorded and not lettered, as any such line is. A cleaned page has no empty spots.
    - A region with no English of its own says nothing in another's place: the page reader drops an answer as "said already" only for a region that has English (a listed copy, a stroke's copy, a line the others say between them, a refused join's answer). A copy in a box far too short for it, or listed outside the boxes, is set aside unasked and settled last, once every read alone is in: it goes where the text it copies has English by then, else it is lettered with the English it came with, one from outside the boxes read alone first as any such text is, or dropped unasked where it is in no script of the page's. A short answer mostly inside another region's box still goes as a stroke of it, whether that one has English or not: kept, it would stand in the way of the whole reading of drawn lettering.
    - The count is a mark after the picture's end (`reikai.spots:` and one byte, `PageMarks`), alone in the file of a page of nothing but spots, only where there is a spot, so a page with none keeps the bytes it had and an older kept page counts none. The reader sums it over the chapter's pages it has shown, so on a chapter read online it grows as pages load. Novels have no spots: their text is the source's own, never read off an image.
    - The kept blank reply settles its region (`Reread.settled`, `madeOut`), as a stray stroke read alone does, so in a refused join it no longer stands in the way of the join's own answer.
    - The third witness of `9c553105ee` is gone; keeping the blank reply stays. A review ran it dropping real text and calling the page finished: where both recognisers read other characters than the page read did (ドドドド against ゴゴゴゴ, small kana, voicing marks, Han variants), where the engine had read the text twice, and (traced) where one tile of a Korean strip holds no Hangul. So `wave/5-pagereasons` is merged only as part of this branch.
    - Seen by the same review, older than this work: `PageReader.markChecked` and `confirmed` let text with no translation go on one blank reply, with no witness: short sound effects over the art, text the model gave outside every block, and copies. Traced, not measured on real pages.
    - A page left unfinished by an older build finishes under the next tap, not unasked: no build before this branch kept the blank reply, so such a page needs its one question asked again either way.

### Design: what a tap pays for (questions 8, 9 and 10)

Branch `wave/5-taprules`, cut from `15273d5c96`, merged in `7a5abf1d24`. Parts A, B and C are built one after the other, each for both types; D is built on them.

**A. A runaway engine pauses the queue.** A tap counts an engine's cut-off answers in a row and stops it at the second (`Tap.cutOff`), but every queued chapter has a tap of its own, and a novel chapter's run ends at its first cut-off, so no novel chapter would ever reach two and a queue of them would pay one cap each. The queue therefore keeps one more count over all its taps (`CutOffs`, the tap's own counter taken out as a class), and pauses at the second in a row, whichever chapters gave them.

| Cut-off answers in a row, one engine that charges | The queue |
|---|---|
| One, in any chapter | goes on |
| Two in one manga chapter, or one in each of two chapters (either type) | pauses, and says why |
| One, then an answer that gave all it was asked for, then one | goes on, as the tap's own rule does |
| Two, given to a reader under a tap the queue holds | pauses: it is the same tap |
| Two, given to a reader's own tap | goes on: the queue asked nothing |

| While it is paused so | |
|---|---|
| The chapter that gave the second | carries on to its own end (its backup may finish it, and the engine is stopped for it) and is then listed as failed or taken off as done, so nothing is left to ask again under its tap |
| Other chapters running beside it | stop at their next request, as in any pause |
| Resume | clears the reason and the count; the failed chapter waits for its own Retry |
| A restart | still paused, with the reason |
| The user's own Pause, a full phone, the daily time limit | pause with no reason shown, as before |

**B. When a tap ends.** The refusals a tap remembers stand as they are; what is new is when nothing at all is paid for under it any more.

| How a run of the chapter ended | The tap |
|---|---|
| Whole, whoever ran it | ended for that chapter: a later settings change or a deleted file waits for Translate |
| Short, and every part left was answered to no use (declined, garbled, left out, cut off) | closed for that chapter: a reopened chapter sends nothing and shows the same failure with its Retry, which is a new tap |
| Short, with any part left by a network fault, a limit, a refused key or full storage | stands, so the chapter carries on by itself, and what was answered to no use is still not sent again |
| Left halfway, paused, or planned again under changed settings | stands |

What was answered to no use is kept with the chapter, not only on its tap, or the next tap to reach the chapter (an agreement for chapters to come, a queue loaded after a kill) would pay for the same question again. It is kept per question, as rows of the translation cache tagged with the chapter, so a part that met only a network fault carries on; the schema does not change.

| | The chapter's rows |
|---|---|
| Translate, Retry, queued by hand, a translated export | forgotten: the user asked for this chapter |
| Translate again, Delete translation, Clear translations | forgotten |
| Reached under an agreement for more chapters, or loaded with the queue after a restart | stand |
| A row that cannot be read | counts as answered to no use |
| A row that cannot be written | the tap pays for no more |

A tap counts for a chapter's place (`placeOf`), so Translate again opens a closed one. An export's one tap closes a chapter at a time.

**C. A finished chapter after a change of engine.** A key is a hash of everything sent, so an old engine's answers cannot be found from the new settings. Each answer's key is therefore noted by its text as it is kept, in the units file the answer is in (`KeptNote`), with the engine and what it was asked under; a manga chapter notes the decision its pages were kept under. No key, prompt or version changes, and an older build reads the file as before.

| Changed since the answer | A line or page already translated | One not yet translated |
|---|---|---|
| Engine, model, backup or page reader | shown and counted as translated, credited to the engine that wrote it | the new engine's, under a tap where it charges |
| The prompt, or the language translated from | the same | the same |
| A name in the glossary | asked again, as now: the change is meant to reach the text. Once another engine has been picked since, it stays | the same |
| Font, erase or kinds lettered | drawn again for free, as now; a page an earlier engine drew stays as drawn | the same |
| The language translated into | shows its original and offers Translate, and the earlier language's text comes back at no cost when switched back | the same |

- *A partly translated chapter* keeps every line and page it has, and only the rest is asked of the new engine. Asking for the whole of it again would buy the paid lines twice, and hiding them until then would lose them; Translate again redoes it whole.
- *Another target language* is another translation: text in the old one is no answer to the reader, and read aloud would speak it in the wrong voice.
- *A chapter translated before this was built* has no note, and gets one the next time it is opened under the settings that made it.
- *The queue* holds a chapter for a charge only once nothing kept makes it whole.

**D. One tap for more chapters.** An agreement is a series, the engines the ask named (`Payees`, which hold the account and model) and how many chapters are left. It is one per series, and lives in a file of its own under `noBackupFilesDir`, which neither the app's backup nor Android's copies.

| | |
|---|---|
| The ask | a reader's Translate, where an engine charges: This chapter (picked each time), this and the next 5, 10 or 25, or a number. Free engines translate at once as now, and Retry, the details page and the queue's own ask are for the chapters they name |
| Tapped before under the same engines | counts nothing: it was sent all a tap pays for, so it waits for Retry or Translate |
| Counts one | a chapter of the series that is shown waiting for Translate and is not recorded finished. A chapter kept whole, already in the reading language or without text counts nothing |
| When | as it is opened, and the next one as the reader reads ahead. A manga chapter read online is counted as it is opened alone, since its pages are not fetched ahead |
| Order of saving | the count is saved before the chapter may pay; where it cannot be saved the agreement ends, so a kill never gives a chapter back |

| Ends it for good | How it is seen |
|---|---|
| None left | as the last is counted |
| Another engine, model or account | the engines that charge now are no longer those it names |
| A runaway stop, or a refused key | the tap of a chapter it counted says so, a key refused before the backup answered too. The cut-offs in a row are counted across its chapters, as the queue's are |
| An answer nothing could keep | the same: each later chapter would lose one too |
| Clear translations | at once |
| Stop in the reader's menu | at once, and for a chapter made ready that is not on screen: a request already out is kept, nothing more is sent. The chapter on screen goes on to its end |
| Translation switched off | does not end it: nothing is asked meanwhile |
| A file unreadable, of another form, or naming other engines | read as no agreement, and deleted |

**Accepted from the last review:** the row that closes a chapter holds whatever model a tap for the next chapters is on, so such a chapter waits for Retry there too; the rows of a series deleted from the library stay until the cache drops them; a migration and a restore carry no rows, so what was answered to no use may be asked once more there; forgetting the rows of thousands of chapters queued at once is unmeasured.

## Device results

On the A22 (benchmark build of `f8854c8c7e`, Qwen3-VL 32B over USB):

- **Waiting:** 광마회귀 chapter 1 took 26.3 minutes for 339 requests; the model was busy 11 of them. The other 15 are the phone's own work and the gaps between requests, since pages run one after another (a lead: overlap a page's on-phone work with the next page's read).
- **Memory:** peak 812 MB (Java heap 155 MB, native 449 MB), with 308 MB free on the phone and 1.6 GB in swap; no crash or kill.
- **Frames:** a library scroll was about 99% janky both during and after a chapter, with a library update running both times, so translation is not the cause; a separate item for a trace.
- **Interruptions:** a force-stop mid-chapter, a cut connection to the engine (the chapter failed with "couldn't reach the engine" and a Retry), and the model unloaded mid-request (LM Studio reloads it on the next request) each finished without reading a page twice, apart from the one request in flight at a force-stop.
- **Phone restart mid-chapter:** the queue entry survived the restart and the queue started the chapter again on its own (WorkManager) before anything was opened; no page read was asked twice. It found a defect: the restart came back before the engine was reachable, the page's Check readings re-reads failed for the network and were only logged, and Retry drew the page without them and counted the chapter done with no request and no sign that part of its reading was skipped (logcat `ReadingCheck`: "Check readings' re-read failed: TranslationFailure"). Added below as a one-off defect.
- **Minified build:** the benchmark build used for every device check is `initWith(release)`, minified and resource-shrunk, so manga pages, the queue, the interruptions and the novel chapter were all checked on minified code.
- **Novel chapter (Japanese, Syosetu, installed for this):** a 28-page chapter translated in about 95 seconds with 67 requests, peak memory 343 MB, and reads correctly. 67 requests at 20 paragraphs a request is a lead worth counting before the fixes (retries or echo checks?).
- **High findings on the phone:** the ONNX telemetry provider is registered and `libonnxruntime.so` loads on the main thread at every cold start (here its telemetry client fails to start, so nothing is sent; cold start 1,309 ms to compare after the fix); on the queue screen, agreeing to a held paid chapter leaves it held.
- **Mutation sample:** the audit's tests lens mutated tests by reasoning and confirmed 59 tests that cannot fail or pin mocks (root cause 21); real mutation runs come with each fix, since every fix's test is mutated before it lands.
**Paid translation rules, A22, 2026-12-25** (benchmark build of `7a5abf1d24`, a counting proxy, "Charges per use" on, 無職転生 chapters 234 to 240 and 환생천마 144화):

- **The ask:** opening an untranslated chapter sent 0 requests. The ask offers this chapter (preselected), the next 5, 10 or 25, or another number; with 2 typed its title counts 3 chapters.
- **As read:** the open chapter finished (22 requests), then the next was made ready by itself. The menu read "1 more chapter to translate as you read"; Stop let the request in flight end, removed the line, and nothing more was sent, on opening that half done chapter either.
- **Cut-off answer:** the reader stopped after one, gave the reason and Retry; Retry sent only what was missing. 47 requests over both chapters, no two alike.
- **Engine whose every answer is cut, in the queue:** two of three chapters failed, then the queue paused with "the engine's answers keep running past its length limit, and each is charged"; the third was never sent, nothing went out while paused, and Resume took up the third alone.
- **Another model picked:** the finished chapters of both types stay shown, credited to the model that made them, 0 requests; the next, unfinished chapter waits for Translate.
- **Page 71's empty spot:** the chapter now ends translated, "1 spot left as drawn" in the menu only, 0 requests.
- **Found:** quoted speech lost from paid answers (its own box), and the menu line's wording (below).
- [x] **"Not finished yet" where nothing was started, or all is done.** A manga chapter already translated says it, with Translate beside it, for up to about 13 seconds while its kept pages are looked up; a novel chapter never asked for says it always, since `ChapterTranslationService` sets `partly` for any text it shows (its marks-only lines count as translated). Now a manga chapter on the device that nobody asked for says nothing until a page is known to be missing (`TranslationStatus.Reason.CHECKING`), and a novel chapter is partly translated only where a line on screen reads in other words (`TranslationSegments.Rebuilt.hasTranslation`), so its name or its marks-only lines no longer count. Not checked on a phone. Left: a manga chapter read online keeps the old wording, so one with kept pages shown says it before the rest are looked up, with Translate beside it. A line kept from another chapter of the series is translated on screen, so it still counts. On the A22 (2026-12-26, `84618f3949`): a finished 93-page chapter read "Translated from Korean" from the first moment the menu showed a line, nothing sent.
- [x] **An untouched novel chapter still says "Not finished yet" where it borrows a few stock lines** (A22, 2026-12-26). Lines like "Yes." and "I see." answered for another chapter of the series are found by their text, shown, and filed for this one as it opens (6 to 8 lines in each of three untouched chapters; nothing sent). `partly` is any one such line, and whose answer it was is not kept once filed. Proposed: the reader's line says "Shown untranslated" while under a tenth of the text reads translated, by the lengths `rebuild` already counts; `partly` itself stays, since the bilingual view and exports need any line. Small; after step 30's stage A, which edits the same files. Built (`Rebuilt.isBarely`, `Original.barely`); a manga borrows no line, as its pages are kept whole by their picture.
- [ ] **The details page on the A22 (step 30, 2026-12-26, "Charges per use" on, Qwen3-VL 32B).** Held: opening or reopening a page sends nothing; the ask's counts matched what was sent (2 requests for the texts, 11 for 215 names, manga and novel alike); Stop sent nothing more and the next tap asked only for the rest; Show original held through a rotation; a chapter opened from the list shows the name bought there and does not ask for it again. Found and fixed on the way: no name was ever sent on an engine that charges (the names of a request counted against it before it went out; the test engines skipped the gate's second check, and now make it), and answers under names the model wrote in simplified characters were all thrown away (3 of 160 names in a repeat, whole requests of 20 twice on the phone). Share and a search from the title use the original. With Translate details pages on and an engine that costs nothing, a page starts by itself, Stop and leaving it each end it. Left to check: Translate while the list loads, an engine or language changed under an open ask or failure, a renamed local series. Numbered names held on the build of `0c50ca8a9f` (2026-12-27): of 141 names left on a webtoon's page the app wrote 140 itself, and one request went out, for the one name that is not a number. Every automatic setting and Charges per use are off again there.
- [x] **One name whose label the model always changes is paid for at each tap** (A22, 2026-12-26: `第八十一話「シルフィの過去」` always comes back as `シル菲`). Sent alone it can be no other name's answer. Fix: with one name sent and one label back, take it where most of the label is the name's own. Built as `NameContract.tied` and `ChapterNameTranslation.label`; not yet seen on the A22.
- [x] **Names that are only a number in the series' language are paid for** (A22, 2026-12-26: `2화` to `222화` of a webtoon, 221 names, about 12 requests). `nothingToTranslate` knows only English labels. Into English the app can write `Episode 2` itself for `N화`, `第N話`, `第N章` and the like, in digits, for nothing. Rule to settle when built: which word each label gets, and that a name already bought still shows. Built as `ChapterNameTranslation.label`; seen on the A22 (2026-12-27, one request for 141 names, the 80 bought before kept).
- [x] Test only: `ReaderTranslationModelsTest` failed once in a full run (2026-12-26; other full runs that day passed). `mockIoDispatcher` leaves `Dispatchers.Default` mocked but not yet stubbed for a moment, and a coroutine left running most likely reads it then (read from the trace, not reproduced), which takes mockk's original-call path that throws. Any of the 103 test files using the helper can draw it. `521227cfcd` replaced the mockk stubs with one hook reading one volatile pair, so setting the test dispatchers up and taking them down are each a single write, with no half-made state for a coroutine left running to read, and `MockIoDispatcherTest` fails a test that mocks `Dispatchers` through mockk again.
- [x] **Translate again could show the old text as the new, or a name could be bought twice, by the clock** (found through three `ChapterTranslationServiceTest` cases failing now and then in full runs). When an answer was paid for and when a chapter was given Translate again were read off the phone's clock and compared, so both in one millisecond, or a clock set back between them, came out the wrong way round. With the clock held still all three cases fail every time. `RisingClock` now gives each time later than every one stored or read before it, for lines, page answers and names of both types.
- [x] **A full cache dropped a freshly paid answer first after the clock was set back**, so one kept only there was bought again. `last_used` was the phone's clock too, and the cap drops the lowest. It now comes from a `RisingClock` of its own, begun at the newest use stored, read once per app start.

**Second defects batch, A22, 2026-12-24** (benchmark build of `da3209da94`, a counting proxy in front of the local model, "Charges per use" on):

- **Novel reader:** opening and reopening an untranslated chapter sent 0 requests. One tap, then leaving: the request in flight finished and was kept, and nothing more was sent until the next tap. That tap finished the chapter without resending what was kept.
- **Delete translation during a run:** 0 requests after it, and the reopened chapter offers Translate.
- **Read aloud in the background:** it stops at an untranslated chapter, names the model in the notification with Translate, Read original and Stop, and sends nothing. With the model changed back while it waited, pressing Translate sent 0 requests and read the translation already kept.
- **Browse:** the Latest button as text, clock and hidden, the clock's tooltip, and full names with the tags below, all as designed. No IReader source is installed there, so the format label was not seen.
- **Not checked:** Clear translations (it would wipe the phone's test translations), EPUB export's second ask, and the manga paths, which wait for the build with both batches.

**Third batch, visible part, A22, 2026-12-24** (benchmark build of `ff6bc676bf`, a proxy that can cut or blank an answer, "Charges per use" on), novel chapter 250:

- **Cut-off answer:** the tap sent 2 requests, the second cut; the run stopped, the translated lines stayed with "the engine's answer was cut off at its length limit" and Retry. The 15 lines whole before the cut were kept, and Retry sent only the rest.
- **Unusable answer:** the same, with "couldn't be read". Reopening after either sent 0 requests.
- **From the queue (chapter 252):** nothing sent before the ask was agreed to, 2 requests with the second cut, and opening the chapter in the reader afterwards sent 0 and showed the kept lines.
- **Over the whole chapter:** 551 lines in 29 requests; the only lines sent twice were the 25 the two spoilt answers had lost, once per tap.
- **Found:** the invented tags above. Also to check: a chapter with nothing translated on screen says "Not finished yet" where it was never asked for, probably since a line it shares with another chapter is kept.
- **Manga, Test Pages KO, on `65f72cd422`:** Translate again asked first and sent nothing before the yes, then 13 page and bubble requests. All dialogue and captions came out in English; a tiny drawn laugh beside a head stayed. Reading the finished chapter sent only a request for its name, "Chapter 1", which was already English (with the text builder, skipped from then on).
- **Queue:** a chapter whose second answer was cut stopped there with the reason, and its row's Retry restarted that chapter alone and left the other failed rows. Lines whole before the cut were not sent again. The retry ended with 5 lines missing; Translate in the reader sent only those 5 and finished the chapter.
- **EPUB export, internal storage:** Translated asks before the picker; declining, and backing out of the picker after a yes, sent and wrote nothing. Saving wrote both chapters in English from kept answers, 0 requests.
- **Pause and resume (chapter 252):** Pause let the request in flight end and sent nothing more; Resume finished the chapter. 480 lines went out, none twice, and the only ones asked before were the 8 the cut-off answer had lost.
- **Lettering font:** a finished chapter was drawn again in Lora, then in a font added to the fonts folder, with 0 requests; the original shows for the seconds a redraw takes. With that font's file deleted and the app restarted, both pages showed at once as they were lettered.
- **Still to check:** Retry while neighbouring pages translate, a font changed while a line is failed, export with no chapters. The A22 has no memory card, so export to one is not checked; storage full waits for an emulator, since filling the phone would make Android clear other apps' caches.

**First and engine batches, A22, 2026-12-24** (benchmark build of `3420040c9c`, local model):

- **Dialogue lines:** the chapter that had 25 lines in Japanese filled itself in on opening, 349 of 349 in English and none blank, asking only for the missing ones. A chapter never translated before: 244 of 244 in 13 requests.
- **Translate again on a manga chapter, opened while the queue ran it:** the old English stayed until the new pages landed; no crash. Pages 1 and 2 read right; page 4 showed the invented text listed above.
- **Show original and back:** 0 requests.
- **Engine unreachable mid-chapter** (the link to the model cut after 3 answers): the run ended in under 30 seconds, the old English stayed, and the reader says "couldn't reach the engine" with Retry. The queue does not start the chapter again by itself, as designed for an engine that fails rather than a stopped job.
- **Retry after it:** 27 requests, none for page 1, whose answers were in before the cut.
- **EPUB with original and translated text** (two downloaded chapters): every file parses, no outside link, script or embedded object, each paragraph followed by its English, 0 requests. No footnote was in it.
- **A bubble the model skips:** with one box a page left empty and every single-box answer broken by a proxy, the rest of each page was lettered, the gaps stayed Japanese, and "Part of this chapter wasn't translated" offered Retry. Retry with honest answers sent single-box reads and two text requests, no page read, and filled them. It also lettered invented text on page 1, the names list item above.
- **An engine that charges** ("Charges per use" on, the local model, requests counted by a proxy): opening an untranslated chapter sent 0 requests and offered Translate. Left after its first page was answered, it sent nothing more, and coming back sent 0 until Translate was tapped, which did not ask for that page again. Opened once finished: 0. Translate again in the queue asked first, naming the model and the extra reads; the app killed after page 1 went on by itself when reopened, read page 1 no second time, and repeated only the one single-box question that was in flight.
- **Not checked:** cancelling a page model download, which would mean deleting the models the phone holds.

## Root causes

The boxes under root causes 1 to 20 and 22 were read against `bb6bafb980` on 2026-12-25: 73 were fixed by the waves and one stays by design. The seven then left open are fixed since on `wave/5-leftovers`, root cause 17 by comparing plan keys, as its fix above names.

The 244 confirmed findings (110 from the audit, 134 of its 246 unverified lows that a second round of skeptics could not refute; 112 refuted, in the ledger) grouped by the mechanism that produces them, merged from three independent analyses (data and storage, money and the run, shape of the code). 138 findings fall under 21 causes; 106 are one-off defects, listed after. A fix removes the mechanism; patching each finding while the mechanism stays is what this list exists to prevent. Causes 1 to 18 and 20 are spiked one at a time in their own worktrees (branch `spike/rc-<n>`): every finding gets a test that fails first, then the structural fix, and the spike counts only if all go green with no per-finding special cases.

### 1. Translations are keyed by address, and nothing that changes a row's owner or address carries them

**Mechanism.** Where a chapter's translation lives is computed from the owning row: the folder is type/source/hash(series url) and each file is hash(chapter url), deliberately so a reinstall finds them. The local move kernel (combine's regroup, Organize files, Relink) carries history, overrides, copy marks and tombstones with the rows but has no translation step, so the paid translations stay under the old address and Translate pays again. The same per-verb resolution means a verb that skips QueueSubject.translatedAs (export) addresses the row's own chapter instead of the merged copy the translation is kept under.

**Fix.** 1. One resolver from a row to the chapter its translation is kept as (translatedAs), used by every verb: queue, delete, both exports. 2. Give the move kernel a translation carry: moveChapter and renameRows call one app-layer callback that moves the translation_chapter rows in the same transaction and the folder files under the folder lock after commit, recorded so a crash replays it (the folder_behind shape). 3. One conformance test runs combine, organize, rename and relink and checks a translated chapter is still found without a request.

**Band-aid to avoid.** Mapping export ids through onDeviceCopies inline in exportSelectedPages, or a one-off folder rename inside Organize files, leaving Relink, Combine and the next move path stranding paid translations.

- [x] Combine strands every paid translation of the series combined in, so Translate on the kept series pays for them again `app/src/main/java/reikai/data/local/CombineLocalVolumes.kt:213`
- [x] Organize files and Relink change a local series' address and chapter urls without moving its translations `data/src/main/java/reikai/data/local/LocalChapterMoveRepositoryImpl.kt:148`
- [x] Relink KDoc claims everything keyed by the address moves, but translations do not `app/src/main/java/reikai/data/local/LocalSeriesRelink.kt:93`
- [x] Export translated pages skips a merged series' row whose on-device copy is another source's chapter `app/src/main/java/eu/kanade/tachiyomi/ui/manga/MangaViewModel.kt:1856`

### 2. The Partial contract ('what was answered was paid for, so it is kept') is a KDoc, not shared code

**Mechanism.** Only NetworkTranslationEngine implements the batch-and-keep loop that produces a Partial. Gemini Nano wraps every paragraph in one try and turns the first failure into Error, discarding what it already answered. Caching happens in the consumer after the call returns, and ShorterLines treats a Partial with any null as total failure and throws before its session.put, so paid answers are lost.

**Fix.** Move the batch-and-keep loop into one helper every engine's translate uses (Nano's ask is a batch of one paragraph), and one consumer helper that caches each answered text and returns the gaps, used by ChapterTranslator, ShorterLines and the page readers, so no consumer can receive an answer that was not already stored.

**Band-aid to avoid.** A per-paragraph try inside GeminiNanoEngine and a Partial branch in ShorterLines, leaving the next engine or consumer to relearn the contract.

- [x] Gemini Nano drops every paragraph it already answered when one paragraph in the request fails `app/src/main/java/reikai/translate/engine/GeminiNanoEngine.kt:78`
- [x] ShorterLines throws away paid shorter lines when the engine returns a Partial, and reports a user stop as a bad answer `app/src/main/java/reikai/translate/page/ShorterLines.kt:71`

### 3. In-flight work is invalidated by several separate tokens, and each write path and each invalidator picks its own subset

**Mechanism.** Whether a run may still write or keep paying is decided by the Clear generation, the renewal stamp (isCurrent), the plannedPages decision, and an explicit translator.stop/runs.stop. Unit writes and finish check generation plus renewal stamp; page and record writes check generation plus plannedPages but never the renewal stamp, so a page drawn during Delete translation lands after it. Chapter renew stops jobs and runs; series retranslate renews and deletes units with no stop, so the old run keeps paying. Delete is written as renew-then-delete over every chapter passed, so chapters never translated get new epochs and a folder.

**Fix.** 1. One isCurrent(run) predicate covering generation, renewal stamp and page decision, called under the writing lock by every write (units, finish, page, record). 2. One invalidate(chapters | series) primitive that renews, stops text jobs and page runs, deletes and unfinishes, called by renew, retranslate(series), forgetTranslated and Clear. 3. Delete renews only chapters that have something stored.

**Band-aid to avoid.** Adding an isCurrent check to keepPage and copying translator.stop/runs.stop into retranslate(series), so the next write path or verb again has to remember both.

- [x] A manga page drawn while Delete translation runs is written back after the delete, so a deleted chapter keeps (and an open reader shows) a translated page `app/src/main/java/reikai/translate/TranslationStorage.kt:193`
- [x] A whole-series Translate again keeps paying for the old run that a chapter's Translate again now stops `app/src/main/java/reikai/translate/ChapterTranslationService.kt:134`
- [x] Delete translation on chapters never translated creates storage folders and stores a new epoch for every chapter `app/src/main/java/reikai/translate/TranslationActions.kt:97` No folder is created now. The database row per chapter stays, for the reason in the translation subsystem doc (a stopped run may have left answers in the cache alone).

### 4. 'Never pay twice' is enforced by joining a whole job, not by unit

**Mechanism.** In-flight dedup is a map from a whole job key to a Job. Two callers whose plans differ in anything in the key (only the backup engine, for instance) start two jobs that each send the same missing units to the same main engine. A job is removed from the map in a finally after its result completes, so a caller that joins in between receives a STOPPED result it did not cause.

**Fix.** Keep the run-level job for sequencing but dedupe the paid request per unit key: an in-flight map from unit answer key to a Deferred, so a job needing a unit already out waits for that answer. Complete and remove a job under one lock so a finished job cannot be joined; build the key through one spec.keyWith(other) that runKey also uses.

**Band-aid to avoid.** Dropping the backup from the key (which reintroduces the visibility problem the comment at :349 names) or special-casing STOPPED for late joiners.

- [x] Two runs on one chapter for the same main engine each pay for the same missing units when their plans differ only in the backup `app/src/main/java/reikai/translate/ChapterTranslator.kt:350`
- [x] A caller that joins a job after it decided STOPPED, but before the job leaves the map, gets STOPPED back `app/src/main/java/reikai/translate/ChapterTranslator.kt:370`

### 5. What decides a unit's answer is restated per key instead of derived from what is actually sent

**Mechanism.** The unit cache key, job key and backup spec each restate the inputs of an answer. keyPart re-filters glossary terms one by one while GlossarySwap.of swaps longest-first in one pass, so editing a term that is never swapped re-asks units. The chapter-name unit check compares the raw name while the heading is the normalised line, so a name with stray spaces is sent and paid for twice. backupOf re-derives spec's per-engine fields field by field, so a field added to one is missed in the other.

**Fix.** Build one answer-inputs value per unit from what is really sent (the swapped text from GlossarySwap.of, the exact prompt, engine cacheKey, from, to, epoch); the unit key, job key and run key are functions of it. One jobFor(engine) builder serves both the main and backup spec. The name unit goes through the same lineOf normalisation as the heading.

**Band-aid to avoid.** Normalising the name at line 369 only and adding a comment that keyPart must match of.

- [x] GlossarySwap.keyPart restates the swap rule of GlossarySwap.of and has drifted from it, so editing a term that is never swapped re-asks (and re-pays) the units `app/src/main/java/reikai/translate/GlossarySwap.kt:373`
- [x] GlossarySwap.of and keyPart restate the same usable-term filter `app/src/main/java/reikai/translate/GlossarySwap.kt:103`
- [x] A chapter name with stray spaces is sent and paid for twice, because the name-unit check skips the whitespace normalisation 2ea4a8c060 added `app/src/main/java/reikai/translate/ChapterTranslationService.kt:369`
- [x] TranslationPlanning.backupOf restates spec's per-engine derivation field by field `app/src/main/java/reikai/translate/TranslationPlanning.kt:297` (fixed, fb073afdd8)

### 6. Storage answers are three-way inside the folder layer but collapse to two-way at its callers

**Mechanism.** The folder layer models found, missing and unknown so an unreadable folder is never paid for again or reported as cleared. Nothing forces callers to handle unknown: an as? KeptPage.Bytes cast, an .orEmpty(), a root == null || shortcut, a Unit-returning unfinish, or a catch that loads an empty list turns 'cannot tell' into 'nothing there' or 'done'. The result is a page read and paid again, a clear or delete reported as success, or a queue file overwritten.

**Fix.** Remove the collapsing accessors: reads return a sealed result callers must match exhaustively (no public bytes cast), and an unknown page read fails as STORAGE_FAILED by default as MangaSubject already does. clearAll, delete and unfinish return the same three-way outcome and the verbs report it. The queue file tells missing from unreadable and moves an unreadable file aside instead of letting the next save overwrite it.

**Band-aid to avoid.** Adding an Unknown branch at the three MangaPageTranslator sites and root == null -> false in clearAll, while the accessors that produced them stay.

- [x] A manga page's read record that the storage folder could not read is taken as no record, so the page is read and paid for again `app/src/main/java/reikai/translate/page/MangaPageTranslator.kt:423`
- [x] Clear translations reports success and leaves every storage-folder copy when the storage root is unavailable `app/src/main/java/reikai/translate/TranslationFolder.kt:242`
- [x] Delete translation reports success while the chapter's finished mark and translated name stay shown `app/src/main/java/reikai/translate/TranslationFolder.kt:266`
- [x] A record read as Unknown shows no chapter finished and nothing re-reads it `app/src/main/java/reikai/translate/TranslationFolder.kt:74`
- [x] An unreadable queue file is read as an empty queue, and the next change overwrites or deletes it `app/src/main/java/reikai/translate/TranslationQueueFile.kt:31`

### 7. Export is a separate consumer that re-derives what a translated chapter is, in two unpinned twin workers

**Mechanism.** The reader decides what a translated chapter is through shared paths: pages redrawn free from read records under the current draw key, the translated title kept, originals only for Translated, Off told apart from already-in-target. The EPUB and CBZ workers read storage directly with their own rules and their own run lifecycle. The EPUB worker drops the paid title, adds originals to Polished and treats Off as needing none; the CBZ worker looks up only exact page files (originals after any draw change), deletes its id file on a system stop so the rerun reports success with nothing written, and carries none of the EPUB's machine-translated name, credit or mark.

**Fix.** Exports consume the same per-type read model the reader uses: for manga a kept-only run that redraws from records; for novels the reader's NovelChapterTranslation result with title and one originals rule. One shared export kernel owns the id-file lifecycle (runIsOver), naming and the translated-book marks for both types, with the EPUB writer and a CBZ writer (ComicInfo carrying the mark) only serialising it.

**Band-aid to avoid.** Reading result.title in translated(), copying the redraw-from-record branch into TranslatedPagesExport and runIsOver into the manga worker, each by hand, so the twins and the reader drift again.

- [x] A translated EPUB export throws away the chapter names it translated, so the contents and headings stay in the original language `app/src/main/java/reikai/novel/export/NovelEpubExportWorker.kt:252`
- [x] Manga CBZ export writes originals for paid pages after any draw change, the fallback b7efbae594 removed from the reader `app/src/main/java/reikai/translate/page/TranslatedPagesExport.kt:38`
- [x] A manga CBZ export the system stops is rerun with its chapter list already deleted, and then reports success with nothing written `app/src/main/java/reikai/translate/page/MangaPagesExportWorker.kt:117`
- [x] Export Both and the reader's bilingual view decide which results get originals by two different inline rules `app/src/main/java/reikai/novel/export/NovelEpubExportWorker.kt:307`
- [x] A translated export whose translation was switched off before the worker ran ships untranslated text silently `app/src/main/java/reikai/novel/export/NovelEpubExportWorker.kt:317`
- [x] A manga CBZ export of translated pages carries no machine-translated mark, engine credit or Translated name, which the novel EPUB export has `app/src/main/java/reikai/translate/page/MangaPagesExportWorker.kt:94`
- [x] Manga's Export translated pages (CBZ) has no Translated file name, no engine credit and no machine-translated mark, all of which the novel EPUB export carries `app/src/main/java/reikai/translate/page/MangaPagesExportWorker.kt:90`

### 8. A series' epochs have two durable owners kept in step by a non-atomic protocol and a process cache

**Mechanism.** Epochs live in the database and in the folder's series.json, reconciled by a folder_behind flag, a folder write made from inside the database transaction, and an in-memory synced set meaning 'reconciled this process'. synced is added before commit and never removed on rollback, a folder write can land while the transaction rolls back, and a renewal that marks the folder behind on an already-synced series is never re-synced while synced holds it.

**Fix.** Pick one authoritative owner: the folder's series.json (the only copy that outlives Clear database, and a plan already stops with FOLDER_UNREADABLE when it cannot read it, ChapterTranslationService.kt:331-333) with a per-process read cache, dropping the database epoch columns, folder_behind and synced. If both copies stay, the folder write and synced update run only after commit, and synced is invalidated whenever folder_behind is set.

**Band-aid to avoid.** Wrapping synced += series in a try/catch that removes it on rollback, keeping the two-copy protocol whose other interleavings produce U221 and U222.

- [x] A series is marked synced before its transaction commits, so a rolled-back sync skips the folder's epochs for the rest of the process `app/src/main/java/reikai/translate/SeriesTranslationSettings.kt:148`
- [x] A renewal whose folder write landed but whose transaction rolled back takes effect at the next sync, with its finished marks still standing `app/src/main/java/reikai/translate/SeriesTranslationSettings.kt:95`
- [x] A renewal on an already-synced series while the folder is unreadable leaves folder_behind set with no re-sync until restart `app/src/main/java/reikai/translate/SeriesTranslationSettings.kt:47`
- [x] translation.md says a restore sets no folder-behind mark, but it does `docs/dev/subsystems/translation.md:33`

### 9. The consent token and the display name are two parallel derivations, and the token is public

**Mechanism.** billing (names) and payees (digests of engine id plus key material) are two passes over the same charging engines. Payees is a value class meant to keep the token apart from names, but its joined string is public, and read aloud, which receives only payees, shows it as the engine name in its notification and media session, exposing a key-derived digest. The duplicate derivation is also why TranslationActions carries a null-check that cannot fire.

**Fix.** One pass builds a Charge value (display name, opaque payee) and Billing is made only from it; Payees keeps its token private, compared only through covers and serialised through one codec for the queue file; every ask, read aloud included, is handed Billing.

**Band-aid to avoid.** Looking up a display name from the engine id inside ReadAloudSession, leaving the token public for the next consumer to show.

- [x] Read aloud shows the payee digest, not the engine name, in its notification and lock-screen ask `app/src/main/java/reikai/presentation/reader/ReadAloudSession.kt:564`
- [x] TranslationActions.billing's payees null-check can never fire `app/src/main/java/reikai/translate/TranslationActions.kt:44` (fixed, fb073afdd8)

### 10. Model-written learned names enter the glossary with no check on the target

**Mechanism.** learnedNames validates the source (length, present in the sent text) but stores the model's target and kind with only a non-empty check. spellings then prints each as 'source = target' raw into the system instruction of every later batch that lists it, so one bad answer can add lines to, and lengthen, every later paid prompt for the series.

**Fix.** Validate at the store boundary with the same GlossaryTerm rule user terms go through: single line, no control characters, a target length bound tied to the source, so storage never holds a target that breaks the prompt format.

**Band-aid to avoid.** Stripping newlines inside spellings only, leaving the stored glossary holding the bad target for every other reader.

- [x] Model-learned glossary names are stored unvalidated and replayed into every later system prompt for the series `app/src/main/java/reikai/translate/engine/AiEngine.kt:389`
- [x] A model-written learned name can inject extra lines into the names list of every later prompt for the series `app/src/main/java/reikai/translate/engine/AiEngine.kt:399`

### 11. Each surface writes its own ask, confirm and report, and a queue or delete result is a bare value passed back through appScope.launch.join

**Mechanism.** The shared ask dialog runs onDismissRequest before onConfirm and hands confirm no payload, which is harmless only when the caller captured its ask; the queue screen's confirm re-reads state that dismiss just nulled, so a paid-chapter Translate does nothing. The verbs return a bare Int or Boolean through appScope.launch { ... }.join(), which does not rethrow, so 'nothing picked', 'already queued' and 'it threw' all read as 0 and show as already queued, and the throw reaches the app scope's handler, crashing a debug build.

**Fix.** One ask-and-queue kernel (generalise ChapterTranslationVerbs) that the queue screen and library use too: the dialog's onConfirm receives the ask value, and queue and delete return a sealed outcome (Queued(n), AlreadyQueued, NothingPicked, Failed) produced inside a handled launch on the app scope, so no screen maps zero or an exception itself.

**Band-aid to avoid.** Swapping the two calls in TranslateAskDialog, or capturing asking.value before dismiss in the queue screen only.

- [x] Queue screen's paid-chapter Translate confirm does nothing: the dialog clears the ask before confirm reads it `app/src/main/java/reikai/presentation/translate/TranslationQueueScreen.kt:177`
- [x] EntryLibraryTranslation.translate, the library's paid queue verb, has no test `app/src/main/java/reikai/presentation/library/EntryLibraryTranslation.kt:38` (fixed, 3e33d6c010)
- [x] Running the queue on appScope is unpinned: every test passes the same scope twice `app/src/main/java/reikai/presentation/translate/ChapterTranslationVerbs.kt:107` (fixed, 3e33d6c010)
- [x] Details page Translate and Delete translation run work expected to fail on the app scope with no handler, so a failure crashes a debug build `app/src/main/java/reikai/presentation/translate/ChapterTranslationVerbs.kt:117`

### 12. Whether a paid image answer is acceptable is a per-call lambda, not one judge at the cache boundary

**Mechanism.** Each image ask passes its own usable predicate that decides what is cached and replayed, and each caller parses and adopts the reply itself. RegionAnswer.judge is meant to be the one rule, but the re-read keeps any reply for a region with no original, the check-readings swap adopts on better(original) alone, and retranslate parses with raw .content, so JSON null becomes the text 'null'. A garbled or echoed answer is cached (Retry replays it) or overwrites a good one.

**Fix.** One region-ask primitive that parses through answerObject plus stringOrNull, runs RegionAnswer.judge, caches only a judged answer and returns a typed result; reread, retranslate, markChecked, close-up and side notes all go through it, and a region can be replaced only by an accepted answer.

**Band-aid to avoid.** Fixing reread's predicate, adding a judge call in checkedRegions and swapping .content for stringOrNull one site at a time.

- [x] A blank region's re-read keeps a garbled reply, so Retry replays it and the block's text is lost `app/src/main/java/reikai/translate/page/PageReader.kt:755`
- [x] The check-readings re-read replaces a region's answer without the one judge, so an echo or foreign-script answer overwrites a good one `app/src/main/java/reikai/translate/page/ReadingCheck.kt:149`
- [x] ReadingCheck.retranslate reads the model's JSON with raw .content, so a null translation is lettered as the word "null" `app/src/main/java/reikai/translate/page/ReadingCheck.kt:185`

### 13. Which characters count as an original script is defined several times

**Mechanism.** MissedText decides with a code-point regex whose kana range includes the long vowel mark U+30FC and middle dot U+30FB; the novel side's scriptsOf drops COMMON and INHERITED; PageReader has its own scriptsOf built on the regex, and only isForeignMark exempts Han; ReadingCheck keeps its own HANGUL regex. A fix to one copy (fde847ff49 for novels) never reaches the others, so a bubble of long-vowel marks counts as missing and blocks its page, and a kanji-only mark is dropped.

**Fix.** One original-scripts kernel (UnicodeScript per code point, COMMON/INHERITED dropped, kana folded, Han treated as shared by ja/zh/ko) that MissedText, the novel echo check, PageReader's scriptsOf, isForeignMark, markChecked and ReadingCheck all call.

**Band-aid to avoid.** Excluding U+30FC in MissedText's regex and adding a Han check inside markChecked.

- [x] A manga bubble of long vowel marks left as written blocks its page for good, the defect fde847ff49 fixed for novels only `app/src/main/java/reikai/translate/page/RegionAnswer.kt:37`
- [x] A short mark read alone in kanji is dropped from a Japanese page whose read has no kanji `app/src/main/java/reikai/translate/page/PageReader.kt:565`
- [x] ReadingCheck restates the Hangul rule MissedText already owns `app/src/main/java/reikai/translate/page/ReadingCheck.kt:54`

### 14. A series' effective translation settings are resolved and written in more than one place

**Mechanism.** There is no single resolver for a series' source language and no single writer per setting. TitleTranslator.languageOf restates the novel plan's chain but skips the local entry's own language and text identification, and the manga page plan and passage dialogs use that copy. A series' Improve English has two writers, and only setImprove clears the series' rewrite prompt when following the global one.

**Fix.** One series-language resolver used by the novel plan, the manga page plan and title and passage translation; setImproveEnglish's Series scope calls setImprove so the clearing rule has one writer.

**Band-aid to avoid.** Adding localLanguages to TitleTranslator by hand and copying the prompt clear into setImproveEnglish.

- [x] The passage and details 'from' language (TitleTranslator.languageOf) restates the novel chapter plan's language rule but drops the local novel's own language and the text identification `app/src/main/java/reikai/translate/ChapterTranslationService.kt:325`
- [x] A series' source language is resolved by two rules: the manga page plan skips a local entry's own language, the novel plan reads it `app/src/main/java/reikai/translate/TitleTranslator.kt:64`
- [x] A series' Improve English has two writers with different rules, so the reader's Default keeps the series' own rewrite prompt `app/src/main/java/reikai/translate/ChapterTranslationService.kt:219`

### 15. Change signals are per-item events on a fixed buffer, dropped on overflow

**Mechanism.** Page arrivals and chapter-finished signals are sent with tryEmit into SharedFlows with no replay and a fixed extra buffer, ignoring the result. A burst larger than the buffer (a rerun of a long chapter emits once per shown page in a synchronous loop on Main) loses signals, so the reader keeps stale translated pages or a chapter shown short of finished. 299471b2c2 fixed this pattern for the change hub only.

**Fix.** Publish state, not events: a conflated per-chapter version or set of ready page keys as a StateFlow that the reader diffs on collection, so a burst conflates and nothing depends on the buffer size.

**Band-aid to avoid.** Raising ARRIVALS and FINISHED_BUFFER, which only moves the chapter length at which pages go stale.

- [x] A rerun of a long chapter drops page-redraw signals, so the reader keeps drawing stale translated pages `app/src/main/java/reikai/presentation/reader/MangaReaderPages.kt:227`
- [x] The finished-chapter and page-arrival signals still drop past their buffer, the pattern 299471b2c2 fixed for the change hub `app/src/main/java/reikai/translate/TranslationRun.kt:346`

### 16. On-disk model state is mirrored into snapshots refreshed only on some paths

**Mechanism.** Settings rows read on-disk facts (page model size, ML Kit languages) with produceState keyed on a local delete counter, so a download that lands elsewhere is never seen; PageModels' checkFiles cache is refreshed only when fetch returns normally, so a cancelled download leaves it stale. 84311c5c1f fixed one row by keying it on pageModels.state.

**Fix.** PageModels and the ML Kit translator each publish a StateFlow of what is on disk (bytes, files, languages), refreshed in a finally after fetch or delete, and every row collects it.

**Band-aid to avoid.** Adding pageModels.state as a produceState key on each row one at a time.

- [x] No test pins that a finished model download or a Delete refreshes the cached Check-readings readiness `app/src/main/java/reikai/translate/page/model/PageModels.kt:108`
- [x] Page models size row is never re-read when a download lands, so it stays hidden or stale after agreeing to the download on the same screen `app/src/main/java/reikai/presentation/translate/SettingsTranslationScreen.kt:990`
- [x] Language models row ignores the ML Kit model landing signal, so a model fetched while the screen is open never shows `app/src/main/java/reikai/presentation/translate/SettingsTranslationScreen.kt:702`

### 17. Restarts are driven by writer announcements and a whole-snapshot version, not by the chapter's own plan key

**Mechanism.** Whether a running chapter restarts is decided by version counters bumped by any difference in the Global snapshot (which includes display-only fields such as Translate titles and the whole prompt list) and by TranslationSwitch.announce calls that writers must remember. The gather writer announces after every write whether or not the bits changed or the write succeeded, and the reader's switch fires an unserialised appScope launch per tap, unlike its sibling flag writers and its novel twin. So the queue stops and replans work on noise, and concurrent switch writes can land out of order.

**Fix.** Restart a running chapter only when its recomputed run key (spec.runKey or the page decision) differs from the one it runs under. Switch writes go through one serialised, latest-wins owner per series that writes every member and announces once only when a bit changed.

**Band-aid to avoid.** Blanking more fields out of the snapshot compare and adding an if-changed guard at the gather site.

- [x] Toggling a setting that decides no chapter's answer (Translate titles, Translate novels, any prompt edit) restarts every chapter the queue is running `app/src/main/java/reikai/translate/ChapterTranslationService.kt:93` (fixed, 9c1568c76c)
- [x] The 'announce after writing the translate switch' rule is restated at six writer sites, and a seventh writer skips it `app/src/main/java/reikai/domain/merge/GatherGroupViewerFlags.kt:49` (fixed, b6f9a2a875)
- [x] The manga reader's page-translation switch write is neither serialized nor last-wins, unlike its sibling flag writers and its novel twin `app/src/main/java/eu/kanade/tachiyomi/ui/reader/ReaderViewModel.kt:275` (fixed, 70aa5a85bf)

### 18. Phone model sessions are scoped to one pipeline call, and seams and votes each make their own call

**Mechanism.** PagePipeline opens ONNX sessions inside a sessions{} block closed when the call ends, which is right per batch. But a strip's seam bands are read and patched one seam at a time, each a separate read or draw call, and the reading check opens its four recognisers per page and per tile vote. So the bubble detector, the 208 MB LaMa and the readers reload per seam and per tile, and each seam band decodes its neighbouring pages again for the patch.

**Fix.** Keep sessions batch-scoped but make the batch the unit of work: seam bands read inside the pages' read step and seam patches drawn as extra Drawings in the batch's draw, and ReadingCheck opened once per batch vote step, so heap accounting stays per batch and model loads drop to one per batch.

**Band-aid to avoid.** A process-wide cache of open OrtSessions, which escapes the heap-share accounting and close-on-error guarantees sessions{} gives.

- [x] Each strip seam's patch is its own draw, so LaMa (208 MB) and the bubble detector are loaded again for every seam with crossing text `app/src/main/java/reikai/translate/page/MangaPageTranslator.kt:509`
- [x] Each strip seam's band is read in its own phone step, reopening the detectors (and manga-ocr on the phone reader) per seam `app/src/main/java/reikai/translate/page/MangaPageTranslator.kt:575`
- [x] Check readings reopens its ~155 MB recogniser models (4 ONNX sessions) for every page, and for every tile of a strip `app/src/main/java/reikai/translate/page/PagePipeline.kt:178`
- [x] A seam band decodes both neighbouring pages whole to cut a band two widths tall, and does it again for the patch `app/src/main/java/reikai/translate/page/MangaPageTranslator.kt:619`

### 19. Novel-only premises left in place after manga translation landed

**Mechanism.** Translation was built novel-first, with nullable slots and comments for 'a type whose chapters are images'. Manga page translation filled those slots, but the nullable types, the single-implementation interface, KDoc, RK comments, strings, docs and a conformance test still describe the novel-only world, leaving dead null branches, a user-facing warning telling manga users about novels, and a test that pins manga as untranslated.

**Fix.** Make the slots non-null and inline the single-implementation LibraryTranslation, which deletes the null branches; in the same change retire the novel-only wording in KDoc, RK comments, strings and docs, and correct the sheet conformance test's manga probe.

**Band-aid to avoid.** Updating the stale comments one by one while the nullable types keep implying the old world.

- [x] LibraryProvider.translation is typed nullable but both providers always build one, so the engine's null checks and the test that pins them guard a state production cannot reach `app/src/main/java/reikai/presentation/library/LibraryProvider.kt:29`
- [x] LibraryProvider.translation is nullable for a case that no longer exists; null branches in LibraryEngine are dead `app/src/main/java/reikai/presentation/library/LibraryEngine.kt:762`
- [x] ReaderProvider.translation is nullable for 'a type that is not translated', but no such type exists `app/src/main/java/reikai/presentation/reader/ReaderProvider.kt:190`
- [x] LibraryTranslation is an interface with a single implementation, EntryLibraryTranslation, which both content types construct `app/src/main/java/reikai/presentation/library/LibraryTranslation.kt:14`
- [x] LibraryDialog.Delete.offersTranslations has a default of false that no construction uses `app/src/main/java/reikai/presentation/library/LibraryDialog.kt:37`
- [x] Two RK comments still say library Translate and Delete translations are for novels only, but both now cover manga `app/src/main/java/eu/kanade/presentation/manga/components/MangaBottomActionMenu.kt:250`
- [x] LibraryTab's Translate dialog comment says novels only, but the dialog queues manga too `app/src/main/java/eu/kanade/tachiyomi/ui/library/LibraryTab.kt:795`
- [x] Delete dialog's offersTranslations comment still says the option is for selections holding novels; manga selections get it too `app/src/main/java/eu/kanade/presentation/library/DeleteLibraryMangaDialog.kt:26`
- [x] getTranslationsDirectory KDoc and the RK constant note still say the folder holds novel translations only `domain/src/main/java/tachiyomi/domain/storage/service/StorageManager.kt:210`
- [x] The module's doc rows describe it as novel-only ML Kit translation and leave out GeminiNano and SharedHandles `docs/dev/development.md:54`
- [x] The settings-sheet conformance test still treats manga as untranslated, so the manga Translation tab is pinned nowhere `app/src/test/java/reikai/presentation/reader/settings/ReaderSettingsSheetTest.kt:172`
- [x] Library Translate's paid warning tells a manga selection that "a whole novel can cost a lot" `i18n/src/commonMain/moko-resources/base/strings.xml:2317`
- [x] Decision's stated premise that no manga export writes translated pages no longer holds `docs/dev/subsystems/translation.md:152`
- [x] User docs' Exporting section covers only the novel EPUB, not Export translated pages for manga `docs/translation.md:104`

### 20. Image-pipeline rules that stages must agree on are restated per stage

**Mechanism.** The reading order and its 1.5 upright ratio, strip tiling constants, colour-plane splitting and the text-plus-bubble detector composition each have their own copy per stage, with no kernel and no test tying them. Check readings votes against block crops, so the two reading-order copies must agree and nothing makes them.

**Fix.** One kernel per primitive in reikai/translate/page/image (Box.isUpright and inReadingOrder, StripTiles as the only tiler, normalisedPlanes(order, antialias, scale), one detector factory), with one test pinning reading order.

**Band-aid to avoid.** Comments saying the copies must match.

- [x] Strip tiling is written twice, once in StripTiles and once in TextDetector, so one strip tile can run the text detector twice `app/src/main/java/reikai/translate/page/StripTiles.kt:38`
- [x] Splitting a Raster into colour planes is written four times, and PageFill's SHIFTS repeats ModelInput's RED/GREEN/BLUE `app/src/main/java/reikai/translate/page/free/BubbleDetector.kt:44`
- [x] Manga line reading order and the 'upright line' rule are written twice; the vote compares the two outputs `app/src/main/java/reikai/translate/page/free/TextRecogniser.kt:32`
- [x] Opening and chaining the text and bubble detectors is written twice, and TextDetector.detect only passes bubbles through `app/src/main/java/reikai/translate/page/free/TextDetector.kt:28`
- [x] The column reading-order rule is written twice, and Check readings depends on both copies agreeing `app/src/main/java/reikai/translate/page/image/TextBlocks.kt:28`

### 21. Translation tests pin interactions or cannot fail, instead of pinning outcomes

**Mechanism.** Many translation tests use relaxed mocks of Reikai's own final classes and check call records, verify with all-wildcard arguments, use fakes that ignore their argument, pass through a ?.let when nothing happened, or have rows that are false whatever the code does. No mutation check was run on them, so a deleted or swapped production clause stays green, against testing.md.

**Fix.** Replace relaxed mocks of Reikai classes with the existing fakes that record what was stored; assert stored and returned outcomes with arguments; make fakes use the id they take; for each kept test name the clause it pins and confirm by mutation that it goes red.

**Band-aid to avoid.** Adding one test per finding in the same mock-and-verify style.

- [x] No test covers the line's Retry for a failed language model, though the button test claims every status `app/src/test/java/reikai/presentation/reader/ReaderTranslationLineButtonTest.kt:17`
- [x] No test pins that Delete translation asks before deleting `app/src/main/java/reikai/presentation/translate/ChapterTranslationVerbs.kt:89`
- [x] Claude's request test claims 'system prompt, context and units in one turn' but checks only substrings, and never the units `app/src/test/java/reikai/translate/engine/TranslationEnginesTest.kt:153`
- [x] The delete test stubs PageModelWorker.stop but never checks it ran, so Delete can lose the stop with no test going red `app/src/test/java/reikai/translate/page/model/PageModelsTest.kt:116`
- [x] The real folder_behind SQL (setFolderBehind, isFolderBehind, foldersBehind) is pinned by no test, so the guard against an older epoch winning back can break with the suite green `data/src/main/java/reikai/data/translate/TranslationRepositoriesImpl.kt:253`
- [x] TranslationActionsTest pins its outcomes by checking which mocks of Reikai's own final classes were called `app/src/test/java/reikai/translate/TranslationActionsTest.kt:171`
- [x] No test pins that a manga backup carrying only a glossary gets it restored; the restore gate's glossary clause can be deleted with every test green `app/src/main/java/reikai/data/backup/TranslationBackup.kt:37`
- [x] No test pins that combining local series carries the glossary and translation settings, so deleting that carry stays green `app/src/test/java/reikai/data/local/CombineWorlds.kt:247`
- [x] The translator test hands the writer a constant list, so it cannot catch translatedBy being read before the chapters are written `app/src/test/java/reikai/novel/export/EpubWriterTest.kt:192`
- [x] No test checks that the library's Delete with 'Translated chapters' ticked reaches the translation delete, or that it stays limited to entries still selected `app/src/main/java/reikai/presentation/library/LibraryEngine.kt:876`
- [x] EntryLibraryTranslationTest cannot catch a lost content-type filter or a lost merged-member expansion on Delete translations `app/src/test/java/reikai/presentation/library/EntryLibraryTranslationTest.kt:28`
- [x] The engine's translation-progress tests cannot tell which chapter's progress is shown `app/src/test/java/reikai/presentation/reader/ReaderEngineTest.kt:344`
- [x] Translate again's `again` flag reaches the queue untested `app/src/main/java/reikai/presentation/translate/ChapterTranslationVerbs.kt:95`
- [x] GlossaryModelEditTest counts announcements only, so what delete, keepApart and merge store is unpinned `app/src/test/java/reikai/presentation/translate/GlossaryModelEditTest.kt:68`
- [x] The page-models ask tests never check the size or wording the dialog shows, so a swapped byte count or text stays green `app/src/test/java/reikai/presentation/translate/SettingsMangaPagesTest.kt:233`
- [x] The secrets test claims a key never shows on screen, but nothing pins how the settings row displays a saved key or hidden header `app/src/test/java/reikai/presentation/translate/SettingsTranslationSecretsTest.kt:33`
- [x] No test pins that a chapter translated whole counts as Done even when its caller no longer wants it `app/src/main/java/reikai/translate/QueueSubject.kt:133`
- [x] Gemini Nano's 'fetch ended' signal, and its merge into the engine set, have no test, though ML Kit's twin rule is pinned `app/src/main/java/reikai/translate/engine/GeminiNanoEngine.kt:122`
- [x] The planPages wiring test checks only the call count, so a wrong decision argument that discards every paid page stays green `app/src/test/java/reikai/translate/page/MangaPageTranslatorTest.kt:173` (fixed, f9223d0418)
- [x] No test pins that a draw which throws or is stopped gives the phone back, so a lost unlock would freeze every later page read `app/src/main/java/reikai/translate/page/PhoneLock.kt:50`
- [x] The record-or-read test's negative cases pass on any exception, and its 'image never read' check holds only because the mocked translator crashes `app/src/test/java/reikai/translate/page/MangaSubjectTest.kt:349`
- [x] The Erase around text test cannot fail on its Normal row and does not pin Less `app/src/test/java/reikai/translate/page/erase/PageEraseTest.kt:200`
- [x] The resize filter each phone model was trained with is pinned for the recogniser only; the bubble detector, manga-ocr and text detector inputs are tested on flat images `app/src/test/java/reikai/translate/page/free/BubbleDetectorTest.kt:52`
- [x] The Find text test cannot tell Less from Normal, so a broken Less setting stays green `app/src/test/java/reikai/translate/page/free/TextDetectorTest.kt:12`
- [x] DrawnStyleTest cannot tell the sampled rim from the page's ground, so sampling the wrong ring stays green `app/src/test/java/reikai/translate/page/letter/DrawnStyleTest.kt:46`
- [x] No test checks that a novel delete clears its translation rows on an upgraded database, and the manga half is pinned only through the glossary `data/src/test/java/reikai/data/migration/TranslationTablesMigrationTest.kt:63`
- [x] The 'never replaces one the user locked' carry test passes with the lock rule deleted `domain/src/test/java/reikai/domain/translate/CarryGlossaryTest.kt:25`
- [x] No test changes a name's kind, so editName's kindChanged branch is unpinned `domain/src/test/java/reikai/domain/translate/GlossaryNamesTest.kt:65`
- [x] No test pins that an idle-closed translator leaves the map, so a later use could get a closed translator `translate-mlkit/src/main/kotlin/reikai/translate/mlkit/SharedHandles.kt:62`
- [x] Dropping an idle translator (Delete model) is never tested: only the in-use drop path is `translate-mlkit/src/test/kotlin/reikai/translate/mlkit/SharedHandlesTest.kt:54`
- [x] TranslationPreferencesResetTest re-asserts defaults that its own reflection tests already cover `app/src/test/java/reikai/domain/translate/TranslationPreferencesResetTest.kt:27`
- [x] Dead duplicate stub and a branching global logger install in translation tests `app/src/test/java/reikai/presentation/translate/SettingsTranslationRowsTest.kt:110`
- [x] "An ungrouped entry keeps its own flags" cannot fail under any mutation of the gather `app/src/test/java/mihon/core/migration/migrations/MergedViewerFlagsMigrationTest.kt:106`
- [x] The test named 'translation shows last' runs translation alone, so the banner's priority order below restore is unpinned `app/src/test/java/reikai/data/task/AppTaskProgressTest.kt:39`
- [x] The manga+novel 'one percent' test cannot tell summed counts from averaged fractions `app/src/test/java/reikai/data/task/AppTaskProgressTest.kt:27`
- [x] Nothing pins that the translation carry runs inside the migration swap's transaction `app/src/test/java/reikai/domain/migration/MigrateEngineConformanceTest.kt:245`
- [x] The canTranslateSelection test name says 'every selected type', but its body selects only one type `app/src/test/java/reikai/presentation/library/LibraryEngineTest.kt:733` (moot, 10a5d9fd82 removed it)
- [x] The menu tests check that Spell as hands over the selected word, but not that it follows the translation switch `app/src/test/java/reikai/presentation/reader/text/ChapterTextSelectionTest.kt:74`
- [x] ReaderLoadingDialogTest runs three tests that ignore canWithdraw once for each canWithdraw value `app/src/test/java/reikai/presentation/reader/ReaderLoadingDialogTest.kt:62`
- [x] The Improve English button on a polished chapter has no test `app/src/test/java/reikai/presentation/reader/ReaderTranslationLineTest.kt:136`
- [x] The search test's name credits the wrong clause for keeping hidden names out of a merge `app/src/test/java/reikai/presentation/translate/GlossaryContentTest.kt:120`
- [x] The model's handling of character offers is untested: sheet insert and per-series dismissal `app/src/main/java/reikai/presentation/translate/GlossaryModel.kt:193`
- [x] The model picker radio test cannot catch every row being marked as in use `app/src/test/java/reikai/presentation/translate/ModelPickerDialogTest.kt:51`
- [x] The kernel-rows test name claims pacing follows a network engine, but only the network side is pinned `app/src/test/java/reikai/presentation/translate/SettingsTranslationRowsTest.kt:191`
- [x] No row of TranslationRowsShownTest reaches the type guards on the downloads note and the page-bubbles row `app/src/test/java/reikai/presentation/translate/TranslationRowsShownTest.kt:16`
- [x] 'each chapter is removed by its own button' taps only the first Remove button `app/src/test/java/reikai/presentation/translate/TranslationQueueScreenTest.kt:103`
- [x] The ranking of shortfall reasons when parts end differently is never tested `app/src/main/java/reikai/translate/TranslationRun.kt:151`
- [x] FinishedChaptersTest packs four separate facts into one listOf assertion `app/src/test/java/reikai/translate/FinishedChaptersTest.kt:56`
- [x] Queue test for a running chapter dequeued then requeued passes even if the chapter is left untranslated `app/src/test/java/reikai/translate/TranslationQueueTest.kt:332`
- [x] Erase and bubble-shape tests break testing.md's rules on ifs and on packed assertions `app/src/test/java/reikai/translate/page/erase/PageEraseTest.kt:874`
- [x] Reading order for a stretch that mixes columns and rows is unpinned `app/src/test/java/reikai/translate/page/free/TextRecogniserTest.kt:57` (fixed, c858a9a8ac)
- [x] Merging a tall strip's tile cores back onto the page is pinned by no test `app/src/main/java/reikai/translate/page/free/TextDetector.kt:32` (fixed, StripTiles.joined)
- [x] The plain-paper fill test name says the hole is 'filled from that paper' but checks only how often the model was asked `app/src/test/java/reikai/translate/page/fill/PageFillTest.kt:96`
- [x] ModelDownloader's network-failure and partial-success paths are unpinned `app/src/main/java/reikai/translate/page/model/ModelDownloader.kt:73`
- [x] LetteringTest's join case has a bubble column that is always 0, so the in-bubble branch is dead `app/src/test/java/reikai/translate/page/letter/LetteringTest.kt:96`
- [x] Several facts packed into one listOf assertion, against testing.md `app/src/test/java/reikai/translate/page/model/ModelDownloaderTest.kt:87`
- [x] Two repository tests pack separate facts into one pair `shouldBe`, against testing.md's one-fact-per-assertion rule `data/src/test/java/reikai/data/translate/TranslationRepositoriesTest.kt:100`
- [x] Learned-over-learned carry rule (`&& term.isUsers`) is pinned by no test `domain/src/test/java/reikai/domain/translate/CarryGlossaryTest.kt:17`
- [x] Two tests pack several facts into one Pair shouldBe, so a failure does not say which fact broke `translate-mlkit/src/test/kotlin/reikai/translate/mlkit/SharedHandlesTest.kt:45`

### 22. A batch answer is an unkeyed list, so one merged sentence makes the whole answer unattributable (found on the A22)

**Mechanism.** A novel chapter's units go to the engine as a bare JSON list and come back as a bare list of translations, matched by position. `NetworkTranslationEngine.translate` (`NetworkTranslationEngine.kt:53`) keeps an answer only when its count equals the count sent; otherwise `one()` (`:92`) throws the whole answer away and asks every unit again alone, and on an engine that charges it fails the batch instead, so the paid answer is discarded and the chapter left incomplete. Measured on the A22 (Syosetu, one 28-page chapter, 20 units a request): 68 requests, of which 18 were batches, two batches came back with 19 translations for 20 units (a model merging two sentences), and those two cost 40 single-unit re-asks; about 8 more were single re-asks of units whose tags broke (`ChapterTranslator.Chunk.send`, `ChapterTranslator.kt:598`), and one unit was asked three times (requests 23, 33 and 68, the last on opening the reader). Single units also lose the batch's context, so their translations read worse.

**Fix.** Key the answer to the units: send each unit with an id and read the translations by id, so a merged or dropped unit is identified, every answered unit is kept, and only the missing ones are asked again (one request, with context); the count check and `one()` go. Fold the tag re-ask into the same path, so a unit is re-asked at most once per run whatever failed.

**Band-aid to avoid.** Halving the batch on a wrong count, tolerating an off-by-one, or lowering units per request: each cuts the waste without making an answer attributable, and none rescues a paid answer.

- [x] A batch answered with one translation too few is thrown away and every unit asked again alone (free engines), or the whole batch failed with its paid answer discarded (engines that charge) `app/src/main/java/reikai/translate/engine/NetworkTranslationEngine.kt:53`
- [x] A unit can be asked several times in one chapter: the batch, the wrong-count re-ask, the broken-tag re-ask, and again on opening the reader `app/src/main/java/reikai/translate/ChapterTranslator.kt:598`
### One-off defects

- [x] A Check readings re-read that fails for the network is only logged, and the page is drawn and the chapter counted done without it, with no sign to the user (found on the A22 after a restart) `app/src/main/java/reikai/translate/page/ReadingCheck.kt` (fixed, 8c6195eadb)
- [x] ONNX Runtime's telemetry ContentProvider runs on every cold start, in every build including FOSS, before any translation is asked for `app/src/main/AndroidManifest.xml:877` (fixed, 693c38fca4)
- [x] Read aloud's 90-second next-chapter timeout cuts off translations by free engines and queued paid chapters `app/src/main/java/reikai/presentation/reader/ReadAloudController.kt:421` (fixed, 821874d4f8)
- [x] Browse title batches stop after one capped batch, so rows past the first 60, or every row after a settings change, stay untranslated `app/src/main/java/reikai/presentation/translate/BrowseTitlesModel.kt:82` (fixed, 821874d4f8)
- [x] Erase input filter cuts any region's English that ends with another region's English, so lettered lines lose words `app/src/main/java/reikai/translate/page/erase/PageErase.kt:1073` (fixed, 8c6195eadb)
- [x] The queue reports a partly blank chapter as an unreadable answer, while the reader says part of it wasn't translated `app/src/main/java/reikai/translate/QueueSubject.kt:138` (fixed, 8c6195eadb)
- [x] An API key with one stray character is written to logcat, and from there into shared crash logs, when a page fails `app/src/main/java/reikai/translate/page/MangaPageTranslator.kt:867` (fixed, 693c38fca4)
- [x] A manga series' Translation page hides Prompt and Learn names whenever the text engine takes no prompt, though an AI page reader still learns names and reads the series' prompt `app/src/main/java/reikai/presentation/translate/GlossaryModel.kt:166` (fixed, 821874d4f8)
- [x] isDrawn still measures text against a page glyph that furigana pulls down, the same flaw f8854c8c7e fixed only in TextBlocks `app/src/main/java/reikai/translate/page/PageReader.kt:703` (fixed, 8c6195eadb)
- [x] The original dialog cannot scroll, so a long original or a multi-stretch selection is cut off `app/src/main/java/reikai/presentation/reader/ReaderTranslationLine.kt:199` (fixed, 821874d4f8)
- [x] In bilingual view, a stretch that is a single link nests the original's <a> inside the kept <a>, and the sanitiser breaks it apart `app/src/main/java/reikai/translate/TranslationSegments.kt:56` (fixed, 821874d4f8)
- [ ] Every page, record and seam write lists the whole pages folder while holding the process-wide write lock `app/src/main/java/reikai/translate/TranslationFolder.kt:485` Still open: the lock is per series now, but `UniFile.replace` lists the folder afresh on purpose, so a write never lands over a file it did not see. Trusting a kept listing needs a design.
- [x] exportMayPay is a one-caller alias of TranslationPlanning.covers, and its test reruns the kernel's cases `app/src/main/java/reikai/novel/export/EpubTextMode.kt:17` (fixed, 8c6195eadb)
- [x] The typed Model row and the listsModels flag are dead: every engine with a model setting lists models `app/src/main/java/reikai/presentation/translate/SettingsTranslationScreen.kt:569` (fixed, 821874d4f8)
- [x] Both details screens restate the translation gating, and two flags carry the same value `app/src/main/java/reikai/presentation/details/EntryDetailsContent.kt:124` (fixed, 821874d4f8)
- [x] The two novel selection menus are unpinned twins and already differ on when Show original is offered `app/src/main/java/reikai/presentation/reader/web/ChapterWebView.kt:35` (fixed, 821874d4f8)
- [x] The numbered-tag grammar is defined twice: TranslationSegments writes and checks tags by its own regex, TagMarkup.NAME restates it `app/src/main/java/reikai/translate/TranslationSegments.kt:78` (fixed, 821874d4f8)
- [x] EngineSelection.engine(role) has one production caller and the page-reader choice is decoded in two files `app/src/main/java/reikai/translate/engine/TranslationEngines.kt:43` (fixed, c56b65f524)
- [x] BubbleShapes keeps its own private flood fill, and its 'outside' pass repeats ShapeOps.fillHoles `app/src/main/java/reikai/translate/page/erase/BubbleShapes.kt:132` (fixed, 8c6195eadb)
- [x] NoteLayout writes LetterLine.outline's formula out three times instead of reading it `app/src/main/java/reikai/translate/page/letter/NoteLayout.kt:94` (fixed, 8c6195eadb)
- [x] Translation cache restates the shared SQL IN-list chunking kernel with its own 10,000 limit `data/src/main/java/reikai/data/translate/TranslationRepositoriesImpl.kt:32` (fixed, 4f2473f3d4)
- [x] Each caption region labels the whole page's connected parts twice, so erase cost grows with captions times page area `app/src/main/java/reikai/translate/page/erase/PageErase.kt:941` (fixed, 8c6195eadb)
- [x] A user-written prompt or a whole glossary name is deleted by one tap, with no confirm and no undo `app/src/main/java/reikai/presentation/translate/PromptListScreen.kt:135` (fixed, 0be9657d33)
- [x] Cleaning a scanlation on the default phone reader is a silent no-op: the series is switched on but the reader shows nothing and gives no reason `app/src/main/java/reikai/translate/page/MangaPageTranslator.kt:208` (fixed, 8c6195eadb)
- [x] The reader reads each on-device strip page three times, the archive walk the queue fix removed `app/src/main/java/reikai/presentation/reader/MangaReaderPages.kt:312` (fixed, 821874d4f8)
- [x] A restored 'this server charges' flag lands without its private address, switching off the paid-engine ask on this device `app/src/main/java/reikai/domain/translate/TranslationPreferences.kt:170` (fixed, 0be9657d33)
- [x] A blank line inside one engine answer splits its translated stretch, so half of it has no original `app/src/main/java/reikai/novel/content/NovelHtmlUtils.kt:249` (fixed, 821874d4f8)
- [x] An open's Idle write lands after the lane is released, so a reload that slips in between is dropped `app/src/main/java/reikai/presentation/reader/NovelReaderViewModel.kt:1372` (fixed, 821874d4f8)
- [x] Translated manga page bytes are held for every page of up to three chapters, outside the heap accounting `app/src/main/java/reikai/presentation/reader/MangaReaderPages.kt:95` (fixed, 821874d4f8)
- [x] Concurrent glossary writes can reload out of order and leave a stale names list `app/src/main/java/reikai/presentation/translate/GlossaryModel.kt:213` (fixed, 821874d4f8)
- [x] Opening Settings, Translation with translation off still builds every engine and restores the queue `app/src/main/java/reikai/presentation/translate/SettingsTranslationScreen.kt:135` (fixed, 821874d4f8)
- [x] A chapter-name job counts as whole with its only unit unanswered, so the backup engine never fills a blank or echoed name `app/src/main/java/reikai/translate/ChapterTranslator.kt:543` (fixed, 8c6195eadb)
- [x] Delete removes a units file before its .old sibling, so a failed sibling delete brings the old copy back `app/src/main/java/reikai/translate/TranslationFolder.kt:258` (fixed, a81b938824)
- [x] Custom HTTP fills placeholders one after another, so chapter text containing {text}, {source} or {target} is rewritten and can break the JSON body `app/src/main/java/reikai/translate/engine/CustomHttpEngine.kt:94` (fixed, c56b65f524)
- [x] Google free engine sends every text in a batch separately when only one of them contains a line break `app/src/main/java/reikai/translate/engine/GoogleFreeEngine.kt:28` (fixed, c56b65f524)
- [x] Lettered page bitmaps are encoded but never recycled, unlike the seam patch path `app/src/main/java/reikai/translate/page/MangaPageTranslator.kt:820` (fixed, a5bb6f3a67)
- [x] The numbered read's 'outside' list has no size cap, unlike the overlaid read's, and every entry is a paid request `app/src/main/java/reikai/translate/page/PageReader.kt:305` (fixed, 0be9657d33)
- [x] Orphan comment with no code under it in PageErase `app/src/main/java/reikai/translate/page/erase/PageErase.kt:1051` (fixed, 8c6195eadb)
- [x] A name whose spellings differ in uses shows as 'all uses' and cannot be saved as all uses `domain/src/main/java/reikai/domain/translate/GlossaryNames.kt:42` (fixed, 821874d4f8)
- [x] The FOSS stand-in sources compile only in the release workflow, so a mismatch with the ML Kit API first breaks the build at release time `translate-mlkit/build.gradle.kts:17` (fixed, c56b65f524)
- [x] translated() switches on the same status twice: answeredBy is computed by one when and only used inside a branch of the next `app/src/main/java/reikai/novel/export/NovelEpubExportWorker.kt:301` (moot, moved into TranslatedExport)
- [x] decodeDataAddress searches a hard-coded ";base64," literal beside the BASE64_MARKER constant it then uses for the offset `app/src/main/java/reikai/novel/export/EpubWriter.kt:349` (fixed, 8c6195eadb)
- [x] Billing.rereads and TranslationFiles.updateEpochs(written) carry defaults that only tests use `app/src/main/java/reikai/translate/TranslationActions.kt:127` (fixed, a81b938824)
- [x] TranslationJob combines queue.running into the progress notification and then discards it `app/src/main/java/reikai/translate/TranslationJob.kt:48` (fixed, 8c6195eadb)
- [x] ML Kit stores each failed model download's error message, and nothing ever reads it `app/src/main/java/reikai/translate/engine/MlKitEngine.kt:102` (fixed, c56b65f524)
- [x] LedPageReader passes `checks` to ReadingCheck.openIf where it is always true `app/src/main/java/reikai/translate/page/LedPageReader.kt:158` (fixed, 885e511c30)
- [x] MangaPageTranslator.part's `neighbour` default `{ null }` is never used `app/src/main/java/reikai/translate/page/MangaPageTranslator.kt:356` (fixed, a5bb6f3a67)
- [x] RegionAnswer.GARBLED and judge's nullable answer are unreachable in production, and readable's KDoc claims a link that does not exist `app/src/main/java/reikai/translate/page/RegionAnswer.kt:24` (fixed, a5bb6f3a67)
- [x] The sound-effect wording comment above PageReader.regionList belongs to soundEffects and is orphaned `app/src/main/java/reikai/translate/page/PageReader.kt:975` (fixed, a5bb6f3a67)
- [x] ReadingCheck.openIf's checks flag is always true at both of its production callers `app/src/main/java/reikai/translate/page/VisionPageReader.kt:53` (fixed, 885e511c30)
- [x] VisionPageReader's instructions default of empty string is never used `app/src/main/java/reikai/translate/page/VisionPageReader.kt:34` (fixed, a5bb6f3a67)
- [x] Onnx.outputs(count) is a leftover generalisation: its only caller asks for one output since SAM was deleted `app/src/main/java/reikai/translate/page/free/Onnx.kt:37` (fixed, a5bb6f3a67)
- [x] Field.toPage() is used only by a test `app/src/main/java/reikai/translate/page/image/Mask.kt:126` (fixed, a5bb6f3a67)
- [x] Parameter flexibility nobody uses: MaskOps.dilate kh, TextDetector threshold default, Inpaint.telea radius default `app/src/main/java/reikai/translate/page/image/Raster.kt:146` (fixed, a5bb6f3a67)
- [x] MODELS_2 release constant is dead since SAM was removed `app/src/main/java/reikai/translate/page/model/PageModel.kt:4` (fixed, a5bb6f3a67)
- [x] LetterPainter KDoc says it holds one Paint but it holds three `app/src/main/java/reikai/translate/page/letter/LetterPainter.kt:13` (fixed, a5bb6f3a67)
- [x] GlossaryRepository.delete has no production caller; only its own repository test reaches it `data/src/main/java/reikai/data/translate/TranslationRepositoriesImpl.kt:109` (fixed, 821874d4f8)
- [x] GlossaryRepository.delete(type, entryId, source) has no production caller since glossary edits moved to edit() `domain/src/main/java/reikai/domain/translate/TranslationStores.kt:51` (fixed, 821874d4f8)
- [x] Two translation workers restate Context.appGraph as context.metroGraph<AppGraph>() `app/src/main/java/reikai/translate/TranslationJob.kt:37` (fixed, 4f2473f3d4)
- [x] Prompt tone and content keys are repeated as string literals in Settings, separate from the PromptStyle maps `app/src/main/java/reikai/presentation/translate/SettingsTranslationScreen.kt:628` (fixed, 821874d4f8)
- [x] The KDoc of GroupViewerFlags and SetNovelViewerFlags lists the flags they carry but leaves out the translate switch `app/src/main/java/reikai/domain/merge/GroupViewerFlags.kt:4` (fixed, b6f9a2a875)
- [x] The rule that filters a selection to one type's raw ids is written three times `app/src/main/java/reikai/presentation/library/EntryLibraryTranslation.kt:25` (fixed, 4f2473f3d4)
- [x] The rule "a delete that throws reports failed" is written in two different shapes `app/src/main/java/reikai/presentation/library/EntryLibraryTranslation.kt:46` (fixed, 08c0aee3a2)
- [x] Selection Translate/Spell carry two hide mechanisms, a nullable callback and a translationOn gate, with opposite defaults `app/src/main/java/reikai/presentation/reader/NovelViewportCallbacks.kt:58` (fixed, 821874d4f8)
- [x] The bilingual original's dimming (0.6) is restated in reader.css with no twin-values pin `app/src/main/java/reikai/presentation/reader/text/NovelChapterTags.kt:268` (fixed, 821874d4f8)
- [x] The 'chapter name translated' rule is written inline at three sites `app/src/main/java/reikai/translate/ChapterTranslationService.kt:300` (fixed, 4f2473f3d4)
- [x] NovelQueueSubject computes a group's on-disk flags twice inline; its manga twin factors it into one helper `app/src/main/java/reikai/translate/NovelQueueSubject.kt:238` (fixed, 4f2473f3d4)
- [x] The rule for which answer counts as a context unit is written in two places `app/src/main/java/reikai/translate/TranslationRun.kt:491` (fixed, 4f2473f3d4)
- [x] The LLM contract kernel lives in AiEngine's companion, so Claude, Gemini Nano and the page reader depend on the OpenAI engine class `app/src/main/java/reikai/translate/engine/AiEngine.kt:254` (fixed, c56b65f524)
- [x] The loop that changes only the text between numbered tags is written three times `app/src/main/java/reikai/translate/engine/TagMarkup.kt:40` (fixed, 821874d4f8)
- [x] EngineSetting.Charges carries a `finds` lambda whose only value is Spending.findsCredential(this) `app/src/main/java/reikai/translate/engine/EngineSetting.kt:50` (fixed, c56b65f524)
- [x] The manga queue subject queries chapters once per series, while its own chapterNames and the novel twin each make one batched call `app/src/main/java/reikai/translate/page/MangaQueueSubject.kt:117` (fixed, 8c6195eadb)
- [x] withSideNotes builds its crop by hand instead of calling Box.around(...).grown(margin, within = page.bounds) `app/src/main/java/reikai/translate/page/PageReader.kt:726` (fixed, a5bb6f3a67)
- [x] The test for "a found box holds the region's box within HOLD" is restated in wholeText and wholeDrawings `app/src/main/java/reikai/translate/page/PageReader.kt:413` (fixed, a5bb6f3a67)
- [x] PageErase defines private median and overlap helpers that repeat ShapeOps.percentile and Box.intersectionArea `app/src/main/java/reikai/translate/page/erase/PageErase.kt:1228` (fixed, 8c6195eadb)
- [x] Box.shareIn restates Box.intersectionArea, and PageErase.overlap restates it a third time `app/src/main/java/reikai/translate/page/image/Raster.kt:77` (fixed, 8c6195eadb)
- [x] ShapeOps.window is MaskOps.dilateWhole's row pass under another name `app/src/main/java/reikai/translate/page/image/ShapeOps.kt:216` (fixed, 8c6195eadb)
- [x] The rule for growing a line to the whole glyph is written twice in TextBlocks `app/src/main/java/reikai/translate/page/image/TextBlocks.kt:252` (fixed, 8c6195eadb)
- [x] DrawnStyle hand-writes a 30-line chessboard distance transform where two existing dilations would do `app/src/main/java/reikai/translate/page/letter/DrawnStyle.kt:112` (fixed, 8c6195eadb)
- [x] One build fact, whether ML Kit is compiled in, is stated three times per flavor and checked twice per engine `translate-mlkit/src/noop/kotlin/reikai/translate/mlkit/MlKitTranslator.kt:9` (fixed, c56b65f524)
- [x] EPUB export's remote-address scrub misses CSS image-set() and escaped url(), so an exported book can still contact the source when opened `app/src/main/java/reikai/novel/export/EpubWriter.kt:416` (fixed, 8c6195eadb)
- [x] Model files stream through the shared cached OkHttp client and may be copied into its 5 MiB HTTP cache `app/src/main/java/reikai/translate/page/model/PageModels.kt:30` (fixed, c56b65f524)
- [x] chapterNames loads every chapter of each queued series on each queue state change, just to name the queued ones `app/src/main/java/reikai/translate/page/MangaQueueSubject.kt:101` (fixed, 8c6195eadb)
- [x] PageTextLines and PageTextBlocks are suspend interfaces taking a page that their only production caller ignores `app/src/main/java/reikai/translate/page/PageReader.kt:113` (fixed, a5bb6f3a67)
- [x] Passage and details translation dialogs reuse a page-scoped model, so a reopened dialog first shows the previous answer and a rotation asks the engine again `app/src/main/java/reikai/presentation/translate/DetailsTranslationDialog.kt:185` (fixed, 821874d4f8)
- [x] Decision points to an open question in translation.md that does not exist `docs/dev/subsystems/manga-page-translation.md:107` (fixed, c56b65f524)
- [x] Translation's additions to two Mihon build files are not fenced with RK markers `gradle/libs.versions.toml:47` (fixed, c56b65f524)
- [x] Clear empties the whole translation queue in one tap, from a top-level button beside Pause `app/src/main/java/reikai/presentation/translate/TranslationQueueSection.kt:303` (fixed, 0be9657d33)
- [x] An online manga chapter is not translated ahead, though the user guide says chapters ahead are translated in advance `app/src/main/java/eu/kanade/tachiyomi/ui/reader/loader/HttpPageLoader.kt:73` (fixed, 821874d4f8)
- [ ] A page lettered in a user font is keyed by the font's file name, not by the face actually drawn `app/src/main/java/reikai/translate/page/MangaPageTranslator.kt:880` Still open: keying the face would change every such page's key, so its kept page would be drawn again.
- [x] A failed free redraw on a chapter nobody agreed to pay for still shows 'Translation failed', despite b7efbae594 `app/src/main/java/reikai/presentation/reader/MangaReaderPages.kt:370` (fixed, 821874d4f8)
- [x] A sign the read lists outside every block is marked drawn with no bubble check, the rule 3c81cf801d made bubble-aware elsewhere `app/src/main/java/reikai/translate/page/PageReader.kt:310` (fixed, 8c6195eadb)
- [x] Page-model credits are still titled 'Translation models' after 548c8a4fe2 renamed them 'page models' everywhere `app/src/main/java/reikai/presentation/translate/TranslationCredits.kt:39` (fixed, 821874d4f8)
- [x] The 'This device' page reader is Japanese only, but Settings no longer says so and the failure blames the engine `i18n/src/commonMain/moko-resources/base/strings.xml:2391` (fixed, 821874d4f8)
- [x] Join box guard still treats every block answered no-text as never read alone, though bad0fd36fe now reads such a block in an unread bubble `app/src/main/java/reikai/translate/page/PageReader.kt:228` (fixed, 8c6195eadb)
- [x] A manga chapter that opens with no pages still counts as translated `app/src/main/java/reikai/translate/page/MangaQueueSubject.kt:134` (fixed, 8c6195eadb)
- [ ] copiesRead re-asks a region already read alone, so a free engine answers the same question twice `app/src/main/java/reikai/translate/page/PageReader.kt:369` Still open: dropping the second question changes what is asked and may change what is read.
- [x] A novel chapter saved from an in-app page never reaches the pre-translation hook `app/src/main/java/reikai/novel/source/NovelPageFetcher.kt:105` (fixed, 821874d4f8)
- [x] Custom engine address and request template are shown and edited unmasked, though the app expects keys in them `app/src/main/java/reikai/presentation/translate/SettingsTranslationScreen.kt:564` (fixed, 821874d4f8)
- [x] On-phone page reads do not check the stop gate between pages of a group `app/src/main/java/reikai/translate/page/PagePipeline.kt:134` (fixed, 8c6195eadb)
- [x] Read aloud speaks a mostly translated INCOMPLETE chapter in the chosen voice, not the translation's language `app/src/main/java/reikai/translate/NovelChapterTranslation.kt:74` (fixed, 821874d4f8)
- [x] A bubble region the lettering cannot plan is still erased and then dropped without a word, and the page is kept as whole `app/src/main/java/reikai/translate/page/letter/Lettering.kt:74` (fixed, 8c6195eadb)
- [ ] A record's size and its page's seams depend on the device heap, so a restored folder re-reads after any draw change `app/src/main/java/reikai/translate/page/MangaPageTranslator.kt:378` Still open: a record made at one size whatever the heap needs a new record format and a design.
- [x] The atomic queue write never fsyncs the .part file before the rename, despite its doc comparing it to AtomicFile `app/src/main/java/reikai/util/WholeFileWrite.kt:13` (fixed, 0be9657d33)
- [x] Paragraphs left as written get a mark and an original identical to the shown text, so bilingual view shows them twice `app/src/main/java/reikai/translate/ChapterTranslationService.kt:276` (fixed, 821874d4f8)
- [x] Which learned names survive the 100-name page cap depends on an unordered glossary read `app/src/main/java/reikai/translate/page/MangaPageTranslator.kt:934` (fixed, 0be9657d33)
- [x] Every system stop of the translation job pauses the queue, not only the daily time limit `app/src/main/java/reikai/translate/TranslationJob.kt:74` (fixed, 8c6195eadb)
