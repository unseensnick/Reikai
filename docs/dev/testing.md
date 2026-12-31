# Testing

How to run Reikai's tests, what CI runs, the harness pieces tests are built from, and how to drive a
debug build on a device. The rules for writing a test (behaviour over implementation, one conformance
test over both content types, mutation checking) are in
[.claude/rules/testing.md](../../.claude/rules/testing.md) and
[.claude/rules/content-layer.md](../../.claude/rules/content-layer.md); this page is the how.

## Unit tests

Six modules carry JVM tests: `:app`, `:core:common`, `:data`, `:domain`, `:presentation-core` and `:source-api` (each under
`src/test`). Every one is an Android module, so the tasks are AGP's: `test` runs every variant,
`testDebugUnitTest` runs only debug. The build logic puts every `Test` task on the JUnit Platform
(`configureTest` in `gradle/build-logic/src/main/kotlin/mihon/gradle/extensions/Project.kt`). The
test stack is JUnit 6 (Jupiter), Kotest assertions only (no Kotest specs) and MockK, from the `test`
bundle in `gradle/libs.versions.toml`.

```powershell
.\gradlew.bat :domain:testDebugUnitTest
.\gradlew.bat :app:testDebugUnitTest --tests "reikai.domain.download.PausedNoticeConformanceTest"
.\gradlew.bat test                      # everything
.\gradlew.bat test -PtestShard=1/3      # one of three parts, as each CI machine runs it
```

Run the one class you changed rather than the suite.

**On the maintainer's Windows machine, run Gradle through PowerShell, not Bash** (Bash fails with
"Unable to establish loopback connection"), and set the JDK on every call, since the machine-wide
`JAVA_HOME` is a JDK 17 the Metro compiler plugin rejects:

```powershell
$env:JAVA_HOME = "$HOME\.jdks\temurin-21.0.11"; .\gradlew.bat :app:testDebugUnitTest --console=plain
```

CI's JDK comes from `.github/.java-version` (21). Running the test suites and the release assemblies
in one invocation can run out of memory with an error that looks like a Kotlin `CompilationException`;
run them as separate calls. Never run CLI Gradle while Android Studio is building.

## What CI runs

| Workflow | Trigger | Checks |
|---|---|---|
| `build_check.yml` | pull request touching sources, `.kts`, `.pro` or `gradle/` | parallel jobs: `spotlessCheck`, `scripts/di-interop-check.ps1` and `verifySqlDelightMigration`; `test` with the screenshot comparison, split over three machines (a JUnit report published for each), then the app compiled without ML Kit, as a FOSS build is; `:app:lintDebug` against `app/lint-baseline.xml`; `assembleRelease` |
| `nightly.yml` | push to `main`, `feat/**`, `release/**`, `fix/**` on the same paths | the guard, then parallel jobs (`test` split over three machines, the first also running `di-interop-check.ps1`, `verifySqlDelightMigration` and the app compiled without ML Kit; `assembleNightly`), then `scripts/ci/release-notes-test.sh` and the publish once both pass |
| `release.yml` | a `v*` tag | parallel jobs (`test` split over three machines, `assembleRelease`, `assembleFoss`), then `release-notes-test.sh` and a draft release once all pass |
| `commit-standards.yml` | every pull request | `.githooks/commit-msg` over each commit, `scripts/commit-msg-test.sh`, `.claude/hooks/tests/run-all.sh` |
| `docs-lint.yml` | pull request, push to `main`, on docs, scripts and Kotlin/SQL | `scripts/lint-docs-test.sh`, every blocking `scripts/lint-docs.sh` mode (the `history-words` warning runs only in the hook), `scripts/dup-check-test.ps1`, `scripts/dup-check.ps1`, `scripts/comment-cap-test.ps1` and `scripts/comment-cap.ps1` against a blobless Mihon clone |
| `dependency-availability.yml` | weekly, and a pull request touching the version catalogs | `scripts/check-external-artifacts.sh` |
| `smoke-test.yml` | dispatched by hand, against any branch | `:app:assembleNightly` without a keystore (minified, debug-signed), then `scripts/ci/smoke-test.sh` on an API 35 emulator: install, onboarding through the system folder picker, every bottom tab and Settings, failing on a crash or a dead process; screenshots and logs uploaded as `smoke-test-<sha>` |

