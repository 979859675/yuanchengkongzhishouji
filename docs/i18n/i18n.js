(function () {
  "use strict";

  var STORAGE_KEY = "droidpod_lang";
  var DEFAULT_CODE = "en";
  var FALLBACK_META = {
    code: "en",
    label: "English",
    dir: "ltr",
    cjk: false,
    demoTheme: "default",
    keyboard: {
      rows: ["qwertyuiop", "asdfghjkl", "⇧zxcvbnm⌫"],
      space: "English"
    },
    price: {
      start: 26.5,
      discount: 5,
      decimals: 2,
      step: 0,
      prefix: "$",
      suffix: ""
    }
  };

  var languages = [FALLBACK_META];
  var baseMeta = FALLBACK_META;
  var domBase = Object.create(null);
  var extraBase = Object.create(null);
  var dicts = Object.create(null);
  var inFlight = Object.create(null);
  var currentCode = DEFAULT_CODE;
  var requestSeq = 0;
  var pageshowBound = false;
  var config = {
    basePath: "i18n/",
    titleKey: null,
    selectEl: null,
    onChange: null
  };

  function captureDomBase() {
    var nodes = document.querySelectorAll("[data-i18n]");
    for (var i = 0; i < nodes.length; i++) {
      var k = nodes[i].getAttribute("data-i18n");
      if (k && !(k in domBase)) domBase[k] = nodes[i].textContent;
    }
    var labels = document.querySelectorAll("[data-i18n-label]");
    for (var j = 0; j < labels.length; j++) {
      var lk = labels[j].getAttribute("data-i18n-label");
      if (lk && !(lk in domBase)) domBase[lk] = labels[j].getAttribute("aria-label") || "";
    }
    var alts = document.querySelectorAll("[data-i18n-alt]");
    for (var m = 0; m < alts.length; m++) {
      var ak = alts[m].getAttribute("data-i18n-alt");
      if (ak && !(ak in domBase)) domBase[ak] = alts[m].getAttribute("alt") || "";
    }
    var phs = document.querySelectorAll("[data-i18n-placeholder]");
    for (var p = 0; p < phs.length; p++) {
      var pk = phs[p].getAttribute("data-i18n-placeholder");
      if (pk && !(pk in domBase)) domBase[pk] = phs[p].getAttribute("placeholder") || "";
    }
  }

  function registerBase(entries) {
    if (!entries || typeof entries !== "object") return;
    var keys = Object.keys(entries);
    for (var i = 0; i < keys.length; i++) {
      var k = keys[i];
      if (typeof entries[k] === "string") extraBase[k] = entries[k];
    }
  }

  function normalizeTag(tag) {
    return String(tag || "").trim().toLowerCase().replace(/_/g, "-");
  }

  function findLanguage(code) {
    var norm = normalizeTag(code);
    for (var i = 0; i < languages.length; i++) {
      if (normalizeTag(languages[i].code) === norm) return languages[i];
    }
    return null;
  }

  function matchLocale(rawTag) {
    var norm = normalizeTag(rawTag);
    if (!norm) return null;
    var exact = findLanguage(norm);
    if (exact) return exact.code;
    var parts = norm.split("-");
    // For Chinese tags, honor explicit script (Hans/Hant) before region or generic "zh" fallback.
    if (parts[0] === "zh") {
      var hasHant = parts.indexOf("hant") > -1;
      var hasHans = parts.indexOf("hans") > -1;
      if (hasHant) {
        var hantHit = findLanguage("zh-hant") || findLanguage("zh-tw");
        if (hantHit) return hantHit.code;
      }
      if (hasHans) {
        var hansHit = findLanguage("zh-hans") || findLanguage("zh-cn");
        if (hansHit) return hansHit.code;
      }
      if (!hasHant && !hasHans) {
        if (parts.indexOf("tw") > -1 || parts.indexOf("hk") > -1 || parts.indexOf("mo") > -1) {
          var tw = findLanguage("zh-tw") || findLanguage("zh-hant");
          if (tw) return tw.code;
        }
        if (parts.indexOf("cn") > -1 || parts.indexOf("sg") > -1) {
          var cn = findLanguage("zh-cn") || findLanguage("zh-hans");
          if (cn) return cn.code;
        }
      }
    }
    // Try progressively shorter subtag prefixes (e.g. pt-br-foo -> pt-br -> pt).
    for (var len = parts.length - 1; len >= 1; len--) {
      var prefix = parts.slice(0, len).join("-");
      var hit = findLanguage(prefix);
      if (hit) return hit.code;
    }
    return null;
  }

  function resolveInitialLang(params) {
    var q = params.get("lang");
    if (q) {
      var fromQuery = matchLocale(q);
      if (fromQuery) return fromQuery;
    }
    if (params.has("og")) return DEFAULT_CODE;
    var saved = null;
    try { saved = localStorage.getItem(STORAGE_KEY); } catch (e) {}
    if (saved) {
      var fromSaved = matchLocale(saved);
      if (fromSaved) return fromSaved;
    }
    var navLangs = (navigator.languages && navigator.languages.length) ? navigator.languages : [navigator.language];
    for (var i = 0; i < navLangs.length; i++) {
      var fromNav = matchLocale(navLangs[i]);
      if (fromNav) return fromNav;
    }
    return DEFAULT_CODE;
  }

  function mergedMeta(code) {
    var raw = findLanguage(code) || baseMeta;
    return {
      code: raw.code || DEFAULT_CODE,
      label: raw.label || raw.code || "English",
      dir: raw.dir === "rtl" ? "rtl" : "ltr",
      cjk: Boolean(raw.cjk),
      demoTheme: raw.demoTheme || baseMeta.demoTheme || "default",
      keyboard: raw.keyboard || baseMeta.keyboard || FALLBACK_META.keyboard,
      price: raw.price || baseMeta.price || FALLBACK_META.price
    };
  }

  function fetchJson(path) {
    return fetch(path, { cache: "default" }).then(function (res) {
      if (!res.ok) throw new Error("HTTP " + res.status);
      return res.json();
    });
  }

  function loadDict(code) {
    if (dicts[code]) return Promise.resolve({ ok: true, dict: dicts[code] });
    if (inFlight[code]) return inFlight[code];
    var p = fetchJson(config.basePath + encodeURIComponent(code) + ".json").then(function (data) {
      delete inFlight[code];
      if (data && typeof data === "object" && !Array.isArray(data)) {
        dicts[code] = data;
        return { ok: true, dict: data };
      }
      return { ok: false, dict: null };
    }).catch(function () {
      delete inFlight[code];
      return { ok: false, dict: null };
    });
    inFlight[code] = p;
    return p;
  }

  function rawString(key) {
    var active = dicts[currentCode];
    if (active && typeof active[key] === "string" && active[key] !== "") return active[key];
    var en = dicts[DEFAULT_CODE];
    if (en && typeof en[key] === "string" && en[key] !== "") return en[key];
    if (key in domBase) return domBase[key];
    if (key in extraBase) return extraBase[key];
    return "";
  }

  function interpolate(text, vars) {
    if (!vars) return text;
    return text.replace(/\{([a-zA-Z0-9_]+)\}/g, function (match, name) {
      return Object.prototype.hasOwnProperty.call(vars, name) ? String(vars[name]) : match;
    });
  }

  function t(key, vars) {
    return interpolate(rawString(key), vars);
  }

  function formatNodes(el, key, nodesMap) {
    var template = rawString(key);
    if (!template) return;
    var parts = template.split(/(\{[a-zA-Z0-9_]+\})/g);
    var frag = document.createDocumentFragment();
    for (var i = 0; i < parts.length; i++) {
      var part = parts[i];
      if (!part) continue;
      if (part.charAt(0) === "{" && part.charAt(part.length - 1) === "}") {
        var name = part.slice(1, -1);
        if (nodesMap && Object.prototype.hasOwnProperty.call(nodesMap, name)) {
          var producer = nodesMap[name];
          var node = typeof producer === "function" ? producer() : producer;
          if (node instanceof Node) {
            frag.appendChild(node);
          } else {
            frag.appendChild(document.createTextNode(String(node)));
          }
          continue;
        }
      }
      frag.appendChild(document.createTextNode(part));
    }
    el.replaceChildren(frag);
  }

  function rewriteKeepLangHref(rawHref, code) {
    try {
      var u = new URL(rawHref, location.href);
      if (u.origin !== location.origin) return null;
      var qIdx = rawHref.indexOf("?");
      var hIdx = rawHref.indexOf("#");
      var cut = rawHref.length;
      if (qIdx > -1 && qIdx < cut) cut = qIdx;
      if (hIdx > -1 && hIdx < cut) cut = hIdx;
      var basePart = rawHref.slice(0, cut);
      u.searchParams.set("lang", code);
      return basePart + u.search + u.hash;
    } catch (e) {
      return null;
    }
  }

  function applyDom(meta) {
    var doc = document.documentElement;
    doc.lang = meta.code;
    doc.dir = meta.dir;
    if (meta.cjk) doc.setAttribute("data-cjk", "true");
    else doc.removeAttribute("data-cjk");
    doc.setAttribute("data-demo-theme", meta.demoTheme);

    if (config.titleKey) {
      var title = rawString(config.titleKey);
      if (title) document.title = title;
    }

    var nodes = document.querySelectorAll("[data-i18n]");
    for (var i = 0; i < nodes.length; i++) {
      var k = nodes[i].getAttribute("data-i18n");
      var v = rawString(k);
      if (v !== "") nodes[i].textContent = v;
    }
    var labels = document.querySelectorAll("[data-i18n-label]");
    for (var j = 0; j < labels.length; j++) {
      var lk = labels[j].getAttribute("data-i18n-label");
      var lv = rawString(lk);
      if (lv !== "") labels[j].setAttribute("aria-label", lv);
    }
    var alts = document.querySelectorAll("[data-i18n-alt]");
    for (var m = 0; m < alts.length; m++) {
      var ak = alts[m].getAttribute("data-i18n-alt");
      var av = rawString(ak);
      if (av !== "") alts[m].setAttribute("alt", av);
    }
    var phs = document.querySelectorAll("[data-i18n-placeholder]");
    for (var p = 0; p < phs.length; p++) {
      var pk = phs[p].getAttribute("data-i18n-placeholder");
      var pv = rawString(pk);
      if (pv !== "") phs[p].setAttribute("placeholder", pv);
    }

    if (config.selectEl) config.selectEl.value = meta.code;

    var curParams = new URLSearchParams(location.search);
    if (curParams.has("lang")) {
      var links = document.querySelectorAll("a[data-keep-lang]");
      for (var q = 0; q < links.length; q++) {
        var orig = links[q].getAttribute("href");
        if (!orig) continue;
        var nextHref = rewriteKeepLangHref(orig, meta.code);
        if (nextHref !== null) links[q].setAttribute("href", nextHref);
      }
    }
  }

  function populateSelect() {
    var sel = config.selectEl;
    if (!sel) return;
    sel.replaceChildren();
    for (var i = 0; i < languages.length; i++) {
      var opt = document.createElement("option");
      opt.value = languages[i].code;
      opt.textContent = languages[i].label || languages[i].code;
      opt.lang = languages[i].code;
      sel.appendChild(opt);
    }
    sel.value = currentCode;
  }

  function setLang(code, persist) {
    var matched = matchLocale(code) || DEFAULT_CODE;
    var seq = ++requestSeq;
    var enPromise = loadDict(DEFAULT_CODE);
    var targetPromise = matched !== DEFAULT_CODE ? loadDict(matched) : enPromise;
    return Promise.all([enPromise, targetPromise]).then(function (results) {
      if (seq !== requestSeq) return;
      // If a non-English dictionary failed to load entirely, roll back to English
      // so text, currency, keyboard, and demo theme never end up mixed.
      var effective = (matched !== DEFAULT_CODE && !results[1].ok) ? DEFAULT_CODE : matched;
      currentCode = effective;
      var meta = mergedMeta(currentCode);
      if (persist && effective === matched) {
        try { localStorage.setItem(STORAGE_KEY, currentCode); } catch (e) {}
        try {
          var url = new URL(location.href);
          if (url.searchParams.has("lang")) {
            url.searchParams.set("lang", currentCode);
            history.replaceState(null, "", url.toString());
          }
        } catch (e) {}
      }
      applyDom(meta);
      if (typeof config.onChange === "function") config.onChange(currentCode, meta);
    });
  }

  function init(options) {
    options = options || {};
    if (options.basePath) config.basePath = options.basePath;
    config.titleKey = options.titleKey || null;
    config.selectEl = options.selectEl || null;
    config.onChange = options.onChange || null;
    if (options.baseStrings) registerBase(options.baseStrings);

    captureDomBase();
    if (config.titleKey && !(config.titleKey in domBase) && document.title) {
      domBase[config.titleKey] = document.title;
    }

    if (config.selectEl) {
      config.selectEl.addEventListener("change", function () {
        setLang(config.selectEl.value, true);
      });
    }

    if (!pageshowBound) {
      pageshowBound = true;
      window.addEventListener("pageshow", function (ev) {
        if (!ev || !ev.persisted) return;
        var next = resolveInitialLang(new URLSearchParams(location.search));
        if (next !== currentCode) setLang(next, false);
      });
    }

    var params = new URLSearchParams(location.search);
    // Preload en.json alongside languages.json (never guess unvalidated codes to avoid 404s).
    loadDict(DEFAULT_CODE);

    return fetchJson(config.basePath + "languages.json")
      .then(function (list) {
        if (Array.isArray(list) && list.length > 0) {
          languages = list;
          baseMeta = findLanguage(DEFAULT_CODE) || list[0];
        }
      })
      .catch(function () {
        languages = [FALLBACK_META];
        baseMeta = FALLBACK_META;
      })
      .then(function () {
        populateSelect();
        var initial = resolveInitialLang(params);
        return setLang(initial, false);
      });
  }

  captureDomBase();

  window.DroidPodI18n = {
    init: init,
    setLang: setLang,
    registerBase: registerBase,
    t: t,
    formatNodes: formatNodes,
    getLang: function () { return currentCode; },
    getMeta: function () { return mergedMeta(currentCode); },
    getLanguages: function () { return languages.slice(); }
  };
})();
