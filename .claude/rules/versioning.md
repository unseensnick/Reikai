---
paths:
  - "app/src/main/java/mihon/core/migration/**"
  - "app/build.gradle.kts"
  - "data/src/main/sqldelight/**"
---

# Versioning during a cycle

- New work lands its CHANGELOG entries under `[Unreleased]` and normally bumps nothing: `versionCode` / `versionName` move only at release-cut (see the `feedback_version_bumps` memory). **Standing exception:** a version-gated data migration is a no-op until the shipped `versionCode` reaches its gate, so adding one bumps `versionCode` mid-cycle to make it fire in dev / preview builds and be testable. That is why the 0.4.0 cycle climbed from 0.3.2's `185` to `200` before the cut took it to `201`.
- **The bump rule covers `mihon.core.migration` only, never a SQLDelight `.sqm`.** A schema migration runs off the database's own `user_version` against the derived `Database.Schema.version` (`DatabaseBindings.providesSqlDriver` in `:data` hands the driver `schema = Database.Schema`), so adding the next-numbered `.sqm` is the whole change and `versionCode` stays put. Verified on an upgraded database, 2026-08-14.
- **Each preference migration gates on its own `versionCode`, never a reused one.** The current top is `LearnedNameLanguageMigration` (`version = 217f`) on `versionCode 217`, with `LocalSeriesLanguageMigration` at 216, moved up from 206 so an upgrade from 0.5.2, shipped as 206, still runs it, with `CustomHttpTemplatePrivateMigration` at 215 and `ImprovePromptColumnMigration` at 214; `ChapterNameFoldMigration` sits at 213, moved up from 212 so nightlies that ran its first form at 212 run it again; grep `override val version` under `mihon/core/migration/migrations/` for the ones below it. A new migration gates on 218+ and bumps `versionCode` to match.
