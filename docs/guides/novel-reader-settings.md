---
title: Novel reader settings
titleTemplate: Reference
description: The settings in Settings -> Novel reader, with their defaults.
---

# Novel reader settings

The settings in <nav to="novel-reader">, with their defaults.
For how to use the novel reader (rendering modes, read aloud, fonts, find and replace), see the [novel reader guide](/docs/novel-reader).
Manga has its own screen, covered in [manga reader settings](/docs/guides/reader-settings).

Most of these can also be changed while reading: open a chapter, tap the middle of the screen, and press the gear icon.

## Reading

### Chapter display <Badge type="info" text="Native text" />
How a chapter is drawn. **Native text** lays the text out in the app. **WebView** renders the chapter as a web page, which keeps more of its own formatting and unlocks the styling options under **Chapter text**; its CSS and JavaScript snippets sit under **WebView mode** whichever you pick. A novel can keep its own choice from the reader's settings sheet, under **For this series**, where **Default** follows this setting. Changing it either way rebuilds the reader at the same place in the chapter.

### Reading mode <Badge type="info" text="Long strip" />
**Long strip** scrolls the chapter. **Paged (left to right)** and **Paged (right to left)** show a screen of whole lines at a time and turn it with a tap, a swipe or a volume key, in that direction. A novel can keep its own choice from the reader's settings sheet, under **For this series**, or from the **Reading mode** button once you add it under **Bottom bar buttons**; **Default** follows this setting. Changing it either way rebuilds the reader at the same place in the chapter.

### Dual page view <Badge type="info" text="Never" />
Shown for the **Paged** reading modes. **Always** shows two pages side by side, and **When wide** does so only while the screen is wider than it is tall.

### Space between pages <Badge type="info" text="0%" />
The space between the two pages, as a share of a page's width, from 0% to 20%. Shown while **Dual page view** is not **Never** and the reading mode is **Paged**.

### Select text by long press <Badge type="info" text="Off" />
Lets you select and copy text. Under **Native text**, links stop responding to taps once this is on. Like **Chapter display**, it takes effect at once. Text cannot be selected while **Dual page view** shows two pages side by side, so the switch is hidden then: in the reader while two pages show, and here while **Dual page view** is **Always** and the reading mode is **Paged**.

### Continuous chapters <Badge type="info" text="On" />
Scrolls straight on into the next chapter. Off makes each chapter its own page.

### Always show chapter transition <Badge type="info" text="On" />
Shows the marker between two chapters every time, not only where chapters are missing. Only shown while **Continuous chapters** is on.

### Load the next chapter after reading <Badge type="info" text="95%" />
How far into a chapter you have to read before the next one appears below it. A chapter shorter than the screen adds the next one straight away. Only shown while **Continuous chapters** is on.

### Show reading mode <Badge type="info" text="On" />
Briefly show the current reading mode when the reader is opened. Separate from the manga reader's switch.

### Show tap zones overlay <Badge type="info" text="Off" />
Briefly shows the tap zones when the reader opens. The overlay always shows when you change the layout you are reading with; this only adds it on opening. Hidden while both the **Paged** and the **Long strip** tap zones are **Disabled**.

### Skip chapters marked read <Badge type="info" text="Off" />
Skips over already read chapters while reading.

### Skip filtered chapters <Badge type="info" text="On" />
Skips over filtered chapters while reading.

### Skip duplicate chapters <Badge type="info" text="Off" />
Skips copies of a chapter listed by the same source. The same number can refer to different volumes, languages or parts, so matching numbers alone do not make two chapters copies. With **Downloaded only** on, the reader keeps a copy on your device.

Merged novels also group copies across sources. When you reach a confirmed part, the reader prefers the same translation for later parts if it can identify a single matching copy. A download, a saved place or an explicit choice takes priority.

To see which chapters count as copies, turn on **Settings -> Advanced -> Show duplicate chapters the reader skips**. While it is on, select a chapter the rule gets wrong and pick **Show copies**, then **Keep separate**, or select several and pick **Same chapter**, from the menu at the top.

### Mark chapter read at <Badge type="info" text="97%" />
How far into a chapter you have to get before it counts as read.

