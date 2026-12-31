---
title: Backups
description: Backups helps you prevent losing your library if something happens.
---

# Backups

_Dev record: [data-and-backup.md](../dev/subsystems/data-and-backup.md); the streaming divergence in [upstream-sync.md](../dev/upstream-sync.md). Doc map: [README.md](../README.md)._

Backups can be created to save your library data and app settings.
You can transfer and restore backup files between devices, and between **Reikai** and other apps in the same lineage.

::: tip How to create a backup
1. Go to <nav to="data-and-storage">.
1. Select **Create backup** and choose a location to save it.

<img
  class="only-light"
  src="/docs/guides/backups/backup.light.webp"
  alt="Backup and restore"
  width="414"
  height="118"
  loading="lazy"
  decoding="async"
/>
<img
  class="only-dark"
  src="/docs/guides/backups/backup.dark.webp"
  alt="Backup and restore"
  width="414"
  height="118"
  loading="lazy"
  decoding="async"
/>
:::

## General backup details

### What is included in a backup?
Backups (with pre-selected items) will contain the following:

One backup covers both libraries: everything below applies to manga and light novels alike.

#### Library data
- **Library entries**
- **Manga** and **Novels** - Back up one library without the other, which also makes the file smaller
- **Chapters** - Chapter data for saved entries
- **Tracking** - Trackers added to individual saved entries
- **History** - Read history for saved entries
- **Categories**
- **Custom entry info** - The title, author, cover and tags you edited yourself, kept apart from the source's own values
- **All read entries** - Keeps data for entries you read but did not save

The sources behind each [merged series](/docs/multi-source) are saved as source-and-address references, so they rebuild correctly even onto a fresh install. They ride along with **Library entries** and have no checkbox of their own.