Builds and tests run on separate runners because they compile different variants and share almost no
work, and unit tests run in one process per core, up to four. No workflow runs instrumented tests; those run on a device by hand (below). The smoke test drives the installed app over `adb` instead, the only CI job that launches a minified build. The local `pre-commit`
hook runs the staged-content half of the same checks; its list is in
[commit-checks.md](commit-checks.md).

### Android Lint

`./gradlew :app:lintDebug` checks the app and, through `checkDependencies`, its library modules, about four minutes warm. Only an error `app/lint-baseline.xml` does not already list fails it; warnings never do, and release builds skip lint. Fixing a baselined issue leaves a stale entry that does no harm; `./gradlew :app:updateLintBaseline` rewrites the file, and is never the fix for a new error. The report lands in `app/build/reports/lint-results-debug.html`, and CI uploads it as `lint-report` when the job fails.

## Harness pieces

There is no shared test-fixtures module, so these live beside the tests that use them.

- **`MainDispatcherExtension`** (`app/src/test/java/reikai/presentation/`): a JUnit 5 extension that
  gives each test its own Main dispatcher (`UnconfinedTestDispatcher` by default). Register it with
  `@RegisterExtension val main = MainDispatcherExtension()` and pass each ViewModel to `track(model)`:
  Main is reset only after every tracked model's `viewModelScope` has been cancelled and joined, so a
  coroutine parked off Main by `flowOn` cannot resume into the next test.
- **Nothing a test starts may outlive it on a real thread.** A ViewModel built with no Main set runs its
  `viewModelScope` on the real Default pool (androidx falls back there quietly), and an unclosed Ktor
  `HttpClient` keeps a coroutine on the IO pool. Such work wakes later in another test and reads that test's
  dispatchers or clock, so the failure lands in whichever test runs then, never alone. Set Main
  (`virtualDispatchers` or `MainDispatcherExtension`), clear the models, and close what the test opened. To find a
  leak, list live coroutines with kotlinx-coroutines-debug's `DebugProbes` where `mockIoDispatcher` swaps, over a
  full run.
- **`mockIoDispatcher` and `virtualDispatchers`** (`app/src/test/java/reikai/util/MockIoDispatcher.kt`): swap
  `Dispatchers.IO` and `Default` until `resetIoDispatcher` or `resetVirtualDispatchers`. One Byte Buddy hook per
  class loader has the getters read one volatile pair, so both change in a single write. Never mock `Dispatchers`
  through mockk (`MockIoDispatcherTest` fails on it): a getter read between `mockkStatic` and its stubs throws in
  kotlin-reflect, and a `coEvery` leaves `Default` a bare mock.
- **`testAppScope()`** (`app/src/test/java/reikai/util/`): the scope to pass where a test builds an
  app singleton that takes `@AppCoroutineScope`. It is the graph's scope without the release builds'
  exception handler, so an uncaught failure still reaches the test runner.
- **In-memory SQLite:** `JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)`, then
  `Database.Schema.create(driver).await()`, then `DatabaseBindings.providesDatabase(driver)`, which is
  production's database with its column adapters. Close the driver in `@AfterEach`.
  `data/src/test/java/reikai/data/track/TrackUpsertConformanceTest.kt` is a short example.
- **`SerialSqliteDriver`** (`app/src/test/java/reikai/presentation/reader/`): use it in place of the
  plain in-memory driver when a model queries from real threads. The JDBC driver shares one connection
  and one transaction across threads, which gives `SQLITE_BUSY`; this one locks the connection per
  statement and per transaction, as the device does.
- **`EmittingPreferenceStore`** (`app/src/test/java/reikai/presentation/recents/`): a preference store
  whose `changes()` flows actually emit. `InMemoryPreferenceStore` (in `:core:common` main, also used
  by previews) never emits, so code that combines preference flows produces nothing against it.
- **`TestNavigation.kt`** (`app/src/test/java/reikai/presentation/`): `testNavigator(...)` builds a
  navigator over given routes for a rule that only reads or edits the stack; `TestNavHost`, inside
  `ComposeTestHost`, draws real routes with their own ViewModel stores and the result bus, so a test can
  push, pop and restore; `roundTrip(route)` puts a route through the save path process death takes
  (`NavKeySerializer` and a `Parcel`). `TestRootRoute` and `OtherTestRoute` are filler pages.