### Mark chapter read when skipping ahead <Badge type="info" text="Off" />
When you jump to the next chapter, marks the one you skipped as read.

### Start auto-scroll when opening a chapter <Badge type="info" text="Off" />
Starts scrolling the text on its own each time you open the reader. The **Auto-scroll** checkbox in the reader's Controls tab, and the **Auto-scroll** button once you add it under **Bottom bar buttons**, start or stop it until you leave the reader without changing this setting. It pauses while the menu is open, while your finger is on the screen and during read aloud.

If the reader opens a different copy, it starts at the beginning and keeps that copy's saved place until you move or auto-scroll advances. A search result stays a preview until you move the page yourself.

### Auto-scroll speed <Badge type="info" text="1.0x" />
How fast auto-scroll moves the text. While reading a page at a time, **Auto-scroll page interval** <Badge type="info" text="5 s" /> takes its place: how long each page stays before auto-scroll turns it.

### Bottom bar buttons
Which buttons sit in the novel reader's bottom bar, and in what order. View chapters, rotation, text size, theme and read aloud are on by default. The settings gear can be moved like the others but not switched off. **Fill buttons that are on**, at the top of the list, draws Keep screen on, Bionic reading and the other on/off buttons as a dark square with a light icon while they are on (light on dark in a dark theme), which shows on black-and-white screens where the tint does not.

### Resume reading position <Badge type="info" text="Off" />
Reopens a chapter where you left it, even one already marked read.

## Display

### Default rotation <Badge type="info" text="Free" />
How the screen is oriented. It offers the same choices as the manga reader.

### Fullscreen <Badge type="info" text="On" />
Lets the page extend under the status and navigation bars.

### Show content in cutout area <Badge type="info" text="On" />
Draws the page into the camera cutout. Only available on a device with a cutout, while **Fullscreen** is on.

### Keep screen on <Badge type="info" text="Off" />
Keeps the screen from going to sleep while reading a novel.

### Show reading progress <Badge type="info" text="On" />
Shows how far through the chapter you are.

### Show time left in chapter <Badge type="info" text="Off" />
Shows how long the rest of the chapter should take at your own reading speed. It reads **Learning reading speed** until it has measured your pace, which takes a few pages of steady reading. Once a series has three finished chapters, it uses that series' own pace. While read aloud plays, it counts down at the voice's speed instead: the speed it learned from chapters you mostly listened to, then the one it measures within a minute of pressing play. With neither yet, it reads **Learning listening speed**.

### Progress size <Badge type="info" text="Default" />
How large the progress line at the bottom of the screen draws, from **Default** up to 2.5×. The manga reader has its own copy of this setting.

### Background behind progress <Badge type="info" text="Off" />
Draws the progress line on a strip of the page's colour, so the text under it never shows through.

### Chapter title <Badge type="info" text="Name" />
What the reader's bar calls the open chapter: its **Name**, its **Number**, or **Number and name**.

## Paged

What a tap does while **Reading mode** is one of the paged choices, kept apart from scrolling as the manga reader keeps its paged and long strip tap zones. A swipe sideways always turns the page here.

### Tap zones <Badge type="info" text="Right and Left" />
How a tap on the page is read. **Right and Left** turns the page back from the left side, forward from the right side (the other way round in **Paged (right to left)**), and opens the menu from the middle.

**Top and bottom**, **L shaped**, **Kindle-ish** and **Edge** divide the page into other zones that turn back, turn forward and open the menu. **Center**, **Large center** and **Bottom** draw only a menu zone, and a tap anywhere else is left to the page. **Disabled** shows or hides the menu wherever you tap.

### Invert tap zones <Badge type="info" text="None" />
Flips the zones horizontally, vertically or both. Hidden for layouts it would not change: **Disabled**, **Center** and **Large center**. **Top and bottom** and **Bottom** only flip vertically, and **Right and left** only horizontally.

### Bottom zone height <Badge type="info" text="12%" />
How tall the menu zone is. Only shown for the **Bottom** layout. One height serves both **Paged** and **Long strip**.

### Animate page transitions <Badge type="info" text="On" />
Slides each page across as it turns, as the manga reader does. Turn it off for instant turns, which suit e-ink screens.

