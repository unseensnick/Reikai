# Reader loading escape

## Goal

While a chapter loads, the reader can always be left, and the chapter opened in WebView, for manga and novels alike. Today a novel's first open behind a site check sits on a Loading dialog with no buttons for up to three minutes (unseensnick/Reikai#86).

## Why

`ReaderDialog.Loading` is an `AlertDialog` with an empty `onDismissRequest` and no buttons (`ReaderActivity.kt`, the `ReaderDialog.Loading` branch), so Back and outside taps do nothing. A novel raises it for its first open (`NovelReaderViewModel.load` sets `ReaderLoadState.Loading`, collected in `ReaderEngine`'s `init`), and a plugin call through the shared `CloudflareInterceptor` can take `CALL_TIMEOUT_MS` (180 s, `LnPluginHost`) before it fails. Manga raises the same dialog for a step, a pick or a reload (`MangaReaderProvider.loadState`, from `ReaderViewModel.reportExplicitLoad`).

**The references all keep the first open non-modal.** Mihon's first open draws a `LoadingScreen` and returns before the app bars, but Back works; its step dialog is the same buttonless `AlertDialog` as ours (`refs/mihon` `ReaderActivity`, `isLoadingViewer` and `isLoadingAdjacentChapter`). Tsundoku keeps Mihon's. LNReader draws its chapter loading screen with the app bar over it (`ReaderScreen.tsx`, `ChapterLoadingScreen`). Reikai's manga first open already follows Mihon (an inline `ReaderProgressIndicator`); only the novel first open is modal.

## Approach

### First open: Mihon's shape, with the top bar

Neither type raises a dialog for its first open. While no chapter is on screen (`currentChapterId` is -1) and the load state is Loading, the reader shows `ReaderProgressIndicator` for both types; today it is set and cleared only on manga's path (`updateViewer`, `setChapters`). Back closes the reader. The top bar is drawn over it (LNReader's shape, not Mihon's), and only the top bar: `ReaderAppBars` takes its two bars' visibility separately (an RK change), the top one `menuVisible || firstOpen` at render time, so nothing calls `setMenuVisibility`, the system bars stay as they are, `setMenuOpen` is not told, and the forcing ends by itself when the chapter lands; the page-readout check uses the same value. Its ⋮ offers Open in WebView from the `Loading` state's page and chapter id until the first chapter lands, since `engine.webUrl` and `engine.currentChapterId` are null and -1 until then.

**Manga's first open reports Loading too.** `MangaReaderProvider.loadState` maps only a step today, so it emits `Loading(openingChapterId)` while `viewerChapters` is null with no `initError`. The page comes from `getChapterUrl`, which answers only once the chapter lists are ready (`chapterListsReady`), so the WebView entry appears then. `ReaderEngine` raises `ReaderDialog.Loading` only when a chapter is on screen.

### Steps, picks and reloads: the dialog gets exits

The dialog stays modal, as Mihon's does, but gains Open in WebView (when the chapter has a page) and Cancel, and Back and an outside tap mean Cancel. The Loading branch moves out of `ReaderActivity`'s `when` into its own composable (RK-fenced call site) so a UI test can reach it.

### Loading names its chapter

`ReaderLoadState.Loading` becomes a data class with the chapter id; every `== ReaderLoadState.Loading` becomes an `is` check (`ReaderEngine`, `NovelReaderViewModel` at its four sites, `MangaReaderProvider`, and the cases in `ReaderEngineTest`). The novel model emits Loading again once its target is resolved, since the restore redirect and `copiesToOpen` can change it after the first write. Manga's `State` carries the loading chapter's id beside `isLoadingAdjacentChapter`. The engine resolves the page with `provider.chapterWebUrl`, as it does for a failure.

### Cancel puts the reader back where it was

A new `ReaderProvider.cancelLoad()`, and the engine's own part:

- **Engine:** cancels `openJob` and clears `failedPick`, so a cancelled pick cannot fire `onChapterOpened` later.
- **Novel:** keeps the latest `load` job (goTo, reload, settings, read-aloud and retry all launch one) and cancels it, and the load calls `ensureActive()` inside the lane before `commitOpen`, since a cancelled reload asks for the chapter already pending and would otherwise pass the `requested == pendingChapterId` check; then, in the lane, `pendingChapterId = currentChapterId`, `skipMark` and `sourceReloadId` cleared, `startReadSession(resume = true)` as the failure path does, and Idle. The catch's rethrow stays, since leaving the reader cancels the same scope.
- **Manga:** `reportExplicitLoad` records its own `coroutineContext.job`; each caller's launch is dedicated (the engine's `stepChapter`, `loadNewChapterFromDialog`, the reload), so cancelling it touches nothing that must survive. `ChapterLoader.loadChapter` sets `State.Error` on any throwable, a cancellation included, on the `ReaderChapter` the transition page draws; an RK island resets a cancelled chapter to `Wait` and recycles its page loader.
- **A manga reload has nothing left to return to**: `unloadForReload` empties the chapter and, for a reload from source, its cached page list and images, and a plain reload that hung had no cache to begin with. So Cancel on a manga reload opens the downloaded copy when the chapter has one and closes the reader otherwise. A novel reload keeps its chapter on screen and returns to it. The rule is one, Cancel returns to what is still there or closes the reader; the two types differ only because the manga reload has already thrown its chapter away, which is recorded in the reader subsystem doc's Decisions.
- **The ChapterLoader island also catches a cancelled preload** (`nextChapterPreloadJob` is cancelled when a step overtakes it), which resets that neighbour to `Wait` so it is preloaded again rather than shown as failed.

