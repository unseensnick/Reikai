---
title: Novel reader
titleTemplate: Reading
description: How to read light novels in Reikai, listen to them, change the font and clean up chapter text.
---

# Novel reader

Light novels open in the same reader as manga, drawn as text instead of pages.
This page covers what you can do while reading.
Every setting it mentions, with its default, is listed in [novel reader settings](/docs/guides/novel-reader-settings).

::: tabs
== Reading
<img
  src="/docs/novel-reader/scrolling.webp"
  alt="A novel chapter in the reader"
  width="270"
  height="600"
  loading="lazy"
  decoding="async"
/>
== Menu
<img
  src="/docs/novel-reader/menu.webp"
  alt="The novel reader's menu"
  width="270"
  height="600"
  loading="lazy"
  decoding="async"
/>
:::

Tap the middle of the screen to show the menu, and the gear icon in it to change settings without leaving the chapter.

## Choose how chapters are drawn

**Chapter display**, in <nav to="novel-reader"> under **Reading**, has two choices.

* **Native text** <Badge type="info" text="Default" /> lays the text out in the app.
* **WebView** shows the chapter as a web page. It keeps more of the chapter's own formatting, and it is the only mode where the chapter's own styling, scripts and fonts, and your own CSS and JavaScript snippets, can apply.

If a chapter looks wrong in one mode, try the other.
A novel can keep its own mode from the reader's settings sheet, under **For this series**, where **Default** follows the setting above. Switching there rebuilds the reader at the same place in the chapter.

## Read a page at a time

**Reading mode**, beside **Chapter display**, turns a chapter into pages, as an e-book reader does. A novel can keep its own mode from the reader's settings sheet, under **For this series**, where **Default** follows the setting. Switching there rebuilds the reader at the same place in the chapter.

<img
  src="/docs/novel-reader/paged.webp"
  alt="Paged reading, with the page slider in the menu"
  width="270"
  height="600"
  loading="lazy"
  decoding="async"
/>

* **Long strip** <Badge type="info" text="Default" /> scrolls the chapter as one long column.
* **Paged (left to right)** shows one screen of whole lines at a time. Tap the right side or swipe to the left to turn the page, as in the manga reader's paged mode, and the page slides across. The slider above the buttons shows the page you are on out of the chapter's pages.
* **Paged (right to left)** turns the pages the other way, so the left edge and a swipe to the right read on.

A page never cuts a line in half, and both rendering modes break pages in the same places. The marker between two chapters is a page of its own. Your place is the first line on the page, so after rotating or changing the text size you land on the page that holds it.

A picture is kept whole on one page: one that does not fit what is left of a page starts the next, and one taller than a page is shrunk to fit, unless that would make it narrower than half its size, in which case it keeps its width and continues across pages. Long-press a picture to open it full screen (in **Long strip** a tap does it), where you can zoom, turn it with **Rotate**, share it or save it. A saved picture goes into a folder named after the novel when **Save pages into separate folders** is on in the manga reader settings.

**Dual page view**, on the same tab while reading a page at a time, shows two pages side by side like an open book: **Always**, or **When wide** while the screen is wider than it is tall, as in the manga reader. A turn moves both pages, the slider shows the right one, and the marker between two chapters takes the whole width on its own. **Space between pages** sets the gap between the two. Reading right to left, the first page of the two is on the right. Text cannot be selected while two pages show.

Paged reading has its own tap zones, under **Paged** in <nav to="novel-reader">, and the volume keys turn pages too once **Volume keys** is on. It suits e-ink screens: turn off **Animate page transitions** for instant turns, and **Flash on page change**, which only appears while reading a page at a time, flashes the screen after each turn to clear ghosting. Auto-scroll turns a page every few seconds instead of scrolling.

## Read straight on to the next chapter

With **Continuous chapters** on, which it is by default, the next chapter appears below the one you are reading, so you can keep scrolling.
A marker names each boundary between chapters.
**Load the next chapter after reading** sets how far into a chapter you have to be before the next one is added, 95% by default.

Turn it off to read one chapter at a time.
While scrolling, **Swipe between chapters** lets you swipe sideways to move to the previous or next chapter. Reading a page at a time, a swipe always turns the page, and turning past a chapter's last page moves on to the next one.

## Read aloud

