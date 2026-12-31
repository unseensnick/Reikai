/*
 * Reikai's page-side engine for the WebView rendering mode, replacing the vendored core.js.
 *
 * Reports through the ReikaiWeb bridge (see NovelWebBridge.kt) and exposes window.rkReader for the
 * host to call into. The chapter-boundary and per-chapter progress half is ported from tsundoku's
 * scroll-tracking.js; the tap, swipe, auto-scroll and bionic halves replace what core.js did.
 *
 * NovelWebDocument fills in the build tokens below, each named in double underscores. Never name one
 * in a comment: every occurrence is replaced, and a replacement can close the comment it lands in.
 */
(function () {
  // The token is in this script's own text. Removed while the engine still runs ahead of the chapter,
  // so no script the chapter carries can read it out of the page.
  var self = document.currentScript;
  if (self && self.parentNode) self.parentNode.removeChild(self);

  // Names this document to the host, which hears only the document it built last, so every bridge call
  // passes it first. The page being replaced, a chapter's script, or a frame one creates (the bridge is
  // in every frame) can reach the bridge too, and none of them has this.
  var DOCUMENT_TOKEN = __DOCUMENT_TOKEN__;

  // The trusted base the document loaded under, the opened chapter's, or null for none. A chapter added
  // later brings its own (chapterBases), so each chapter's links are read against the base it came with.
  var DOCUMENT_BASE = __BASE_URL__;
  var chapterBases = Object.create(null);

  var CHAPTER_SELECTOR = '.rk-chapter';
  var CHAPTER_ID_ATTR = 'data-rk-chapter-id';

  function chapterById(id) {
    return document.querySelector(CHAPTER_SELECTOR + '[' + CHAPTER_ID_ATTR + '="' + id + '"]');
  }

  // Text in a chapter that is not the chapter's words: ruby readings, code, and a failed picture's box.
  // Read aloud and the top line both skip it, so a line is counted as the native renderer counts it.
  var UNCOUNTED_SELECTOR = 'rt, rp, script, style, .rk-failure, .rk-original';
  // A character neither the top line nor read aloud counts: a space, or the object replacement a picture
  // leaves. ReadAloudText.isCounted, the native renderer's one rule for both.
  var UNCOUNTED_CHARS = /[\s\uFFFC]/g;

  function countedLength(text) {
    return text.replace(UNCOUNTED_CHARS, '').length;
  }

  /* The text nodes in root whose characters count, in document order. */
  function countedTextWalker(root) {
    return document.createTreeWalker(root, NodeFilter.SHOW_TEXT, {
      acceptNode: function (node) {
        var parent = node.parentElement;
        return parent && parent.closest(UNCOUNTED_SELECTOR) ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT;
      },
    });
  }
  // A chapter swipe's shortest travel, CHAPTER_SWIPE_MIN_DP in ChapterSwipe.kt. The document is
  // initial-scale=1, so a CSS pixel here is the dp the native renderer measures it in.
  var SWIPE_MIN_PX = __SWIPE_MIN_PX__;
  // How many times its height a swipe must run sideways, CHAPTER_SWIPE_SIDEWAYS in ChapterSwipe.kt.
  var SWIPE_SIDEWAYS = __SWIPE_SIDEWAYS__;
  // How far a swipe must run sideways to turn a page, PAGE_SWIPE_MIN_DP in ChapterSwipe.kt.
  var PAGE_SWIPE_MIN_PX = __PAGE_SWIPE_MIN_PX__;
  // How far a touch travels before it is a drag, the system touch slop the native renderer reads, in dp.
  var TOUCH_SLOP_PX = __TOUCH_SLOP_PX__;
  // How a picture opens full screen (NovelPictureGesture.kt): a long press always, a tap only while scrolling.
  var LONG_PRESS_MS = __LONG_PRESS_MS__;
  var PICTURE_OPENS_ON_TAP = __PICTURE_OPENS_ON_TAP__;
  // How far a picture may shrink to fit one page, MIN_PAGE_FIT_SCALE in PictureBox.kt.
  var MIN_PAGE_FIT_SCALE = __MIN_PAGE_FIT_SCALE__;

  /* shrinksToPage (PictureBox.kt): drawn a page tall only when that shrinks it to no less than MIN_PAGE_FIT_SCALE. */
  function shrinksToPage(height, pageHeight) {
    return height > pageHeight && pageHeight >= height * MIN_PAGE_FIT_SCALE;
  }
  // The live report's interval: fine enough for the rail, far coarser than a scroll frame.
  var REPORT_INTERVAL_MS = 50;
  // A late reflow (images, fonts) fires scrollend against a still-settling height, so a persist
  // waits this out rather than saving a position the layout is about to move.
  var SETTLE_MS = 400;
  // Sub-pixel slack when deciding which chapter a scroll position is in. See state().
  var EDGE_TOLERANCE = 2;
  // How long a restore waits for the opening chapter's images before seeking anyway, the native renderer's
  // wait too (CHAPTER_IMAGE_WAIT_MS). See start().
  var IMAGE_WAIT_MS = __IMAGE_WAIT_MS__;
  // The keys a browser scrolls a page with, so pressing one is the reader moving it.
  var SCROLL_KEYS = ['ArrowUp', 'ArrowDown', 'PageUp', 'PageDown', 'Home', 'End', ' '];
  // How far the read-aloud outline stands off its paragraph's text, in CSS pixels.
  var OUTLINE_PAD_PX = 4;

  // Resolved by the host, since the page has no resources of its own.
  var labels = {
    finished: __LABEL_FINISHED__,
    next: __LABEL_NEXT__,
    noNext: __LABEL_NO_NEXT__,
    downloaded: __LABEL_DOWNLOADED__,
    imageError: __LABEL_IMAGE_ERROR__,
    retry: __LABEL_RETRY__,
  };

  // The user's stylesheet, set as text so nothing in it is parsed as markup. It follows the reader's own
  // styles in the head, so it wins a tie with them.
  function setSnippetCss(css) {
    var style = document.getElementById('rk-snippets');
    if (style) style.textContent = css;
  }
  setSnippetCss(__CSS_SNIPPETS__);

  // The stylesheets the chapters' sources ship, set as text for the same reason. Ahead of the user's in the
  // head, so the user's own wins a tie; a merged series adds another source's as its chapter arrives.
  function addSourceCss(css) {
    var style = document.getElementById('rk-source-css');
    if (style && css) style.textContent += css + '\n';
  }
  addSourceCss(__SOURCE_CSS__);

  // Paged reading, which this page measures and moves for while the host decides the pages. See paged.
  var PAGED = __PAGED__;
  // Two pages side by side: the window is two pages tall, the second drawn beside the first by the host.
  var SPREAD = __SPREAD__;

  // { swipe, bionic, readAloud }, NovelWebDocument.behaviourJson: the same object every settings push sends.
  var settings = __SETTINGS__;

  var boundaries = [];
  var lastChapterSeen = null;
  var lastReported = -1;
  var lastReportedId = null;
  var lastReportedAt = 0;
  var heldReport = null;
  var lastResizeAt = 0;
  var framePending = false;
  // A picture settled since the last frame, whose layout the cached boundaries have not measured.
  var imageSettled = false;
  // The host drops everything this page says before its ready report, and a fit or an end is said only
  // once, so neither is sent before then.
  var ready = false;
  // Whether the reader has moved the page, and whether the opening seek is still waiting on images.
  var readerMoved = false;
  var seekWaiting = false;
  // The deadline lets the reader interact. Keep the requested fraction until
  // the opening chapter has its final height or another action takes over.
  var provisional = null;

  // Held from before the chapter's scripts run, so one of them replacing the global cannot stand in
  // for the bridge and read what the engine sends.
  var nativeBridge = window.ReikaiWeb;

  function bridge() {
    return nativeBridge;
  }

  // region geometry

  /* One page's screen: in a spread the window is two of them stacked, which the host shows side by side. */
  function viewportHeight() {
    return windowHeight() / (SPREAD ? 2 : 1);
  }

  function windowHeight() {
    return window.innerHeight || document.documentElement.clientHeight;
  }

  function scrollTop() {
    return window.scrollY || document.documentElement.scrollTop || 0;
  }

  /* The status-bar inset the chapter's own padding clears, which the screen's top is taken to be. */
  function insetTop() {
    return parseFloat(getComputedStyle(document.documentElement).getPropertyValue('--rk-inset-top')) || 0;
  }

  /* Where reading starts down the screen: in paged reading the top of a page, below the chapter's own top
     margin, and while scrolling the screen's edge. */
  function readingTop() {
    return PAGED ? paged.margins().top : 0;
  }

  /*
   * Rebuilds where each chapter starts and how tall it is, in document coordinates.
   * getBoundingClientRect plus scrollY rather than offsetTop, so a positioned container cannot
   * offset every reading. Cheap enough to redo on any DOM or size change, coalesced to one a frame.
   */
  function rebuildBoundaries() {
    // First, so the ends and fits below are measured where the reader is rather than where the change
    // left the page for a moment. A seam refitted to the page is such a change.
    paged.fitSeams();
    place.sync();
    var chapters = document.querySelectorAll(CHAPTER_SELECTOR);
    var top = scrollTop();
    var next = [];
    for (var i = 0; i < chapters.length; i++) {
      var rect = chapters[i].getBoundingClientRect();
      var start = rect.top + top;
      // A chapter is read from the top of the seam that introduces it, while its progress still
      // measures the text alone. The native renderer draws the same two lines, by putting the seam
      // inside the chapter's own item: without this, a reader stopped anywhere in a seam is reported
      // in the chapter above while the screen below the seam is entirely the chapter it names.
      var above = chapters[i].previousElementSibling;
      var claimFrom = above && above.classList.contains('rk-seam')
        ? above.getBoundingClientRect().top + top
        : start;
      next.push({
        id: chapters[i].getAttribute(CHAPTER_ID_ATTR),
        el: chapters[i],
        start: start,
        claimFrom: claimFrom,
        height: rect.height,
      });
    }
    boundaries = next;
    reportFits();
    reportEnds();
    readAloud.reposition();
    if (PAGED) paged.moved();
  }

  /* The last answer sent per chapter, so a rebuild that changes nothing says nothing. */
  var fitsReported = {};

  /*
   * Whether each chapter fits on one screen, the test state() makes when it holds one at 0. The model
   * reads such a chapter when the reader steps forward from it. Held while any of its images is still
   * loading, as reportEnds is, since until they land a long illustrated chapter measures short.
   */
  function reportFits() {
    if (!ready) return;
    var viewport = viewportHeight();
    boundaries.forEach(function (b) {
      var fits = b.height <= viewport;
      if (fitsReported[b.id] === fits || !imagesLanded(b.el)) return;
      fitsReported[b.id] = fits;
      bridge().onChapterFits(DOCUMENT_TOKEN, b.id, fits);
    });
  }

  /* Chapters whose last line has been on screen, each told once. */
  var endsSeen = {};

  /*
   * Tells the host a chapter's last line reached the screen, which reads the novel's last chapter:
   * nothing follows it to be left into. Held while any of its images is still loading, since until
   * they land it measures short and would be read the moment it opened.
   */
  function reportEnds() {
    // Paged, the host reports a chapter's end by the page it shows (NovelPaging.showsEnd): the column holds more on
    // screen under the page masks, which the reader cannot see.
    if (!ready || PAGED) return;
    var bottom = scrollTop() + viewportHeight() + EDGE_TOLERANCE;
    boundaries.forEach(function (b) {
      if (endsSeen[b.id] || b.start + b.height > bottom || !imagesLanded(b.el)) return;
      endsSeen[b.id] = true;
      bridge().onChapterEndSeen(DOCUMENT_TOKEN, b.id);
    });
  }

  function imagesLanded(el) {
    var images = el.querySelectorAll('img');
    for (var i = 0; i < images.length; i++) {
      if (!images[i].complete) return false;
    }
    return true;
  }

  /*
   * Runs once el's images have landed, a frame later so the layout they changed has been through it,
   * or at once when they already have. IMAGE_WAIT_MS caps the wait, since a request that never answers
   * must not strand the reader at the top of the chapter.
   */
  function whenImagesLanded(el, run) {
    if (imagesLanded(el)) {
      run();
      return;
    }
    var done = false;
    function finish() {
      if (done) return;
      done = true;
      clearTimeout(timer);
      document.removeEventListener('load', check, true);
      document.removeEventListener('error', check, true);
      run();
    }
    function check(e) {
      if (e.target.tagName === 'IMG' && imagesLanded(el)) requestAnimationFrame(finish);
    }
    var timer = setTimeout(finish, IMAGE_WAIT_MS);
    document.addEventListener('load', check, true);
    document.addEventListener('error', check, true);
  }

  /* Which chapter the reader is in and how far through it, rather than through the document. */
  function state() {
    if (provisional && provisional.el.isConnected) return provisional;
    // Paged, the margin above the page is masked and still shows the page before's last lines.
    var top = scrollTop() + readingTop();
    var viewport = viewportHeight();

    if (boundaries.length === 0) {
      return { id: null, progress: 0 };
    }

    /*
     * A boundary position is both the end of one chapter and the start of the next, so the tie
     * breaks toward the later one: arriving counts. The tolerance matters because a seek to a
     * chapter's own start can land fractionally short, which would report the reader as still in
     * the chapter they just left and retarget the next seek of the same drag to that chapter.
     */
    var index = 0;
    for (var i = 0; i < boundaries.length; i++) {
      if (top >= boundaries[i].claimFrom - EDGE_TOLERANCE) index = i; else break;
    }
    var chapter = boundaries[index];
    // A seam's page never moves the reader, as Mihon's transition page: it names no place at all.
    if (paged.seamShown(chapter.id)) return { id: null, progress: 0, seam: true };
    var paging = paged.shownIn(chapter.id);
    if (paging !== null) return { id: chapter.id, progress: paging };
    var progress = 0;
    // A chapter that fits on one screen stays at 0, as in the native renderer: it has no scroll room
    // and is read when the reader leaves it forward (NovelLeaveRule), never on sight.
    if (chapter.height > viewport) {
      var within = Math.max(top - chapter.start, 0);
      // Every chapter ends when its last line reaches the bottom of the screen, as in the native
      // renderer's ChapterScrollProgress. Tsundoku measures a middle chapter against its full height
      // instead, which gives one stored percent two positions: saved with the next chapter below,
      // restored with the chapter opened alone, it landed a fraction of a screen early.
      progress = Math.min(within / (chapter.height - viewport), 1);
    }
    return { id: chapter.id, progress: progress };
  }

  // endregion

  // region holding the reader's place

  /*
   * The line at the top of the screen, put back at the same height whenever the layout moves it, as the
   * native renderer's holdingReader does. Chromium's own scroll anchoring is off (reader.css): a new text
   * size changes every paragraph's em spacing, which suspends it, where it acts it holds a paragraph
   * rather than the line inside it, and at offset zero it does nothing. Left on, it would correct twice,
   * since its scroll reads here as the reader's own. Every scroll is theirs or made for them (a seek, a
   * glide, a follow), so it moves the held line with the page, and the line is taken afresh after it.
   */
  var place = (function () {
    // { node, offset, y, scrollY }: a character or element, its top on screen, and the offset it was read at.
    var held = null;

    /* The first character of the line at the top of the screen, or the element there when it holds none. */
    function pick() {
      var caret = document.caretRangeFromPoint(0, Math.min(Math.max(insetTop(), readingTop()) + 1, viewportHeight() - 1));
      if (!caret) return null;
      var node = caret.startContainer;
      var offset = caret.startOffset;
      if (node.nodeType !== Node.TEXT_NODE) {
        node = node.childNodes[offset] || node;
        offset = 0;
      }
      if (node === document.body || node === document.documentElement) return null;
      // Older WebViews return a zoomed card's text rectangles in its own coordinates. Holding
      // that text mistakes a page turn for a layout shift. The whole marker moves as one page.
      if (PAGED) {
        var element = node.nodeType === Node.ELEMENT_NODE ? node : node.parentElement;
        var marker = element && element.closest('.rk-seam');
        if (marker) {
          node = marker;
          offset = 0;
        }
      }
      var top = topOf(node, offset);
      return top === null ? null : { node: node, offset: offset, y: top, scrollY: scrollTop() };
    }

    function topOf(node, offset) {
      if (!node.isConnected) return null;
      if (node.nodeType === Node.TEXT_NODE) {
        if (node.length > 0) {
          var range = document.createRange();
          var at = Math.min(offset, node.length - 1);
          range.setStart(node, at);
          range.setEnd(node, at + 1);
          var rect = range.getClientRects()[0];
          if (rect) return rect.top;
        }
        node = node.parentElement;
      }
      return node ? node.getBoundingClientRect().top : null;
    }

    /* Scrolls by whatever moved the held line other than the page's own scrolling since it was read, and
       says whether it did. */
    function restore() {
      if (!held) return false;
      var top = topOf(held.node, held.offset);
      if (top === null) {
        held = null;
        return false;
      }
      var scrolled = scrollTop() - held.scrollY;
      // Height leaving can end the document above where the screen did, and the browser pulls the page
      // back to its bottom. That is not the reader, who cannot scroll up onto the bottom edge; counted
      // as theirs, it moved them up a second time.
      var maxTop = document.documentElement.scrollHeight - windowHeight();
      if (scrolled < 0 && scrollTop() >= maxTop - 1) scrolled = 0;
      // A WebView may take over a drag before its passive touchmove listener sees it.
      // The held line separates that scroll from the movement caused by a taller picture.
      if (provisional && provisional.touched && Math.abs(scrolled) > 1) provisional = null;
      var shift = top - (held.y - scrolled);
      if (Math.abs(shift) <= 0.5) return false;
      window.scrollBy({ top: shift, behavior: 'instant' });
      return true;
    }

    function textWalker(chapter) {
      return document.createTreeWalker(chapter, NodeFilter.SHOW_TEXT);
    }

    /* How many characters of chapter's text come before node, and back: the one way to name a place in
       text whose nodes are about to be replaced. */
    function offsetOf(chapter, node) {
      var walker = textWalker(chapter);
      var count = 0;
      while (walker.nextNode() && walker.currentNode !== node) count += walker.currentNode.length;
      return count;
    }

    function nodeAt(chapter, count) {
      var walker = textWalker(chapter);
      while (walker.nextNode()) {
        if (count < walker.currentNode.length) return { node: walker.currentNode, offset: count };
        count -= walker.currentNode.length;
      }
      return null;
    }

    return {
      /* The line held now and where it sits on screen, null while it has left the document. */
      line: function () { return held ? { node: held.node, offset: held.offset } : null; },
      topOf: topOf,
      /* Puts the held line back, then holds the line now at the top, saying whether the page moved. Safe
         at any point: nothing moved reads as a shift of zero. */
      sync: function () {
        var moved = restore();
        held = pick();
        return moved;
      },
      /* Around a change that replaces the text nodes a held line is found in: bionic emphasis. */
      across: function (change) {
        this.sync();
        var inText = held && held.node.nodeType === Node.TEXT_NODE;
        var chapter = inText ? held.node.parentElement.closest(CHAPTER_SELECTOR) : null;
        var at = chapter ? offsetOf(chapter, held.node) + held.offset : -1;
        change();
        var found = at >= 0 && !held.node.isConnected ? nodeAt(chapter, at) : null;
        if (found) {
          held.node = found.node;
          held.offset = found.offset;
        }
        this.sync();
      },
    };
  })();

  /*
   * The line at the top of the screen, as the characters of its chapter before it that read-aloud keeps,
   * less spaces: the native renderer's shownCharPrefix, so a rebuilt page lands on the line the reader had
   * whichever renderer rebuilds it. Sent when it changes, -1 while no chapter is at the top.
   */
  var topLine = (function () {
    // Per chapter id, a Map of each counted text node to the characters before it, dropped on any DOM change.
    var cache = {};
    var sent = null;
    // A line seek the document ended too soon below to reach: { chapter, line, at }, at being the line it
    // stopped on. A chapter joining below lands it again, unless the reader has moved off that line.
    var shortSeek = null;

    function countsOf(chapter) {
      var id = chapter.getAttribute(CHAPTER_ID_ATTR);
      if (!cache[id]) {
        var before = new Map();
        var total = 0;
        var walker = countedTextWalker(chapter);
        while (walker.nextNode()) {
          before.set(walker.currentNode, total);
          total += countedLength(walker.currentNode.nodeValue);
        }
        cache[id] = before;
      }
      return cache[id];
    }

    function measure(id) {
      // The screen's own top rather than below the inset, as the native renderer measures: the inset reaches a
      // rebuilt page after it lands, and measured below it the next report named the line under the landed one.
      // Paged, the line the page holds, which a rebuild lands on again. The page's own first line sits above
      // it after a reflow, and reporting that walked the reader back a page on every rotation.
      var line = paged.line();
      if (line && line.node.nodeType === Node.TEXT_NODE) {
        var holder = line.node.parentElement && line.node.parentElement.closest(CHAPTER_SELECTOR);
        var counted = holder && holder.getAttribute(CHAPTER_ID_ATTR) === id ? countsOf(holder).get(line.node) : undefined;
        if (counted !== undefined) return counted + countedLength(line.node.nodeValue.slice(0, line.offset));
      }
      var caret = document.caretRangeFromPoint(0, Math.min(readingTop() + 1, viewportHeight() - 1));
      var node = caret && caret.startContainer;
      if (!node) return -1;
      var text = node.nodeType === Node.TEXT_NODE;
      var element = text ? node.parentElement : node;
      var chapter = element && element.closest(CHAPTER_SELECTOR);
      if (!chapter || chapter.getAttribute(CHAPTER_ID_ATTR) !== id) return -1;
      var counts = countsOf(chapter);
      if (text) {
        var before = counts.get(node);
        if (before !== undefined) return before + countedLength(node.nodeValue.slice(0, caret.startOffset));
      }
      // A picture at the top, or text the count skips (a failed picture's box): the line where the counted text
      // resumes below it, as the native renderer counts the line of the chunk that holds the picture rather
      // than reporting none and landing a rebuild by percent. The caret's own child counts when it is that text.
      var after = text ? node : node.childNodes[caret.startOffset];
      if (after && counts.has(after)) return counts.get(after);
      var walker = document.createTreeWalker(chapter, NodeFilter.SHOW_TEXT);
      // Past an element's end, the walk starts below everything in it, so no text above the caret is named.
      walker.currentNode = after || lastDescendant(node);
      while (walker.nextNode()) {
        if (counts.has(walker.currentNode)) return counts.get(walker.currentNode);
      }
      // Below the chapter's last counted text, as on a closing picture: the line after all of it.
      var total = 0;
      counts.forEach(function (before, counted) { total = before + countedLength(counted.nodeValue); });
      return total;
    }

    /* The chapter's first element that takes up room, null when its text comes first. */
    function firstShown(chapter) {
      for (var el = chapter.firstElementChild; el; el = el.nextElementSibling) {
        if (el.getBoundingClientRect().height > 0) return el;
      }
      return null;
    }

    function lastDescendant(node) {
      while (node.lastChild) node = node.lastChild;
      return node;
    }

    return {
      report: function (id) {
        if (!ready) return;
        var line = measure(id);
        var key = id + ':' + line;
        if (key === sent) return;
        sent = key;
        bridge().onTopLine(DOCUMENT_TOKEN, id, line);
      },
      /* Scrolls counted character line of chapter to the top, saying whether the chapter holds it. */
      seek: function (chapter, line) {
        shortSeek = null;
        var found = null;
        countsOf(chapter).forEach(function (before, node) {
          if (found || line >= before + countedLength(node.nodeValue)) return;
          var left = line - before;
          for (var i = 0; i < node.nodeValue.length; i++) {
            if (countedLength(node.nodeValue[i]) === 0) continue;
            if (left === 0) {
              found = { node: node, offset: i };
              return;
            }
            left--;
          }
        });
        if (!found) return false;
        var range = document.createRange();
        range.setStart(found.node, found.offset);
        range.setEnd(found.node, found.offset + 1);
        var rect = range.getClientRects()[0];
        if (!rect) return false;
        // Line 0 is the chapter's start, where an opening picture sits above the first counted character.
        var start = line === 0 ? firstShown(chapter) : null;
        var top = start ? start.getBoundingClientRect().top : rect.top;
        paged.release();
        window.scrollTo({ top: Math.round(scrollTop() + top - readingTop()), behavior: 'instant' });
        place.sync();
        paged.hold(start || found.node, start ? 0 : found.offset);
        var id = chapter.getAttribute(CHAPTER_ID_ATTR);
        lastChapterSeen = id;
        var landed = start ? start.getBoundingClientRect() : range.getClientRects()[0];
        if (landed && landed.top > readingTop() + EDGE_TOLERANCE) {
          shortSeek = { chapter: chapter, line: line, at: measure(id) };
        }
        return true;
      },
      /* A chapter joined below: a line that landed short lands again while the reader is still where it stopped. */
      reland: function () {
        var pending = shortSeek;
        shortSeek = null;
        if (!pending || !pending.chapter.isConnected) return;
        if (measure(pending.chapter.getAttribute(CHAPTER_ID_ATTR)) !== pending.at) return;
        this.seek(pending.chapter, pending.line);
      },
      /* The reader moved, or a seek named its own place, which a line landing again would take them from. */
      forget: function () {
        shortSeek = null;
      },
      invalidate: function () {
        cache = {};
      },
    };
  })();

  /*
   * Paged reading on the same column. The host cuts the pages (NovelPaging.kt) from the boxes measure()
   * reports and shows one with show(); this page jumps to it, masks the margin above it and everything below
   * its last whole line, and tells the host whenever anything else moved the column, so the page holding the
   * reading line goes back on screen whole. A chapter's item runs from what introduces it (the failure above
   * the first chapter, its seam) to what closes it (the end marker and failure below the last), as the native
   * renderer's item holds the same views.
   */
  var DRAWN_SELECTOR =
    'img, svg, video, canvas, iframe, hr, object, embed, audio, input, select, textarea, button, .rk-failure';

  var paged = (function () {
    // { id, scrollY, bottom, fraction, seam } of the page last shown, null before one has been; bottom is
    // where the page ends, the second page's foot in a spread.
    var shown = null;
    // The line the reader's page started on. A reflow recuts the pages, and the page shown after one starts
    // above this line, so holding that start instead walks the reader back a page on every reflow.
    var pageLine = null;
    var notifyPending = false;
    var maskTop = null;
    var maskBottom = null;
    var maskBetween = null;
    // Where measure() reads a text node's line height from, per element, which costs a style lookup each.
    var lineHeights = null;

    function margins() {
      var el = document.querySelector(CHAPTER_SELECTOR);
      if (!el) return { top: 0, bottom: 0 };
      var style = getComputedStyle(el);
      return { top: parseFloat(style.paddingTop) || 0, bottom: parseFloat(style.paddingBottom) || 0 };
    }

    /* What a chapter's item holds besides its text, each with whether it takes a page of its own. */
    function extras(el) {
      var list = [];
      var above = el.previousElementSibling;
      if (above && above.classList.contains('rk-seam')) list.push({ el: above, alone: true });
      var chapters = document.querySelectorAll(CHAPTER_SELECTOR);
      if (chapters[0] === el) {
        var start = document.getElementById('rk-failure-start');
        if (start) list.push({ el: start, alone: false });
      }
      if (chapters[chapters.length - 1] === el) {
        ['rk-end', 'rk-failure-end'].forEach(function (id) {
          var after = document.getElementById(id);
          if (after) list.push({ el: after, alone: false });
        });
      }
      return list;
    }

    /* The item's top and bottom in document coordinates. */
    function itemOf(el) {
      var rect = el.getBoundingClientRect();
      var top = rect.top;
      var bottom = rect.bottom;
      extras(el).forEach(function (extra) {
        var box = extra.el.getBoundingClientRect();
        top = Math.min(top, box.top);
        bottom = Math.max(bottom, box.bottom);
      });
      var y = scrollTop();
      return { top: top + y, bottom: bottom + y };
    }

    function drawsWithoutText(box) {
      if (getComputedStyle(box).backgroundImage !== 'none') return true;
      return [':before', ':after'].some(function (pseudo) {
        var content = getComputedStyle(box, pseudo).content;
        return content && content !== 'none' && content !== 'normal';
      });
    }

    /* The line box a client rect sits in: a rect covers the glyphs, and the line adds half its leading
       above and below them, which the native renderer's line tops and bottoms include. */
    function lineHeightOf(element) {
      if (!lineHeights.has(element)) lineHeights.set(element, parseFloat(getComputedStyle(element).lineHeight));
      return lineHeights.get(element);
    }

    /*
     * Every seam and the end marker fit one page whole, as Mihon's transition page fits its screen and the text
     * renderer's marker does (NovelSeam.fitScale, fitPadding): the padding gives way first, then the card zooms
     * down whole, rewrapping as it shrinks. Natural size is read at no zoom each time, so this settles in one go.
     */
    function fitSeams() {
      if (!PAGED) return;
      var m = margins();
      var page = viewportHeight() - m.top - m.bottom;
      if (!(page > 0)) return;
      // A picture taller than a page is drawn a page tall (reader.css) unless that shrinks it past
      // MIN_PAGE_FIT_SCALE; then it keeps its width and runs across pages, as pictureBox draws it.
      document.documentElement.style.setProperty('--rk-page-height', page + 'px');
      // Every class first, then every height, then every toggle: a read after a write lays the page out
      // again, so interleaving them would cost one layout per picture.
      var pictures = Array.prototype.slice.call(document.querySelectorAll(CHAPTER_SELECTOR + ' img.rk-loaded'));
      pictures.forEach(function (img) { img.classList.add('rk-runs-on'); });
      var heights = pictures.map(function (img) { return img.getBoundingClientRect().height; });
      pictures.forEach(function (img, i) {
        img.classList.toggle('rk-runs-on', heights[i] > page && !shrinksToPage(heights[i], page));
      });
      var max = parseFloat(getComputedStyle(document.documentElement).getPropertyValue('--rk-seam-padding-vertical')) || 0;
      document.querySelectorAll('.rk-seam').forEach(function (seam) {
        var card = seam.firstElementChild;
        card.style.zoom = '';
        var natural = card.getBoundingClientRect().height;
        var scale = natural <= page ? 1 : (page - 1) / natural;
        var height = natural;
        if (scale < 1) {
          card.style.zoom = String(scale);
          // The unzoomed wrapper measures the card in the same pixels as the page on every WebView.
          seam.style.paddingTop = seam.style.paddingBottom = '0px';
          height = seam.getBoundingClientRect().height;
        }
        var padding = Math.floor(Math.max(0, Math.min(max, (page - height) / 2)));
        seam.style.paddingTop = padding + 'px';
        seam.style.paddingBottom = padding + 'px';
      });
    }

    function measure(id) {
      var el = chapterById(id);
      if (!el) return null;
      fitSeams();
      var item = itemOf(el);
      var y = scrollTop();
      var bands = [];
      function push(rect, alone) {
        if (rect.height > 0) bands.push([rect.top + y - item.top, rect.bottom + y - item.top, alone]);
      }
      extras(el).forEach(function (extra) { push(extra.el.getBoundingClientRect(), extra.alone); });
      lineHeights = new Map();
      var walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT, {
        acceptNode: function (node) {
          var parent = node.parentElement;
          return !parent || parent.closest('script, style') ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT;
        },
      });
      var range = document.createRange();
      while (walker.nextNode()) {
        var node = walker.currentNode;
        if (!node.nodeValue.trim()) continue;
        range.selectNodeContents(node);
        var rects = range.getClientRects();
        var lineHeight = lineHeightOf(node.parentElement);
        for (var i = 0; i < rects.length; i++) {
          var half = lineHeight > rects[i].height ? (lineHeight - rects[i].height) / 2 : 0;
          push({ top: rects[i].top - half, bottom: rects[i].bottom + half, height: rects[i].height }, false);
        }
      }
      lineHeights = null;
      // What draws without text: pictures, rules, media, controls, a failed picture's box, and an element with no
      // text that draws a background picture or generated content, as an illustration or a scene break can.
      el.querySelectorAll('*').forEach(function (box) {
        if (box.matches(DRAWN_SELECTOR)) {
          push(box.getBoundingClientRect(), false);
        } else if (!box.textContent.trim() && !box.closest('script, style, svg') && drawsWithoutText(box)) {
          push(box.getBoundingClientRect(), false);
        }
      });
      var m = margins();
      var text = el.getBoundingClientRect();
      return {
        bands: bands,
        height: item.bottom - item.top,
        contentHeight: viewportHeight() - m.top - m.bottom,
        // The chapter's own top in its item and its scroll range, the two state() measures a scroll
        // position against, so a page's share reopens the same while scrolling.
        textTop: text.top + y - item.top,
        scrollable: text.height - viewportHeight(),
      };
    }

    /* pageLine's top on screen, null without one. */
    function pageLineTop() {
      var top = pageLine ? place.topOf(pageLine.node, pageLine.offset) : null;
      if (top === null) pageLine = null;
      return top;
    }

    /* The chapter at the reader's line, how far down its item that line is and the column's own reading line
       is, and each held chapter's item height, which is what the host's measured pages are keyed on. */
    function where(cancelResume) {
      if (cancelResume) provisional = null;
      var line = pageLineTop();
      var reading = scrollTop() + readingTop();
      var probe = line === null ? reading : scrollTop() + line;
      var chapters = document.querySelectorAll(CHAPTER_SELECTOR);
      var heights = {};
      var at = null;
      for (var i = 0; i < chapters.length; i++) {
        var item = itemOf(chapters[i]);
        var id = chapters[i].getAttribute(CHAPTER_ID_ATTR);
        heights[id] = item.bottom - item.top;
        if (at === null || item.top <= probe + EDGE_TOLERANCE) {
          at = { id: id, y: probe - item.top, columnY: reading - item.top };
        }
      }
      if (at === null) return null;
      var m = margins();
      return {
        id: at.id,
        resume: provisional && provisional.id === at.id && imagesLanded(provisional.el) ? provisional.progress : null,
        y: at.y,
        columnY: at.columnY,
        heights: heights,
        contentHeight: viewportHeight() - m.top - m.bottom,
      };
    }

    function mask(id) {
      var el = document.createElement('div');
      el.id = id;
      el.className = 'rk-page-mask';
      document.body.appendChild(el);
      return el;
    }

    /* keepLine: a page put back after the column moved, which leaves the reader's line as it was. seam: a seam's
       page, which reports no place. second: a spread's second page, its top below this one's and its height. */
    function show(id, top, height, fraction, keepLine, seam, second, finishResume) {
      // The user can take over during the host's asynchronous page measurement.
      if (finishResume && !provisional) return null;
      if (finishResume) provisional = null;
      var el = chapterById(id);
      if (!el) return;
      var m = margins();
      var before = scrollTop();
      window.scrollTo({ top: Math.round(itemOf(el).top + top - m.top), behavior: 'instant' });
      if (!maskTop) maskTop = mask('rk-page-mask-top');
      if (!maskBottom) maskBottom = mask('rk-page-mask-bottom');
      maskTop.style.height = m.top + 'px';
      // A spread's second page sits below the first in the window, so the gap between the two is masked too.
      var bottom = second ? second.shift + second.height : height;
      maskBottom.style.top = (m.top + bottom) + 'px';
      if (SPREAD) {
        if (!maskBetween) maskBetween = mask('rk-page-mask-between');
        maskBetween.style.top = (m.top + height) + 'px';
        maskBetween.style.height = Math.max(0, second ? second.shift - height : 0) + 'px';
      }
      shown = {
        id: String(id), scrollY: scrollTop(), bottom: bottom, fraction: fraction, seam: seam === true,
      };
      // Holds the line landed on at once, as a seek does, so a change before the next frame keeps it.
      place.sync();
      if (!keepLine || pageLineTop() === null) {
        pageLine = place.line();
        // A page that starts inside a picture has no line of its own, and the nearest one is on an earlier
        // page: held, every turn from here would land back on that page. Then the reading top decides.
        var heldTop = pageLineTop();
        if (heldTop !== null && (heldTop < m.top - 1 || heldTop >= m.top + height)) pageLine = null;
      }
      onScroll();
      // A page is where the reader stops, and a jump the page cannot scroll itself may end in no scrollend.
      persist();
      // Whether the page is ready to read; one still waiting on pictures is reported when they land.
      var landed = imagesLanded(el);
      if (!landed) {
        whenImagesLanded(el, function () {
          if (provisional) return;
          if (shown && shown.id === String(id)) bridge().onPagedPicturesLanded(DOCUMENT_TOKEN, String(id));
        });
      }
      // Whether the column moved, which the host's view only follows a moment later, and the page's top margin,
      // which a spread's host masks above both pages.
      return {
        landed: landed && !provisional, provisional: !!provisional, moved: scrollTop() !== before, marginTop: m.top,
      };
    }

    /* Asks the host to put a whole page back, once a frame at most. */
    function moved() {
      if (!PAGED || !ready || notifyPending) return;
      notifyPending = true;
      requestAnimationFrame(function () {
        notifyPending = false;
        bridge().onPagedMoved(DOCUMENT_TOKEN);
      });
    }

    return {
      margins: margins,
      measure: function (id) { return measure(String(id)); },
      fitSeams: fitSeams,
      where: where,
      show: show,
      moved: moved,
      /* The reader or a follow chose another place, which pageLine must not pull them back from. */
      release: function () { pageLine = null; },
      /* A line seek names the reader's place, which the page shown for it starts above. */
      hold: function (node, offset) { if (PAGED) pageLine = { node: node, offset: offset }; },
      /* The line held, while it is still in the document. */
      line: function () { return pageLineTop() === null ? null : pageLine; },
      /* After a frame: whatever scrolled the page that was not a page being shown. */
      check: function () {
        if (PAGED && (!shown || Math.abs(scrollTop() - shown.scrollY) > 0.5)) moved();
      },
      /* The shown page's share of chapter id, null while another chapter or no page is on screen. */
      shownIn: function (id) {
        return PAGED && shown && shown.id === id ? shown.fraction : null;
      },
      /* Whether the page shown is a seam's, at the top of chapter id. */
      seamShown: function (id) {
        return PAGED && !!shown && shown.id === id && shown.seam;
      },
      /* The page's own extent on screen, which read aloud keeps to. */
      visible: function () {
        if (!PAGED || !shown) return null;
        var top = margins().top;
        return { top: top, bottom: top + shown.bottom };
      },
    };
  })();

  // endregion

  // region reporting

  function onFrame() {
    framePending = false;
    if (provisional) {
      if (!provisional.el.isConnected) provisional = null;
      else if (!PAGED && imagesLanded(provisional.el)) {
        window.rkReader.seekWithin(provisional.id, provisional.progress);
      }
    }
    // A layout change this frame has not rebuilt the boundaries for yet, and measured against the old
    // ones the corrected offset read as a place far down the chapter.
    if (place.sync() || imageSettled) {
      imageSettled = false;
      rebuildBoundaries();
    }
    var s = state();
    // A seam's page reports nothing, but a column it moved still asks for its page back.
    if (s.id === null) {
      if (s.seam) paged.check();
      return;
    }

    if (s.id !== lastChapterSeen) {
      lastChapterSeen = s.id;
      bridge().onVisibleChapter(DOCUMENT_TOKEN, s.id);
    }

    reportProgress(s);
    if (!provisional) topLine.report(s.id);
    // Here as well as on a rebuild, since an image landing without moving the layout reaches only
    // this frame, and it is what releases a chapter either report is holding.
    reportFits();
    reportEnds();
    paged.check();
  }

  /*
   * Throttled, because this drives the rail and the percentage overlay on every scroll frame. A report
   * the throttle holds back is sent once the interval has passed, or a scroll stopping inside it left
   * the rail on a place the reader had already left. A chapter finishing, or a different chapter, is
   * never held: the last value sent belongs to the chapter before, so it cannot stand for this one.
   * now sends past the throttle and drops whatever it held.
   */
  function reportProgress(s, now) {
    // The host drops a report sent before ready, and one remembered as sent is never sent again.
    if (!ready) return;
    if (now) {
      clearTimeout(heldReport);
      heldReport = null;
    }
    var sameChapter = s.id === lastReportedId;
    var finishing = s.progress >= 1 && lastReported !== 1;
    if (sameChapter && !finishing && s.progress === lastReported) return;
    var wait = REPORT_INTERVAL_MS - (Date.now() - lastReportedAt);
    if (!now && sameChapter && !finishing && wait > 0) {
      if (!heldReport) heldReport = setTimeout(function () { heldReport = null; onScroll(); }, wait);
      return;
    }
    lastReportedAt = Date.now();
    lastReported = s.progress;
    lastReportedId = s.id;
    bridge().onProgress(DOCUMENT_TOKEN, s.id, s.progress);
  }

  function onScroll() {
    if (framePending) return;
    framePending = true;
    requestAnimationFrame(onFrame);
  }

  /* Re-reads rather than reusing the last frame's value, so a chapter switch mid-scroll cannot
     persist a position against the chapter the reader has already left. */
  function persist(retries) {
    if (retries === undefined) retries = 3;
    if (retries > 0 && Date.now() - lastResizeAt < SETTLE_MS) {
      setTimeout(function () { persist(retries - 1); }, SETTLE_MS);
      return;
    }
    var s = state();
    if (s.id === null) return;
    // The settled report is the scroll's last: a live one still held back is sent now, ahead of it, so
    // neither the throttle nor the frame after can land one behind it and mark the place unsettled again.
    reportProgress(s, true);
    bridge().onProgressSettled(DOCUMENT_TOKEN, s.id, s.progress);
  }

  // endregion

  // region behaviours core.js used to own

  /*
   * Bolds the opening of each word. The length table and the word rule are text-vide's own, mirrored
   * from NovelBionicSpans so the two renderers emphasise the same letters; the androidTest
   * bionicBoldsTheLettersTheNativeRendererDoes runs both.
   */
  var FIXATION = [0, 4, 12, 17, 24, 29, 35, 42, 48];
  // A run, then checked for its letter: a pattern that finds the letter inside the run backtracks
  // quadratically over a long run of digits.
  var WORD = /[\p{L}\p{Nd}]+/gu;
  var LETTER = /\p{L}/u;

  function boldLength(wordLength) {
    for (var i = 0; i < FIXATION.length; i++) {
      if (wordLength <= FIXATION[i]) return Math.max(wordLength - i, 0);
    }
    return Math.max(wordLength - FIXATION.length, 0);
  }

  // Where a word cannot run on, as the native renderer's Html.fromHtml breaks its text there.
  var BIONIC_BLOCKS = 'p, div, li, ul, ol, h1, h2, h3, h4, h5, h6, blockquote, pre, table, tr, td, th, ' +
    'dl, dd, dt, section, article, figure, figcaption';

  function applyBionic(root) {
    // A chapter's own script and style blocks are text nodes too, and wrapping them in spans empties
    // them: an element child is not script or CSS, so the chapter's styling and code were lost. Text
    // already inside a span this made is skipped, or switching bionic off and on nests the emphasis.
    var walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT | NodeFilter.SHOW_ELEMENT, {
      acceptNode: function (node) {
        if (node.nodeType === Node.TEXT_NODE) return NodeFilter.FILTER_ACCEPT;
        var skipped = node.nodeName === 'SCRIPT' || node.nodeName === 'STYLE' || node.classList.contains('rk-bionic');
        return skipped ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT;
      },
    });
    // The words are read across the whole run of inline text, as the native renderer reads its one
    // Spannable, so a word split by markup (<i>un</i>believable) is still one word.
    var texts = [], starts = [], flat = '', broken = false, lastBlock = null;
    while (walker.nextNode()) {
      var node = walker.currentNode;
      if (node.nodeType !== Node.TEXT_NODE) {
        // A picture too: the native renderer lifts each one out of its paragraph into a block of its own.
        if (node.matches(BIONIC_BLOCKS + ', br, hr, img')) broken = true;
        continue;
      }
      var block = node.parentElement && node.parentElement.closest(BIONIC_BLOCKS);
      if (broken || block !== lastBlock) flat += '\n';
      broken = false;
      lastBlock = block;
      texts.push(node);
      starts.push(flat.length);
      flat += node.nodeValue;
    }
    var bolds = texts.map(function () { return []; });
    var at = 0;
    var match;
    WORD.lastIndex = 0;
    while ((match = WORD.exec(flat)) !== null) {
      if (!LETTER.test(match[0])) continue;
      var end = match.index + boldLength(match[0].length);
      while (at < texts.length - 1 && starts[at + 1] <= match.index) at++;
      for (var i = at; i < texts.length && starts[i] < end; i++) {
        var from = Math.max(match.index, starts[i]) - starts[i];
        var to = Math.min(end, starts[i] + texts[i].nodeValue.length) - starts[i];
        if (to > from) bolds[i].push([from, to]);
      }
    }
    texts.forEach(function (node, i) {
      if (node.nodeValue.trim()) node.parentNode.replaceChild(emphasised(node.nodeValue, bolds[i]), node);
    });
  }

  // Built from nodes, never markup: the text is already decoded, so a chapter's escaped `&lt;i&gt;`
  // arrives here as `<i>` and would become a tag. bolds are [from, to) runs of text, in order.
  function emphasised(text, bolds) {
    var span = document.createElement('span');
    span.className = 'rk-bionic';
    readerMarked.add(span);
    var from = 0;
    bolds.forEach(function (run) {
      if (run[0] > from) span.appendChild(document.createTextNode(text.slice(from, run[0])));
      var bold = document.createElement('b');
      bold.textContent = text.slice(run[0], run[1]);
      span.appendChild(bold);
      from = run[1];
    });
    if (from < text.length) span.appendChild(document.createTextNode(text.slice(from)));
    return span;
  }

  /*
   * Bionic emphasis is switched by a class on the root, not by undoing applyBionic: that replaces
   * text nodes with spans and cannot be unwound, so switching the setting off used to leave the
   * emphasis in place until the chapter was reopened.
   */
  function syncBionic() {
    document.documentElement.classList.toggle('rk-bionic-on', !!settings.bionic);
  }

  /* A link's fragment when it points into its own chapter, else null: a bare #name, or the chapter's trusted
     base with one, the rule NovelChapterAddress.fragmentInDocument gives the native reader. */
  function fragmentWithin(link, chapter) {
    // Trimmed, as a browser and NovelChapterAddress.absolute read an address.
    var href = link.getAttribute('href').trim();
    if (href.charAt(0) === '#') return href.substring(1);
    var id = chapter.getAttribute(CHAPTER_ID_ATTR);
    var base = id in chapterBases ? chapterBases[id] : DOCUMENT_BASE;
    var address = link.href;
    if (!base || address.indexOf(base + '#') !== 0) return null;
    return address.substring(address.indexOf('#') + 1);
  }

  /* pageSwipeStep's gate (ChapterSwipe.kt), strict comparisons included: true forward (the finger moving
     left), false back, null for none. */
  function swipeStep(dx, dy, minimum) {
    if (Math.abs(dx) <= minimum || Math.abs(dx) <= Math.abs(dy) * SWIPE_SIDEWAYS) return null;
    return dx < 0;
  }

  /* The loaded picture in a chapter a touch on [target] lands on, else null. */
  function pictureAt(target) {
    var img = target && target.closest ? target.closest('img.rk-loaded') : null;
    return img && img.closest(CHAPTER_SELECTOR) ? img : null;
  }

  function openPicture(img) {
    var chapter = img.closest(CHAPTER_SELECTOR);
    bridge().onPictureOpened(DOCUMENT_TOKEN, img.currentSrc || img.getAttribute('src') || '',
      (chapter && chapter.getAttribute(CHAPTER_ID_ATTR)) || '');
  }

  /* The translated stretch a touch on [target] lands on, else null; never while text is selectable, where a
     long press selects. */
  function originalAt(target) {
    var mark = target && target.closest ? target.closest('[data-rk-src]') : null;
    // Beside a short last line the finger is on the block, which answers for the one stretch it holds
    if (!mark && target && target.querySelectorAll) {
      var held = target.querySelectorAll(':scope > [data-rk-src]');
      if (held.length === 1) mark = held[0];
    }
    if (!mark || !mark.closest(CHAPTER_SELECTOR)) return null;
    var style = getComputedStyle(document.body);
    return (style.webkitUserSelect || style.userSelect) === 'none' ? mark : null;
  }

  function openOriginal(mark) {
    var chapter = mark.closest(CHAPTER_SELECTOR);
    bridge().onOriginalAsked(DOCUMENT_TOKEN, mark.getAttribute('data-rk-src') || '',
      (chapter && chapter.getAttribute(CHAPTER_ID_ATTR)) || '');
  }

  /* Opens the originals of the translated stretches the selection touches, in the chapter it starts in; false when
     it touches none. */
  function openSelectedOriginals() {
    var selection = window.getSelection();
    if (!selection || selection.rangeCount === 0 || selection.isCollapsed) return false;
    var range = selection.getRangeAt(0);
    var marks = Array.prototype.filter.call(document.querySelectorAll('[data-rk-src]'), function (mark) {
      return range.intersectsNode(mark) && mark.closest(CHAPTER_SELECTOR);
    });
    if (!marks.length) return false;
    var chapter = marks[0].closest(CHAPTER_SELECTOR);
    var indices = marks
      .filter(function (mark) { return mark.closest(CHAPTER_SELECTOR) === chapter; })
      .map(function (mark) { return mark.getAttribute('data-rk-src'); });
    bridge().onOriginalAsked(DOCUMENT_TOKEN, indices.join(','), chapter.getAttribute(CHAPTER_ID_ATTR) || '');
    return true;
  }

  function installGestures() {
    // `multi`: the touch has had a second finger down, so it is neither a tap nor a swipe (ChapterSwipe.kt).
    var startX = 0, startY = 0, startAt = 0, moved = false, multi = false;
    // A long press on a picture opens it, and leaves the touch no tap or swipe.
    var press = null, opened = false;
    function endPress() {
      if (press !== null) clearTimeout(press);
      press = null;
    }
    // A picture's long press is the viewer's, and a translated stretch's shows its original, never the browser's
    // selection or menu.
    document.addEventListener('contextmenu', function (e) {
      if (pictureAt(e.target) || originalAt(e.target)) e.preventDefault();
    });
    // Only a finger counts. A chapter's own script can build touch events, and the token it cannot
    // read would not stop it: these listeners would send the call for it, stepping the chapter.
    document.addEventListener('touchstart', function (e) {
      if (!e.isTrusted) return;
      if (!PAGED && provisional) provisional.touched = true;
      // A finger on the page takes the scroll over, as it stops a fling.
      glide.stop();
      endPress();
      if (e.touches.length !== 1) {
        multi = true;
        return;
      }
      startX = e.touches[0].clientX;
      startY = e.touches[0].clientY;
      startAt = Date.now();
      moved = false;
      multi = false;
      opened = false;
      var picture = pictureAt(e.target);
      var original = picture ? null : originalAt(e.target);
      if (picture || original) {
        press = setTimeout(function () {
          press = null;
          if (moved || multi) return;
          opened = true;
          if (picture) openPicture(picture); else openOriginal(original);
        }, LONG_PRESS_MS);
      }
    }, { passive: true });

    document.addEventListener('touchmove', function (e) {
      if (!e.isTrusted || e.touches.length !== 1) return;
      // A touch that has travelled past TOUCH_SLOP_PX is a drag and never a tap, the rule and the slop
      // hasTravelled (ChapterSwipe.kt) gives the native renderer.
      if (Math.abs(e.touches[0].clientX - startX) > TOUCH_SLOP_PX ||
        Math.abs(e.touches[0].clientY - startY) > TOUCH_SLOP_PX) moved = true;
      if (moved) endPress();
      if (moved) onReaderMove();
    }, { passive: true });

    document.addEventListener('wheel', function (e) {
      if (e.isTrusted) onReaderMove();
    }, { passive: true });

    // Sources number footnotes per chapter, so the chapters one page holds repeat ids and the browser's
    // own jump lands on the first, often in the chapter above. The target is looked up in the link's own.
    document.addEventListener('click', function (e) {
      var link = e.target && e.target.closest && e.target.closest('a[href]');
      var chapter = link && link.closest(CHAPTER_SELECTOR);
      var fragment = chapter ? fragmentWithin(link, chapter) : null;
      if (fragment === null) return;
      e.preventDefault();
      var target = anchorTarget(chapter, fragment);
      if (!target) return;
      onReaderMove();
      paged.release();
      window.scrollTo({ top: window.scrollY + target.getBoundingClientRect().top - readingTop(), behavior: 'instant' });
      place.sync();
    }, true);

    document.addEventListener('keydown', function (e) {
      if (e.isTrusted && SCROLL_KEYS.indexOf(e.key) >= 0) onReaderMove();
    });

    document.addEventListener('touchend', function (e) {
      // Only the last finger's lift ends the touch.
      if (!e.isTrusted) return;
      endPress();
      if (e.touches.length !== 0 || multi || opened) return;
      var touch = e.changedTouches && e.changedTouches[0];
      if (!touch) return;
      var dx = touch.clientX - startX;
      var dy = touch.clientY - startY;
      var elapsed = Date.now() - startAt;

      // pageSwipeStep's rule (ChapterSwipe.kt): paged, a swipe turns the page whatever the setting, as a
      // pager's does. The host turns it the way the pages lie.
      if (PAGED) {
        var page = swipeStep(dx, dy, PAGE_SWIPE_MIN_PX);
        if (page !== null) {
          bridge().onStepChapter(DOCUMENT_TOKEN, page);
          return;
        }
      } else if (settings.swipe) {
        // chapterSwipeStep's rule (ChapterSwipe.kt): the page turn's gate, and started on the half it
        // moves away from. A swipe that clears the gate but starts on the wrong half falls through to
        // the tap check below, where `moved` discards it.
        var forward = swipeStep(dx, dy, SWIPE_MIN_PX);
        var middle = window.innerWidth / 2;
        if (forward !== null && (forward ? startX >= middle : startX <= middle)) {
          bridge().onStepChapter(DOCUMENT_TOKEN, forward);
          return;
        }
      }
      // The long-press delay, so a hold too short to open a picture is still a tap.
      if (moved || elapsed > LONG_PRESS_MS) return;
      // A tap on a link, or anywhere on the failure box, is that control's, not the reader's. The
      // whole box rather than just its Retry, as the native renderer draws the same line.
      if (e.target && e.target.closest && e.target.closest('a[href], button, .rk-failure')) return;
      var picture = PICTURE_OPENS_ON_TAP ? pictureAt(e.target) : null;
      if (picture) {
        openPicture(picture);
        return;
      }

      // The host reads the tap zones, the same rule the native renderer asks, and scrolls back through
      // scrollSmoothlyBy when a zone says to.
      bridge().onTap(DOCUMENT_TOKEN, touch.clientX / window.innerWidth, touch.clientY / window.innerHeight);
    }, { passive: true });
  }

  /*
   * A smooth scroll made of relative steps, one a frame. The browser's own heads for a position
   * fixed when it starts, and crossing a boundary adds or drops a chapter above the reader
   * mid-animation, so it finished a whole chapter away. Relative steps ride on the place-holding
   * that keeps the text still, as the native renderer's smoothScrollBy does. Tsundoku avoids the
   * question by jumping without animating.
   */
  var glide = (function () {
    var DURATION_MS = 300;
    var raf = null, start = 0, total = 0, done = 0;
    function frame(now) {
      if (!start) start = now;
      var t = Math.min((now - start) / DURATION_MS, 1);
      var step = Math.round(total * (1 - Math.pow(1 - t, 3)) - done);
      if (step !== 0) {
        window.scrollBy({ top: step, behavior: 'instant' });
        done += step;
      }
      raf = t < 1 ? requestAnimationFrame(frame) : null;
    }
    return {
      running: function () { return raf !== null; },
      // A second press while one is running carries on from where that one had got to.
      by: function (dy) {
        total = total - done + dy;
        done = 0;
        start = 0;
        if (!raf) raf = requestAnimationFrame(frame);
      },
      stop: function () {
        if (raf) cancelAnimationFrame(raf);
        raf = null;
        total = 0;
        done = 0;
      },
    };
  })();

  /*
   * Auto-scroll as a rate rather than a step per frame, because a fixed step ran at double speed on
   * a 120Hz display. The instant behaviour is load-bearing: the stylesheet sets smooth scrolling, so
   * a plain scrollBy starts an animation the next frame interrupts, which crawls and stutters.
   */
  var autoScroll = (function () {
    var raf = null, rate = 0, last = 0, carry = 0;
    // The distance is carried between frames and spent in whole device pixels, as FrameScroller does:
    // the page rounds each step to one, so a slow speed on a fast screen otherwise never moves, and on
    // a 60Hz one runs well over its speed. What actually moved is taken off, since the page may round a
    // step FrameScroller would spend whole, and a step that moves nothing (the chapter's end) drops the carry.
    var FRAMES_PER_SECOND = __FRAMES_PER_SECOND__;
    function step(now) {
      if (last) {
        carry += rate * (now - last) / 1000;
        var ratio = window.devicePixelRatio || 1;
        var whole = Math.trunc(carry * ratio) / ratio;
        if (whole !== 0) {
          var before = window.scrollY;
          window.scrollBy({ top: whole, behavior: 'instant' });
          var moved = window.scrollY - before;
          if (moved !== 0) provisional = null;
          carry = moved === 0 ? 0 : carry - moved;
        }
      }
      last = now;
      raf = requestAnimationFrame(step);
    }
    return {
      start: function (perFrame) {
        rate = perFrame * FRAMES_PER_SECOND;
        if (!raf) { last = 0; carry = 0; raf = requestAnimationFrame(step); }
      },
      stop: function () {
        if (!raf) return;
        cancelAnimationFrame(raf);
        raf = null;
      },
      running: function () { return raf !== null; },
    };
  })();

  // endregion

  // region read-aloud

  /*
   * The chapter as read-aloud counts it, by the rule the native renderer applies (ReadAloudText.kt): a
   * paragraph is a non-blank line of what the page shows, ruby readings and bilingual originals left out.
   * innerText is what the page shows, so it is read with the readings hidden for that one synchronous
   * read, which never paints. Each paragraph also gets a Range over its text nodes, found by matching its non-space
   * characters in order, which the mark is drawn over and the follow measures.
   */
  var readAloud = (function () {
    var OBJECT_REPLACEMENT = String.fromCharCode(0xFFFC);
    var MARKS = ['rk-tts-background', 'rk-tts-underline'];
    // Per chapter id, dropped whenever the chapters' DOM changes, since a Range over a replaced text
    // node collapses: bionic emphasis, an insert and a chapter's own script all replace some.
    var cache = {};
    var spoken = null;
    var overlay = null;
    // What the reader's chrome covers from each edge, in CSS pixels, from the host's setObscured.
    var obscured = { top: 0, bottom: 0 };

    /* The part of the screen the reader can see text in: below the inset and clear of the chrome. */
    function uncovered() {
      var page = paged.visible() || { top: 0, bottom: viewportHeight() };
      return {
        top: Math.max(insetTop(), obscured.top, page.top),
        bottom: Math.min(windowHeight() - obscured.bottom, page.bottom),
      };
    }

    function normalise(line) {
      return line.split(OBJECT_REPLACEMENT).join('').replace(/\s+/g, ' ').trim();
    }

    function build(el) {
      var root = document.documentElement;
      root.classList.add('rk-readings-hidden');
      var shown;
      try {
        shown = el.innerText;
      } finally {
        root.classList.remove('rk-readings-hidden');
      }
      var texts = shown.split('\n').map(normalise).filter(function (line) { return line.length > 0; });
      var chars = [], nodes = [], offsets = [];
      var walker = countedTextWalker(el);
      while (walker.nextNode()) {
        var node = walker.currentNode;
        var value = node.nodeValue;
        for (var i = 0; i < value.length; i++) {
          if (countedLength(value[i]) === 0) continue;
          chars.push(value[i]);
          nodes.push(node);
          offsets.push(i);
        }
      }
      var flat = chars.join('');
      var cursor = 0;
      function rangeOver(first, last) {
        var range = document.createRange();
        range.setStart(nodes[first], offsets[first]);
        range.setEnd(nodes[last], offsets[last] + 1);
        return range;
      }
      // Searched rather than walked in step, so text the page hides (and innerText leaves out) is skipped.
      var starts = texts.map(function (text) {
        var key = text.replace(/\s/g, '');
        var at = flat.indexOf(key, cursor);
        if (at < 0) return -1;
        cursor = at + key.length;
        return at;
      });
      var ranges = texts.map(function (text, i) {
        return starts[i] < 0 ? null : rangeOver(starts[i], starts[i] + text.replace(/\s/g, '').length - 1);
      });
      /*
       * Part of paragraph i, from and to being offsets in its text. Located by counting the non-space
       * characters before each end, the rule the paragraph itself was found by; null when the part holds none.
       */
      function part(i, from, to) {
        if (starts[i] < 0) return null;
        var text = texts[i];
        var before = text.slice(0, from).replace(/\s/g, '').length;
        var inside = text.slice(from, to).replace(/\s/g, '').length;
        if (inside === 0) return null;
        return rangeOver(starts[i] + before, starts[i] + before + inside - 1);
      }
      return { texts: texts, ranges: ranges, part: part };
    }

    function entry(id) {
      if (!cache[id]) {
        var el = chapterById(id);
        if (!el) return null;
        cache[id] = build(el);
      }
      return cache[id];
    }

    /*
     * The spoken sentence's range, or the paragraph's when no sentence is named or it cannot be found,
     * dropping the position once its chapter has left the page.
     */
    function spokenRange() {
      if (!spoken) return null;
      var found = entry(spoken.id);
      if (!found) {
        spoken = null;
        return null;
      }
      var sentence = spoken.from >= 0 && found.texts[spoken.index] ? found.part(spoken.index, spoken.from, spoken.to) : null;
      return sentence || found.ranges[spoken.index] || null;
    }

    function clear() {
      if (window.CSS && CSS.highlights) MARKS.forEach(function (name) { CSS.highlights.delete(name); });
      if (overlay) overlay.textContent = '';
    }

    /*
     * The Custom Highlight API draws background and underline in the text's own layout, so they move
     * with it. It cannot draw a box, and an old WebView has no such API, so both of those are boxes
     * placed from the range's rectangles (a background one behind the text) and placed again whenever
     * the layout changes.
     */
    function draw() {
      clear();
      var range = spokenRange();
      var options = settings.readAloud;
      if (!range || !options.highlight) return;
      if (options.style !== 'OUTLINE' && window.CSS && CSS.highlights && typeof Highlight === 'function') {
        markStyle(options);
        CSS.highlights.set('rk-tts-' + options.style.toLowerCase(), new Highlight(range));
        return;
      }
      drawBoxes(range, options);
    }

    // Literal colours rather than custom properties, which a highlight pseudo-element does not reliably
    // inherit from the page.
    function markStyle(options) {
      var el = document.getElementById('rk-tts-style');
      if (!el) {
        el = document.createElement('style');
        el.id = 'rk-tts-style';
        document.head.appendChild(el);
      }
      el.textContent =
        '::highlight(rk-tts-background) { background-color: ' + options.color + '; color: ' + options.textColor + '; }' +
        '::highlight(rk-tts-underline) { text-decoration: underline; }';
    }

    function textColorAt(range) {
      var node = range.startContainer;
      var el = node.nodeType === Node.ELEMENT_NODE ? node : node.parentElement;
      return el ? getComputedStyle(el).color : 'currentColor';
    }

    function drawBoxes(range, options) {
      if (!overlay) {
        overlay = document.createElement('div');
        overlay.id = 'rk-tts-overlay';
        document.body.appendChild(overlay);
      }
      var outline = options.style === 'OUTLINE';
      var rects = outline ? [range.getBoundingClientRect()] : range.getClientRects();
      var pad = outline ? OUTLINE_PAD_PX : 0;
      // An underline takes the text's colour, as the Highlight path's text-decoration and the native renderer do.
      var lineColor = options.style === 'UNDERLINE' ? textColorAt(range) : options.color;
      for (var i = 0; i < rects.length; i++) {
        var box = document.createElement('div');
        box.className = 'rk-tts-box rk-tts-' + options.style.toLowerCase();
        box.style.left = (rects[i].left + window.scrollX - pad) + 'px';
        box.style.top = (rects[i].top + window.scrollY - pad) + 'px';
        box.style.width = (rects[i].width + pad * 2) + 'px';
        box.style.height = (rects[i].height + pad * 2) + 'px';
        box.style.borderColor = lineColor;
        if (options.style === 'BACKGROUND') box.style.backgroundColor = options.color;
        overlay.appendChild(box);
      }
    }

    /*
     * The native renderer's rule: nothing moves while the paragraph is fully on screen, and otherwise
     * it goes to the top or the middle of the uncovered screen. Through the page's own relative glide,
     * which the place-holding keeps on target while a chapter arrives or leaves above it.
     */
    function follow() {
      var options = settings.readAloud;
      var range = spokenRange();
      if (!range || !options.keepInView) return;
      var rect = range.getBoundingClientRect();
      var visible = uncovered();
      // Paged, by page: text starting on this one stays, since the host would only show it again. Otherwise it goes to
      // the reading line, where the host then shows the page holding it.
      if (PAGED) {
        if (rect.top >= visible.top - EDGE_TOLERANCE && rect.top < visible.bottom) return;
        paged.release();
        window.scrollBy({ top: Math.round(rect.top - readingTop()), behavior: 'instant' });
        return;
      }
      if (rect.top >= visible.top - EDGE_TOLERANCE && rect.bottom <= visible.bottom + EDGE_TOLERANCE) return;
      var available = visible.bottom - visible.top;
      var target = options.scrollToTop || rect.height >= available
        ? visible.top
        : visible.top + (available - rect.height) / 2;
      glide.stop();
      glide.by(Math.round(rect.top - target));
    }

    return {
      paragraphs: function (id) {
        var found = entry(String(id));
        return found ? found.texts : null;
      },
      firstVisible: function () {
        var visible = uncovered();
        var chapters = document.querySelectorAll(CHAPTER_SELECTOR);
        for (var c = 0; c < chapters.length; c++) {
          var bounds = chapters[c].getBoundingClientRect();
          if (bounds.bottom <= visible.top || bounds.top >= visible.bottom) continue;
          var id = chapters[c].getAttribute(CHAPTER_ID_ATTR);
          var ranges = entry(id).ranges;
          for (var i = 0; i < ranges.length; i++) {
            if (!ranges[i]) continue;
            var lines = ranges[i].getClientRects();
            if (!lines.length) continue;
            // A paragraph counts while its last line can be read whole, as firstParagraphOnScreen says natively.
            var lastLine = lines[lines.length - 1];
            if (lastLine.top >= visible.top - EDGE_TOLERANCE && lines[0].top < visible.bottom) {
              provisional = null;
              return { id: id, paragraph: i };
            }
          }
        }
        return null;
      },
      /* from and to name the sentence being spoken inside the paragraph, and -1 names the whole paragraph. */
      highlight: function (id, index, from, to, follows) {
        spoken = id === null ? null : { id: String(id), index: index, from: from, to: to };
        draw();
        if (id !== null && follows) provisional = null;
        if (follows) follow();
      },
      /* Read by the next choice only: following here would move the text as the chrome comes up. */
      setObscured: function (top, bottom) {
        obscured = { top: top, bottom: bottom };
      },
      redraw: draw,
      /* Boxes sit at fixed page coordinates, so a layout change lays them again; a highlight moves itself. */
      reposition: function () {
        if (overlay && overlay.firstChild) draw();
      },
      invalidate: function () {
        cache = {};
        if (spoken) draw();
      },
    };
  })();

  // endregion

  // region the host's handle

  window.rkReader = {
    readAloud: readAloud,
    paged: paged,
    addSourceCss: addSourceCss,
    openSelectedOriginals: openSelectedOriginals,
    /* Called after any insert, so the next frame measures the shape the reader is actually in. */
    refresh: function () {
      rebuildBoundaries();
      onScroll();
    },
    setSettings: function (next) {
      var wasBionic = settings.bionic;
      Object.keys(next).forEach(function (k) { settings[k] = next[k]; });
      if (settings.bionic && !wasBionic) {
        place.across(function () { document.querySelectorAll(CHAPTER_SELECTOR).forEach(applyBionic); });
      }
      syncBionic();
      if (next.readAloud) readAloud.redraw();
    },
    setSnippetCss: setSnippetCss,
    /* The face for a font picked while this page is open; the family itself arrives as a variable. */
    setFontFace: function (css) {
      document.getElementById('rk-font-face').textContent = css;
    },
    /* The volume keys' page step, through the same relative animation as a tap. */
    scrollSmoothlyBy: function (dy) {
      onReaderMove();
      glide.by(dy);
    },
    autoScrollStart: function (perFrame) { autoScroll.start(perFrame); },
    autoScrollStop: function () { autoScroll.stop(); },
    /* Scrolls so a chapter's own fraction is the reading position, which is how a restore and the
       rail both land somewhere inside one chapter of a window rather than of the document. */
    seekWithin: function (chapterId, fraction) {
      provisional = null;
      topLine.forget();
      rebuildBoundaries();
      for (var i = 0; i < boundaries.length; i++) {
        if (boundaries[i].id !== String(chapterId)) continue;
        // The inverse of state()'s measure, so a seek and a report cannot drift apart.
        var usable = Math.max(boundaries[i].height - viewportHeight(), 1);
        // Rounded, so a seek to a chapter's own start lands on it rather than a fraction below.
        window.scrollTo({ top: Math.round(boundaries[i].start + usable * fraction), behavior: 'instant' });
        // Holds the line landed on at once, so a change arriving before the next frame is not measured
        // against the line the seek left.
        place.sync();
        // The reader is now in this chapter by construction, so the next frame must not report the
        // one above and hand the rest of a rail drag a target the reader has already left. Said when it
        // changes: the host may hold a report of another chapter still on its way, which would be last.
        var id = String(chapterId);
        if (id !== lastChapterSeen) bridge().onVisibleChapter(DOCUMENT_TOKEN, id);
        lastChapterSeen = id;
        return;
      }
    },
    /*
     * baseUrl is the chapter's own, or absent for one with none (a download). seam is the marker
     * between it and the chapter it joins, as the host worked it out (NovelSeam), or null for none.
     */
    appendChapter: function (id, html, baseUrl, seam) {
      insertChapter(id, html, baseUrl, false, seam);
    },
    prependChapter: function (id, html, baseUrl, seam) {
      insertChapter(id, html, baseUrl, true, seam);
    },
    /*
     * Replaces the marker that introduces chapter id with seam, or removes it for null: the host
     * re-decides every seam when the setting that hides them changes. The place-holding keeps the
     * reader still, as it does for a chapter arriving above.
     */
    setSeam: function (id, seam) {
      var el = chapterById(id);
      if (!el) return;
      var above = el.previousElementSibling;
      if (above && above.classList.contains('rk-seam')) above.parentNode.removeChild(above);
      if (seam) el.parentNode.insertBefore(buildSeam(seam), el);
      window.rkReader.refresh();
    },
    /*
     * The marker below the novel's last chapter, or null to clear it. Outside the chapter container
     * like a failure, so it is never counted as chapter height nor taken for a chapter's seam.
     */
    setEnd: function (end) {
      var existing = document.getElementById('rk-end');
      if (existing) existing.parentNode.removeChild(existing);
      if (end) {
        var marker = buildSeam(end);
        marker.id = 'rk-end';
        var container = document.getElementById('rk-chapters');
        container.parentNode.insertBefore(marker, container.nextSibling);
      }
      window.rkReader.refresh();
    },
    /*
     * Why the window stops at an edge, drawn as the text renderer draws it (NovelBoundaryFailureView):
     * the heading, the source's own message under it when there is one, and Retry, which turns into
     * progress once tapped. Outside the chapter container, so it can never be counted as chapter
     * height. failure is { heading, message, retry } from the host, or null to clear that edge.
     */
    setBoundaryFailure: function (atStart, failure) {
      var id = atStart ? 'rk-failure-start' : 'rk-failure-end';
      var existing = document.getElementById(id);
      if (existing) existing.parentNode.removeChild(existing);
      if (!failure) return;
      var box = document.createElement('div');
      box.id = id;
      box.className = 'rk-failure';
      box.appendChild(textBlock('rk-failure-heading', failure.heading));
      if (failure.message) box.appendChild(textBlock('rk-failure-message', failure.message));
      var button = document.createElement('button');
      button.className = 'rk-failure-retry';
      button.textContent = failure.retry;
      // A chapter's script clicking it would refetch the failed chapter past the host's cooldown.
      button.addEventListener('click', function (e) {
        if (!e.isTrusted) return;
        var progress = document.createElement('div');
        progress.className = 'rk-failure-progress';
        button.parentNode.replaceChild(progress, button);
        bridge().onRetryBoundary(DOCUMENT_TOKEN, !atStart);
      });
      box.appendChild(button);
      var container = document.getElementById('rk-chapters');
      if (atStart) {
        container.parentNode.insertBefore(box, container);
      } else {
        container.parentNode.appendChild(box);
      }
    },
    evictChapter: function (id) {
      var el = chapterById(id);
      if (!el) return;
      // The seam belonging to a chapter is the one above it, except for the first chapter, whose
      // seam is below because a seam introduces what follows it. Taking the wrong side strands one.
      var seam = el.previousElementSibling;
      if (!seam || !seam.classList.contains('rk-seam')) seam = el.nextElementSibling;
      el.parentNode.removeChild(el);
      if (seam && seam.classList.contains('rk-seam')) seam.parentNode.removeChild(seam);
      rebuildBoundaries();
    },
  };

  function buildChapter(id, html, baseUrl) {
    var el = document.createElement('div');
    el.className = 'rk-chapter';
    el.setAttribute(CHAPTER_ID_ATTR, String(id));
    el.appendChild(chapterContent(html, baseUrl));
    ownStyles(el);
    if (settings.bionic) applyBionic(el);
    return el;
  }

  // A value with a scheme, or a fragment, does not depend on a base and is left as written.
  var HAS_SCHEME = /^[a-z][a-z0-9+.-]*:/i;
  // One srcset candidate as the browser splits it: a URL runs to whitespace and can hold commas (a
  // data: URI), then either the commas that end it or its descriptors up to the next comma.
  var SRCSET_CANDIDATE = /([\s,]*)(\S+?)(,+(?=\s|$)|(?=\s|$)[^,]*)/g;

  /*
   * Takes the reader's chapter marker off a chapter's own markup, which a source can carry. Left on, the
   * nested element reads as a chapter of its own, and progress, ends and fits past it name the wrong one.
   * The seam class and the reader's own ids go too: fitSeams reads a seam's card, and setEnd and
   * setFailure replace whatever element carries their id. So do a failure box's, a bionic span's and a
   * loaded picture's classes, which read aloud, the top line, taps, bionic and fitSeams read anywhere in a chapter.
   */
  function disownMarkers(root) {
    var owned = CHAPTER_SELECTOR + ', [' + CHAPTER_ID_ATTR + '], .rk-seam, .rk-failure, .rk-bionic, img.rk-loaded, ' +
      '[id^="rk-"]';
    root.querySelectorAll(owned).forEach(function (node) {
      if (readerMarked.has(node)) return;
      node.classList.remove('rk-chapter', 'rk-seam', 'rk-failure', 'rk-bionic', 'rk-loaded');
      node.removeAttribute(CHAPTER_ID_ATTR);
      if (node.id.indexOf('rk-') === 0) node.removeAttribute('id');
    });
  }

  /*
   * Limits a chapter's own style blocks to that chapter, since several share the page. Its body rules go to the
   * chapter's element, and its rules for the root pass on custom properties alone, as the rest styled the whole
   * page. Rules without a block of others (an import, a font) and keyframes name nothing on the page, so they
   * stay outside the scope. A linked stylesheet still reaches the whole page. From LNReader (28b48a4b).
   */
  function ownStyles(chapter) {
    chapter.querySelectorAll('style').forEach(function (style) {
      // Parsed on its own, as a chapter not in the page yet has no sheet, and for no medium, so it draws nothing.
      var parsed = document.createElement('style');
      parsed.media = 'not all';
      parsed.textContent = style.textContent;
      document.head.appendChild(parsed);
      var rules = Array.from(parsed.sheet.cssRules);
      document.head.removeChild(parsed);
      rules.forEach(retargetRoot);
      var free = function (rule) { return !rule.cssRules || rule instanceof CSSKeyframesRule; };
      var text = function (rule) { return rule.cssText; };
      style.textContent = rules.filter(free).map(text).join('\n') +
        '\n@scope ([' + CHAPTER_ID_ATTR + '="' + chapter.getAttribute(CHAPTER_ID_ATTR) + '"]) {\n' +
        rules.filter(function (rule) { return !free(rule); }).map(text).join('\n') + '\n}';
    });
  }

  // Weighs what the body or html it stands for did, so a chapter's own rules still settle among themselves.
  var CHAPTER_ITSELF = 'div:where(:scope)';
  var ROOT_ONLY = /^(?:html|:root)(?:, (?:html|:root))*$/i;
  var ROOT_OR_BODY = /(?<![\w.#"-])(?:(?:(?:html|:root) (?:> )?)?body(?![\w"-])|(?:html|:root)(?= ))/gi;
  function retargetRoot(rule) {
    if (rule.selectorText) {
      var rootOnly = ROOT_ONLY.test(rule.selectorText);
      rule.selectorText = rootOnly ? CHAPTER_ITSELF : rule.selectorText.replace(ROOT_OR_BODY, CHAPTER_ITSELF);
      var onChapter = /div:where\(:scope\)(?:,|$)/.test(rule.selectorText);
      Array.from(rule.style).forEach(function (name) {
        if (rootOnly && name.indexOf('--') !== 0) {
          rule.style.removeProperty(name);
        } else if (onChapter && /^(?:display|overflow|(?:m(?:in|ax)-)?height|margin|padding)/.test(name)) {
          // An important page size or clipping would beat the reader's own layout of the chapter. Empty for a
          // shorthand written with var(), and setting that would remove it.
          var value = rule.style.getPropertyValue(name);
          if (value) rule.style.setProperty(name, value);
        }
      });
    }
    if (rule.cssRules) Array.from(rule.cssRules).forEach(retargetRoot);
  }

  /*
   * The document has one base, the chapter it opened on, so a chapter added by scrolling would resolve
   * its relative images and links against that chapter's site. They are made absolute against the
   * chapter's own base first, parsed in a template so nothing is fetched before the rewrite. A chapter
   * with no base keeps its values as written.
   */
  function chapterContent(html, baseUrl) {
    var template = document.createElement('template');
    template.innerHTML = html;
    disownMarkers(template.content);
    if (!baseUrl) return template.content;
    template.content.querySelectorAll('[src], [href], [srcset]').forEach(function (node) {
      ['src', 'href'].forEach(function (name) {
        if (node.hasAttribute(name)) node.setAttribute(name, absolute(node.getAttribute(name), baseUrl));
      });
      if (!node.hasAttribute('srcset')) return;
      var srcset = node.getAttribute('srcset').replace(SRCSET_CANDIDATE, function (_, lead, url, tail) {
        return lead + absolute(url, baseUrl) + tail;
      });
      node.setAttribute('srcset', srcset);
    });
    return template.content;
  }

  /*
   * The element in chapter a link fragment names: as written first, then percent-decoded, the order a
   * browser tries and NovelChapterTags mirrors. A malformed escape names nothing decoded.
   */
  function anchorTarget(chapter, fragment) {
    var names = [fragment];
    try {
      names.push(decodeURIComponent(fragment));
    } catch (e) {
      // The name as written is the only one left.
    }
    for (var i = 0; i < names.length; i++) {
      if (!names[i]) continue;
      var name = CSS.escape(names[i]);
      // The same order as the native reader's elementNamed (HtmlAnchors.kt): id, then name, then xml:id.
      var target = chapter.querySelector('[id="' + name + '"]') ||
        chapter.querySelector('[name="' + name + '"]') ||
        chapter.querySelector('[xml\\:id="' + name + '"]');
      if (target) return target;
    }
    return null;
  }

  /*
   * value against baseUrl, or as written when it needs no base or is not a URL either base can read.
   * NovelChapterAddress.absolute is this rule for the native reader and the download, and
   * NovelWebDocumentTest holds the two to the same answers.
   */
  function absolute(value, baseUrl) {
    var trimmed = value.trim();
    if (!trimmed || trimmed.charAt(0) === '#' || HAS_SCHEME.test(trimmed)) return value;
    try {
      return new URL(trimmed, baseUrl).href;
    } catch (e) {
      return value;
    }
  }

  /*
   * The marker between two chapters, in the shape Mihon's TransitionText draws: the finished chapter
   * over the next one, each under its own label and marked when it is on disk, with a warning between
   * them when the numbering skips chapters. Mirrored rather than invented so a seam reads the same in
   * this renderer, the text renderer and the manga reader. What it says comes from the host. With no
   * next chapter it is the end marker, which says so in TransitionText's fallback notice.
   */
  function buildSeam(seam) {
    var el = document.createElement('div');
    el.className = 'rk-seam';
    // The card inside the padding, which paged reading zooms whole to fit a page (fitSeams).
    var card = document.createElement('div');
    el.appendChild(card);
    card.appendChild(seamPart(labels.finished, seam.finished));
    if (!seam.next) {
      var notice = textBlock('rk-seam-notice', labels.noNext);
      notice.insertBefore(icon('rk-icon-info'), notice.firstChild);
      card.appendChild(notice);
      return el;
    }
    if (seam.missing) {
      var warning = textBlock('rk-seam-warning', seam.missing);
      warning.insertBefore(icon('rk-icon-warning'), warning.firstChild);
      card.appendChild(warning);
    }
    card.appendChild(seamPart(labels.next, seam.next));
    return el;
  }

  function seamPart(label, chapter) {
    var part = document.createElement('div');
    part.className = 'rk-seam-part';
    part.appendChild(textBlock('rk-seam-label', label));
    var name = textBlock('rk-seam-title', chapter.title);
    if (chapter.downloaded) {
      var mark = icon('rk-icon-downloaded');
      mark.setAttribute('role', 'img');
      mark.setAttribute('aria-label', labels.downloaded);
      name.insertBefore(mark, name.firstChild);
    }
    part.appendChild(name);
    return part;
  }

  function textBlock(className, text) {
    var el = document.createElement('div');
    el.className = className;
    el.textContent = text;
    return el;
  }

  function icon(className) {
    var el = document.createElement('span');
    el.className = 'rk-icon ' + className;
    return el;
  }

  /* A chapter landing above the reader, and anything its pictures or scripts add later, is taken back
     by the place-holding, at scroll offset zero as anywhere else. */
  function insertChapter(id, html, baseUrl, atStart, seam) {
    var container = document.getElementById('rk-chapters');
    if (!container || chapterById(id)) {
      return;
    }
    var chapter = buildChapter(id, html, baseUrl);
    chapterBases[String(id)] = baseUrl || null;
    // Between the two chapters either way: below the arriving one on a prepend, above it on an append.
    var marker = seam ? buildSeam(seam) : null;
    if (atStart) {
      if (marker) container.insertBefore(marker, container.firstChild);
      container.insertBefore(chapter, container.firstChild);
    } else {
      if (marker) container.appendChild(marker);
      container.appendChild(chapter);
    }
    // Only on the site the document was loaded under: in a merged series a neighbour can come from another
    // source, whose scripts would otherwise run with this one's cookies and storage.
    if (sameSiteAsDocument(baseUrl)) runScripts(chapter);
    window.rkReader.refresh();
    // Room below a line that landed short, measured now the chapter is in.
    if (!atStart) topLine.reland();
  }

  /*
   * A chapter's own scripts, which a parsed-in chapter never runs. The chapter the page opened on ran
   * its scripts as the document loaded, so a chapter arriving while scrolling gets the same: fresh
   * script elements, in order, each one with a source loaded before the next runs, as the parser does.
   * A created script is otherwise async, so an inline one ran ahead of the library it needs. The
   * pipeline strips scripts unless "Run scripts a chapter embeds" is on.
   */
  function sameSiteAsDocument(baseUrl) {
    if (!baseUrl) return false;
    try {
      return new URL(baseUrl).origin === new URL(document.baseURI).origin;
    } catch (e) {
      return false;
    }
  }

  function runScripts(root) {
    var pending = Array.prototype.slice.call(root.querySelectorAll('script'));
    (function next() {
      var old = pending.shift();
      if (!old) return;
      // The chapter can be evicted while a script ahead of this one loads.
      if (!old.isConnected) {
        next();
        return;
      }
      var fresh = document.createElement('script');
      for (var i = 0; i < old.attributes.length; i++) {
        fresh.setAttribute(old.attributes[i].name, old.attributes[i].value);
      }
      fresh.text = old.text;
      if (loadsFromSource(old)) {
        fresh.addEventListener('load', next);
        fresh.addEventListener('error', next);
        old.parentNode.replaceChild(fresh, old);
        return;
      }
      writingInPlace(fresh, function () { old.parentNode.replaceChild(fresh, old); });
      next();
    })();
  }

  // The HTML standard's JavaScript MIME types, the only classic scripts a browser fetches.
  var JAVASCRIPT_TYPE =
    /^(?:(?:application|text)\/(?:x-)?(?:ecma|java)script|text\/(?:javascript1\.[0-5]|jscript|livescript))$/i;

  /*
   * Whether the browser fetches this script, and so reports a load or an error to wait on. A type it
   * never runs fires neither, and waiting on one stopped every script after it. The type is resolved
   * as the standard does: an empty one is JavaScript, and with none, the language attribute names it.
   */
  function loadsFromSource(script) {
    if (!script.hasAttribute('src')) return false;
    var type = script.getAttribute('type');
    var language = script.getAttribute('language');
    if (type === '' || (type === null && !language)) {
      type = 'text/javascript';
    } else {
      type = type === null ? 'text/' + language : type.trim();
    }
    // nomodule stops a classic script only; a module ignores it.
    if (type.toLowerCase() === 'module') return true;
    return JAVASCRIPT_TYPE.test(type) && !script.hasAttribute('nomodule');
  }

  /*
   * document.write from a script the parser is not running opens a new document, which wiped the
   * reader. While an inserted chapter's inline script runs, what it writes lands where the script
   * sits, as it would have at parse time. One with a source cannot write at all once parsing is over.
   */
  function writingInPlace(script, run) {
    document.write = document.writeln = function () {
      script.insertAdjacentHTML('beforebegin', Array.prototype.join.call(arguments, ''));
    };
    try {
      run();
    } finally {
      delete document.write;
      delete document.writeln;
    }
  }

  // endregion

  window.addEventListener('scroll', onScroll, { passive: true });
  if ('onscrollend' in window) {
    // Every frame of a glide or an auto-scroll is an instant scroll that ends in its own scrollend, so
    // those are skipped while one runs. The last scroll's scrollend arrives the frame after it stops,
    // which settles the position once.
    window.addEventListener('scrollend', function () {
      if (!glide.running() && !autoScroll.running()) persist();
    }, { passive: true });
  } else {
    var settleTimer = null;
    window.addEventListener('scroll', function () {
      clearTimeout(settleTimer);
      settleTimer = setTimeout(function () { persist(); }, 250);
    }, { passive: true });
  }

  // An image that lands without changing the layout escapes the resize observer, and it is what
  // releases a chapter reportFits or reportEnds is holding. A broken one releases it the same way.
  // Measured again in the frame rather than read from the boundaries: a frame runs before the resize
  // observer, so a tall picture below the reader still measured short, and its chapter's end was said.
  ['load', 'error'].forEach(function (type) {
    document.addEventListener(type, function (e) {
      if (e.target.tagName !== 'IMG') return;
      imageSettled = true;
      onScroll();
    }, true);
  });

  // The nodes the reader marked itself, which disownMarkers leaves: a picture can load or fail in the
  // opening chapter before start disowns that chapter's own markup.
  var readerMarked = new WeakSet();

  // Drops the loading box reader.css draws in a picture's place. A failed one gets its failure box instead.
  document.addEventListener('load', function (e) {
    if (e.target.tagName !== 'IMG') return;
    e.target.classList.add('rk-loaded');
    readerMarked.add(e.target);
  }, true);

  /*
   * A Retry's picture carries a mark on the app's own address for it (NovelWebImages.isRetry), so the app
   * fetches it afresh rather than serving the bytes that just failed from its cache. A site's address is left.
   */
  var IMAGE_ROUTE = __IMAGE_ROUTE__;
  var RETRY_PARAM = __RETRY_PARAM__;
  var retries = 0;
  function retried(url) {
    return url.indexOf(IMAGE_ROUTE) === 0 ? url + '&' + RETRY_PARAM + '=' + (++retries) : url;
  }
  function markRetry(img) {
    var src = img.getAttribute('src');
    if (src) img.setAttribute('src', retried(src));
    var srcset = img.getAttribute('srcset');
    if (srcset) {
      img.setAttribute('srcset', srcset.replace(SRCSET_CANDIDATE, function (_, lead, url, tail) {
        return lead + retried(url) + tail;
      }));
    }
  }

  /*
   * A chapter picture that fails is shown as the manga reader shows a failed page: a box saying so, with
   * Retry when its address can be asked again, which an inline one cannot. The text renderer draws the
   * same (NovelImageGetter). The box is a failure, so a tap on it is not the reader's (installGestures).
   * The picture stays in the chapter, hidden, since a link may name it and its attributes are the chapter's.
   */
  document.addEventListener('error', function (e) {
    var img = e.target;
    if (img.tagName !== 'IMG' || !img.closest(CHAPTER_SELECTOR)) return;
    var box = document.createElement('div');
    box.className = 'rk-failure rk-image-failure';
    readerMarked.add(box);
    box.appendChild(textBlock('rk-failure-heading', labels.imageError));
    if (/^(https?:)?\/\//i.test(img.getAttribute('src') || '')) {
      var button = document.createElement('button');
      button.className = 'rk-failure-retry';
      button.textContent = labels.retry;
      button.addEventListener('click', function (click) {
        if (!click.isTrusted) return;
        var fresh = img.cloneNode(false);
        markRetry(fresh);
        // Inside a picture the browser asks for a source's candidate over the img's own.
        if (img.parentNode.tagName === 'PICTURE') img.parentNode.querySelectorAll('source').forEach(markRetry);
        fresh.style.display = '';
        box.parentNode.removeChild(box);
        img.parentNode.replaceChild(fresh, img);
      });
      box.appendChild(button);
    }
    img.style.display = 'none';
    img.parentNode.insertBefore(box, img);
  }, true);

  installGestures();
  syncBionic();

  /* What needs the chapter parsed, which this script, running in the head, is ahead of. */
  function start() {
    // The opening chapter came in with the page, past chapterContent.
    document.querySelectorAll('#rk-chapters > ' + CHAPTER_SELECTOR).forEach(function (chapter) {
      disownMarkers(chapter);
      ownStyles(chapter);
    });
    if (PAGED) document.documentElement.classList.add('rk-paged');
    if (SPREAD) document.documentElement.classList.add('rk-spread');
    if (typeof ResizeObserver === 'function') {
      new ResizeObserver(function () {
        lastResizeAt = Date.now();
        rebuildBoundaries();
      }).observe(document.body);
    }
    new MutationObserver(function () {
      readAloud.invalidate();
      topLine.invalidate();
    })
      .observe(document.getElementById('rk-chapters'), { childList: true, subtree: true, characterData: true });
    if (settings.bionic) {
      document.querySelectorAll(CHAPTER_SELECTOR).forEach(applyBionic);
    }
    requestAnimationFrame(function () {
      whenViewportHasHeight(landAndReportReady);
    });
  }

  /*
   * A WebView can start the page before it has been laid out, and a seek against no height scrolls by
   * the whole chapter, which the height arriving then clamps to its end. Ready waits too, since every
   * report and queued seek after it measures against the viewport.
   */
  function whenViewportHasHeight(run) {
    if (viewportHeight() > 0) {
      run();
      return;
    }
    window.addEventListener('resize', function onResize() {
      if (viewportHeight() <= 0) return;
      window.removeEventListener('resize', onResize);
      run();
    });
  }

  function landAndReportReady() {
    rebuildBoundaries();
    // Where the chapter was left. Applied here rather than by the host, because a scroll issued
    // against a document that has not laid out yet lands at zero and looks like a lost position.
    var initial = __INITIAL_FRACTION__;
    // The line the reader had at the top, which a rebuilt page lands on in place of the fraction.
    var initialLine = __INITIAL_LINE__;
    // A line needs no pictures: place holds it as they land above it. Only a fraction waits for them.
    if (initialLine >= 0 && boundaries.length > 0 && !readerMoved && topLine.seek(boundaries[0].el, initialLine)) {
      reportReady();
      return;
    }
    if (initial > 0 && boundaries.length > 0 && !readerMoved) {
      // The saved fraction is of the chapter's height with its images in it, and reader.css gives
      // every image `height: auto`, so before they land the chapter measures short by the whole
      // image block and the seek drops the reader past unread text. Anchoring then holds them
      // there and the next report saves that place over the one they left. The host veils the page and
      // holds its touches until ready (ResumeVeil.kt), so ready must follow the seek, never precede it.
      seekWaiting = true;
      whenImagesLanded(boundaries[0].el, function () {
        if (!seekWaiting) return;
        seekWaiting = false;
        rebuildBoundaries();
        var opening = boundaries[0];
        window.rkReader.seekWithin(opening.id, initial);
        if (!imagesLanded(opening.el)) {
          provisional = { id: opening.id, el: opening.el, progress: initial };
        }
        reportReady();
      });
      return;
    }
    reportReady();
  }

  /*
   * The reader moved the page themselves, which ends the opening seek: made later, it would take them
   * back from what they scrolled to, and the host hears nothing of their reading before ready. Only what
   * they ask for counts; auto-scroll, a read-aloud follow and a host seek move the page on their behalf.
   */
  function onReaderMove() {
    provisional = null;
    readerMoved = true;
    topLine.forget();
    if (!seekWaiting) return;
    seekWaiting = false;
    reportReady();
  }

  /* The host drops everything the page says before this, so it is the last thing a start does. */
  function reportReady() {
    bridge().onReady(DOCUMENT_TOKEN);
    ready = true;
    reportFits();
    reportEnds();
    // A page that never scrolls again would otherwise never say where it is.
    onScroll();
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', start);
  } else {
    start();
  }
})();