- **Restore and reader harnesses:** `MangaRestoreHarness.kt` (a `MangaRestorer` over production's
  repositories), `MangaReaderViewModelHarness.kt`, `NovelReaderViewModelHarness.kt`,
  `DownloadWorkerFixture.kt` and `LnPluginHarness.kt`, all under `app/src/test`.
- **Schema migrations with data:** `data/src/test/java/reikai/data/migration/SchemaChainMigrationTest.kt`
  copies the `43.db` snapshot, seeds rows and runs the real `.sqm` chain. Never hand-build an old schema
  ([.claude/rules/database.md](../../.claude/rules/database.md)).

### The conformance-test pattern

A rule both content types must obey is pinned by one test parameterized over a manga and a novel
adapter. The shape, from `app/src/test/java/reikai/domain/download/PausedNoticeConformanceTest.kt`:

```kotlin
@ParameterizedTest(name = "{0}")
@MethodSource("halves")
fun `a pause leaves a paused notice once its worker ends`(half: PausedNoticeHalf) = conformance(half) { ... }

companion object {
    @JvmStatic
    fun halves() = listOf(MangaPausedNoticeHalf(), NovelPausedNoticeHalf())
}
```

Each half implements a small interface that drives its own engine, and overrides `toString()` to
return `"manga"` or `"novel"` so the report names the type. Where a half needs only data (seed SQL, a
row shape), an `enum` with `@EnumSource` does the same job, as `TrackUpsertConformanceTest` does. A type
that cannot do the thing declares it unsupported in its half rather than being left out.

### Mutation checking

A new test is done only when the production clause it names has been deleted, the test seen red, and
the clause restored. There is no tool for this; do it by hand and say so in the commit. The
`/deep-audit` skill can run a few mutation checks in a throwaway worktree.

### Replaying page readings

`PageReplayTest` reads each public test page with the current manga page reader, from answers a real model gave once, then erases and letters it. It runs with `RK_ERASE_PARITY` set, as the parity tests do: unzip the pages with `scripts/ci/fetch-test-pages.sh` and point the variable at their folder; CI does both. Without it the test is skipped, and a folder missing a page fails.

It holds each page to what a reader would notice, against `texts.json`, the text on each page with its box, placed by eye. For each balloon and caption (`read`):

- it has English in it, and no longer shows its original
- it is one block to the reader (raw pages, whose blocks the page question numbers)

And for the page:

- no two pieces of English overlap, and none runs off its page
- nothing is lettered where the page has no text

`KNOWN_FAULTS` lists what is wrong today, by page and with the reason. A fix takes its line out; a new line needs a reason. Titles and sound effects (`other`) may go without English, a balloon holding only "!" is not listed, and what the English says is not checked.

**Recorded, in `app/src/test/resources/page-replay/`:** the text detector's mask, the bubble detector's boxes and every answer, each kept by the part of the page asked about and a hash of the question. **Stood in for:** LaMa's fill is a plain average, and a cramped line is never asked shorter. Check readings is off, as by default. `PagePipeline` itself is not run, as it needs ONNX Runtime's Android library.

**When it says a question is not recorded,** the prompt, the blocks or a crop changed, and the pages need the model again. In LM Studio load `lmstudio-community/qwen3-vl-32b-instruct` with a 16384 context and start its server. Put the app's two detector models (file names and hashes in `PageModel.kt`) in one folder, have `uv` on the path, and run:

```powershell
$env:RK_ERASE_PARITY = "<the pages>"
$env:RK_PAGE_DETECTORS = "<the models>"
$env:RK_RECORD_READINGS = "http://127.0.0.1:1234/v1"
.\gradlew.bat :app:testDebugUnitTest --rerun --tests "reikai.translate.page.replay.PageReplayRecorder"
```

It takes about five minutes and rewrites every page's file. Unset `RK_RECORD_READINGS`, run `PageReplayTest` and look at what changed: the model may word an answer differently, so a new fault can be the answer's and not the code's.

## Compose UI tests

Screens and components are tested on the JVM, in the module's ordinary unit suite, so CI's `./gradlew test` runs them with no device. Robolectric stands in for Android and Compose's `createComposeRule` hosts the composable; both only run under JUnit 4, which the vintage engine runs beside the JUnit 6 suite.