#### Settings data
- **App settings** - Including the reader fonts you imported or downloaded, so the font you picked is there after a restore
- **Extension stores** - Your extension and plugin repos, plus the list of installed [extension apps](/docs/faq/browse/extensions#extension-apps-and-plugins), manga and novel, and your light-novel plugins
- **Source settings**
- **Feed and saved searches** - The searches you saved on a source, and the Browse feed built on them
- **Include sensitive settings** - Saved sign-ins: tracker logins, the FlareSolverr sign-in, and source and plugin site sign-ins. A restore never applies the FlareSolverr settings. Not included by default, and can only be ticked while App settings or Source settings is ticked

### What is not included in a backup?
- **Extension files**. Only the list of installed extension apps and the addresses of your plugins are saved
- **Downloaded chapter files** including [local source](/docs/guides/local-source/) chapters
- **Custom cover images** you picked from your device. A cover URL you typed in Edit info is kept, under **Custom entry info**
- **Cached cover images**, which are re-downloaded on demand
- **Android permissions** granted to the app, which you re-grant on the new install

::: tip
To convert your backups to JSON or to view and edit the information outside of the app, you can try [Mihon Backup Viewer](https://github.com/Animeboynz/Mihon-Backup-Viewer), a third-party tool built for Mihon's format. It may not show or keep data only Reikai stores, such as your light novels, so keep the original file before restoring one it edited.
:::

## Restoring a backup
Restore a compatible backup file in <nav to="data-and-storage">.

If a source reuses a link for a different chapter, your progress stays with the link until you separate the two: open **Unavailable chapters**, tap the chapter under **Changed by the source** and choose **This is a new chapter**. Check **Last restore report** for unresolved matches. When Reikai cannot tell which edit is newer, it keeps local choices such as marking a chapter unread or removing a bookmark.

### Restoring an LNReader backup
Pick an LNReader backup (`lnreader_backup_….zip`) with **Restore backup** too. Its library novels come across with their read chapters, bookmarks, reading progress, history and categories, and LNReader's plugins are offered for install from the plugin repos you added, like any backup's missing extensions. Local novels are listed instead, since their files stay in LNReader, and downloaded chapters, covers LNReader saved itself and LNReader's settings are left behind. A novel you already have keeps its own read chapters and progress, adding LNReader's where they are further along. A novel whose source has changed its web addresses since you added it, as some do when they move to a new domain, opens to errors here as it would in LNReader after a refresh; migrate it to the same source to pick up the new addresses.

::: tip
To ensure a smooth restoration process, remember to:

1. Log into the [Tracking services](/docs/guides/tracking) you previously used.
1. Check the repos on the Restore screen. A backup file could come from anyone, so a repo it brings back is never trusted on its own: each one shows with its address and, for an extension store, its signing key, and comes back only if you tick **Trust this repo**.

With **Missing extensions** on, the restore then installs the backup's extension apps and light-novel plugins this install lacks, from the repos you already had and the ones you trusted, one at a time. Android asks you to confirm each app unless you chose another installer. The Restore screen also names anything no repo lists, so you can install it by hand, beside any missing sources and trackers you are not logged into. With it off, the screen names the missing ones your repos list, to install later.
:::

<img
  class="only-light"
  src="/docs/guides/backups/restore.light.webp"
  alt="The Restore screen, with a repo from the backup to trust"
  width="414"
  height="724"
  loading="lazy"
  decoding="async"
/>
<img
  class="only-dark"
  src="/docs/guides/backups/restore.dark.webp"
  alt="The Restore screen, with a repo from the backup to trust"
  width="414"
  height="724"
  loading="lazy"
  decoding="async"
/>

Entries from an extension you have not installed yet reappear in your library but cannot fetch
chapters until you install it. A repo that has nothing to install still shows on the Restore screen,
since trusting it there is how it comes back.

### Transferring downloads to a new installation
During the setup or after restoring a backup to **Reikai**:
1. In <nav to="data-and-storage">, double-check your specified [Storage location](/docs/faq/storage) that **Reikai** has access to.
1. Transfer or move your previously downloaded chapters into your set Storage location: manga into its "downloads" folder, light novels into its "novel_downloads" folder.
1. In <nav to="advanced">, tap on "Reindex downloads" to rescan your downloaded chapters.

## Suggestions for backups

### Enabling automatic backups
It is highly recommended to enable automatic backups to ensure you can recover in case of any issues.

::: tip How to enable automatic backups
1. Go to <nav to="data-and-storage">.
1. Check **Automatic backup frequency**. It is on by default, every 12 hours, and you can change how often it runs or turn it off.
- Automatic backup files can be found in your specified [Storage location](/docs/faq/storage)'s "autobackup" folder.
- In case of an error or issue, this allows you to retain a recent copy of your library data.

<img
  class="only-light"
  src="/docs/guides/backups/automatic_backups.light.webp"
  alt="Automatic backups"
  width="414"
  height="326"
  loading="lazy"
  decoding="async"
/>
<img
  class="only-dark"
  src="/docs/guides/backups/automatic_backups.dark.webp"
  alt="Automatic backups"
  width="414"
  height="326"
  loading="lazy"
  decoding="async"
/>
:::

### Syncing backups with external cloud services
Cross device sync in **Reikai** is not currently available, but users can use
[FolderSync](https://play.google.com/store/apps/details?id=dk.tacit.android.foldersync.lite)
in order to sync backup files to Drive automatically with the following steps:

1. Install the FolderSync app from the link above.
1. Enable [Automatic Backups](/docs/guides/backups#enabling-automatic-backups) and set it to your desired frequency.
1. In the FolderSync app, navigate and select the "autobackup" folder to begin syncing to your preferred cloud service.
1. On your second device, download the latest backup from your cloud service to restore into **Reikai**.

Users who are familiar with [Autosync for Google Drive](https://play.google.com/store/apps/details?id=com.ttxapps.drivesync)
or [Tasker](https://play.google.com/store/apps/details?id=net.dinglisch.android.taskerm) can setup auto sync of their backups similarly.

## Exporting a list of your library

A backup is for restoring into the app. For a list you can read or open in a spreadsheet, use **Library List** under **Export** in <nav to="data-and-storage">.

Pick the columns, **Title**, **Author** and **Artist** (all ticked to start), tap **Save** and choose where to save the file. It is a CSV file, `reikai_library.csv` unless you rename it, with one line per entry and no header row: your manga first, then your light novels. A merged series is listed once, and titles and names you changed with Edit info are written as you changed them.

## Backups from other apps

**Reikai** uses Mihon's backup format, so a `.tachibk` backup from Mihon, Yōkai and several other forks restores here, and a backup made here carries your manga to them.
What comes across each way, and the steps for moving to Reikai, are in [Before you upgrade](/docs/before-you-upgrade#from-yokai-yokai-y2k-or-another-fork).
Restoring one of these backups [groups series that share a title](/docs/multi-source#restoring-a-backup-from-another-app).