## Long strip

What a tap does while **Reading mode** is **Long strip**.

### Tap zones <Badge type="info" text="Disabled" />
How a tap on the page is read. **Disabled** shows or hides the menu wherever you tap.

**Top and bottom**, **L shaped**, **Kindle-ish**, **Edge** and **Right and Left** divide the page into zones that scroll back, scroll forward and open the menu. **Center**, **Large center** and **Bottom** draw only a menu zone, and a tap anywhere else is left to the page, so reading does not flash the menu.

### Invert tap zones <Badge type="info" text="None" />
Flips the zones horizontally, vertically or both, as under **Paged**.

### Bottom zone height <Badge type="info" text="12%" />
The same setting as under **Paged**, shown for the **Bottom** layout.

### Swipe between chapters <Badge type="info" text="Off" />
Swipe sideways to move to the previous or next chapter.

## Text

### Font <Badge type="info" text="Default" />
Opens the font list, with **Built in** fonts and **Your fonts**, each drawn in its own face. **Default** is your device's font, or the source's own. Adding and removing fonts is covered in [the guide](/docs/novel-reader#fonts).

### Line spacing <Badge type="info" text="1.5x" />
The space between lines, as a multiple of the text size.

### Alignment <Badge type="info" text="Left" />
**Left**, **Center**, **Justify** or **Right**.

### Top, bottom, left and right margins
The space around the text. The top margin starts at 50 dp and the others at 16 dp.

### Paragraph indent <Badge type="info" text="0.0em" />
Indents the first line of every paragraph, as a multiple of your text size.

### Paragraph spacing <Badge type="info" text="1.5em" />
The gap between paragraphs, as a multiple of your text size.

### Bionic reading <Badge type="info" text="Off" />
Bolds the first part of each word, which some readers find easier to track.

## Theme

Set in the reader itself: the **Appearance** tab of the settings sheet, or the theme button on the bottom bar.

**Follow system** <Badge type="info" text="On" /> uses the light swatch while your phone is in light mode and the grey one in dark mode. The six swatches pick a fixed theme instead: light, sepia, mint, grey, dark or black.

For colours of your own, use the **Background color** and **Text color** rows below the swatches. Each opens a colour picker, and changing one keeps the other as the page shows it now. There is one custom pair, not a list of saved themes; tap a swatch or **Follow system** to leave it.

## Chapter text

These change a chapter before it is shown. Several only exist for **WebView**, because the native renderer has no stylesheet or scripts to apply them to.

### Hide repeated chapter title <Badge type="info" text="Off" />
Drops a heading at the top of a chapter that just repeats its name.

### Remove blank lines between paragraphs <Badge type="info" text="Off" />
Strips the blank space some sources leave between paragraphs.

### Force lowercase <Badge type="info" text="Off" />
Shows the whole chapter in lowercase.

### Block images and video <Badge type="info" text="Off" />
Skips media a chapter embeds, for text-only reading or to save data.

### Split walls of text <Badge type="info" text="Off" />
Adds paragraph breaks to chapters that arrive as one unbroken block. **Words before a split** <Badge type="info" text="50" /> appears below it once it is on.

### Use the chapter's own styling <Badge type="info" text="On" />
Keeps a chapter's CSS instead of stripping it. **WebView** only.

### Chapter styling overrides yours <Badge type="info" text="Off" />
Lets the chapter's size, colour and spacing override yours. **WebView** only.

### Use the chapter's own fonts <Badge type="info" text="Off" />
Keeps the typeface a chapter asks for. **WebView** only, and hidden while **Chapter styling overrides yours** is on, since the chapter's styling already decides the font.

### Show raw HTML <Badge type="info" text="Off" />
Shows a chapter's markup as text.

### Find and replace
Rules that rewrite chapter text before it is shown. See [the guide](/docs/novel-reader#find-and-replace).

## WebView mode

Only **WebView** reads these. They show whatever the default **Chapter display** is, so a novel you keep on WebView can still use them.

### Run scripts a chapter embeds <Badge type="info" text="Off" />
Usually leftover code from the source page rather than part of the chapter.

### CSS snippets and JavaScript snippets
Your own styles and code, added to every chapter page. A restored backup brings JavaScript snippets back switched off.

To override what a chapter sets for its whole page, such as its background, style `.rk-chapter` as well as `body`.

## Navigation

### Volume keys <Badge type="info" text="Off" />
Reads on with the volume keys: a press turns the page while reading a page at a time, and scrolls otherwise. They only work while the menu is hidden.

### Invert volume keys <Badge type="info" text="Off" />
Inverts what the volume keys do.

### Volume key scroll amount <Badge type="info" text="75%" />
How much of the screen one press moves. Hidden while reading a page at a time, where a press turns a whole page.

### Sensitivity for hiding menu on scroll <Badge type="info" text="Low" />
How quickly you have to scroll or fling before the menu hides: **Highest** hides it on the slightest scroll, **Lowest** only on a fast one. A change applies the next time the reader opens.

### Show chapter navigator <Badge type="info" text="On" />
Shows the progress slider or the vertical navigator. While reading a page at a time it is always a slider above the buttons, showing the page you are on and the chapter's page count. With it off, neither is drawn, the previous and next chapter buttons move to the two ends of the button bar, and the settings below it are hidden.

### Use vertical chapter navigator <Badge type="info" text="On" />
Shows a vertical progress slider at the side of the screen while scrolling. Hidden while reading a page at a time, along with the two settings below it, which only appear while it is on.

### Place vertical navigator on the left side <Badge type="info" text="Off" />
Moves that slider to the left edge, for left-handed reading.

### Vertical navigator height <Badge type="info" text="65" />
How tall the slider is, as a percentage of the screen.

## E-Ink

Shown only while **Reading mode** is one of the paged choices. These are the novel reader's own, apart from the manga reader's.

### Flash on page change <Badge type="info" text="Off" />
Flashes the screen after each page turn to reduce ghosting on e-ink displays. The three settings below only appear once this is on.

### Flash duration <Badge type="info" text="100 ms" />
How long each flash lasts, from 20 ms to 1.5 s.

### Flash every <Badge type="info" text="1 page" />
How many pages pass between flashes.

### Flash with <Badge type="info" text="Black" />
Whether the flash is **Black**, **White**, or **White and Black**.

## Filters

On the **Filters** tab of the reader's settings sheet only. They change the page, never the menus drawn over it. The manga reader has its own.

### Grayscale <Badge type="info" text="Off" />
Draws pages in shades of gray. It can also sit in the bottom bar, through **Bottom bar buttons**.

### Inverted <Badge type="info" text="Off" />
Swaps light and dark.

### Contrast <Badge type="info" text="100%" />
From 50% to 200%. Higher turns light grays white and dark grays black, which can make pages crisper on e-ink and other black-and-white screens.

## Read aloud

How to start, pause and time read aloud is in the [novel reader guide](/docs/novel-reader#read-aloud).

### Engine
Which text-to-speech engine reads the chapter. Only shown when more than one is installed.

### Voice languages <Badge type="info" text="All" />
Narrows the voice list to the languages you pick. Only shown when the engine has voices in more than one language.

### Voice <Badge type="info" text="Default" />
The voice the engine uses.

### Speed <Badge type="info" text="1.0x" /> and Pitch <Badge type="info" text="1.0" />
How fast and how high the voice reads.

### Continue to the next chapter <Badge type="info" text="Off" />
Keeps reading into the next chapter when one ends.

### Keep paragraph in view <Badge type="info" text="On" />
Scrolls the paragraph being read back on screen when it moves off. **Keep the paragraph at the top** <Badge type="info" text="On" /> below it puts that paragraph at the top rather than the middle.

### Highlight paragraph <Badge type="info" text="On" />
Marks the paragraph being read. With it on, **Highlight style** <Badge type="info" text="Background" /> picks a background, an underline or an outline, **Highlight color** picks its colour, and **Text color** sets the text drawn over a background highlight.

### Highlight sentence <Badge type="info" text="Off" />
Marks only the sentence being read instead of its whole paragraph, in the same style and colours. It sends the text to the voice one sentence at a time, so some engines pause slightly between sentences. Only shown while **Highlight paragraph** is on.
