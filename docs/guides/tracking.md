---
title: Tracking
description: Tracking helps track your library with different online services.
---

# Tracking

_Dev records: [tracking.md](../dev/subsystems/tracking.md), [tracker-aware-duplicate-detection.md](../dev/tracker-aware-duplicate-detection.md). Doc map: [README.md](../README.md)._

**Reikai** supports various tracking services to help you automatically update your tracking details such as read chapters, scoring, start & finish dates, etc. Not every service stores all of that, so a tracker only shows the fields it can actually save.

Link supported tracking services in <nav to="tracking">.

## Services

**Reikai** currently supports tracking with [MyAnimeList](https://myanimelist.net/), [AniList](https://anilist.co/), [Kitsu](https://kitsu.app/), [MangaUpdates](https://www.mangaupdates.com/), [Shikimori](https://shikimori.one/), [MangaBaka](https://mangabaka.org/), [Hikka](https://hikka.io/), [Bangumi](https://bangumi.tv/) and the Comick tracker, plus three services built for light novels: [RanobeDB](https://ranobedb.org/), [NovelList](https://www.novellist.co/) and [NovelUpdates](https://www.novelupdates.com/). **MDList**, MangaDex's own list, is a tracker too: tap its row in <nav to="tracking"> and sign in with your MangaDex account.

* You must add the desired tracker to each series to begin tracking.
* Track entries privately with supported tracking services (AniList, Kitsu, MangaBaka, Bangumi).
* You can adjust each field in the tracker entry by tapping on it.
* Start and finish dates reach MyAnimeList, AniList, Kitsu, Hikka, MangaBaka and RanobeDB. The rest store no dates, so those rows are not shown.

::: warning Each type sees only the trackers that catalogue it
A tracking sheet lists only the services whose catalogue holds that kind of entry, so a manga and a novel offer different lists.

* **Both**: AniList, Kitsu, MyAnimeList, MangaUpdates, Shikimori, MangaBaka and Hikka.
* **Manga only**: Bangumi, the Comick tracker, MDList and the enhanced trackers below.
* **Light novels only**: RanobeDB, NovelList and NovelUpdates. Their catalogues hold no manga, so they never appear on one.
:::

:::info Tracker behavior in Reikai
* Reikai sends reading progress to trackers. [Enhanced trackers](#enhanced-trackers) can also bring progress back from your server.
* Status changes automatically when you start & complete a series, and so do the start & finish dates on a service that stores them.
* With automatic updates on, finishing a chapter or marking it read can advance the tracker. A combined release can count through its last chapter. Reikai can recognize numbered parts and ranges from chapter names. If you set the parts yourself, every part must be read. Reikai skips uncertain chapter numbers and numbers the tracker cannot store.
* For a series you haven’t merged, the library counts each visible release separately. Reading all three parts of chapter 45 adds three read items to the library and completes chapter 45 once on the tracker.
* By default, reading an earlier chapter leaves the tracker where it is. Reikai retries offline updates when you reconnect and checks that the chapter still counts as read.
* Reikai uses the scoring system you selected on the tracker, if the tracker lets you pick one (AniList, Kitsu, MangaBaka).
:::

## Light-novel trackers

Three of the services are built for novels rather than manga. They work like every other tracker, with the differences below.

::::tabs
==RanobeDB
* **Signing in**: sign in on [RanobeDB](https://ranobedb.org/login), open **Settings**, and generate a personal access token on the **Account** tab, then paste it into Reikai. **Log in with WebView** in the same dialog opens a sign-in page inside Reikai and signs you in with a session instead, which works the same way but expires; a token does not.
* Statuses, a 1 to 10 score, and start & finish dates all sync.
* **Chapter progress is never sent.** RanobeDB counts volumes where a source counts chapters, and nothing converts between them, so progress stays a plain count in Reikai rather than reporting chapter 574 as 574 volumes.
* **Refresh tracker data** brings back only the title. The site has no way to read your own list entry back, so status and score stay whatever Reikai holds.
* **Update RanobeDB while you read** in <nav to="tracking"> pushes your status as you read and is on by default. Each push clears that entry's labels, notes and volume count on the site, because there is no way to read them back first. Turn it off to keep them.
==NovelList
* **Signing in**: tap the row and sign in on the page that opens inside Reikai. There is no token to paste.
* Statuses and a 1 to 10 score sync. There is **no On hold status** and there are **no reading dates**, because the service stores neither.
* **NovelList server address** in <nav to="tracking"> exists only for the day NovelList moves its server. Leave it alone until then: a wrong address stops tracking. **Reset NovelList server address** puts the built-in address back.
==NovelUpdates
* **Signing in**: tap the row and sign in on the page that opens inside Reikai. The session expires after a while, and Reikai then asks you to log in again.
* All five statuses sync. There is **no score and there are no reading dates**, because the site stores neither.
* **Your progress lives in the note on your NovelUpdates list entry**, written as `total chapters read: 12`, because the site keeps no reading position of its own. Reikai rewrites that one line and leaves the rest of your note alone, and if it cannot read the note it writes nothing rather than risk replacing it.
* **Use my own NovelUpdates lists** in <nav to="tracking"> sends each status to one of your own reading lists instead of the five NovelUpdates starts with. Pick the list for each status under **Match statuses to lists**.
* **Novels from NovelUpdates' own app or plugin track themselves.** While you are signed in, adding one to your library binds it to its NovelUpdates page with no search. A novel from any other source binds through the tracking dialog like any tracker, and its chapters move your bookmark when their number matches a release.
* **Never move progress back** is on by default: reading an earlier chapter leaves NovelUpdates where it is. Turn it off to let NovelUpdates follow rereads.
* **Move back on unread** is off by default. Turn it on to let NovelUpdates move back to your highest completed chapter when you mark a later one unread. A chapter you divided into parts needs every part to count as complete.

These NovelUpdates rows show in <nav to="tracking"> only while you are signed in to it.
::::

**Fill from tracker** works with all three, so a novel bound to any of them can pull its cover, description, author and genres from the service.

## Enhanced trackers

**Reikai** also supports various self-hosted services with exclusive features between the service & the self-hosted series.

::::tabs
==Komga
* No separate login required.
* **Komga** series will automatically track.
* A server update can mark the matching chapter read in Reikai. Skipped chapters stay unread locally.
* Manually read chapter syncs with delay.

> Learn how to set it up on the [Komga](https://komga.org/) website.
==Kavita
> Learn how to set it up on the [Kavita](https://www.kavitareader.com/) website.
==Suwayomi
* If you enable deletion of server downloads, Reikai only requests deletion for a server chapter it can identify as read on this device.

> Learn how to set it up on the [Suwayomi](https://suwayomi.org/) website.
::::

## Trackers on a merged entry

On a [merged series](/docs/multi-source), **Share trackers across merged sources** in <nav to="tracking"> is on by default.

**Adding** a tracker links it to the source you opened the page on, whichever chip you select. With sharing on, the link appears on every source and counts for the library's tracker filter, score sort and status grouping.

For shared progress, Reikai uses the numbering of the source that leads the merged chapter list. If that source skips chapter 12, another source can fill the gap when chapters 11 and 13 match on both sides and the numbering is clear. Conflicting numbers block the update. Enhanced manga trackers follow only the chapters and numbering on their own server.

**Merging** needs no tracker step. The moment entries are one group, a tracker bound on any member counts for all of them. If two members were already tracked with different remote entries on the same service, both bindings stay and the furthest-read one counts.

**Removing** a tracker unbinds it from every source in the group. Leaving a sibling's binding would keep the entry showing as tracked in the library filters even though its chip is gone.

**Splitting the group up** hands each in-library source its own copy of the bindings first, carrying the group's furthest-read progress, so both halves keep tracking on their own. That applies however you break it up: **Split** in the Manage sources sheet, the library's <icon name="unmerge"> action, **Remove from library**, or **Clear all merges** in <nav to="advanced">, which is two separate rows there, one for manga and one for novels. Two cases are skipped rather than guessed: a source that is not in your library, and a tracker whose linked remote entry disagrees across the group.

Turning the setting off gives each source its own tracking again. Existing bindings are left alone either way, so you can switch back.

::: tip Removing an entry from your library keeps its tracker rows
They are dropped only when the entry is deleted from the database, by **Clear database** in <nav to="advanced">. Re-adding a removed source brings its tracker back with it.
:::

## Refreshing every tracker at once

Open the three-dot menu in <nav to="main_library"> and tap **Refresh tracker data**.

Scores, statuses and remote progress are normally pulled when you open an entry, so an entry you have not opened lately can hold stale values, and the library can sort and filter on exactly those values. This pulls fresh data for every tracked entry in one pass, manga and light novels together, whichever library you are looking at.

It visits only entries carrying a tracker you are signed into, so an untracked library finishes immediately, and a merged entry refreshes every tracker bound anywhere in its group. When it finishes you get a count plus the names of any services that failed; the usual cause is a remote list item that no longer exists, which re-binding fixes. It is deliberately separate from the library update, which runs on a schedule, because this is a network call per bound tracker.

## General questions

### How do I log in to trackers?
1. Go to <nav to="tracking">.
1. Tap the desired tracker to begin login.

Which login you get depends on the service: most open your browser, a few ask for a username and password in the app, and RanobeDB takes a token you paste (or a sign-in page inside Reikai, if you prefer). NovelList and NovelUpdates only sign in on a page inside Reikai, because neither issues a token.

Each tracker you are signed in to with an account, except MDList, has a refresh button in its row, **Refresh tracker profile**. It reloads your account details, such as a changed nickname or score format, without signing out. It does not touch your tracked entries.

### What does Update source sites after migrating do?
Some extensions sync your reading to their own site once their own tracking setting is on. **Update source sites after migrating** in <nav to="tracking">, on by default, also tells those extensions when you migrate an entry, so the site follows the move. It has no effect on any other source.

### How do I set up tracking for each series?
1. Go into the series.
1. Tap the **Tracking** button.
1. Tap **Add tracking** for the desired service.

::: tip
Search with a different title if there is no match.
:::

### How do I log in with Kitsu?
* To log in with Kitsu, you need to use your email address as your username.

### Why is Kitsu's genre list shorter?
* If your Kitsu account still has its SFW filter on, Kitsu leaves its adult categories out before Reikai ever sees them, so **Fill from tracker** gives a Kitsu-bound entry fewer genres than another tracker would.
* Nothing in Reikai can bring them back. To get them, turn the SFW filter off in your Kitsu account settings.

### Can't find a series on a tracker?
* If you cannot find a series by name, look it up on the tracker's site and search for it in **Reikai** as `id:<id from series URL>`. Every tracker takes this except NovelUpdates, MDList and the enhanced trackers.
* On MyAnimeList you can also search your own list with `my:<series name>`.

### Finding tracked/untracked series in your library
* On your <nav to="main_library"> page, tap the **Filter** button (three-lines icon), then include or exclude **Tracked**.
* If you are logged into more than one tracker, toggle each tracker you want to include or exclude.
