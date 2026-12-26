---
title: Translation
titleTemplate: Reading
description: Read novels and manga in your own language, choose an engine, and keep names consistent.
---

# Translation

Reikai can show novel chapters, manga pages, titles and descriptions in your language.
Nothing is translated until you turn it on, and an engine that charges per use only translates what you ask for.

## Turning it on

1. Open <nav to="translation">.
2. Turn on **Use translation**.
3. Pick an **Engine**, and fill in what it needs (an address, a key or a model).
4. Tap **Test engine**. It translates a sample sentence, so you know the setup works before you open a chapter.

**Translate into** is your language, the device's by default. **Translate from** is **Detect** by default, which reads the language from the source; set it when a source's language is wrong.

**Translate novels** turns translation on for every novel not in your language. A novel, or a manga, can be switched on or off on its own from the reader's settings, in the **Translation** tab.

## Choosing an engine

| Engine | Runs on | Needs | Cost |
|---|---|---|---|
| ML Kit | This phone | A language model per language, downloaded once | Free |
| Gemini Nano | This phone, on devices that have it | Nothing | Free |
| AI model (OpenAI-compatible) | Your PC (LM Studio, Ollama) or a provider | An address, and a key for a provider | Free on your PC; a provider charges per use |
| Claude | Anthropic | A key | Charges per use |
| DeepL, Google Cloud Translation (powered by Google Translate) | The provider | A key | Charges per use |
| Google Translate (unofficial) | Google | Nothing | Free |
| LibreTranslate | A server you run or choose | An address | Free on your own server |
| Custom HTTP | Any server | A request you describe | Depends |

AI engines translate best, keep names consistent and can learn them as they go. ML Kit works offline but reads sentence by sentence and loses names and tone. A **Backup engine** translates a chapter the main engine fails, and the line at the top of the reader names whichever engine answered. **About translation**, the last row of the translation settings, says what each engine is sent and links its terms and privacy policy. Google Translate (unofficial) is not a Google service for apps, and may stop working.

### How fast each engine is

Measured on a Samsung Galaxy A22 5G, the slowest phone Reikai is tested on: five Korean chapters, about 12,000 characters, translated into English from the details page's **Translate again**, with the default settings (20 paragraphs per request, one chapter at a time). The AI models ran in LM Studio on a PC with a 32 GB graphics card, loaded with a 16K context, so their times are the PC's speed far more than the phone's.

| Engine | Five chapters | Notes |
|---|---|---|
| Google Translate (unofficial) | 22 s | |
| ML Kit | 31 s | On the phone, offline |
| Qwen3-VL 4B | 40 to 47 s | |
| Qwen3-VL 8B (Q4_K_M) | 47 s | |
| Qwen3-VL 32B (Q4_K_M) | 108 to 118 s | 68 s with **Chapters translated at once** at 3 |
| Qwen3.6 35B-A3B | 284 s | Reasons before it answers, writing about eight times as much as the translation itself |
| Gemma 4 E4B | 251 s | Often writes far more than the translation needs |

A 32K context instead of 16K changed nothing. Almost all of the time is the model writing: for the 32B model, 103 of its 112 seconds were spent waiting on answers. These are speeds, not a judgement of how well each one translates. A chapter an engine fails is listed in the **Translation queue** with the reason, to retry.

### An AI model on your PC

LM Studio and Ollama run models on your own computer, so nothing leaves your home and nothing is charged.

1. In LM Studio, load a model and start its server with **Serve on Local Network** on.
2. In Reikai, set **Engine** to **AI model (OpenAI-compatible)**, **Provider** to **Other**, and **Server address** to your PC's address, for example `http://192.168.1.20:1234/v1`.
3. Pick the **Model** from the list, which Reikai reads from the server.

