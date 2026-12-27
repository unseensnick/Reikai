<div align="center">

<a href="https://github.com/unseensnick/Reikai">
    <img src="./.github/readme-images/app-icon.webp" alt="Reikai logo" height="200px" width="200px" />
</a>

# Reikai

### One library for manga and light novels

A free and open source reader for Android, built on Mihon.

| Releases | Preview |
| :---: | :---: |
| [![Stable](https://img.shields.io/github/v/release/unseensnick/Reikai?maxAge=3600&label=Stable&labelColor=06599d&color=043b69)](https://github.com/unseensnick/Reikai/releases) [![Stable downloads](https://img.shields.io/github/downloads/unseensnick/Reikai/total?maxAge=3600&label=Downloads&labelColor=27303D&color=0D1117&logo=github&logoColor=FFFFFF)](https://github.com/unseensnick/Reikai/releases) | [![Preview](https://img.shields.io/github/v/release/unseensnick/Reikai-preview?maxAge=3600&label=Preview&labelColor=2c2c47&color=1c1c39)](https://github.com/unseensnick/Reikai-preview/releases) [![Preview downloads](https://img.shields.io/github/downloads/unseensnick/Reikai-preview/total?maxAge=3600&label=Downloads&labelColor=27303D&color=0D1117&logo=github&logoColor=FFFFFF)](https://github.com/unseensnick/Reikai-preview/releases) |

*Requires Android 8.0 or higher.*

[![CI](https://github.com/unseensnick/Reikai/actions/workflows/build_check.yml/badge.svg?labelColor=27303D)](https://github.com/unseensnick/Reikai/actions/workflows/build_check.yml) [![License: Apache-2.0](https://img.shields.io/github/license/unseensnick/Reikai?labelColor=27303D&color=0877d2)](/LICENSE) [![Discord server](https://img.shields.io/badge/Discord-Join-7389D8?labelColor=6A7EC2&logo=discord&logoColor=FFFFFF)](https://discord.gg/5CRyJeHPmN)

<img src="./.github/readme-images/screens.webp" alt="screenshots" />

## About

Reikai (霊界, "spirit world") is a personal manga and light-novel reader for Android, built on [Mihon](https://github.com/mihonapp/mihon) (Tachiyomi lineage). It started as a fork of [Yōkai](https://github.com/null2264/yokai) and was later rebased onto Mihon.

Two things set it apart from the lineage: **manga and light novels share one library** as equal content types, with the same layout and interactions; and it adds **multi-source power features** the lineage lacks, like folding the same series from several sources into a single entry, and sorting your categories rather than only dragging them.

It is built first for my own daily use, so development is sporadic and the feature set follows my taste rather than a broad roadmap. It rides Mihon's actively maintained base for the core reader and layers these features on top.

**New here? Start at [reikai.app](https://reikai.app)**: what Reikai is, how updates work, where to download safely, and how sources behave.

## Features

<div align="left">

### Reikai's own features

- `Merged series` (manga + novels): fold same-title entries from different sources into one card, with a per-source switcher. ([docs](https://reikai.app/docs/multi-source))
- `Manual merge / unmerge`: group entries by hand when titles differ, or split a group apart. ([docs](https://reikai.app/docs/multi-source))
- `Merge-aware reading`: read a merged series through every source, one unified chapter list. ([docs](https://reikai.app/docs/multi-source#reading-a-group))
- `Tracker sync` across grouped sources: a tracker on one source is shared across the group. ([docs](https://reikai.app/docs/guides/tracking))
- `Category sort order` + `bulk delete`: order categories, and multi-delete with undo. ([docs](https://reikai.app/docs/guides/categories))
- `Light novels`, first-class: a full Novels library equal to manga; [LNReader](https://github.com/LNReader/lnreader)-format plugins on a headless QuickJS host, [Tsundoku](https://github.com/tsundoku-otaku/tsundoku) and [IReader](https://github.com/IReaderorg/IReader) novel extension apps, and your own EPUB files through a local source; a reader that renders chapters natively or in a WebView; and track novels on AniList, MyAnimeList, MangaUpdates, Kitsu, Shikimori, Hikka and MangaBaka, plus the novel-first [RanobeDB](https://ranobedb.org/), [NovelList](https://www.novellist.co/) and [NovelUpdates](https://www.novelupdates.com/). ([docs](https://reikai.app/docs/guides/tracking))
- `Taste-profile recommendations`: rank the related row by your tracked-tag preferences. ([docs](https://reikai.app/docs/related-mangas#your-taste-profile))
- `Cloudflare bypass` support: route a blocked source through a self-hosted proxy ([Solverr](https://github.com/unseensnick/Solverr) recommended, or Byparr / FlareSolverr). ([docs](https://reikai.app/docs/flaresolverr))
- `Library update errors`: a list of entries that failed their last update, recorded by default and switchable off under Settings -> Library (Keep a list of failed updates).

<details>
<summary><strong>From Yōkai</strong></summary>

Carried over from [Yōkai](https://github.com/null2264/yokai) (Reikai's previous base, a [TachiyomiJ2K](https://github.com/Jays2Kings/tachiyomiJ2K)-lineage fork), re-typed onto Mihon:

- `Single-list library` + `category hopper`: a flat library layout with quick category jumping.
- `Dynamic grouping`: regroup the library on the fly by tag, author, source, status and more.
- `Cover-color theming`: tint the details screen from the cover art.

</details>

<details>
<summary><strong>Adapted from Komikku</strong></summary>

Ported from [Komikku](https://github.com/komikku-app/komikku) (a Mihon fork), re-typed onto Mihon and extended:

- `Related-mangas carousel`: similar titles below the description, with Reikai's taste layer above them. ([docs](https://reikai.app/docs/related-mangas))
- `Adult content sources`: built-in sources, browse, tag search, metadata, account settings and backup. Off by default. ([docs](https://reikai.app/docs/adult-sources))
- `Enhanced source support`: sign in to one of the most-used manga sources for source-native details, follows browse, two-way library sync, and its built-in `MDList` tracker.
- `Edit info` (manga + novels): edit an entry's title, author, cover, description, tags and status, with `Fill from tracker` to autofill them. Reikai unifies it across both types and keeps the source's own values intact.
- `Auto webtoon mode`: manhwa, manhua and webtoons open in webtoon mode on their own, going by tags and source name. On by default. ([FAQ](https://reikai.app/docs/faq/reader#i-turned-on-auto-webtoon-mode-but-a-manhwa-still-opens-paged-why))
- `Saved searches` and the `Feed tab`: save any source's filters as a named search, then build a Browse tab of one row per source or saved search showing what it has right now. Off by default.

</details>

<details>
<summary><strong>From the Mihon base</strong></summary>

The core manga experience is Mihon's (Tachiyomi lineage):

- Local reading of downloaded content.
- A configurable reader with multiple viewers, reading directions, and settings.
- Tracker support: [MyAnimeList](https://myanimelist.net/), [AniList](https://anilist.co/), [Kitsu](https://kitsu.app/), [MangaUpdates](https://www.mangaupdates.com/), [Shikimori](https://shikimori.io), [Bangumi](https://bgm.tv/), [Hikka](https://hikka.io/), [MangaBaka](https://mangabaka.org/), and the Comick tracker.
- Categories to organize your library.
- Light and dark themes.
- Scheduled library updates.
- Local backups, or to your own cloud storage.
- Third-party extensions and repository management.

</details>

</div>

## Issues, Feature Requests and Contributing

<div align="left">

This is a personal fork: pull requests are welcome, but a PR may take a while and might not be merged if it doesn't fit the fork's direction. For anything beyond a small fix, raise it first.

**New here? Start at [reikai.app](https://reikai.app).** Still stuck? Ask in [Q&A](https://github.com/unseensnick/Reikai/discussions/categories/q-a) or on the [Discord server](https://discord.gg/5CRyJeHPmN).

<details><summary><strong>Bugs</strong></summary>

* Include your Reikai version (More → About → Version), Android version, and device.
* Check the [changelog](https://github.com/unseensnick/Reikai/releases) and [open issues](https://github.com/unseensnick/Reikai/issues) first; it may already be fixed or tracked.
* Include steps to reproduce (if not obvious) and a screenshot if it helps.
* If it could be device-dependent, try another device if you can.

Use the [bug report form](https://github.com/unseensnick/Reikai/issues/new?template=2_report_issue.yml) to submit a bug.
</details>

<details><summary><strong>Feature ideas and questions</strong></summary>

Open a [Discussion](https://github.com/unseensnick/Reikai/discussions). Reikai is shaped around one person's use, so a request might be built as asked, built as a variation that fits better, or not built at all; talking it through first is the most useful path.
</details>

<details><summary><strong>Contributing</strong></summary>

See [CONTRIBUTING.md](./CONTRIBUTING.md). Reikai does not maintain or fix extensions/sources; problems with a specific source or extension are out of scope.
</details>

<details><summary><strong>Code of Conduct</strong></summary>

See [CODE_OF_CONDUCT.md](./CODE_OF_CONDUCT.md).
</details>

</div>

## Acknowledgements

<div align="left">

Reikai is a personal fork and stands on the work of the projects it builds on and borrows from:

- [Mihon](https://github.com/mihonapp/mihon): the base it is built on.
- [Yōkai](https://github.com/null2264/yokai): the previous base, where several of the features were first built.
- [TachiyomiJ2K](https://github.com/Jays2Kings/tachiyomiJ2K): the single-list library and dynamic-grouping experience.
- [Komikku](https://github.com/komikku-app/komikku): the related-mangas carousel, the adult-source subsystem, the enhanced source and its tracker, the edit-info editor, library tag search, and auto webtoon mode.
- [LNReader](https://github.com/LNReader/lnreader): the light-novel plugin format, which Reikai runs on its own host.
- [Tsundoku](https://github.com/tsundoku-otaku/tsundoku): the novel reader's native text renderer and chapter content pipeline, its novel extension apps and their source-side tracking, novel chapter-date parsing, plugin text sanitizing, and browse paging behaviour.
- [IReader](https://github.com/IReaderorg/IReader): its novel extensions, through its source API, and their page fetch from the browser.
- [TachiyomiSY](https://github.com/jobobby04/TachiyomiSY) for manga page previews and account favorites backup checks.
- [Tachiyomi](https://github.com/tachiyomiorg) and its wider community, where the lineage began.

Thanks to everyone who contributed to those projects.

</div>

## Disclaimer

The developer of this application does not have any affiliation with the content providers available, and this application hosts zero content.

## License

<pre>
Copyright © 2015 Javier Tomás
Copyright © 2024 Mihon Open Source Project
Copyright © 2026 unseensnick

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
</pre>

</div>
