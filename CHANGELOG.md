# Changelog

All notable changes to this project will be documented in this file.

A release is grouped by the area it touches (Library, Reader, Tracking, ...), and within an area by a simplified version of [Keep a Changelog](https://keepachangelog.com/en/1.1.0/): `Added` for new features, `Changed` for behaviour and visual changes, `Fixed` for bugfixes. `Other` is the last area and holds technical changes with no user-facing effect. Releases up to 0.3.2 group the other way round, by `Additions` / `Changes` / `Fixes` first and area second.

Reikai uses its own [Semantic Versioning](https://semver.org/) from the Mihon-based releases onward. The earlier `1.9.7.5.x` versions tracked the upstream Yōkai release Reikai was based on.

## [Unreleased]

### Appearance

#### Added

- **Pick the app icon in Settings -> Appearance -> App icon, from 22 icons in five designs, each with its own themed icon.** The More and About headers and Reikai's notification icons show the picked design.
- **Eleven new app themes in Settings -> Appearance: Cotton Candy, Mocha, Cloudflare, Doom, Matrix and Sapphire (from Aniyomi), plus Yōkai's Spring & Dusk, Strawberries, Teal & Sapphire, Lime and Doki.** Doki is dark only.
- **A Custom theme builds the app's colors from one color you pick in Settings -> Appearance -> Custom theme color (from Komikku).**
- **Hide manga or novels across the app with Settings -> Appearance -> Content shown.** A hidden type skips library updates, and nothing is deleted.

#### Fixed

- **Saved cover colors no longer grow without limit as you browse.** They now load and save in the background when Reikai opens and closes.
- **On Android 14 and up, swiping back now shrinks the screen to preview the one you return to (from Mihon).** Upstream: mihon fc09f265b.
- **A theme change now shows on every open screen at once (from Mihon).** Upstream: mihon dc9428d8d.
- **Sheets on tablets stay above the keyboard and fit narrow screens (from Mihon).** Upstream: mihon b7e338732 and mihon e93a68fad.

### Local files

#### Added

- **Light novels can be read from your own EPUB files, through a local source beside the manga one.** Chapters follow the book's table of contents, even when one file holds several, and a series takes every book's tags.
- **Books and comics can be imported from Library -> ⋮ -> Import files, or by opening or sharing a file with Reikai.** Reikai copies them into its local folders, asking before it adds to a series you have or replaces a file.
- **A novel can be saved as an EPUB file from its ⋮ menu, or several at once from a library selection.** Downloaded chapters go in with the cover, pictures and details, so an imported copy keeps them.
- **Local manga can keep each volume in a folder of its own, with that volume's chapters inside.** A picture named cover or folder is the volume's cover, and other loose pictures read as an Extras chapter.
- **A local series split into volumes lists its chapters under a header per volume, with chips to show one volume at a time.** A header shows the volume's cover and read count, selects it on a tap, folds it with its arrow and marks it read; the reader's chapter list matches.
- **Picking a volume of a local series shows that volume's own cover, description and notes.** Each volume keeps its own notes, and backups carry them.
- **A local series' volumes can be put in reading order and renamed from ⋮ -> Reorder volumes.** Chapters sorted by source are read in the new order; backups keep it.
- **Local series can be combined into one series with volumes, with Combine as volumes on a library selection, and a volume split back out from ⋮ -> Split out volumes, without moving a file.** Read progress and each series' notes carry over, Add volumes can be searched, and each change offers Undo.
- **⋮ -> Organize files moves a local series' volumes into its folder and names them after its title and volumes.** A preview lists every new name first, and an unticked Also organize files offers it after grouping, renaming or editing, where the storage can move files.
- **Open folder on a local series opens the folder its files are in.**
- **A local chapter whose file goes missing keeps its read progress until the file comes back, through renames, moves and backups.** Deleting a volume in the app drops it on purpose.
- **A local series or volume whose folder was renamed outside the app can be linked to its new folder from the series' details page.** A combined series keeps refreshing and names the missing volume; nothing is picked for you.
- **Local manga can show the files loose beside their volume folders as one volume, each as a volume of its own, or in no volume, from ⋮ -> Reorder volumes -> Loose files.** Backups keep the choice.
- **A local series flags volumes that share a name, and ⋮ -> Delete volumes removes the volumes you don't want.** Keep all names the later ones "Vol. 3 (2)" instead; deleting every volume takes the series out of the library.
- **Local series show their real language in the library, read from the book or comic itself.** It also counts for language search, grouping and Statistics, and `details.json` can set it.

#### Fixed

- **A local chapter named "Vol. 1 - 004" now counts as chapter 4 when matching releases.**
- **Local EPUBs now open the chapter list even when a book lists landmarks first or uses another prefix for its contents (from Tsundoku).**
- **A local manga with one damaged chapter archive now still takes its details from the ComicInfo in its other archives (from Komikku).** A ComicInfo.xml whose copy fails partway is no longer left behind.
- **Setting a smaller cover on a local manga no longer leaves part of the old picture's file behind.**
- **Opening or sharing a book, comic, backup or link into Reikai from another app no longer leaves an extra Reikai card in Recents.** It opens in Reikai itself.
- **Local EPUBs show their release date in more books (from Mihon).** Upstream: mihon 561cc77dc.

### Library

#### Added

- **The library filters by tag: show or hide any tag from Filter -> Tags, or from a tag on a series' page.** Save a set of tags to bring it back with one tap.
- **Two tags that mean the same can be made one: long-press a tag in Filter -> Tags and pick the other.** Filtering, tag search, Group by tag, a series' page, Statistics and recommendations then count them as one tag.
- **The library can show only local series, or hide them, from Filter -> Local.** A merged series counts as local when any of its sources is.
- **Series can be hidden from the library: select them and pick More -> Hide, and bring them back from ⋮ -> Hidden entries.** They still update, but stay out of Updates and its badge; History and Statistics still show them.
- **Library categories can be arranged by hand: pick Manual in Sort, then long-press a cover and move it.** Each move offers Undo, and Reset manual order puts a category back.
- **A banner shows how far a library update or a backup restore has got (from Komikku).** Settings -> Library and Settings -> Data and storage can each hide it.

#### Changed

- **Library updates now check up to five novel sources at once, as they do for manga.**
- **Edit categories now lets you drag categories to reorder them under the Manga and Novels chips too.** It also works when Show is set to one type; the other type's categories keep their places.
- **Tags now read the same in title case on a series' page, in Group by tag, the tag filter and Statistics, as Slice of Life.** Short all-caps tags such as BL stay as they are.
- **Deleting the last category that library updates or downloads are limited to now warns that every category not excluded will be included.**

#### Fixed

- **A novel whose chapter list spans several pages keeps getting new chapters when one page fails to load or one chapter is renamed.** Only the chapter in doubt waits for the next refresh.
- **A new chapter notification still opens its chapter after the source edits the title, number or group.** If the chapter is gone, a message says so.
- **A chapter that disappears from a source and comes back keeps your progress, even with a new subtitle or link.** Under a new link its full title has to be the only one like it.
- **A new chapter that a source lists twice at the same link is no longer left out of the list.**
- **Get alerts and automatic downloads for new chapters even when a previous season used the same numbers.** This includes a first season whose chapters name no season.
- **Old chapter notifications no longer open, download or mark chapters read in another series.** If one chapter has changed, Reikai can still act on the others.
- **Refreshing a series keeps different parts of a chapter separate even when they share a number.** Reikai also prefers an explicit chapter label over a translation group's number.
- **Refreshing a series keeps your progress, bookmarks and number corrections when Reikai can match changed chapter links.** Likely replacements wait unread without alerts or automatic downloads while you review them.
- **When a source changes the number or volume in the chapter name at the same link, your progress stays with the link.** If the source reused it, choose **This is a new chapter** under **Changed by the source** to keep the original in **Unavailable chapters**.
- **Updating a paged novel no longer deletes the chapters on its later pages when the source misreports its page count.** A failed check of a later page now pauses the update.
- **Library updates no longer change a novel's cover, description or status unless Automatically refresh metadata is on, as for manga (from Mihon).** It is off by default; refresh the novel itself to update them. Upstream: mihon 27cee4dfc.
- **An extension that leaves a title blank no longer interrupts a refresh (from Mihon).** Upstream: mihon 73c521f71.
- **The bottom bar comes back when a shortcut or notification switches tabs while you are selecting in the library, Updates, History or Recents.**
- **The library now shows your novels at once on a cold start, without waiting for every novel plugin to load.** Source badges fill in as each plugin finishes.
- **Edit categories keeps a pending delete and its Undo when the phone rotates or folds, or when Android closes Reikai.** A delete confirmation stays open too, and Undo no longer lingers after a drag has already deleted the category.
- **Library updates no longer skip a paged novel's page that failed once, or count a newly added novel's back chapters as new.**
- **Settings -> Advanced -> Refresh library covers now refreshes novels too, and Cancel on its notification stops it.**
- **Categories picked in the library or Recents category filter are no longer lost when the phone rotates or folds before you tap OK.**
- **A merged series with a local copy counts that copy's chapters as downloaded in the library badge and Downloaded filter.**
- **Undoing a category delete on Edit categories can no longer leave two categories with the same name.**
- **A drag, rename, hide or new category on Edit categories is no longer lost when you leave the screen straight away.**
- **A library search for `chapter:` now matches % and _ literally and ignores letter case in every script, so chapter:глава finds Глава 1.**
- **Collapsed status, tracking status, Unknown, Not tracked and Ungrouped library groups now stay collapsed after a language change.** A backup restored on a phone in another language keeps them too.
- **In the library's List mode, a series' badges now sit together as one strip instead of two separately rounded ones.**
- **A local series now shows one folder badge in the library instead of two.**
- **A novel keeps its real cover when its source page offers only a generic placeholder image.**
- **A library category header's sort control is easier to tap without collapsing the category.**
- **TalkBack now says which categories are selected on Edit categories.**
- **TalkBack now says whether a library category is collapsed.**
- **The day a manga or novel is next expected to update no longer moves when your time zone changes (from Mihon).** Upstream: mihon 2c2122124.

### Details

#### Added

- **Read a verified download even after the source removes the chapter.** Open Unavailable chapters in the title menu to read without changing your saved position.
- **Keep bookmarks and reading history when migrating a translated series or one with duplicate uploads.** One tied copy gets the bookmark and history, while manual and hidden marks need a unique match.
- **Keep your progress when a hidden chapter changes links or the source returns to an earlier address.** You can undo the latest link change for each chapter.
- **Review chapter link changes and undo repairs in Unavailable chapters.** You can link several chapters at once or choose another translation and keep the further reading position.
- **Check number and volume changes in Unavailable chapters without losing your place.** If the link now opens a different chapter, mark it as new to keep your progress with the original.
- **Choose when Reikai tells you about missing chapters.** Set alerts and cleanup in Settings -> Advanced -> Unavailable chapters, or change alerts per title.
- **A series with chapters in several languages can now hide the ones you don't read.** Open the chapter filter and pick Scanlator and language, or Translation group and language for a novel. Sources that wrote the language into the group name need it hidden once more here.

- **Hide manga chapters with no translation group (from Mihon) and filter novels by group too.** A joint release stays visible until you hide all its groups.
- **Series now have a character sheet, opened from Characters in the details menu or in the reader.** Each character keeps other names, a description and links to related characters, searchable by any name.
- **Details, library search and moving a series now use the other titles a source gives (from Mihon).** They join the ones added in Edit info.
- **Chapter lists on details and in the reader now mark locked chapters and show a chapter's language, note and music when the source gives them (from Mihon).** The rating, counts and links a source gives end the description.
- **A series' chapter list can show a picture beside each chapter (from Mihon).** Turn on Chapter thumbnail under Display in its chapter settings; chapters without one show the cover.
- **Series can carry alternative titles, added in Edit info and shown under the title on details.** Library search finds a series by any of them, and by a merged series' source titles.
- **Settings -> Advanced -> Show duplicate chapters the reader skips marks each copy on a series' chapter list.** Tap the count under the chapter header to list only the copies.
- **Details can jump to the top, the next unread chapter or the bottom of the chapter list (from Tsundoku).** Settings -> Appearance -> Chapter list scroll actions in menu moves them off the top bar.
- **The Start/Resume button on details can sit on the left (from Komikku).** Drag it sideways, or pick a side in Settings -> Appearance -> Resume button position.
- **Edit info tags can be dragged into a new order (from TachiyomiSY).** Hold a tag near the top or bottom edge to scroll the form.
- **Use Parts and ranges in the duplicate editor to mark a release as part of a chapter or several chapters together.** A missing local file keeps your choice when it returns.
- **While Settings -> Advanced -> Show duplicate chapters the reader skips is on, a chapter the duplicate rule gets wrong can be kept separate, or marked the same chapter as others.** Settings -> Advanced -> Export duplicate marks saves them as a file for a report.
- **Edit info on a merged series can collate every source's tags (from TachiyomiSY).**

#### Changed

- **A novel opened from Browse now shows its details page while it loads, and if the first load fails it shows the reason and pulling down tries again, as manga does.**
- **A shared novel link that cannot be loaded now goes to search instead of an error page.**
- **Searching a novel's downloaded chapters again, or changing a search option, now answers straight away instead of re-reading every chapter.**
- **Novel word density now distinguishes longer chapters in 500-word steps (from Tsundoku).**

#### Fixed

- **Use page for chapters in a novel's WebView menu keeps chapters outside the open page and their read marks.** Only a complete refresh can confirm a removal.
- **A new or removed custom cover is now saved even if you leave the series page straight away.**
- **Notes no longer lose your latest text when Android closes the app in the background while the notes are open.**
- **Details and the reader take their tint from a series' new cover once its cover changes.**
- **Related titles on a series from an enhanced source now include the ones its extension provides, and follow its opt-outs (from Komikku).** Upstream: komikku-app/komikku#1975.
- **Downloading, swiping read or bookmarked, or marking a volume read on a novel's chapters now ends the chapter selection, as it does for manga.**
- **A quick second tap on a selected novel chapter's bookmark or mark read no longer runs it twice.**
- **Adding titles to your library from a Related "See all" list now finishes even if you leave the list first.**
- **A novel whose plugin failed to load now gives the real reason when you refresh its details page, open a chapter or run a library update, instead of not installed.**
- **Chapters a novel's page brings in from the in-app browser are now downloaded when Download new chapters is on.**
- **Using a novel's page from the in-app browser after closing a pop-up tab now reads the page you are on.**
- **A novel page that fails to load in the page selector now says why, and picking it again retries it.**
- **A novel chapter dated in capitals or with a time but no time zone now shows its upload date.** A relative date too far back to hold is left undated instead of reading as one far in the future.
- **A notification or widget for a manga you have since deleted now opens a not-found page.**
- **A novel opened from a notification or widget now opens over the Library tab, as a manga does.**
- **Saving Edit info on a series whose source reports a status Reikai does not know no longer sets it to On hiatus.**
- **A tag typed in Edit info no longer doubles one that differs only in capitals.**
- **Searching a novel's downloaded chapters now finds a word written like a tag in plain-text chapters.** The word count counts it too.
- **A page preview on a merged gallery's details page now opens the gallery's own chapter, as More previews does.**
- **Changing a manga or novel's cover no longer loses the custom cover it had when the new picture fails to load.**
- **Edit info keeps the app's theme while Settings -> Appearance -> Theme based on cover is off.**
- **A novel genre its source lists twice now shows once.**
- **A paged novel's page picker now keeps its loading spinner while the page you switched to is still loading.**
- **A series page no longer shifts down as it finishes loading, since its loading outline now lines up with the header.**
- **The fast scroll thumb on a series' chapter list now moves evenly past the tall header (from Mihon).**
- **A gallery's page previews now fill their loading ring as each thumbnail loads, instead of showing it full from the start.**
- **A partly read novel chapter's percent now follows the app's language.**
- **A novel's word count and chapter search now read "1 of 1 chapter" rather than "1 of 1 chapters".**
- **The warning beside a chapter whose number may be wrong is easier to tap without opening the chapter.**
- **The More info link on a gallery's details page is now easier to tap, and TalkBack announces it as a button.**
- **TalkBack now says which page a paged novel's page picker is showing.**
- **A chapter number you corrected on an adult gallery now stays when the gallery gets a new version.**

### Merged series

#### Added

- **Chapters a merged series matched wrongly can now be split or joined by hand: select them on the series' page and pick Show copies or Same chapter.** For manga and novels, with an Undo, and a refresh or a backup keeps it.
- **A merged manga now warns when its main source numbers many chapters in two ways, which can mix up chapters.** Putting another source first in Manage sources fixes most of them.

#### Changed

- **Picking a source chip in a merged series now shows and edits that source's own notes, and library search finds the series by any of them.** The All chip keeps the series' main notes.
- **Refreshing a merged series now fetches every source at once, so one slow source no longer holds up the others.**

#### Fixed

- **Chapter numbers are now read correctly from more names, such as "Tome 1 Chapitre 3", "1858: 4th of July" and "[Season 3] Ep. 234 (ch. 649)", so read marks and trackers stop following the wrong number.** When a name does not make its number clear, the chapter stays unread and your tracker is left alone.
- **Keep your tracker up to date when another source posts the newest chapters first.** The sources must agree on how the shared chapters are numbered, and a second upload of a chapter does not count against them.
- **Resume in a merged series now goes back to your place in a half-read chapter when another source takes the lead, for manga and novels.** It used to open the other source's copy from the start.
- **When you reach a split chapter in a merged series, the reader now prefers the same translation for the next part.** A download or a part you've started still takes priority.
- **Long merged novels rebuild their chapter lists faster.** The biggest gains come when sources use the same names or simple labels such as "Chapter 12".
- **Reikai builds merged chapter lists faster when many volumes repeat the same chapter number.** Your manual matches still apply.
- **A merged novel now lists each chapter once when one source shows only chapter numbers and another adds titles.** Existing merged series rebuild their chapter list once after the update.
- **A merged manga no longer hides a second season that only one of its sources has.**
- **A merged novel no longer hides a chapter behind the same number of another volume, or loses side chapters named in Chinese, Korean, Japanese or Russian.**
- **A merged manga now lists side stories and extras as their own chapters instead of hiding them behind the chapter with the same number.** Two sources that number the same side stories differently show them twice.
- **A merged series now keeps its reading mode, chapter display and rotation whichever source you open it through, and on upgrade takes the settings of the source you read most recently.** Opening it from History, Updates or another source used to drop what you had set.
- **Downloading a merged manga or novel from the library or the reader, before its combined chapter list is first built, no longer queues chapters from an uninstalled source.** An installed source's chapters still download.
- **A merged novel now lists a numbered chapter once when its sources spell its title a little differently, as long as they number the chapters around it the same.** The newest chapter can still show twice until the sources share a later title. Existing merged novels rebuild their chapter list once after the update.
- **With Download new chapters on, a merged series no longer downloads a chapter again when another of its sources already has it on your device, and a refresh queues one copy of each new chapter.** For manga and novels alike.
- **With Skip downloading duplicate read chapters on, a merged series no longer downloads new chapters you already read on another of its sources.** For manga and novels alike.
- **With Skip downloading duplicate read chapters on, a new side story or extra now downloads even when you read the chapter with the same number.** For manga and novels alike.
- **Leaving a merged series while it refreshes no longer loses the automatic downloads of the sources that had finished.**
- **A source order you set in Manage sources now stays when you add a removed source back.**
- **A chapter you hid in a merged series now stays hidden from the reader's next and previous when the copy it opens comes from another source.**
- **History and Recents no longer skip a merged series' next chapter when only another of its sources has it.**
- **Leaving a merged series' page right after changing its sources, their order or the scan group filter no longer leaves the change half done.** That covers an Undo in Manage sources too.
- **Adding a series to a merged series now says it failed when the database write fails, instead of showing success.**
- **A merged manga from adult content sources now lists every entry again once its extension is back, instead of keeping one until the next new chapter.**
- **A merged series' details page now shows every source's tags under All, as the library does.** A source chip still shows that source's own tags.
- **Local series in a merge are now named by their titles instead of all reading Local source.** It shows on the source chips, in Manage sources and on each chapter, in the details screen and the reader.
- **Cancelling a merged manga chapter's download from its details page now cancels every queued copy of it, as it does for novels.**
- **A merged novel opened through a second source now shows a new sort or filter right away.**
- **Correcting a novel chapter's number now also changes which chapter of a merged series it is matched with.** Where a source numbers chapters by their place in the list, one correction fixes the ones after it too.
- **Hiding a chapter under All in a merged series now hides every source's copy, so it stays hidden when another source takes the lead.** Unhiding it there brings every copy back.
- **A chapter you could still see when you hid another source's copy of it now stays listed when a merged series joins the two.** This covers chapters you hide from this version on.
- **Adding a tracker to a merged series now sends the chapter number the series shows, not the opened source's own.** For manga and novels alike.
- **An update now announces a merged manga's new chapter when the only other copy is from a scan group you excluded.** Downloading from History or Updates no longer picks such a copy either.
- **Migrating onto a series that is already merged now gives the whole merged series one set of chapter and reader settings.** They come from the entry you migrated.
- **Restoring a backup that splits a merged series no longer leaves some of its sources without their tracker.**
- **Migrating now carries read marks and bookmarks for chapters with decimal numbers, such as 10.1, that some sources store less precisely.**
- **Manage sources now opens on the real primary source when you hide a scan group.**
- **Dragging a source in Manage sources and back to where it was no longer saves a manual order.**

### Downloads

#### Added

- **Manga downloads can now wait between chapters, globally or per source, and the per-source delay list gains a search, a type filter and a reset, in Settings -> Downloads -> Download speed.** Off by default for manga.
- **Settings -> Downloads -> Recheck downloads folder sets how often the app notices chapters added or removed outside it, from hourly to daily or only on Reindex downloads (from Komikku).** Covers manga and novels; hourly stays the default.
- **Downloaded manga chapters now tell other readers their language, volume, page count, reading direction and age rating when the source gives them (from Mihon).** They go into each chapter's ComicInfo.xml.

#### Changed

- **Novels downloaded on a nightly build since 9 November show as not downloaded until you [move them into the source's new folder](https://reikai.app/preview/docs/faq/downloads#why-do-downloaded-novels-show-as-not-downloaded).** The files stay on your storage; stable installs are not affected.
- **New novel download folders now carry the source's name after its id, where extension sources showed only a long number.** Existing folders keep their names and are still read.

#### Fixed

- **Downloads on an SD card show as downloaded again about a minute after the card goes back in, for manga and novels.** They used to stay missing until the next scheduled recheck.
- **A manga source that changes its name can keep using its old download folder when moving it would risk other downloads.**
- **Deleting or retitling a series no longer deletes or moves the downloads of another series sharing its download folder.** That happens when titles differ only in capitals or symbols, or, for manga, on two sources of the same name.
- **A failed CBZ download now explains when Reikai couldn't create the archive (from Mihon).** Upstream: mihon af1cdbeb0.
- **A storage hiccup while deleting downloads no longer removes the series' or the source's other downloads.** For manga and novels alike.
- **A manga chapter's downloaded pages are no longer lost when saving it as an archive goes wrong.** The download fails instead, and a retry carries on from the pages it has.
- **A storage hiccup while downloading no longer starts a second "Title (1)" folder that the app never reads.** For manga and novels alike; the download fails and can be retried instead.
- **Merging the downloads of a series that was in the library twice no longer deletes the old chapter folders.** Anything that wasn't copied stays in a hidden folder beside them.
- **A manga page picked up again after a dropped connection is no longer saved cut short.**
- **Manga chapters in the download queue are no longer lost or brought back when you queue, reorder, cancel or delete right after opening the app.**
- **A novel chapter downloaded again keeps its old file until the new one is written whole.** A failed download or rename keeps the old file, and a smaller chapter leaves nothing of it behind.
- **Closing the app, or the phone losing power, while the novel download index is saved no longer makes downloaded novel chapters read as missing until a full rescan.**
- **Downloads from a few extensions no longer move to a new folder each time Reikai starts (from Mihon).** Upstream: mihon d16a3867f.
- **Novel downloads now run several sources at once, up to the same limit as manga, so one slow site holds up only itself.**
- **A novel chapter queued just as the previous downloads finished now downloads instead of waiting for Resume.**
- **Quick successive sorts or drags of the download queue now leave it in the order shown.**
- **A queued novel chapter whose source was uninstalled now fails at once with the reason, and is gone after a restart.**
- **A queued novel chapter removed from its series now fails at once with a reason, instead of after three retries with none.**
- **Pausing novel downloads now stops fetching the current chapter's pictures straight away.**
- **Deleting a downloaded novel chapter whose file name differs only in capitals now removes the file.**
- **A downloaded novel chapter with pictures keeps the styling its source sent.**
- **The first novel chapter downloaded after a library update now waits out its site's download delay.** So does one queued just after other downloads from the same site finish.
- **Manga cards in the download queue now read Queued while the queue waits for a network, as novel cards do.**
- **Manga downloads that lose the network just as the last chapter finishes no longer leave a Paused notice up.**
- **A downloaded novel chapter stays readable offline when an update is cancelled just as its source renames it.**
- **A novel source slowed down by failed downloads returns to your set delay once its queued chapters finish.** It used to stay slow until the app restarted.
- **The per-source delay count under Settings -> Downloads no longer counts sources you have uninstalled.** Their delay comes back if you reinstall them.
- **A manga parallel page limit below one, restored from a backup, no longer stops that source's downloads.**
- **The novel download notification offers Pause and Show entry, as manga's does, without a Cancel that cleared the whole queue.**
- **Move to bottom on a series' only queued chapter no longer sends that series to the front of the download queue.**
- **Sorting the download queue no longer restarts the manga chapter downloading when the sort leaves manga in the same order.**
- **A downloaded novel chapter whose file was emptied now says to download it again instead of showing a blank page.**
- **In a merged series, deleting chapters after reading now leaves downloads from a source in incognito alone.**
- **A page a site sends only part of is no longer saved as the whole picture.**
- **Leaving a series' page while its source renames it no longer strands its downloads under the old name.** On manga and novels.

### Reader

#### Added

- **A chapter that is still loading can be left with Cancel or Back, or opened in WebView, in both readers.** A first open shows the app bar over the spinner instead of a dialog that could not be closed.
- **Novel read aloud keeps going after you leave the reader, and its notification reopens the reader where it is speaking.** With Continue to the next chapter on it reads on through the next chapters; left paused for half an hour with the reader closed, it stops.
- **The manga reader's high quality renderer now supports Grayscale, inverted colors, Split and Rotate wide pages, Smart fit and Stretch.** A page that Split or Rotate changes shows once it has downloaded.
- **Show time left in chapter, in either reader's settings, estimates how long the rest of a chapter takes at your own reading speed.** It shows after a few pages of your first chapter, and counts down at the voice's speed while a novel is read aloud.
- **Both readers' Filters settings now have Contrast, from 50% to 200%, for crisper pages on e-ink and other black-and-white screens.**
- **Links inside novel chapters can open related novels in Reikai.** Going back from the novel you opened returns you to the chapter where you tapped the link.
- **Settings -> Novel reader -> Find and replace can add ready-made rules that strip navigation hints, site promotions, translator notes and watermarks (from IReader).**
- **Long-press a chapter in the reader's chapter list to select chapters and mark, bookmark, download or delete them, or mark everything before one as read.** The same bar as on the series screen.
- **A novel can keep its own reading mode and chapter display, set from the reader settings sheet's For this series.** Settings -> Novel reader sets them for every other novel.
- **Long-press a picture in a novel chapter to open it full screen, where you can zoom, rotate, share or save it.** In Long strip a tap opens it.
- **Paged novels keep each picture whole on one page, shrinking a tall one to fit while it stays readable.** A very tall picture keeps its width and continues across pages.
- **Paged novels can show two pages side by side, from Dual page view on the reader settings' Reading tab.** Never, Always or When wide, as in the manga reader.
- **Two-page spreads in novels, and in manga with the high quality renderer, can now have space between the pages, from Space between pages in the reader settings.** Up to 20% of a page's width, and a single page beside a spread stays the same size.
- **Either reader's Appearance settings can draw the progress and time left under the page up to 2.5× larger, on a strip that hides what is behind them.**
- **The high quality renderer can crop borders instead of zooming, tune shader settings with switches, lists and numbers, turn tiles off and take your own scaling shaders (from Mihon).** Upstream: mihonapp/mihon#4226, mihonapp/mihon#4242, mihonapp/mihon#4380.
- **Your own shaders for the high quality renderer can now measure the whole page first, as an automatic levels filter needs.**
- **Settings -> Manga reader now shows the high quality renderer's own options while it is on, and hides the ones it ignores.** Dual page view, Transition animation, Display cutout mode, Crop instead of zoom and Disable double tap gestures were only in the reader menu.
- **Either reader's bottom bar can now show a Grayscale button, added from Edit bottom bar.**
- **Either reader's Edit bottom bar can fill the on/off buttons while they are on, so you can tell they are on with a black-and-white screen.**
- **The manga reader's settings sheet now has Volume keys, Invert volume keys and the scroll amount.**
- **Holding a volume key or an arrow key now keeps a long strip scrolling until you let go, in manga and novels.** Auto scroll pauses while you hold it.
- **Ctrl and the mouse wheel now zoom manga pages, and the wheel scrolls a long strip smoothly instead of jumping a page per notch (from Mihon).** Upstream: mihon 9668cbaf6.
- **Novels can show their reading mode as they open, from Settings -> Novel reader -> Show reading mode, and add the Reading mode button to the reader's bottom bar, as manga can.**
- **Tap a novel search snippet to open the reader near that match.** It keeps your saved place, read status and History as they were until you scroll.
- **A mouse wheel now turns pages in paged novels.**
- **Keyboards and page-turner remotes now turn novel pages and open the reader menu.**

#### Changed

- **Read aloud now stops when you turn incognito off, as the reader already closes.**
- **Online manga chapters now download the page you are reading first, starting from the page they open on (from Mihon).** Upstream: mihonapp/mihon#4297.
- **Only the manga chapter you are reading loads pages ahead, so it loads sooner; the next chapter downloads only the pages near you (from Mihon).**
- **Failed pages and chapter transitions now look the same in every manga reading mode (from Mihon).** Upstream: mihonapp/mihon#4193.
- **Paged novels now count a chapter's pages from its first page of text, and the transition between chapters keeps you on your page, as in manga.** Opening a chapter lands on its text rather than on the transition.
- **Grayscale and inverted colors in the reader now change only the page, not what is drawn over it (from Mihon).** Upstream: mihonapp/mihon#4192.
- **Novel volume keys now move when you let go of them, as manga's do, so holding one in a paged novel no longer flips page after page.**
- **The novel reader's Scrolling mode is now called Long strip, as in the manga reader.**
- **Back from a manga or novel reader opened straight from a notification now goes to the library instead of leaving the app.**
- **Time with the reader's menu open no longer counts as reading time in Statistics.** Read aloud playing still counts.
- **The chapter cache now clears itself: pages after a day (from Mihon), novel text after a week.**
- **Flash duration in both readers' settings now goes down to 20 ms, in 20 ms steps, for e-readers that refresh quickly.**
- **Long chapter titles in the reader's top bar scroll by faster (from Tsundoku).** Upstream: tsundoku-otaku/tsundoku#472.

#### Fixed

- **Reopen an illustrated novel at your saved percentage even when pictures load late.** If you scroll first, the reader keeps your new place.
- **Styles written in a novel chapter no longer change the chapters joined above and below it in WebView rendering (from LNReader).**
- **Keep reading when the high quality renderer can’t start or its device is lost.** Manga pages, covers and novel pictures switch to the classic viewer without changing your saved choice.
- **The high quality renderer now recovers when Android takes its screen away, as when you leave the app while a page is drawing.**
- **Grayscale, invert and contrast now work in Webtoon and Continuous vertical with the high quality renderer.**
- **Reordering filters keeps newly imported shaders and your latest settings.** Invalid numbers in restored settings fall back to their defaults.
- **Selecting a broken image while it loads shows an error instead of crashing the reader.**
- **Changing reading mode while the reader starts keeps the current chapter on screen.**
- **Reader errors include fewer private details in shared logs.** HTTP status codes and failure locations help diagnose extension problems.
- **Rotating or closing a picture in the high quality viewer frees the previous picture's graphics memory.**
- **HDR pages in the high quality renderer now use less graphics memory.**
- **WebP pages now turn the right way up as they load, when the file stores its rotation after the picture.**
- **Giving up on a manga chapter whose reload failed now closes the reader instead of leaving an empty page, and Retry reloads it.**
- **The reader no longer returns extra bytes when reading part of an archived page or book (from Mihon).** Upstream: mihon fb472282a.
- **Zooming a wide page before it finishes loading no longer crashes the reader (from Mihon).** Upstream: mihon 22f2fd926.
- **Reading or listening in incognito now stays out of your history and progress after Reikai reopens, for manga and novels.**
- **The reader's back arrow now opens the series instead of closing the app when the chapter was opened from a notification (from Mihon).**
- **Marking the chapter you're reading as read from the reader's chapter list no longer deletes its download when Settings -> Downloads -> After manually marked as read is on.**
- **Leaving the reader while a page is still scrolling now keeps the place it stopped at, in manga and novels.**
- **Marking the chapter you're reading as unread from the reader's chapter list now sticks, in manga and novels.** The reader could save its place a moment later and undo it.
- **A manga chapter you finish and then mark unread in the reader's chapter list now reopens at its start and stays unread.** It used to open on its last page and count as read again. Rotating the phone or changing reading mode on that page no longer reads it either, in manga and novels.
- **Turning onto a manga page that fails to load no longer loses your place.**
- **Online manga pages no longer sometimes stay unloaded after you jump away and back while they download (from Mihon).** Upstream: mihonapp/mihon#4297.
- **Long strip with the high quality renderer no longer runs out of memory when many pages are loading or have failed at once.**
- **The screen no longer turns off while auto scroll runs.**
- **The high quality renderer shows fewer seams between the tiles of a large page.**
- **Scrolling a long strip with the high quality renderer no longer jumps back or forward when a page just above finishes loading.**
- **With the high quality renderer, a tap in the middle of the page now opens the manga reader menu while a chapter keeps failing to load.** A new failure on screen is still retried by that tap.
- **With TalkBack, a keyboard or a D-pad, activating a novel paragraph now opens the reader menu instead of turning the page.**
- **Selecting novel text in Native text mode, with Settings -> Novel reader -> Select text by long press on, now also offers your installed apps' text actions, such as a dictionary or a translator, and Web search.**
- **On a busy phone, the manga reader no longer sometimes picks the wrong automatic reading mode as it opens.** It also no longer sends a merged chapter's web actions to the wrong source.
- **The native novel reader no longer drops a paragraph that follows an embedded script.**
- **The native novel reader now draws a chapter in your theme's colours, so a source's dark text no longer lands on a dark theme.**
- **Novel chapter pictures that a site loads only as you scroll now show, in both reading modes and in downloaded chapters.**
- **A novel chapter read aloud is now marked read and keeps your place, with Keep paragraph in view off too.** Reopening the chapter takes you to the paragraph being read.
- **Open in WebView on a failed chapter now opens the page a Cloudflare check blocked, so solving it lets Retry work.**
- **Reopening a chapter in the high quality renderer's long strip now returns to the page you left, also after a touch.** The saved page used to move a page or more on each reopen.
- **Min width in the high quality renderer's long strip now starts at 10%, so a touch no longer snaps the strip wider.** Lower values used to snap back to 10% on the first touch.
- **Remove blank lines between paragraphs and the other novel text cleanups now work on more sources' chapters, including the gaps around styled paragraphs (partly from LNReader).** Upstream: LNReader/lnreader#2020.
- **Changing a series' reading mode and rotation in quick succession no longer loses one of them.**
- **A slow find-and-replace rule or chapter text search no longer stalls a novel chapter or the search.** A slow rule is skipped, and a slow search says so.
- **Adding a reader font over one of the same name now replaces it whole, and keeps the old one if the copy fails or the folder cannot be read.**
- **Split walls of text no longer puts a blank line inside a novel chapter's list items, headings or quotes.**
- **Read aloud no longer speaks brackets, quote marks, tildes, emoji or symbols like ♪ aloud, and skips scene-break lines.** The words around them are still read.
- **Turning back onto the second half of a split wide page now shows that page's number.**
- **Long-pressing a page with the high quality renderer now acts on the page you pressed.** Save, share and Set as cover used another page on screen in long strip or a two-page spread.
- **The high quality renderer's long strip now follows Animate page transitions, scrolling smoothly on a tap or volume key.**
- **Paged novels in Native text mode no longer freeze the page number on a picture taller than the screen.**
- **A paged novel's short last chapter is no longer marked read while the transition before it is still showing.**
- **Turning past a chapter transition in a paged novel now reaches the next chapter on older WebViews.** A long title on a short page could send you back to the previous chapter.
- **Changing the page margins at the start of a novel chapter no longer cuts through a line in Native text mode.** This could happen when the next chapter was already loaded.
- **Native text now adjusts the top margin when you change whether the novel reader draws under the camera cutout.**
- **The transition between novel chapters now always fits on one page in paged reading.** A long title or the missing-chapters warning used to split it across pages on a short screen.
- **The missing-chapters warning between novel chapters is now readable on dark reader backgrounds in Native text mode.** Both modes now draw it the same width.
- **The novel reader's title now follows when you tap back into the chapter before one you just opened.**
- **Skip duplicate chapters keeps different volumes, languages and chapter suffixes separate.** A filtered translation can no longer hide a conflict between two volumes.
- **Skip duplicate chapters no longer hides or reorders interludes, side stories and extras that share a number with a chapter.** Mark duplicate read chapter as read follows the same rule, for manga and novels.
- **Auto-scroll now saves your place when the novel reader switches to a copy you started earlier.**
- **Auto-scroll in the novel reader's WebView mode now keeps the speed you set at its slowest settings.** It stood still on some fast screens and ran ahead on others.
- **Read from here in the novel reader now skips a paragraph whose last line sits under the top bar.**
- **Paged novels now stay on your page through a rotation or a text size or margin change.** Each change used to move you back a page.
- **Rotating with novel read-aloud paused no longer pulls you back to the paragraph it stopped on.**
- **Pausing novel read-aloud as it moves to the next chapter no longer scrolls you to that chapter's start.**
- **The read-aloud sleep timer sheet now counts down while it stays open.**
- **Scrolling back up a tall picture in Native text mode no longer shows it blurry first.**
- **TalkBack now says whether the read-aloud controls are open and whether a sleep timer is running.**
- **Open in WebView on a failed page of a merged series now opens the chapter's own source in every manga reading mode.**
- **Auto-scroll in the high quality renderer's long strip now saves your reading progress and waits for pages that are still loading.**
- **Reload chapter in the manga reader no longer jumps ahead and saves the wrong page in a chapter with split pages.**
- **Retry on a manga page that failed to decode now shows the new copy.**
- **A failed page in the high quality renderer now fills in by itself when the page downloads anyway.**
- **Novel pages in inverted colors no longer flash the wrong colors during a page turn.**
- **Novel text in WebView mode now moves with the screen cutout when the phone turns upside down.**
- **The reader sheet now offers Dual page view in Paged (vertical), Disable double tap gestures and long strip Crop borders with the high quality renderer, and updates its rows as soon as Dual page view changes.**
- **Failed manga pages now follow the cover color theme in every reading mode.**
- **The download badge on the page between two chapters in the high quality renderer now shows at once.**
- **Custom brightness in the reader stays off once you turn it off, in both readers (from Mihon).**
- **A failed manga page only offers Open in WebView when the image came from the web (from Mihon).** Upstream: mihonapp/mihon#4193.
- **More links inside novel chapters now reach their target in the WebView reading mode, as they already did in the native one.**
- **A chapter that fails to load while offline now says there is no Internet connection, for manga and novels.**
- **Retry on a novel picture that failed in WebView mode now loads it again from the site.**
- **Picking a chapter from the list in the paged manga reader now opens it where you left it.**
- **A half-read chapter of a merged series continues where you stopped, even when the copy that opens is another source's.**
- **Skipping ahead with After reading automatically delete on now keeps the next chapter's queued download.**
- **Reloading a manga chapter after a failed switch now keeps the page you were on.**
- **Turning chapters in a novel from an extension app no longer stutters.**
- **A read-aloud sleep timer that runs out during a phone call now stays stopped when the call ends.**
- **Switching a novel to WebView mode no longer runs the scripts of a chapter fetched just before the switch.**
- **Bionic reading no longer stalls on a novel chapter with long runs of digits.**
- **Your novel reader font is no longer lost when the fonts folder briefly fails to list.**
- **Tapping during a text size change in a paged novel in Native text mode no longer jumps to the chapter's start.**
- **Tapping a novel picture that failed to load no longer turns the page in Native text mode.**
- **Scrolling past a tall novel picture in Native text mode no longer stutters.**
- **Line breaks inside an IReader source's text pages now show in both novel reading modes.**
- **Tapping outside the Center, Large center or Bottom tap zone no longer opens the novel reader's menu in WebView mode.**
- **Tapping text inside a link with no address now turns the page in the novel reader's WebView mode.**
- **Read aloud in novel WebView mode now marks and follows a paragraph that holds a picture.**
- **On an older Android System WebView, read aloud's Background mark in novel WebView mode now shows at full strength behind the text, and its Underline mark takes the text colour.** The highlight text colour still applies only on newer versions.
- **Bionic reading in WebView mode now bolds the same letters as Native text mode when a word contains emphasis.**
- **Preformatted blocks in novel chapters now wrap in WebView mode instead of being cut off.**
- **Novel progress in WebView mode is now saved at your exact position whenever a scroll stops.**
- **The novel reader's WebView mode no longer tracks the wrong chapter after a rail drag or a chapter step.**
- **Invert tap zones now offers only the inversions that change the Top and bottom or Right and Left layout, in both readers.**
- **TalkBack now names the novel reader's theme swatches and says which one, or Follow system, is in use.**
- **Rotating with a picture at the top of the screen, loaded or failed, now keeps your place in the novel reader's WebView mode.**
- **Reload chapter from source now fetches a novel chapter's pictures again.**
- **TalkBack now reads a novel picture that failed to load, and its Retry.**
- **A merged manga reopens on the source you were reading after Android closes the app in the background.**
- **A novel reopened after Android closes Reikai in the background now opens on the chapter and place read aloud had reached, in incognito too.**
- **A novel picture that fails to load now looks the same in both reading modes.**
- **Novel pictures embedded with a capitalised data address now show in Native text mode, open in the picture viewer and are kept in EPUB exports.**
- **Split wide pages and Rotate wide pages to fit, with the high quality renderer off, now catch pages made wide by their photo rotation and JPEG 2000 and JPEG XL pages (from Mihon).** Upstream: mihonapp/mihon#4289.
- **With TalkBack, each row of the reader's Bottom bar buttons list now reads as one checkbox named for its button.**
- **With the high quality renderer, a next or previous chapter that fails to load no longer shows a technical error name before the reason.**
- **Read aloud no longer skips a paragraph when you tap Next just as one finishes.**
- **The dialog for typing a novel reader setting's value now uses your locale's decimal mark, as the setting's row does.** TalkBack also says the value opens that dialog.
- **A custom novel reader colour you are picking now stays open through a rotation or unfold.** TalkBack also names each colour slider.
- **In landscape with button navigation, the reader's chapter slider no longer sits under the navigation bar or a screen cutout (from Komikku).** Upstream: komikku-app/komikku#1660.
- **The reader menu no longer hides while auto-scroll or a jump moves the page, and now also hides on a fling in novels.** Every scrolling reader uses Sensitivity for hiding menu on scroll the same way.
- **Reading time stays right when the device's clock changes while you read, in both readers and read aloud (from Mihon).** Upstream: mihon cb58711f2.
- **Saving a page, picture or cover on Android 9 and below now asks for storage access instead of failing (from Mihon).** Upstream: mihon 3c394bbce.
- **Reading on a phone with no free space no longer closes the app, for manga and novels.** Your place is saved once there is room.

### Translation

#### Added

- **Novels can be read in your own language, translated on your device with ML Kit or Gemini Nano, or through an AI model, DeepL, Google or LibreTranslate (from Tsundoku).** Turn on Use translation in Settings -> Translation, which can also test an engine; while it is off, no translation option shows anywhere.
- **Settings -> Translation -> Translate manga pages erases the text on Japanese manga pages and letters it in your language, in the high quality renderer.** The page models download first (Saved translations shows their size, with Delete), and downloaded and local chapters are translated in the background.
- **Settings -> Translation -> Read manga pages with lets an AI model that sees images, through your own key or LM Studio on your PC, read manga pages.** It can use its own model beside the text engine's, and a cloud model reads pages in any language.
- **Settings -> Translation -> Check page readings has your phone check an AI model's manga reading, and the model reread a doubtful bubble, one more request each on an engine that charges.** Off by default; it downloads up to 135 MB.
- **A scanlation in your language that left the original text under its English can be cleaned by an AI model, once you set the series to Translate.** It needs Read manga pages with set to a model that finds the bubbles itself.
- **A line under the reader's top bar says what a chapter was translated from, with Show original, and each manga or novel can be set to Translate or Show original in the reader settings' Translation tab.**
- **Long press a translated paragraph in the novel reader to see its original, or with Select text by long press on, select it and tap Show original.**
- **With Select text by long press on, the novel reader's text menu has Translate, which shows the selected text in your language, even in a chapter that is not translated.**
- **Settings -> Translation -> Translate from sets the language novels, and manga and novel titles and descriptions, are translated from, and a manga's or novel's Translation page (details ⋮ -> Translation) can set its own.** Detect, the default, reads it from the source as before.
- **Settings -> Translation -> Show original with translation puts each original paragraph, smaller, above its translation in the novel reader.** The reader's Translation tab has it too, and read aloud speaks only the translation.
- **A manga's or novel's Translation page (details ⋮ -> Translation) keeps a names list, so each name is spelled one way in every chapter.** A name lists every spelling it matches, two long-pressed names merge, the list imports and copies as text, and AI engines add the names they meet.
- **A novel already in your language, and a newly cleaned scanlation page, show the series' names spelled your way.** Each name's edit sheet sets where it applies: before translating, when improving the text, and in text already in your language.
- **Settings -> Translation -> Translate titles shows manga and novel titles in a source's list, global search and the Feed in your language.** An engine that charges per use never translates them.
- **AI engines translate with saved prompts.**
- **Spell as in the novel reader's text menu adds the selected words to one of the series' names.**
- **Names an AI engine learned that look like one of yours are offered as merges on the Translation page, for manga and novels.** Keep apart stops the offer.
- **Characters an AI engine learned while translating can be added to the character sheet from a manga's or novel's Translation page.** Those you leave out are not offered again.
- **Improve English rewrites novels and cleaned scanlation pages already in your language: Fix broken lines, Smooth everything, or your own wording.** Set it in Settings -> Translation, per series, or per chapter and scanlation group from the reader's translation line.
- **Downloaded chapters can be translated ahead in the background, and Export as EPUB can write a novel translated or with both languages.** Settings -> Translation -> Translation queue lists the chapters waiting, each removable, and those that could not be translated, with Retry.
- **Translate, translate again or delete the translation of chosen chapters from a manga's or novel's details page, and translate selected series from the library.** The library takes downloaded chapters unless you include the rest, and an engine that charges asks before queuing any.
- **A manga's or novel's details page marks each chapter translated into your language and shows its translated name.**
- **Settings -> Translation -> Translate chapter names separately helps AI models that leave chapter titles untranslated.** Each name goes in a request of its own, one more per chapter.
- **An engine that charges per use translates only the chapters you tap Translate on, for manga and novels.** Nothing is translated on opening, ahead or in the background with it, and a translated EPUB export asks first.
- **Titles in a source's browse grid, and a details page's title, description and tags, can be shown in your language, for manga and novels.**
- **Read aloud speaks a translated chapter in its language.**
- **Settings -> Translation has Reset to defaults in its top bar, which keeps engine keys, addresses, models and your prompts.**
- **Settings -> Translation -> Model picks an AI engine's model from the provider's own list, searchable, with recommended models first.** A new key or model is tested right away.
- **A banner shows how far background translation has got, which Settings -> Translation can hide.**

### Statistics

#### Added

- **Statistics shows your reading speed: time per manga page, and words per minute in novels, read and read aloud.**
- **Statistics' Reading this week card shows your reading time today.**
- **Statistics can open from the Library, Updates and History menus or its own tab, set in Settings -> Appearance -> Statistics shortcut.** As a tab, it leaves the More list.
- **Statistics' cards, their groups and each At a glance figure can be rearranged or hidden with the pencil button in its top bar.**

#### Changed

- **Statistics' Scores card now shows a bar and count for each score you've given, in place of the column chart.**
- **Statistics' Publishing and Tracking status charts now list each status with its count and share.** A tablet or an unfolded foldable also keeps a pie chart above Publishing status.
- **Statistics' library figures now sit in one At a glance grid of labelled icons.**

#### Fixed

- **Statistics no longer crashes after restoring a backup with damaged reading times.**
- **Statistics and its detail screens now show your latest reading when you come back to them, such as after reading a series from one.**
- **Statistics' Reading time period chips now wrap instead of squeezing at the largest text size.**
- **Statistics' Reading time screen now moves to the new day when you come back to it after midnight.**
- **Statistics' Reading time bars can be picked by dragging along the chart, since a month's bars are too thin to tap.**
- **Statistics' Reading time month names follow your language's date order.**
- **Statistics' Reading time and Most read lists open faster when they hold series you have since removed from the library.**

### Settings

#### Added

- **More -> About now links to Reikai's Discord server.** The docs site and README link to it too.
- **More -> About now links to Mihon, the app Reikai is built on (from Tsundoku).** Upstream: tsundoku-otaku/tsundoku#442.

#### Changed

- **Settings -> Novel reader now uses the same sections as Settings -> Manga reader, with its page readout and screen options under Display.**
- **About twenty-five settings have clearer names, such as Merge series across sources and Load the next chapter after reading.**

#### Fixed

- **Opening a link, share sheet, file picker or system setting with no app to handle it now says so instead of closing the app (from Mihon).**
- **Picking a storage folder the app can't write to now says so instead of saving it (from Mihon).** Upstream: mihonapp/mihon#3510.
- **Novel find-and-replace rules and code snippets keep what you typed when the screen rotates while you edit them.**
- **Logs you share now name fewer of the series, chapters and links you read.**
- **Typing a novel find-and-replace rule no longer freezes the editor.**
- **Settings -> Advanced -> Clear cookies and Clear WebView data now also sign novel plugins out of their sites.**
- **Settings -> Advanced -> Clear database now also clears the novel History entries you removed, with their reading time.**
- **Settings -> Advanced -> Reset per-series reader settings now resets novels too.**
- **Settings -> Advanced -> Test FlareSolverr now says why the server could not fetch the page, and no longer shows a stale result after the address or sign-in changes.** A source that fails through the server reports the server's reason too.
- **The Incognito switch in the built-in adult source's settings now shows the state set from Browse.**
- **Settings -> Advanced -> Novel web page developer tools now takes effect at once on source, sign-in and novel web pages, after a restart too.** It used to wait until a novel was next opened.
- **TalkBack now says which novel font is selected and whether a novel find-and-replace rule or code snippet is on.**
- **TalkBack now names the show and hide password button in sign-in dialogs.**
- **More -> About -> Open source licenses now credits the high quality renderer's library.**
- **The app lock now waits as long as you set even when the clock changes (from Mihon).** Upstream: mihon 1f889493d.
- **Typing in a filter, category or settings text field no longer makes the cursor jump (from Mihon).** Upstream: mihon db0da613d.
- **Counts in messages now read right, such as "1 file deleted" (from Mihon).** Upstream: mihon 1ca3404bd.

### Browse

#### Added

- **Update all in Browse -> Extensions now starts with the extensions with the most series in your library, keeps going when you leave the screen, says how many are left and about how long, and can be cancelled.** A banner shows its progress too, which Settings -> Browse and sources can hide.
- **Light-novel plugins that fall back to a hidden browser page now load chapters from sites that check visitors first (partly from LNReader).** Downloads read them the same way, and a site that refuses the page shows an error, not an empty chapter. Upstream: LNReader/lnreader#2128.
- **Adding a repo at a plain http:// address now warns that anyone on your network can change what it serves.**
- **Light-novel plugin filters that take a list of typed words, such as tags, now show in the filter sheet and suggest tags as you type where the plugin offers them (from LNReader).** Upstream: LNReader/lnreader#2137, LNReader/lnreader#2098, LNReader/lnreader#2147.
- **A light-novel plugin repo can now give its own name, website and icon for the Repos screen.** Browse -> Extensions shows the name too. The repo publishes them in a `repo.json` beside its plugin list.
- **A light-novel plugin's page now has Clear cookies in its ⋮ menu and its own Incognito mode switch, as an extension's page does.**
- **The Repos screen now shows a store's own icon when the store provides one (from Mihon).** Upstream: mihonapp/mihon#4368.
- **The duplicate warning now also spots a series by its other titles and by the tracker entry its source names (from Mihon).**
- **Settings -> Browse -> Highest content rating for extensions tells extensions that ask how far to go (from Mihon).** Raising it asks for your screen lock.

#### Changed

- **An extension you trusted by hand now stays trusted through its updates while the same key signs them.** A new signing key asks again.
- **Browse checks the extension version before installation, including apps that list several sources (from Mihon).** Upstream: mihon 33e2bf674.
- **Extension settings now use the app's own look (from Mihon).** Upstream: mihon ced89e3ae.
- **Uninstalling a private extension or a light-novel plugin now asks in a prompt showing its icon and name, from its own page too (partly from Mihon).** Upstream: mihon 994a09539.
- **Browse -> Filter now lists manga and novel languages and sources in one order, switched-off ones last.**
- **Novel screens open sooner after a restart when many novel plugins are installed.**

#### Fixed

- **An enhanced manga source's all-languages and 17 other language versions now show their own titles and descriptions, and the all-languages one is no longer treated as an adult gallery.**
- **Failed website checks now close the browser view and warn you if WebView needs updating (from Komikku and Mihon).**
- **A website check no longer closes the app while Android's WebView is being updated.**
- **A manga source that times out while you browse, read or download now shows an error instead of loading forever.**
- **More manga covers and page previews load when the site changes its image server (from TachiyomiSY).**
- **A broken extension can no longer close the app when you open page previews (from Komikku).**
- **Backing up favorites to a site now stops if your login has expired (from TachiyomiSY).**
- **When an enhanced source's gallery tags fail to load, its refresh still updates the details and chapters instead of failing.**
- **Novel plugin sources whose sites block in-app browsers now load instead of failing with HTTP 403.** FlareSolverr could not help with these.
- **Novel plugins can now report a redirect to an app store as unavailable content instead of asking for a captcha (from LNReader).**
- **A light-novel plugin that two of your repos offer now installs at its newest version, from Browse -> Extensions and when a backup is restored.** Before, whichever repo you added first decided.
- **Cancelling an extension update no longer lets it install anyway, whether its store listing was still loading or its install was just starting.**
- **Adding several titles to your library at once now adds the rest when one fails, and says how many failed.**
- **A long-press add to library that hits an error now says it failed instead of closing the app.**
- **Browse -> Extensions now says so when the extension language list fails to load (from Mihon).**
- **Pages from a site FlareSolverr answers for now load side by side instead of one at a time.** Chapters and downloads from such a site were taking minutes.
- **WebView now accepts third-party cookies, so sites that need them, such as embedded logins or captchas, can load (from Mihon).** Upstream: mihonapp/mihon#4372.
- **Fewer sites tell WebView apart from Chrome and block it or show extra checks (from Mihon).** Upstream: mihonapp/mihon#4372.
- **On a device without a working WebView, site checks now go to your FlareSolverr server when one is set up.**
- **Sources from a few extensions that were missing from the language filter and migration now show there (from Mihon).** Upstream: mihon 1c8c1a932.
- **Novel plugin sources that ask their servers for compressed replies now load.**
- **Extension repos whose certificate fingerprints use uppercase letters or separators now match the same signing certificate.**
- **Adding or refreshing a repo whose index keeps pointing to another index, or back to itself, now fails with an error instead of fetching forever.**
- **A repo whose index lists no extensions now says so on the Repos screen, instead of showing a null pointer error.**
- **A light-novel plugin can no longer reach another plugin's settings or site sign-in by loading code under that plugin's id.**
- **A page from a site behind a Cloudflare check no longer fails when its first try in the background web view drops but the retry gets through.**
- **A library manga refreshed while it shows in Browse no longer has its new status or details undone.**
- **Serbian and Serbo-Croatian sources now show the Serbian flag instead of the Croatian one.**
- **Failed light-novel plugin requests are no longer logged with their search terms or tokens.**
- **A shared link from an extension whose addresses carry the series title now opens the series when only one of your enabled sources finds it.**
- **Light-novel plugins that exchange binary data with their site load novels and chapters again.**
- **Tracker updates, forms, searches and logins that FlareSolverr can't send now go through the app's own browser.** A tracker update is no longer reported saved when it was not, and forms no longer go out over plain http.
- **A light-novel plugin's restored settings now take effect on its next request without restarting the app.**
- **While a light-novel plugin repo is down, Extensions keeps listing the plugin updates that repo offered earlier since the app opened.**
- **One broken item no longer fails a whole light-novel plugin listing or chapter list.** A nameless chapter is named by its place, as in LNReader.
- **A novel chapter a plugin returns empty now shows the empty-chapter error, not the word "null".**
- **Light-novel plugins that name their own text encoding show every character of titles and chapters.**
- **A novel from a plugin whose page count is unreadable now loads its details and chapters.**
- **Light-novel plugin links with a stray % or non-UTF-8 escapes no longer fail the page.**
- **After a light-novel plugin call times out, the next one no longer waits on it or reports its error.**
- **A light-novel plugin load cut off by a timeout or a closed screen no longer keeps running in the background.**
- **Updating a light-novel plugin while plugins load no longer leaves the old version running.**
- **A light-novel plugin no longer goes missing when the phone loses power right after you install or update it.**
- **The light-novel plugin update check is no longer skipped after restoring a backup from another device.**
- **A site that redirects you to a Cloudflare-protected one is now checked once instead of again on each request, through WebView or FlareSolverr.**
- **Passing a novel plugin's Cloudflare check from Extensions or the plugin's page now unblocks the plugin.**
- **Novel sources on a widely used site theme now list their chapters through FlareSolverr when a strict Cloudflare check blocks them.**
- **FlareSolverr keeps its session again after being unreachable when the app first used it.** It had stayed slower until the app restarted.
- **A novel plugin's own cookies now reach FlareSolverr along with the ones the site set.**
- **Cookies a FlareSolverr server hands back now keep the lifetime the site gave them.** They had been kept only as long as the cookie store keeps session cookies.
- **A page FlareSolverr fetches that shows a block of JSON among its text is no longer replaced by that JSON.**
- **Light-novel plugins now send the device's browser identity again after it fails to load once, instead of a generic one until the app restarts.**
- **On older WebView versions, Solve interactive Cloudflare challenges now ticks a box Cloudflare shows again within seconds of the last tick.**
- **A novel site's sign-in captured in the browser just after the app was restored is no longer lost.**
- **IReader novel extensions built for newer IReader versions no longer fail every search and listing with an access error.** Older extensions keep working too.
- **Returning to Extensions after adding a repo no longer flashes No repos yet before the list loads.**
- **An extension repo you just added no longer loses its extensions to a slower check finishing after it.**
- **A novel plugin that keeps failing to load no longer holds up every novel screen.** It is retried at most once a minute, and Retry or Re-check extensions still retries it at once.
- **An enhanced source installed in its all-languages version now follows that version's description settings and lists alternative titles in every language.** It had read details as English and judged a series finished by its English chapters only.
- **Requests that reach a site through WebView to get past Cloudflare no longer fail when several sites load at once.**
- **A signed-in request that a Cloudflare-protected site redirects elsewhere is now followed through WebView too.**
- **Requests waiting on a Cloudflare check that could not be passed now fail together instead of each trying it again in turn (from Komikku).** A library update from such a site no longer stalls for minutes.
- **On older WebView versions, a failed Cloudflare check is no longer sometimes taken for a passed one (from Komikku).**
- **An extension repo whose address starts serving a different repo now says so on its card, instead of its extensions silently stopping updating (from Komikku).**
- **A paged light-novel plugin's later pages now report a site that is down instead of showing an empty page.**
- **Back now closes the search on the Browse Sources tab, as it does on Extensions.**
- **A catalogue opened from a feed's saved search keeps the search after Android closes the app in the background.**
- **A saved search's chip stays lit after opening a series from its results and coming back.**
- **A saved search saved or deleted just before leaving the catalogue is no longer lost.**
- **An enhanced source's Follows list no longer shows Open in WebView and Help buttons that do nothing.**
- **An enhanced source's Follows list says the source is not installed, instead of loading forever.**
- **Random in a source's filter sheet, while choosing what to migrate to, opens a catalogue that still picks the target.** Follows is hidden there, since it cannot pick one.
- **An extension whose language Android cannot name now shows the language as written in Extensions, instead of a blank.**
- **Screen readers now announce the Discord button on a repo's details as Open Discord.**
- **Applying filters after clearing the search box no longer brings the old search text back (from Mihon).** Upstream: mihonapp/mihon#4244.
- **Global search results now show up to three lines of a title, as Mihon's do.**
- **Open in WebView on a source's listing now opens the later page a Cloudflare check blocked, so solving it lets the listing load.**
- **Light-novel plugins that use LNReader's new error helpers load again instead of failing (from LNReader).** Upstream: LNReader/lnreader#2139.
- **Clearing a site's Cloudflare clearance now also works when its http address redirects to https.**
- **A source's language in the Browse lists stays readable at a large text size.** Badges that do not fit beside it go below.
- **A site opened with a desktop or tablet user agent no longer still learns it is on a phone (from Mihon).** Upstream: mihonapp/mihon#4482.
- **Related series no longer keep loading for up to two minutes when a source doesn't answer.** What was already found stays.
- **Changing the sources or the tab right after a new global search no longer shows the last search's results.**
- **A light-novel plugin update you cancel part way no longer leaves the new plugin with its old styling.**
- **Importing your follows again no longer counts series already in your library as added.**

### Updates & History

#### Fixed

- **Bulk actions in Updates and History now close the selection as you tap them, so a second tap no longer runs them twice.**
- **A merged series' source you removed from the library now shows its own rows in Updates, History and Recents instead of folding into the series.**
- **Adding a series to the library from Updates or History now says so when the add fails.**
- **Clear history and the selection actions in Updates and History now finish even if you leave the tab straight away.** Missing local chapters and delayed saves from the reader or Read aloud can no longer bring back cleared activity.
- **A novel's newest chapters now sit at the top of Updates, as a manga's do.** Before, a batch of new chapters listed oldest first.
- **The library update notification no longer names an adult title that should be hidden when it joins an update already running.**
- **Tapping a notification, or sharing a link to Reikai, now works the first time after Android closed the app in the background.**
- **Upcoming now shows a merged series once, and uses the titles and covers you changed in Edit info.**
- **Local manga chapters in Updates and History now count as downloaded, with no Download button that did nothing.**
- **Home-screen update widgets now show the cover set in Edit info and redraw straight away after a cover edit or a merge.**
- **After a long press drops a collapsed group from a selection in Updates or History, the next long press selects only the row pressed.**
- **The update notification for an adult gallery now shows its current title when the update renamed it.**

### Migration

#### Added

- **Preview chapter matches before moving or copying a series, including chapters the old source removed.** Reikai shows counts for the lists it can check.
- **Migration searches a series' alternative titles when its title finds nothing, and can carry its Custom entry info to the new source.** The single-entry search lists the titles as chips.

#### Changed

- **Moving a series now marks only the chapters that match as read, no longer every chapter below the last one you read.** Use Mark previous as read on the new series if you want the rest.

#### Fixed

- **Stopping a migration just after an entry moves no longer marks it Failed or leaves the new entry out of its categories.**
- **Moving a series can keep your read marks even when the new translation uses different chapter titles.** When the lists agree on numbering, several copies can share a read mark.
- **Moving a series now matches chapters with the same full name first, so a prologue no longer trades its read mark or bookmark with chapter 1.** Some sources count the prologue as chapter 1.
- **Moving or copying a series keeps bookmarks and hidden chapters on clear individual matches.** Reikai can use the old source's saved language even after you uninstall it.
- **A migration that cannot read or carry an entry's tracker links or reading history now shows that entry as failed, so Retry can finish it.**
- **A migration whose database write fails now shows as failed instead of reporting success.**
- **Moving manga no longer searches one series forever, or stops partway through the list, when a source times out (from Anikku).**
- **The Copy and Migrate buttons in the migration list no longer sit under the navigation bar.**
- **Tapping a migration target twice while browsing a source no longer closes the migration list too.**
- **The migration list now closes when a refused manual pick was the last row left to settle.**
- **A novel migration target still being saved when the screen rotates now returns to the migration list.**
- **Migration rows show a source's language when more than one language is enabled, for manga and novels.**
- **The migrate search now lists the sources that found something above the ones that found nothing.**
- **Coming back to the migration favorites list from a series no longer shows the loading spinner again.**
- **Notes and reader settings you change while a migration list is open now move to the new source, on manga and novels.**
- **A migration that fails or is cancelled no longer moves the old series' reading time in Statistics.** For manga and novels alike.

### Backup & restore

#### Added

- **You can restore your library from a private copy Reikai saves before major database changes, excluding downloads.** Choose 1, 7 or 30 days in Settings -> Advanced -> Database recovery.
- **Restore backup now shows how many series are new and how many are already on this device, and how many categories are new, before you restore.**
- **Restore backup can keep the categories of series already in your library.** Tick Keep current categories; left off, the backup's categories apply as in Mihon.
- **A restore now keeps a report of what each part of it did and which series failed, reopened from Settings -> Data and storage -> Last restore report.** It follows the restore while it runs and is still there after the app closes.
- **With series merging on, the restore report can list series the restore added that look like ones already in your library from another source.** Each pair opens either copy; merging them is up to you.
- **Restore backup now takes an LNReader backup's library novels, with their read chapters, bookmarks, progress, history and categories, but not its local novels or downloaded chapters.**

#### Changed

- **One unusual chapter, such as an unavailable one or one whose number you corrected, no longer keeps the rest of its series from restoring when the source has changed its links.**
- **Restoring a backup keeps progress and history with the right chapter even when a source reuses a link.** Last restore report shows how many conflicts Reikai left unresolved.
- **Restoring an older backup respects chapters you marked unread and bookmarks or number corrections you cleared.** This includes read marks and bookmarks on missing local files.
- **Restoring a backup onto a series already in your library keeps your own edits.** The backup fills in missing titles, covers, details, local volume names, notes, order and Loose files settings.
- **Creating a backup makes fewer database reads, which helps most on a large library.**

#### Fixed

- **Restoring a Yōkai backup no longer leaves most of its manga out.** Before, most of them failed to restore and the restore could stop partway.
- **Create backup keeps the options you picked when Android closes Reikai behind the file picker (from Komikku).** So do the library list export, the translated pages export and a cover you pick.
- **Exporting the library list can replace an earlier export, leaves none of it behind, and says so when it fails (from Komikku).**
- **Saving a page or cover over a bigger one with the same name no longer leaves part of the old picture in the file (from Anikku).**
- **Automatic backups made within the same minute now have distinct names down to the second (from Mihon).** Upstream: mihonapp/mihon#4403.
- **Merged series in a TachiyomiSY or Komikku backup now restore as merged series in your library.** Before, each came back broken with its sources hidden, and their saved gallery details were lost.
- **A backup with App settings now carries the reader fonts you imported or downloaded, so a restore finds them.** Before, the font setting came back and the reader fell back to the default face.
- **Trusting dozens of a backup's extension repos no longer closes the app when you tap Restore.**
- **Restoring a backup from a current Mihon or TachiyomiSY no longer doubles its Kitsu scores.**
- **A restore now puts series back in a category shared by manga and novels, even beside a same-named category for one library.**
- **A restore the system stops partway now finishes when it runs again, even if the backup file can no longer be opened.** The restore reads its own copy of the file you pick.
- **Restoring a backup made before 0.4.0 no longer swaps a novel category's Downloaded and Tracker score sorts.**
- **Restoring an older backup from Mihon or a fork now brings its extension repos back.**
- **Restoring a backup with App settings no longer turns off Per-category sort while your categories keep their own sorts.**
- **A restore now puts novel categories back in their place among your manga categories.** Before, a novel category sat below every manga category it was above.
- **Unticking Extension stores on the Restore screen now keeps the backup's repos off your device.** The repos to trust are no longer offered then.
- **A Mihon backup's categories no longer restore with their own sorts wrong because of an old display setting.**
- **A backup now records extensions that are installed but not trusted or hidden, so a restore can name them.**
- **A backup made with Extension stores on and App settings off now carries your light-novel plugins and their repos.** They follow the same option as the extension apps.
- **The missing-sources list before a restore names a novel source this device has seen, instead of showing its id.**
- **A novel's edited author, artist, description, genres or status in a backup from Reikai 0.1 or 0.2 now survives the next refresh after a restore.**
- **After a restore, a decimal manga chapter such as 10.1 that its source lists again now keeps its read and bookmark state.**
- **A chapter you hid now stays hidden after a restore, even if its site changed its link since the backup.**

### Tracking

#### Changed

- **Track progress on chapters published in parts or combined into one release.** You can confirm the parts or range in the duplicate editor.
- **Syncing progress from a manga server now marks only the matching chapter read in Reikai.** If the server reports chapter 12, skipped chapters 1 through 11 stay unread.
- **Searching a tracker for a series not yet tracked there now starts from the title the details page shows, Edit info included.**
- **Kitsu and Hikka now ask for the time as well as the day when you set a start or finish date (from Mihon).** Upstream: mihon 1a9550a5f.
- **Marking a manga or novel Completed on a tracker now fills in a missing finish date (from Mihon).** Upstream: mihon 4bd2bfa62.
- **Adding a tracker now goes straight to the right entry when the source gives its ID (from Mihon).** It searches by title otherwise.

#### Fixed

- **Tracker start and finish dates no longer shift by a day when your time zone changes (from Mihon).** Most dates saved in another time zone move back to their own day when you update.
- **Chapters read offline are now dated the day you read them on your trackers, not the day they were sent (from Mihon).** Upstream: mihon ff6a4a8b6.
- **Adding a tracker to a manga or novel you have already finished now dates the finish by your last read (from Mihon).** Upstream: mihon 2f782b7d4.
- **The tracker date picker no longer offers tomorrow or leaves out today in some time zones (from Mihon).** Upstream: mihon 8aae4668f.
- **Dates you removed on MyAnimeList no longer come back with the next update (from Mihon).** Upstream: mihon 3a328e079.
- **With Share trackers across merged sources off, each source's own tracker follows that source's chapter numbers again.** Marking chapters of several sources read tells each its own.
- **Marking a chapter read on a merged series tells the Komga, Kavita or Suwayomi server it came from, whichever source's page you opened.** With two of them merged, each hears of its own chapters.
- **Unmerging a series no longer links your Komga, Kavita or Suwayomi entry to its other sources, which could send the server their chapter numbers.** Links an older version left there are ignored.
- **Logging in to Shikimori works again (from Mihon).** Upstream: mihonapp/mihon#4429.
- **Updating a series on the Hikka tracker no longer wipes the note and the volumes read you set there (from Mihon).** Upstream: mihon 45554ecb3.
- **With "Never move progress back" off, NovelUpdates now follows a chapter you read again.** Looking back at how a chapter ended, or marking an older one read by hand, leaves it where it is.
- **The NovelUpdates bookmark now moves to the last part you read when a chapter is released in parts.**
- **Syncing a later chapter to Suwayomi with server deletion enabled now leaves skipped downloads alone.**
- **Changing a tracker's status, score or dates no longer sends an older reading progress back to the tracker.**
- **Opening the score picker on a CMK score like 7.5, or a MangaBaka score between your rating steps, and tapping OK no longer changes it.**
- **Adding a series to your MangaUpdates wish list no longer counts chapter 1 as read (from Mihon).** Upstream: mihon 5d37d5bea.
- **Kavita tracking now tries to log in again after a failed login, without restarting the app (from Mihon).** Upstream: mihon 26358d517.
- **CMK tracking keeps fractional scores when you sync progress (from Mihon).** Upstream: mihonapp/mihon#4404.
- **Large Kitsu syncs now pace requests to avoid rate limits (from Mihon).** Upstream: mihonapp/mihon#4405.
- **Self-hosted tracking recognizes additional server slots and uses your current Komga address and sign-in (from Mihon).** Upstream: mihonapp/mihon#4314 and mihonapp/mihon#4419.
- **A change to a manga or novel's tracker is no longer undone by a refresh or a chapter update running at the same time.** Removing a tracker then holds too.
- **Tracking a manga or novel you have already finished now leaves it completed on the tracker.** The start date sent right after it used to set it back to reading.
- **Removing a series from the tracker's own list as well now holds when a refresh is under way.**
- **Progress waiting to be sent to a tracker is kept when an earlier chapter is sent first, on manga and novels.**
- **Setting a tracker's chapter yourself, or marking chapters unread, is no longer undone by later progress still waiting to be sent.** On manga and novels.
- **Switching a manga or novel to another title on a tracker no longer sends it the progress waiting for the old one.** Picking the same title again keeps it.
- **Marking a chapter unread right after reading it now stops a tracker update that has not been sent yet, on manga and novels.** Once the tracker has it, set the chapter back in the tracking sheet.
- **Logging in to MyAnimeList, MangaBaka, the MDList tracker or the Comick tracker now completes when Android closes Reikai while you sign in (partly from Komikku).** A sign-in link opened with no sign-in in progress no longer signs you out.
- **Confirming the tracker's chapter picker without moving it no longer rounds progress like 12.5 down to 12.**
- **Tapping a self-hosted server tracker whose server can't be reached now says why instead of reporting no match.**
- **The warning before a tracker replaces its list entry now stays up when the screen rotates.**
- **An open manga or novel page now follows Settings -> Tracking -> Share trackers across merged sources as soon as you change it.**
- **Marking a chapter read with tracker updates set to Ask no longer asks to update a tracker you have logged out of, on manga and novels.**
- **Progress waiting to be sent to a tracker is no longer dropped when Reikai fails to look up the tracked series, on manga and novels.**
- **Progress still waiting for your trackers is tried again when you open the app, even after earlier tries gave up.**
- **Trackers are no longer told a manga or novel chapter is read when Reikai failed to save it as read.** Its download is kept too, and finishing the chapter again retries.
- **A tracker's start date before 1970 is no longer replaced when you set the first chapter read.**
- **The tracker sheet opens without a delay (from Mihon).** Upstream: mihon f0c8ccac1.
- **MangaBaka tracking shows the total chapters of finished and cancelled series, and adds a series to the list you chose there (from Mihon).** Upstream: mihon cc65d22f1 and mihonapp/mihon#4434.

### Other

- Updated AndroidX, Coil, Compose, Conscrypt, Firebase, the image decoder, jsoup, Kotlin, kotlinx.serialization, Lifecycle, Metro, Okio and the WebGPU manga viewer (from Mihon).
- Updated Esperanto, Filipino, German, Korean, Traditional Chinese and Turkish translations (from Mihon). Upstream: mihonapp/mihon#4395.
- The launcher icon is now drawn as vector shapes instead of a set of images per screen density.
- Moved navigation to Navigation 3, the library Mihon now uses (from Mihon). Upstream: mihonapp/mihon#3984.
- The default user agent now follows the installed WebView's Chrome version (from Mihon). Upstream: mihonapp/mihon#4224.
- The novel reader writes its reading position less often near the end of a chapter.
- Updated the network library used by IReader novel extensions (from IReader).

## [0.5.2]

### Highlights

A fix release, mostly about not losing things. A restore now skips a damaged series instead of
stopping, a failed automatic backup no longer costs you an older one, and local manga keep their
chapters when a folder can't be read in full. Downloads are checked again before they are deleted
after reading, and a migrated manga brings its author, description and genres along.

Updates no longer hides other series when one re-lists hundreds of chapters, and names in Browse ->
Sources are no longer cut short by their tags. Both readers also get fixes for saved positions and
History.

Changes marked (from Mihon) or (from Komikku) come from those projects.

### Local files

#### Fixed

- **A local manga whose folder can't be read in full, such as on a removed SD card, no longer loses its chapters and read progress when the library updates.** The update fails for that series instead.

### Library

#### Fixed

- **A series whose chapter names hold a # no longer fails to refresh (from Mihon).** Upstream: mihonapp/mihon#4107.
- **Preferred sources no longer crashes after the same source is added twice.**
- **The library's Lewd filter no longer hides series tagged Young Adult or Adult Cast.** Adult notifications stop blanking them too.
- **Stopping a gallery update now really stops it, with no false failure notice.**
- **Grouping novels by tracking status now follows a tracker login or logout at once.**
- **Library search's score= now finds a series whose tracker scores average to the typed score at one decimal.** A mean of 7.67 is found by score=7.7.

### Details

#### Fixed

- **Removing a manga from the library, or setting a series' update interval or bookmarking its chapters, is now saved even if you leave the page straight away.**
- **Two quick chapter sort or filter picks no longer undo each other.**
- **Undoing a corrected manga chapter number brings back the source's own number again after the series' details refresh.**
- **Tapping a cover in its full view now closes it with the high quality renderer on.**
- **Share and Open in WebView on a series page now open only web addresses, so a light-novel source can no longer hand another app one of Reikai's own files.**

### Merged series

#### Fixed

- **In a merged series, a chapter that one source supplies no longer shows as missing when a filter or hide takes its row away.** The reader's chapter warning follows the same rule.
- **One merged series whose chapter list fails to rebuild no longer keeps every other merged series from updating.**
- **Removing a merged source from the library while merging is off now leaves the other sources their tracker.** Turning merging back on used to show the series with none.

### Downloads

#### Fixed

- **Manga pages from sources that encrypt their images no longer download damaged when a slow or dropped connection cuts a page off.** Chapters already damaged need downloading again.
- **A manga chapter downloaded or deleted through one of two sources sharing a download folder now shows on the other after the app restarts (from Komikku).**
- **Chapters downloaded as CBZ now keep their pages in reading order inside the archive, so other comic apps read them in order (from Mihon).** Upstream: mihonapp/mihon#4208.
- **Chapters deleted after reading are now checked again when the reader closes, so one you bookmarked, marked unread or keep by its category stays downloaded, in manga and novels.** So does one whose read mark could not be saved.
- **Deleting chapters after reading no longer removes an unread copy from a source in incognito, in merged manga and novels.**
- **Two download folders of one series are no longer merged from an incomplete file listing, which could delete chapters.**
- **Reordering or sorting the download queue now retries failed novel chapters, as it already did for manga.**
- **Re-reading a manga chapter now downloads ahead from the chapters after it instead of your earliest unread ones (from Komikku).**

### Reader

#### Fixed

- **A manga no longer reopens on the wrong page after the next page or the next chapter failed to load.**
- **Reading time for a manga chapter you leave with Next, Previous or the chapter list now counts toward that chapter, and the chapter goes into History.**
- **Novel chapters in Arabic and other right-to-left languages now start at the right with their punctuation in place, whatever the app's language.** Text alignment set to Left now means where a paragraph starts.
- **Next and Previous now stay in order after reopening a chapter from an excluded scan group.**
- **In incognito, changing the manga reader's reading mode or rotation no longer sends you back to the page you opened at.**
- **With Mark duplicate read chapter as read on, reading a manga chapter's other copy no longer marks it unread or updates trackers twice.**
- **Tapping a novel's text in Native text mode with Select text by long press on no longer moves the page.**
- **With Mark duplicate read chapter as read on and Resume reading position off, picking the other copy of a chapter you just finished from the reader's chapter list now opens it at its first page.**
- **Download ahead no longer downloads merged manga chapters you marked read while reading.**
- **A page preview in a merged manga now opens the page you tapped.**
- **Tapping a new-chapter notification for a merged series that is already open now shows that source's chapters.**
- **A novel chapter's own page code no longer breaks progress saving in WebView mode.**
- **Novel chapters whose pictures load lazily no longer pause for three seconds on opening in WebView mode.**
- **With Run scripts a chapter embeds on, a merged novel's next chapter no longer runs its scripts with another source's sign-in.**
- **A novel read aloud in the background no longer reopens a paragraph early after the reader closes.**
- **Skipping a paragraph in read aloud while the next chapter opens no longer loads that chapter twice.**
- **Values typed in the readers' settings and the chapter number dialog now accept Arabic digits.**

### Updates & History

#### Fixed

- **Updates and the update widgets no longer lose other series when one re-lists hundreds of chapters at once.** They now load whole days, so the oldest day shown is never cut short. [unseensnick/Reikai#132](https://github.com/unseensnick/Reikai/issues/132)
- **Removing a row from History now sticks even if you leave the tab straight away.**

### Browse & sources

#### Added

- **Settings -> Browse and sources can now shrink the Latest button on Browse -> Sources rows to a clock icon, leaving more room for names.** It replaces the switch that hid the button, and hiding it is still a choice.

#### Changed

- **When Browse -> Sources lists novel sources of more than one format, each row now names the format (JS, APK or IReader) before the language.** A narrow screen cuts the language first.
- **A light-novel plugin repo hosted on Forgejo or Gitea now shows the repo's name instead of the server's address, and its website link opens the repo.**

#### Fixed

- **Names in Browse -> Sources are no longer cut to a few letters by the Manga, Novels, Mixed and 18+ tags, which now sit on the line below.** [unseensnick/Reikai#135](https://github.com/unseensnick/Reikai/issues/135)
- **Manga extensions that run a site's JavaScript now work instead of failing (thanks [@UnTamed-Fury](https://github.com/UnTamed-Fury)).** [unseensnick/Reikai#130](https://github.com/unseensnick/Reikai/pull/130)
- **The Browse badge and new extension update notices no longer count an update for the extension the built-in adult sources replace.**
- **A source's sign-in is no longer sent to another site when a request is redirected there and meets a Cloudflare check.**
- **Once a multi-select add to library has started saving, leaving Browse, search, the feed or follows no longer stops it partway.**
- **Browse -> Extensions, tracker search and Upcoming no longer close the app when two of their rows match (from Mihon).** Upstream: mihon e373188ca.
- **Opening a shared link that a manga extension fails to read no longer crashes, and the app goes on to look for it elsewhere.**
- **A FlareSolverr reply with an unusable User-Agent no longer crashes the app on that site's later requests.**
- **Batch add no longer crashes partway through some imports.**
- **With the Legacy installer, Update all now shows one install prompt at a time instead of opening one per extension at once.** Prompts also wait until Reikai is open, instead of being dropped while it is in the background.
- **Clear cookies in WebView and on an extension's page now also removes a site's Cloudflare pass.** Some sites store it in a way the old removal missed.
- **An IReader novel extension whose site answers a search form with a redirect now reaches the results instead of an empty page.**
- **Extensions from a repository added while the app starts are trusted right away, not after a restart.**
- **Galleries from a self-hosted archive server running a newer server version load their details again (from Komikku).**
- **Covers and chapter images from novel plugin sources whose addresses leave out https: now load.**
- **A repo that serves an oversized index now fails with an error instead of closing the app, unless it is fetched through FlareSolverr.**
- **Open in WebView now sends a source's own user agent, keeps its headers on addresses with capital letters, and closes only itself when its page crashes (from Komikku).**
- **An extension install the system could not confirm no longer cuts short the next extension's install in the queue (from Komikku).**
- **The keyboard now closes after a search from a toolbar search box, in the library, Browse, global search and migration (from Komikku).**
- **Saved searches no longer reopen with reset filters after you close the filter sheet without applying.**
- **Browsing or searching a light-novel plugin or IReader source no longer ends in an HTTP 404 error when the site has no more pages.**
- **Coming back to a source's list from the WebView no longer drops the first page of its results, for manga and novels.**
- **A light-novel plugin's saved settings now apply on its next request without restarting the app, except those that change its filters or site address.**
- **Saving a light-novel plugin's settings no longer locks in its defaults, so a plugin update can change them.**
- **A light-novel plugin's paged novel no longer fails to open because one request along the way failed.**
- **Refreshing only a gallery's chapters no longer replaces its saved details (from Komikku).**
- **The private part of a light-novel plugin's address no longer appears in the crash log.**

### Migration

#### Fixed

- **Failed migrations keep the original manga or novel downloads.**
- **Migration no longer deletes an entry's queued downloads through a Delete downloaded option it did not show.**
- **Migration keeps the original in your library, with its downloads, when the new source has no chapters.**
- **Migrating a manga now asks the new source for its author, description, genres and status, instead of leaving Unknown author and No description.** If that request fails the migration still goes ahead, and pulling down to refresh the page fills them in, as it does for one migrated earlier.
- **Migration keeps the destination's note when the original has none.**

### Backup & restore

#### Fixed

- **A restore now skips a damaged series in the backup and restores the rest, listing it in the error log.** Before, it stopped partway with no error log or completion notice.
- **Restoring someone else's backup can no longer weaken your privacy or security settings.** Header redaction, verbose logging, crash reports, analytics, the app lock and hidden notifications only ever restore to the safer choice.
- **Restoring someone else's backup can no longer change where an extension repo you already have installs from.** The repos on your device keep their own address, name and signing key.
- **An automatic backup that fails no longer costs you an older one.** The oldest is now deleted only after the new one is written and checked.
- **A series you add to the library, or a merged source you remove from it, as a backup starts is no longer left out of that backup.**
- **Backups with Source settings now carry the settings of enhanced sources too.** Before, those sources' settings were left out of every backup.
- **A backup with a damaged category, merged series or saved search is now refused before you tap Restore, not after.**
- **A damaged backup file, even one of only zeros, now says it is invalid instead of showing a raw error or restoring nothing.**
- **A restore that runs out of memory now shows an error instead of stopping without a word.**
- **A crafted backup file that unpacks to gigabytes is now refused instead of closing the app.**
- **Restoring App settings no longer forgets the names of novel sources you have uninstalled.** The device's own records are kept and the backup only adds ones it lacks.
- **A paged novel restored over a copy that was never opened now gets its full page list right away.** Before, the page picker showed only the pages its chapters came from until the next refresh.
- **Restoring a backup now fills in a manga chapter's page count when the rest of that chapter already matches the device.** Before, it showed the page you reached without the total until the chapter was opened again.
- **Restoring App settings no longer reshuffles the download queue.**
- **A damaged backup can no longer give a novel chapter progress far above 100%.**
- **A novel whose next update date could not be saved during a restore is now listed in the error log instead of counting as restored.**
- **The restore error log no longer shows the private part of an extension repo's address it could not add.**

### Tracking

#### Fixed

- **Logging in to Kitsu now gets past its Cloudflare check (from Mihon).** Upstream: mihonapp/mihon#4054.
- **Finishing a chapter now updates each tracker once, even when you reach the last page twice before the first update lands (from Mihon).** Upstream: mihonapp/mihon#4306.
- **Kavita tracking no longer crashes Reikai after the Kavita extension is uninstalled.**
- **Kavita tracking no longer fails on a series with a fractional rating (from Mihon).** Upstream: mihonapp/mihon#4200.
- **A cover filled in from the MDList tracker now loads on a series from any source (from Komikku).**
- **Refreshing trackers while a chapter's progress is being sent no longer puts the older progress back in the tracker sheet.**
- **Setting the first chapter read by hand in the tracker sheet now fills in the start date (from Mihon).** Upstream: mihonapp/mihon#3930.
- **NovelUpdates search no longer hides results that the site lists without an id.**
- **Tapping beside the Track button in tracker search no longer picks the result underneath it (from Mihon).** Upstream: mihonapp/mihon#4042.
- **The tracker and update-interval number pickers no longer close the app when they have no rows to show (from Mihon).** Upstream: mihon 0cbc0f171.

## [0.5.1]

### Reader

#### Fixed

- **Long strip with the high quality renderer no longer jumps ahead when you scroll into the next or previous chapter.**
- **Scrolling back up from a chapter now returns to the one you just read, even when Skip read chapters stepped over a read one between them.** Applies to manga and novels.

## [0.5.0]

### Highlights

Novels can be read a page at a time in both rendering modes, turning by tap, swipe or volume key as
manga's do. The manga reader gets the novel reader's extra tap layouts.

Statistics adds charts, a reading streak, reading time over any period, a Most read list and lists of
your library by source, tag and more. Daily reading time is recorded from this version on.

Library search can find series by status, tracker, category and score. Restoring a backup can install
the extensions and plugins it used, from repos you tick. Recently opened novel chapters load from the
chapter cache instead of the source.

Changes marked (from Mihon) come from upstream Mihon, which Reikai is built on.

### Library

#### Added

- **Library search can find series by publishing status, tracker, category and score.** Try `status:completed`, `tracker:anilist`, `category:"Plan to read"` or `score>=8`.

#### Changed

- **Library search and Group by tag find a merged series by a tag any of its sources gives it; in search, tags you set in Edit info replace them.**
- **Manga library updates now check the sources with the most series first, which can make a big update finish sooner (from Mihon).** Upstream: mihon b8070cdc9.
- **Group by source and Group by language now list a merged series under each of its sources and languages, for manga and novels.** A series can appear in several groups, as it already does under Group by tag.

#### Fixed

- **Removing a manga or novel from the library no longer makes its cover reload (from Mihon).** Upstream: mihon a42428284.

### Merged series

#### Fixed

- **Adding a merged series' removed source back from a Related "See all" list keeps the series in its categories.**
- **A gallery version an adult content source swaps into a merged series now keeps the series in one set of categories.**

### Reader

#### Added

- **Novels can be read a page at a time, left to right or right to left, in both rendering modes.** Pages turn by tap, swipe or volume key as manga's do, with a page slider, their own tap layout and auto-scroll.
- **The novel reader can flash the screen after each page turn to clear e-ink ghosting, with settings apart from manga's.**
- **The manga reader offers the novel reader's Top and bottom, Center, Large center and Bottom tap layouts.** With Center, Large center or Bottom, only a tap in the zone opens the menu.
- **With the high quality renderer, the reader's Filters tab can load your own WGSL shader files as image or tile filters (from Mihon).** Upstream: mihonapp/mihon#4146.
- **With the high quality renderer, Controls has a switch to turn off double tap zoom in paged modes (from Mihon).** Upstream: mihonapp/mihon#4146.

#### Changed

- **A recently opened novel chapter now opens from the chapter cache instead of fetching it from the source again.** It is kept in the chapter cache, the same one manga uses, and Clear chapter cache empties it.
- **With the high quality renderer, a failed page or chapter shows a Retry button, a failed page also Open in WebView, and chapter changes look as in the other reading modes (from Mihon).** Upstream: mihonapp/mihon#4146.

#### Fixed

- **A novel chapter with pictures, opened at its start, now shows at once instead of staying blank for up to three seconds (Native text).**
- **A chapter whose own script stalls its loading now frees taps and the menu within six seconds instead of locking them out (WebView mode).**
- **A chapter opened partway no longer flashes another part of itself before settling on your place (WebView mode).**
- **The novel reader menu now also shows Open in WebView, Open in browser and Share on a downloaded chapter whose source is installed, as manga's does.**
- **A chapter that failed to load no longer keeps its Retry box once it loads (Native text).**
- **A tap below the end of the last chapter now reaches the tap zones and the menu (Native text).**
- **A footnote link written as the chapter's own address now jumps to the note in that chapter, in both rendering modes, for chapters not downloaded.** Native text opened the browser, and WebView mode could jump into another chapter.
- **A drag on a novel page now stops counting as a tap at the same distance as in Native text (WebView mode).**
- **Two pictures in one paragraph now each show as their own picture (Native text).**
- **Tapping Retry on a failed picture now dims it while it loads, with text selection on (Native text).**

### Backup & restore

#### Changed

- **Restoring a backup installs its missing extensions and plugins again, from repos you trust on the Restore screen.** A repo the backup brings shows its address and signing key and comes back only if you tick it.
- **Creating a backup is a little faster on a large library.** On a test phone a 25 MB backup took about 7 seconds instead of 8.5.

### Statistics

#### Added

- **New charts show your library's publishing status, tracking status and scores, for manga and novels, and tapping a status beside a chart or a bar in Scores lists those series.** The All, Manga and Novels switch applies to every chart.
- **From this version on, see your reading streak, how long you read by week, month, year or any dates you pick, and when you started each series.** A tracker's start date counts for older series, and older reading still counts toward the total.
- **A Most read card ranks the series you have spent the longest reading, with See all for the full list.**
- **Lists break your library down by source, tag, category, tracker, language, series length and when you started reading, and a tap lists the series behind a row.** They look and sort like your library, and you can narrow them to finished, reading or not started.

#### Changed

- **Statistics cards sit side by side on a tablet or an unfolded phone, grouped into numbers, charts and lists.** A phone keeps one column, with larger numbers on the Titles, Chapters and Trackers cards.

### Tracking

#### Changed

- **Fill from tracker now fills in authors and artists from the Comick tracker too.**

#### Fixed

- **RanobeDB's second sign-in button is now called Log in with WebView, since it opens a page inside Reikai rather than your browser.**
- **Pushing your library to an enhanced source's follows no longer resets a title you already follow there, or deletes its rating.**
- **Backing out of an enhanced source's sign-in while it is still connecting no longer signs you out.**

### App

#### Added

- **A Time format setting under Settings -> Appearance shows times in 12-hour or 24-hour form, or follows the system or the app's language (from Mihon).** Upstream: mihonapp/mihon#4118.
- **Settings -> Advanced has a Redact sensitive headers switch, on by default, that hides cookies and sign-in tokens in verbose logs (from Mihon).** Upstream: mihonapp/mihon#4156.

#### Fixed

- **The More tab's icon now animates when you leave the tab, as the other tabs do (from Mihon).** Upstream: mihon 2ca6961e1.

### Browse & sources

#### Added

- **Three more adult content sources get gallery details, searchable tags, page previews and link import once their extensions are installed (ported from TachiyomiSY).** See the enhanced rows in the built-in sources guide.

#### Changed

- **One adult content source's list view now shows each gallery's artist, uploader, language, rating, page count and age beside a taller cover (ported from TachiyomiSY).**

#### Fixed

- **A manga or novel source that sends an Origin header no longer crashes its page in WebView (from Mihon).** Upstream: mihon 5f63c983d.
- **WebView now sends a source's headers only to that source's own site (from Mihon).** Upstream: mihon a01867dc3.
- **Novel plugin sources that send their own cookies, such as an adult-content switch or a reading token, no longer lose them once the site has stored cookies of its own.**
- **When an adult content source swaps a gallery for another version, its account favorites backup now gets the version that stays in your library.**
- **Passing a Cloudflare check in WebView for a novel plugin source can now let that source load, as it does for manga sources.** WebView now identifies itself to the site the way the source's own requests do.
- **Bangla novel plugin sources are now listed with the Bangla manga sources.**

### Downloads & extensions

#### Changed

- **Settings -> Downloads no longer has Split tall images, since the long strip reader now draws tall pages in strips itself and splitting turned PNG and WebP pages into JPEG (from Mihon).** Upstream: mihon 8b9faa383.

#### Fixed

- **Manga downloads are found again for a source that shares its name with one whose extension is no longer installed (from Mihon).** Upstream: mihon deeb9b258.
- **An extension update that fails to install now keeps the version you had, for manga and novel extensions (from Mihon).** Upstream: mihon cdc7d69c9.
- **The Shizuku installer now recognises Sui as a Shizuku provider (from Mihon).** Upstream: mihonapp/mihon#3785.

### Other

- Added the Vico chart library, which draws the Statistics charts.
- The Feed tab no longer refetches every row while Browse is out of view; a change made meanwhile lands when you return. Ported from TachiyomiSY.
- Updated Firebase to 35.1.0, OkHttp to 5.5.1, AndroidX WebKit to 1.18.0, Conscrypt to 2.8.0, Compose to the 2026.10.01 BOM, Kotest to 6.2.6, Gradle to 9.8.2, kotlinx.serialization to 1.12.0, AboutLibraries to 15.3.0 and the Markdown renderer to 0.46.0, and took the latest translations (from Mihon).
- Moving between the library and a series' details does less on the main thread: each tab's icon is parsed once while the app runs, and a details page maps its chapters off the main thread.
- The novel reader's WebView mode loads the reading font separately instead of inside every chapter page, which made a test chapter's page about a third of its size.

## [0.4.2]

### Library

#### Fixed

- **The library's category tabs show their names again, not only their counts.** Broken since 0.4.0 with Show category tabs on.

## [0.4.1]

### Highlights

A fix release carrying Mihon v0.21.2's fixes, applied to novels too where they fit. The most important
one lets an update from 0.3.2 or earlier finish on a library holding duplicate rows or a damaged
index, where it could fail before. Sites behind Cloudflare also cope better: several requests at
once wait for one challenge, and logins and searches that post to a site get past it.

Changes marked (from Mihon) come from upstream Mihon, which Reikai is built on.

### Reader

#### Fixed

- **With wide-page splitting on, the second half of a split page no longer lands in the wrong chapter (from Mihon).** Upstream: mihon 3156b4a1c.
- **Tapping the long strip reader as it closes no longer crashes the app (from Mihon).** Upstream: mihon c371d6331.

### Browse & sources

#### Fixed

- **Several requests to a Cloudflare-protected site at once now wait for one challenge instead of each opening a WebView (from Mihon).** A request made from inside another one no longer stalls the site either. Upstream: mihonapp/mihon#3858.
- **Logins and searches that post to a Cloudflare-protected site now get past its challenge, and if it can't be cleared, Open in WebView shows the site's home page (partly from Mihon).** Upstream: mihonapp/mihon#3909.
- **Opening the filters of a manga extension or novel plugin with an invalid filter no longer crashes the app (from Mihon).** Upstream: mihon c9e1b6e96.

### Tracking

#### Fixed

- **The start date sent when binding a tracker to a manga or novel is no longer shifted by your time zone, which could move it a day (from Mihon).** Upstream: mihonapp/mihon#4049.
- **Comick tracker progress no longer shows long decimals like 35.019996643066406 (from Mihon).** Upstream: mihonapp/mihon#4090.

### Downloads & extensions

#### Fixed

- **Some manga chapters downloaded before 0.4.0 show as downloaded again (from Mihon).** These are chapters whose name starts with a space or dot, runs long, or names its group with letters outside basic English. Upstream: mihon f0f1e4de5.
- **Installing an extension on a device with no install confirmation screen now fails with a message instead of crashing the app (from Mihon).** Upstream: mihon 2df48e19a.

### Backup & restore

#### Fixed

- **A backup file that was cut short now reads as invalid instead of failing with a raw error (from Mihon).** Leaving the restore screen while it checks a file no longer reports the file as unreadable. Upstream: mihonapp/mihon#3850.

### App

#### Fixed

- **Updating from 0.3.2 or earlier no longer fails when the database holds duplicate manga or novel history, tracking, update-error or merge-group rows, or a damaged index (partly from Mihon).** Upstream: mihon ea2b73ad7.
- **A back gesture on a screen that has already closed no longer crashes the app (from Mihon).** Upstream: mihon 43de88c71.

### Other

- Paging updated to 3.5.3 (from Mihon). Upstream: mihonapp/mihon#4099.

## [0.4.0]

### Highlights

Manga and light novels now share much more of the app. A new All chip shows your whole library as a
single list, a category can hold both kinds, and one search grammar, sort, filter and grouping
covers both. Browse, global search, Extensions, Migrate and the download queue each became one
list too, and Updates and History can merge into one Recents tab, off until you turn it on under
Settings -> Appearance.

Merged series now keep one chapter list in reading order across their sources instead of sorting
them by chapter number, which two sources of one series often disagree on, so reading, bookmarking,
downloading and counting follow the same chapter across sources. Manga chapters pair by number and
novel chapters by title, and the pairing can still miss chapters two sources name very differently.

Migration was rebuilt. Manga and novels share one flow, matches are offered rather than assumed,
failures are named and can be retried, and you choose what carries across at the moment you confirm.

Novels now open in the same reader manga uses, drawn as real text or as a web page, with a font
picker that can search Google Fonts, chapter clean-up rules and find and replace. Light
novels also gained three trackers built for novels, and novel extensions from Tsundoku and IReader
now install beside the LNReader plugins.

Manga pages can be drawn by Mihon's new high quality renderer, switched on under Settings ->
Advanced, bringing dual page view, page transition animations, HDR and a display cutout mode.

Smart update now follows the weekdays or days of the month a series releases on and backs off during
a hiatus, and manga can now be tracked with the Comick tracker (from Mihon).

Changes marked (from Mihon) come from upstream Mihon, which Reikai is built on.

### Before you upgrade

Back up first, under Settings -> Data and storage. Upgrading merges any manga or novel you have twice
from the same source into one, keeping the library copy with your read chapters, history, categories,
tracking, custom cover and downloads.

Your novel library takes on the manga library's sort, filters and grouping, and existing categories
carry over as Manga only or Novels only. Novels open in the shared reader instead of the old novel
reader, and a chapter you have already read opens at its start unless Resume reading position is on.
A backup made by this version restores in 0.3.2 without the details you edited.

Novels an earlier build saved with another novel's title and cover, or wrongly as Completed, stay that
way until you refresh them. Settings -> Advanced -> Repair novel details finds the library novels showing
another novel's title and cover and re-fetches them in one pass; refresh any it misses by hand.

### Library

#### Added

- **A new All chip shows your whole library, manga and novels together, and the Manga and Novels chips now filter it.** One list and one sort, with each series opening in its own reader.
- **Categories can now hold manga, novels or both, picked when you create one, and Edit categories is one list covering them all.** An All / Manga / Novels chip narrows the list, and one drag order covers every category.
- **Library search understands field terms and comparisons on manga and novels, like `author:kubo`, `genre:horror -genre:ecchi`, `unread>5` or `chapter:epilogue`.** Terms combine, so `chapter:finale -genre:horror` does what it reads like.
- **The library's three-dot menu can now refresh tracker data for everything you track in one pass, so sorting and filtering by tracker score use current values.**
- **With categories in manual order, each card on the Edit categories screen now has a menu to move it straight to the top or bottom, under the Manga and Novels chips too.**

#### Changed

- **Upgrading to this version merges any manga or novel you have twice from the same source into one, keeping the library copy with your read chapters, history, categories, tracking, custom cover and downloads (partly from Mihon).** Upstream: mihonapp/mihon#3805.
- **Smart update now follows the weekdays, days of the month or batches a manga or novel releases on, keeps that schedule after an early, late or backdated release, and checks less often during a hiatus (from Mihon).** Chapters dated in the future no longer pull it ahead. Upstream: mihon 292381662, mihon ba4481525.
- **Manga and novels now share one library sort, filter set and grouping, and on upgrade your novel library takes on the manga library's.** Set any of them under either chip and both follow; per-category sorts are untouched.
- **Large manga and novel libraries and Statistics load faster (partly from Mihon).** Upstream: mihon f027de8c2, mihon 179bfaca7, mihon 940272f75, mihonapp/mihon#4071.
- **Library search's `src:` now matches a source's name instead of its id; use `srcid:` for the id, and `id=5` finds an entry by its own id, on manga and novels (partly from Mihon).** Upstream: mihonapp/mihon#3554.
- **Empty categories are now always hidden on every chip, and the "Show empty categories while filtering" option is gone.**
- **Failed manga and novel updates and adult-source update checks are now recorded by default; turn it off with Track update errors under Settings -> Library -> Global update · Manga or · Novels.** The notification opens the list of what failed, or one shared log file when recording is off.
- **The Default category now follows your global library sort instead of keeping a sort of its own.** It is one bucket shared by both libraries, so it cannot be sorted two ways at once.
- **A category you collapse now stays collapsed on both the Manga and Novels chips, and after a restart.** In the novel library it used to spring back open whenever you left.
- **Pulling down to update the Library or Updates now keeps the spinner until the update finishes.** The spinner also shows while a scheduled update runs.
- **Selected cards in Settings -> Library -> Edit categories now use the same highlight as every other selection.**

#### Fixed

- **The app no longer freezes on the Library while light-novel plugins are being set up.** It could hang long enough for Android to offer to close it, most often on a slow or freshly started device.
- **Scrolling the single-list library is smoother in large libraries.**
- **Typing quickly into the Library, Recents or a source's catalogue search no longer scrambles or drops characters.**
- **Backing out of the category picker no longer adds a novel anyway, and a failed add no longer leaves a manga or novel filed under a category it never joined.** Nothing is written until the add completes.
- **Hidden chapters are no longer opened by the library's continue button, a series' Resume button or Recents, or queued by downloads from a library selection, on manga and novels.** A hidden chapter still opens when it is the only one left unread.
- **Searching from another screen, Open random entry, Update category and a second tap on the Library button now act on the library chip you are looking at, not always on manga.**
- **In the single-list view, library actions now act on the category you have scrolled to instead of the first one.** That covers Select all, Select inverse, Update category, Open random entry and the hopper's long-press sort.
- **Bulk actions on selected novels now finish even if you leave the Library mid-action, as manga's do.** That covers marking read, changing categories, downloading and removing.
- **The novel library no longer slows down while you select novels or type in its search.** Search now waits for a short pause first, like the manga library.
- **Novel library sorting now matches manga: ties stay A to Z under a descending sort, fully-read novels sink under the unread sort, and titles order by your device language.**
- **Library badges no longer cover the unread count or squeeze the title, on covers and list rows.** A grouped series with 408 unread could read as "4"; the source icons now give way first.
- **Novels now show their real language code in the library, and keep it after their source is uninstalled.** Polish and Portuguese no longer share one "Po" group, and `language:` search and group by language keep working.
- **A novel whose source is no longer installed now shows the missing-source warning on its library cover and its page, and its page hides downloads, as a manga does.** On a grouped novel's library cover, the uninstalled source keeps its place among the source icons.
- **Library search now finds an entry by the title, author, artist, description or genre you set in Edit info.**
- **A series renamed in Edit info now shows its new title in Update errors, the download queue, notifications, the library export and the reader.**
- **The continue button on a novel in the library now follows that novel's chapter filters, as manga does.** Set to bookmarked or downloaded chapters only, it opened the first unread chapter regardless.
- **Clearing a novel's history now drops it in the library's Last read sort, as it does for manga.** Novels read before history was kept carry their place over on upgrade and from older backups.
- **Every category picker and list, including the Updates, History and Upcoming filters and the lists under Settings -> Library and Settings -> Downloads, now follows your category sort order, on manga and novels.** Adding a series from anywhere and a series' own Edit categories listed them in database order.
- **The library's Set categories action now lists hidden categories, so manga can be moved into one.**
- **Grouping the library by tag or author no longer splits one tag into two groups when sources spell it differently, like Adult and ADULT.**
- **Grouping the library by source now shows real source names on the category tabs, not the raw internal key.**
- **Grouping the library by language now names each language as Browse does, with multi-language sources under Multi.**
- **The library's tracking-status groups now always read in reading-progress order (Reading first, Not tracked last), instead of following your category sort.**
- **Sorting the library by tracker score no longer floats signed-out trackers above your rated entries, and counts a merged series' trackers once.**
- **A new-chapters notification now counts unnumbered chapters in its "and N more".**
- **A novel removed from your library during a library update is no longer checked or announced.**
- **Library update progress no longer reads one percent low.**
- **Long-pressing a second item now selects everything between the two on Edit categories, Update errors, Migrate's per-source list and the Updates Group by series view, where a whole group is included.** On Edit categories, long-press one you have already picked to drop it again.
- **Update errors now hides Migrate when the selection mixes manga and novels.**
- **The library update no longer refetches a finished adult-source series you have read, and the series keeps the description and status its source gives it.**
- **The novel library-update and download category filters now include the Default (uncategorized) group, as manga's do.**
- **Deleting a category now clears it from the library and Updates filters and from your collapsed categories.**
- **Undo in Settings -> Library -> Edit categories now restores only the categories that delete removed, even after a second delete, and a delete now sticks when you go back while the Undo bar is still showing.**
- **Pressing back while selecting on Edit categories or Update errors now clears the selection instead of leaving the screen.**
- **Settings -> Library -> Preferred sources lists the local source again, names each source's language in the order Browse uses, starts right under its tabs, and moves a source on every Up or Down tap, on manga and novels.** An uninstalled source used to swallow the tap.
- **The library filter icon no longer lights up for a custom-interval filter whose update restriction is off.**
- **A category you set back to the global sort now stays that way if the app is closed partway through updating from an older version.**
- **Switching between All, Manga and Novels in the library no longer shows the previous list's count on a category header for a moment.**
- **The library's Lewd filter now covers novels too, counts every entry from an extension marked 18+, and no longer treats a series tagged only Mature as adult, on manga and novels.** Mixed extensions and unrated novel plugins still need an adult tag, and a merged series counts if any of its sources does.
- **With "Show number of items" off, category counts now stay hidden under the Novels chip too, and a library search shows each category's matches in the single-list headers and the Jump to category sheet, as the tabs already did.**
- **Novels whose source has no icon now show a same-site source's icon or the generic source badge, as manga do.**
- **An empty novel library now links to the getting-started guide, as an empty manga library does.**

### Merged series

#### Added

- **Grouping a series across sources can now be turned off, under "Group series across sources" in the library display menu or Settings -> Library.** Off shows each source as its own library entry.
- **The chapter list on a merged series now says which source each chapter came from, on manga and novels.**
- **Drag a source to the top of Manage sources on a series' page to make it lead that merged series.** Reset order returns it to your Preferred sources ranking.

#### Changed

- **Changing a merged series' categories now changes them for every source in the group, so its library card no longer jumps between categories after a refresh.** Merging, adding a source or adding one back keeps the series in its categories, and updating reunites series already split.
- **Adding a series that shares a title with one in your library now asks whether to group them instead of grouping them on its own, unless Settings -> Library -> Suggest grouping same-titled series is off.** It asks from Browse, global search and History, with a separate switch for manga and novels.
- **On a merged series, the library, the series' page and History now open the whole group in the reader, while Updates, a source chip and new-chapter notifications open only that source.**
- **Reading a chapter now marks its duplicates read by default, in the same series and on a merged series' other sources, under Settings -> Library -> Mark duplicate read chapter as read.**
- **Removing a merged series from your library now ticks "All grouped sources" by default.** Untick it to remove only the source shown on the cover.
- **Settings -> Advanced now has one "Clear all merges" action per content type, replacing Clear manual merges and Separate all merged series.** It runs without freezing the screen and finishes if you leave it.

#### Fixed

- **Reading or bookmarking a chapter on a merged series now marks that same chapter on every source, and Skip chapters marked read and the Unread and Bookmarked filters follow it.** A bookmark set before merging also shows in the combined list.
- **A merged series now keeps one chapter sort, filter and display setting on manga and novels, whichever source you open it through.** Changing it from any source changes it for all of them, and the reader and the Continue button follow it.
- **A merged series now shows another source's cover in the library, on its page and in Updates and History when its own source has none or that cover fails to load.** Your own custom cover still comes first.
- **A merged series' chapter list now reads straight down on manga and novels instead of alternating between its sources, and a merged novel no longer lists a chapter twice when one of its sources names it by number only, drops an apostrophe or repeats its title elsewhere.**
- **A merged series' library badge now counts each unread chapter once across all its sources, and the Unread, Started and Bookmarked filters, the sorts, search and the Continue button count the whole group too.**
- **Sorting the library by Latest chapter, Chapter fetch date or Last update now places a merged manga or novel by its newest source, not its leading one.**
- **Marking a merged series read from the library now applies to every source in the group.**
- **A merged series now downloads each chapter once, and when opened as the whole group (library, History, the All list) reads a downloaded copy from any of its sources instead of going online.** Deleting a chapter from the All list removes every source's copy.
- **On a merged novel, downloading from the All chip now downloads the chapters All is showing.**
- **A merged series whose top-ranked source has no chapters now lists its other sources' chapters in full.**
- **Refreshing a merged manga no longer fails every time one of its sources' extensions is uninstalled.** That source is skipped and the rest refresh, as on a merged novel.
- **A merged series now shows one cover in the Updates widget and counts as one title in Statistics, and a chapter that several of its sources bring is announced once in new-chapter notifications instead of once per source.**
- **Merged rows in Updates and History now show and change read, bookmark and download state for every source, and Continue reading from History opens the chapter the library would.** An Updates row's download is its own source's copy, since that is the copy it opens.
- **Selecting a source chip on a merged series now switches the synopsis and tags to it, and Share, Open in WebView, link copies, the assistant's link and manga's download controls follow it.** A chip on a missing extension offers none of them, Migrate moves the selected chip's source, and your custom title stays.
- **A merged series opened through a source that is no longer installed now downloads, opens in WebView and shares through an installed source under All.** Its next update estimate comes from that source too.
- **Downloading or reading a merged series' chapter whose shown source is no longer installed now uses an installed source's copy, on the series page, in the library, in the reader and in History.** A chapter only an uninstalled source has is skipped by downloads, and shows no download button.
- **On a merged series, tapping the cover now shows the selected source's cover, and changing the cover is done under the All chip.** Your library shows the group's cover, so an edit made under one source would have looked like it did nothing.
- **Library search now finds a merged series by any of its sources' names, ids or languages, not only its leading source's.** That includes the search a source chip opens.
- **A merged series' library cover, title and badge now come from the same source its chapter list leads with.**
- **A source you remove from a merged series now leaves it completely: its chapters stop showing there, and it opens on its own from History or Browse.**
- **Opening a title from Browse no longer shows it pre-grouped with same-named titles in your library.**
- **Incognito on one source of a merged series now covers only that source's chapters, whichever source you opened the series from.** A private source's chapters stay out of History and your trackers.
- **A merged manga's scanlator filter now covers the source chip you have selected, or every source under All.**
- **Switching a merged manga's source chip now clears your chapter selection, as novels already did.**
- **Splitting off or removing the source you are viewing no longer leaves the series' page showing another source's chapters.**
- **Migrating away the source whose chip is selected no longer crashes a merged manga's chapter list or leaves a merged novel showing the old source.**
- **The remove dialog's "All grouped sources" count now covers only the sources behind the merged series you selected.**
- **Continuing a merged series from History on another source's copy of a chapter no longer shows that chapter twice in the reader.** The chapters before and after it are the right ones too.
- **Saving Edit info on a merged novel with a source chip selected no longer stores that source's details as your own edits.**
- **A hidden chapter of a merged novel now stays hidden, and skipped by the reader, when its source is not installed.**
- **A merged novel's combined chapter list no longer hides a chapter whose title differs only by a trailing number, or an untitled chapter 0 that only another source lists.**
- **The heart on a merged series' page now removes the source chip you have selected, and under All asks first with "All grouped sources" ticked, on manga and novels.** Before, it always removed the source you opened the page from.
- **Removing a source in Manage sources now offers to delete its downloads once its Undo is gone, as the heart on the series' page does.**
- **Refreshing a merged manga now checks each source's own categories and read chapters before downloading its new chapters, as merged novels do.** Before, every source's new chapters were judged by the first source's.

### Updates & History

#### Added

- **Settings -> Appearance -> Combine Updates and History now merges the two tabs into one Recents tab, off until you turn it on.** Its Grouped and Feed views show what to read next and leave out series you are caught up on, beside History and Updates views.
- **Swiping a new-chapter row in Updates now marks it read, bookmarks it or downloads it, on manga and novels, using your chapter swipe actions under Settings -> Library.**
- **The Updates feed can now be searched by title, like History.**
- **History can now be filtered by category, with its own selection separate from Updates.**
- **The Upcoming calendar can now be filtered by category (from Mihon).** Exclude the categories you don't follow closely and the calendar shows only the rest. Upstream: mihonapp/mihon#3607, mihonapp/mihon#3772.

#### Changed

- **The Updates category filter is now one list covering manga and novels, so the category pick you had there is cleared on upgrade, and a manga-only category now hides novels.**
- **Updates and History now say when your filter is what emptied the list, with a button that opens the filter.**
- **A manga chapter you open after updating now shows the page you reached out of its length, as "Page: 5/38", on Updates and History rows, in the series' chapter list and in the reader's chapter list.** Novels already showed a percentage.

#### Fixed

- **History rows can now be long-pressed for bulk actions and carry a download button, with the chapter, the time and your place in it each on its own line.**
- **Tapping History again now resumes the most recent thing you read on the library chip you are looking at, whatever you have typed in its search.**
- **History and Updates now stay at the top when new rows arrive, if that is where you were.**
- **An empty Updates feed now still shows when the library last updated and can be pulled to refresh (from Mihon).** Upstream: mihonapp/mihon#3790.
- **Moving a series to another category now updates a category-filtered Updates feed straight away.**
- **The combined Updates widget now drops a novel once you have read its new chapters.**
- **The home screen updates widgets now show their empty and locked text instead of nothing (from Mihon).** Upstream: mihon 76b146f3d.
- **With Group by series on, an Updates group you expanded now stays open when the screen rotates.**
- **A new-chapter notification for an adult series that gained a newer version now opens that chapter, and its Mark as read and Download actions work.**
- **Mark as read and Download on a manga or novel new-chapter notification now finish even if Android closes the app right after the tap (partly from Mihon).** Upstream: mihon f921ec07a.
- **A manga chapter that just finished downloading no longer shows as still downloading in Updates (from Mihon).** Upstream: mihon 1e471a414.
- **A series with one new chapter in the Updates Group by series view now reads "1 new chapter".**

### Details

#### Added

- **Holding a series' title, author, artist or source name now offers a library search instead of only copying, and tapping the source name browses that source (partly from Mihon).** Title, author and artist also search all sources; the source name does not on a merged series under All. Upstream: mihonapp/mihon#4002.
- **A series' page now marks a chapter whose number looks out of place and lets you correct any chapter's number, on manga and novels.** Tap the mark for a suggested number, or select one chapter and choose Correct chapter number; a correction survives refreshes and backups.
- **A series' details overflow can now open its download folder, clear its downloaded chapters and open its source's settings.** Each shows only when it applies and follows the source you are viewing on a merged series; clearing leaves your progress, bookmarks and history alone.
- **Related-manga suggestions now label where each one came from, in both the row and the full grid.** The source, the tracker, or the taste reason behind the pick.
- **Settings -> Recommendations -> Related manga placement can now move the related manga row off the details page and into its three-dot menu.**

#### Changed

- **Manga and novel chapter numbers are now read from the whole chapter list, so a volume is no longer taken for the chapter number and a chapter without one is numbered from its neighbours (from Mihon).** Numbers update on the next refresh; ones you corrected stay. Upstream: mihon e42e01049.
- **Removing a manga or novel from your library from its page now asks you to confirm first, including under a merged series' source chip (from Mihon).** A series from an adult source that backs favourites up to your account asks once, with that option included. Upstream: mihonapp/mihon#4073.
- **A manga or novel's page now shows the outline of what it is loading instead of a spinner.**
- **The cover viewer now offers Edit only for series in your library or on local storage, where a custom cover is kept.**
- **Sorting a chapter list "By source" now really follows that source's own listing, on manga and novels.** Pick "By chapter number" for the old order.
- **Settings -> Library -> Behavior -> Hide missing chapter indicators, now one switch each for manga and novels, also hides the missing-chapter count above the chapter list (from Mihon).** Upstream: mihonapp/mihon#4039.

#### Fixed

- **Chapter selection on a manga or novel page now acts only on the chapters your filters show, and extending a range no longer re-adds a chapter you deselected.** Mark previous as read follows your filters too, and range selection works the same on both.
- **Missing chapter warnings no longer invent gaps on a merged series, or count a chapter the series lists elsewhere or that you hid or filtered out, in the chapter list or between chapters in the reader, on manga and novels.** The header counts each missing number once.
- **Refreshing a manga's or novel's chapters no longer fails with the app language set to Arabic or another language with its own digits (from Mihon).** Upstream: mihon 8457fb91e.
- **On tablets, the Resume button on a manga or novel page no longer sits under the taskbar (from Mihon).** Upstream: mihon c279291e2.
- **A series whose site shows a placeholder until its cover loads now keeps its real cover.** A series already stuck on the placeholder takes its cover back from its source's listing.
- **On a manga or novel page, a series with no predicted next update now shows N/A instead of Soon (from Mihon).** Upstream: mihon 44c1e1915.
- **Refreshing a manga no longer blanks its author, artist, description or status when its source sends none.**
- **Refreshing a manga no longer clears the chapters you selected when its new chapters download on their own, as novels already did (from Mihon).** Upstream: mihon a82d27c3a.
- **Removing a novel from the library on its page now offers to delete its downloaded chapters, and removing a novel from anywhere now clears its saved cover, a custom one included, as manga does.**
- **Turning incognito off now closes a novel's page opened from a source, as it already did a manga's.**
- **When two manga chapters share a number, upload date or name, Resume, Continue reading and Download next now pick the one the reader opens next.**
- **The full-screen cover viewer, Save and Share now use the cover URL you set in Edit info.**
- **Reset all in Edit info now also clears a cover you set by hand, on manga and novels.**
- **Pulling down to refresh a novel's page now downloads its cover again, fixing a broken one, as it already did for manga.**
- **A novel's page now shows its artist, copies its link when you long-press WebView, shares through the same titled share sheet and hands its web link to the Android assistant and the recents screen, and keeps Share in its menu, as a manga's does.**
- **Page previews on an adult source's details page no longer go blank over time.** Expired previews now load again while the page is open, and pulling down to refresh reloads them.
- **Tapping a tag on a series from an adult source or an enhanced source now searches that source in its own tag format, so the search finds results.**
- **Removing an adult-source series from your library and your account favorites now keeps it in the library if the account removal fails.** A message says why, so you can try again.
- **The Related row on a manga you don't track no longer shows a light novel's recommendations from AniList, MyAnimeList or MangaUpdates.**
- **Related-manga suggestions no longer shrink while they refresh, or disappear when a refresh fails offline.**
- **A related-manga suggestion already in your library is now dimmed, badged and left out of a bulk Add to library, even when its source lists it under a different link.**
- **A suggestion you add to your library while a manga's page is open now shows as in your library in its Related row, as it does in See all.**
- **Related-manga suggestions now rank more fairly: tracker picks keep up to 12 places in the row, and a series tracked on several services or a title listing a genre twice no longer counts double.**
- **The related-manga Hide dropped, Hide on-hold and Hide plan-to-read filters now work with every manga tracker.**
- **Turning off tracker recommendations or the taste suggestions in Settings -> Recommendations now removes them from a related row you already opened.**
- **Refresh now in Settings -> Recommendations now starts at once and keeps pulling your tracker libraries after you leave the screen.**
- **The full related-manga grid now says when your filters hide every suggestion, with a button to show them.**
- **The full related-manga grid now follows Items per row while open, range-selects only the covers between the two you press when grouped, and counts only titles that reached your library.**
- **Pressing back while selecting in the full related-manga grid now clears the selection instead of closing the grid.**
- **Searching a genre from a novel's page now goes back to its source's catalogue to search that genre, as manga does.** Opened from anywhere else, it searches your library.
- **Set as default in a novel's chapter settings now asks first, and leaves your other library novels' chapter settings as they were unless you apply it to the library, as manga's does.**
- **A novel opened from a source, a search or the feed now shows its synopsis expanded on a phone, as manga does.**
- **A novel showing chapter numbers instead of titles now labels them in your app language on its details page, like manga.**
- **Deleting downloads, saving chapter settings or editing a manga or novel's info now finishes even if you leave the page right away (from Mihon).** Upstream: mihonapp/mihon#4068.

### Reader

#### Added

- **Manga pages can now be drawn by a new high quality renderer, switched on under Settings -> Advanced (from Mihon).** It adds dual pages, transitions, HDR, a cutout mode and more. Upstream: mihonapp/mihon#3388, mihonapp/mihon#3886, mihonapp/mihon#3933, mihonapp/mihon#4023, mihonapp/mihon#4029.
- **The novel reader now reads straight on into the next and previous chapters, which Settings -> Novel reader -> Continuous chapters can switch off.** A marker names each boundary, and Add the next chapter at sets how far in the next one appears, 95% by default.
- **Manga can now auto-scroll, turning pages on a timer or scrolling long strips smoothly, set up under Settings -> Manga reader.** Start it from the Auto-scroll button on the bottom bar or the reader's Controls tab; it waits on a page that is still loading.
- **Settings -> Novel reader now picks its font on its own screen, where you can search Google Fonts or import a file.** Fonts in your list preview themselves, and what you add works in both rendering modes.
- **Settings -> Novel reader can now find and replace text in a chapter before you read it (partly from Tsundoku).** Each rule matches plain text or a pattern, and a sample box shows what it would do before you save it.
- **Novel read-aloud now starts from a Read aloud button on the reader's bar and has a sleep timer, with the time left shown in its notification.** Its floating controls read from the paragraph on screen and step between paragraphs.
- **Novel read-aloud can now highlight the sentence being read instead of the paragraph, in a style and colours you set under Settings -> Novel reader.** With sentences, Next and Previous step by sentence too.
- **A manga or novel chapter that fails to load now offers Retry and Open in WebView, where the manga reader used to close on a brief message.** For a source that takes pages, saving the page there opens the chapter.
- **Both readers' bottom bar buttons can now be put in order as well as picked, under Settings -> Manga reader and Settings -> Novel reader or from Edit bottom bar in the reader's top menu.** Drag a button by its handle; the settings button is always shown.
- **Both readers' bars can now name a chapter by its number, or by number and name, under Settings -> Manga reader, Settings -> Novel reader or the reader's Appearance tab (partly from Tsundoku).** A number the chapter's name already opens with is not shown twice.
- **The reader's top menu can now reload the open chapter where you are, from its downloaded copy or fresh from the source.**
- **Settings -> Novel reader can switch on selecting, copying and sharing text in the novel reader, which costs link taps in native text mode.** Every other gesture keeps working while it is on.
- **Novel chapters in the WebView rendering mode now show the styling their light-novel plugin ships, once the plugin is updated or reinstalled.**
- **Settings -> Manga reader and Settings -> Novel reader can now hide the chapter navigator, which moves the chapter buttons to the ends of the button bar.**
- **Both readers can now put a Scroll to top button on the bottom bar, and the manga reader a Keep screen on button, as the novel reader already could.**
- **Settings -> Novel reader now has a Scroll speed slider for auto-scroll, and novel auto-scroll now moves smoothly at that speed.**

#### Changed

- **Manga chapters from a source now load several pages at once, the whole chapter and then the next one on Wi-Fi, and only the pages near yours off it (from Mihon).** Turn off Settings -> Manga reader -> Load ahead only on Wi-Fi to load whole chapters on mobile data too. Upstream: mihonapp/mihon#2986.
- **The reader's settings button now opens the same sheet for manga and novels, with Reading, Appearance, Controls and Filters tabs, plus Read aloud for novels (partly from Tsundoku).** Manga keeps every setting it had, and a novel gets its own, rendering mode and text selection among them.
- **Reader settings are now two entries, Settings -> Manga reader and Settings -> Novel reader, each holding only that reader's options.**
- **Manhwa, manhua and webtoons now open in webtoon mode by default, which Settings -> Manga reader can switch off.** The genres from Edit info, any source of a merged series or the source's name decide it, so a series nothing marks as long strip keeps your default mode.
- **Novel auto-scroll now pauses while your finger is on the screen.**
- **Novel auto-scroll now starts by itself only when Settings -> Novel reader -> Start auto-scroll when opening a chapter is on, which it is if you had left auto-scroll on.** The bottom bar button and the Controls tab start or stop it without changing that setting.
- **The reader's quick reading-mode and rotation menus now highlight the mode you are reading in.**
- **When the next manga chapter fails to load, the reader now waits 15 seconds before trying it again by itself, as the novel reader does, while Retry still tries at once.**
- **The novel reader's button bar now starts with text size and theme buttons, unless you have already chosen its buttons.**
- **The hardware bitmap threshold, legacy long strip decoding and custom display profile settings are gone from Settings -> Advanced (from Mihon).** Upstream: mihonapp/mihon#3786.

#### Fixed

- **Resuming a manga chapter in the right to left reader no longer sometimes opens the next chapter partway through and saves your progress to it (from Mihon).** Upstream: mihon 51b61a36e.
- **Read chapters no longer vanish from the manga reader's chapter list, and swiping back from a chapter you just finished reaches the previous one, read or not.** Tapping a read chapter in the list opens it.
- **Download ahead in both readers now fetches only the chapters the reader will actually reach next.** It took read chapters on novels, hidden chapters and skipped duplicates on manga, and on a grouped manga the order its sources were stitched in rather than your chapter sort.
- **Skip duplicate chapters now removes duplicates from a novel's chapter list as it does for manga, and no longer folds chapters with no number, like a prologue and an afterword, into one in either reader.**
- **Each chapter you open in the manga reader now starts where you left that chapter, not where you left the one before it.** Most visible right after jumping in from a page preview.
- **Your place in a manga or novel chapter no longer slips back to an earlier page, or goes unsaved when you close the reader right after turning a page (from Mihon).** Upstream: mihonapp/mihon#4068.
- **The manga reader now names the chapter you are actually on while you scroll across a chapter boundary.**
- **Novel read-aloud now carries on from the paragraph it was on when you rotate the screen or change a text setting.**
- **Novel auto-scroll now carries on by itself into the next chapter and after a rotation.**
- **Rotating the screen while a chapter is opening no longer leaves the reader stuck loading (from Mihon).** Upstream: mihonapp/mihon#3686.
- **Tap navigation in the manga reader now works again after a press on a reader button turns into a scroll (from Mihon).** Upstream: mihonapp/mihon#3655.
- **Swiping a chapter in either reader's chapter list now runs your configured swipe action instead of always bookmarking.**
- **Both readers' chapter lists no longer show a download button that does nothing on a chapter whose source is uninstalled.**
- **Novel chapters now follow manga's delete settings: finishing one in the reader no longer deletes it under "After manually marked as read", and one "After reading automatically delete" removes stays downloaded until you leave the reader.**
- **With Downloaded only and Skip duplicate chapters on, both readers now keep the downloaded copy of a chapter instead of skipping that chapter.**
- **Skipping past a novel chapter with Settings -> Novel reader -> Mark chapter read when skipping ahead on now finishes it as reading to the end does, deleting older downloads and marking a merged novel's other copies, without holding up the next chapter.**
- **With Mark chapter read when skipping ahead on (Settings -> Manga reader or Novel reader), a Next that fails to load no longer marks the chapter you are still on as read.**
- **With Mark duplicate read chapter as read on, finishing a manga chapter now also marks a duplicate that was marked unread or fetched after you opened the reader.**
- **A chapter step in the manga reader that fails to load, or has no chapter to go to, no longer sends you back to page 1.**
- **A bookmark or read mark set on a novel chapter just before closing the reader is no longer lost.**
- **Reading time in History is no longer counted twice for one reading session, on manga and novels (from Mihon).** Upstream: mihon 553762fae.
- **On a grouped manga, the reader's Open in browser, Open in WebView and Share now use the site the chapter came from.**
- **Scrolling into the next manga chapter and straight back no longer leaves the bookmark button and Open in WebView acting on the chapter you left.**
- **Retrying a manga page that failed to load, or is stuck loading, now always fetches it again (from Mihon).** Upstream: mihonapp/mihon#2986.
- **Zooming the manga long strip no longer leaves a gap in a resized or split-screen window, or lets you pan out into its side padding (from Mihon).** Upstream: mihonapp/mihon#1721, mihonapp/mihon#4072.
- **The manga long strip no longer stutters between pages, and very tall pages use far less memory (from Mihon).** Upstream: mihon b5856135c.
- **Manga chapters from an excluded scanlator now open from History and Updates (from Mihon).** The reader's chapter list still leaves the excluded scanlator's other chapters out. Upstream: mihon 2b4b8472b.
- **The novel reader's voice list now follows the read-aloud engine you pick.**
- **The novel reader's chapter list now opens quickly on a grouped novel.**
- **The novel reader's vertical chapter navigator now takes its side and height from Settings -> Novel reader, not from the manga reader's settings.**
- **A novel chapter that fails to load no longer shows in History as the one you read last.**
- **Grayscale and inverted colours now also apply in the novel reader, set from its Filters tab beside its own brightness and colour filter.**
- **Theme based on cover now also colours the novel reader's bars from the novel's cover, as it already did for manga.**
- **The novel reader's menu now also hides when you scroll the page, as long-strip manga's does, with its sensitivity under Settings -> Novel reader -> Navigation.**
- **The novel reader now also has the Fullscreen and Show content in cutout area switches, under Settings -> Novel reader and its Appearance tab, both on by default.**

### Light novels

#### Added

- **The previous novel reader is gone: novels now open in the same reader manga uses, drawn as real text or as a web page under Settings -> Novel reader -> Rendering mode (partly from Tsundoku).** A mode change redraws an open chapter where you are.
- **The novel reader now has the manga reader's tap zones plus top and bottom, center and bottom-only layouts, in its Controls tab and Settings -> Novel reader (partly from Tsundoku).** Zones can be inverted and shown on the page, and Tap edges to scroll carries over as Top and bottom.
- **Novel read-aloud now pauses for calls, other apps' audio and unplugged headphones, and answers headset buttons, in every rendering mode.** It resumes by itself only after a short interruption, and never starts over a call.
- **Settings -> Novel reader -> Text display now sets your page margins, paragraph indent up to 10em and paragraph spacing.** Each of the four margins moves on its own, and a page padding you had already set becomes your left and right margins.
- **The novel reader has a new near-black theme, and its page background and text can each be set to any colour from the reader's Appearance tab (partly from Tsundoku).**
- **Settings -> Novel reader can now tidy up a chapter before you read it (partly from Tsundoku).** Hide a heading that just repeats the chapter name, block images and video, split walls of text into paragraphs every 20 to 2000 words, force lowercase, and choose whether a chapter's own styling runs.
- **A novel's details page can now search the text of its downloaded chapters, from its overflow menu (from Tsundoku).** Matches show in context and open the chapter. Upstream: tsundoku-otaku/tsundoku#433.
- **A novel's details page can now count the words in its downloaded chapters and rate how long they run (from Tsundoku).** Upstream: tsundoku-otaku/tsundoku#434.
- **A novel from an IReader extension can now take its details, chapters or a chapter's text from a page you open in its WebView menu (partly from IReader).** Use it for a site that blocks the app.
- **Light novel chapters now show their translation group on the details page and in the reader's chapter list.**
- **Settings -> Novel reader can now set how far into a chapter a novel counts it as read, from 50% to 100% (from Tsundoku).** It stays at 97% until you change it.
- **Settings -> Novel reader can now swap the vertical chapter navigator for a horizontal slider above the bar's buttons.**
- **The novel web page reader can now add your own CSS and JavaScript snippets to every chapter, under Settings -> Novel reader (partly from Tsundoku).** JavaScript snippets restored from a backup come back switched off.
- **Settings -> Novel reader can now show a chapter's raw HTML as text, in either rendering mode (partly from Tsundoku).** It helps tell a source's broken markup apart from a reader problem.
- **Settings -> Advanced has a switch, off by default, that opens every web page in the app to a computer's browser inspector and shows the novel reader's script errors as toasts (partly from Tsundoku).**

#### Changed

- **In the web page rendering mode, embedded frames in a novel chapter are now always stripped, and its scripts and tap handlers too unless Settings -> Novel reader -> Run scripts a chapter embeds is on.**
- **A novel chapter you have already read now opens at its start, like manga, unless Settings -> Novel reader -> Resume reading position is on.**
- **A library novel now keeps its title when its source renames it, unless Settings -> Advanced -> Update library titles to match source is on, as for manga.** With it on, the novel's downloaded chapters move to the new title.
- **Novel text size now goes from 10 to 40, and line spacing from 0.8x to 5x (partly from Tsundoku).**

#### Fixed

- **A light-novel plugin can no longer read or change another plugin's settings or saved site sign-in.**
- **Updating your novel library can no longer save one novel's title and cover onto another, and Settings -> Advanced -> Repair novel details fixes novels it already hit.** It finds the affected novels and re-fetches each from its own source.
- **A read novel chapter no longer comes back unread, or announced and downloaded as new, when its source moves it to another page of the chapter list.** On a novel without pages, a numbered chapter given a new address keeps its read state and bookmark too.
- **A new novel chapter numbered like one you already read now arrives read when the duplicate-chapter setting asks for it, even from another page of the chapter list, and is not announced or downloaded as new.**
- **Novel new-chapter notifications now show the cover and the Reikai icon, name the new chapters with Mark as read and Download, and open the chapter when tapped, which only manga's did.** The summary lists the novels that updated.
- **Updating your novel library now shows how far along it is as a percentage and says when an update is already running, as manga's does.**
- **The novel reader, resuming and next-chapter downloads now follow the order you sorted a novel's chapter list into.**
- **A slow novel source can no longer stall global search, browsing or updates for every other source.**
- **Covers and chapter pictures that would not load from some light-novel sources now load, in both rendering modes and in downloads.** The web page mode also reuses the pictures the text mode already downloaded.
- **A light-novel plugin whose pages contain a malformed character now loads them instead of failing, as a browser would.**
- **Time spent reading a novel now keeps counting after you switch away and come back.**
- **Ongoing novels from some light-novel sources no longer show as Completed or get skipped by library updates; refresh an affected novel to correct its saved status.**
- **Light novels a source marks Inactive or Stub now show On hiatus or Licensed instead of Unknown.** A source's Inactive status filter shows up again too.
- **A novel library update no longer undoes a change you make to one of its novels while it runs, such as removing it from the library or editing its notes.**
- **Pulling down to refresh a novel now downloads its new chapters when Download new chapters is on, as it does for manga.**
- **Settings -> Novel reader can now also skip chapters marked read and skip filtered chapters going forward, as the manga reader could, with Skip filtered chapters on by default.** The previous-chapter button still reaches the chapter you just finished.
- **Novels now also show their predicted next release on the details page, and Smart update under Settings -> Library -> Global update · Novels gains Predict next release time, as manga already had.** With it on, a library update skips novels outside their release period.
- **Bulk-deleting downloaded novel chapters now asks you to confirm first, which only manga did.**
- **Opening a downloaded novel chapter no longer freezes the reader while it loads, most of all on chapters with pictures.**
- **A link inside a novel chapter now opens in your browser instead of taking over the reader.** A jump to a footnote inside the chapter still works.
- **Read aloud in a novel no longer skips a very long paragraph.** It reads the whole paragraph, broken at its sentences.
- **A novel chapter its source returns empty now says so and offers a retry, instead of opening as a blank page.**
- **A novel chapter with a certain kind of broken markup no longer turns the rest of the reader page into plain text.**
- **Signing in to a site in WebView now also signs in the light-novel plugins that could not see that login before, once you close the WebView.** The plugin picks it up on its next request.
- **WebView and Share on a light-novel plugin's novel now open the page the plugin names for it.**
- **Adding a novel from its details page now files it in your default novel category, and every novel screen uses manga's category picker, with its Edit categories shortcut.** With no categories yet, the picker offers to make one.
- **Opening, refreshing or updating a novel now says why it failed, as manga does, including a site that is down, No chapters found and a source that is no longer installed.** A site that is down shows its HTTP error when browsing and searching too, for plugins and IReader extensions.
- **A light-novel source that is no longer installed now shows by its name instead of its id, marked Not installed in your language.** That covers its catalogue, novel page, reader, merged source switcher, Migrate tab, migration list, download queue, update failures and restore warning and log (not for older backups).
- **A novel's new-chapter notification no longer replaces or dismisses a manga's, a big novel library update keeps its summary and leaves no stray status-bar icon, and tapping the novel summary now opens Updates, as manga's does.**
- **A novel filter that matches nothing no longer says your library is empty.**
- **Hiding chapter titles on a novel no longer changes its chapter order, and sorting its chapters no longer changes how their titles show.** Each keeps the default it was added with until you change it on that novel.
- **Novel chapter dates now hold: a refresh keeps a date the source stops giving, an undated new chapter gets one as on manga, and a date like 12/25/2024 that can only be month-first now reads correctly.** An ambiguous date like 03/04/2024 still reads day-first.
- **A paged novel's page bar now names the same page as the page picker, and volumes list in the source's order.** Before, "Volume 10" sorted ahead of "Volume 2".
- **A page of a paged novel no longer counts a chapter as missing when another page holds it, at the page's edges or inside it.** A chapter no page holds is still marked.
- **A paged novel's chapters no longer mix across pages when you read on, mark earlier chapters read or download the next ones, once the novel has been refreshed.** A library update refreshes it too.
- **Novel chapter names no longer repeat the novel's title in front.**
- **Light novel names in Browse and search results no longer show raw codes like &amp;.** Before, these codes showed in result rows until the novel was opened.
- **A light novel's title is no longer replaced by a source's "No Title Found" or "Untitled" placeholder.**
- **Downloading a selection of novel chapters no longer fetches the ones already downloaded again.**
- **Novel updates set to Wi-Fi only no longer run on mobile data on Android 8.**
- **Smart update under Settings -> Library -> Global update · Novels now lists its options in the same order as the manga one.**
- **Clear database now also removes novels that aren't in your library, which it previously skipped.** Novel sources get their own rows, and the keep-read toggle protects novels with reading progress, like manga.
- **A novel's chapter list now also sorts alphabetically, which only manga offered, and a newly picked sort starts ascending, as on manga.**
- **Settings -> Novel reader -> Default rotation now also offers Reverse portrait, which only the manga reader had.**

### Browse & sources

#### Added

- **Browse can now show a Feed tab, turned on under Settings -> Browse and sources -> Show Feed tab, with up to twenty rows of covers, one per source or saved search, that you can drag into order (partly from TachiyomiSY and Komikku).** A long press removes a row.
- **Any source's filters can now be saved as a named search and re-applied from a chip while you browse that source (partly from TachiyomiSY and Komikku).** Long-press the chip to delete the search.
- **A manga or novel link shared into Reikai now opens that series when an installed source serves its site, and anything else shared or searched from another app searches manga and novels across all your sources.**
- **Sites that block the app but let its built-in browser in now load without a FlareSolverr server.**
- **Settings -> Advanced -> Solve interactive Cloudflare challenges ticks the verification box for you instead of giving up, and a second switch lets background library updates do the same.**
- **Pick several covers across the Feed's rows and add them to your library together, manga and light novels in one batch.** Each is filed into its own categories.
- **Browse -> Sources now has a search box that filters the list by source name, extension name or id.** Separate terms with commas to match any of them.
- **Long-press a source in Browse -> Sources to turn incognito mode on for it, light-novel sources included, or for its whole extension on a manga source.**
- **A FlareSolverr server behind a password now works over https or on your own network: sign in under Settings -> Advanced -> FlareSolverr sign-in.**
- **Tapping a title or chapter link to a supported manga site now opens it in Reikai and adds the series to your library (from Komikku).** It needs the site's extension and Enable delegated sources on; without them the link opens as before.
- **Source catalogues in Browse now offer the panorama comfortable grid, which shows wide covers whole.**
- **Settings -> Browse and sources can now hide the Latest button on Browse -> Sources rows.** Latest stays one tap away inside each source.
- **Where a list mixes kinds of novel source (Browse, global search, the feed and migration), each one is labelled JS, APK or IReader.**
- **Settings -> Browse and sources -> Enable delegated sources can turn off the tags, sign-in and other extras Reikai adds to a few installed extensions (from Komikku).** It is on by default and needs no restart.

#### Changed

- **Browse -> Sources, Extensions and Migrate now each show manga and light-novel sources in one list, grouped by language, with the chips filtering that list and each row saying which kind it is.** Extensions share one Update all, counting each kind under All, and Migrate's sort covers the whole list.
- **Global search now searches manga and light-novel sources in one run, with All / Manga / Novels tabs, and a selection can add manga and novels to your library together.** Categories are asked for once per kind, since the two libraries keep their own.
- **Settings -> Browse and sources now picks which extensions load by content warning, Safe, Mixed or 18+, instead of one NSFW switch, and your NSFW choice carries over (from Mihon).** It applies without a restart and can skip installed ones. Upstream: mihonapp/mihon#3951, mihonapp/mihon#3952, mihonapp/mihon#3954.
- **The Sources list now keeps one "Last used" source across manga and light novels, and it starts empty after this update until you next open a source.** Opening a source while incognito leaves it unchanged.
- **Rows in Browse -> Sources now show a flag beside the language, the extension name when a source is named differently, and an 18+ or Mixed label on extensions that declare a content warning, which light-novel plugins never do.**
- **Browsing a light-novel source now offers the same toolbar and grid column count as a manga source.** Search, display mode, Select, Open in WebView and the source settings sit in the same places on either.
- **Global search now remembers whether you last searched pinned or all sources, and says when nothing is pinned or nothing was found instead of showing a blank screen.** With nothing pinned it offers to search all sources.
- **Backing out of a source's search now returns to the source's listing instead of leaving the source.**
- **A light-novel source now offers Latest only when it can really list latest, instead of quietly repeating Popular.** About half the plugins cannot.
- **Opening an adult-source series whose older version is already in your library now opens that library copy.**
- **Manga and novel extensions load faster at startup, and refreshing extension repos now updates them all at once (from Mihon).** Upstream: mihon 8066b8dfc, mihonapp/mihon#4071.
- **Extension and source icons are now cached, so lists and library badges show them faster (from Mihon).** Upstream: mihon b15af71b9.

#### Fixed

- **Manga sources that run JavaScript no longer risk closing the app when they start at the same moment as each other or a light-novel plugin.**
- **Some extensions no longer crash the app while searching or browsing (from Mihon).** Upstream: mihonapp/mihon#4027.
- **Global search no longer crashes on a result a source lists twice, leaves a finished source spinning, or searches fewer sources when run just after the app opens (partly from Mihon).** Upstream: mihonapp/mihon#3841.
- **The Cloudflare bypass now gives up in seconds, not half a minute, when a site abandons a challenge, the browser dies, or a challenge needs a person with Solve interactive Cloudflare challenges off, and a dying browser can't take the app down (partly from Mihon).** Upstream: mihonapp/mihon#3842, mihonapp/mihon#3858.
- **Manga sources that work out their pages with JavaScript now show those pages again, where some chapters opened empty or failed to load.**
- **Scrolling to the end of a source's catalogue no longer shows a "No results found" error over the titles already listed.**
- **Browsing a source, searching in Global search, the feed or a migration, or opening a series while offline now says "No Internet connection" instead of a raw host error, on manga and novels.** The manga reader's failed pages say it too.
- **A manga added from Browse, global search, the feed, recommendations, batch add, a shared link or a follows sync now takes your default chapter settings, and adding one again keeps its date added and chapter settings (partly from Mihon).** The last three also use your default category. Upstream: mihon f8fff318b.
- **The Browse sources filter now covers manga and light novels from any chip, with a Manga / Novels switch, and its per-language switches now hide novel sources too, as they did for manga.**
- **Testing FlareSolverr no longer leaves sources looping on a Cloudflare challenge, and resetting your user agent under Settings -> Advanced fixes one that already is.**
- **Open in WebView now opens the page a Cloudflare challenge blocked, on manga and novels, and manga browse reloads by itself when you come back.**
- **Sites FlareSolverr once unblocked load again after turning FlareSolverr off, without restarting the app.**
- **Pages fetched through a FlareSolverr server on your own network or over HTTPS now come back signed in to the site.** Your cookies are never sent to a solver reached in the clear over the internet.
- **Forms a source posts and pages it fetches through FlareSolverr now arrive intact, so a novel plugin's chapter list loads there.**
- **A FlareSolverr server that answers within ninety seconds now gets through, where a reply after one minute used to fail.**
- **Testing FlareSolverr now names what went wrong on the row itself, such as a slow server or one that is still starting.** The server's own words are a tap away and can be copied.
- **Clearing a site's cookies in the WebView now removes the ones it shares with its subdomains, so a failed Cloudflare bypass no longer spoils the next request to that site.**
- **Browse, global search, the feed and migration search now show a novel in your library with your library's cover, including a custom one, as they do for manga.**
- **Adding a light novel from Browse now keeps the cover already loaded instead of downloading it again.**
- **The Hide entries already in library setting now applies to novel sources too.** Browsing keeps loading further pages when everything on a page is already in your library.
- **Adding a manga or novel to your library from Browse, global search or the feed now says so when the add fails, instead of closing as if it worked.**
- **Peeking at a possible duplicate no longer throws away the add you were making.** Long-press opens it, and the same question is waiting when you come back.
- **The duplicate warning when adding a novel now also catches a library novel tracked to the same tracker entry, shows the artist, flags a source that is no longer installed and offers a one-tap Migrate, as manga's already does.** Migrate moves progress, categories, cover and tracking to the new source.
- **Adding a manga no longer flags an unrelated library manga as a duplicate because both are tracked on a tracker that gives no entry id (from Mihon).** Upstream: mihonapp/mihon#4008.
- **Adding a manga or novel with a blank title no longer flags every series in your library as a possible duplicate (from Mihon).** Upstream: mihonapp/mihon#3308.
- **Global search now searches the local source too, whichever languages you have turned on (from Mihon).** Upstream: mihonapp/mihon#3784.
- **A local-source manga now lists its chapters when one of its archives can't be read, instead of failing to list any (from Mihon).** Upstream: mihonapp/mihon#3997.
- **Light-novel sources and plugins now sit under their proper language heading, beside manga sources of that language, and show it as a short code in the migration source picker.**
- **The sources whose details the app enhances, a large mainstream one and several adult ones, now open their settings from the extension list and from their own catalogue (partly from TachiyomiSY and Komikku).**
- **Favorites backup now reaches your account for adult-source series added from Browse, search, batch add or a shared link.**
- **Batch add now counts a series it could not add to your library as failed, not added.**
- **When an adult source replaces a series with a newer version, chapters the new version already had now keep the old version's read state, bookmark and progress.**
- **The large mainstream source the app enhances now uses the language you set as preferred in its settings for follows sync, tracking and sign-in, and follows its extension's description switches.** The final chapter in the description is on by default, as in the extension.
- **Tapping a follows sync action while one is running now says a sync is already running, instead of silently stopping the first partway.**
- **The adult-source favorites backup now runs one at a time and shows its own progress notification instead of saying the library is updating.**
- **Changing the adult-gallery update checker's restrictions now takes effect straight away instead of after the next interval change.** Its restrictions row also hides while the checker is off, as the library's does.
- **Adult-source series show the same star rating in Browse and on their details page.**
- **Light-novel source icons are no longer larger than manga ones in the same list, most noticeably on the Migrate tab.**
- **Two languages whose codes share one name (such as "in" and "id") no longer lose a section in Browse's lists and source filter, on manga and novels.**
- **Settings -> Advanced -> FlareSolverr URL can now be cleared once an address is saved.**
- **Turning off the enhanced gallery view in the adult source settings now switches browse back to the regular layout.**

### Migration

#### Added

- **Manga and novels now migrate through one shared flow, with the same screens, search options and safeguards.** Novels gain Additional keywords, Advanced search mode, Match based on chapter number, Hide entries without a match and Hide entries without newer chapters.
- **Matches are now offered rather than assumed: accept them one at a time, or all at once.** Tapping an accepted match gives it back so you can pick a different target.
- **A migration now names the entries that failed and offers to retry them, and says how many entries moved when it finishes.**
- **Search a target by hand, or browse a whole source, when the suggested match is wrong.** Every source you chose is searched, and one that fails says so instead of looking empty.
- **Check a match before you commit to it: tap a batch row's match or long-press any result to open its page.** Anything already in your library is marked, and a match whose latest chapter is behind the entry's shows by how much, in red.
- **Choose what a migration carries at the moment you confirm it, on both manga and novels.** Only the options the selected entries can actually use are offered.
- **Leave an entry out of a migration, so a source that never answers can't hold up the rest.** Skipping takes it off the list, as does migrating it, so what's left is always what still needs you.

#### Changed

- **Migrating a manga or novel with its chapters now carries your reading history and the page you reached in each chapter.** Its History entries and its place in the library's Last read sort follow it to the new source.
- **Migrating no longer fetches a newly matched target's chapter list twice, once to show its counts and again to migrate onto it.**
- **The migration list now opens faster for manga and novels with long chapter lists (from Mihon).** Upstream: mihonapp/mihon#4071.
- **Single-entry migration search now refuses a match with no chapters before the migrate dialog opens, as the batch list does.**
- **Choosing what a manga migrates to now browses the source the normal way, with chips, filters and your grid layout, as light novels already did.**

#### Fixed

- **Cancelling a migration part-way no longer strands an entry of a merged series outside your library, on manga and novels.**
- **Migrating a novel with "Delete downloaded" now also cancels its queued downloads, so nothing keeps downloading from the old source.**
- **Migrating a novel no longer searches sources or languages you have disabled.**

### Tracking

#### Added

- **Light novels can now be tracked on RanobeDB, NovelList and NovelUpdates, three services built for novels.** Sign in through a browser window, or paste a personal access token on RanobeDB; not all of them keep a score, reading dates or an on-hold state.
- **Every RanobeDB write replaces that series' entry on the site, clearing its custom labels, notes and volume count, and chapter progress is never sent.** Binding a novel asks first, and with Update RanobeDB while you read on, reading that moves its status writes without asking.
- **Manga can now be tracked with the Comick tracker (from Mihon).** Upstream: mihonapp/mihon#4056.
- **Every tracker search except NovelUpdates can now take an id, written as `id:12345`, and a Kitsu search also takes a title's web-address name, written as `id:series-name` (partly from Mihon).** Works on manga and novels alike. Upstream: mihonapp/mihon#3776, mihonapp/mihon#3792.
- **Extensions that sync reading to their own site now hear what you read, add and remove, on manga and novels, once their own tracking setting is on (partly from Tsundoku).** A failed sync shows a message.
- **Migrations are now passed on to extensions that sync reading to their own site, on by default with a switch under Settings -> Tracking.**
- **Novels from the NovelUpdates app or plugin now track on NovelUpdates by themselves while you are signed in, and reading moves your NovelUpdates bookmark to that chapter.** Other sources' chapters move it when their number matches a release; library novels bind in one tap from the tracking dialog.
- **NovelUpdates can follow rereads: turn off Settings -> Tracking -> Never move progress back, or turn on Settings -> Tracking -> Move back on unread to follow chapters you mark unread.**
- **Settings -> Tracking -> Use my own NovelUpdates lists lets each status move a novel to one of your own NovelUpdates reading lists.** Pick the list for each status under Match statuses to lists.
- **Fill from tracker now works for novels with RanobeDB, NovelList and NovelUpdates.** It fills the description, author and genres, plus the artist on RanobeDB and NovelUpdates.
- **Settings -> Tracking has a refresh button on each tracker you sign in to with an account, so a nickname or score format changed on the site reaches Reikai without signing out (partly from Mihon).** Works for the light-novel trackers too. Upstream: mihonapp/mihon#3828.

#### Changed

- **Kitsu scores now use whichever rating scale your Kitsu account is set to: smileys, stars or the 10 point decimal (from Mihon).** Existing scores are converted on upgrade and when restoring an older backup, on manga and novels. Upstream: mihonapp/mihon#3818, mihonapp/mihon#3887.
- **Marking chapters read no longer announces tracker updates, and names any tracker that failed in one message.** A failed update is still retried in the background.
- **MangaUpdates search results now show each entry's rating and creators while you pick one to bind, on manga and novels (from Mihon).** Upstream: mihonapp/mihon#3795.

#### Fixed

- **Reading a chapter you already passed, on this device or another, no longer moves your tracker's progress back, on every tracker for manga and novels.**
- **A tracker set on one source of a merged series now shows, updates and is removed on all of its sources, unless you turn off Settings -> Tracking -> Share trackers across merged sources.** The library's tracking filter, sort and groups follow the group too, and a split or migration leaves each source its own copy.
- **Reading progress queued for a tracker while offline is no longer dropped when the track is refreshed or restored before it is sent, on manga and novels (from Mihon).** Upstream: mihon 9a77baedc.
- **A failed tracker link, update, refresh or Fill from tracker now says why in plain words, such as No Internet connection, Log in to AniList again or No entry found on Kitsu, and a failed novel link no longer crashes the app.** Trackers with public listings still fill while you are signed out.
- **A merged light novel read from another source's chapters, or resumed from History, now updates your trackers with the chapter number its Primary source uses.** Sources that number chapters differently no longer send the wrong chapter.
- **Refreshing, searching or filling from Bangumi, MangaBaka or Hikka while signed out no longer crashes the app.** Signed-out trackers now say to log in again instead of showing raw error text.
- **Searching a tracker again no longer lets the earlier search's late results replace the new ones, on manga and novels (from Mihon).** Upstream: mihonapp/mihon#4071.
- **An expired or revoked AniList sign-in now asks you to sign in again under Settings -> Tracking, instead of failing with an error (partly from Mihon).** Upstream: mihonapp/mihon#3888.
- **AniList tracking now stays under the service's request limit, so a burst of updates is no longer rejected (from Mihon).** Upstream: mihonapp/mihon#3942.
- **Marking a chapter read now updates the tracker status shown on the entry straight away, on manga and novels.**
- **A tracker's start date is now filled in when the first chapter you read is not chapter 1, on manga and novels.** A date already on the tracker is never replaced.
- **Removing a tracker with "Also remove from" now keeps it bound when the service refuses, so you can retry.**
- **Binding or changing the status of a series from your own manga server when you have not started it no longer marks its Chapter 0 read, in Reikai or on the server.**
- **Kitsu tracking restored from an old Yokai backup now refreshes, updates and fills from tracker again, on manga and novels.** It repairs itself the first time it is used.
- **A MyAnimeList my: search now offers only manga on a manga and only light novels on a novel.**
- **Backing out of the category choice when adding a manga from its page no longer binds its server tracker.**
- **Binding a tracker to a novel you have already read now fills in when you started reading, as it does for manga, and on manga and novels a start date no longer comes from history you removed (partly from Mihon).** Upstream: mihon 553762fae.
- **Tapping Tracking on a novel when none of your signed-in trackers cover novels now opens Settings -> Tracking, as it does for manga, instead of an empty sheet.**
- **A MangaBaka score is now saved as the score you pick at every step size, and no longer skews your library's score sort and statistics (from Mihon).** Upstream: mihonapp/mihon#3740.
- **Start and finish dates pulled from MangaBaka no longer land a day early in timezones behind UTC (from Mihon).** Upstream: mihonapp/mihon#3711.
- **A MyAnimeList entry dated with only a year, or a year and month, no longer errors out (from Mihon).** Upstream: mihonapp/mihon#3573.
- **Closing Edit info while Fill from tracker is still loading no longer shows a tracker error.**
- **Fill from tracker no longer adds a genre the manga or novel already has as a tag in different capitals.** The existing tag keeps its spelling.
- **A dropped connection while your MDList login refreshes no longer signs you out.**
- **A tracker no longer renews an expired sign-in twice when several updates reach it at once (from Mihon).** Upstream: mihonapp/mihon#4068.

### Downloads & extensions

#### Added

- **Novels from Tsundoku and IReader extension apps now browse, search, read, download and update like plugin novels, and the apps install and update in Browse -> Extensions like manga extensions (partly from Tsundoku and IReader).** Extensions from IReader's own repo load without a trust prompt.
- **Tap a series in the download queue to see its chapters, cancel one, start one now, move one to the bottom, or read why it failed.** A downloading manga chapter shows its page count.
- **Settings -> Downloads -> Pacing sets the wait between novel chapter downloads, for every source or one at a time, never below what the source asks for.** Manga sources pace themselves.
- **Settings -> Advanced can now leave the hash suffix off downloaded chapter names, for manga and novels (partly from Mihon).** Existing installs keep it on. Upstream: mihonapp/mihon#3966.

#### Changed

- **The download queue is now one list for manga and novels, replacing the Manga and Novels chips, and any series can be dragged above any other.** Each card names the chapter downloading, and a badge shows its type while both are queued.
- **Extensions from a repo with a signing key now install and update only when signed with that key, while a repo with no key, such as a third-party IReader repo, still installs any extension and updates the ones no keyed repo signs (partly from Mihon).** Upstream: mihon 093841105.
- **Browse -> Extensions now names the repo each extension and plugin comes from, and an install that fails says why and offers a retry (partly from Mihon).** When repos with different keys list the same extension, each is shown so either can be installed. Upstream: mihonapp/mihon#3955.
- **Novel downloads left waiting in the queue now wait for Resume when the app opens, as manga's do, though ones cut off by closing the app still resume.**
- **A download waiting for a connection, or for Wi-Fi with Settings -> Downloads -> Only on Wi-Fi on, now shows a Paused notification saying why, with Resume and Cancel all, on manga and novels.** It updates when the connection changes.
- **Queueing many manga chapters for download now starts sooner, most of all in a download folder picked through Android's file picker (from Mihon).** Novels already queued without checking each chapter on disk. Upstream: mihon f02bf5ba7.
- **Manga downloads start a source's next chapter while the last pages of the current one finish (from Mihon).** Novel chapters still download one at a time, paced per source. Upstream: mihon 730e43fd1.
- **Deleting a download by hand now deletes it even in a category under Settings -> Downloads -> Excluded categories, and a novel's now respects Allow deleting bookmarked chapters, as manga's does.** Excluded categories still hold back automatic deletion after reading.
- **Tapping an installed light-novel plugin in Browse -> Extensions now opens its page, with its version, repo, settings, website and an Uninstall that asks first, replacing the row's delete button.** A long press offers removal, under Available both gestures install, and a failed plugin opens the reason.
- **Installed extensions and light-novel plugins that fail to load now appear under Not loaded in Browse -> Extensions (partly from Mihon).** Tap one to see why, copy the error, or uninstall it. Upstream: mihonapp/mihon#3953.
- **An installed extension or novel extension app that fails to load now still gets its updates, under Updates with an update button (partly from Mihon).** An update is often what gets it working again. Upstream: mihon 2d86a70ce.
- **Rows in Browse -> Extensions now read the same for every kind of extension, and a pending update shows the version it brings.**
- **The Repos screen is now one list of cards showing how many extensions or plugins each repo lists, or that it couldn't be reached.** Add repo works out whether an address is an extension store or a novel plugin repo, and turns down one it can't read.
- **Downloaded novel chapters show as downloaded as soon as the app opens.**
- **Novel plugin repos in Browse -> Extensions now refresh when you pull down, rather than each time you come back or install a plugin.**
- **A downloaded manga chapter now records its upload date in its ComicInfo.xml, and the local source reads a chapter's date from it (from Mihon).** Move the folder into the local source later and the date comes with it. Upstream: mihonapp/mihon#3967, mihonapp/mihon#3970.
- **Extension and light-novel plugin rows in Browse -> Extensions now end in plain icon buttons, with why a failed install failed one tap away beside Retry (partly from Mihon).** Upstream: mihon 8972882a3.
- **A manga or novel chapter that is downloading now shows a wavy progress ring, which holds still while the chapter waits in the queue (from Mihon).** Upstream: mihon e562a9b4f.

#### Fixed

- **Updating an extension while others are installing no longer crashes the app (from Mihon).** Upstream: mihon 07b9fb695.
- **An outdated manga extension no longer crashes the app when you browse it or open one of its series (partly from Tsundoku).** It shows an error instead. Upstream: tsundoku-otaku/tsundoku#398.
- **"After reading automatically delete" now also deletes the copies that "Mark duplicate read chapter as read" marked read along with a chapter, on manga and novels (partly from Mihon).** On a merged series that is only the copies paired with the chapter. Upstream: mihonapp/mihon#3030.
- **A queued manga or novel chapter that its source removes is now taken out of the download queue instead of failing there (partly from Mihon).** Upstream: mihonapp/mihon#3845.
- **Manga chapters you downloaded or deleted no longer show the wrong download state after the app starts (from Mihon).** Upstream: mihonapp/mihon#3968.
- **Installing an extension through Shizuku works again (from Mihon).** Upstream: mihonapp/mihon#3630, mihonapp/mihon#3676.
- **Novel downloads queued before a restart are no longer lost when another chapter is queued right after opening the app.**
- **A manga chapter whose download finished just as downloads stopped is no longer downloaded again as a second copy (from Mihon).** Upstream: mihon 611578313.
- **A series retitled by a refresh no longer carries off the downloads of another series with the same name on its source.**
- **Pausing manga or novel downloads from the notification now leaves a paused notification with Resume and Cancel all, and the novel notification gains manga's Pause and Show entry, with a Cancel that cancels the queue instead of pausing it (partly from Mihon).** Upstream: mihonapp/mihon#2791.
- **Paused novel downloads now stay paused when the queue is reordered or sorted, no longer fail the chapter being retried, and carry on when resumed straight away.**
- **A novel chapter that failed to download can now be retried, by Resume or its Retry button in the download queue, and stays queued after a restart, as a manga chapter does.**
- **Manga downloads queued without a connection now start on their own once it returns, as novel downloads do.**
- **A novel chapter that fails while off Wi-Fi with Settings -> Downloads -> Only on Wi-Fi turned on now waits for Wi-Fi instead of retrying over mobile data.**
- **Retrying a failed manga chapter, from the download queue or the reader's chapter list, now puts it back in the queue instead of leaving it failed, even while other chapters are downloading.**
- **Extensions from a store that cannot be reached no longer show as Orphaned or lose their update badges, and Update on one tries the store again and says if it still can't.**
- **Filter in Browse -> Extensions now works on the Novels chip, hiding the plugins and novel extension apps offered in languages you switch off.** It lists every language the repos offer, and the same switches apply to novel sources.
- **Light-novel plugin update badges and the update notice now stay while a plugin repo cannot be reached, including when the app opens offline.**
- **Marking a chapter read with delete-after-read on no longer deletes its download in a category excluded from removal, and a queued novel chapter marked read now leaves the queue (partly from Komikku).**
- **With Downloaded only on, a novel's chapter list and reader now show only downloaded chapters, as manga's do.**
- **Sorting or reordering the download queue no longer brings back a chapter that just finished or drops one just queued.**
- **Download queue counts no longer reset when you reopen the queue, or count a cancelled chapter as downloaded.**
- **A novel chapter cancelled or deleted while it downloads, or whose novel is removed or retitled meanwhile, is no longer saved to disk anyway.**
- **Queueing a novel chapter that is already in the download queue no longer moves it to the end of the queue after a restart.**
- **Deleting a manga's downloads now works after its extension is uninstalled, from Updates or History, when read chapters are auto-deleted, and when it is removed from the library or migrated with downloads deleted, as a novel's does.**
- **A downloaded novel chapter with pictures now keeps the line breaks the source draws, and its pictures show offline even when the source offers several sizes.**
- **Downloading a novel chapter again now refetches a picture that failed before.**
- **A novel chapter download now fails at once with the reason when the device is nearly full or the source returns the chapter empty, as manga does, instead of retrying.**
- **Reading a novel in incognito now downloads the next chapters ahead, as reading manga in incognito does.**
- **Deleting a novel's last downloaded chapter now removes its empty folder, as manga does.**
- **Settings -> Advanced -> Reindex downloads now covers novel downloads too, as does restoring a backup.**
- **A chapter row on the details screen now shows a failed or retried download as it happens, merged series included.**
- **A novel chapter that finishes downloading while the app rechecks its downloads now stays marked as downloaded.**
- **Clearing a download queue paused by a lost connection now stops the downloader and its notification.**
- **Installing, updating, reinstalling or removing a light-novel plugin no longer shows a false error on a second tap or gets undone by a plugin list reload.**
- **Light-novel plugins now stay on the installed version until you update them from Browse -> Extensions, and an update published at a new link now shows there.**
- **Updating several light-novel plugins at once no longer leaves one listed as updatable however often you update it.**
- **An installed light-novel plugin is no longer listed a second time as available to install when a repo offers it at a second address.**
- **Browse -> Extensions now shows its list and clears its search at once, without a short pause.**
- **The light-novel plugin update notice now goes away once no plugin needs updating.**
- **The Browse badge on the home screen now counts novel plugin updates from app launch, as the Extensions tab's own badge does.**
- **Under the All chip in Browse -> Extensions, trusting an extension now works and removing a privately installed one asks first, as under the Manga chip.**
- **Updating a privately installed extension no longer switches it to a shared install (from Mihon).** Upstream: mihonapp/mihon#3614.
- **Removing an extension repo now marks its extensions untrusted straight away, instead of after a restart.**
- **An extension repo you remove while the repos are refreshing no longer comes back (from Mihon).** Upstream: mihon fc5592ff7.
- **Extensions marked Orphaned lose the mark as soon as you add a repo that lists them, rather than after a restart.**
- **An extension or novel source whose icon is blank, missing or fails to load now shows the default icon instead of a broken image or an empty space.**
- **An extension row no longer shows a stray dot before its version after an install is cancelled.**
- **A resumed manga download now shows the right progress instead of restarting from zero (from Mihon).** Upstream: mihonapp/mihon#3616.
- **A manga download error notification now shows its own time and message instead of an earlier warning's (from Mihon).** Upstream: mihonapp/mihon#3341.
- **The More tab's download row now reads Paused while novel downloads are paused, matching the download queue's own Resume button.**
- **The first tap on a download queue sort now sorts ascending.**
- **The Settings -> Downloads note that download-ahead needs the current and next chapter downloaded now sits under Manga, where it is true, instead of Novels.**
- **Manga download badges now notice chapters you delete outside the app.**
- **Manga chapters from a group with "/" in its name now stay found after downloading (from Mihon).** Upstream: mihon a5d584eeb.
- **Pausing and resuming manga downloads no longer leaves duplicate "(1)" pages or failed chapters (from Mihon).** Upstream: mihon 6490c41e6.
- **Pausing, cancelling or reordering manga downloads while they run no longer drops or repeats a chapter (from Mihon).** Upstream: mihonapp/mihon#4068.
- **Cancelling an extension install now stops it, and an extension repository served over http loads again (from Mihon).** Upstream: mihonapp/mihon#4068.

### Backup & restore

#### Changed

- **Restoring a backup no longer installs extension apps or light-novel plugins: the Restore screen lists the ones the backup had that you still need to install.**
- **Details you edit yourself now back up in Komikku and Yōkai's format, so they restore in either app and theirs restore here, but Reikai 0.3.2 and older nightly builds restore a new backup without your edits.** Backups from any earlier Reikai still bring them back.
- **Restoring a backup over a manga or novel you already have now keeps its details unless only the backup ever loaded them, and keeps the earlier date it was added (from Mihon).** Upstream: mihon c67a33f3d.
- **Backups now keep each manga and novel's next expected update, so a restored series is checked when it was due (from Mihon).** Older backups restore as before. Upstream: mihon 292381662.
- **Light-novel plugin settings now back up and restore with Source settings instead of App settings.** Backups made before this update still bring them back with App settings.

#### Fixed

- **Restoring a backup no longer sometimes stops part-way with an error (from TachiyomiSY).**
- **Restoring a backup now brings merged series back exactly as the backup grouped them: unrelated series no longer collapse into one card, and a pair you split stays split.**
- **Restoring a backup no longer changes your extension installer, your FlareSolverr setup or a repo's signing key, or marks any extension trusted.** Your device keeps its own choice for each, so set FlareSolverr up again on a new device.
- **Opening a backup file from a file manager now opens the Restore screen.** It used to close the app straight away.
- **Restoring a backup over a series you already have no longer rewinds it, on manga and novels: chapters keep the further position, and trackers keep your status and score and only move progress forward (partly from Mihon).** Upstream: mihon 4b48a84ec.
- **Restoring a backup now keeps your default category, update categories, category filters and collapsed categories for manga and novels, including Default and Always ask.** A Yōkai backup keeps Default but leaves out its other category choices, since it saves no way to match them.
- **Restoring a backup now turns Settings -> Library -> Per-category settings for sort on only when a manga or light-novel category keeps its own sort, and keeps the per-category sorts of a backup made by Mihon or by Reikai before 0.3.0.** A hidden category, or one reset to the library sort, no longer turns it on.
- **Picking a backup to restore now opens the system file picker on devices where it would not open before (from Mihon).** Upstream: mihonapp/mihon#3948.
- **One bad entry in a restore no longer takes a hundred others down with it, and a backup holding the same series twice under one source now restores (from Mihon).** Only the entry that actually failed is reported. Upstream: mihonapp/mihon#3667.
- **The restore log now names each light novel a restore could not bring back, and logs a failed merged-series or edited-details step while the rest of the restore carries on.**
- **With the read-entries option on, a backup now includes novels you have read but removed from your library, as it does for manga.** That keeps their reading history, including for a novel you migrated to a new source.
- **Settings -> Data and storage -> Library List now also exports your novels, which it previously skipped, and lists a merged series once.**
- **Your own title, author or cover edits on a manga you have read but removed from the library are no longer missing from a backup.**
- **The Categories backup option now covers novel categories both ways: a backup with Library entries off includes them, and a restore with Categories unticked leaves your novels' categories alone.**
- **A backup now keeps the sources you removed from a merged series, so adding one back after restoring on a new device rejoins its series, on manga and novels.**
- **The warning before a restore no longer lists light-novel sources you have installed.**
- **Restoring a backup now schedules automatic light-novel updates, adult-source updates and the tracker library refresh straight away.**
- **Novel reading time you cleared from History now survives a backup and restore, so Stats keeps its total, as for manga.**
- **Restoring a backup that lists a chapter or its history twice now restores it once, adding up the reading time and keeping the latest read, on manga and novels (from Mihon).** Upstream: mihon 6ee529c5a, mihon 553762fae.
- **Restoring a backup now keeps the names of manga and novel sources that are not installed, so the next backup and the restore warning name them (partly from Mihon).** Upstream: mihon 5910a51eb.

### App

#### Added

- **A new Tokyo Night app theme, under Settings -> Appearance (from Mihon).** Upstream: mihonapp/mihon#3502.
- **The app update screen can now skip a version, so Reikai stops offering that release on its own (from Mihon).** On Nightly each build is its own version, so a newer one asks again. Upstream: mihon fc20410ce.
- **A background job that fails to start now shows a notification naming it, instead of failing silently every time it runs.**
- **The What's new screen now shows the Note, Tip, Important, Warning and Caution callouts in release notes.**
- **Settings -> About now links Reikai's website and privacy policy.**
- **Settings -> Advanced -> Open debug menu adds debugging toggles and maintenance tools, such as hiding every cover (from Komikku).**
- **A screen now explains the wait while the app updates its data after an upgrade (from Mihon).** It stays up for at least a second, so a quick update no longer just flashes it. Upstream: mihon fd4f73c90, mihon b454c1b46.

#### Changed

- **Updating the app now happens on the update screen itself, with the download progress on the button (from Mihon).** Tap once more when it finishes to install. Upstream: mihonapp/mihon#3669, mihonapp/mihon#3707.
- **Reikai now checks for app and extension updates every time you open it from cold, and for app updates every 6 hours while it stays open, instead of waiting days between checks (from Mihon).** Upstream: mihonapp/mihon#3658, mihon d58130a5f.
- **Icons across the app, notifications and the bottom bar included, are now drawn in Google's newer Material Symbols style (from Mihon).** A few Reikai-only icons, like the novel reader's text-alignment controls and the star ratings, keep their current look. Upstream: mihonapp/mihon#3873, mihonapp/mihon#4057.
- **A Nightly build's help links now open the Nightly docs at reikai.app.**
- **The pre-release channel is now called Nightly and has a teal icon, so it is easy to tell apart from the stable app (partly from Mihon).** Downloads keep their file names and installs are unaffected. Upstream: mihonapp/mihon#3760.
- **The two source settings screens that sat at the top of Settings now live under Settings -> Browse and sources, with Enable adult sources and Page preview rows.** The two screens are listed in its Source settings group while their sources are on.
- **Recommendations settings now have their own entry in Settings instead of sitting inside Library.**
- **Settings -> Advanced now opens on Debugging and Help headers, with Manage notifications under Background activity.**
- **Settings search now also finds a group of settings by its heading, and what is on the About screen, like the licenses and the update check (partly from Mihon).** About is also sorted into Legal and Links sections. Upstream: mihonapp/mihon#4044.

#### Fixed

- **The app no longer crashes on start on some Samsung devices running Android 9 to 11 (from Mihon).** Upstream: mihon abb126ad2.
- **When WebView stops working, the app now stays open and closes only the page, in WebView, sign-in pages and the novel reader's WebView mode (from Mihon).** Upstream: mihon 649fc83ff.
- **The app update check no longer offers an older release as an update or misses a newer one, and no longer fails on a build with a longer version number.**
- **Moving between screens after Android restored the app in the background no longer risks a crash (from Komikku).**
- **A failure in background work that outlives its screen, such as saving the download index or installing an extension, no longer crashes the app (from Mihon).** It is logged and reported instead. Upstream: mihon f9c5fa901.
- **Hide adult content in notifications now keeps adult titles out of every notification that names a manga or novel, including one from an adult-named source whose extension is not installed.** That covers updates, downloads, backup restores and read aloud.
- **Hide notification content now also covers read aloud and its lock screen, novel downloads and updates, the light-novel plugin update notice and the follows sync.**
- **With Hide adult content in notifications on, manga update notifications no longer come out blank for ordinary series from a source that carries extra metadata.**
- **Statistics' Downloaded figure now includes novel chapters.**
- **Showing the crash screen no longer runs the app's startup work, such as your data migrations, a second time.**
- **With Verbose logging on, logs and crash dumps no longer include your Hikka sign-in token.**
- **A long series title no longer pushes the chapter numbers out of its update notification.**
- **The Reikai icon on a notification is now the same size as the other notification icons.**
- **After rotating the screen or returning to the app, Back in Settings now goes back one screen instead of jumping out to More (from Komikku).**
- **Reikai's notification categories in Android's settings no longer repeat Mihon's names, so novel updates, novel downloads and each background sync can be told apart.**
- **The app stalls less when opening, scrolling the library and leaving screens, with more disk and network work moved off the main thread (from Mihon).** Upstream: mihonapp/mihon#4068.

### Other

- Manga and novels now run on one shared implementation in the library, details, browse, migrate, recents, downloads, reader, backup and restore, library updates and tracking, so a change reaches both. Categories for both now live in one table, and custom novel cover files are renamed once on upgrade.
- Every date in the database is stored as an instant with unknown dates left empty, on manga and novels alike (from Mihon, mihon 44c1e1915).
- The manga reader saves your page once you settle on it instead of on every page turn, by the same rule and delay the novel reader uses; finishing a chapter and pausing the app still save at once (from Mihon, mihonapp/mihon#4071).
- The manga reader works on the stored chapter directly instead of a legacy copy, and a backup's page position out of range is clamped on restore (from Mihon, mihon e21414b22).
- From Mihon: installed extensions are read off the main thread during a cold start (mihonapp/mihon#3788).
- Novel plugin settings load and save off the main thread, and Updates, History and Recents no longer start the novel downloader while they show only manga.
- Opening a source while the app is still starting now waits for the extension list instead of reading a half-built one, for manga and novels (partly from Mihon, mihonapp/mihon#3841, mihonapp/mihon#3869).
- A novel shortcut sent by another app now opens only a light novel already saved in Reikai, as Mihon's manga shortcut does.
- The manga reader no longer drops a page-turn signal or a preloaded chapter when it is busy, and cancelled novel plugin checks, font downloads and update runs stop instead of being logged as failures.
- Browse, global search and the feed no longer re-read every stored novel each time a novel is saved.
- The Migrate tab and its per-source list no longer re-read the whole novel library every time a chapter changes.
- A series' page no longer rebuilds its chapter list when another series updates, redraws only the chapter row that changed, and on a merged manga no longer re-reads every source's chapters each time a download finishes or the queue moves.
- A chapter change that leaves every merged series' counts as they were no longer makes the library rebuild once per count.
- A merged series' download badge no longer re-reads every merged chapter on each chapter change; the library reads only the sources holding downloads, for manga and novels.
- After a library update, a restore or a chapter change, merged series are checked from a list of the ones the change touched instead of by scanning every merged chapter, which took seconds on a large library, for manga and novels.
- The manga library no longer re-reads every merged member's chapters on each chapter change to pick which source a merged series leads on; it reads the count saved when the series was last matched up.
- Deleting many downloaded novel chapters now does its disk, index and saved-queue work once per batch.
- The novel updates feed reads its newest chapters through an index instead of reading and sorting every library chapter on each refresh.
- Checking adult content sources for newer gallery versions finds chapters through an index instead of reading every stored chapter.
- The library reads gallery tags and alt-titles only while a search is active, instead of on every library refresh.
- The updates widgets no longer watch for new chapters while none is placed on the home screen (partly from Mihon, mihonapp/mihon#4071), and the paged manga reader frees the page image it reads to pick an automatic background (from Mihon, mihonapp/mihon#4071).
- The in-app browser, the Cloudflare bypass and the tracker sign-in browser now present one browser identity (from Mihon, mihonapp/mihon#3678), and Shikimori recommendations identify as Reikai like the other Shikimori calls.
- Verbose logs now show the result of requests answered through the Cloudflare bypass.
- Kitsu tracking, the taste profile and Fill from tracker now use only Kitsu's newer API (partly from Mihon, mihonapp/mihon#3792), and Shikimori progress goes through its own update endpoint (from Mihon, mihonapp/mihon#3810).
- The arm64 download is about 30 MB instead of 44 MB, because native libraries are now compressed inside it. The installed app takes a little more space.
- Release builds are smaller, about 0.7 MB off the arm64 download, because unused app code is now removed when they are built (partly from Mihon, mihon 06d612811).
- Twenty-one settings descriptions rewritten shorter and plainer, to match Mihon's.
- Synced from Mihon: Material's adaptive navigation for the bottom bar and tablet side rail (mihonapp/mihon#3834), newer Compose text fields and sliders (mihonapp/mihon#3752), verbose lines kept in the shared crash log (mihonapp/mihon#3682), and Shizuku detected by its permission (mihonapp/mihon#3565).
- Synced from Mihon: refreshed translations (mihonapp/mihon#3563, mihonapp/mihon#3677, mihonapp/mihon#3701, mihonapp/mihon#3938, mihonapp/mihon#3950, mihonapp/mihon#3972, mihonapp/mihon#3987), and dependency and toolchain updates up to Android SDK 37.2.
- Synced from Mihon: settings sliders redraw only their own row while dragged instead of the whole settings screen (mihonapp/mihon#3958), and background jobs are renamed to workers, with work queued before an upgrade still running.
- Synced from Mihon: global search no longer leaves threads behind each time it is opened (mihonapp/mihon#4036).
- Under the hood, synced from Mihon: background work that outlives a screen runs on one app-wide coroutine scope, manga and novels alike (mihon f921ec07a).
- Under the hood, synced from Mihon: screens hold state in AndroidX ViewModels (mihonapp/mihon#3594, mihonapp/mihon#3763), and components are wired together at build time, closing a class of release-only crash (mihonapp/mihon#3608, mihonapp/mihon#3965).
- Under the hood, synced from Mihon: extensions load via the platform class loader (mihonapp/mihon#3874, with its fix for Android before 17 from mihon 6d4ed6cb2), cancelling an extension install no longer goes through a local broadcast (mihonapp/mihon#3226), and dates use kotlinx-datetime (mihonapp/mihon#3001).
- Under the hood, synced from Mihon: category edits write only their column (mihonapp/mihon#3693), the database waits briefly when busy, it uses WAL on every device with one reader instead of four on low-memory ones (mihon 61cd786e7), and tracker internals were tidied up (mihonapp/mihon#3900, mihonapp/mihon#3908).
- The manga and novel libraries read each entry's last read time without joining history to every chapter, so they refresh faster (partly from Mihon, mihon 5df78e305).
- Manga chapter lists and Updates look up queued and downloaded chapters once per list instead of once per chapter, and download progress no longer polls for a chapter's pages (from Mihon, mihon fb8e640d6, mihon 9a6dea804).
- Rows that show the same manga or novel cover at once now share one load and decode of it (partly from Mihon, mihon 1f85a5a8d).
- Screens you return to come back faster: lists and details pages keep their last state while hidden and pause database updates until you return, for manga and novels (partly from Mihon, mihonapp/mihon#3716 through mihonapp/mihon#3762, mihonapp/mihon#4071).
- A download's progress on a manga's page and in Updates now redraws only its ring instead of the whole chapter list, and the description renders once rather than twice when a page opens (from Mihon, mihon ba16158b1).
- Settings search no longer rebuilds its index on every key, and the download and manga and novel library update notifications redraw at most twice a second (partly from Mihon, mihonapp/mihon#4071).

## [0.3.2]

### Changes

- **This release cannot update your current Reikai, so it installs alongside it and you will need to move your library across.** Reikai had been identifying itself to Android as Tachiyomi; it now uses its own identifier, and Android treats that as a different app.

**Moving your library across**

- **Back up first from Settings > Data and storage > Backup and restore > Create backup, ticking "Include sensitive settings" so your tracker logins come with it.** Everything else in the backup is included by default.
- **Install this release, then choose the same storage folder when it asks.** Your downloads, local source files and old backups are all in there, and it finds them again once you point at it.
- **Restore that backup, then uninstall the old Reikai.** Left installed, it will keep offering updates it can no longer install.
- **Covers you set by hand are the one thing a backup cannot bring across.** They live inside the old app and are removed with it, so set those again afterwards.

## [0.3.1]

### Additions

- **Create backup now lets you pick Manga, Novels, and Custom entry info separately.** Back up just one content type (which also makes the file smaller), or leave the custom title/cover edits out.

### Fixes

- **Backing up a large library with chapters enabled works again instead of leaving an empty file.** Restoring one no longer runs out of memory either, and a backup that does fail now reports the error instead of quietly stopping.

## [0.3.0]

### Additions

**Details**

- **Novels now show where chapters are missing, like manga.** A "missing chapters" note appears between chapters when the numbering skips ahead, with a header summary; a Settings > Library toggle hides the inline markers.
- **You can now fully edit a manga or novel's details, including its cover (editor ported from Komikku).** Change the title, author, artist, cover URL, description, tags, and status from the details screen; edits are stored separately (Reset restores the source) and show across your library, updates, and history.
- **Fill a manga or novel's info straight from a bound tracker.** In Edit info, tap Fill from tracker to pull the title, author, artist, cover, description, and genres from a linked tracker (with a picker when more than one is linked).
- **You can now hide individual chapters on a manga, just like novels.** Select chapters and hide them from the list; a "Show hidden chapters" toggle reveals them dimmed so you can unhide, and hidden chapters stay out of bulk downloads and the Resume button.
- **The novel chapter list now has a fast-scroll thumb, like manga.** Drag it down the right edge to jump through a long list of chapters.
- **Long-press a novel's In-library button to edit its categories.** It opens the same category picker manga details already had on long-press.
- **Copy a manga's source name by long-pressing it.** Its title and author already copied on long-press; now the source name does too.
- **You can now switch the related-manga suggestions off completely.** Settings > Library > Recommendations. With it off the details page does none of the searching the suggestions need, so titles open faster on sources that limit how often you can ask them for a page.

**Library & updates**

- **Your novel library can now filter, sort, and group by tracker, matching manga.** Filter novels by each linked tracker, sort by tracker score, and group by tracking status from the library settings sheet.
- **Sort your manga library by download count, the way novels already could.** A new Downloaded option in the library Sort tab orders titles by how many chapters you have downloaded.
- **Adding a novel now warns you when a similar one is already in your library, like manga.** Favoriting a novel from its details screen or your history first flags any matching titles, so you can open the existing one instead of ending up with a duplicate.
- **Refreshing your novel library now shows an "Updating library" confirmation, like manga.** Tapping refresh on the Novels chip shows that message (or "An update is already running" if one is in progress) instead of doing nothing visible.
- **The Updates screen now shows when your novels last updated.** The last-updated line follows the Novels chip, and the All chip shows whichever of manga or novels refreshed more recently.

**Reader**

- **The novel reader can now open the chapter in your browser or share its link.** Both join "Open in WebView" in the reader's overflow menu, matching the manga reader.
- **Choose which buttons sit on the novel reader's bottom bar, like manga.** Add quick auto-scroll, keep-screen-on, and bionic-reading toggles, one-tap theme and text-size pickers, plus web view, browser, and share, from Settings > Reader.
- **Volume keys now scroll the novel reader, and a slider sets how far each press scrolls in novels and long-strip manga.** Turn volume keys on for novels in Settings > Reader (invert optional); paged manga still turns a whole page.
- **The novel reader now shows your reading percentage while you read, like manga's page number.** It sits at the bottom while the toolbars are hidden; turn it off under Settings > Reader.
- **Manhwa, manhua and webtoons can now open in webtoon mode on their own, via the new "Auto webtoon mode" toggle under Settings > Reader (ported from Komikku).** It goes by the series' tags, so if a source never tags one you can add the tag yourself in Edit info; a mode you set on a series always wins.

**Downloads**

- **Manga and novel downloads now show one card per series you can reorder, not a row per chapter.** Cancel or bump a whole series to the top or bottom, and the All view stacks both types in one list.
- **Pause and resume novel downloads, like manga.** The download queue's Pause/Resume button now works for novels (and in the All view one tap drives both manga and novels); a paused queue stays paused across app restarts.
- **Downloading from a novel that isn't in your library now offers to add it, like manga.** Your first download on a browse-opened novel shows an "Add to library?" prompt, asked only once.

**Browse & search**

- **Add many novels to your library at once, the way manga already could.** In a novel source's browse or global search, tap Select, pick several results, and add them all in one step with a single category choice.
- **Novel global search now shows a progress bar while sources are still searching, like manga.** It fills as each source finishes and clears once the search completes.

**Tracking**

- **Track your manga on MangaBaka, a new tracker synced from Mihon (mihonapp/mihon#3047).** Sign in from Settings > Tracking, then bind a title to sync status, progress, score, and dates like the other trackers (Fill from tracker works too).
- **Track your light novels on Shikimori, Hikka, and MangaBaka.** These trackers now search novels directly instead of returning manga, and trackers that can't tell novels apart (Bangumi, MdList) no longer appear in the novel tracking sheet.

### Changes

- **Tag suggestions on the adult sources now cover newer artists, characters and parodies (refreshed from Komikku, komikku-app/komikku@2011491510).** The built-in tag list was refreshed, and gains a "location" namespace.
- **With "Per-category setting for sort" on, the library now uses one global sort that each category can override.** Set the global from the toolbar, override a category from its header, and clear it with "Reset to global sort"; works for manga and novels.
- **Manga and novel options in Settings now sit in separate, clearly labeled sections.** Reader, Downloads, and Library each split into "· Manga" / "· Novels" sections instead of interleaved rows or "(Novel)" suffixes.
- **The novel reader now has its full set of reading and accessibility options.** They sit under Settings > Reader in the Novels section, alongside the manga ones.
- **The novel chapter selection bar now shows only the actions that apply.** Like manga, it hides mark-unread, delete, or mark-previous when your selection doesn't allow them, instead of always showing every icon.
- **The novel details header now shows a status icon, matching manga.** It sits next to the source and flips between Ongoing, Completed, and the rest.
- **Editing a novel's details now requires adding it to your library first, matching manga.** The Edit info action appears on the details screen once the novel is in your library.
- **Novel and grouped covers in the Updates list now open the title's details.** Novel rows did nothing on cover-tap before and grouped rows just expanded; both now open details, while the rest of the row still opens the chapter or expands the group.
- **Pick which reading modes use the vertical chapter navigator, and set its height (synced from Mihon, mihonapp/mihon#3531).** The single long-strip on/off toggle is now a per-mode picker with an adjustable height slider.
- **The novel reader's progress bar is now a full chapter-navigation rail, like manga.** Prev/next skip buttons flank the scroll slider on the reader edge, and its height and side follow the same Reader vertical-navigator setting as manga.
- **A novel source's Filter chip now lights up when a filter or search is active, like manga.** It used to never show as selected, so there was no sign your filters were applied.
- **Novel global search now floats sources with results to the top as they arrive, like manga.** Sources that return nothing, are still loading, or errored sink below the ones with hits, instead of staying in a fixed order.
- **Novel sources now enable and disable the same way as manga.** Disabling a novel source removes it from the Sources list (it no longer stays dimmed in place), and the filter button on the Novels chip opens a new screen listing every novel source so you can turn them back on.
- **A failed novel browse page now keeps its Retry message on screen until you act, like manga.** The error snackbar no longer disappears on its own after a few seconds.
- **Mark a novel's tracking as private while binding it (for trackers that support it), like manga.** The private toggle now appears in the search step, instead of only after the bind.

### Fixes

**Details & chapters**

- **Novel chapters now show their release dates (ported from Tsundoku).** The date from the source's chapter list is read instead of being left blank.
- **Novel titles and chapters no longer show raw HTML codes (ported from Tsundoku).** Escaped text (like an ampersand shown as its HTML code) is decoded, and stray control characters are stripped, which also keeps download folder names clean.
- **Swiping a novel chapter now does what your swipe setting says.** The left and right actions were reversed on novels, so swiping to mark-as-read bookmarked instead.
- **A novel's hidden chapters are no longer pulled into bulk downloads, and the Resume button skips them too.** They're skipped just like the chapter list already hides them.
- **A novel's "Show hidden chapters" menu item now disappears once nothing is hidden.** Unhiding your last hidden chapter used to leave a stale entry in the overflow menu.
- **Related manga suggestions are now relevant.** They were searched one word of the title at a time, so common words like "the" and "in" pulled back whatever those happened to match.
- **A manga's own details and chapters now load before its related suggestions.** On sources that limit how often you can ask them for a page, the suggestions used to compete with the chapter list, so the page you actually opened filled in last.
- **The related manga row no longer jumps while you scroll it.** Cards with a longer title were taller than the rest, so the row resized as they scrolled into view.

**Merged series**

- **Chapters open in the right order on a series you have from more than one source.** Opening a chapter that the combined list had set aside as a duplicate could put it out of sequence, so tapping next or previous went to the wrong chapter.
- **Finishing a novel chapter now marks that chapter read across the novel's other merged sources, like manga.** When "Mark duplicate chapters as read" is on, completing a chapter in a multi-source novel also marks the same-numbered chapters from its other sources read.
- **Marking a merged novel's chapter read or bookmarked now carries across all its sources, like manga.** The change used to touch only the source you tapped, so switching source chips left the same chapter unread or unbookmarked on the others.
- **A merged series no longer lists every chapter twice.** Chapters from a source with rich gallery-style metadata were skipping the cross-source dedup, so the unified "all" view doubled up; they now collapse to one row per chapter like the others.
- **You can now merge two sources tracked on different services.** A manual merge was quietly undone when the two entries were linked to different trackers (say one on AniList, the other on MyAnimeList); it now keeps them merged.
- **On a merged series, a source's rating and "More info" link now show when you view that source.** They were hidden unless the merge happened to be anchored on that source.

**Library & updates**

- **Your manga and novel libraries now each remember their own scroll position.** Switching between them with the Manga/Novels chip no longer carries one view's scroll over to the other.
- **The library's "Jump to category" hopper now opens on your current category and jumps there instantly.** It used to start at the top of the list (leaving the current category off-screen) and animate a slow scroll that stuttered on categories with hundreds of items.
- **Marking a novel chapter read from the Updates list now deletes its download, like manga.** With "delete after read" on, that cleanup ran everywhere except the Updates screen; now it runs there too.
- **Deleting downloaded novel chapters from the Updates screen now asks for confirmation first.** Matching manga, so a mixed manga-and-novel selection can no longer lose the novel files before you confirm.

**Reader**

- **The reader's page slider now updates for each chapter's page count (synced from Mihon, mihonapp/mihon#3549).** It kept the previous chapter's number of steps, so on a longer chapter the slider stopped short of the last page.
- **The reader now skips chapters you've hidden when you tap next or previous.** Reading forward or back no longer lands on a hidden chapter, in both the manga and novel readers, and hidden chapters stay out of the reader's own chapter list.
- **The novel reader's tap-to-hide toolbars, progress saving, and read-aloud now work in release builds.** They ran through an internal bridge that release-build optimization was stripping out, so they only worked in debug builds until now.
- **The reader's bars now hide correctly after you use the page slider (synced from Mihon, mihonapp/mihon#3567).** Tapping to change pages right after dragging the chapter-navigator slider used to leave the top and bottom bars stuck on screen.

**Downloads**

- **Your downloaded novels now survive reinstalling, restoring a backup, or moving storage.** Novel downloads are saved under stable, readable folders (source, title, chapter) and detected from disk, so the app no longer forgets them and re-downloading isn't a silent no-op.
- **Downloading a novel's next chapters no longer stops short when earlier ones are still queued.** The "next N" download actions now skip chapters already waiting in the queue before counting, so you get a full batch, matching manga.
- **A failed novel chapter download now shows a notification instead of failing silently.** Before, the only trace was a queue entry that disappeared when the app restarted.
- **A download whose server can't resume a partial image no longer fails the chapter (synced from Mihon, mihonapp/mihon@4a66b8b5d).** An image request answered with HTTP 416 is now caught and retried from scratch instead of erroring out.

**Novel sources & browsing**

- **Novel sources that space out their own requests no longer get blocked.** Reikai now honors the short waits these sources ask for between requests, so they stop failing partway through browsing or downloading.
- **Novel browse filters that were silently missing now show up.** Some sources' checkbox filter groups never appeared in the filter sheet; they now render alongside the others.
- **Switching a novel source between Popular and Latest no longer keeps your old filters.** The filter draft now resets on the switch, matching manga, instead of silently staying applied to the new listing.
- **Novel global search no longer shows every source spinning before you search.** Source rows with loaders now appear only once a search is actually running, matching manga; a blank query clears the list.
- **Novel browsing no longer stops loading for good after a brief network error.** A failed page now offers a Retry and keeps paging when you scroll on, instead of ending the list.
- **The novel sources list now shows a "Last used" section.** Your most recently opened novel source sits at the top, like the manga sources list.
- **The novel sources list no longer shows a Filter button that had nothing to configure.** It opened the manga-only filter screen.
- **The Extensions filter is now hidden on the Novels chip, where it only opened a manga-only language list.** It did nothing useful for novels.

**Migration**

- **Clearing the search box while picking a novel's migration target no longer strands the row on a spinner.** A blank re-search is ignored (and its accept button disables), so the row's candidates and overflow menu stay reachable.
- **Migrating a novel now keeps its reader and chapter-list settings.** It can also delete the old source's downloaded chapters, matching how manga migration works.

**Tracking, settings & backup**

- **Hikka tracker media types now read cleanly, matching the other trackers (synced from Mihon, mihonapp/mihon#3560).** A type like "one_shot" now shows as "one shot" in tracker search.
- **Searching your settings no longer crashes the app.** Two settings that shared a name (the manga and novel versions of a toggle) could collide in the search results and bring it down.
- **Restoring a backup now warns about missing novel sources and logged-out novel trackers too.** The pre-restore check already flagged these for manga; it now covers novels so you don't silently lose novel data on restore.

### Other

- Novel source browsing now detects the end of the results without a wasted extra fetch, and prefetches the next page so the "load more" footer is accurate about whether more results follow. Ported from Tsundoku.
- The similar-titles carousel no longer spends a request on sources that can't return related titles, and closes the response it does make. Ported from Komikku.
- A novel plugin saved incompletely (an interrupted download) now re-downloads itself on next use instead of staying broken.
- The light-novel plugin runtime now provides Buffer, Blob, Response.arrayBuffer(), fuller response headers, and an X-XSRF-TOKEN header for Laravel-based sources, so plugins that rely on these no longer fail.
- Settings search now scrolls to and highlights the exact matched row (even when two settings in different content-type groups share a name) and indexes the recommendations screen so its options are searchable.
- Formatted the codebase to pass ktlint/spotless, so the formatter runs cleanly and can be enforced going forward.
- The manga and novel History/Updates rows, cover dialog, details screen, and reader bars now render through shared components instead of near-duplicate copies, so a change to one reaches both. Groundwork for the unified content UI.
- The manga and novel browse, global-search, and migration result cells now render through one shared browse cell, so the two catalogues stay identical and can't drift.
- The manga and novel source long-press options dialog (pin, enable/disable) now renders through one shared dialog.
- The manga and novel global search now render through shared components (the per-source result section, the result card row, and the source-filter chips), so the two search screens stay identical; their look is now unified (result card size, section header, and the chip row match).
- The manga and novel notes editors now render through one shared screen, so a change to the notes editor reaches both.
- The manga and novel library Display settings tab now render through one shared composable, so a change to it reaches both.
- The manga and novel "change categories" dialog now share one category-diff helper, so their checked/mixed logic can't drift.
- Enhanced and delegated sources now use the wrapped source's home URL for "Open in WebView", and redundant internal source overrides were dropped. Mirrors Komikku.
- Synced upstream Mihon changes: correct `extensionLib` metadata reading, Hikka tracker hardening, a dropped redundant code-shrink build flag, a zstd proguard keep, aboutLibraries v15, a refreshed set of community translations, and assorted dependency and CI bumps.

## [0.2.1]

### Additions

- **Track your reading on Hikka, a new tracker synced from Mihon (mihonapp/mihon#1386).** Sign in from Settings > Tracking, then bind a title and your progress stays in sync with your Hikka account, just like the other trackers.
- **Settings > Tracking now shows which account you're signed in to (synced from Mihon, mihonapp/mihon#3533).** Each connected tracker displays its username under its name, so it's clear at a glance which account is linked.

### Fixes

- **Turning off "Tracker recommendations" now gives a source-only Related carousel.** The switch previously still showed tracker suggestions for titles you track; now it hides every tracker-derived suggestion (direct recommendations and the taste-based ones), so off leaves only the source's own related titles.
- **Installing several extensions at once no longer freezes the app partway through (ported from Komikku, komikku-app/komikku#1652).** The installer no longer runs under Android's short-service time limit, which could kill it while it waited on the system's install prompts.
- **Canceling one extension install no longer cancels an unrelated one (ported from Komikku, komikku-app/komikku#1649).** The installer now matches a cancel to the right download and won't queue the same extension twice.
- **AniList tracking now shows a clear message when it's down or your login expired (ported from Komikku, komikku-app/komikku#1591).** Instead of a generic failure it surfaces AniList's own error, and points you to re-login when the token has expired.
- **The library's "Jump to category" picker now shows the Default category.** Its row was blank before; it now reads "Default" like the other categories.

## [0.2.0]

### Additions

- **Track your reading with MDList.** Sign in from Settings > Tracking, then bind a title and its follow status and rating stay in sync with your account, the same way the other trackers work.
- **One of the most-used manga sources now shows full details on its entries.** Author, artist, status, description, a star rating with its score, and namespaced tags (demographic, content rating, genres) now come from the source's own data instead of a bare listing.
- **Browse the manga you follow on MDList and add them to your library.** Once you're signed into MDList, tap the new Follows button in that source's Browse filter to see your follows and add them, one or many at once.
- **Add many titles to your library at once.** Tap Select in Browse, global search, or a recommendations "See all" grid to pick several and add them together; long-press still adds one.
- **Sync your MDList library both ways from one screen.** A new settings screen imports every title you follow on MDList into your library, filtered by follow status, and pushes your library titles back to your account as reading.
- **Jump to a random title on one of the most-used manga sources.** Open that source's Browse filter and tap Random for a surprise pick.

### Fixes

- **Cover-based theming now tints a title the first time you open it.** Previously the cover's accent color only appeared after a title was in your library and the app had been reopened; now it shows on first open when browsing, for both manga and novels.
- **The themed app icon now shows the logo instead of a shapeless blob (thanks [@Orifarius](https://github.com/Orifarius)).** With Material You themed icons enabled, the home screen icon keeps the letter and flame detail in your wallpaper's colors.

### Other

- Synced two upstream Mihon fixes: the app no longer crashes when sent to the background (replacing Reikai's earlier local notes-screen workaround), and storage folders served by non-system file providers (some cloud-storage and file-manager apps) work again.

## [0.1.8]

### Changes

- **Recommendations now include MangaUpdates similar titles, not just its community picks.** A title's related-series list pulls from both MangaUpdates buckets.
- **Shikimori tracker search now shows authors, artists and a description.** Looking up a title to track also makes fewer network requests than before.

### Fixes

- **A dropped connection now pauses downloads and picks back up on its own.** Losing network mid-download shows a resumable Paused notification and resumes automatically once you're back online, instead of failing the chapter and freezing on a stuck progress bar.
- **A stuck or failed download no longer holds up the ones you queue next.** Adding chapters while a failed download sits in the queue starts them right away instead of staying paused until you manually resume.
- **Cloudflare-protected sources that rely on FlareSolverr respond faster instead of hanging.** Once the in-app browser can't clear a site's challenge, browsing it, opening a title, and loading chapters hand off to FlareSolverr straight away instead of re-waiting 30 seconds on each request.
- **Shikimori recommendations work again after the site's domain change.** They were still pointed at the old address, so they had stopped showing up.
- **The notes editor no longer crashes when you background the app or select text.** Editing a title's notes is stable again.
- **Restored downloads appear right after a backup restore.** The download state no longer waits for an app restart to catch up.

## [0.1.7]

### Fixes

- **Chapters now open again on sources that run their own JavaScript.** Some sources decode their page list with an in-app JavaScript engine; a missing engine class made those chapters fail to open, and it is restored.
- **Uninstalling a light-novel source works right after installing it.** The trash button used to do nothing until you closed and reopened the app.

### Other

- Synced upstream Mihon changes: dependency and tooling updates, the Shikimori tracker's new domain, and compatibility fixes for a newer XML library and Material components.

## [0.1.6]

### Additions

- **Import adult galleries from a link.** Share or open a supported adult-source gallery link and pick Reikai to add it straight to your library, landing on its details page with chapters ready.
- **Batch add galleries from the More menu (once adult sources are enabled).** It takes a pile of pasted gallery URLs, or a visited-galleries export, and imports them one by one with a live progress list.
- **More adult sources are now built in, no extension to install.** They browse, read, and import directly once adult sources are enabled, including one that previously needed an extension that no longer works.
- **Adult-source browse shows a rating, category, page count and more on each result.** Browsing the built-in adult sources now lays out each result's rating, category, page count, language, uploader and date instead of a bare cover and title.
- **Search adult-source library entries by tag, with namespaces, wildcards and exclusions.** Type queries like `artist:name`, `parody:*hero*`, or `-language:japanese` to filter by captured tags; plain title search is unchanged.
- **Adult-gallery details now show grouped, tappable tags and a full info panel.** Tags appear grouped by namespace (tap one to search it), and a panel above the description lists the rating, uploader, page count, size, language and upload date.
- **Preview an adult gallery's pages from its details screen.** A grid of page thumbnails sits above the description; tap one to open the reader at that page, tap More previews for the full gallery with page-to-page navigation, and set how many rows show (0 hides it) in Appearance settings.
- **Remove every source of a merged series in one step (manga and novels).** Deleting a merged library entry now offers an "All grouped sources" option that clears the whole group at once instead of leaving the other sources behind.
- **Keep adult content off your lock screen (Security and privacy, on by default).** The new "Hide adult content in notifications" setting strips adult titles and covers from notifications across all adult sources; your normal library notifications are unaffected.

### Changes

- **Interrupted downloads now resume instead of restarting, on sources that support it.** A download cut off mid-page, or by the app closing, continues from where it stopped instead of re-fetching finished pages, piling up duplicates, stalling, or needing a manual restart.
- **The adult-gallery update checker shows a clearer notification.** Its progress matches the library updater, and any galleries that fail to update raise a notification you can tap to see exactly which ones, instead of failing silently.

### Fixes

- **Browsing adult content sources now loads past the first page.** The built-in adult-source browse stopped after the first set of results; it now pages all the way through.
- **Built-in adult sources show their own icon on library covers.** The sources that ship without an installable extension no longer fall back to a generic icon on a cover's source badge, matching how they already appear in Browse.
- **Merged galleries update when you refresh from their details.** A source merged into an entry from elsewhere used to stay stale until you reopened it from Browse; refreshing the details now fetches every merged source at once.
- **Adult-source image-quality options now take effect.** The account image-quality picker listed outdated resolutions, so most choices silently did nothing; it now matches the site's current tiers.
- **Merged adult galleries now show every source's chapters.** Combining the same gallery across two adult sources no longer drops one from the unified chapter list.
- **Built-in adult sources no longer trip site rate limits.** They throttle their requests to stay within each site's limits, avoiding bans.

### Other

- Build the app and publish previews only when an app-affecting file changes; docs and other repo-only updates no longer trigger a build.

## [0.1.5]

### Fixes

- **Merging a series' sources now takes one tap.** Selecting the cards for the same series from different sources and tapping Merge now combines all of them at once, including same-title copies that were auto-grouped, instead of needing several taps to fully coalesce. Most noticeable after restoring a backup. Applies to both the manga and novel libraries.

## [0.1.4]

### Fixes

- **Cloudflare bypass proxy handles JSON and sessionless solvers.** Pages fetched through a bypass proxy (FlareSolverr or Byparr) now load correctly when the response is JSON, and Byparr's sessionless mode is supported, instead of failing with a parse error or showing nothing.

## [0.1.3]

### Additions

- **Migrate failing entries from the update-errors screen.** Select entries that failed their last update (the update-errors list), tap Migrate, and they go straight into the migration flow to move them onto a working source. The list is opt-in: turn on Settings → Advanced → Track manga update errors and Track novel update errors first, then open it from the library overflow menu. ([#15](https://github.com/unseensnick/Reikai/issues/15))

### Fixes

- **Extensions re-trust themselves once their repository is present.** After updating from an old build, restoring a backup, or adding a repository by hand, installed extensions no longer stay "untrusted" until you restart the app: they re-check automatically as soon as the repository lands. A "Re-check extensions" action in the Browse → Extensions overflow menu can trigger the same re-check on demand. ([#14](https://github.com/unseensnick/Reikai/issues/14))

## [0.1.2]

### Additions

- **Migrate light novels from Browse → Migration.** The Migration tab now has the same All / Manga / Novels switch as the rest of Browse: pick a novel source to see its saved novels, select the ones to move, and run them through the existing novel migration flow. A source still shows (with its last-known name and icon) even after its plugin is uninstalled, so you can always migrate away from it.

### Fixes

- **Fixed the crash on launch after updating from an old Yōkai-Y2K build.** Updating in place from a pre-rebase (1.9.x) build left a database the new app couldn't open, so it crashed on startup. It now recovers your manga and novel libraries plus your extension repositories automatically on first launch (a brief notice shows while it restores), with your previous data kept safe. Merged series come back unmerged, so re-create any merges you want. ([#11](https://github.com/unseensnick/Reikai/issues/11))

## [0.1.1]

### Other

- Expanded automated test coverage for backup restore, novel chapter sync, and metadata parsing, and fixed an internal cookie-removal helper that could miss cookies after the first.
- Stopped logging a harmless cast error for every installed extension at startup (the extension lib version is now read without the failing conversion).

## [0.1.0]

### Additions

- **Read a merged manga straight through all its sources.** Opening a merged series in the reader now flows through the whole group: the in-reader chapter list shows every source's chapters (each labeled with its source), and reaching the end of one source's chapters continues into the next without leaving the reader. Downloads and tracker updates follow each chapter's own source.
- **Open Reikai's settings from Android's system settings.** Reikai now appears as a configurable app in Android Settings; opening it there jumps straight to the in-app Settings screen. (Synced from Mihon.)
- **Built-in adult content sources.** Turn on Settings → Advanced → Enable adult sources to add them to Browse, then search with full filters (including tag autocomplete as you type), open an entry, and read it.
- **Find saved entries by tag in your library.** Library search now also matches the indexed tags of adult-source entries, so typing a tag name surfaces every saved entry carrying it.
- **View an entry's full metadata.** Adult-source entry details get an info action (overflow menu) that lists every captured field: tags, uploader, rating, size, page count, language, and dates, with long-press to copy. A dedicated settings screen lets you log in to the account-backed source and set image quality, titles, and tag thresholds; your choices are synced to your account automatically.
- **More adult sources gain searchable tags.** Installing additional adult-source extensions now records each entry's namespaced tags (artist, group, parody, character, and more) into your library, so library tag search and the info viewer work for them too.
- **Keep favorited adult-source entries up to date.** A background checker re-checks your favorited entries for newer versions and pulls them in, merging the new version's pages while keeping your read progress and bookmarks. Set how often it runs (and any Wi-Fi / charging limits) in its settings.
- **Back up favorites to your account.** Turn on Favorites backup in the source's settings, and favoriting an entry also adds it to your account's favorites, so your library can stay disposable while the account keeps a record. Removing an entry from your library leaves it on the account unless you tick "Also remove from favorites" in the confirmation. A "Back up all favorites now" button pushes everything already in your library.
- **App backups now include adult-source tags.** A backup of an adult-source entry now carries its captured tags, so restoring brings them straight back: library tag search and the info viewer work immediately, without re-opening each entry.
- **Choose which source to migrate for a merged series.** Migrating a manga or novel that's merged across several sources now opens a picker first, so you can move just the source(s) you want (the rest of the group stays put); an entry that isn't merged skips straight through as before.

**Light novels**
- **First-class in your library.** A Manga / Novels chip switches the library between the two; novels get the same grid, grouping, badges, multi-select, and Filter / Sort / Display sheet as manga, with their own categories.
- **Browse and install novel sources.** Add LNReader plugin repos from the Repos screen and browse novel sources in a catalogue styled like manga: Popular / Latest, filters, source settings, search, in-library badges, long-press to add, and pin favorite sources to the top.
- **Global search across novel sources.** One query searches every installed novel source at once, each filling in its own row; filter by Pinned / All / Has results, and tap a source to open its full results.
- **A full novel details screen.** Matches the manga layout, with chapter multi-select, a Filter / Sort / Display sheet, hideable chapters, Edit info, WebView / Share, and per-page loading for huge chapter lists. Saved novels open instantly from local storage and refresh on demand.
- **A full-screen novel reader.** LNReader-style typography with a live Display / Theme sheet (fonts, size, spacing, margins, light / sepia / mint / dark / black themes, plus custom brightness and a colour filter with blend modes, the same controls as the manga reader and kept separate from it), saved scroll position, a prefetched next chapter, and tap-to-hide immersive mode. The bottom bar carries chapter skip, a chapters list to jump around, a rotation toggle, and a WebView button that opens the current chapter on the source site; the top bar bookmarks the current chapter, and a progress seekbar tracks how far you've read.
- **Read novels aloud (text-to-speech).** A floating play button voices the chapter with your device's voices, highlighting and scrolling each paragraph as it goes. A new TTS settings tab picks the voice (filter the list by language), speed, pitch, and auto-advance to the next chapter; the button fades while playing and can be dragged anywhere. Playback keeps going when you leave the app or turn the screen off, with play / pause / stop on the lock screen, the notification, and headset buttons.
- **More reader controls (General tab).** The novel reader settings are reorganized into General / Display / TTS tabs, and the new General tab adds bionic reading (bold the start of each word), remove extra spacing, auto-scroll with a speed control, a vertical progress seekbar, tap the top / bottom edge to scroll, and swipe left / right between chapters.
- **Offline downloads.** Save chapter text with inline images, one at a time or in batches, on a single background queue that paces itself per source and resumes after a restart.
- **Reorder and sort the novel download queue.** Drag chapters to set the download order (it now survives a restart), or sort by upload date or chapter number. In the combined queue, sorting applies to manga and novels together.
- **More novel download settings, matching manga.** Under Settings → Downloads: delete a chapter when you mark it read (from the reader, the chapter list, or the library), keep only the last N read chapters downloaded, never delete bookmarked chapters, exclude categories from auto-delete, and download-ahead (auto-download the next few chapters as you read).
- **Per-title novel update notifications.** When favorited novels gain new chapters, you now get one notification per novel (grouped together) that opens that novel when tapped, instead of a single "N novels" line.
- **Background updates in the Updates tab.** Favorited novels re-check on a schedule (interval, device restrictions, category include / exclude, Smart update) and optionally auto-download; new chapters join a unified All / Manga / Novels Updates feed.
- **Home-screen widget for manga and novel updates.** A resizable widget shows your recently updated manga and novels together in labeled sections; tap a cover to open it. Add it from your launcher's widget picker (the manga-only Updates widget is still there too).
- **Novels in the History tab.** Reading a novel records it in History; the tab interleaves recently read manga and novels (All / Manga / Novels chip), newest first, with search, tap to resume, and delete or clear.
- **Cross-source merge.** Combine the same novel from several sources into one cover and one deduplicated chapter list with a source switcher and shared read state, by hand or automatically by title.
- **Migrate novels to another source, one or many at once.** From a novel's overflow menu, or by multi-selecting several novels in the library, each novel auto-searches your sources and suggests a match you can accept or change; picking carries read / bookmark / scroll-progress (matched by chapter number), categories, your custom cover, notes, and tracker links, and re-downloads any chapters you had saved offline. Choose Copy (keep the original too) or Migrate (replace it). Cover and notes options appear only when a selected novel actually has them. A source picker first lets you choose which sources to migrate to and drag them into priority order, so matches come from the sources you prefer. Each novel is then shown side by side with its match (covers, source, and chapter counts) so you can compare at a glance; tapping a cover opens that novel's details to read the description, and a match with fewer chapters than your current source is flagged in red. Changing a match lists the alternatives as browse-style rows grouped by source.
- **Track novels on AniList, MyAnimeList, MangaUpdates, and Kitsu.** A Tracking action on a novel binds it to any tracker you're already signed into, then set status, chapters read, score, and dates. Reading progress pushes automatically as you finish chapters (and queues to retry if you're offline).
- **Plugins stay current.** The Browse badge counts pending plugin updates, checked in the background, with one-tap reinstall and real plugin icons.
- **Pull to refresh a novel's details.** Swipe down on a novel's page to recheck its info and pick up new chapters.
- **Incognito mode now covers novels.** With Incognito on, reading a novel records no history, saves no progress (no resume position or read state), and skips tracker sync, and opening a novel source no longer updates Last Used, matching how manga behaves.
- **Keep the screen on while reading a novel.** A new switch in the novel reader's Display settings holds the screen awake, just like the manga reader.
- **Lock the novel reader's orientation.** Pick a per-novel orientation (Default, Portrait, Landscape, or a locked variant) from the reader's Display settings, with a global default under Settings → Reader, just like the manga reader. "Default" follows the global default.
- **Novel downloads respect "Download only over Wi-Fi".** With that setting on (Settings → Downloads), novel chapter downloads now wait for Wi-Fi instead of using mobile data, the same as manga.
- **Failed novel downloads retry before giving up.** A chapter download that hits a network blip or a momentarily busy source now retries a few times with a short backoff, instead of failing on the first stumble.
- **Novels now appear in Statistics.** An All / Manga / Novels switch on the Stats screen shows reading time, library size, chapters, and tracker stats for novels too, or both content types combined.
- **Mark chapters read when you skip ahead (novels).** Turn on "Mark chapter read when skipping ahead" for Novels (Settings → Reader) and tapping Next in the reader marks the chapter you skipped past as read, just like the manga reader.
- **Per-novel notes.** Keep a private markdown note on any saved novel from its details screen (overflow menu → Notes), using the same editor as manga. Saved with the novel and included in backups.

**Library**
- **Cross-source merge for manga.** A series from several sources shows as one cover with combined unread counts and one deduplicated chapter list behind a source switcher; merge by hand or automatically by title, with Manage sources and a Preferred sources ranking.
- **Dynamic grouping.** Group the library by source, tag, author, language, status, or tracking status instead of by category, with collapsible groups, in both views and for both manga and novels.
- **Single-list view with a category hopper.** An optional one-scroll view of collapsible categories with a floating jump-to hopper, plus per-category sort, refresh, and select-all.
- **Pull down to update the whole library in single-list view.** Swipe down from the top of the one-scroll category view to start a library update (the same as the overflow menu's Update library), for both manga and novels.
- **"Downloaded only" mode now covers the novel library.** Turn it on (More menu) and the novel library hides novels with no downloaded chapters, matching manga; the Filter sheet's Downloaded chip locks on while the mode is active.
- **Category sort order and hidden categories.** Order categories Off / A to Z / Z to A everywhere they appear, and hide a category without deleting it (it round-trips through backups, including Komikku).
- **Delete categories with undo.** Long-press to multi-select categories (Select all / Invert) and delete several at once, or delete one from its row; either way an Undo snackbar lets you take it back. Works on both the Manga and Novels category tabs.
- **Library update-errors screen.** Opt in under Settings → Advanced for an Update errors list of entries that failed their last update, grouped by reason.
- **Panorama grid and source-icon badges.** A comfortable grid that shows wide covers uncropped, and an optional source-icon badge on covers.
- **Adult-content and category filters** in the library filter sheet.
- **Add to your library from global search.** Long-press a result in global search to add it (with the category picker and possible-duplicate check) or remove it if it's already saved, the same as the per-source browse screen. Works for both manga and novels.

**Manga details & recommendations**
- **Related-manga recommendations carousel.** A Related row suggests similar titles (with in-library badges) from the source and, when enabled, from AniList, MyAnimeList, MangaUpdates, and Shikimori; tap to open or global-search, and a See all grid bulk-adds with category handling.
- **A Recommendations settings screen** (Settings → Library → Recommendations) toggles tracker recs per tracker, builds a taste profile from your tracker libraries, and offers style, serendipity, auto-refresh, and library / status filters (all off by default).
- **Two-finger range selection** on manga and novel chapter lists: press two rows to select everything between them.

**Reader**
- **New options:** resume reading position, pages to preload (default 4), and mark a chapter read when you skip ahead.
- **A customizable bottom bar and an in-reader chapters list** to jump to, bookmark, or download chapters without leaving the reader.
- **Cover-color theming.** Tint the reader and manga details with each manga's cover color (Settings → Appearance, on by default).

**Networking**
- **Cloudflare bypass proxy support.** Route a blocked source through a self-hosted bypass proxy instead of the in-app WebView (Settings → Advanced → Networking); the WebView solver stays the default and the fallback.

**Backup & restore**
- **Your novel library is now backed up.** A backup captures your favorited novels with their chapters, read state, categories, history, tracker links, and cross-source merges; restoring on a fresh install brings the whole novel library back. Restoring over an existing library keeps whichever copy is newer, so an older backup won't overwrite edits you've made since (matching how manga restore works). Older backups made before this still restore fine.
- **Installed sources come back on restore.** A backup now records which manga extensions and novel plugins you had installed, so a restore reinstalls them automatically; anything whose repo is missing is listed in the restore log so you know what to add back by hand.

### Changes
- **See whether an extension update is for manga or novels at a glance.** On Browse → Extensions, the Manga and Novels chips now carry a count of their pending updates, so you can tell which side the update is on instead of just seeing one number on the tab.
- **Adult-source entries show their source logo in your library.** Saved entries from the built-in adult sources now use the source's mark as their badge, instead of a generic icon, matching the Browse source list.
- **Hide a novel source you don't use.** Long-press a source in Browse → Sources and Disable it: it dims in the list and drops out of global search, while staying installed and updating. Long-press again to re-enable.
- **Add a novel to your library straight from History.** A novel in the History tab that you haven't saved now shows an add-to-library button (like manga history rows); it favorites the novel and drops it in your default novel category, or asks.
- **New novels can auto-land in a default category.** Pick a default novel category under Settings → Library → Categories (next to the manga one); novels you add then go straight there instead of always asking, the same as manga.
- **Filter a novel's chapters by downloaded.** The novel chapter Filter sheet adds a Downloaded toggle (show only downloaded, or only not-downloaded) next to Unread and Bookmarked, the same as manga.
- **See which novels failed to update.** Turn on "Track novel update errors" (Settings → Advanced) and novels that fail an update are recorded; the Update errors screen gains All / Manga / Novels chips so both libraries share one list. Tracking is independent per type.
- **Update just a category of novels, and refresh novels from the Novels library.** A category's refresh button and pull-to-refresh on the Novels chip now update novels (they previously kicked off a manga update by mistake), and you can update a single novel category like manga.
- **Track a novel privately.** A tracked novel's Tracking sheet now has a "Track privately" toggle in the per-tracker menu (for trackers that support it, like Kitsu and AniList), keeping that entry off your public tracker profile, the same as manga.
- **Adult-source settings have their own place in Settings.** With adult sources enabled, the source's settings now appear as their own top-level Settings category (with its logo) between Security and Advanced, instead of being tucked inside Advanced. The "Enable adult sources" switch stays in Advanced, and the category hides again when you turn it off.
- **The built-in adult sources show their logo.** They now display their source mark in Browse instead of a blank placeholder icon.
- **More adult-source settings.** The settings screen adds Incognito mode (keeps that reading out of your history), Language filtering and Front-page categories (which sync to your account), and an updater-statistics view.
- **Adult-source favorites backup is gentler and more reliable.** Backing up a large library to your account now paces itself with a gradual backoff instead of a fixed delay, so it is less likely to trip the source's rate limits, and each favorite push retries a few times so a brief network hiccup no longer silently drops it.
- **Adult-source entry details show their full tags from the library.** Opening a saved adult-source entry from your library now expands the description and tag cloud by default, the same as when browsing the source. These entries have no description and their tags are the content, so they no longer hide behind a single sideways-scrolling row.
- **Renamed the fork to Reikai.** Installs upgrade in place (same package ID), and the launcher shows the new R-monogram icon and "Reikai" label.
- **The library Display options sheet is now tab-aware,** so a filter or category change made on the Novels tab no longer reaches into the manga library.
- **Extensions no longer tied to a repository are labeled "Orphaned"** instead of "Obsolete", with a clearer note that they won't receive updates.

### Fixes
- **Changing an adult source's update settings no longer crashes the app.** On optimized (preview / release) builds, changing the update checker's "Automatic updates" schedule crashed the app; it now applies normally.
- **Saved adult-source entries no longer get re-fetched on every library update.** They are now skipped by the regular library update (their dedicated update checker still handles them), so updates finish faster and stop needlessly hammering those servers.
- **No more duplicate built-in adult source if you also install its stock extension.** With built-in adult sources enabled, the matching stock extension is now hidden and its sources skipped, so it can't shadow or double up the built-in one.
- **The adult-source settings category shows up the moment you enable adult sources.** Turning on Settings → Advanced → Enable adult sources now reveals (and turning it off hides) the category on the main Settings screen immediately, instead of only after leaving Settings and coming back.
- **No more empty "Favorites backup" header in the adult-source settings.** Its options all need an account login and were hidden when logged out, leaving just the header; the whole section now appears only once you are logged in.
- **The restore screen opens reliably after you pick a backup file.** Choosing a backup (Settings → Data and storage → Restore, or from onboarding) sometimes needed a second tap before the "what to restore" options appeared; it now shows on its own.
- **Restoring a backup no longer lists your extensions twice.** After a restore, each reinstalled extension could appear both as a normal (trusted) entry and as a phantom "untrusted" duplicate. The reinstall now runs cleanly and a trusted extension correctly clears any stale untrusted entry, so the list is right immediately (no app restart needed).
- **Restoring a backup no longer drops random manga into the Default category.** A timing issue let some manga restore before their categories existed, so they landed in Default; categories now finish restoring first, so every manga keeps its categories. (A long-standing Tachiyomi-lineage bug.)
- **Manga merge groups now survive a restore to a fresh install.** Merges were saved as internal ids that change on restore, so groups could come back wrong; they are now saved as stable source + URL references and rebuilt correctly, the same way novel merges already were.
- **Migrating a merged manga or novel keeps the merge.** Moving an entry that belongs to a multi-source merge group used to drop it out of the group (and on the manga side leave a stale reference to the old source); migration now puts the new source in the old one's place, so the series stays merged. Works whether you merged the sources by hand or they auto-grouped by title.
- **A novel's "Download → Next 5/10/25" now advances through the book.** It used to keep re-picking the first chapters (already downloaded) and queue nothing on repeat taps; it now skips downloaded chapters and continues to the next batch.
- **The novel reader no longer crashes on a chapter with repeated paragraphs** (blank lines, scene breaks, recurring phrases).
- **Adding a light novel no longer creates a duplicate library entry** when you add the same novel again.
- **Novel plugins load and uninstall reliably.** Installed plugins now load in parallel and retry on the next Browse/Library open instead of needing repeated cold restarts; installing no longer hangs, uninstalling fully removes a plugin (even one installed from more than one repo), and reinstalling from a new repo replaces the old one. The Browse → Extensions (Novels) tab shows a restored repo right away and, when a repo can't be reached, offers Retry instead of claiming you have no repos.
- **Typing fast in the novel library search no longer scrambles or drops characters.** The search box now updates instantly per keystroke (matching the manga library) instead of lagging behind a background refresh, so a quick query like "shadow" filters correctly instead of coming out as "haodws".
- **Reading no longer fails with a random missing-image error.** When a cached page had gone missing from disk, opening it could throw a FileNotFoundException; the reader now treats it as not cached and re-fetches. (Synced from Mihon.)

### Other
- **Novel library writes are now surgical.** Favorite, cover, chapter-flag, and orientation changes update only the column they touch instead of rewriting the whole novel row, matching how the manga side works.
- **Fixed a startup crash in optimized builds.** Preview and release builds crashed on launch (a code-shrinker rule didn't cover the light-novel package); they now start normally.
- **Reikai is now built on the Mihon base.** The previous release was a fork of Yokai; this cycle rebases the app onto Mihon, so the core manga reader (library, details, reader, tracking, extensions, backups) is Mihon's, with Reikai's own features (light novels, cross-source merge, recommendations, and the library, reader, and theming additions above) rebuilt on top. This is why the core UI looks different; the `.y2k` package id is preserved so existing installs upgrade in place.
- **Support for TachiyomiX 1.6 extensions** (via the Mihon sync): the newer extension format installs and loads, existing extensions keep working, sources can attach hidden metadata carried through backups, and older backups still restore.
- **Synced upstream changes from Mihon:** Coil / OkHttp / Firebase updates, a SQLite driver build that avoids a rare database stall on a cancelled write, lifecycle-bound background tasks, and auto-following extension repositories that moved to the newer index format (now also reading gzip-compressed indexes and stores that keep their extension listing in a separate file).
- **Faster app startup.** Refreshed the bundled startup profiles (synced from Mihon) so common screens warm up sooner on first launch.
- **Faster backup restore.** Restoring a large library now batches its database writes in chunks, cutting restore time on big libraries; the speedup covers both manga and novels.
- **More Mihon upstream sync:** updated translations, refreshed app-shortcut icon colors, a Catppuccin theme tweak for clearer unread and downloaded badges, support for the newer tachiyomix extension metadata, and networking and dependency cleanup.
- **Crash screen points to Reikai's bug tracker.** If the app hits an unexpected error, the crash screen now suggests opening a GitHub issue (instead of Mihon's Discord), and the shared error/log files (crash, restore, library update) and the library CSV export are named for Reikai.

## [1.9.7.5.9]

### Additions
- **Taste profile** under Settings → Library → Recommendations. Pull your library from AniList / MyAnimeList / Kitsu (per-tracker toggles), auto-refresh on a `Never` / `7 days` / `30 days` schedule, manual refresh button with a 60 s cooldown, and a last-refresh summary line. Used by the related-mangas carousel to personalize what gets shown
- **Candidate injection** under Settings → Library → Recommendations (both default on). *Tag search on current source* runs your top taste-profile tags as searches on the current source. *Cross-recommendation from favorites* looks your top-rated tracked manga up on the current source and pulls each match's related-mangas list. Silently produce nothing when the taste profile is empty
- **Reranking** under Settings → Library → Recommendations. Master toggle *Rerank by taste* (default on) reorders the carousel against your taste profile and drops manga already in your library. Two sliders tune the behavior: *Recommendation style* (Popular ← → Personalized) controls how much taste weighs vs. the source's own popularity ordering; *Serendipity* (Familiar ← → Adventurous) reserves exploration slots and boosts rare tags. Both sliders are disabled when *Rerank by taste* is off
- **Filters** under Settings → Library → Recommendations (both default on). *Hide already-tracked* drops Reading / Completed entries from the carousel. *Hide dropped* drops Dropped entries. Plan-to-read and On-hold entries are now allowed back into the carousel as reminders
- **Full-screen "See all" browse** for related mangas. A "See all (N)" card appears at the end of the carousel when the pool exceeds 30 candidates; tapping opens a dedicated grid with no cap. Long-press to multi-select; bulk actions include *Add to library* (single category-set applied to every selection), *Select all*, and *Invert selection*. Grid column count scales to screen width, so foldables and tablets get more columns

### Changes
- Related-mangas carousel now activates source-native related-mangas data by default on every HTTP-backed extension. Hundreds of installable extensions immediately surface real source data alongside the existing keyword-search fallback and tracker recommendations
- Related-mangas carousel now collapses duplicates across streams. A manga returned by source-native, an AniList recommendation, and a favorite's related list at once now shows as one card instead of three
- Slow tracker recommendation endpoints no longer hang the related-mangas carousel. Each fetch now has a 15 s cap; on timeout the slow tracker is skipped and the carousel finishes populating from the rest
- Bulk-adding many mangas via the "See all" browse no longer freezes the UI for a few hundred ms while the category picker processes the selection

### Fixes
- Long-pressing a card in the related-mangas carousel no longer surfaces the chapter-list context menu by mistake
- Multi-selecting sources in **Manage Sources** and removing them from a group now writes the correct merge state and refreshes the chip row in place without needing to reopen the manga
- After fully un-merging a group and re-merging a subset, members that were left out are no longer silently re-admitted on the next library refresh
- Multi-source groups with members bound to different tracker IDs for the same service no longer silently overwrite one with the other on reconciliation. Ties leave both members untouched; propagation runs only when there's a strict majority

### Other
- New per-tracker library cache for the taste profile. Cache is rebuilt on demand from the tracker APIs and isn't included in app backups
- Documentation reorganized: `docs/` now holds only user-facing guides; maintainer-only docs moved under `docs/dev/`. New [`docs/backup-restore.md`](docs/backup-restore.md) covers Y2K ↔ upstream Yōkai backup compatibility and the `.yokai` → `.y2k` package-suffix migration

## [1.9.7.5.8]

### Changes
- **Package ID changed to allow installing alongside upstream Yōkai.** Release builds are now `eu.kanade.tachiyomi.y2k` (was `.yokai`). Existing Y2K installs need to back up → install the new build → restore; backup files are forward-compatible.

### Additions
- Manage Sources sheet now supports multi-select with two bulk actions: split selected sources from the group, or remove the selected entries from the library entirely. Tapping anywhere on a row toggles its checkbox, and both actions show an undo snackbar so accidental selections can be reverted within the grace period
- Tracker links now mirror across multi-source groups: adding a tracker on one source automatically links the same tracker on every still-in-library sibling, and both manual merges (Library multi-select) and auto-grouped same-title entries propagate existing trackers onto any newly joined source. Toggle in Settings → Tracking. Removing a manga from the library — via the Manage Sources sheet, the heart-button popup (single or "remove all sources"), or Library multi-select — also cleans up that manga's tracker rows. Explicit tracker-chip removal and Split actions leave siblings' trackers untouched
- Related-mangas carousel on the manga details screen — shows similar titles below the description, sourced from the current source (native related-mangas API where supported, otherwise a keyword-search fallback) and from public tracker recommendations (AniList, MyAnimeList via Jikan, MangaUpdates community ratings). Tracker recommendations work without a tracker login — if you've tracked the manga the remote id is used directly, otherwise a title-search resolves it. Tap a source-origin card to open the manga's details page; tap a tracker-origin card to jump to Global Search with the title pre-filled so you can pick a source to read on. Hidden when nothing is returned. Configurable under Settings → Library → Recommendations: master toggle for tracker recommendations and per-tracker on/off for AniList, MyAnimeList, MangaUpdates

### Fixes
- Source-switcher chips on the manga details screen now refresh when returning from another screen — previously, adding a same-title source via Global Search and pressing back left the chip bar showing the old set of sources until you backed out to Library and came back

### Other
- Source-API: added `getRelatedMangaList` with three opt-in flags (`supportsRelatedMangas`, `disableRelatedMangasBySearch`, `disableRelatedMangas`) and a built-in keyword-search fallback. Powers the new related-mangas carousel; sources can override `fetchRelatedMangaList` to provide native suggestions

## [1.9.7.5.7]

### Changes
- Cloudflare handling realigned with upstream: WebView is now the primary solver and FlareSolverr (when configured) is used as a fallback only if the WebView solve fails — drastically cuts wait time on most challenges

### Fixes
- FlareSolverr no longer rewrites the global User-Agent preference; the FlareSolverr-derived UA is now pinned per-host instead, preventing cross-source UA pollution
- FlareSolverr now returns the page response directly (proxy mode) instead of just cookies. Cookie/UA replay from FlareSolverr to OkHttp is unreliable for sites on Cloudflare's stricter bot-management tier because cf_clearance is bound to TLS / `__cf_bm` session fingerprint that OkHttp can't replicate; serving FlareSolverr's own response sidesteps the binding problem
- FlareSolverr now reuses a single browser session across all calls and skips the 30-second WebView pre-attempt for hosts already known to need FlareSolverr; subsequent requests after the first solve drop from ~42 s to ~1–3 s. Fixes a serialization bug in the same change that was throwing a MissingFieldException on the session-create response and short-circuiting the entire FlareSolverr path.

## [1.9.7.5.6]

### Additions
- Remove merged source groups from library in one step: new "Remove all sources from library" option in the manga detail favorite-button popup; bulk library delete now automatically includes all sources in any selected merged group

## [1.9.7.5.5]

### Additions
- Category bulk delete: long-press any category in Settings → Library → Edit categories to enter multi-select mode, then delete all selected categories at once with a single confirmation dialog and an undo snackbar

### Fixes
- Fix debug and nightly builds showing "Yōkai" instead of "Yōkai-Y2K" in the app launcher
- Fix crash when opening Manage Sources sheet: add no-arg constructor to satisfy Conductor's state-restoration requirement
- Fix source-switcher chips not appearing on large-screen / foldable devices: add chip row views to sw600dp-port and sw600dp-land layout variants
- Fix FlareSolverr re-challenging the same site multiple times in rapid succession: cookie removal is now deferred until an actual solve begins, and a 30-second reuse window prevents redundant solves for batch requests whose 403 responses arrive after a concurrent solve has already completed

## [1.9.7.5.4]

### Fixes
- Fix repeated Cloudflare challenge solves when switching between manga listing tabs: FlareSolverr cookies are now stored with proper domain scope (leading dot preserved) so they apply to all subdomains, and concurrent requests for the same host share a single solve instead of triggering parallel ones
- Fix `AndroidCookieJar.remove()` silently failing to delete cookies whose names had a leading space after splitting on `;`

## [1.9.7.5.3]

### Additions
- Add FlareSolverr support for Cloudflare bypass; configure the service URL in Settings → Advanced → Network

## [1.9.7.5.2]

### Other
- Update in-app GitHub links to point to unseensnick/yokai-y2k instead of upstream

## [1.9.7.5.1]

### Additions
- Add multi-source manga grouping: same-title library entries collapse into a single card with a source-count badge
- Add source-switcher chip row in manga details to switch between grouped sources
- Add manual merge/unmerge: "Merge selected" in library multi-select, long-press a chip to remove an entry from a group
- Add "Manage sources" sheet in manga details overflow menu to add or remove entries from a source group
- Add category sort order setting (off / A→Z / Z→A) under Settings → Library

### Other
- Rebrand to Yōkai-Y2K (fork of upstream Yōkai 1.9.7.5)

## Earlier releases

Versions before `1.9.7.5.1` are inherited from upstream Yōkai (Reikai began as a fork of Yōkai 1.9.7.5). See the [Yōkai project](https://github.com/null2264/yokai) for that history.
