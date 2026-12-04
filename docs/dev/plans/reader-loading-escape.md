# Reader loading escape

## Goal

While a chapter loads, the reader can always be left, and the chapter opened in WebView, for manga and novels alike. Today a novel's first open behind a site check sits on a Loading dialog with no buttons for up to three minutes (unseensnick/Reikai#86).

## Why

`ReaderDialog.Loading` is an `AlertDialog` with an empty `onDismissRequest` and no buttons (`ReaderActivity.kt`, the `ReaderDialog.Loading` branch), so Back and outside taps do nothing. A novel raises it for its first open (`NovelReaderViewModel.load` sets `ReaderLoadState.Loading`, collected in `ReaderEngine`'s `init`), and a plugin call through the shared `CloudflareInterceptor` can take `CALL_TIMEOUT_MS` (180 s, `LnPluginHost`) before it fails. Manga raises the same dialog for a step, a pick or a reload (`MangaReaderProvider.loadState`, from `ReaderViewModel.reportExplicitLoad`).

**The references all keep the first open non-modal.** Mihon's first open draws a `LoadingScreen` and returns before the app bars, but Back works; its step dialog is the same buttonless `AlertDialog` as ours (`refs/mihon` `ReaderActivity`, `isLoadingViewer` and `isLoadingAdjacentChapter`). Tsundoku keeps Mihon's. LNReader draws its chapter loading screen with the app bar over it (`ReaderScreen.tsx`, `ChapterLoadingScreen`). Reikai's manga first open already follows Mihon (an inline `ReaderProgressIndicator`); only the novel first open is modal.

## Approach

### The foundation: a load has no effect until it lands, and Cancel withdraws the request

Two rules, together. **A load does nothing visible until it lands**: fetching a chapter (its page loader and pages, or its text) has no side effect on reading state, and every effect an explicit load has (history, the read timer, the page it opens at, a skip mark or a finished mark on the chapter left, the viewer's chapters, the neighbours' preloads) happens at its commit and only there. **Cancel withdraws the request and never stops the work**: the fetch runs on to its end, and its commit runs only while its request is still the latest. Earlier drafts cancelled the load's coroutine, and every point a cancel could land needed a guard; later, withdrawing left the effects a load makes before its commit standing. With both rules a withdrawn load leaves nothing behind but a fetched chapter, which is ordinary cached state.

**The commit decides, then acts.** The landing is decided on Main with no suspension between the ticket check and the swap: check the ticket, capture the chapter being left, take the read clock, set the viewer's chapters (manga `viewerChapters`, novel `commitOpen`'s state writes) and clear the loading state. Only then run the suspending writes (history, the skip or finished mark, cancelling queued downloads), which no Cancel can withdraw since the landing has happened. Today manga's check (`chapterSwitches.isLatest`) is followed by the suspending `cancelQueuedDownloads` before `mutableState.update`, so a Cancel could slip between them.

**Every effect of an explicit load, and where it goes.** Rule 1 is complete only against this list, which a build step pins by test:

| Effect today | Reader | Today | Goes |
|---|---|---|---|
| `flushProgress` of the chapter left | both | before the fetch | commit (manga `loadAdjacent`; novel `goTo` already flushes in `commitOpen`) |
| `updateHistory` (history row, read clock `take`) | both | before the fetch | commit, the chapter left captured before the swap |
| read clock | both | stopped by `updateHistory`, restarted after | held (`holdReadTimer`) while an explicit load is in flight, released on commit or withdraw, so waiting on the dialog is not counted as reading |
| finished mark (`ChapterProgress.Percent.END`) | novel | before the fetch | joins `skipMark`, written after the commit |
| mark read on skip | both | after the load, by comparing ids | after the commit, and only when this request landed |
| `requestedPage` reset to 0 on a finished chapter | manga | before the fetch | stays before: `HttpPageLoader.getPages` loads from it first, and the viewers read it only for the chapter on screen |
| `resolveReadingOrder(around)` | novel `followSession` | before the fetch | stays; `withdrawLoad` resolves it again around `currentChapterId` |
| read aloud stopped (`onUserNavigated`), `retryFailedPlugin`, `warmFailures.clear()` | novel | before the fetch | stay: harmless when withdrawn |
| picture cache evicted (`pictureCache.evict`) on a source reload | novel | inside the fetch | stays; a withdrawn source reload has already dropped the old pictures, which refetch on demand |
| `cancelQueuedDownloads`, neighbour preload | manga | in the commit | after the landing is decided |

