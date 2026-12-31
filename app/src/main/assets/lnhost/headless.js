// LN plugin host runtime (headless).
//
// Runs inside a QuickJS engine (com.dokar.quickjs) with NO WebView and NO Activity, so novel
// sources work off-thread (background updates / downloads). Provides the `require()` shim lnreader
// plugins expect (see refs/lnreader-main/src/plugins/pluginManager.ts) and bridges fetch / storage /
// log to Kotlin through host functions bound by LnPluginHost.kt:
//   __lnLog(level, message)            -- sync, the plugin's console; the host keeps only the level
//   __lnRuntimeLog(level, message)     -- sync, this file's own messages (runtime only, see below)
//   __lnGetStorage(key)                -- sync, returns string|null (runtime only, see below)
//   __lnSetStorage(key, val)           -- sync, val null deletes (runtime only, see below)
//   __lnDelay(ms, id)                  -- async, resolves after ms; the setTimeout shim's clock
//   __lnFetch(url, optsJson)           -- async, returns a JSON FetchResponse string
//   __lnFetchViaWebview(url, optsJson) -- async, returns LNReader's {ok, url, html, title} as JSON;
//                                         Kotlin refuses an address off the plugin's own site
//
// Plugin source is downloaded by Kotlin (LnPluginLoader) and passed into __lnLoadPlugin. All HTTP
// routes through Kotlin OkHttp (so the CloudflareInterceptor / Flaresolverr keep applying); native
// fetch is deliberately never exposed to plugins.
//
// One engine holds one plugin. Kotlin binds the storage functions to that engine's plugin id when it
// creates the engine, so nothing here, and nothing a plugin passes, can name another plugin's storage.