- **Opt a module in** with `composeUiTests()` in its `build.gradle.kts` (build-logic `ComposeUiTests.kt`): it adds Robolectric, Compose ui-test and the vintage engine, turns on Android resources for unit tests, and passes the JDK flags Robolectric's Android 16 sandbox needs. `presentation-core` and `app` are opted in.
- **Write the class in JUnit 4**: `@RunWith(RobolectricTestRunner::class)`, `@get:Rule val compose = createComposeRule()`, `org.junit.Test`. Kotest assertions still work in `app`; `presentation-core` has no kotest, so assert there with JUnit. For one test over both content types use `ParameterizedRobolectricTestRunner`, since JUnit 6's `@ParameterizedTest` is not available there (`ReaderSettingsSheetTest` is the model).
- **Host app screens with `ComposeTestHost`** (`app/src/test/java/reikai/presentation/`): the preview theme, the app's text locals, and a view-model factory over the models the test built. `app/src/test/resources/robolectric.properties` runs a plain `Application`, since the app's own builds the whole graph, and turns Robolectric's Conscrypt off, since the app's `conscrypt-android` breaks it.
- **Assert on the unmerged tree for a child's size.** A `Tab` (and any clickable that merges its children) answers `onNodeWithText` with its own node, so `TabTextTest` reads the label with `useUnmergedTree = true`; on the merged node the zero-width label it guards against passed.
- **Measure text under native graphics.** Robolectric's default legacy graphics measures text far narrower than it draws, so a test that reads a text's width or position takes `@GraphicsMode(GraphicsMode.Mode.NATIVE)`, as `TabTextTest`'s narrow-tab case does; under legacy graphics it passed with the clause it guards deleted.
- **A screen that needs the app graph is split, not faked.** The route's screen function keeps the graph lookup and the model, and an internal composable takes the state and the model; the test hosts that over a fake adapter (`EntryMigrationListTest`). A private composable a test needs becomes `internal`.
- **Build stateful parameters per test.** `ParameterizedRobolectricTestRunner` hands every test the same parameter objects, so pass a factory, as `EntryAddDialogsTest` does, when a parameter holds state.
- **Scroll before tapping in a sheet.** Robolectric's default screen is 320x470 dp, so a dialog's buttons can sit below the fold, where a click lands nowhere: `performScrollTo()` first.
- **Freeze the clock for timing.** With `compose.mainClock.autoAdvance = false`, `advanceTimeBy` steps the frames and the composition's delays together (`LibraryUpdatePullRefreshTest`).
- **Cancel a model built outside a ViewModelStore** in `@After` (`model.viewModelScope.cancel()`), or its work outlives the test.
- **Not here:** read-aloud needs a real TTS engine, and anything drawn by the reader's View-based viewers needs a device; those stay instrumented or manual.
- **No accessibility checks under Robolectric.** Compose's `enableAccessibilityChecks()` (`ui-test-junit4-accessibility`) was tried here and passed an unlabelled 20 dp clickable box even under native graphics, so it checks nothing on the JVM. It needs a device.

### What has a UI test

A screen not listed here can stop rendering, or lose a button's wiring, with the build and the suite green. Add a row when a test lands.