**Requests.** Manga's page switches already carry tokens (`ChapterSwitches`: `requestFromPage`, `isLatest`); a pick or a step calls `beginExplicit` (the first open in `init` takes no ticket: there is nothing to withdraw it to, and Back closes the reader), which advances the same counter so it outranks any switch, and lands unconditionally. Explicit loads get their own counter beside it: `beginExplicit` returns a ticket from it, the commit lands an explicit load only while its ticket is the latest explicit one, and `isLoadingAdjacentChapter` and a failure are written only for that ticket. A separate counter is needed because a page switch must not make an explicit load stale, and one explicit load's end must not clear a newer one's state. `withdraw(ticket)` advances the explicit counter only if that ticket is still the latest, so an older Cancel never withdraws a newer step, and clears the flag at once. The novel reader's commit check (`requested == pendingChapterId` and an unchanged text generation) cannot tell a reload from the open it repeats, so it becomes a ticket counter too, used by the commit, the failure path and the restore redirect alike. `withdrawLoad`, in the lane and only for the latest ticket, advances it, puts `pendingChapterId` back on `currentChapterId`, clears `skipMark` and `sourceReloadId`, releases the held read clock, resolves the reading order around `currentChapterId` again, and sets Idle; a load read aloud started is withdrawn with read aloud stopped, since `followReadAloud` reacts only to new moves.

`ReaderProvider` gains `withdrawLoad(chapterId)`, which each provider maps to its latest ticket when that ticket is for `chapterId` (for a novel, its `requested` chapter or resolved target), and ignores otherwise. The engine's `openJob` only waits on flows (`openChapter`), so the engine still cancels it and clears `failedPick`; that cancels a waiter, not a load.

**What a withdrawn fetch leaves.** A manga chapter fetched for a withdrawn request is still `Loaded` on its shared `ReaderChapter`. When it is in the live chapter set (a step to the next chapter, or a preload whose waiter was cancelled), the shared fetch's own completion in `MergedChapterLoader` sends `ReloadViewerChapters`, whoever is still waiting, since the viewer adds a neighbour's pages only when handed the set again and today only `preload`'s caller sends it; otherwise (a far pick) it is unloaded and its page loader recycled once no other request waits on it, since only `unref` recycles a loader and the chapter holds no reference. A novel chapter fetched for a withdrawn request stays in `htmlCache` like a warmed one, unless its translation stopped (`Original(stopped)`, never cached, novel-translation.md), since nobody wanted it any longer, and its completion calls `rebuildWindow`, as `warmNeighbour` does, so the window picks it up.

### One fetch per chapter