Load the model with a context of at least 16K, so a request and its answer fit. LM Studio answers several requests at once, so raising **Chapters translated at once**, under **Advanced**, to 3 makes the background queue faster: the 32B model above went from 112 to 68 seconds. If chapters fail with a network error, see [Troubleshooting](#troubleshooting).

**Thinking**, under the model, sets whether a model that can reason first does so. **Automatic** turns it off for Qwen models, which read manga pages more accurately without it, and leaves other models as your server has them; **Off** and **On** decide it for any model. Thinking makes each answer slower.

## Reading a translated chapter

A translated chapter opens in your language. The line under the top bar says what it was translated from and by which engine, with **Show original** to switch back.

- Long press a translated paragraph to see its original. With **Select text by long press** on, select some text and tap **Show original** in the menu instead.
- **Translate** in the same menu shows the selected text in your language, even in a chapter that is not translated.
- **Show original with translation** puts each original paragraph, smaller, above its translation.
- Read aloud speaks the translation, in its language.

The next chapter of a novel, or of a manga you downloaded, is translated in advance, so it opens without a wait. An online manga chapter is translated as its pages load.

## Translating chapters ahead

From a manga's or novel's details page, select chapters and use the ⋮ menu: **Translate** queues them, **Translate again** queues them to be translated anew, keeping the old translation until the new one replaces it, and **Delete translation** removes it. From the library, select series and choose **Translate** to queue their downloaded chapters.

Queued chapters are translated in the background, and a banner shows how far it has got. **Translation queue** in the settings lists what is waiting. A chapter that could not be translated stays there with the reason and a **Retry** button, and a notification says how many failed once the queue finishes; with an engine that does not charge, a network fault is tried once more on its own first. With **Translate downloaded chapters** on, every chapter you download for a translated series is queued too.

A chapter translated into your language shows a translation icon in the details list, with its translated name.

## Details pages

A details page in another language says so above its description, for example **In Korean**, with **Translate** beside it. That translates the title, description, tags and chapter names in place. With an engine that charges, Reikai first asks, says about how many requests it takes, and lets you leave out the chapter names or the rest. Opening a page never sends anything to an engine that charges.

What was translated is kept in your storage folder and shows by itself the next time, whichever engine you use then. New chapters are offered with **Translate**, for those alone. **Show original** puts the page back until you leave it. Search, tracking, downloads and backups always use the original names.

With an engine that costs nothing, turn on **Translate details pages** to have pages translated as you open them.

## Keeping names consistent

Each manga and novel has its own **Translation** page, from the ⋮ menu on its details page. It sets the series' own **Translate from**, **Prompt** and **Improve English**, and keeps its names list.

- Each name lists every spelling it matches, so one character is spelled one way in every chapter. Tap a name to edit it, or long press two names to merge them.
- With **Learn names** on, an AI engine adds the names it meets. Names it learned that look like one of yours are offered as merges.
- Characters it learned can be added to the series' character sheet: tap **Review** on the Translation page and tick the ones to add. Those you leave out are not offered again.
- **Spell as**, in the novel reader's text menu, adds the selected words to one of the names.

**Retranslate this series**, on the same page, translates every chapter anew as you open it, for example after you fix several names. An engine that charges charges again.

## Manga pages

**Translate manga pages** erases the text on Japanese manga pages and letters it in your language. It needs the high quality renderer and downloads its page models first.

**Read manga pages with** sets what reads a page: the models on this phone, which read Japanese only, or an AI model that sees images, which reads any language. A model on your PC through LM Studio works here too.

## Exporting

**Export as EPUB** on a translated novel can write the original, the translation, or both. A translated book says Translated in its file name and names the engine as its translator. An engine that charges asks before it translates any chapter for the export.

**Export translated pages** on a manga's details page writes each selected downloaded chapter as a CBZ in the folder you pick, its pages as the reader shows them translated. It asks no engine and costs nothing: a page never translated stays as it was. Each file says Translated in its name and names the engine as its translator.

For both, the finished notice counts the chapters left in their original, such as ones whose translation is switched off. An export that fails leaves an earlier one of the same name as it was.

## Costs

An engine that charges per use never translates on its own: not on opening a chapter, not ahead, and not in the background. Tap **Translate** on the line in the reader, or queue chapters yourself, and it asks first.

In the reader, that question also lets one tap count for the next chapters: 5, 10, 25 or your own number. **Translate** on a series that shows its original asks the same first, or just shows the translation where the chapter has one.

- Each chapter you open that has no translation yet uses one, also when you only pass through it with Next. The next chapter is made ready while you read; an online manga chapter waits until you open it.
- The count has no time limit. It ends when it runs out, when you change the engine or model, or when the engine refuses your key or keeps running past its length limit.
- The reader's menu shows how many are left, with **Stop**. The chapter on screen is still finished.
- A chapter the engine answered but could not translate waits for **Retry**, which is charged again.

## Troubleshooting

**Chapters fail with a network error on a big model.** **Wait for an answer**, under **Advanced**, is how long Reikai waits for a reply. A large model can take longer than that on a long chapter; raise it, or lower **Paragraphs per request**. On a PC, check the model fits in your graphics card's memory: a model that spills over into system memory is many times slower.

**A chapter's name stays in its original language.** Some AI models keep a chapter's title as it is when it also heads the chapter. Turn on **Translate chapter names separately**, which sends each name in a request of its own.

**Clear translations** deletes every saved translation, the copies in your storage folder included.