| Surface | Test | Pins |
|---|---|---|
| Library category tabs | `TabTextTest` (`presentation-core`) | a label keeps its width and count in a scrollable row, and a long label gives way to its count in a narrow tab |
| Library pull-to-refresh | `LibraryUpdatePullRefreshTest` | a pull starts an update and holds the spinner until it runs |
| Library Manual order | `ManualOrderTest` | a drag reorders, a still long press selects, a tap opens |
| Library tag filter | `TagFilterPickerTest` | a tag cycles through shown and hidden, saved filters apply and delete, a strip chip clears its tag |
| Toolbar menus | `AppBarActionsTest` | a menu opens from the button that shows it |
| Details selection | `DetailsShownSelectionTest` | select all acts on the rows the details filters leave on screen |
| Tracker date page | `TrackDatePageTest` | a tracker that keeps the time offers a clock, and a time not allowed cannot be confirmed |
| Details scroll actions | `ChapterJumpsTest` | scroll to top, bottom and next unread land on their row, from the top bar and from the menu |
| Local series dialogs | `AddVolumesDialogTest`, `MissingVolumeDialogTest`, `RelinkSeriesDialogTest`, `UnfinishedOrganizeViewsTest` | add volumes takes every ticked series, a missing volume or renamed folder is linked only once picked, an unfinished organize is forgotten only on Forget |
| Organize files | `OrganizeTickTest`, `OrganizeUndoHandOverTest` | Also organize files starts unticked and is hidden where storage cannot move files; the opened screen offers the move's Undo |
| Reader settings sheet | `ReaderSettingsSheetTest` | every tab's rows, for manga and novels |
| Reader sheet, manga rows | `MangaReaderSheetRowsTest` | each viewer offers only rows that change something |
| Reader sheet, tap zones | `TapZonesRowsTest` | which rows each tap layout shows, for both readers |
| Reader error page, failed-chapter Retry | `ReaderErrorPagesTest` | Retry runs and follows the chapter's state |
| Reader chrome pages | `ReaderChromePagesTest` | capture sizes, Open in WebView's source, a transition keeps its height, the download badge on the first frame |
| Reader page indicator | `ReaderPageIndicatorTest` | the largest size draws taller, a backed line spans the screen |
| Reader bar toggles | `ReaderActionRowToggleTest` | an on button says so, and its fill stands out in lightness only when asked |
| Reader sheet, novel chapter text | `NovelChapterTextRowsTest` | the Chapter text rows follow the novel's renderer and its paged-only rows its reading mode |
| Space between pages | `SpreadGapRowsTest` | the row shows only while the reader can show two pages, in both Settings screens and the novel sheet |
| Reader chapter sheet | `ReaderChapterListDialogTest` | long-press selection and the bulk bar, which never deletes the chapter being read |
| Reader mouse wheel | `MouseWheelConformanceTest` | a notch turns the same way in both readers |
| Novel renderer host | `ViewportHostTest` | the page filter sits on the view, not on a page turn's copy |
| Novel chapter seam | `NovelSeamCardTest` | the missing-chapters warning uses the reader's text colour |
| Settings > Novel reader | `SettingsNovelReaderScreenTest` | Dual page view shows for paged reading only |
| Edit info dialog | `EntryEditInfoDialogTest` | save, reset tags, case-insensitive tag dedupe, collate, tag drag, for manga and novels |
| Show setting and type chips | `ShownContentUiTest` | the choices, and the chips, badges and Recents categories a hidden type takes away |
| Migration list | `EntryMigrationListTest`, `MigrationListDialogsTest` | back and up ask before stopping; each dialog renders |
| Migration commit bar | `MigrationCommitBarTest` | the Migrate button clears the navigation bar |
| Export as EPUB dialog | `NovelExportDialogTest` | a choice keeps its words on one line on a narrow phone, larger fonts included |
| Browse long-press dialogs | `EntryAddDialogsTest` | remove, categories, add anyway and group add reach the flow, for manga and novels |
| Browse sources filter | `SourcesFilterContentTest` | hiding novels on the Novels chip shows the manga half |
| Extension uninstall prompt | `UninstallPromptDialogTest` | a private extension's and an LN plugin's prompt name what they uninstall, and only Uninstall uninstalls |
| Local catalogue | `CatalogueLocalSourceTest` | an empty listing offers Import and the guide, no retry; a refresh runs on resume |
| Saved search chips | `SavedSearchChipTest` | a tap applies, a long press offers deletion |
| Source rows | `SourceRowTextTest` | the badges take no width from the name; the Latest icon is labelled and opens Latest |
| Recents selection bar | `RecentsToolbarTest` | select all, inverse and cancel reach their handlers |
| Local import | `ImportListTest`, `ImportGroupCardTest` | rows that look alike are all listed; type chips keep one line at the largest font |
| Add repo dialog | `AddRepoDialogTest` | a plain http address is warned about, an https one is not |
| Restore repo card | `RestoreInstallItemsTest` | a store's signing key shows, or none for a keyless store |
| Statistics | `StatsStripTest`, `StatsArrangeListTest`, `StatsDonutWidthTest`, `StatsReadingCardTest`, `StatsScoresCardTest`, `StatsPeriodChipsTest` | the strip in its shelf, hiding and dragging while arranging, the pie by shelf width, the reading card's lines, a score row's series, period chips at the largest font |