A request for a chapter already being fetched waits on that fetch rather than starting a second beside it. Manga: `ChapterLoader.loadChapter` skips only a `Loaded` chapter (`chapterIsReady`), so a step can start a second fetch of the chapter a preload is fetching, the two writing one `ReaderChapter` in turn. `MergedChapterLoader` (Reikai's) keeps one in-flight fetch per chapter id, run in the reader's `viewModelScope`, passed in (it takes only `appScope` today, and a fetch outliving `onCleared`'s `unref` would leave a loader never recycled); `retryInit` builds a new loader, whose map starts empty, and `loadChapter` awaits it; a caller whose own job is cancelled (`nextChapterPreloadJob`, cancelled when a step overtakes it) stops waiting, while the fetch goes on for the step that needs it. A reload waits for a fetch in flight to end before `unloadForReload`. Mihon's `ChapterLoader` is not touched. Novel: an open waits on a warm of the same chapter (`warmsInFlight.awaitIdle`) but not on another open, so opens register in `warmsInFlight` too, and reopening a chapter whose withdrawn open is still fetching waits on that fetch instead of queueing a second plugin call behind it.

### A reload cannot be withdrawn

A manga reload empties its chapter before fetching it again (`unloadForReload`), so there is nothing to return to: withdrawing would leave the viewer on recycled pages, and hiding the dialog would leave the reader on an empty chapter, with steps and auto-scroll free to act on it. Its dialog stays modal and offers Open in WebView and Close reader. A novel reload keeps its chapter on screen, so its dialog offers Cancel, which withdraws it like a step. The two differ by that one mechanism, recorded in the reader subsystem doc's Decisions. A manga reload that fails has emptied its chapter the same way yet reports `canKeepReading = true` (`MangaReaderProvider`), which leaves the emptied chapter on screen after giving up, and its Retry goes through `chapterList.open`, a pick. `AdjacentLoadFailure` gains a reload flag, from which the failure reports `canKeepReading = false` and Retry calls `reloadChapter`.

### First open: Mihon's shape, with the top bar

Neither type raises a dialog for its first open. While no chapter is on screen (`currentChapterId` is -1) and the load state is Loading, the reader shows `ReaderProgressIndicator` for both types, tinted by the engine's `coverSeed` (`ReaderViewModel.coverSeedColor` is manga's and null for a novel); today it is set and cleared only on manga's path (`updateViewer`, `setChapters`). Back closes the reader, which ends the load with the reader's scope.

The top bar is drawn over the indicator (LNReader's shape, not Mihon's), and only the top bar, since a tap still reaches `toggleMenu`. `ReaderAppBars` (an RK change) takes each bar's visibility separately at render time: the top `menuVisible || firstOpen`, the bottom `menuVisible && !firstOpen`. Today's one `visible` has six readers, and each takes its bar's value: the top bar and `topBarBottom`'s report take the top's; the bottom bar, the vertical rail (next, previous, seek), the read-aloud controls' padding and `showing`'s `bottomBarTop` take the bottom's. Each bar gets its own clearing effect in place of `LaunchedEffect(visible)`, so `topBarBottom` is cleared when the forcing ends with the menu closed and the novel renderer drops its top inset. Nothing calls `setMenuVisibility`, the system bars and `setMenuOpen` are untouched, and the forcing ends by itself when the chapter lands. Bookmark and reload are hidden during a first open (manga's bookmark would do nothing, the novel's would mark a chapter not yet shown), and the ⋮ offers Open in WebView once the loading chapter's page is known (Resolving the page below).

**Manga's first open reports Loading too.** `MangaReaderProvider.loadState` maps only a step today, so it emits `Loading(openingChapterId)` while `viewerChapters` is null with no `initError`. `ReaderEngine` raises `ReaderDialog.Loading` only when a chapter is on screen.

### Steps and picks: the dialog gets exits

The dialog stays modal, as Mihon's does, but gains Open in WebView (once the chapter's page is known) and Cancel, and Back and an outside tap mean Cancel, which withdraws the request and leaves the reader on the chapter on screen. The Loading branch moves out of `ReaderActivity`'s `when` into its own composable (RK-fenced call site) so a UI test can reach it. `ReaderDialog.Loading` becomes a data class carrying the chapter id, whether it is a manga reload (which offers Close reader in place of Cancel), and its page, null until known.

### Loading names its chapter

`ReaderLoadState.Loading` becomes a data class with the chapter id and whether it is a reload; every `== ReaderLoadState.Loading` becomes an `is` check (`ReaderEngine`, `NovelReaderViewModel` at its four sites, `MangaReaderProvider`, and the cases in `ReaderEngineTest`). The novel model emits Loading again once its target is resolved, since the restore redirect and `copiesToOpen` can change it after the first write. Manga's `State` carries the loading chapter's id beside `isLoadingAdjacentChapter`.