(function () {
  "use strict";

  // Plugins reach storage through @libs/storage's envelope, not the raw key-value functions.
  var hostGetStorage = globalThis.__lnGetStorage;
  var hostSetStorage = globalThis.__lnSetStorage;
  delete globalThis.__lnGetStorage;
  delete globalThis.__lnSetStorage;
  // The host trusts this one to name nothing a plugin call read, which it cannot of the plugin's console.
  var runtimeLog = globalThis.__lnRuntimeLog;
  delete globalThis.__lnRuntimeLog;

  // QuickJS has no browser globals; plugins (and the vendor bundles) expect a handful. window and self are
  // seeded by the host before the vendors load, since a UMD bundle looks for them as it loads.

  if (typeof globalThis.console === "undefined") {
    var mkLog = function (level) {
      return function () {
        __lnLog(level, Array.prototype.map.call(arguments, String).join(" "));
      };
    };
    globalThis.console = {
      log: mkLog("info"),
      info: mkLog("info"),
      warn: mkLog("warn"),
      error: mkLog("error"),
      debug: mkLog("debug"),
    };
  }

  function log(level, message) {
    try {
      runtimeLog(level, String(message));
    } catch (_) {
      /* ignore */
    }
  }

  if (typeof globalThis.URLSearchParams === "undefined") {
    // QuickJS has no URLSearchParams; the WebView host used the browser's native one. Plugins
    // construct it from a record (`new URLSearchParams({novelId: id})`) or pairs, not just a
    // string, so a string-only shim silently drops every param (novelbin's chapter URL 400s,
    // search 404s). Mirror the WHATWG init types and the method surface plugins use.
    // A browser percent-decodes to bytes and reads them as UTF-8 with U+FFFD for bad input, leaving a
    // stray `%` as it is; decodeURIComponent throws on both (`?q=100%`, GBK bytes such as `%B0%A1`).
    var decodeQueryPart = function (s) {
      s = s.replace(/\+/g, " ");
      try {
        return decodeURIComponent(s);
      } catch (_) {
        return s.replace(/(?:%[0-9a-fA-F]{2})+/g, function (run) {
          var bytes = new Uint8Array(run.length / 3);
          for (var b = 0; b < bytes.length; b++)
            bytes[b] = parseInt(run.substr(b * 3 + 1, 2), 16);
          return new TextDecoder().decode(bytes);
        });
      }
    };
    var USP = function (init) {
      this._p = [];
      if (typeof init === "string") {
        var self = this;
        init
          .replace(/^\?/, "")
          .split("&")
          .forEach(function (kv) {
            if (!kv) return;
            var i = kv.indexOf("=");
            var k = i < 0 ? kv : kv.slice(0, i);
            var v = i < 0 ? "" : kv.slice(i + 1);
            self._p.push([decodeQueryPart(k), decodeQueryPart(v)]);
          });
      } else if (Array.isArray(init)) {
        for (var j = 0; j < init.length; j++)
          this._p.push([String(init[j][0]), String(init[j][1])]);
      } else if (init && typeof init === "object") {
        for (var key in init) {
          if (Object.prototype.hasOwnProperty.call(init, key))
            this._p.push([key, String(init[key])]);
        }
      }
    };
    USP.prototype.append = function (k, v) {
      this._p.push([String(k), String(v)]);
    };
    USP.prototype.set = function (k, v) {
      k = String(k);
      v = String(v);
      var found = false;
      var out = [];
      for (var i = 0; i < this._p.length; i++) {
        if (this._p[i][0] === k) {
          if (!found) {
            out.push([k, v]);
            found = true;
          }
        } else out.push(this._p[i]);
      }
      if (!found) out.push([k, v]);
      this._p = out;
    };
    USP.prototype["delete"] = function (k) {
      k = String(k);
      this._p = this._p.filter(function (e) {
        return e[0] !== k;
      });
    };
    USP.prototype.get = function (k) {
      k = String(k);
      for (var i = 0; i < this._p.length; i++)
        if (this._p[i][0] === k) return this._p[i][1];
      return null;
    };
    USP.prototype.getAll = function (k) {
      k = String(k);
      return this._p
        .filter(function (e) {
          return e[0] === k;
        })
        .map(function (e) {
          return e[1];
        });
    };
    USP.prototype.has = function (k) {
      k = String(k);
      return this._p.some(function (e) {
        return e[0] === k;
      });
    };
    USP.prototype.forEach = function (fn, thisArg) {
      this._p.forEach(function (e) {
        fn.call(thisArg, e[1], e[0], this);
      }, this);
    };
    USP.prototype.keys = function () {
      return this._p.map(function (e) {
        return e[0];
      });
    };
    USP.prototype.values = function () {
      return this._p.map(function (e) {
        return e[1];
      });
    };
    USP.prototype.entries = function () {
      return this._p.slice();
    };
    USP.prototype[Symbol.iterator] = function () {
      return this._p.slice()[Symbol.iterator]();
    };
    USP.prototype.toString = function () {
      return this._p
        .map(function (e) {
          return encodeURIComponent(e[0]) + "=" + encodeURIComponent(e[1]);
        })
        .join("&");
    };
    globalThis.URLSearchParams = USP;
  }

  if (typeof globalThis.URL === "undefined") {
    // Minimal WHATWG URL. lnreader's RN runtime ships react-native-url-polyfill; QuickJS has
    // nothing, and the ReadNovelFull/Madara families do `new URL(href, site)` to resolve relative
    // links (crash: "URL is not defined"). Covers the read surface plugins use plus base
    // resolution. Not spec-complete: no IDNA, userinfo, or port normalization.
    var URLP = function (url, base) {
      var resolved = URLP._resolve(
        String(url),
        base != null ? String(base) : null,
      );
      var m = /^([^:/?#]+):\/\/([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/.exec(
        resolved,
      );
      if (!m) throw new TypeError("Invalid URL: " + url);
      this.protocol = m[1].toLowerCase() + ":";
      var hostport = m[2];
      var colon = hostport.lastIndexOf(":");
      this.hostname = colon < 0 ? hostport : hostport.slice(0, colon);
      this.port = colon < 0 ? "" : hostport.slice(colon + 1);
      this.host = hostport;
      this.origin = this.protocol + "//" + this.host;
      this.pathname = m[3] || "/";
      this.search = m[4] || "";
      this.hash = m[5] || "";
      this.searchParams = new URLSearchParams(this.search);
    };
    URLP.prototype.toString = function () {
      var s = this.searchParams.toString();
      return (
        this.protocol +
        "//" +
        this.host +
        this.pathname +
        (s ? "?" + s : "") +
        this.hash
      );
    };
    Object.defineProperty(URLP.prototype, "href", {
      get: function () {
        return this.toString();
      },
      enumerable: true,
    });
    // RFC 3986 reference resolution: absolute as-is, else resolve against base.
    URLP._resolve = function (url, base) {
      if (/^[a-z][a-z0-9+.-]*:\/\//i.test(url)) return url;
      if (!base) throw new TypeError("Invalid base URL for: " + url);
      var b =
        /^([a-z][a-z0-9+.-]*):\/\/([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/i.exec(
          base,
        );
      if (!b) throw new TypeError("Invalid base URL: " + base);
      var scheme = b[1],
        authority = b[2],
        basePath = b[3] || "/";
      if (url.indexOf("//") === 0) return scheme + ":" + url;
      if (url.charAt(0) === "/") return scheme + "://" + authority + url;
      if (url.charAt(0) === "?")
        return scheme + "://" + authority + basePath + url;
      if (url.charAt(0) === "#")
        return scheme + "://" + authority + basePath + (b[4] || "") + url;
      var dir = basePath.slice(0, basePath.lastIndexOf("/") + 1);
      var out = [];
      (dir + url).split("/").forEach(function (seg) {
        if (seg === ".") return;
        if (seg === "..") {
          if (out.length > 1) out.pop();
          return;
        }
        out.push(seg);
      });
      return scheme + "://" + authority + out.join("/");
    };
    globalThis.URL = URLP;
  }

  if (typeof globalThis.FormData === "undefined") {
    var FD = function () {
      this._p = [];
    };
    FD.prototype.append = function (k, v) {
      this._p.push([String(k), typeof v === "string" ? v : String(v)]);
    };
    FD.prototype.entries = function () {
      return this._p.slice();
    };
    globalThis.FormData = FD;
  }

  // UTF-8 only, with the browser's (WHATWG Encoding) handling of bad input: a malformed sequence
  // decodes to U+FFFD and a lone surrogate encodes to U+FFFD, rather than throwing, since every
  // Response.text() decodes through here. `fatal: true` throws a TypeError, as a browser does.
  if (typeof globalThis.TextEncoder === "undefined") {
    var TE = function () {};
    TE.prototype.encoding = "utf-8";
    TE.prototype.encode = function (input) {
      var s = input === undefined ? "" : String(input);
      var out = [];
      for (var i = 0; i < s.length; i++) {
        var c = s.charCodeAt(i);
        if (c >= 0xd800 && c <= 0xdbff && i + 1 < s.length) {
          var next = s.charCodeAt(i + 1);
          if (next >= 0xdc00 && next <= 0xdfff) {
            c = 0x10000 + ((c - 0xd800) << 10) + (next - 0xdc00);
            i++;
          } else {
            c = 0xfffd;
          }
        } else if (c >= 0xd800 && c <= 0xdfff) {
          c = 0xfffd;
        }
        if (c < 0x80) out.push(c);
        else if (c < 0x800) out.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f));
        else if (c < 0x10000) out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f));
        else out.push(0xf0 | (c >> 18), 0x80 | ((c >> 12) & 0x3f), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f));
      }
      return new Uint8Array(out);
    };
    globalThis.TextEncoder = TE;
    var TD = function (label, options) {
      this.fatal = !!(options && options.fatal);
      this.ignoreBOM = !!(options && options.ignoreBOM);
    };
    TD.prototype.encoding = "utf-8";
    TD.prototype.decode = function (input) {
      if (input === undefined) return "";
      var a = ArrayBuffer.isView(input)
        ? new Uint8Array(input.buffer, input.byteOffset, input.byteLength)
        : new Uint8Array(input);
      var fatal = this.fatal;
      var units = [];
      var s = "";
      function emit(cp) {
        if (cp > 0xffff) {
          cp -= 0x10000;
          units.push(0xd800 + (cp >> 10), 0xdc00 + (cp & 0x3ff));
        } else {
          units.push(cp);
        }
        if (units.length >= 8192) {
          s += String.fromCharCode.apply(null, units);
          units = [];
        }
      }
      function bad() {
        if (fatal) throw new TypeError("The encoded data was not valid utf-8");
        emit(0xfffd);
      }
      var i = 0;
      if (!this.ignoreBOM && a.length >= 3 && a[0] === 0xef && a[1] === 0xbb && a[2] === 0xbf) i = 3;
      var needed = 0, seen = 0, cp = 0, lower = 0x80, upper = 0xbf;
      while (i < a.length) {
        var b = a[i];
        if (needed === 0) {
          if (b <= 0x7f) emit(b);
          else if (b >= 0xc2 && b <= 0xdf) { needed = 1; cp = b & 0x1f; }
          else if (b >= 0xe0 && b <= 0xef) {
            if (b === 0xe0) lower = 0xa0;
            if (b === 0xed) upper = 0x9f;
            needed = 2;
            cp = b & 0x0f;
          } else if (b >= 0xf0 && b <= 0xf4) {
            if (b === 0xf0) lower = 0x90;
            if (b === 0xf4) upper = 0x8f;
            needed = 3;
            cp = b & 0x07;
          } else bad();
          i++;
          continue;
        }
        if (b < lower || b > upper) {
          // The broken sequence becomes one U+FFFD and this byte is read again as a new start.
          needed = seen = cp = 0;
          lower = 0x80;
          upper = 0xbf;
          bad();
          continue;
        }
        lower = 0x80;
        upper = 0xbf;
        cp = (cp << 6) | (b & 0x3f);
        seen++;
        i++;
        if (seen === needed) {
          emit(cp);
          needed = seen = cp = 0;
        }
      }
      if (needed !== 0) bad();
      return s + String.fromCharCode.apply(null, units);
    };
    globalThis.TextDecoder = TD;
  }

  // QuickJS has no btoa/atob (the WebView host inherited them from the browser). A few plugins
  // (wtrlab, komga, fictioneer custom transforms) base64 binary strings directly. Latin1 in/out,
  // matching the browser contract.
  if (typeof globalThis.btoa === "undefined") {
    var B64_CHARS =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    globalThis.btoa = function (input) {
      var str = String(input);
      var output = "";
      for (var i = 0; i < str.length; i += 3) {
        var hasB1 = i + 1 < str.length;
        var hasB2 = i + 2 < str.length;
        var b0 = str.charCodeAt(i) & 0xff;
        var b1 = hasB1 ? str.charCodeAt(i + 1) & 0xff : 0;
        var b2 = hasB2 ? str.charCodeAt(i + 2) & 0xff : 0;
        output += B64_CHARS.charAt(b0 >> 2);
        output += B64_CHARS.charAt(((b0 & 0x03) << 4) | (b1 >> 4));
        output += hasB1
          ? B64_CHARS.charAt(((b1 & 0x0f) << 2) | (b2 >> 6))
          : "=";
        output += hasB2 ? B64_CHARS.charAt(b2 & 0x3f) : "=";
      }
      return output;
    };
    globalThis.atob = function (input) {
      var str = String(input).replace(/[^A-Za-z0-9+/]/g, "");
      var output = "";
      for (var i = 0; i < str.length; i += 4) {
        var e0 = B64_CHARS.indexOf(str.charAt(i));
        var e1 = B64_CHARS.indexOf(str.charAt(i + 1));
        output += String.fromCharCode((e0 << 2) | (e1 >> 4));
        if (i + 2 < str.length) {
          var e2 = B64_CHARS.indexOf(str.charAt(i + 2));
          output += String.fromCharCode(((e1 & 0x0f) << 4) | (e2 >> 2));
          if (i + 3 < str.length) {
            var e3 = B64_CHARS.indexOf(str.charAt(i + 3));
            output += String.fromCharCode(((e2 & 0x03) << 6) | e3);
          }
        }
      }
      return output;
    };
  }

  // Node's Buffer, enough for the base64 / hex / utf8 conversions LN plugins use (decoding an obfuscated
  // chapter body, hashing, etc.). Backed by a Uint8Array with an encoding-aware toString.
  if (typeof globalThis.Buffer === "undefined") {
    var hexToBytes = function (hex) {
      var clean = String(hex).replace(/[^0-9a-fA-F]/g, "");
      var bytes = new Uint8Array(clean.length >> 1);
      for (var i = 0; i < bytes.length; i++) {
        bytes[i] = parseInt(clean.substr(i * 2, 2), 16);
      }
      return bytes;
    };
    var bytesToHex = function (bytes) {
      var out = "";
      for (var i = 0; i < bytes.length; i++) {
        out += ("0" + bytes[i].toString(16)).slice(-2);
      }
      return out;
    };
    var Buf = function () {};
    Buf.from = function (data, enc) {
      var bytes;
      if (data instanceof Uint8Array) bytes = new Uint8Array(data);
      else if (Array.isArray(data)) bytes = Uint8Array.from(data);
      else if (data instanceof ArrayBuffer) bytes = new Uint8Array(data);
      else if (enc === "base64") bytes = base64ToBytes(String(data));
      else if (enc === "hex") bytes = hexToBytes(String(data));
      else bytes = new TextEncoder().encode(String(data));
      bytes.toString = function (e) {
        if (e === "base64") return bytesToBase64(this);
        if (e === "hex") return bytesToHex(this);
        return new TextDecoder().decode(this);
      };
      return bytes;
    };
    Buf.isBuffer = function (o) {
      return o instanceof Uint8Array;
    };
    Buf.concat = function (list) {
      var total = (list || []).reduce(function (n, b) {
        return n + b.length;
      }, 0);
      var out = new Uint8Array(total);
      var off = 0;
      (list || []).forEach(function (b) {
        out.set(b, off);
        off += b.length;
      });
      return Buf.from(out);
    };
    globalThis.Buffer = Buf;
  }

  // Minimal Blob for plugins that wrap bytes/text (QuickJS ships none). Enough for text() /
  // arrayBuffer() / size / type; no streaming.
  if (typeof globalThis.Blob === "undefined") {
    var Bl = function (parts, opts) {
      var chunks = [];
      (parts || []).forEach(function (p) {
        if (typeof p === "string") chunks.push(new TextEncoder().encode(p));
        else if (p instanceof ArrayBuffer) chunks.push(new Uint8Array(p));
        else if (p instanceof Uint8Array) chunks.push(p);
      });
      var total = chunks.reduce(function (n, c) {
        return n + c.length;
      }, 0);
      var bytes = new Uint8Array(total);
      var off = 0;
      chunks.forEach(function (c) {
        bytes.set(c, off);
        off += c.length;
      });
      this._bytes = bytes;
      this.size = total;
      this.type = (opts && opts.type) || "";
    };
    Bl.prototype.text = function () {
      return Promise.resolve(new TextDecoder().decode(this._bytes));
    };
    Bl.prototype.arrayBuffer = function () {
      return Promise.resolve(this._bytes.buffer);
    };
    globalThis.Blob = Bl;
  }

  // QuickJS has no Headers. Plugins (mtlnovel family, readfrom, novelyra) build request headers with
  // `new Headers({...})` and pass it as init.headers; without this they crash "'Headers' is not
  // defined". WHATWG-ish: case-insensitive names, append concatenates, the method surface plugins use.
  if (typeof globalThis.Headers === "undefined") {
    var H = function (init) {
      this._h = {};
      if (init) {
        var self = this;
        if (init instanceof H) {
          init.forEach(function (v, k) {
            self.append(k, v);
          });
        } else if (Array.isArray(init)) {
          for (var i = 0; i < init.length; i++)
            this.append(init[i][0], init[i][1]);
        } else if (typeof init === "object") {
          for (var k in init) {
            if (Object.prototype.hasOwnProperty.call(init, k))
              this.append(k, init[k]);
          }
        }
      }
    };
    H.prototype.append = function (k, v) {
      k = String(k).toLowerCase();
      this._h[k] =
        this._h[k] != null ? this._h[k] + ", " + String(v) : String(v);
    };
    H.prototype.set = function (k, v) {
      this._h[String(k).toLowerCase()] = String(v);
    };
    H.prototype.get = function (k) {
      k = String(k).toLowerCase();
      return this._h[k] != null ? this._h[k] : null;
    };
    H.prototype.has = function (k) {
      return Object.prototype.hasOwnProperty.call(
        this._h,
        String(k).toLowerCase(),
      );
    };
    H.prototype["delete"] = function (k) {
      delete this._h[String(k).toLowerCase()];
    };
    H.prototype.forEach = function (fn, thisArg) {
      var self = this;
      Object.keys(this._h).forEach(function (k) {
        fn.call(thisArg, self._h[k], k, self);
      });
    };
    H.prototype.keys = function () {
      return Object.keys(this._h);
    };
    H.prototype.values = function () {
      var self = this;
      return Object.keys(this._h).map(function (k) {
        return self._h[k];
      });
    };
    H.prototype.entries = function () {
      var self = this;
      return Object.keys(this._h).map(function (k) {
        return [k, self._h[k]];
      });
    };
    globalThis.Headers = H;
  }

  // QuickJS has no timers. Plugins (inoveltranslation, novelfire, the readnovelfull family) use
  // setTimeout for rate-limit politeness sleeps and retry backoffs, so the delay must be honored or
  // the source gets hammered and blocked. __lnDelay (a Kotlin async binding) suspends the engine job
  // pump for the real (capped) delay; `await new Promise(r => setTimeout(r, n))` then waits n ms.
  if (typeof globalThis.setTimeout === "undefined") {
    var _timers = {};
    var _tid = 1;
    globalThis.setTimeout = function (fn, ms) {
      var id = _tid++;
      _timers[id] = true;
      var delayMs = typeof ms === "number" && ms > 0 ? ms : 0;
      globalThis.__lnDelay(delayMs, id).then(function () {
        if (_timers[id]) {
          delete _timers[id];
          try {
            fn();
          } catch (e) {
            // Runs inside a plugin call, so its message can quote what the call read.
            log("error", "setTimeout callback failed: " + (e instanceof Error && /^\w{1,40}$/.test(e.name) ? e.name : typeof e));
          }
        }
      });
      return id;
    };
    globalThis.clearTimeout = function (id) {
      if (!_timers[id]) return;
      delete _timers[id];
      // Ends the native wait too, or the cleared timer holds the call open for its whole delay.
      globalThis.__lnClearDelay(id);
    };
    globalThis.setInterval = function () {
      return 0;
    }; // no repeat loop headlessly
    globalThis.clearInterval = function () {};
  }

  // QuickJS (dokar build) ships no Intl. RLIB references it at load time and crashes "'Intl' is not
  // defined". Minimal stub: enough for plugins that format dates/numbers for display. Not locale-aware
  // (returns the default string form), so verify any plugin that depends on localized output.
  if (typeof globalThis.Intl === "undefined") {
    globalThis.Intl = {
      DateTimeFormat: function (_l, opts) {
        return {
          format: function (d) {
            return new Date(d).toString();
          },
          resolvedOptions: function () {
            return opts || {};
          },
        };
      },
      NumberFormat: function (_l, opts) {
        return {
          format: function (n) {
            return String(n);
          },
          resolvedOptions: function () {
            return opts || {};
          },
        };
      },
      Collator: function () {
        return {
          compare: function (a, b) {
            a = String(a);
            b = String(b);
            return a < b ? -1 : a > b ? 1 : 0;
          },
        };
      },
    };
  }

  // -- @libs/fetch shim -------------------------------------------------------
  // Plugins expect a Response-like object. We synthesize the methods plugins actually use.

  function makeResponse(payload) {
    var headersObj = payload.headers || {};
    // arrayBuffer / blob read the real bytes when Kotlin sent them (a binary request, or a reply that is
    // not a text type), else the UTF-8 bytes of the text body. text() always reads the charset-aware
    // text Kotlin decoded, so a text source is never re-decoded by guessing.
    function bodyBytes() {
      if (payload.bodyBase64 != null) return base64ToBytes(payload.bodyBase64);
      return new TextEncoder().encode(payload.body || "");
    }
    return {
      // Final URL after redirects. The Madara plugin family reads response.url to detect
      // Cloudflare/captcha redirects; without it they crash on undefined.split('/').
      url: payload.url || "",
      status: payload.status,
      statusText: payload.statusText || "",
      ok: payload.status >= 200 && payload.status < 300,
      // The shim's own Headers, so a reply's headers behave as one a plugin builds (an empty value included).
      headers: new globalThis.Headers(headersObj),
      text: function () {
        return Promise.resolve(payload.body);
      },
      json: function () {
        return Promise.resolve(JSON.parse(payload.body));
      },
      arrayBuffer: function () {
        return Promise.resolve(bodyBytes().buffer);
      },
      blob: function () {
        return Promise.resolve(
          new globalThis.Blob([bodyBytes()], {
            type: headersObj["content-type"] || "",
          }),
        );
      },
    };
  }

  // lnreader's makeInit defaults (refs/lnreader-main/src/plugins/helpers/fetch.ts). Sending these
  // browser-like headers is the difference between many servers answering and stonewalling a
  // non-browser request, which is why sources that work in the lnreader app failed here. User-Agent
  // is set by LnHostBridge (the device WebView's, unless the plugin sets one, with the client's
  // UserAgentInterceptor as the fallback); Accept-Encoding is left to OkHttp (transparent gzip).
  var DEFAULT_HEADERS = {
    Accept: "*/*",
    "Accept-Language": "*",
    "Sec-Fetch-Mode": "cors",
    "Cache-Control": "max-age=0",
    Connection: "keep-alive",
  };

  function fetchApi(url, init) {
    return request(url, init, undefined);
  }

  // `encoding` is LNReader's fetchText override of the response charset (a GBK site labelled gb2312);
  // Kotlin decodes the body with it.
  async function request(url, init, encoding) {
    var normalized = init ? Object.assign({}, init) : {};
    if (encoding) normalized.encoding = String(encoding);
    // Merge the defaults under the plugin's headers (plugin wins, case-insensitively).
    var merged = Object.assign({}, DEFAULT_HEADERS);
    var provided = normalized.headers || {};
    // A plugin may pass a Headers instance; flatten it to a plain object (its data lives in _h).
    if (provided instanceof globalThis.Headers) {
      var po = {};
      provided.forEach(function (v, k) {
        po[k] = v;
      });
      provided = po;
    }
    Object.keys(provided).forEach(function (k) {
      Object.keys(merged).forEach(function (d) {
        if (d.toLowerCase() === k.toLowerCase()) delete merged[d];
      });
      merged[k] = provided[k];
    });
    normalized.headers = merged;
    // FormData posts go out as real multipart/form-data (what browsers and lnreader's RN fetch send),
    // not urlencoded: some WordPress admin-ajax endpoints (e.g. Novel Updates' nd_getchapters) only
    // answer multipart and reply "0" otherwise. The Kotlin bridge builds the multipart body from the
    // field pairs. URLSearchParams stays urlencoded (that's its own content type).
    if (normalized.body instanceof FormData) {
      normalized.multipart = Array.from(normalized.body.entries()).map(
        function (e) {
          return [e[0], typeof e[1] === "string" ? e[1] : String(e[1])];
        },
      );
      delete normalized.body;
    } else if (normalized.body instanceof URLSearchParams) {
      normalized.body = normalized.body.toString();
      normalized.headers = Object.assign({}, normalized.headers || {});
      var hasCT = Object.keys(normalized.headers).some(function (h) {
        return h.toLowerCase() === "content-type";
      });
      if (!hasCT)
        normalized.headers["Content-Type"] =
          "application/x-www-form-urlencoded";
    } else if (
      normalized.body instanceof ArrayBuffer ||
      ArrayBuffer.isView(normalized.body)
    ) {
      // A binary body (WuxiaWorld's gRPC-web frame) crosses the string bridge as base64, and asks for
      // the reply as bytes too; JSON.stringify would have sent a typed array as {"0":0,...}.
      var view = normalized.body;
      normalized.bodyBase64 = bytesToBase64(
        view instanceof ArrayBuffer
          ? new Uint8Array(view)
          : new Uint8Array(view.buffer, view.byteOffset, view.byteLength),
      );
      normalized.binary = true;
      delete normalized.body;
    }
    var raw = JSON.parse(await __lnFetch(url, JSON.stringify(normalized)));
    if (raw && raw.error) throw new Error(raw.error);
    return makeResponse(raw);
  }

  async function fetchText(url, init, encoding) {
    var res = await request(url, init, encoding);
    if (!res.ok) return "";
    return await res.text();
  }

  // LNReader's fetchViaWebview (lnreader/lnreader PR 2128): the page as a browser shows it once its own
  // script has run, for a site that checks the visitor before its text exists.
  async function fetchViaWebview(url, options) {
    return JSON.parse(await __lnFetchViaWebview(String(url), JSON.stringify(options || {})));
  }

  // Some plugins (ixdzs8, rainofsnow) call the global fetch() directly instead of @libs/fetch. Route
  // it through the same Kotlin OkHttp bridge, NOT native fetch (which would bypass the Cloudflare /
  // Flaresolverr interceptors), matching the "fetch is never exposed natively" rule above.
  globalThis.fetch = fetchApi;

  // gRPC-web client. protobufjs (vendored) parses the plugin's .proto string and encodes/decodes
  // messages; we add the 5-byte gRPC-web frame, which request() carries over the Kotlin bridge as
  // bytes (QuickJS has no FileReader, so we can't use lnreader's transport).
  async function fetchProto(protoInit, url, init) {
    var pb = globalThis.protobuf;
    if (!pb) throw new Error("protobufjs not loaded");
    var root = pb.parse(protoInit.proto).root;
    var ReqT = root.lookupType(protoInit.requestType);
    var verr = ReqT.verify(protoInit.requestData || {});
    if (verr) throw new Error("Invalid Proto: " + verr);
    var msg = ReqT.encode(protoInit.requestData || {}).finish();
    // gRPC-web frame: 1 flag byte (uncompressed) + 4-byte big-endian length, then the message.
    var framed = new Uint8Array(5 + msg.length);
    framed[1] = (msg.length >>> 24) & 0xff;
    framed[2] = (msg.length >>> 16) & 0xff;
    framed[3] = (msg.length >>> 8) & 0xff;
    framed[4] = msg.length & 0xff;
    framed.set(msg, 5);

    // Through request(), as LNReader's fetchProto goes through its fetch: the default headers apply,
    // and the typed-array body carries the frame as bytes both ways.
    var res = await request(
      url,
      Object.assign({}, init || {}, { method: "POST", body: framed }),
      undefined,
    );
    var resp = new Uint8Array(await res.arrayBuffer());
    return decodeGrpcWebBody(root.lookupType(protoInit.responseType), resp);
  }

  // The decoded message itself, as LNReader's fetchProto returns it (refs/lnreader-main
  // src/plugins/helpers/fetch.ts): plugins switch on numeric enums, and toObject turned them into names.
  function decodeGrpcWebBody(RespT, resp) {
    if (resp.length < 5) throw new Error("Empty gRPC-web response");
    var rlen = (resp[1] << 24) | (resp[2] << 16) | (resp[3] << 8) | resp[4];
    return RespT.decode(resp.subarray(5, 5 + rlen));
  }

  // -- @libs/storage shim -----------------------------------------------------
  // `storage` maps to the Kotlin preference store under a key prefix, backed by
  // __lnGetStorage/__lnSetStorage, which Kotlin scopes to this engine's plugin. Values are stored as
  // lnreader's StoredItem envelope ({created, value, expires}, JSON-encoded) so booleans / arrays /
  // objects round-trip with their type (refs/lnreader-main/src/plugins/helpers/storage.ts).

  function makeStorage(kind) {
    var prefix = kind + ":";
    return {
      set: function (key, value, expires) {
        var item = {
          created: new Date(),
          value: value,
          expires: expires instanceof Date ? expires.getTime() : expires,
        };
        hostSetStorage(prefix + key, JSON.stringify(item));
      },
      get: function (key, raw) {
        var stored = hostGetStorage(prefix + key);
        if (stored === null || stored === undefined) return undefined;
        var item;
        try {
          item = JSON.parse(stored);
        } catch (e) {
          return stored;
        } // legacy plain value
        // An envelope is known by either key: JSON drops a value of undefined, which LNReader then
        // returns as undefined (item.value), not as the envelope.
        if (item && typeof item === "object" && ("value" in item || "created" in item)) {
          if (item.expires && Date.now() > item.expires) {
            hostSetStorage(prefix + key, null);
            return undefined;
          }
          return raw ? item : item.value;
        }
        return item;
      },
      delete: function (key) {
        hostSetStorage(prefix + key, null);
      },
    };
  }

  // LNReader's localStorage / sessionStorage are read-only: get() takes no key and returns the site's
  // own storage as it stood when its WebView last closed, an object of item strings, or undefined.
  // Kotlin writes it under this key (LnPluginHost.storeWebStorage, from WEB_STORAGE_KEY_PREFIX in
  // PluginStorageKeys.kt), so the two spellings must agree.
  function makeWebStorage(kind) {
    return {
      get: function () {
        var stored = hostGetStorage("webview:" + kind);
        if (stored === null || stored === undefined) return undefined;
        try {
          return JSON.parse(stored);
        } catch (e) {
          return undefined;
        }
      },
    };
  }

  // -- @libs/* data constants -------------------------------------------------

  var NovelStatus = Object.freeze({
    Unknown: "Unknown",
    Ongoing: "Ongoing",
    Completed: "Completed",
    Licensed: "Licensed",
    PublishingFinished: "Publishing Finished",
    Cancelled: "Cancelled",
    OnHiatus: "On Hiatus",
    // A member missing here reaches a plugin as undefined, dropping the status and any filter option naming it.
    STUB: "STUB",
    Inactive: "Inactive",
  });
  // Member NAMES must mirror LNReader's FilterTypes enum: compiled plugins look a type up by name
  // (`i.FilterTypes.CheckboxGroup`), so a missing/renamed member resolves to undefined and that filter
  // silently never renders. The string VALUES are Reikai's own convention, matched by LnFilterType, so they
  // must stay in sync with it (LnFilterTypeTest pins that), not with upstream's values.
  var FilterTypes = Object.freeze({
    TextInput: "TextInput",
    Picker: "Picker",
    CheckboxGroup: "Checkbox",
    Switch: "Switch",
    XCheckbox: "XCheckbox",
    ExcludableCheckboxGroup: "ExcludableCheckboxGroup",
    MultiText: "MultiText",
  });
  var defaultCover =
    "https://github.com/LNReader/lnreader-sources/blob/main/icons/no-cover.jpg?raw=true";
  // LNReader's own rule, which plugins build URLs by: protocol-relative is absolute, a scheme with no host
  // (data:, localhost:8080) is not. Its last step is the only one that can say absolute.
  function isUrlAbsolute(url) {
    if (!url) return false;
    if (url.indexOf("//") === 0) return true;
    if (url.indexOf("://") === -1) return false;
    if (url.indexOf(".") === -1) return false;
    if (url.indexOf("/") === -1) return false;
    if (url.indexOf(":") > url.indexOf("/")) return false;
    return url.indexOf("://") < url.indexOf(".");
  }
  function utf8ToBytes(s) {
    return new TextEncoder().encode(s);
  }
  function bytesToUtf8(b) {
    return new TextDecoder().decode(new Uint8Array(b));
  }
  // base64 <-> bytes over the Latin1 atob/btoa shims, for Response.arrayBuffer / Blob / Buffer.
  function base64ToBytes(b64) {
    var bin = globalThis.atob(b64);
    var bytes = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    return bytes;
  }
  function bytesToBase64(bytes) {
    var bin = "";
    for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return globalThis.btoa(bin);
  }
  var urlencode = {
    encode: function (s) {
      return encodeURIComponent(String(s));
    },
    decode: function (s) {
      return decodeURIComponent(String(s));
    },
  };
  // @libs/aes is the @noble/ciphers vendor bundle, which loads before this runtime or the engine fails to start.
  var aesLib = { gcm: globalThis.nobleCiphers.gcm };

  // -- @libs/pluginError ------------------------------------------------------
  // LNReader's src/plugins/helpers/pluginError.ts (lnreader c14bd4f0). Each code IS its user-facing message,
  // as upstream's string enum, so a plugin's thrown error reads the same in the download queue's failure.
  var PluginError = Object.freeze({
    Captcha: "Captcha error, please open in webview",
    Cloudflare: "Cloudflare is blocking requests. Try again later.",
    RateLimited: "Too many requests (429). Please try again later.",
    NotFound: "Content not found (404), it may have been removed from this source.",
    NovelNotFound: "Novel not found (404), it may have been removed from this source.",
    ChapterNotFound: "Chapter not found (404), it may have been removed from this source.",
    AuthRequired: "Authentication required. Please log in via WebView.",
    EmptyContent: "No readable content was found.",
    InvalidResponse: "Invalid response from source.",
    NetworkError: "Could not reach site, please try to open in webview.",
  });
  var PLUGIN_ERROR_CODES = Object.keys(PluginError).map(function (k) {
    return PluginError[k];
  });
  var STATUS_TO_CODE = {
    401: PluginError.AuthRequired,
    403: PluginError.Cloudflare,
    404: PluginError.NotFound,
    429: PluginError.RateLimited,
    503: PluginError.Cloudflare,
  };
  var CHALLENGE_TITLES = [
    "bot verification",
    "you are being redirected...",
    "un instant...",
    "one moment...",
    "just a moment...",
    "redirecting...",
    "attention required! | cloudflare",
  ];
  var APP_STORE_URL = /^https?:\/\/(?:play\.google\.com|apps\.apple\.com)(?:[/?#]|$)/i;
  function hostnameBase(url) {
    var match = url.match(/^https?:\/\/([^/?#]+)/i);
    var host = (match ? match[1] : "").toLowerCase().replace(/^www\./, "");
    if (!host) return "";
    var parts = host.split(".");
    if (parts.length > 1) parts.pop();
    return parts.join(".");
  }
  function createPluginError(code, options) {
    var error = new Error((options && options.message) || code);
    error.name = "PluginError";
    error.code = code;
    if (options && options.status !== undefined) error.status = options.status;
    if (options && options.url) error.url = options.url;
    return error;
  }
  function httpError(status, message, url) {
    var code = STATUS_TO_CODE[status] || PluginError.NetworkError;
    var fallback =
      code === PluginError.NetworkError && status
        ? "Could not reach site (" + status + "), please try to open in webview."
        : code;
    return createPluginError(code, { status: status, message: message || fallback, url: url });
  }
  function checkResponse(response, options) {
    if (response.ok || (options && options.search && response.status === 404)) return response;
    if (response.status === 404 && options && options.notFoundCode) {
      throw createPluginError(options.notFoundCode, {
        status: response.status,
        message: options.message,
        url: response.url || undefined,
      });
    }
    throw httpError(response.status, options && options.message, response.url || undefined);
  }
  function isChallengeHtml(html, requestUrl, responseUrl) {
    if (APP_STORE_URL.test(responseUrl)) return false;
    if (requestUrl && responseUrl) {
      var reqHost = hostnameBase(requestUrl);
      var resHost = hostnameBase(responseUrl);
      if (reqHost && resHost && reqHost !== resHost) return true;
    }
    var titleMatch = html.match(/<title[^>]*>([^<]*)<\/title>/i);
    var title = titleMatch ? titleMatch[1].trim().toLowerCase() : "";
    if (!title) return false;
    return CHALLENGE_TITLES.indexOf(title) !== -1 || /\bcloudflare\b/i.test(title);
  }
  function assertNoChallenge(html, requestUrl, responseUrl, message) {
    if (APP_STORE_URL.test(responseUrl)) {
      throw createPluginError(PluginError.InvalidResponse, {
        message: message || "The site redirected to an app store. This content is unavailable on the web.",
        url: responseUrl,
      });
    }
    if (isChallengeHtml(html, requestUrl, responseUrl)) {
      throw createPluginError(PluginError.Captcha, {
        status: 403,
        message: message,
        url: responseUrl || requestUrl,
      });
    }
  }
  function isPluginError(error) {
    return error instanceof Error && typeof error.code === "string" && PLUGIN_ERROR_CODES.indexOf(error.code) !== -1;
  }
  var pluginErrorLib = {
    PluginError: PluginError,
    createPluginError: createPluginError,
    httpError: httpError,
    checkResponse: checkResponse,
    isChallengeHtml: isChallengeHtml,
    assertNoChallenge: assertNoChallenge,
    isPluginError: isPluginError,
  };

  // -- the require() resolver -------------------------------------------------

  function makeRequire(storageModule) {
    var packages = {
      cheerio: globalThis.cheerio,
      htmlparser2: globalThis.htmlparser2,
      dayjs: globalThis.dayjs,
      protobufjs: globalThis.protobuf,
      urlencode: urlencode,
      buffer: { Buffer: globalThis.Buffer },
      "@libs/novelStatus": { NovelStatus: NovelStatus },
      "@libs/fetch": {
        fetchApi: fetchApi,
        fetchText: fetchText,
        fetchProto: fetchProto,
        fetchViaWebview: fetchViaWebview,
      },
      "@libs/isAbsoluteUrl": { isUrlAbsolute: isUrlAbsolute },
      "@libs/filterInputs": { FilterTypes: FilterTypes },
      "@libs/defaultCover": { defaultCover: defaultCover },
      // Runtime constants module (NovelStatus + defaultCover values); some plugins (novelfire)
      // import from here rather than the @libs aliases. @/types/plugin is types-only (erased at
      // compile) so it never reaches require.
      "@/types/constants": {
        NovelStatus: NovelStatus,
        defaultCover: defaultCover,
      },
      "@libs/aes": aesLib,
      "@libs/utils": { utf8ToBytes: utf8ToBytes, bytesToUtf8: bytesToUtf8 },
      "@libs/pluginError": pluginErrorLib,
    };
    return function _require(name) {
      if (name === "@libs/storage") return storageModule();
      var pkg = packages[name];
      if (pkg === undefined) {
        // Only a module's shape: a plugin can pass any text it read.
        log("warn", "require: unknown module " + (/^[@\w./-]{1,60}$/.test(name) ? name : "(not a module name)"));
        return undefined;
      }
      return pkg;
    };
  }

  function realStorage() {
    return {
      storage: makeStorage("storage"),
      localStorage: makeWebStorage("local"),
      sessionStorage: makeWebStorage("session"),
    };
  }

  // No-op storage trio for the discovery pass, which runs before Kotlin has decided whose storage, if
  // any, the script may reach.
  var NOOP = {
    get: function () {
      return null;
    },
    set: function () {},
    delete: function () {},
  };
  function noopStorage() {
    return { storage: NOOP, localStorage: NOOP, sessionStorage: NOOP };
  }

  function runPlugin(rawCode, storageModule) {
    var m = { exports: {} };
    var fn = new Function(
      "require",
      "module",
      "exports",
      rawCode + "\nreturn module.exports.default || module.exports;",
    );
    return fn(makeRequire(storageModule), m, m.exports);
  }

  // -- the engine's one plugin ------------------------------------------------

  var plugin = null;
  // Kotlin loads once per engine, so a second call is plugin code reaching for the loader.
  var loadStarted = false;

  // The id a script declares, read with storage shadowed by no-ops, so Kotlin can refuse a script
  // that names another plugin before any of its code meets real storage. Null when it throws.
  function discoverId(rawCode) {
    if (loadStarted) throw new Error("discovery after load");
    try {
      var discovered = runPlugin(rawCode, noopStorage);
      return discovered && discovered.id ? String(discovered.id) : null;
    } catch (e) {
      log("warn", "plugin id discovery failed: " + ((e && e.message) || e));
      return null;
    }
  }

  function loadPlugin(rawCode) {
    if (loadStarted) throw new Error("a plugin is already loaded in this engine");
    loadStarted = true;
    try {
      var loaded = runPlugin(rawCode, realStorage);
      if (!loaded || !loaded.id)
        throw new Error("plugin did not export a default with .id");
      plugin = loaded;
      log("info", "loaded plugin " + loaded.id + " v" + (loaded.version || "?"));
      return {
        id: loaded.id,
        name: loaded.name,
        version: loaded.version,
        site: loaded.site,
        lang: loaded.lang || null,
        // Pass the plugin's filter schema through unmodified; the host doesn't interpret it.
        filters: loaded.filters || null,
        // Per-plugin settings schema (login/base-url/toggles). Plugins read the saved values via
        // @libs/storage; the Kotlin side renders this and writes values back into that scope.
        pluginSettings: loaded.pluginSettings || null,
        // Only the headers: the one plugin that sets a method sets GET, and none sends a body.
        imageHeaders: (loaded.imageRequestInit && loaded.imageRequestInit.headers) || null,
        // LNReader's opt-in to the in-app browser's storage; a plugin without it is handed none.
        webStorageUtilized: loaded.webStorageUtilized === true,
        // LNReader's optional tag lookup for filters marked `autocomplete`; most plugins lack it.
        filterSuggestions: typeof loaded.getFilterSuggestions === "function",
        paged: typeof loaded.parsePage === "function",
      };
    } catch (e) {
      // QuickJS leaves the message out of the stack.
      log("error", "loadPlugin failed: " + e + "\n" + ((e && e.stack) || ""));
      throw e;
    }
  }

  // -- method dispatch --------------------------------------------------------
  // Returns the result envelope as a JSON string (resolved by LnPluginHost.callMethod via a global).

  async function callMethod(method, argsJson) {
    try {
      if (!plugin) throw new Error("plugin not loaded");
      var fn = plugin[method];
      // Without an optional resolver the caller joins the path to the plugin site.
      if (method === "resolveUrl" && fn == null)
        return JSON.stringify({ ok: true, value: null });
      if (typeof fn !== "function")
        throw new Error("method " + method + " missing on " + plugin.id);
      var args = JSON.parse(argsJson || "[]");
      var result = await fn.apply(plugin, args);
      return JSON.stringify({
        ok: true,
        value: result === undefined ? null : result,
      });
    } catch (e) {
      var msg = e && e.message ? e.message : String(e);
      // The host logs the failure after checking for an expected end of listing.
      // The host keeps only this one's frames, since a plugin can write anything into it.
      return JSON.stringify({ ok: false, error: msg, stack: String((e && e.stack) || "") });
    }
  }


  // -- expose to Kotlin -------------------------------------------------------

  globalThis.__lnDiscoverId = discoverId;
  globalThis.__lnLoadPlugin = loadPlugin;
  globalThis.__lnCallMethod = callMethod;
  // Reached only by HeadlessJsIntegrationTest, which has no gRPC-web server to fetch from.
  globalThis.__lnDecodeGrpcWebBody = decodeGrpcWebBody;
  log(
    "info",
    "lnhost headless runtime ready; vendor present: cheerio=" +
      !!globalThis.cheerio +
      " htmlparser2=" +
      !!globalThis.htmlparser2 +
      " dayjs=" +
      !!globalThis.dayjs +
      " protobuf=" +
      (typeof globalThis.protobuf !== "undefined"),
  );
})();