Not covered yet, among the larger surfaces: the details header and chapter rows beyond selection and the scroll actions, the library grid and lists, the recents rows, the downloads queue, the browse grids, settings beyond the Novel reader screen, and tracking. The reader's page rendering is View-based and stays on a device.

### Screenshot tests

`ScreenshotTest` (`app/src/test/java/reikai/presentation/`) captures each covered screen with Roborazzi into `app/src/test/screenshots/`, and CI's `build_check.yml` compares them with `-Proborazzi.test.verify=true`, uploading the actual and diff images as `screenshot-diffs-<shard>`, one per test machine, when one changes. A plain `./gradlew test` renders them without comparing. Robolectric's native graphics bring their own fonts and renderer, so Windows and Linux produce the same pixels and the images can be recorded anywhere.

- **Variants:** a method-level `@Config(qualifiers = "+night")` renders the dark theme, and `TABLET` a 1280x800 landscape screen, where the reader sheet becomes a dialog. Give layout-sensitive screens both.
- **Add one** as a test in `ScreenshotTest` ending in its private `capture()`, which waits for Compose to settle (the Roborazzi call alone does not, and caught a sheet mid-animation) and then draws every window, dialogs and sheets included.
- **Record after an intended change:** `./gradlew :app:recordRoborazziDebug --tests "*ScreenshotTest"`, look at the new images, and commit them with the change.
- **Check locally:** `./gradlew :app:testDebugUnitTest --tests "*ScreenshotTest" -Proborazzi.test.verify=true`; diffs land in `app/build/outputs/roborazzi/`.

## Instrumented tests

`app/src/androidTest` holds the reader and WebView tests that need real views, layout passes or a real
WebView, plus the headless LN-plugin host test; `data/src/androidTest` holds `ForeignKeyEnforcementTest`,
which opens the driver with production's `sqlDriverConfiguration`. Both use `AndroidJUnitRunner`. These
may use `runBlocking`, bounded by real timeouts. A reader test calls a viewport or renderer on the main
thread through `onMain` (`ReaderTestFixtures.kt`), which bounds the wait, rather than a bare
`runBlocking(Dispatchers.Main)`.

Prefer installing and instrumenting over `connectedAndroidTest`, which uninstalls the app (and its
library) afterwards and cannot fetch its UTP artifacts offline:

```powershell
.\gradlew.bat :app:installDebug :app:installDebugAndroidTest --offline --console=plain
& $adb shell am instrument -w -e class reikai.presentation.reader.WebtoonResizeAfterZoomTest app.reikai.dev.test/androidx.test.runner.AndroidJUnitRunner
```

With an emulator and a phone both attached, set `ANDROID_SERIAL` so the install and the run hit the
same device.

`reikai.presentation.reader.WebGpuStripMemoryTest` is the bound on the strip's capture buffers, on the
library's real renderer. Rerun it on every `webgpuviewer` bump: nothing else runs that library's code,
and the JVM tests only pin the size Reikai asks it for.

### The headless LN-plugin test

`reikai.novel.host.HeadlessJsIntegrationTest#lnPluginsRunInProductionHeadlessHost` loads LNReader
plugins in the production QuickJS host (no WebView, no Activity) and runs search, `parseNovel` and
`parseChapter` on each. It is network-dependent and on demand only: it skips unless the run passes
`-e network true`, so a run of the class for its sandbox tests never depends on a site.

- It fetches the **published** registry (`REGISTRY_URL`, the `v3.0.0` plugins branch), so it tests
  plugins as published, not local edits.
- It always samples the `anchorIds` (`novelhall`, `scribblehub`, `novelbin`, `wuxiaworld`, `WTRLAB`),
  then up to `SAMPLE_SIZE` (30) more English plugins; it searches up to `SEARCH_CAP` (12) and full-chains
  up to `FULL_CHAIN_CAP` (6).
- It asserts every fetched plugin loads and at least one completes the chain. A site's 404 or a
  Cloudflare block during search is tolerated.

