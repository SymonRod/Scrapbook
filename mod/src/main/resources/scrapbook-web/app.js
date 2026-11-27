// Scrapbook: read-only page over the public screenshots.
"use strict";

(function () {
  const API = "/api/v1";
  const PAGE = 40;

  // --- translations -----------------------------------------------------------
  // English is the source language; Italian is picked from the browser languages.

  const MESSAGES = {
    en: {
      home: "Back to the start",
      tagline: "Screenshots from the server",
      filterByPlayer: "Filter by player",
      all: "All",
      screenshots: "Screenshots",
      sharedCount: (n) => n + (n === 1 ? " shared screenshot" : " shared screenshots"),
      playerCount: (n, name) => n + (n === 1 ? " screenshot by " : " screenshots by ") + name,
      loadingMore: "Loading more screenshots…",
      emptyAll: "No shared screenshots yet. Press F2 in game and publish one!",
      emptyPlayer: "This player has not shared any screenshots yet.",
      seenAll: "You have seen them all.",
      loadError: (msg) => "Could not load the gallery (" + msg + ").",
      retry: "Retry",
      error: (status) => "Error " + status,
      tileLabel: (name, date) => "Screenshot by " + name + ", " + date,
      imageAlt: (name) => "Screenshot by " + name,
      previous: "Previous screenshot",
      next: "Next screenshot",
      close: "Close",
      openOriginal: "Open original",
      downloadPng: "Download PNG",
      showOnMap: "Show on map",
      size: "Size",
      fileSize: "File size",
      dimension: "Dimension",
      coordinates: "Coordinates",
      biome: "Biome",
      uploaded: "Uploaded",
      overworld: "Overworld",
      nether: "Nether",
      end: "The End",
      bytes: "bytes",
    },
    it: {
      home: "Torna all'inizio",
      tagline: "Screenshot dal server",
      filterByPlayer: "Filtra per giocatore",
      all: "Tutti",
      screenshots: "Screenshot",
      sharedCount: (n) => n + (n === 1 ? " screenshot condiviso" : " screenshot condivisi"),
      playerCount: (n, name) => n + " screenshot di " + name,
      loadingMore: "Carico altri screenshot…",
      emptyAll: "Nessuno screenshot condiviso per ora. Premi F2 in gioco e pubblicalo!",
      emptyPlayer: "Questo giocatore non ha ancora condiviso screenshot.",
      seenAll: "Hai visto tutto.",
      loadError: (msg) => "Non riesco a caricare la galleria (" + msg + ").",
      retry: "Riprova",
      error: (status) => "Errore " + status,
      tileLabel: (name, date) => "Screenshot di " + name + " del " + date,
      imageAlt: (name) => "Screenshot di " + name,
      previous: "Screenshot precedente",
      next: "Screenshot successivo",
      close: "Chiudi",
      openOriginal: "Apri l'originale",
      downloadPng: "Scarica PNG",
      showOnMap: "Mostra sulla mappa",
      size: "Dimensioni",
      fileSize: "Peso",
      dimension: "Mondo",
      coordinates: "Coordinate",
      biome: "Bioma",
      uploaded: "Caricato",
      overworld: "Superficie",
      nether: "Nether",
      end: "End",
      bytes: "byte",
    },
  };

  function pickLocale() {
    const langs = navigator.languages && navigator.languages.length ? navigator.languages : [navigator.language || "en"];
    for (const tag of langs) {
      const base = String(tag).toLowerCase().split("-")[0];
      if (MESSAGES[base]) return { lang: base, tag: tag };
    }
    return { lang: "en", tag: "en" };
  }

  const locale = pickLocale();
  const M = MESSAGES[locale.lang];
  const t = (key, ...args) => {
    const v = M[key] !== undefined ? M[key] : MESSAGES.en[key];
    return typeof v === "function" ? v(...args) : v;
  };

  document.documentElement.lang = locale.lang;
  document.querySelectorAll("[data-i18n]").forEach((n) => { n.textContent = t(n.dataset.i18n); });
  document.querySelectorAll("[data-i18n-label]").forEach((n) => { n.setAttribute("aria-label", t(n.dataset.i18nLabel)); });

  const $ = (id) => document.getElementById(id);
  const grid = $("grid");
  const statusEl = $("status");
  const filtersEl = $("filters");
  const counterEl = $("counter");
  const sentinel = $("sentinel");
  const viewer = $("viewer");

  const state = {
    owner: new URLSearchParams(location.search).get("player") || "",
    items: [],
    cursor: null,
    done: false,
    loading: false,
    generation: 0,
    current: -1,
    players: [],
  };

  // --- formatting ---------------------------------------------------------------

  // Dates and numbers follow the full browser locale (e.g. en-GB vs en-US).
  let fmtLocale = locale.tag;
  try { new Intl.DateTimeFormat(fmtLocale); } catch (_) { fmtLocale = locale.lang; }
  const dateFmt = new Intl.DateTimeFormat(fmtLocale, { dateStyle: "long", timeStyle: "short" });
  const shortFmt = new Intl.DateTimeFormat(fmtLocale, { day: "numeric", month: "short", year: "numeric" });
  const numFmt = new Intl.NumberFormat(fmtLocale, { maximumFractionDigits: 1 });
  const intFmt = new Intl.NumberFormat(fmtLocale, { maximumFractionDigits: 0, useGrouping: false });

  function formatBytes(n) {
    if (n >= 1024 * 1024) return numFmt.format(n / (1024 * 1024)) + " MB";
    if (n >= 1024) return numFmt.format(n / 1024) + " kB";
    return n + " " + t("bytes");
  }

  const DIMENSIONS = {
    "minecraft:overworld": ["overworld", ""],
    "minecraft:the_nether": ["nether", "nether"],
    "minecraft:the_end": ["end", "end"],
  };

  function dimensionInfo(id) {
    const known = DIMENSIONS[id];
    if (known) return [t(known[0]), known[1]];
    return [prettyId(id), "other"];
  }

  function prettyId(id) {
    const path = String(id).split(":").pop().split("/").pop();
    const words = path.replace(/[_-]+/g, " ").trim();
    return words.charAt(0).toUpperCase() + words.slice(1);
  }

  function avatarUrl(uuid) {
    return API + "/players/" + encodeURIComponent(uuid) + "/avatar.png";
  }

  // The skin face, served by the service (the browser never contacts Mojang).
  // Decorative next to the player's name: empty alt. Sizes are multiples of 8
  // so every skin pixel stays a whole number of CSS pixels.
  function avatarImg(uuid, size, cls) {
    const img = new Image(size, size);
    img.className = "avatar" + (cls ? " " + cls : "");
    img.alt = "";
    img.decoding = "async";
    img.src = avatarUrl(uuid);
    return img;
  }

  function el(tag, cls, text) {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text != null) e.textContent = text;
    return e;
  }

  // --- API ------------------------------------------------------------------------

  async function getJSON(path) {
    const res = await fetch(API + path, { headers: { Accept: "application/json" } });
    if (!res.ok) {
      // The server message is English only: show a localized status instead.
      const err = new Error(t("error", res.status));
      err.status = res.status;
      throw err;
    }
    return res.json();
  }

  // --- BlueMap link ----------------------------------------------------------------
  // /integrations says where BlueMap is and which map id shows which dimension (empty while
  // BlueMap is not loaded). Re-read at most once a minute, when a screenshot is opened.

  let blueMap = null;
  let blueMapAt = 0;
  let blueMapPending = null;

  function refreshIntegrations() {
    if (blueMapPending) return blueMapPending;
    if (Date.now() - blueMapAt < 60000) return Promise.resolve();
    blueMapPending = getJSON("/integrations")
      .then((d) => { blueMap = d.blueMap || null; })
      .catch(() => { blueMap = null; })
      .then(() => { blueMapAt = Date.now(); blueMapPending = null; });
    return blueMapPending;
  }

  // BlueMap 5 address: #<map id>:<x>:<y>:<z>:<distance>:<rotation>:<angle>:<tilt>:<ortho>:<mode>
  function blueMapLink(world) {
    if (!world || !blueMap || !/^https?:\/\//i.test(blueMap.url || "")) return null;
    const map = blueMap.maps && blueMap.maps[world.dimension];
    // BlueMap does not decode the address, so an id with special characters cannot be linked.
    if (!map || !/^[A-Za-z0-9_.-]+$/.test(map)) return null;
    const r = (v) => Math.round(v * 10) / 10;
    const hash = [map, r(world.x), r(world.y), r(world.z), 60, 0, 0.8, 0, 0, "perspective"].join(":");
    return blueMap.url.replace(/\/+$/, "") + "/#" + hash;
  }

  function updateMapLink(s) {
    const a = $("viewer-map");
    const href = blueMapLink(s.world);
    a.hidden = !href;
    if (href) a.href = href;
  }

  // --- filters --------------------------------------------------------------------

  async function loadPlayers() {
    try {
      const data = await getJSON("/players");
      state.players = data.items;
      renderFilters();
    } catch (_) {
      /* the gallery works without filters too */
    }
  }

  function renderFilters() {
    filtersEl.replaceChildren();
    const total = state.players.reduce((s, p) => s + p.publicCount, 0);
    filtersEl.append(chip("", t("all"), total));
    for (const p of state.players) filtersEl.append(chip(p.uuid, p.name, p.publicCount));
    const sel = state.players.find((p) => p.uuid === state.owner);
    counterEl.textContent = sel ? t("playerCount", sel.publicCount, sel.name) : t("sharedCount", total);
  }

  function chip(uuid, label, count) {
    const b = el("button", "chip");
    b.type = "button";
    b.dataset.owner = uuid;
    if (uuid) {
      b.append(avatarImg(uuid, 16, "avatar-sm"));
    }
    b.append(el("span", null, label));
    if (count != null) b.append(el("span", "count", String(count)));
    const active = uuid === state.owner;
    b.classList.toggle("is-active", active);
    b.setAttribute("aria-pressed", String(active));
    return b;
  }

  filtersEl.addEventListener("click", (ev) => {
    const b = ev.target.closest(".chip");
    if (!b || b.dataset.owner === state.owner) return;
    state.owner = b.dataset.owner;
    const url = new URL(location.href);
    if (state.owner) url.searchParams.set("player", state.owner);
    else url.searchParams.delete("player");
    url.hash = "";
    history.replaceState(null, "", url);
    renderFilters();
    reset();
  });

  // --- grid -----------------------------------------------------------------------

  function reset() {
    state.generation++;
    state.items = [];
    state.cursor = null;
    state.done = false;
    state.loading = false;
    grid.replaceChildren();
    statusEl.textContent = "";
    loadMore();
  }

  function showSkeleton(n) {
    const frag = document.createDocumentFragment();
    for (let i = 0; i < n; i++) {
      const li = el("li", "tile skeleton");
      li.append(el("div", "tile-button"));
      frag.append(li);
    }
    grid.append(frag);
  }

  function clearSkeleton() {
    grid.querySelectorAll(".skeleton").forEach((n) => n.remove());
  }

  async function loadMore() {
    if (state.loading || state.done) return;
    state.loading = true;
    const gen = state.generation;
    if (state.items.length === 0) showSkeleton(8);
    statusEl.textContent = state.items.length ? t("loadingMore") : "";
    const q = new URLSearchParams({ limit: String(PAGE) });
    if (state.owner) q.set("owner", state.owner);
    if (state.cursor) q.set("cursor", state.cursor);
    try {
      const data = await getJSON("/screenshots?" + q);
      if (gen !== state.generation) return;
      clearSkeleton();
      const start = state.items.length;
      state.items.push(...data.items);
      appendTiles(data.items, start);
      state.cursor = data.nextCursor;
      state.done = !data.nextCursor;
      statusEl.textContent = state.items.length === 0
        ? t(state.owner ? "emptyPlayer" : "emptyAll")
        : (state.done && state.items.length > PAGE ? t("seenAll") : "");
      state.loading = false;
      updateNav();
      // If the page does not fill the screen, fetch the next one right away.
      if (!state.done && sentinel.getBoundingClientRect().top < window.innerHeight + 600) loadMore();
    } catch (err) {
      if (gen !== state.generation) return;
      clearSkeleton();
      state.loading = false;
      statusEl.replaceChildren(el("span", null, t("loadError", err.message)), el("br"));
      const retry = el("button", "button", t("retry"));
      retry.type = "button";
      retry.addEventListener("click", loadMore);
      statusEl.append(retry);
    }
  }

  function appendTiles(items, start) {
    const frag = document.createDocumentFragment();
    items.forEach((s, i) => {
      const li = el("li", "tile");
      const b = el("button", "tile-button");
      b.type = "button";
      b.dataset.index = String(start + i);
      b.setAttribute("aria-label", t("tileLabel", s.owner.name, shortFmt.format(new Date(s.takenAt))));
      const img = new Image();
      img.alt = s.caption || "";
      img.loading = "lazy";
      img.decoding = "async";
      img.width = 384;
      img.height = 216;
      img.addEventListener("load", () => img.classList.add("is-loaded"), { once: true });
      img.src = s.urls.thumbJpeg;
      const meta = el("span", "tile-meta");
      meta.append(avatarImg(s.owner.uuid, 24), el("span", "who", s.owner.name));
      if (s.world) {
        const [dimName, dimCls] = dimensionInfo(s.world.dimension);
        const dot = el("span", "dim-dot " + dimCls);
        dot.title = dimName;
        meta.append(dot);
      }
      meta.append(el("span", "when", shortFmt.format(new Date(s.takenAt))));
      b.append(img, meta);
      li.append(b);
      frag.append(li);
    });
    grid.append(frag);
  }

  grid.addEventListener("click", (ev) => {
    const b = ev.target.closest(".tile-button[data-index]");
    if (b) openViewer(Number(b.dataset.index));
  });

  new IntersectionObserver((entries) => {
    if (entries.some((e) => e.isIntersecting)) loadMore();
  }, { rootMargin: "800px 0px" }).observe(sentinel);

  // --- large view -----------------------------------------------------------------

  const vImg = $("viewer-img");
  const vSpinner = $("viewer-spinner");
  let lastFocus = null;
  let standalone = null; // screenshot opened from a direct link and not in the grid

  function currentItem() {
    return state.current >= 0 ? state.items[state.current] : standalone;
  }

  function openViewer(index) {
    state.current = index;
    standalone = null;
    showItem(state.items[index]);
  }

  function showItem(s) {
    if (viewer.hidden) {
      lastFocus = document.activeElement;
      viewer.hidden = false;
      document.body.classList.add("no-scroll");
      viewer.querySelector(".close").focus();
    }
    vImg.classList.add("is-loading");
    vSpinner.classList.add("is-on");
    vImg.alt = s.caption || t("imageAlt", s.owner.name);
    vImg.width = s.width;
    vImg.height = s.height;
    vImg.onload = vImg.onerror = () => {
      vImg.classList.remove("is-loading");
      vSpinner.classList.remove("is-on");
    };
    vImg.src = s.urls.viewJpeg;

    $("viewer-avatar").src = avatarUrl(s.owner.uuid);
    $("viewer-author").textContent = s.owner.name;
    const time = $("viewer-date");
    time.dateTime = s.takenAt;
    time.textContent = dateFmt.format(new Date(s.takenAt));
    $("viewer-caption").textContent = s.caption || "";

    const facts = $("viewer-facts");
    facts.replaceChildren();
    const add = (label, value, cls) => {
      const dd = el("dd", cls, value);
      facts.append(el("dt", null, label), dd);
      return dd;
    };
    add(t("size"), s.width + " × " + s.height, "mono");
    add(t("fileSize"), formatBytes(s.sizeBytes));
    if (s.world) {
      const [dimName, dimCls] = dimensionInfo(s.world.dimension);
      add(t("dimension"), dimName).prepend(el("span", "dim-dot " + dimCls));
      const c = s.world;
      add(t("coordinates"), [c.x, c.y, c.z].map((v) => intFmt.format(Math.floor(v))).join("  "), "mono");
      if (c.biome) add(t("biome"), prettyId(c.biome));
    }
    add(t("uploaded"), dateFmt.format(new Date(s.uploadedAt)));

    $("viewer-original").href = s.urls.original;
    updateMapLink(s);
    refreshIntegrations().then(() => { if (currentItem() === s || standalone === s) updateMapLink(s); });
    const dl = $("viewer-download");
    dl.href = s.urls.original;
    dl.download = s.owner.name + "-" + s.takenAt.slice(0, 10) + "-" + s.id + ".png";

    if (location.hash !== "#" + s.id) history.replaceState(null, "", "#" + s.id);
    updateNav();
    preload(state.current + 1);
    // Near the end: ask for the next page so browsing can continue.
    if (state.current >= 0 && state.current > state.items.length - 4) loadMore();
  }

  function preload(i) {
    if (i >= 0 && i < state.items.length) new Image().src = state.items[i].urls.viewJpeg;
  }

  function updateNav() {
    if (viewer.hidden) return;
    $("viewer-prev").disabled = state.current <= 0;
    $("viewer-next").disabled = state.current < 0 || (state.current >= state.items.length - 1 && state.done);
  }

  function step(delta) {
    if (state.current < 0) return;
    const next = state.current + delta;
    if (next < 0 || next >= state.items.length) return;
    openViewer(next);
  }

  function closeViewer() {
    viewer.hidden = true;
    document.body.classList.remove("no-scroll");
    vImg.removeAttribute("src");
    const idx = state.current;
    state.current = -1;
    standalone = null;
    history.replaceState(null, "", location.pathname + location.search);
    const tile = grid.querySelector('[data-index="' + idx + '"]');
    const target = tile || lastFocus;
    if (target && target.focus) target.focus();
  }

  viewer.addEventListener("click", (ev) => {
    if (ev.target.closest("[data-close]")) closeViewer();
  });
  $("viewer-prev").addEventListener("click", () => step(-1));
  $("viewer-next").addEventListener("click", () => step(1));

  document.addEventListener("keydown", (ev) => {
    if (viewer.hidden) return;
    if (ev.key === "Escape") closeViewer();
    else if (ev.key === "ArrowLeft") step(-1);
    else if (ev.key === "ArrowRight") step(1);
  });

  // Swipe on the photo.
  let touchX = null;
  const stage = viewer.querySelector(".viewer-stage");
  stage.addEventListener("touchstart", (ev) => {
    touchX = ev.touches.length === 1 ? ev.touches[0].clientX : null;
  }, { passive: true });
  stage.addEventListener("touchend", (ev) => {
    if (touchX == null) return;
    const dx = ev.changedTouches[0].clientX - touchX;
    touchX = null;
    if (Math.abs(dx) > 50) step(dx < 0 ? 1 : -1);
  });

  // Direct link: /#<id>
  async function openFromHash() {
    const id = location.hash.slice(1);
    if (!/^[a-z0-9]{12,32}$/.test(id)) return;
    const i = state.items.findIndex((s) => s.id === id);
    if (i >= 0) { openViewer(i); return; }
    try {
      const s = await getJSON("/screenshots/" + id);
      state.current = -1;
      standalone = s;
      showItem(s);
    } catch (_) {
      history.replaceState(null, "", location.pathname + location.search);
    }
  }

  window.addEventListener("hashchange", () => {
    const s = currentItem();
    if (!location.hash && !viewer.hidden) closeViewer();
    else if (!s || location.hash !== "#" + s.id) openFromHash();
  });

  // --- start ----------------------------------------------------------------------

  loadPlayers();
  reset();
  openFromHash();
})();
