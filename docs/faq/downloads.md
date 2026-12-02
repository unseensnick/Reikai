---
title: Downloads
description: Frequently Asked Question about Downloads.
---

# Downloads
Frequently Asked Question about Downloads.

## How do I download multiple chapters or series at the same time?
Two settings in <nav to="downloads"> control this, and both start conservative on purpose: hammering a source is how you get your IP banned from it.

* **Concurrent source downloads** is how many sources are worked at once, five by default.
* **Concurrent page downloads** is how many pages are pulled at once from each of them. Manga only.

Raise the second one only for a source you know tolerates it. A source that starts returning errors or blank pages under load is telling you to put it back.

Light novels follow **Concurrent source downloads** too, one chapter at a time from each source, with a pause between chapters that you set under **Download speed**.

## How do I slow downloads down?
A fast queue can get you blocked by a site. The **Download speed** group in <nav to="downloads"> sets a wait between chapter downloads, separately for manga and novels.

* **Delay between manga chapters** applies to every manga source. It starts at **Off**, so manga download as before until you set it. With a delay set, a source fetches its chapters one after another, with the wait in between.
* **Delay between novel chapters** applies to every novel source. It defaults to 0.5 s.
* **Delay per source** lists your sources of both types so you can give one its own delay. Search it from the top bar, or narrow it to manga or novels with the chips. A source that declares a minimum shows **Needs at least** that much, and its delay never goes below it.

Each delay is set on a slider from Off to 30 s. The wait also adjusts by itself: after a failed chapter it doubles, up to 30 seconds, and after a successful one it drops back towards your setting. At Off it never waits.

## Why did my downloads stop midway?
Downloads stopping midway may be related to network connection issues or source problems.
**Reikai** will provide notifications regarding encountered errors during download attempts.

## Why can't I see my downloads?
Downloads might not be detected due to multiple factors:

* Inaccessibility of the download location.
  > Ensure the SD card is properly detected if in use.
* Source name changes.
  > Reikai renames a manga source's folder for you when an installed source changes its name; if that did not happen, rename the folder to match. A light novel source's folder starts with the source's id, which a new name never changes, so it is still read.
* Series title modified by the source.
  > Adjust the folder title to the updated name.
* Chapters added or removed outside the app.
  > Reikai checks the downloads folder for those changes on a schedule, set by **Recheck downloads folder** in <nav to="downloads">: from **Every hour**, the default, to **Daily**, or **Manual**, which checks only when you tap **Reindex downloads** in <nav to="advanced">. The setting covers manga and novels. To see a change straight away, tap **Reindex downloads**.
* Light novels downloaded with a nightly build from 9 November 2026 to early December 2026.
  > See the next question.

## Why do novels I downloaded on a nightly build show as not downloaded?
Nightly builds from 9 November 2026 to early December 2026 named light novel source folders `Source Name (LANG)` for a novel extension app and `plugin-id (Plugin Name)` for a plugin. Newer builds name them `id [Name]` and no longer read the old names, so chapters in those folders show as not downloaded. The files are still on your storage, and you can move them yourself:

1. Download one chapter of any novel from that source, so Reikai makes the source's new folder in `novel_downloads`.
2. In a file manager, move each novel's folder from the old source folder into the new one. If the new folder already has a folder for that novel, move the chapter files into it instead.
3. Tap **Reindex downloads** in <nav to="advanced">.

For a plugin you can instead rename its old folder, changing the round brackets to square ones (`plugin-id [Plugin Name]`), then tap **Reindex downloads**.

Stable releases never used these names, so a stable install's novel downloads are read as before.

## How do I manage what's downloading?
Navigate to <nav to="download-queue"> to interact with queued downloads.

Manga and light novels share one list, with one card per series. While both types are queued, each card carries a badge saying which it is.

* The **Pause** / **Resume** button pauses or resumes every download, manga and novels together.
* **Sort** is an icon in the toolbar. It orders the chapters inside each series by chapter number or upload date; tap the same option again to reverse it.
* **Cancel all** is in the overflow beside it and clears the whole queue.
* Drag a card by its handle to move that series above or below any other, or use its **Move to top** and **Move to bottom** buttons. **Cancel** on a card drops that series.

Tap a card to open the series' chapters in download order. Each row shows its progress, **Queued**, or why it failed, and has three buttons: **Start downloading now** (**Retry** on a failed chapter), **Move to bottom** and **Cancel**. **Show entry** at the top opens the series' page.

## How do I find or remove one series' downloads?
Open the series and its <nav to="overflow">. Two entries show there while the series has downloaded chapters and its source is installed:

* **Open folder** opens the series' download folder in a file manager app.
* **Clear downloads** deletes every downloaded chapter of the series. Your progress, bookmarks and history stay.

