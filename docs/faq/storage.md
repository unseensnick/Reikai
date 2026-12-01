---
title: Storage
titleTemplate: Frequently Asked Questions
description: Understanding Storage Permissions.
---

# Storage location

Reikai manages several things within a selected storage location, including automatic backups, chapter downloads, the Local source, novel chapter downloads (`novel_downloads`), the reader fonts you add (`fonts`) and your local novels (`localnovels`).

::: tip Selecting a storage location
Keep the following in mind when setting up your Storage location:
* Create a "Reikai" folder at the top-level of your storage (ex. `/Internal Storage/Reikai/`).
* Do not pick your device's **Download** folder or the top level of your storage or SD card. On Android 11 and newer, the folder picker does not allow these, so pick the "Reikai" folder you made instead.
* When selecting your storage location during the setup process, give access to the "Reikai" folder, not the folders within.
:::

The following illustrates the folder structure:

:::info Example
<div class="tree">
  <ul>
    <img src="/docs/img/folder.svg" alt="Folder" class="tree-icon icon-folder">
    <span class="folder root">[your selected storage location]</span>
    <li>
      <img src="/docs/img/folder.svg" alt="Folder" class="tree-icon icon-folder">
      <span class="folder main">autobackup</span>
      <ul>
        <li>
          <img src="/docs/img/reikai-64px.png" alt="File" class="tree-icon icon-reikai">
          <span class="file jpg">app.reikai_yyyy-mm-dd_hh-mm<span class="file-extension">.tachibk</span></span>
        </li>
        <li>
          <img src="/docs/img/reikai-64px.png" alt="File" class="tree-icon icon-reikai">
          <span>...</span>
        </li>
      </ul>
    </li>
    <li>
      <img src="/docs/img/folder.svg" alt="Folder" class="tree-icon icon-folder">
      <span class="folder main">downloads</span>
      <ul>
        <li>
          <img src="/docs/img/folder.svg" alt="Folder" class="tree-icon icon-folder">
          <span class="folder dynamic">Source name (LANG)</span>
            <ul>
              <li>
                <img src="/docs/img/folder.svg" alt="Folder" class="tree-icon icon-folder">
                <span class="folder dynamic">Series title</span>
                <ul>
                  <li>
                    <img src="/docs/img/zip.svg" alt="Compressed File" class="tree-icon icon-cbz">
                    <span class="file cbz">Chapter01<span class="file-extension">.cbz</span></span>
                  </li>
                  <li>
                    <img src="/docs/img/zip.svg" alt="Compressed File" class="tree-icon icon-cbz">
                    <span class="file cbz">...</span>
                  </li>
                </ul>
              </li>
              <li>
                <img src="/docs/img/folder.svg" alt="Folder" class="tree-icon icon-folder">
                <span class="folder dynamic">Other series title</span>
                <ul>
                  <li>
                    <img src="/docs/img/zip.svg" alt="Compressed File" class="tree-icon icon-cbz">
                    <span class="file cbz">Chapter01<span class="file-extension">.cbz</span></span>
                  </li>
                </ul>
              </li>
            </ul>
        </li>
      </ul>
    </li>
    <li>
      <img src="/docs/img/folder.svg" alt="Folder" class="tree-icon icon-folder">
      <span class="folder main">local</span>
      <ul>
        <li>
          <img src="/docs/img/folder.svg" alt="Folder" class="tree-icon icon-folder">
          <span class="folder dynamic">Series title</span>
          <ul>
            <li>
              <img src="/docs/img/zip.svg" alt="Compressed File" class="tree-icon icon-cbz">
              <span class="file cbz">Chapter01<span class="file-extension">.cbz</span></span>
            </li>
            <li>
              <img src="/docs/img/zip.svg" alt="Compressed File" class="tree-icon icon-cbz">
              <span class="file cbz">...</span>
            </li>
          </ul>
        </li>
        <li>
          <img src="/docs/img/folder.svg" alt="Folder" class="tree-icon icon-folder">
          <span class="folder dynamic">Other series title</span>
          <ul>
            <li>
              <img src="/docs/img/zip.svg" alt="Compressed File" class="tree-icon icon-cbz">
              <span class="file cbz">Chapter01<span class="file-extension">.cbz</span></span>
            </li>
          </ul>
        </li>
      </ul>
    </li>
    <li>
      <img src="/docs/img/folder.svg" alt="Folder" class="tree-icon icon-folder">
      <span class="folder main">novel_downloads</span>
    </li>
    <li>
      <img src="/docs/img/folder.svg" alt="Folder" class="tree-icon icon-folder">
      <span class="folder main">fonts</span>
    </li>
    <li>
      <img src="/docs/img/folder.svg" alt="Folder" class="tree-icon icon-folder">
      <span class="folder main">localnovels</span>
    </li>
  </ul>
</div>
:::

Three more folders are created beside these. **`fonts`** holds the fonts you import or download for the novel reader. **`localnovels`** holds your own light novels (see [Local source](/docs/guides/local-source/)). **`novel_downloads`** follows a similar shape to `downloads`, `novel_downloads/Source/Novel title/`, with each chapter saved as an `.html` file rather than an archive of images. The source folder carries the source's id and name (see [how downloads are organized](/docs/faq/downloads#how-are-downloads-organized-on-the-filesystem)).

Backup file name prefixes are unique for the app to avoid potential collisions between forks.

## Migrating from Tachiyomi v0.14.x or earlier

If you were using the default locations before, then simply select the existing `Tachiyomi` folder.

::: warning
If you have an existing `downloads` folder, you should be selecting its parent folder (if applicable; avoid choosing the root of your storage) or you should move your downloads to a new location.

Note the illustrated example above where `downloads` is a folder _within_ the location being set, and the individual source folders are _within_ that `downloads` folder.
:::

If you need to change your storage location or have moved files around from outside the app, you may need to force the app to recheck for the files by going to <nav to="advanced"> then **Reindex downloads**.

## Scoped Storage

Since Android 11, most apps are enforced to use [Scoped Storage](https://developer.android.com/about/versions/11/privacy/storage) for better security for users so that apps cannot read everything on the device.

**Scoped Storage**'s introduction affects various storage-related functions in **Reikai**.
These functions may become slower due to **Scoped Storage**'s inherent latency, as discussed in detail [here on Scoped Storage](https://www.xda-developers.com/android-q-storage-access-framework-scoped-storage/).

This can impact tasks like deleting chapters, library loading times, accessing local files like downloads or the local source, and more. As always, using internal storage is recommended over SD cards if latency is of concern.
