package reikai.novel.content

import androidx.annotation.WorkerThread

/**
 * Stage order is user-visible and fixed: strip title, normalize, remove extra spacing, regex
 * replacements, auto-split, lowercase, sanitize. Each stage sees what the previous one produced (a
 * regex rule matches post-normalization markup, auto-split counts words after those rules ran), so
 * reordering changes the rendered output for some chapters. Translation runs between [prepare] and
 * [finish], so the user's rules match the source language and auto-split counts the translation's words.
 */
object NovelContentPipeline {

    /** [isActive] lets a cancelled load escape a user regex that never finishes. */
    @WorkerThread
    fun process(raw: String, config: NovelContentConfig, isActive: () -> Boolean = { true }): NovelChapterContent =
        finish(prepare(raw, config, isActive), config)

    /** The stages before translation: title strip, normalize, extra spacing, the user's regex rules. */
    @WorkerThread
    fun prepare(raw: String, config: NovelContentConfig, isActive: () -> Boolean = { true }): NovelChapterContent {
        var content = raw
        val plainTextMode = NovelHtmlUtils.isPlainTextChapter(config.chapterUrl)

        if (config.hideTitle) {
            content = NovelHtmlUtils.stripChapterTitle(content, config.chapterName)
        }

        content = if (plainTextMode) {
            NovelHtmlUtils.normalizePlainTextContent(content)
        } else {
            NovelHtmlUtils.normalizeContentForHtml(content, config.chapterUrl)
        }

        // Before the user's own rules, so a rule matches the markup they can see rather than the
        // padding a source happened to ship.
        if (config.removeExtraSpacing && !plainTextMode) {
            content = NovelHtmlUtils.removeExtraParagraphSpacing(content)
        }

        content = NovelRegexReplacements.apply(content, config.regexRulesJson, isActive)
        return NovelChapterContent(text = content, isPlainText = plainTextMode)
    }

    /** The stages after translation: auto-split, lowercase, bare paragraphs, sanitize; by [prepared]'s own kind. */
    @WorkerThread
    fun finish(prepared: NovelChapterContent, config: NovelContentConfig): NovelChapterContent {
        var content = prepared.text
        val plainTextMode = prepared.isPlainText

        // Before lowercasing, which would hide every sentence end: a full stop followed by a lower-case
        // word is not one.
        if (config.autoSplit) {
            content = NovelTextSplitter.splitText(
                text = content,
                wordCount = config.autoSplitWordCount,
                isHtml = !plainTextMode,
            )
        }

        if (config.forceLowercase) {
            content = if (plainTextMode) content.lowercase() else NovelHtmlUtils.lowercaseText(content)
        }

        if (!plainTextMode) {
            // Before the sanitiser, which must see the markup it lets through as the final markup.
            content = NovelHtmlUtils.wrapBareParagraphs(content)
            content = NovelHtmlUtils.sanitizeForRender(
                content,
                target = config.target,
                keepEmbeddedCss = config.keepEmbeddedCss,
                keepEmbeddedJs = config.keepEmbeddedJs,
                blockMedia = config.blockMedia,
            )
        }

        return NovelChapterContent(text = content, isPlainText = plainTextMode)
    }
}