### WebView during a load

Open in WebView leaves the load running. A page saved there during a novel load reaches `chapterSaved`, whose handler only reloads an Idle or Failed chapter. It now checks first for a load in flight whose resolved target (the copy actually being opened, not `pendingChapterId`) is the saved chapter, cancels that load's job, and loads again, so the stalled load cannot finish later and overwrite the new one's result. A site check passed in the browser does not reach a hidden solve already in flight (`CloudflareInterceptor` uses a clearance only from its own solve), so the honest outcome is that the waiting load fails and Retry succeeds.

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

1. **State and engine.** `Loading(chapterId)`, the first-open rule, `cancelLoad`, `openJob`. Check: `ReaderEngineTest`'s Loading cases given a chapter on screen in the fake (under the first-open rule a chapterless Loading raises no dialog), plus a fake-provider test that a first open raises no dialog and shows the top bar's WebView entry, and that a cancelled pick never reports opened; each seen red by mutation.
2. **Novel provider.** Check: a `NovelReaderViewModel` test (its harness has `holdPluginLoads`) that a cancelled load never commits, leaves `pendingChapterId` on the chapter on screen, restarts the read session and returns to Idle; that a page saved during a stalled load cancels it and loads again with the stalled one never committing, and that a cancelled reload of the chapter on screen does not commit.
3. **Manga provider and ChapterLoader.** `loadState` emits Loading for the first open. Check: a test over a real `ChapterLoader` (the harness mocks it) that a cancelled load and a cancelled preload leave the chapter at `Wait`; that a cancelled step keeps the current chapter and clears the flag; that Cancel on a reload of an undownloaded chapter closes the reader.
4. **Host.** The extracted Loading composable, the indicator for both first opens, the split bar visibility. Check: a Compose UI test that the dialog shows Open in WebView and Cancel and that Back cancels, and that a first open shows the top bar with its WebView entry and no bottom bar; then on device, a novel behind a site check opened, its first open backed out of, a step cancelled, and the same chapter reopened, timing the wait.

## Open questions

None open.

## Decisions & tradeoffs

- **First opens follow the references; steps keep a modal dialog**, since a step has a chapter to fall back to and the dialog stops a second step piling up.
- **The top bar shows during a first open, unlike Mihon**, because Open in WebView is the one action that unblocks a site check.
- **Cancel never leaves an empty reader:** it returns to the chapter on screen, opens the downloaded copy of a manga chapter a reload emptied, or closes the reader.
- **Only the top bar shows during a first open**, since the bottom bar's buttons act on a chapter that is not there yet.