### Resolving the page

The engine never resolves a loading chapter's page inside its `loadState` collector, which handles states one at a time: a novel's `chapterWebUrl` can call the plugin's `resolveUrl` (`NovelSource.webUrl`), which waits on the plugin's slot the stalled load holds for up to `CALL_TIMEOUT_MS`, and would hold back the dialog and its Cancel. So the collector raises the dialog (or, on a first open, the top bar's entry) at once, and a separate job resolves the page and fills it in. The job is cancelled when the state leaves Loading or names another chapter, and fills in the dialog only while it is still `Loading` for that chapter, so it never brings back a dismissed dialog or replaces a sheet.

For a load in flight an LN plugin source answers without its plugin, by `NovelSource.webUrl`'s own fallback (the path if absolute, else `site` + path); a typed capability on `NovelSource` says whether `resolveUrl` can wait on a load, answered only by `LnPluginSource`, and the APK and IReader kinds keep calling theirs, which join paths their own way. Manga's page comes from `getChapterUrl`, which answers only once the chapter lists are ready (`chapterListsReady`), and the state does not change when they become ready, so manga's lookup awaits `awaitChapterLists()` inside the job. A failure's page is looked up as today, without waiting, since a failure before the lists are built would wait forever.

### WebView during a load

Open in WebView leaves the load running. A page saved there during a novel load reaches `chapterSaved`, whose handler only reloads an Idle or Failed chapter. It now also handles a load in flight whose `requested` chapter or resolved target is the saved chapter: it withdraws that load's ticket and loads again, so the stalled load can never land over the saved copy. The new load reads the saved copy without waiting on a warm of that chapter (`warmsInFlight.awaitIdle`), which may be stuck on the same site check. A site check passed in the browser does not reach a hidden solve already in flight (`CloudflareInterceptor` uses a clearance only from its own solve), so the honest outcome is that the waiting load fails and Retry succeeds.

### What a withdrawn load still holds

A withdrawn load keeps its resources until it ends: a plugin call its engine's slot for up to `CALL_TIMEOUT_MS`, an abandoned site solve the interceptor's lock for its 30 s latch plus any FlareSolverr fallback, a hidden-page fetch `PluginPageRenderer`'s mutex for up to 60 s. Opening another chapter of the same source can wait behind it, bounded by those; the reader shows the dialog meanwhile, and that wait can be withdrawn too.

## Key files

- `eu/kanade/tachiyomi/ui/reader/ReaderActivity.kt`, the `ReaderDialog.Loading` and `ReaderDialog.LoadFailed` branches, `ReaderProgressIndicator`.
- `reikai/presentation/reader/ChapterSwitches.kt`, `beginExplicit`, `isLatest`: the tokens explicit loads join.
- `reikai/presentation/reader/ReaderEngine.kt`, `init`'s `loadState` collector, `openChapter`, `openJob`, `failedPick`.
- `reikai/presentation/reader/ReaderDialog.kt`, `ReaderLoadState.kt`, `ReaderProvider.kt`, `MangaReaderProvider.kt`.
- `reikai/presentation/reader/NovelReaderViewModel.kt`, `load`, `warmsInFlight`, `followReadAloud`, the `chapterSaved` handler.
- `eu/kanade/tachiyomi/ui/reader/ReaderViewModel.kt`, `loadChapter`, `reportExplicitLoad`, `loadAdjacent`, `reloadChapter`; `eu/kanade/tachiyomi/ui/reader/loader/MergedChapterLoader.kt`, `loadChapter`.
- `reikai/novel/source/NovelSource.kt`, `webUrl`; `eu/kanade/presentation/reader/appbars/ReaderAppBars.kt`, every reader of `visible` and `showing`.

## Build order

1. **Effects at the commit, requests, one fetch per chapter.** Manga's pre-fetch effects moved into the commit, and moves reported by the request's own landing; the novel finished mark into `skipMark`; the explicit ticket counter beside `ChapterSwitches`' and `withdraw`; the novel ticket through commit, failure and restore redirect; `withdrawLoad`; what a withdrawn manga fetch leaves; `MergedChapterLoader`'s one fetch per chapter and opens in `warmsInFlight`. The manga harness gains a hold gate on fetches, as the novel harness has `holdPluginLoads`. Check: a withdraw probe added to `ReaderLoadFailureConformanceTest`, over both providers: a withdrawn step never lands even when its fetch succeeds later, leaves history and the chapter left's marks untouched and the read clock running again, the state is Idle at once, a failure after the withdraw reports nothing, and an older Cancel does not withdraw a newer step. Manga only: a Cancel arriving while the commit's suspending writes run does not undo a landing, and one arriving before the check withdraws it; a page switch does not make an explicit load stale; a preload whose waiter was cancelled still hands the viewer its pages; a failed reload's Retry reloads; a withdrawn step to the next chapter whose fetch succeeds hands the viewer its pages; a withdrawn far pick's loader is recycled; a step and a preload of one chapter make one fetch, and cancelling the preload's job leaves the step's fetch running. Novel only: a withdrawn open's fetched chapter joins the window; a withdrawn read-aloud load leaves the reading order around the chapter on screen; a withdrawn reload of the chapter on screen does not land; a reopen waits on a withdrawn open's fetch; a withdrawn read-aloud load stops read aloud. Each seen red by mutation.
2. **State, engine and page job.** `Loading(chapterId, reload)`, the first-open rule, manga's first-open Loading, the page job, the typed `resolveUrl` answer, the failed manga reload's `canKeepReading`. Check: `ReaderEngineTest`'s Loading cases given a chapter on screen in the fake (a chapterless Loading raises no dialog), plus fake-provider tests that a first open raises no dialog, that the dialog is raised while the fake's page lookup is still suspended and its page fills in after, that a page arriving after the dialog was dismissed raises nothing, and that a withdrawn pick never reports opened.
3. **Saved page during a load.** Check, novel only: a page saved during a stalled load withdraws it and loads the saved copy without waiting on a stuck warm, and the stalled load never lands.
4. **Host.** The extracted Loading composable with Cancel, or Close reader for a manga reload, the indicator for both first opens, the split bar visibility. Check: a Compose UI test that the step dialog shows Open in WebView and Cancel and that Back cancels, that a manga reload's shows Close reader and a novel reload's Cancel, and that a first open shows the top bar with its WebView entry, no bookmark or reload, and no bottom bar after a tap; then on device, a novel behind a site check opened and its first open backed out of, a step cancelled with the reader still on its chapter, and the same chapter reopened, timing the wait.

## Open questions

None open.

## Decisions & tradeoffs

- **Cancel withdraws a request; it never cancels a fetch.** Nothing stops halfway; the cost is that a withdrawn fetch runs to its end and holds its source's resources meanwhile, as a stuck plugin call already does, and a novel translation stops at its next chunk (novel-translation.md, One call per chapter).
- **A load has no effect until it lands.** History, the read clock, the opening page and the chapter left's marks are written at the commit, so withdrawing a load needs no undo.
- **A manga reload offers Close reader, not Cancel**, because it has already emptied its chapter; a novel reload keeps its chapter and is withdrawn like a step.
- **First opens follow the references; steps keep a modal dialog**, since a step has a chapter to fall back to and the dialog stops a second step piling up.
- **The top bar shows during a first open, unlike Mihon**, because Open in WebView is the one action that unblocks a site check; only the top bar, since the bottom bar's buttons act on a chapter that is not there yet.
- **A withdrawn step leaves an in-flight page switch dropped** (`beginExplicit`), as a completed step does; the reader is on the same page, so nothing visible is lost.
- **Cancel stops read aloud** when read aloud started the load, rather than leaving the speech a chapter ahead of the page.