```powershell
& $adb logcat -c
& $adb shell am instrument -w -e network true -e class reikai.novel.host.HeadlessJsIntegrationTest#lnPluginsRunInProductionHeadlessHost app.reikai.dev.test/androidx.test.runner.AndroidJUnitRunner
& $adb logcat -d -s HeadlessJsTest:I
```

The per-plugin report is in logcat tag `HeadlessJsTest`; `am instrument` prints only pass or fail. Read
it by layer:

- `LOAD FAIL <id>`: the JS did not load at all, so the host lacks a browser global the plugin uses (an
  engine or polyfill gap). The most serious case.
- `search ERROR`, `parseNovel ERROR`, `parseChapter ERROR`: it loads but throws, a logic or selector
  bug in the plugin, or the site changed.
- `search -> 0 results`, `chapters=0`, `0 chars`: it runs but parses nothing, a selector mismatch or a
  block. Check logcat's OkHttp lines: a `<-- 403` is a block, a `<-- 200` with empty output is the parser.

To force a specific plugin into the sample, add its registry id to `anchorIds` in the test, rebuild the
androidTest APK and rerun (a test-only edit, not to commit). The sibling `lnPluginRegistrySweep` probes a
whole registry: pass `-e registryUrl <url>` (and optionally `-e anchorIds a,b`); without a URL it skips.
For a local or forked plugin, host the repo, add it in the app (Browse, Extensions, Novels, overflow,
Repos), install the plugin and drive it through the UI while watching logcat.

## Driving a debug build on a device

