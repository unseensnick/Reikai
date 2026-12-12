---
paths:
  - "i18n/**/strings.xml"
  - "**/res/values*/strings.xml"
---

# In-app strings match Mihon

A string in `i18n/src/commonMain/moko-resources/base/strings.xml` is UI, and its register is set by
the 940 strings Mihon already ships beside it, which are far terser than anything else here. Measured
against them: a preference summary averages **7 words**, ends without a period, and is one sentence
(5% carry a period, 3% run to two). A title or action label averages 3.

**The failure mode is the second sentence.** It arrives carrying a caveat ("Off shows each source
separately"), the rationale behind the implementation ("because the site offers no way to read them
back first"), or a restatement of the switch itself ("Turn this off to track each source
separately"). All three belong in the subsystem doc, not under a toggle. A 2026-09-07 audit found Reikai's
own summaries at double Mihon's length with 27% running to two sentences; twenty-one were rewritten.

Two sentences are right when the second one is a warning the user cannot recover from or a setup step
they cannot guess: a destructive sync, a wrong address that silently stops tracking, a second sign-in.
Mihon keeps those at that length too. Nothing else earns one.

**Never write "both" in a Reikai string.** In an app serving manga and novels it reads as the content
types first, so "One Recents tab for both" looks like a manga-plus-novels switch when it means Updates
plus History. Name the two things, or lean on the title above it ("Replaces the two tabs with a single
Recents tab" under "Combine Updates and History"). The same care goes for a bare "these" or "them"
whose referent is a screen away.

**Write the string for someone who has never seen the code, and read it back on the screen it sits
on.** Two failures the owner caught in one session, both of which read fine in the source. A font
option labelled "Original" named nothing a reader could recognise; it says "Default" now, with a line
saying what you get instead, because Android exposes no name for the font it resolves. And an empty
state reading "Nothing added yet. Use Add font below." was wrong twice over on a screen that already
listed eleven fonts and whose Add button floats beside the text rather than under it. **Never
describe a control by its position**, and never assert emptiness that only holds for one section.

Strings ported from Komikku or TachiyomiSY keep their upstream shape like any other inherited code,
so measure ours against Mihon before calling a string ours to fix. Translations carry none of
Reikai's own keys, so rewriting a base string costs no translation churn.