On a [merged series](/docs/multi-source), both follow the source you are viewing. On **All**, **Clear downloads** covers the whole group, while **Open folder** opens one folder: the series you opened if it has downloads, otherwise the first source in the group that does. If you opened a merged series through a source you have since uninstalled, both still show on **All** as long as another source in the group is installed.

## Can I search the text of a downloaded novel?
Yes. On a novel's page, open <nav to="overflow"> and tap **Search chapter text**, which shows there while the novel has downloaded chapters and its source is installed. It searches every downloaded chapter, showing each match in context, and tapping a snippet opens the reader near that match. **Find with a pattern**, **Whole words only** and **Match case** narrow the search. Only downloaded chapters are searched. The [novel reader guide](/docs/novel-reader#search-chapter-text) walks through it.

**Word count** in the same menu counts the words in the downloaded chapters: the total, the words per chapter, and a density tier that goes up every 500 average words per chapter.

Both are for light novels only.

## Can I use both internal storage and external SD card storage?
No, you must choose a single location. Internal storage performs better than external SD cards.

## Why does my device photo gallery contain series pages?
**Reikai** typically prevents series pages in downloads from appearing in your device's photo gallery by default through a `.nomedia` file.
However, in some cases, this might not function as intended.

A quick solution is to create the `.nomedia` file yourself, name it as such, and place it in your downloads folder. If the issue pertains to local source, put the `.nomedia` file in the respective local folder.

## How are downloads organized on the filesystem?
They are stored as `downloads/Source Name (LANG)/Manga Name/Chapter Name_abcdef.cbz`, where the six characters after the underscore are a hash of the chapter's address.
Light novels use a folder of their own, `novel_downloads/Source/Novel Name/`, with each chapter saved as `Chapter Name_abcdef.html`. The source folder is the source's id followed by its name, such as `plugin-id [Plugin Name]` for a [plugin](/docs/faq/browse/extensions#extension-apps-and-plugins) or `tachiyomi_123 [Source Name EN]` for a novel extension app. It is named once, when it is made, so a source renamed later keeps its folder, and a folder named by the id alone is still read.
The `abcdef` string is the first 6 hexadecimal digits of the MD5 hash of the URL of the chapter, so that if two chapters have the same name, they won't try to write to the same filename.
**Enable chapter name hash suffix** in <nav to="advanced"> decides whether chapter names carry it, for manga and novels alike. It is off on a fresh install and stays on for an install that had it before. With it off, only the first of two chapters that share a name can be downloaded; the other counts as downloaded and opens that one's copy.
For a manga chapter with a scanlator, it is `Scanlator Name_Chapter Name` instead of just `Chapter Name`. Novel chapters never carry a scanlator prefix.

Because of the prevalence of operating systems like Windows which have arbitrary limitations on special characters in filenames, by default Reikai will avoid using certain characters in filenames, specifically: `"*:<>?\|`.
Of course, `/` is also banned.
All of these characters are replaced by underscores if they appear in source, manga, chapter, or scanlator names.

Some users have reported using exceptionally buggy operating systems which also have problems with other Unicode characters, such as (but not necessarily limited to) emojis.
If you must use Reikai with such an operating system, turn on **Disallow non-ASCII filenames** in <nav to="advanced">, which keeps any non-ASCII character out of a filename.
Such characters will be replaced with their hexadecimal representations instead.
The special characters mentioned above are still replaced with underscores, if present, rather than hexadecimal.

None of the above considerations affect the way series and chapters are displayed in Reikai, which is based on their metadata rather than filenames.
Because the local source reads comic metadata files, if present, its functioning is also not affected by filename changes if you convert an external source download directory into a local source directory.

If you change that setting after downloading anything, you may need to do some manual work so Reikai can still find those downloads.
Chapter filenames do not need to be changed, as Reikai is able to check multiple options for a chapter filename, and will find the already-downloaded chapters.
Series and source directory names, for manga and light novels alike, however, need to be updated manually if they contain non-ASCII characters.
Here is an example:

```text
./例 ソース (ALL)/最高のマンガ！/Scanlator Name_始まり_182cce.cbz
./e4be8b20e382bde383bce382b9 (ALL)/e69c80e9ab98e381aee3839ee383b3e382acefbc81/Scanlator Name_e5a78be381bee3828a_182cce.cbz
```

The inability for a device to handle Unicode characters in filenames is a bug.
Please consider contacting your device or operating system vendor to report this, or consider using a standards-compliant device in future, if possible.

## A download keeps failing. Is that a bug in Reikai?

Usually not. See [a download keeps failing](/docs/guides/troubleshooting/#a-download-keeps-failing) in the troubleshooting guide.