Reikai can read a chapter out loud with your device's text-to-speech engine.

1. Open a chapter and tap the middle of the screen.
1. Tap the **Read aloud** button on the bottom bar to show the controls.
1. Tap play, or **Read from here** (the eye icon) to start from what is on screen.

The controls are icons, and they stay on screen when the menu hides.
From left to right they are **Read from here**, **Previous paragraph**, **Play** or **Pause**, **Next paragraph** and **Sleep timer**.
To stop reading altogether, long-press the **Read aloud** button.

The sleep timer stops reading after 15, 30, 45 or 60 minutes, or at the **End of chapter**.
While it runs, the notification shows how long is left.

The voice, speed, pitch and highlighting are set in <nav to="novel-reader"> under **Read aloud**.
To keep going into the next chapter when one ends, turn on **Continue to the next chapter**.

Reading aloud keeps going when you leave the reader or switch apps, and with **Continue to the next chapter** on it carries on through the following chapters.
Tapping the notification, **Continue** in the library, a History row, continue reading from Statistics, or **Resume** on the novel's page opens the reader on the paragraph being read.
Opening a different chapter of the same novel, or the novel from one source while it reads the whole series (or the reverse), stops reading aloud; starting it in another novel replaces it.
To stop, tap the notification's close button or swipe the notification away; left paused for half an hour, it stops by itself.

Your place moves with the voice, so reopening a chapter takes you to the paragraph being read, and a chapter read aloud to its end is marked read.
Brackets, quote marks, tildes, emoji and decorative symbols such as ♪ and ☆ are not read out; the words around them are. A line with no words in it, such as a scene break, is skipped.

## Fonts

Tap **Font** in <nav to="novel-reader"> to open the font list.
It shows **Built in** fonts and **Your fonts**, each drawn in its own face.

To add a font, tap **Add font**, then either:

* **Import from device** to pick a TTF or OTF file you already have, or
* **Download** to search the Google Fonts library. Type a name in **Font name** and tap a match, or tap **Download** to fetch the name as typed.

A font you add is selected straight away and works in both rendering modes.
Searching Google Fonts needs a connection, but a font you already added works offline.
Fonts are kept in a `fonts` folder in your storage location, so they survive a reinstall.

To remove one, tap the bin icon beside it under **Your fonts**.
If it was in use, the reader goes back to **Default**.

The **Font** row in the reader's settings sheet picks from the same list, but cannot add fonts.

## Tidy up chapter text

Some sources send chapters with clutter in them.
The **Chapter text** section of <nav to="novel-reader"> can clean that up before a chapter is shown:

* **Hide repeated chapter title** drops a heading that just repeats the chapter's name.
* **Block images and video** skips media the chapter embeds.
* **Split walls of text** adds paragraph breaks to a chapter that arrives as one block.
* **Force lowercase** shows the whole chapter in lowercase.

**Remove blank lines between paragraphs**, under **Chapter text**, strips blank space some sources leave between paragraphs.

## Find and replace

Find and replace rewrites words or phrases in every chapter before you see it, for example to fix a name a translation keeps getting wrong.
It works in both rendering modes.

1. Go to <nav to="novel-reader"> and tap **Find and replace**.
1. Tap **Add**.
1. Give the rule a **Name**, type what to **Find**, and what to **Replace with**. Leave **Replace with** empty to remove the text.
1. Use **Sample text** to check what the rule does, then tap **Save**.

**Whole words only** and **Match case** narrow what the rule matches.
**Find with a pattern** lets you write a regular expression instead of plain text.

Tap the circle beside a rule to switch it off without deleting it, or the bin icon to delete it.

## Search chapter text

You can search the text of a novel's downloaded chapters, for example to find where a character first appeared.

1. Open the novel's page.
1. Open <nav to="overflow"> and tap **Search chapter text**. It appears for a local novel, and for any other novel while it has downloaded chapters and its source is installed.
1. Type what to find and search.

Each result shows the chapter, how many matches it has and a snippet around them.
Tap a snippet to open the chapter near that match. Tap the chapter title to open at your saved position.
**Find with a pattern**, **Whole words only** and **Match case** work as they do in find and replace.

Only downloaded chapters are searched.
On a [merged series](/docs/multi-source), the search covers the source you are viewing, or every source when you are on **All**.