Run adb from the PowerShell tool, except a binary pull (below). The debug package is `app.reikai.dev`;
its instrumented test package is `app.reikai.dev.test`.

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$env:JAVA_HOME = "$HOME\.jdks\temurin-21.0.11"; .\gradlew.bat :app:installDebug --offline --console=plain
& $adb devices
& $adb shell input keyevent KEYCODE_WAKEUP | Out-Null
& $adb shell monkey -p app.reikai.dev -c android.intent.category.LAUNCHER 1 2>&1 | Out-Null
```

A folded foldable freezes its inner display, so wake it first or a capture returns a stale frame and
input may not land. `monkey ... LAUNCHER 1` reopens the app on its last screen.

### Reading the screen and tapping

Use `uiautomator dump` as the read channel: it reports each node's `text`, `content-desc` and `bounds`
in real device pixels, and it is always live. Tap the centre of a node found by its label:

```powershell
& $adb shell uiautomator dump /sdcard/ui.xml 2>&1 | Out-Null
$ui = (& $adb shell cat /sdcard/ui.xml) -join "`n"
$target = "Search"   # visible text or content-desc
$m = [regex]::new('(?:text|content-desc)="([^"]*' + [regex]::Escape($target) + '[^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"').Match($ui)
if ($m.Success) {
    & $adb shell input tap (([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2) (([int]$m.Groups[3].Value + [int]$m.Groups[5].Value) / 2)
} else { "NOT FOUND: $target" }
```

- **Dump before every tap and confirm after it.** Sheets, dialogs and tab rows change height, so a
  coordinate from the last screen is stale, and a blind chain turns one bad tap into a wrong end state.
- Aim at row centres; a whole list row is clickable.
- "could not get idle state" means the UI is still animating; wait and retry.
- Compose may merge or omit semantics, and the content-type chip shows as `text` in some states and
  `content-desc` in others; match both, or read the XML.
- Other input: `input swipe x1 y1 x2 y2 ms` (a long-press is the same point held about 600 ms),
  `input text "query"` into a focused field, `input keyevent KEYCODE_BACK`. Back with no sheet open can
  leave the app, so close a sheet by tapping its scrim.
- **Pull-to-refresh does not fire from `input swipe`** on Compose `pullRefresh`; use the screen's
  Refresh action instead.

A screenshot is the fallback for an element with no label. `screencap` on a multi-display foldable
prefixes a warning line, and PowerShell's `>` corrupts binary, so capture through `Start-Process
-RedirectStandardOutput` and strip everything before the PNG magic bytes (`89 50 4E 47`). The image you
read back is downscaled, so map a tap as a fraction of it times the real `wm size`. A sandboxed session
can block the local write and process spawn this needs (`EPERM ... uv_spawn`); the dump-driven loop
needs neither.

### Checking app state

App state is a stronger signal than the screen, since it proves the write path ran:

```powershell
pwsh scripts/dump-prefs.ps1 -Match 'pref_filter_library_categories'   # main preferences, secrets masked
pwsh scripts/dump-prefs.ps1 -File active_novel_downloads.xml           # the novel download queue store
```

Read preferences only through `scripts/dump-prefs.ps1`, never `cat`: the main file holds tracker and source
secrets, and the script prints only their length. A queue store drains as the job runs, so
it shows what is pending, not a cumulative count.

The database is `databases/tachiyomi.db`. Pull it from the Bash tool, which keeps the bytes intact, with
its `-wal` and `-shm` beside it (or `VACUUM INTO` one file on the device first), then open it with a
local `sqlite3`:

```bash
adb exec-out run-as app.reikai.dev cat databases/tachiyomi.db > local.db
```

Novels live in `novels` and `novel_chapters`.

A dev build that dies of running out of memory first writes its heap to `oom.hprof` in its external files
folder (`dumpHeapOnFatalOom`, dev builds only). Each death overwrites it. Pull it, convert it with the SDK's
`hprof-conv`, and open it in Android Studio's profiler:

```bash
adb pull /sdcard/Android/data/app.reikai.dev/files/oom.hprof
```

### Logcat for LN plugins

Plugins run in the headless QuickJS host (`LnPluginHost`, `LnHostBridge`) and fetch through OkHttp.
Clear, act, dump:

```powershell
& $adb logcat -c
# open the source, a novel, a chapter
& $adb logcat -d 2>&1 | Select-String -Pattern "LnHost|LnPlugin|OkHttp|FATAL|Exception"
```

- `LnHostBridge: loaded plugin <id> v<ver>` shows which version is running. The installed script is
  stored under its URL's hash (`<sha256(url)>.js`, `LnPluginLoader`), not its content, and changes only
  on install or update (`LnPluginLoader: downloading plugin from <url>`), so an update that seems not
  to run never stored a new script; reinstall the plugin or refetch the repo.
- `OkHttp: --> GET <url>` and `<-- <code> <url>` are the plugin's requests. A 403 is a block (Cloudflare,
  a refused User-Agent); a 200 with nothing parsed is a selector problem; a missing GET is a path bug.
- Host fetches send the device WebView's User-Agent, so covers or pages that differ from LNReader point
  at the agent or a Cloudflare gate before the parser.
- `FATAL EXCEPTION` / `AndroidRuntime: FATAL` is a crash.

To exercise an updated plugin end to end, install it (Browse, Extensions, Novels chip), browse the
source (popular, latest and search), open a novel (`parseNovel`, plus page 2 on a paged source) and open
a chapter (`parseChapter`), watching those lines at each step.

### Attacking a paid engine without paying

Translation's money rules (nothing automatic spends, a pause stops spending, a failure keeps what was paid for)
are tested on a device against a fake paid engine: `spikescripts/fake_paid.py` in the spike repo
(`E:\Code\yokai-y2k\manga-translate-spike`), an OpenAI-compatible proxy that forwards every request to LM Studio,
logs each one with a running count to `requests.log`, and injects faults read fresh from `mode.json` on every
request: `blank_every` (blank every Nth region of a page read), `fail_from` with `fail_code` (answer every request
from that number on with that status, a 429 say) and `delay` (seconds to wait first).

1. Load a vision model in LM Studio, then start the proxy on another port:
   `uv run python -I fake_paid.py 1235 http://localhost:1234 <model> <dir>` (the proxy appends the request path).
2. `adb -s <serial> reverse tcp:1235 tcp:1235`, and in the app's AI presets pick **Other** with base URL
   `http://localhost:1235/v1` and any placeholder key, so the app treats it as charging. Never use the OpenAI
   preset for this: its base URL is the real API, and a placeholder key there sends real requests (one got a 401).
3. Run each attack on a chapter, counting requests in `requests.log` before and after:
   - **Pause** a paid chapter mid-run: nothing is sent after the request in flight.
   - **Blank answers** (`blank_every: 2`): blank regions are asked again alone, and only whole pages are kept.
   - **A 429 part way** (`fail_from`): every page answered before it is kept; Retry replays those from the cache
     and sends only what failed.

Compare four runs before calling a page fault fixed, since a local model answers a little differently each time.
