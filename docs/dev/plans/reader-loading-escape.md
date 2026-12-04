# Reader loading escape

## Goal

While a chapter loads, the reader can always be left, and the chapter opened in WebView, for manga and novels alike. Today a novel's first open behind a site check sits on a Loading dialog with no buttons for up to three minutes (unseensnick/Reikai#86).

## Why

`ReaderDialog.Loading` is an `AlertDialog` with an empty `onDismissRequest` and no buttons (`ReaderActivity.kt`, the `ReaderDialog.Loading` branch), so Back and outside taps do nothing. A novel raises it for its first open (`NovelReaderViewModel.load` sets `ReaderLoadState.Loading`, collected in `ReaderEngine`'s `init`), and a plugin call through the shared `CloudflareInterceptor` can take `CALL_TIMEOUT_MS` (180 s, `LnPluginHost`) before it fails. Manga raises the same dialog for a step, a pick or a reload (`MangaReaderProvider.loadState`, from `ReaderViewModel.reportExplicitLoad`).

**The references all keep the first open non-modal.** Mihon's first open draws a `LoadingScreen` and returns before the app bars, but Back works; its step dialog is the same buttonless `AlertDialog` as ours (`refs/mihon` `ReaderActivity`, `isLoadingViewer` and `isLoadingAdjacentChapter`). Tsundoku keeps Mihon's. LNReader draws its chapter loading screen with the app bar over it (`ReaderScreen.tsx`, `ChapterLoadingScreen`). Reikai's manga first open already follows Mihon (an inline `ReaderProgressIndicator`); only the novel first open is modal.

## Approach

### First open: Mihon's shape, with the top bar

Neither type raises a dialog for its first open. While no chapter is on screen (`currentChapterId` is -1) and the load state is Loading, the reader shows `ReaderProgressIndicator` for both types; today it is set and cleared only on manga's path (`updateViewer`, `setChapters`). Back closes the reader. The top bar is drawn over it (LNReader's shape, not Mihon's), and only the top bar: `ReaderAppBars` takes its two bars' visibility separately (an RK change), the top one `menuVisible || firstOpen` and the bottom one `menuVisible && !firstOpen` at render time, since a tap still reaches `toggleMenu` and would otherwise show next, previous and seek for a chapter that is not there; nothing calls `setMenuVisibility`, the system bars stay as they are, `setMenuOpen` is not told, and the forcing ends by itself when the chapter lands; the page-readout check uses the same value, and the cover report gates `topBarBottom` on the top bar's own value rather than the shared one, so the novel renderer still learns the bar's height. Bookmark and reload are hidden during a first open, since manga's bookmark would be a silent no-op there and the novel's would bookmark a chapter not yet shown. Its ⋮ offers Open in WebView for the `Loading` state's chapter id until the first chapter lands, since `engine.webUrl` and `engine.currentChapterId` are null and -1 until then. The page is resolved by `provider.chapterWebUrl` when the ⋮ menu opens, not in the engine's collector, and the item is listed only when it resolves.

**Manga's first open reports Loading too.** `MangaReaderProvider.loadState` maps only a step today, so it emits `Loading(openingChapterId)` while `viewerChapters` is null with no `initError`. The page comes from `getChapterUrl`, which answers only once the chapter lists are ready (`chapterListsReady`). The state does not change when the lists become ready (`manga` is written before `chapterListsLoaded` completes, and `state` holds still until `viewerChapters` lands), so a collector resolving the page once would keep a null for good; resolving it when the menu opens is what makes the entry appear once the lists are ready. `ReaderEngine` raises `ReaderDialog.Loading` only when a chapter is on screen.

### Steps, picks and reloads: the dialog gets exits

The dialog stays modal, as Mihon's does, but gains Open in WebView (when the chapter has a page) and Cancel, and Back and an outside tap mean Cancel. The Loading branch moves out of `ReaderActivity`'s `when` into its own composable (RK-fenced call site) so a UI test can reach it. `ReaderDialog.Loading` becomes a data class carrying the chapter id; a step's chapter is already in the lists, so its page resolves when the dialog is raised.

### Loading names its chapter

`ReaderLoadState.Loading` becomes a data class with the chapter id; every `== ReaderLoadState.Loading` becomes an `is` check (`ReaderEngine`, `NovelReaderViewModel` at its four sites, `MangaReaderProvider`, and the cases in `ReaderEngineTest`). The novel model emits Loading again once its target is resolved, since the restore redirect and `copiesToOpen` can change it after the first write. Manga's `State` carries the loading chapter's id beside `isLoadingAdjacentChapter`. The engine resolves the page with `provider.chapterWebUrl`, as it does for a failure.

### Cancel puts the reader back where it was

A new `ReaderProvider.cancelLoad()`, and the engine's own part:

- **Engine:** cancels `openJob` and clears `failedPick`, so a cancelled pick cannot fire `onChapterOpened` later.
- **Novel:** keeps the latest `load` job (goTo, reload, settings, read-aloud and retry all launch one) and cancels it, and the load calls `ensureActive()` inside the lane before `commitOpen`, since a cancelled reload asks for the chapter already pending and would otherwise pass the `requested == pendingChapterId` check; then, in the lane and only if `pendingChapterId` still equals the cancelled load's `requested` (the compare the file already uses, so a `goTo` or `followSession` that took the lane since keeps its own open), `pendingChapterId = currentChapterId`, `skipMark` and `sourceReloadId` cleared, `startReadSession(resume = true)` as the failure path does, and Idle. A load that read aloud started is cancelled with read aloud stopped, since `followReadAloud` reacts only to new moves and would leave the reader behind the speech. The catch's rethrow stays, since leaving the reader cancels the same scope.
- **Manga:** `reportExplicitLoad` records its own `coroutineContext.job`; each caller's launch is dedicated (the engine's `stepChapter`, `loadNewChapterFromDialog`, the reload), so cancelling it touches nothing that must survive. `ChapterLoader.loadChapter` sets `State.Error` on any throwable, a cancellation included, on the `ReaderChapter` the transition page draws; an RK island resets a cancelled chapter to `Wait` and recycles its page loader, but only while `chapter.pageLoader` is still the loader this call made and the state is still `Loading`: `loadAdjacent` does not skip a chapter already loading (`chapterIsReady` checks only `Loaded`), so a step can load the very chapter whose preload it just cancelled, and an unguarded reset would recycle the loader on screen.
- **Cancel decides by what is on screen after the cancel**, since the load can finish first (at `ReaderViewModel`'s `Event.ReloadedChapter` send, or after `viewerChapters` is set): a chapter that reached `Loaded` counts as landed and nothing changes. `cancelLoad` returns whether a chapter is left to show, and when none is, the engine closes the reader through the same path the failure dialog's give-up uses for a load that reached nothing.
- **A manga reload has thrown its chapter away**: `unloadForReload` empties the chapter and, for a reload from source, its cached page list and images. A plain reload's page list is usually back in the cache by then (`HttpPageLoader.recycle` writes it). So Cancel on a manga reload opens the chapter again from what is left, the downloaded copy or the cached page list, and closes the reader when neither is there. A novel reload keeps its chapter on screen and returns to it. The rule is one, Cancel returns to what is still there or closes the reader; the two types differ only because the manga reload has already thrown its chapter away, which is recorded in the reader subsystem doc's Decisions.
- **The ChapterLoader island also catches a cancelled preload** (`nextChapterPreloadJob` is cancelled when a step overtakes it), which resets that neighbour to `Wait` so it is preloaded again rather than shown as failed.

### WebView during a load

Open in WebView leaves the load running. A page saved there during a novel load reaches `chapterSaved`, whose handler only reloads an Idle or Failed chapter. It now checks first for a load in flight whose `requested` chapter or resolved target (the copy actually being opened, not `pendingChapterId`) is the saved chapter, since the first `Loading` carries `requested` and a page saved before the target resolved names that one, cancels that load's job, and loads again, so the stalled load cannot finish later and overwrite the new one's result. A site check passed in the browser does not reach a hidden solve already in flight (`CloudflareInterceptor` uses a clearance only from its own solve), so the honest outcome is that the waiting load fails and Retry succeeds.

### What Cancel cannot cut short

A cancelled plugin call frees its engine's lock at the next poll and marks the engine for a rebuild (`LnPluginHost.callMethod`). An abandoned site solve still holds the interceptor's lock for its 30 s latch plus any FlareSolverr fallback, and an orphaned hidden-page fetch holds `PluginPageRenderer`'s mutex for up to 60 s. So reopening at once can wait, bounded by those, before the next load starts; the reader shows the indicator meanwhile and stays cancellable.

## Key files

- `eu/kanade/tachiyomi/ui/reader/ReaderActivity.kt`, the `ReaderDialog.Loading` and `ReaderDialog.LoadFailed` branches, `ReaderProgressIndicator`.
- `reikai/presentation/reader/ReaderEngine.kt`, `init`'s `loadState` collector, `openChapter`, `openJob`, `failedPick`, `stepChapter`.
- `reikai/presentation/reader/ReaderDialog.kt`, `ReaderLoadState.kt`, `ReaderProvider.kt`, `MangaReaderProvider.kt`.
- `reikai/presentation/reader/NovelReaderViewModel.kt`, `load`, `followReadAloud`, the `chapterSaved` handler.
- `eu/kanade/tachiyomi/ui/reader/ReaderViewModel.kt`, `reportExplicitLoad`, `loadAdjacent`, `loadNewChapterFromDialog`, `unloadForReload`; `eu/kanade/tachiyomi/ui/reader/loader/ChapterLoader.kt`, `loadChapter`.
- `reikai/novel/host/LnPluginHost.kt`, `callMethod`; `core/common/.../network/interceptor/CloudflareInterceptor.kt`.

## Build order

1. **State and engine.** `Loading(chapterId)`, the first-open rule, `cancelLoad`, `openJob`, the close when nothing is left. Check: `ReaderEngineTest`'s Loading cases given a chapter on screen in the fake (under the first-open rule a chapterless Loading raises no dialog), plus a fake-provider test that a first open raises no dialog, that the WebView entry appears once the fake's page resolves after the lists become ready, that a cancelled pick never reports opened, and that a cancel with nothing left closes the reader; each seen red by mutation. The shared cancel rule (back to the chapter on screen, Idle, nothing committed) is a cancel probe added to `ReaderLoadFailureConformanceTest`, run over both providers, rather than a test per type.
2. **Novel provider.** Check, novel-only cases (the shared rule is in the conformance probe): a `NovelReaderViewModel` test (its harness has `holdPluginLoads`) that a cancel racing a newer `goTo` leaves the newer open running; that a cancelled read-aloud load stops read aloud; that a page saved during a stalled load cancels it and loads again with the stalled one never committing, and that a cancelled reload of the chapter on screen does not commit.
3. **Manga provider and ChapterLoader.** `loadState` emits Loading for the first open. Check, manga-only cases: a test over a real `ChapterLoader` (the harness mocks it) that a cancelled load and a cancelled preload leave the chapter at `Wait`, and that a cancelled preload of a chapter a step is now loading leaves that load's loader alone; that Cancel on a reload reopens from the cache or the download and closes the reader with neither.
4. **Host.** The extracted Loading composable, the indicator for both first opens, the split bar visibility. Check: a Compose UI test that the dialog shows Open in WebView and Cancel and that Back cancels, and that a first open shows the top bar with its WebView entry, no bookmark or reload, and no bottom bar after a tap; then on device, a novel behind a site check opened, its first open backed out of, a step cancelled, and the same chapter reopened, timing the wait.

## Open questions

None open.

## Decisions & tradeoffs

- **First opens follow the references; steps keep a modal dialog**, since a step has a chapter to fall back to and the dialog stops a second step piling up.
- **The top bar shows during a first open, unlike Mihon**, because Open in WebView is the one action that unblocks a site check.
- **Cancel never leaves an empty reader:** it returns to the chapter on screen, reopens a manga chapter a reload emptied from its cache or download, or closes the reader.
- **Cancel stops read aloud** when read aloud started the load, rather than leaving the speech a chapter ahead of the page.
- **Only the top bar shows during a first open**, since the bottom bar's buttons act on a chapter that is not there yet.
