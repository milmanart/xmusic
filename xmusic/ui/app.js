/* ---------- language: the one picked in Settings, else Windows' (the table lives in xmusic/i18n.py) ---------- */
let I18N = { lang: "ru", system: "ru", en: {} };
function tr(text, vars) {
  let out = I18N.lang === "en" ? (I18N.en[text] ?? text) : text;
  if (vars) out = out.replace(/\{(\w+)\}/g, (m, k) => (k in vars ? String(vars[k]) : m));
  return out;
}
function translateStatic(root) {
  if (I18N.lang === "ru") return;
  const walk = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  for (let n = walk.nextNode(); n; n = walk.nextNode()) {
    const raw = n.nodeValue.trim();
    if (raw && /[А-Яа-яЁё]/.test(raw)) n.nodeValue = n.nodeValue.replace(raw, tr(raw));
  }
  for (const el of root.querySelectorAll("[title],[aria-label],[placeholder]"))
    for (const a of ["title", "aria-label", "placeholder"]) {
      const v = el.getAttribute(a);
      if (v && /[А-Яа-яЁё]/.test(v)) el.setAttribute(a, tr(v));
    }
}

"use strict";
/* xMusic UI. Text from YouTube only ever goes through textContent; nothing builds HTML from strings. */

const $ = (s, r = document) => r.querySelector(s);
const api = () => window.pywebview.api;
const SVGNS = "http://www.w3.org/2000/svg";
const reduceMotion = matchMedia("(prefers-reduced-motion: reduce)");

function h(tag, props, ...kids) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(props || {})) {
    if (v == null || v === false) continue;
    if (k === "class") el.className = v;
    else if (k === "style") Object.assign(el.style, v);
    else if (k === "text") el.textContent = v;
    else if (k.startsWith("on")) el.addEventListener(k.slice(2), v);
    else el.setAttribute(k, v === true ? "" : v);
  }
  for (const kid of kids.flat(Infinity)) {
    if (kid == null || kid === false) continue;
    el.append(kid.nodeType ? kid : document.createTextNode(String(kid)));
  }
  return el;
}
function icon(id) {
  const s = document.createElementNS(SVGNS, "svg");
  const u = document.createElementNS(SVGNS, "use");
  u.setAttribute("href", "#i-" + id);
  s.append(u);
  return s;
}
function art(url) {
  if (!url || !/^https:\/\//.test(url)) return {};
  return { backgroundImage: `url("${String(url).replace(/["\\\n\r]/g, "")}")` };
}
function fmt(t) {
  if (!isFinite(t) || t < 0) t = 0;
  t = Math.floor(t);
  const h = Math.floor(t / 3600), m = Math.floor((t % 3600) / 60), s = t % 60;
  return (h ? h + ":" + String(m).padStart(2, "0") : m) + ":" + String(s).padStart(2, "0");
}
/* ---------- liquid indicators (springs that stretch on the way, DESIGN §6) ---------- */
const SPRING = getComputedStyle(document.documentElement).getPropertyValue("--spring-lively").trim() || "ease-out";
function moveDrop(drop, y, animate) {
  const from = drop._y ?? y;
  drop._y = y;
  if (!animate || reduceMotion.matches || from === y) { drop.style.transform = `translateY(${y}px)`; return; }
  const mid = (from + y) / 2;
  drop.animate([
    { transform: `translateY(${from}px) scale(1, 1)` },
    { transform: `translateY(${mid}px) scale(.88, 1.35)`, offset: .4 },
    { transform: `translateY(${y}px) scale(1, 1)` },
  ], { duration: 560, easing: SPRING, fill: "forwards" });
  drop.style.transform = `translateY(${y}px)`;
}
function movePill(seg, animate) {
  const pill = seg.querySelector(".segment-pill");
  const sel = seg.querySelector("button.sel");
  if (!pill || !sel) return;
  const x = sel.offsetLeft - 4, w = sel.offsetWidth;
  const from = pill._x ?? x, fw = pill._w ?? w;
  pill._x = x; pill._w = w;
  pill.style.width = w + "px";
  pill.style.transform = `translateX(${x}px)`;
  if (!animate || reduceMotion.matches || (from === x && fw === w)) return;
  const left = Math.min(from, x), right = Math.max(from + fw, x + w);
  pill.animate([
    { transform: `translateX(${from}px)`, width: fw + "px" },
    { transform: `translateX(${left + (right - left) * .08}px)`, width: (right - left) * .84 + "px", offset: .42 },
    { transform: `translateX(${x}px)`, width: w + "px" },
  ], { duration: 560, easing: SPRING });
}
function segment(options, value, onChange) {
  const seg = h("div", { class: "segment", role: "group" }, h("span", { class: "segment-pill" }));
  for (const [v, label] of options) {
    seg.append(h("button", { class: v === value ? "sel" : "", "data-v": v, onclick: () => {
      seg.querySelectorAll("button").forEach(b => b.classList.toggle("sel", b.dataset.v === String(v)));
      movePill(seg, true);
      onChange(v);
    } }, label));
  }
  requestAnimationFrame(() => movePill(seg, false));
  return seg;
}
function selectSeg(seg, v) {
  seg.querySelectorAll("button").forEach(b => b.classList.toggle("sel", b.dataset.v === String(v)));
  movePill(seg, true);
}
function switchEl(checked, onChange) {
  const input = h("input", { type: "checkbox", onchange: e => onChange(e.target.checked) });
  input.checked = !!checked;
  return h("label", { class: "switch" }, input, h("span", { class: "tr" }), h("span", { class: "th" }));
}

/* ---------- toasts ---------- */
const seenToasts = new Set();
function toast(text, kind = "info") {
  const el = h("div", { class: "toast " + kind, text });
  $("#toasts").append(el);
  let hovered = false, timer;
  const hide = () => { if (hovered) { timer = setTimeout(hide, 1500); return; } el.classList.add("out"); setTimeout(() => el.remove(), 240); };
  el.addEventListener("mouseenter", () => hovered = true);
  el.addEventListener("mouseleave", () => hovered = false);
  timer = setTimeout(hide, Math.min(9000, 4000 + text.length * 40));
}

/* ---------- popovers: the quality card and the «Копировать» menu (one at a time) ---------- */
let popover = null;
function closePopover() {
  if (!popover) return;
  const p = popover;
  popover = null;
  if (p.onClose) p.onClose();
  p.el.classList.add("out");
  setTimeout(() => p.el.remove(), 160);
}
/* place: {anchor: element} above it (the player is at the bottom), or {x, y} at the pointer */
function openPopover(el, place, onClose) {
  closeNpHover();
  closePopover();
  el.classList.add("popover");
  document.body.append(el);
  const r = { width: el.offsetWidth, height: el.offsetHeight }, pad = 10, W = innerWidth, H = innerHeight;  // not the rect: the pop-in scale is on
  let x, y;
  if (place.anchor) {
    const a = place.anchor.getBoundingClientRect();
    x = a.left + a.width / 2 - r.width / 2;
    y = a.top - r.height - 10;
    if (y < pad) y = a.bottom + 10;
    el.style.transformOrigin = `${Math.round(a.left + a.width / 2 - Math.max(pad, Math.min(x, W - r.width - pad)))}px 100%`;
  } else {
    x = place.x; y = place.y;
    if (x + r.width > W - pad) x = place.x - r.width;
    if (y + r.height > H - pad) y = place.y - r.height;
    el.style.transformOrigin = "0 0";
  }
  el.style.left = Math.max(pad, Math.min(x, W - r.width - pad)) + "px";
  el.style.top = Math.max(pad, Math.min(y, H - r.height - pad)) + "px";
  popover = { el, onClose };
}
document.addEventListener("pointerdown", e => { if (popover && !popover.el.contains(e.target) && !e.target.closest("#npBadge") && !e.target.closest("#devicesBtn,#queueBtn")) closePopover(); }, true);
document.addEventListener("keydown", e => { if (e.key === "Escape") closePopover(); });
window.addEventListener("blur", closePopover);
window.addEventListener("resize", closePopover);
document.addEventListener("scroll", e => { if (popover && !popover.el.contains(e.target)) closePopover(); }, true);

/* right click on a song or artist name → «Копировать» */
const COPYABLE = ".np-title, .np-artist, .trow .title, .trow .sub, .hero h1, .tile .t, .tile .s, .artist-link";
document.addEventListener("contextmenu", e => {
  e.preventDefault();
  const el = e.target.closest(COPYABLE);
  const text = el && el.textContent.trim();
  if (!text) { closePopover(); return; }
  const menu = h("div", { class: "menu glass strong", role: "menu" },
    h("button", { class: "menu-item", role: "menuitem", onclick: async () => {
      closePopover();
      const r = await api().copy_text(text);
      toast(r && r.ok ? tr("Скопировано: {x}", { x: text.length > 60 ? text.slice(0, 57) + "…" : text }) : tr("Не удалось скопировать"), r && r.ok ? "info" : "error");
    } }, icon("copy"), tr("Копировать")));
  openPopover(menu, { x: e.clientX, y: e.clientY });
  menu.querySelector("button").focus({ preventScroll: true });
});

/* artist names that open the artist's page */
function openArtist(id, name) {
  closePopover();
  go("artist", { id: id || "", name: name || "", from: railOf(route) });
}
function artistLinks(t, allowPreview = false) {
  const names = t.artists && t.artists.length ? t.artists : (t.artist ? [t.artist] : []);
  const ids = t.artistIds || [];
  const out = [];
  names.forEach((name, i) => {
    if (i) out.push(", ");
    const show = e => showArtistPreview(e.currentTarget, ids[i], name);
    out.push(h("span", { class: "artist-link", role: "link", tabindex: 0,
      onpointerenter: allowPreview ? show : null, onfocus: allowPreview ? show : null,
      onpointerleave: allowPreview ? hideArtistPreview : null, onblur: allowPreview ? hideArtistPreview : null,
      onclick: e => { e.stopPropagation(); openArtist(ids[i], name); },
      onkeydown: e => { if (e.key === "Enter") { e.stopPropagation(); openArtist(ids[i], name); } } }, name));
  });
  return out;
}

/* ---------- navigation ---------- */
let route = { page: "home", arg: null };
const pageCache = {};
function railOf(r) {
  if (r.page === "track") return railOf(r.arg.back);
  return r.page === "collection" || r.page === "artist" ? (r.arg && r.arg.from) || "library" : r.page;
}
function go(page, arg = null) {
  closePopover();
  closeNpHover();
  closeArtistPreview();
  route = { page, arg };
  const rail = $("#rail");
  const railPage = railOf(route);
  rail.querySelectorAll(".rail-item").forEach(b => b.classList.toggle("active", b.dataset.page === railPage));
  const active = rail.querySelector(".rail-item.active");
  if (active) moveDrop($("#railDrop"), active.offsetTop, true);
  render();
}
function render() {
  trackView?.media.stop();
  trackView?.lyrics.dispose();
  trackView = null;
  homeObserver?.disconnect();
  const stage = $("#stage");
  const root = h("div", { class: "page" });
  stage.replaceChildren(root);
  stage.scrollTop = 0;
  ({ home: pageHome, search: pageSearch, library: pageLibrary, queue: pageQueue, settings: pageSettings,
     collection: pageCollection, artist: pageArtist, track: pageTrack })[route.page](root, route.arg);
}
function isCurrent(root) { return root.isConnected; }
function errorCard(msg) {
  return h("div", { class: "empty glass card" }, h("div", { class: "big", text: tr("Не получилось") }), h("div", { class: "muted", text: msg }));
}
function skeletonRows(n = 6) {
  return h("div", { class: "tracks glass" }, Array.from({ length: n }, () => h("div", { class: "skeleton", style: { height: "52px", margin: "6px" } })));
}

/* ---------- tracks & tiles ---------- */
/* hover pre-fetch: after a short rest of the pointer, the stream address is fetched, so a click plays at once */
let warmTimer = null;
function warmSoon(vid) { clearTimeout(warmTimer); if (vid) warmTimer = setTimeout(() => api().warm(vid), 150); }
function warmCancel() { clearTimeout(warmTimer); }
function trackRow(t, i, list, ctx, opts = {}) {
  const liked = t.like === "LIKE";
  const acts = h("div", { class: "acts" },
    h("button", { class: "icon-btn small", title: tr("Слушать следующим"), onclick: e => { e.stopPropagation(); api().play_next(t); } }, icon("next-up")),
    h("button", { class: "icon-btn small", title: tr("Добавить в очередь"), onclick: e => { e.stopPropagation(); api().enqueue(t); } }, icon("add")),
    opts.remove != null
      ? h("button", { class: "icon-btn small", title: tr("Убрать из очереди"), onclick: e => { e.stopPropagation(); api().remove(opts.remove); } }, icon("close"))
      : signedIn ? likeButton(t) : null,
  );
  return h("div", { class: "trow" + (opts.current ? " current" : ""), tabindex: 0, "data-vid": t.videoId,
    onmouseenter: () => warmSoon(t.videoId), onmouseleave: warmCancel,
    onclick: () => opts.onclick ? opts.onclick() : api().play(list, i, ctx),
    onkeydown: e => { if (e.key === "Enter") e.currentTarget.click(); } },
    h("div", { class: "n", text: String(i + 1) }),
    h("div", { class: "thumb", style: art(t.thumb) }),
    h("div", { style: { minWidth: 0 } }, h("div", { class: "title", text: t.title }), h("div", { class: "sub" }, artistLinks(t))),
    h("div", { class: "album", text: t.album || "" }),
    h("div", { class: "dur", text: t.duration ? fmt(t.duration) : "" }),
    acts,
  );
}
function likeButton(t) {
  const btn = h("button", { class: "icon-btn small" });
  const paint = () => {
    const on = t.like === "LIKE";
    btn.classList.toggle("on", on);
    btn.title = on ? tr("Убрать из понравившихся") : tr("Нравится");
    btn.replaceChildren(icon(on ? "heart" : "heart-o"));
  };
  btn.onclick = async e => {
    e.stopPropagation();
    const on = t.like !== "LIKE";
    const r = await api().like(t.videoId, on);
    if (r && r.error) { toast(r.error, "error"); return; }
    t.like = on ? "LIKE" : "INDIFFERENT";
    paint();
  };
  paint();
  return btn;
}
function trackList(tracks, ctx) {
  const cur = state && state.track ? state.track.videoId : null;
  return h("div", { class: "tracks glass" }, tracks.map((t, i) => trackRow(t, i, tracks, ctx, { current: t.videoId === cur })));
}
function tile(item, from) {
  const external = item.kind === "profile" ? "https://music.youtube.com/channel/" + encodeURIComponent(item.id)
    : item.kind === "podcast" ? "https://music.youtube.com/browse/" + encodeURIComponent(item.id)
    : item.kind === "upload" ? "https://music.youtube.com/watch?v=" + encodeURIComponent(item.videoId) : "";
  const isSong = item.kind === "song" || (!item.kind && item.videoId);
  const artwork = h("div", { class: "art", style: art(item.art || item.thumb) });
  const title = h("div", { class: "t", text: item.title });
  if (isSong) {
    artwork.append(h("span", { class: "play-overlay", "aria-hidden": "true" }, icon("play")));
    return h("div", { class: "tile glass lift" + (item.wide ? " video-tile" : "") },
      h("button", { class: "tile-play", title: item.title, onclick: () => api().play([item]),
        onmouseenter: () => warmSoon(item.videoId), onmouseleave: warmCancel }, artwork, title),
      h("div", { class: "s" }, artistLinks(item)));
  }
  const open = () => external ? api().open_link(external) : item.kind === "artist" ? go("artist", { id: item.id, name: item.title, from })
    : go("collection", { kind: item.kind, id: item.id, title: item.title, subtitle: item.subtitle, art: item.art, from });
  return h("button", { class: "tile glass lift" + (["artist", "profile"].includes(item.kind) ? " artist" : ""), title: item.title, onclick: open },
    artwork, title, h("div", { class: "s", text: item.subtitle || "" }));
}

/* ---------- pages ---------- */
const homeView = { tab: "feed", explore: "", filter: "", topic: "", revision: 0 };
let homeObserver = null;

async function loadCatalog(active, request) {
  for (let delay = 800; active(); delay = Math.min(delay * 2, 8000)) {
    try {
      const result = await request();
      if (result && !result.error) return result;
    } catch (_) { /* Retry while this view is open. */ }
    if (active()) await new Promise(resolve => setTimeout(resolve, delay));
  }
  return null;
}

function homeShelf(title, items, compact = false) {
  if (!items.length) return null;
  const songs = compact ? items.filter(item => item.kind === "song") : [];
  if (songs.length === items.length) {
    const groups = [];
    for (let i = 0; i < songs.length; i += 4) {
      groups.push(h("div", { class: "home-track-group" },
        songs.slice(i, i + 4).map((song, index) => trackRow(song, i + index, songs, null))));
    }
    return h("section", { class: "section" },
      h("div", { class: "home-section-head" }, h("div", { class: "section-title", text: title }),
        h("button", { class: "btn tonal", onclick: () => api().play(songs) }, icon("play"), tr("Слушать всё"))),
      h("div", { class: "row-scroll home-track-scroll" }, groups));
  }
  return h("section", { class: "section" }, title && h("div", { class: "section-title", text: title }),
    h("div", { class: "row-scroll" }, items.map(item => tile(item, "home"))));
}

function homeChips(items, selected, title, pick, twoRows = false) {
  if (!items.length) return null;
  const group = h("div", { class: "home-chips" + (twoRows ? " two-rows" : ""), role: "group", "aria-label": title },
    items.map(item => h("button", { class: "home-chip", "aria-pressed": String(item.params === selected),
      text: item.title, onclick: () => pick(item.params) })));
  requestAnimationFrame(() => {
    const picked = group.querySelector('[aria-pressed="true"]');
    if (!picked || !group.isConnected) return;
    const visible = group.getBoundingClientRect();
    const target = picked.getBoundingClientRect();
    if (target.right > visible.right) group.scrollLeft += target.right - visible.right + 8;
  });
  return group;
}

async function pageHome(root) {
  homeObserver?.disconnect();
  const revision = ++homeView.revision;
  const active = () => isCurrent(root) && homeView.revision === revision;
  const cache = pageCache.home ||= { feeds: new Map(), topics: new Map(), explore: new Map() };
  const filter = homeView.filter;
  const topic = homeView.topic;
  const guest = !signedIn;
  const keyFor = (params, publicFeed) => (publicFeed ? "guest:" : "account:") + params;
  const reOpen = () => {
    $("#stage").scrollTo({ top: 0, behavior: "instant" });
    pageHome(root);
  };
  const actions = h("div", { class: "home-actions" }, segment(
    [["feed", tr("Для вас")], ["explore", tr("Навигатор")]], homeView.tab,
    tab => { if (homeView.tab !== tab) { homeView.tab = tab; reOpen(); } }));
  const box = h("div", { class: "home-content" }, skeletonRows(4));
  root.replaceChildren(h("div", { class: "page-title", text: tr("Главная") }), actions, box);

  const getFeed = async (params, publicFeed) => {
    const key = keyFor(params, publicFeed);
    const cached = cache.feeds.get(key);
    if (cached) return cached;
    const data = await loadCatalog(active, () => api().home(params, "", publicFeed));
    if (data && active()) cache.feeds.set(key, data);
    return data;
  };

  if (homeView.tab === "explore") {
    const view = homeView.explore;
    const options = [["releases", "Новинки", "library"], ["charts", "Чарты", "queue"], ["moods", "Настроения и жанры", "focus"]];
    const nav = h("div", { class: "explore-nav", "aria-label": tr("Навигатор") },
      options.map(([id, label, glyph]) => h("button", {
        class: "explore-card glass lift", "aria-pressed": String(view === id),
        onclick: () => { homeView.explore = view === id ? "" : id; homeView.topic = ""; reOpen(); },
      }, icon(glyph), h("b", { text: tr(label) }))));
    const body = h("div", {}, skeletonRows(4));
    box.replaceChildren(nav, body);
    const result = cache.explore.get(view) || await loadCatalog(active, () => api().explore(view));
    if (!active() || !result) return;
    cache.explore.set(view, result);
    const parts = result.sections.map(shelf => homeShelf(shelf.title || (view === "releases" ? tr("Новые альбомы и синглы") : ""),
      shelf.items, shelf.compact)).filter(Boolean);
    const topicBox = h("div");
    for (const group of result.groups) {
      parts.push(h("section", { class: "section" },
        group.title && h("div", { class: "section-title", text: group.title }),
        homeChips(group.topics, topic, tr("Настроения и жанры"), params => {
          homeView.topic = params === topic ? "" : params;
          pageHome(root);
        }, true), group.topics.some(x => x.params === topic) ? topicBox : null));
    }
    body.replaceChildren(...parts);
    if (topic) {
      const cached = cache.topics.get(topic);
      if (!cached) topicBox.append(skeletonRows(2));
      const shelves = cached || await loadCatalog(active, () => api().mood_playlists(topic));
      if (!active() || !shelves) return;
      cache.topics.set(topic, shelves);
      topicBox.replaceChildren(...shelves.map(shelf => homeShelf(shelf.title, shelf.items, shelf.compact)).filter(Boolean));
    }
    return;
  }

  const data = await getFeed(filter, guest);
  if (!active() || !data) return;
  const filters = data.filters.length ? data.filters : cache.feeds.get(keyFor("", guest))?.filters || [];
  const controls = homeChips([{ params: "", title: tr("Все") }, ...filters], filter,
    tr("Фильтры рекомендаций"), params => {
      if (params !== filter) {
        homeView.filter = params;
        reOpen();
      }
    });
  const list = h("div", { class: "home-shelves" });
  box.replaceChildren(...(filters.length ? [controls, list] : [list]));
  const seen = new Set();
  const append = sections => {
    let count = 0;
    for (const section of sections) {
      const signature = JSON.stringify([section.title, section.items.map(item => [item.kind, item.id || item.videoId])]);
      if (seen.has(signature)) continue;
      seen.add(signature);
      const row = homeShelf(section.title, section.items, section.compact);
      if (row) { list.append(row); count++; }
    }
    return count;
  };
  append(data.sections);

  const sentinel = h("div", { class: "home-more" });
  const visited = new Set();
  const observeNext = () => {
    if (!data.next || visited.has(data.next)) { sentinel.remove(); return; }
    list.after(sentinel);
    const observer = new IntersectionObserver(async entries => {
      if (!entries.some(entry => entry.isIntersecting)) return;
      observer.disconnect();
      const token = data.next;
      visited.add(token);
      const extra = await loadCatalog(active, () => api().home(filter, token, guest));
      if (!active() || !extra) return;
      append(extra.sections);
      data.sections.push(...extra.sections);
      data.next = extra.next !== token ? extra.next : null;
      observeNext();
    }, { root: $("#stage"), rootMargin: "160px 0px" });
    homeObserver = observer;
    observer.observe(sentinel);
  };
  observeNext();
}

const searchState = { q: "", result: null };
async function pageSearch(root) {
  root.append(h("div", { class: "page-title", text: tr("Поиск") }));
  const input = h("input", { class: "field", placeholder: tr("Песни, альбомы, исполнители"), value: searchState.q, autofocus: true });
  const results = h("div");
  const run = async () => {
    const q = input.value.trim();
    if (!q) return;
    searchState.q = q;
    results.replaceChildren(skeletonRows(8));
    const r = await api().search(q);
    if (!isCurrent(root)) return;
    if (r.error) { results.replaceChildren(errorCard(r.error)); return; }
    searchState.result = r;
    showResults(r);
  };
  const showResults = r => {
    const parts = [];
    if (r.songs.length) parts.push(h("section", { class: "section" }, h("div", { class: "section-title", text: tr("Песни") }), trackList(r.songs, "search")));
    if (r.albums.length) parts.push(h("section", { class: "section" }, h("div", { class: "section-title", text: tr("Альбомы") }), h("div", { class: "row-scroll" }, r.albums.map(a => tile(a, "search")))));
    if (r.playlists.length) parts.push(h("section", { class: "section" }, h("div", { class: "section-title", text: tr("Плейлисты") }), h("div", { class: "row-scroll" }, r.playlists.map(p => tile(p, "search")))));
    results.replaceChildren(...(parts.length ? parts : [h("div", { class: "empty glass card" }, h("div", { class: "big", text: tr("Ничего не нашлось") }))]));
  };
  input.addEventListener("keydown", e => { if (e.key === "Enter") run(); });
  root.append(h("div", { class: "search-box" }, icon("search"), input), results);
  if (searchState.result) showResults(searchState.result);
  setTimeout(() => input.focus(), 30);
}

const libraryView = { tab: "", category: "", order: "", revision: 0 };
async function pageLibrary(root) {
  const revision = ++libraryView.revision;
  const active = () => isCurrent(root) && revision === libraryView.revision;
  root.replaceChildren(h("div", { class: "page-title", text: tr("Библиотека") }));
  if (!signedIn) {
    root.append(h("div", { class: "empty glass card" },
      h("div", { class: "big", text: tr("Ваша музыка — после входа") }),
      h("button", { class: "btn primary", onclick: beginLogin }, icon("user"), tr("Войти через Google"))));
    return;
  }
  const { tab, category, order } = libraryView;
  const show = patch => { Object.assign(libraryView, patch); pageLibrary(root); };
  root.append(h("div", { class: "home-actions" }, segment(
    [["", tr("Библиотека")], ["downloads", tr("Скачанное")], ["uploads", tr("Загруженное")]], tab,
    value => show({ tab: value }))));
  if (tab === "downloads") {
    root.append(h("div", { class: "empty glass card" },
      h("div", { class: "big", text: tr("Скачанные треки YouTube Music хранятся на устройстве") }),
      h("button", { class: "btn tonal", onclick: () => api().open_link("https://music.youtube.com/library") }, tr("Открыть YouTube Music"))));
    return;
  }
  const choices = [["", "Все"], ["playlists", "Плейлисты"], ["songs", "Песни"], ["albums", "Альбомы"],
    ["artists", "Исполнители"], ["profiles", "Профили"], ["podcasts", "Подкасты"]];
  const sort = h("select", { class: "home-chip library-sort", "aria-label": tr("Сортировка библиотеки"),
    onchange: event => show({ order: event.target.value }) },
    [["", "Недавние действия"], ["recently_added", "Недавно добавленные"], ["a_to_z", "По алфавиту"],
      ["z_to_a", "В обратном порядке"]].map(([value, label]) => h("option", { value, text: tr(label) })));
  sort.value = order;
  const chips = tab ? null : homeChips(choices.map(([params, title]) => ({ params, title: tr(title) })), category,
    tr("Фильтры библиотеки"), value => show({ category: value }));
  root.append(h("div", { class: "library-actions" }, chips, sort));
  const box = h("div", {}, skeletonRows(4));
  root.append(box);
  const key = tab || category;
  const data = await loadCatalog(active, () => api().library(key, order));
  if (!active() || !data) return;
  const seen = new Set();
  const items = [];
  const add = incoming => {
    for (const item of incoming) {
      const id = item.kind + ":" + (item.id || item.videoId);
      if (!seen.has(id)) { seen.add(id); items.push(item); }
    }
  };
  const liked = h("button", { class: "tile glass lift", onclick: () => go("collection", { kind: "liked", from: "library" }) },
    h("div", { class: "art liked-art" }, icon("heart")), h("div", { class: "t", text: tr("Понравившиеся") }),
    h("div", { class: "s", text: tr("Автоплейлист") }));
  let token = data.next;
  const renderItems = () => {
    const cards = items.filter(item => item.kind !== "playlist" || item.id !== "LM");
    if (order === "a_to_z" || order === "z_to_a") {
      const direction = order === "a_to_z" ? 1 : -1;
      cards.sort((left, right) => direction * left.title.localeCompare(right.title));
    }
    const display = key === "songs" && cards.length ? trackList(cards)
      : h("div", { class: "grid-tiles" }, !key || key === "playlists" ? liked : null, cards.map(item => tile(item, "library")));
    const more = token ? h("button", { class: "btn tonal catalog-more", text: tr("Показать ещё"), onclick: async event => {
      event.currentTarget.disabled = true;
      const next = await loadCatalog(active, () => api().library(key, order, token));
      if (active() && next) { add(next.items); token = next.next; renderItems(); }
    } }) : null;
    box.replaceChildren(display, more || h("div"));
    if (key && key !== "playlists" && !cards.length && !token) {
      box.replaceChildren(h("div", { class: "empty glass card", text: tr("Пока пусто") }));
    }
  };
  add(data.items);
  renderItems();
}

async function pageCollection(root, arg) {
  const box = h("div", {}, skeletonRows(8));
  root.append(box);
  const data = arg.kind === "liked" ? await api().liked() : arg.kind === "album" ? await api().album(arg.id) : await api().playlist(arg.id);
  if (!isCurrent(root)) return;
  if (data.error) { box.replaceChildren(errorCard(data.error)); return; }
  const ctx = (arg.kind || "playlist") + ":" + (arg.id || "liked");
  const shuffle = () => { const a = data.tracks.slice(); for (let i = a.length - 1; i > 0; i--) { const j = Math.floor(Math.random() * (i + 1)); [a[i], a[j]] = [a[j], a[i]]; } api().play(a, 0, ctx); };
  box.replaceChildren(
    h("div", { class: "hero" },
      arg.kind === "liked" ? h("div", { class: "art liked-art" }, icon("heart")) : h("div", { class: "art", style: art(data.art || arg.art) }),
      h("div", { style: { minWidth: 0 } },
        h("div", { class: "kind", text: arg.kind === "album" ? tr("Альбом") : tr("Плейлист") }),
        h("h1", { text: data.title || arg.title }),
        h("div", { class: "muted", text: [data.subtitle || arg.subtitle, tr("{n} треков", { n: data.tracks.length })].filter(Boolean).join(" · ") }),
        h("div", { class: "actions" },
          h("button", { class: "btn primary", disabled: !data.tracks.length, onclick: () => api().play(data.tracks, 0, ctx) }, icon("play"), tr("Слушать")),
          h("button", { class: "btn tonal", disabled: data.tracks.length < 2, onclick: shuffle }, icon("shuffle"), tr("Перемешать"))))),
    data.tracks.length ? trackList(data.tracks, ctx) : h("div", { class: "empty glass card", text: tr("Здесь пока пусто") }));
}

async function pageArtist(root, arg) {
  const box = h("div", {}, h("div", { class: "hero" }, h("div", { class: "art round skeleton" }),
    h("div", {}, h("div", { class: "kind", text: tr("Исполнитель") }), h("h1", { text: arg.name || "" }))), skeletonRows(5));
  root.append(box);
  const data = await api().artist(arg.id || "", arg.name || "");
  if (!isCurrent(root)) return;
  if (data.error) { box.replaceChildren(errorCard(data.error)); return; }
  const ctx = "artist:" + data.id;
  const shuffle = () => { const a = data.tracks.slice(); for (let i = a.length - 1; i > 0; i--) { const j = Math.floor(Math.random() * (i + 1)); [a[i], a[j]] = [a[j], a[i]]; } api().play(a, 0, ctx); };
  const from = railOf(route);
  const shelf = (title, items) => items && items.length
    ? h("section", { class: "section" }, h("div", { class: "section-title", text: title }), h("div", { class: "row-scroll" }, items.map(it => tile(it, from))))
    : null;
  const about = data.description ? h("div", { class: "artist-about muted", title: data.description, text: data.description }) : null;
  box.replaceChildren(
    h("div", { class: "hero" },
      h("div", { class: "art round", style: art(data.art) }),
      h("div", { style: { minWidth: 0 } },
        h("div", { class: "kind", text: tr("Исполнитель") }),
        h("h1", { text: data.title }),
        data.subtitle ? h("div", { class: "muted", text: data.subtitle }) : null,
        h("div", { class: "actions" },
          h("button", { class: "btn primary", disabled: !data.tracks.length, onclick: () => api().play(data.tracks, 0, ctx) }, icon("play"), tr("Слушать")),
          h("button", { class: "btn tonal", disabled: data.tracks.length < 2, onclick: shuffle }, icon("shuffle"), tr("Перемешать"))))),
    about,
    data.tracks.length ? h("section", { class: "section" },
      h("div", { class: "section-head" }, h("div", { class: "section-title", text: tr("Популярные треки") }),
        data.allSongs ? h("button", { class: "btn text", onclick: () => go("collection", { kind: "playlist", id: data.allSongs, from }) }, tr("Все песни")) : null),
      trackList(data.tracks, ctx)) : null,
    shelf(tr("Альбомы"), data.albums),
    shelf(tr("Синглы и EP"), data.singles),
    shelf(tr("Похожие исполнители"), data.related));
}

let queuePanel = null;
function openQueuePanel() {
  if (queuePanel) { closePopover(); return; }
  const btn = $("#queueBtn");
  const box = h("div", { class: "queue-panel-list" }, skeletonRows(3));
  const card = h("section", { class: "queue-panel glass strong", role: "dialog", "aria-label": tr("Очередь") },
    h("div", { class: "section-title", text: tr("Очередь") }), box);
  openPopover(card, { anchor: btn }, () => {
    queuePanel = null;
    btn.setAttribute("aria-expanded", "false");
  });
  queuePanel = box;
  btn.setAttribute("aria-expanded", "true");
  renderQueue(box, () => queuePanel === box);
}

async function pageQueue(root) {
  const box = h("div");
  root.append(h("div", { class: "page-title", text: tr("Очередь") }), box);
  await renderQueue(box, () => isCurrent(root));
}

async function renderQueue(box, active) {
  const q = await api().queue();
  if (!active()) return;
  if (!q.tracks.length) {
    box.replaceChildren(h("div", { class: "empty glass card" }, h("div", { class: "big", text: tr("Очередь пуста") }),
      h("div", { class: "muted", text: tr("Включите песню — дальше подтянется радио по ней, как в YouTube Music.") })));
    return;
  }
  const rows = q.tracks.map((t, i) => {
    if (i < q.index) return null;
    return trackRow(t, i, q.tracks, q.context, { current: i === q.index, remove: i === q.index ? null : i, onclick: () => api().jump(i) });
  }).filter(Boolean);
  box.replaceChildren(h("div", { class: "section-title", text: tr("Сейчас и далее") }), h("div", { class: "tracks glass" }, rows));
}

/* ---------- settings ---------- */
async function pageSettings(root) {
  root.append(h("div", { class: "page-title", text: tr("Настройки") }));
  const [s, acc] = await Promise.all([api().settings(), api().account()]);
  if (!isCurrent(root)) return;
  settingsCache = s;
  const save = async values => { settingsCache = await api().save_settings(values); applyTheme(); return settingsCache; };
  const row = (title, sub, control) => h("div", { class: "set-row" }, h("div", { class: "lbl" }, h("b", { text: title }), sub ? h("span", { text: sub }) : null), control);

  const account = accountCard(acc, row, !!(route.arg && route.arg.login));

  const qInfo = {
    auto: tr("Подстраивается под интернет: на быстром — максимум, при медленном или затыках — легче, чтобы не прерывалось."),
    high: tr("Максимум, что YouTube отдаёт вашему аккаунту."),
    low: tr("Экономит трафик. В режиме фокуса звук из такого потока заметно проще."),
  };
  const qNote = h("div", { class: "status-line", text: qInfo[s.audio_quality] || "" });
  const dev = h("select", { class: "field", style: { maxWidth: "360px" } }, h("option", { value: "", text: tr("Системное по умолчанию") }),
    s.devices.map(d => h("option", { value: d, text: d })));
  dev.value = s.output_device || "";
  dev.addEventListener("change", () => save({ output_device: dev.value }));
  const quality = h("div", { class: "card glass" }, h("h2", { text: tr("Звук") }),
    row(tr("Поток"), tr("Новое качество включится со следующего трека"),
      segment([["auto", tr("Авто")], ["high", tr("Высокое")], ["low", tr("Экономия")]], s.audio_quality,
        async v => { qNote.textContent = qInfo[v]; await save({ audio_quality: v }); })),
    qNote,
    h("div", { class: "status-line", id: "streamStatus" }),
    row(tr("Устройство вывода"), null, dev));

  const eqCard = equalizerCard(s, save);

  const presetInfo = {
    light: tr("Окна без перекрытия. Самая низкая нагрузка, подойдёт слабому железу и процессору."),
    balanced: tr("Перекрывающиеся окна без швов и денойз модели. Чистый фон без «эха», нагрузка ~1/3 видеокарты на 15–20 с за трек."),
    max: tr("Вчетверо перекрытые окна и денойз. Максимально чистый фоновый звук, вдвое тяжелее «Баланса»."),
  };
  const presetNote = h("div", { class: "status-line", text: presetInfo[s.quality] });
  const inst = h("div", { class: "card glass" }, h("h2", { text: tr("Режим фокуса") }),
    row(tr("Качество"), null, segment(Object.entries(s.presets), s.quality, async v => { presetNote.textContent = presetInfo[v]; await save({ quality: v }); })),
    presetNote,
    row(tr("Где считать"), tr("DirectML работает на видеокартах NVIDIA, AMD и Intel"), segment([["auto", tr("Авто")], ["gpu", tr("Видеокарта")], ["cpu", tr("Процессор")]], s.device, v => save({ device: v }))),
    row(tr("Щадящий режим"), tr("Фоновая подготовка следующего трека идёт неспешно и уступает видеокарту играм"), switchEl(s.low_load, v => save({ low_load: v }))),
    h("div", { class: "status-line", text: tr("Убирает вокал в реальном времени, чтобы музыка шла фоном и не отвлекала от дел. Когда «Фокус» выключен, модель ничего не считает, а через несколько минут выгружается из памяти. Весь звук — только в оперативной памяти, на диск ничего не пишется.") }));

  const keys = hotkeysCard(s, save, row);

  const cid = h("input", { class: "field", style: { maxWidth: "260px" }, placeholder: tr("встроенное"), value: s.discord_client_id || "", inputmode: "numeric" });
  cid.addEventListener("change", () => save({ discord_client_id: cid.value.replace(/\D/g, "") }));
  const discordStatus = h("div", { class: "status-line", id: "discordStatus" });
  const discord = h("div", { class: "card glass" }, h("h2", { text: tr("Статус в Discord") }),
    row(tr("Показывать, что я слушаю"), tr("«Слушает YouTube Music»: песня, исполнитель, обложка и полоса времени"), switchEl(s.discord_enabled, v => save({ discord_enabled: v }))),
    row(tr("Отмечать «Фокус»"), tr("Друзья увидят, что вы в режиме фокуса"), switchEl(s.discord_show_instrumental, v => save({ discord_show_instrumental: v }))),
    discordStatus,
    h("details", { class: "more" }, h("summary", { text: tr("Своё приложение Discord (необязательно)") }),
      row("Application ID", tr("Пусто — встроенное приложение xMusic"), cid)));

  // The language is read at start (the YouTube texts too), so a new one asks for a restart instead of mixing two.
  const langTarget = v => (v === "system" ? (I18N.system || I18N.lang) : v);
  const langNote = h("div", { class: "status-line lang-restart", hidden: true },
    h("span", { text: tr("Язык сменится после перезапуска") }),
    h("button", { class: "btn tonal", text: tr("Перезапустить сейчас"), onclick: e => { e.currentTarget.disabled = true; api().restart(); } }));
  const showLangNote = v => { langNote.hidden = langTarget(v) === I18N.lang; };
  const appearance = h("div", { class: "card glass" }, h("h2", { text: tr("Оформление") }),
    row(tr("Тема"), null, segment([["system", tr("Как в Windows")], ["light", tr("Светлая")], ["dark", tr("Тёмная")]], s.theme, v => save({ theme: v }))),
    row(tr("Язык"), tr("По умолчанию — язык Windows"),
      segment([["system", tr("Как в Windows")], ["ru", "Русский"], ["en", "English"]], s.language || "system", async v => { await save({ language: v }); showLangNote(v); })),
    langNote);
  showLangNote(s.language || "system");

  const about = h("div", { class: "card glass" }, h("h2", { text: tr("О программе") }),
    h("div", { class: "muted", text: tr("xMusic {v} — открытый клиент YouTube Music для Windows с режимом фокуса (MDX-Net Inst HQ 4, ONNX). Шрифт Onest (OFL).", { v: s.version || "" }) }));

  const devices = devicesCard(s, save, row);

  const developer = h("div", { class: "card glass" }, h("h2", { text: tr("Режим разработчика") }));
  const diagnostics = h("section", { id: "focusDiagnostics", class: "developer-diagnostics", hidden: !s.developer_mode },
    h("h3", { text: tr("Диагностика Focus") }),
    h("div", { class: "status-line", id: "renderStatus" }),
    h("div", { class: "status-line", id: "renderMemory", hidden: true }));
  const developerLabel = enabled => tr(enabled ? "Выключить дев-мод" : "Включить дев-мод");
  const developerToggle = h("button", { class: "btn tonal", text: developerLabel(s.developer_mode),
    onclick: async () => {
      developerToggle.disabled = true;
      try {
        const updated = await save({ developer_mode: diagnostics.hidden });
        diagnostics.hidden = !updated.developer_mode;
        developerToggle.textContent = developerLabel(updated.developer_mode);
        updateSettingsStatus();
      } catch {
        toast(tr("Не удалось сохранить настройки"), "error");
      } finally {
        developerToggle.disabled = false;
      }
    },
  });
  developer.append(developerToggle, diagnostics);

  // Categories on top, like Главная's «Для вас / Навигатор»: every panel is built once, switching only shows it.
  const panels = {
    general: h("div", { class: "settings", "data-tab": "general" }, account, devices, appearance, discord, about, developer),
    playback: h("div", { class: "settings", "data-tab": "playback" }, quality, eqCard, inst),
    keys: h("div", { class: "settings", "data-tab": "keys" }, keys),
  };
  const arg = route.arg || {};
  let tab = panels[arg.tab] ? arg.tab : arg.login ? "general" : settingsTab;
  const show = (next, animate) => {
    tab = settingsTab = next;
    for (const [k, p] of Object.entries(panels)) p.hidden = k !== next;
    if (animate && !reduceMotion.matches) {
      $("#stage").scrollTo({ top: 0, behavior: "instant" });
      panels[next].animate([{ opacity: 0, transform: "translateY(8px)" }, { opacity: 1, transform: "none" }],
        { duration: 320, easing: SPRING });
    }
  };
  const tabs = h("div", { class: "settings-tabs" }, segment(
    SETTINGS_TABS.map(([k, label]) => [k, tr(label)]), tab, v => { if (v !== tab) show(v, true); }));
  root.append(tabs, ...Object.values(panels));
  show(tab, false);
  updateSettingsStatus();
}

const SETTINGS_TABS = [["general", "Общие"], ["playback", "Воспроизведение"], ["keys", "Горячие клавиши"]];
let settingsTab = "general";

/* Global hotkeys (Win32 RegisterHotKey on the Python side): each action has one combo, a combo has one action. */
const HOTKEY_ACTIONS = [
  ["hotkey_play_pause", "Плей / пауза"],
  ["hotkey_next", "Следующий трек"],
  ["hotkey_prev", "Предыдущий трек"],
  ["hotkey_instrumental", "Фокус: вкл/выкл"],
  ["hotkey_volume_up", "Громче"],
  ["hotkey_volume_down", "Тише"],
];

function hotkeysCard(s, save, row) {
  const card = h("div", { class: "card glass" }, h("h2", { text: tr("Горячие клавиши") }));
  const rows = h("div");
  const draw = () => rows.replaceChildren(...HOTKEY_ACTIONS.map(([name, label]) => {
    const combo = settingsCache[name] || "";
    const taken = combo && (settingsCache.hotkeyFailed || []).includes(combo);
    const btn = h("button", { class: "hotkey" + (combo ? "" : " unset"), text: combo || tr("Не задано") });
    btn.addEventListener("click", () => recordHotkey(btn, combo || tr("Не задано"), async next => {
      const other = HOTKEY_ACTIONS.find(([n]) => n !== name && (settingsCache[n] || "").toLowerCase() === next.toLowerCase());
      if (other) {
        btn.textContent = tr("Уже у «{a}»", { a: tr(other[1]) });
        btn.classList.add("clash");
        setTimeout(() => { btn.classList.remove("clash"); btn.textContent = combo || tr("Не задано"); }, 1800);
        return;
      }
      await save({ [name]: next });
      draw();
    }));
    const clear = h("button", { class: "icon-btn small", title: tr("Сбросить"), "aria-label": tr("Сбросить"),
      onclick: async () => { await save({ [name]: "" }); draw(); } }, icon("close"));
    clear.style.visibility = combo ? "visible" : "hidden";
    return row(tr(label), taken ? tr("Занято другой программой") : null, h("div", { class: "hotkey-ctl" }, btn, clear));
  }));
  draw();
  card.append(rows,
    row(tr("Медиаклавиши"), tr("Пауза, следующий и предыдущий трек с клавиатуры"), switchEl(s.media_keys, v => save({ media_keys: v }))),
    h("div", { class: "status-line", text: tr("Нажмите на поле, затем сочетание с Ctrl, Alt, Shift или Win (F1–F24 можно без них). Esc — отмена. Клавиши работают из любой программы.") }));
  return card;
}

function devicesCard(s, save, row) {
  const card = h("div", { class: "card glass" }, h("h2", { text: tr("Устройства") }));
  const c = (state && state.connect) || {};
  const hostId = c.host ? c.host.device_id : null;
  if (c.linked) {
    const devs = (c.devices || []).filter(d => d.online);
    if (devs.length) {
      const list = h("div", { class: "dev-list" }, devs.map(d => {
        const sub = [d.platform, d.online ? tr("в сети") : tr("не в сети"), d.is_active ? tr("активно") : null,
          d.device_id === hostId ? tr("хост Фокуса") : null,
          d.same_lan_hint && !d.is_active && d.device_id !== c.deviceId ? tr("та же сеть") : null].filter(Boolean).join(" · ");
        return h("div", { class: "dev-row" + (d.is_active ? " active" : "") + (d.online ? "" : " offline") },
          h("span", { class: "dev-dot" + (d.online ? " on" : "") }),
          h("div", { class: "dev-meta" }, h("b", { text: d.name + (d.device_id === c.deviceId ? tr(" (это)") : "") }), h("span", { text: sub })),
          d.online && !d.is_active
            ? h("button", { class: "btn tonal small", onclick: () => api().connect_transfer(d.device_id, true) },
                d.device_id === c.deviceId ? tr("Играть здесь") : tr("Переключить"))
            : null,
          d.device_id !== c.deviceId
            ? h("button", { class: "icon-btn small", title: tr("Отвязать"), onclick: async () => { await api().connect_revoke(d.device_id); render(); } }, icon("close"))
            : null);
      }));
      card.append(list);
    }
  }

  const devName = h("input", { class: "field", style: { maxWidth: "240px" }, placeholder: tr("Имя ПК в сети"), value: s.connect_device_name || "" });
  devName.addEventListener("change", () => save({ connect_device_name: devName.value.trim() }));
  card.append(
    row(tr("Имя устройства"), null, devName),
    // one Focus host per account: switching it on here moves the role from the other device (docs §5)
    row(tr("Хост Фокуса"),
      hostId && hostId !== c.deviceId && c.host.name
        ? tr("Сейчас хост «{name}». Включите здесь, и там он выключится", { name: c.host.name })
        : tr("Считать минус для телефонов в этой Wi-Fi сети. Хост у аккаунта один"),
      switchEl(s.connect_gpu_host, v => save({ connect_gpu_host: v }))),
  );
  return card;
}

/* ---------- account: Google's own sign-in page in a sealed window ---------- */
function beginLogin() { go("settings", { login: true }); }

function accountCard(acc, row, autoStart) {
  const card = h("div", { class: "card glass" }, h("h2", { text: tr("Аккаунт") }));
  const body = h("div");
  card.append(body);

  const showSignedIn = () => {
    const c = (state && state.connect) || {};
    const email = c.profile && c.profile.email ? c.profile.email : "";
    const parts = [
      h("div", { class: "account-row" },
        h("span", { class: "avatar big", style: acc.photo ? art(acc.photo) : {} }, acc.photo ? null : icon("user")),
        h("div", { style: { flex: "1", minWidth: "0" } },
          h("div", { class: "account-name", text: acc.name || tr("Аккаунт Google") }),
          email ? h("div", { class: "muted", style: { fontSize: "13px" }, text: email }) : null),
        h("button", { class: "btn tonal", onclick: async () => { await api().logout(); await refreshAccount(); render(); } }, tr("Выйти"))),
    ];
    if (!c.linked) {
      const linkBtn = h("button", { class: "btn tonal" }, tr("Включить"));
      const note = h("div", { class: "status-line", hidden: true });
      let polling = false;
      const poll = async () => {
        if (polling) return;
        polling = true;
        while (card.isConnected) {
          const g = await api().connect_google_state();
          const waiting = g.state === "waiting";
          linkBtn.disabled = waiting || !g.available;
          note.hidden = !(waiting || g.state === "error");
          note.className = "status-line" + (g.state === "error" ? " err" : "");
          note.textContent = waiting ? tr("Подтвердите вход в Google в браузере…") : tr("Не получилось: ") + (g.error || "");
          if (g.state === "done") { render(); break; }
          if (!waiting) break;
          await new Promise(r => setTimeout(r, 800));
        }
        polling = false;
      };
      linkBtn.onclick = async () => {
        const r = await api().connect_google();
        if (r && r.error) { toast(r.error, "error"); return; }
        poll();
      };
      api().connect_google_state().then(g => {
        if (!g.available) linkBtn.disabled = true;
        if (g.state === "waiting") poll();
      });
      parts.push(row(tr("Синхронизация устройств"), tr("Подтвердите Google-аккаунт, чтобы видеть ваши устройства"), linkBtn), note);
    } else {
      const qrBtn = h("button", { class: "btn tonal", onclick: () => openQrSyncModal() }, tr("Показать QR"));
      parts.push(row(tr("Вход на телефоне по QR"), tr("Передайте сессию YouTube Music на Android без ввода пароля"), qrBtn));
      const delNote = h("div", { class: "status-line", hidden: true });
      const delBtn = h("button", { class: "btn text", onclick: async () => {
        if (!confirm(tr("Удалить данные синхронизации на сервере (очередь, историю и список устройств)? Это нельзя отменить."))) return;
        const r = await api().connect_delete_account();
        if (r && r.error) { toast(r.error, "error"); return; }
        delBtn.disabled = true;
        delNote.hidden = false;
        delNote.textContent = tr("Подтвердите вход в Google в браузере…");
        for (;;) {
          await new Promise(res => setTimeout(res, 800));
          const g = await api().connect_google_state();
          if (g.state === "waiting") continue;
          delBtn.disabled = false;
          if (g.state === "done") { render(); return; }
          delNote.className = "status-line err";
          delNote.textContent = g.error ? tr("Не получилось: ") + g.error : tr("Отменено");
          return;
        }
      } }, tr("Удалить данные синхронизации"));
      parts.push(h("details", { class: "more" },
        h("summary", { text: tr("Данные синхронизации") }),
        h("div", { class: "subsection" },
          h("div", { class: "muted", text: tr("Все данные на сервере синхронизации, на всех устройствах") }),
          h("div", { class: "form-row", style: { marginTop: "8px" } }, delBtn))), delNote);
    }
    body.replaceChildren(...parts);
  };

  const showSignedOut = () => body.replaceChildren(
    row(tr("Войти через Google"), tr("Рекомендации, лайки, плейлисты и синхронизация устройств"),
      h("button", { class: "btn primary", onclick: startLogin }, icon("user"), tr("Войти"))));

  let polling = false;
  async function startLogin() {
    await api().login();
    if (polling) return;
    const status = h("div", { class: "status-line", text: tr("Окно входа Google открыто") });
    body.replaceChildren(h("div", { class: "login-panel" },
      h("div", { class: "big-hint", text: tr("Войдите в окне Google") }),
      h("div", { class: "muted", text: tr("Выберите аккаунт и войдите как обычно. Окно закроется само.") }),
      h("div", { class: "actions" }, h("button", { class: "btn tonal", onclick: () => api().login() }, tr("Показать окно"))),
      status));
    polling = true;
    let seenOpen = false;
    while (polling && card.isConnected) {
      const st = await api().login_state();
      if (st.signedIn) { polling = false; await refreshAccount(); render(); return; }
      if (st.open) seenOpen = true;
      else if (seenOpen) { polling = false; showSignedOut(); return; }
      await new Promise(r => setTimeout(r, 700));
    }
    polling = false;
  }

  if (acc.signedIn) showSignedIn();
  else { showSignedOut(); if (autoStart) startLogin(); }
  return card;
}

/* ---------- equalizer: presets + 10 bands, applied live ---------- */
function equalizerCard(s, save) {
  const eq = s.eq;
  const custom = (s.eq_custom || "").split(",").map(Number);
  let preset = s.eq_preset;
  const gainsOf = p => p === "custom" ? custom : eq.presets[p].gains;
  const sliders = eq.labels.map((lbl, i) => {
    const val = h("span", { class: "eq-val" });
    const input = h("input", { type: "range", min: -eq.max, max: eq.max, step: 0.5, class: "eq-range", "aria-label": lbl + tr(" Гц") });
    input.addEventListener("input", () => {
      custom[i] = +input.value;
      val.textContent = fmtDb(+input.value);
      fill(input);
      if (preset !== "custom") { gainsOf(preset).forEach((g, j) => { if (j !== i) custom[j] = g; }); preset = "custom"; selectSeg(seg, "custom"); }
      queueSave();
    });
    return { el: h("div", { class: "eq-band" }, val, h("div", { class: "eq-slot" }, input), h("span", { class: "eq-lbl", text: lbl })), input, val };
  });
  const fmtDb = v => (v > 0 ? "+" : "") + (Math.round(v * 10) / 10);
  const fill = input => input.style.setProperty("--p", ((+input.value + eq.max) / (2 * eq.max) * 100) + "%");
  const show = () => gainsOf(preset).forEach((g, i) => { sliders[i].input.value = g; sliders[i].val.textContent = fmtDb(g); fill(sliders[i].input); });
  let timer = null;
  const queueSave = () => { clearTimeout(timer); timer = setTimeout(() => save({ eq_preset: "custom", eq_custom: custom.join(",") }), 120); };
  const options = Object.entries(eq.presets).map(([k, v]) => [k, v.title]).concat([["custom", tr("Свой")]]);
  const seg = segment(options, preset, v => {
    preset = v;
    show();
    save({ eq_preset: v });
  });
  show();
  return h("div", { class: "card glass" }, h("h2", { text: tr("Эквалайзер") }),
    h("div", { class: "eq-presets" }, seg),
    h("div", { class: "eq-bands" }, sliders.map(x => x.el)),
    h("div", { class: "status-line", text: tr("Применяется сразу, без щелчков. «Выкл» — звук как есть, без обработки.") }));
}

// Keys the Python side (hotkeys.parse) understands besides letters, digits and F1–F24.
const HOTKEY_NAMED = { ArrowLeft: "Left", ArrowRight: "Right", ArrowUp: "Up", ArrowDown: "Down", Space: "Space",
  PageUp: "PageUp", PageDown: "PageDown", Home: "Home", End: "End", Insert: "Insert", Delete: "Delete" };

function recordHotkey(btn, prevText, onDone) {
  btn.classList.add("rec");
  btn.textContent = tr("Нажмите сочетание…");
  const handler = e => {
    e.preventDefault();
    if (e.key === "Escape") { cleanup(); btn.textContent = prevText; return; }
    if (["Control", "Alt", "Shift", "Meta"].includes(e.key)) return;
    const mods = [e.ctrlKey && "Ctrl", e.altKey && "Alt", e.shiftKey && "Shift", e.metaKey && "Win"].filter(Boolean);
    let key = e.code.startsWith("Key") ? e.code.slice(3) : e.code.startsWith("Digit") ? e.code.slice(5)
      : /^F\d+$/.test(e.code) ? e.code : HOTKEY_NAMED[e.code] || null;
    if (!key || (!mods.length && !/^F\d+$/.test(key))) { btn.textContent = tr("Нужны Ctrl/Alt/Shift + клавиша"); return; }
    const combo = [...mods, key].join("+");
    cleanup();
    btn.textContent = combo;
    onDone(combo);
  };
  const cleanup = () => { btn.classList.remove("rec"); window.removeEventListener("keydown", handler, true); };
  window.addEventListener("keydown", handler, true);
}
function updateSettingsStatus() {
  const rs = $("#renderStatus"), ds = $("#discordStatus"), ss = $("#streamStatus");
  if (!state) return;
  if (ss) {
    const text = state.stream ? tr("Сейчас играет: {x} кбит/с", { x: state.stream.label }) : "";
    if (ss.textContent !== text) ss.textContent = text;
  }
  if (rs && !$("#focusDiagnostics").hidden) {
    const r = state.render;
    const where = r.device ? `${r.device} · ${r.precision || ""}${r.gpu ? " · " + r.gpu : ""}` : "";
    const map = {
      off: ["", tr("Модель выгружена — ресурсы не тратятся")],
      idle: ["ok", tr("Готово к работе: {x}", { x: where })],
      ready: ["ok", tr("Модель загружена: {x}", { x: where })],
      rendering: ["ok", tr("Готовлю фокус: {x} · {ms} мс на окно", { x: where, ms: Math.round(r.ms) })],
      loading: ["", tr("Запускаю модель…")],
      downloading: ["", tr("Скачиваю модель (56 МБ): {p} %", { p: Math.round((r.download || 0) * 100) })],
      error: ["err", tr("Ошибка: ") + (r.error || "")],
    };
    const [cls, text] = map[r.state] || ["", r.state];
    rs.className = "status-line " + cls;
    rs.textContent = text;
    const memory = $("#renderMemory");
    memory.hidden = !Number.isFinite(state.ramMB);
    if (!memory.hidden) memory.textContent = tr("RAM {x} МБ", { x: state.ramMB });
  }
  if (ds) {
    const map = {
      connected: ["ok", tr("Подключено к Discord")], off: ["", tr("Выключено")],
      "no-client-id": ["warn", tr("Нет приложения Discord: обновите xMusic")],
      "discord-not-running": ["warn", tr("Discord не запущен — подключусь, когда он откроется")],
    };
    const [cls, text] = map[state.discord] || ["", state.discord];
    ds.className = "status-line " + cls;
    ds.textContent = text;
  }
}

/* ---------- theme ---------- */
let settingsCache = {};
const darkMQ = matchMedia("(prefers-color-scheme: dark)");
function applyTheme() {
  const pref = settingsCache.theme || "system";
  const sysDark = typeof settingsCache.systemDark === "boolean" ? settingsCache.systemDark : darkMQ.matches;
  const dark = pref === "dark" || (pref === "system" && sysDark);
  document.documentElement.classList.toggle("dark", dark);
  document.documentElement.dataset.theme = dark ? "dark" : "light";
}
darkMQ.addEventListener("change", applyTheme);

/* ---------- player bar ---------- */
let state = null, signedIn = false, lastVid = null, lastRanges = "", lastQueueVer = -1, seekDrag = null, volDrag = false;
const glow = h("div", { class: "player-glow" });

/* ---------- hover card over the now-playing: cover, transport, like on the right (owner, 2026-11-30) --------- */
let trackView = null, trackMediaMemo = null, clipMemo = null;

function mediaFor(track) {
  if (trackMediaMemo?.id !== track.videoId || Date.now() >= trackMediaMemo.expires) {
    trackMediaMemo = {
      id: track.videoId, expires: Date.now() + 10 * 60_000,
      task: api().track_media(track.videoId).catch(() => null),
    };
  }
  return trackMediaMemo.task;
}

function sourceFor(id) {
  if (clipMemo?.id !== id || Date.now() >= clipMemo.expires) {
    clipMemo = { id, expires: Date.now() + 5 * 60_000, task: api().clip_url(id).catch(() => null) };
  }
  return clipMemo.task;
}

function clipSurface(container, onError = () => {}) {
  const video = h("video", { playsinline: true, "aria-hidden": "true", disablepictureinpicture: true });
  video.muted = true;
  video.defaultMuted = true;
  container.append(video);
  let generation = 0;
  let metadataReady = false;
  let lead = 0.25;   // how far a seek runs behind by the time it shows a frame (learned from the last seeks)
  let seekFrom = 0;  // performance.now() of a correcting seek in flight
  function stop() {
    generation++;
    metadataReady = false;
    seekFrom = 0;
    video.playbackRate = 1;
    container.classList.remove("has-video");
    container.style.removeProperty("--video-aspect");
    video.pause();
    if (video.hasAttribute("src")) {
      video.removeAttribute("src");
      video.load();
    }
  }
  function failed() {
    if (!video.hasAttribute("src")) return;
    clipMemo = null;
    stop();
    onError();
  }
  // The muted clip follows what is heard: the engine position minus the output latency, moved on by the time since
  // the state was read. A small drift is pulled in by the playback rate; a big one is a seek aimed ahead by the time
  // seeks take (a plain seek lands behind, and the old 0.48 s threshold then kept the clip ~0.3 s late for good).
  function sync(st) {
    if (!metadataReady || !st) return;
    const running = st.playing && !st.load?.waiting &&
      !["ad", "error", "resolving"].includes(st.load?.state) && !document.hidden;
    const since = running && st.recvAt ? (performance.now() - st.recvAt) / 1000 : 0;
    const heard = Math.max(0, (+st.pos || 0) - (+st.outLatency || 0) + since);
    if (heard >= video.duration) {
      video.pause();
      container.classList.remove("has-video");
      return;
    }
    if (!video.seeking) {
      const ahead = video.currentTime - heard;
      if (!running) {
        video.playbackRate = 1;
        if (Math.abs(ahead) > .05) video.currentTime = heard;
      } else if (Math.abs(ahead) > .6) {
        video.playbackRate = 1;
        seekFrom = performance.now();
        video.currentTime = Math.min(heard + lead, Math.max(0, video.duration - .05));
      } else {
        video.playbackRate = Math.abs(ahead) <= .03 ? 1 : Math.min(1.25, Math.max(.8, 1 - ahead * 1.5));
      }
    }
    if (running && video.paused) video.play().catch(() => {});
    if (!running && !video.paused) video.pause();
    if (!video.seeking && video.readyState >= 2 && !video.ended) container.classList.add("has-video");
  }
  video.addEventListener("loadedmetadata", () => {
    metadataReady = true;
    if (video.videoWidth && video.videoHeight) container.style.setProperty("--video-aspect", video.videoWidth / video.videoHeight);
    sync(state);
  });
  video.addEventListener("loadeddata", () => sync(state));
  video.addEventListener("seeked", () => {
    if (seekFrom) {
      lead = Math.min(1, Math.max(.05, (lead + (performance.now() - seekFrom) / 1000) / 2));
      seekFrom = 0;
    }
    sync(state);
  });
  video.addEventListener("error", failed);
  return {
    stop, sync,
    async start(id) {
      stop();
      const seq = generation;
      const result = await sourceFor(id);
      if (seq !== generation || !container.isConnected) return;
      if (!result?.url) { onError(); return; }
      video.src = result.url;
    },
  };
}

function openTrack(video = true) {
  if (!state?.track || route.page === "track") return;
  closeNpHover();
  go("track", { back: route, scroll: $("#stage").scrollTop, video });
  $(".track-back")?.focus({ preventScroll: true });
}

function exitTrack() {
  const { back, scroll } = route.arg;
  go(back.page, back.arg);
  $("#stage").scrollTop = scroll;
  $("#npOpenTrack")?.focus({ preventScroll: true });
  closeNpHover();
}

function trackLyricsPanel(root, song) {
  const heading = h("h2", { text: tr("Текст песни") });
  const body = h("div", { class: "track-lyrics-content" });
  const panel = h("section", { class: "card glass track-lyrics" }, heading, body);
  let active = true, cues = [], rows = [], activeLine = -1;
  const sync = seconds => {
    if (!cues.length) return;
    const ms = seconds * 1000;
    const line = cues.findLastIndex(cue => cue.startMs <= ms && ms < cue.endMs);
    if (line === activeLine) return;
    rows[activeLine]?.classList.remove("active");
    rows[line]?.classList.add("active");
    activeLine = line;
  };
  const observer = new IntersectionObserver(async entries => {
    if (!entries.some(entry => entry.isIntersecting)) return;
    observer.disconnect();
    body.replaceChildren(h("p", { class: "muted", text: tr("Загружаю текст песни…") }));
    const data = await loadCatalog(() => isCurrent(root) && active, async () => {
      const cached = await mediaFor(song);
      const media = cached && !cached.error ? cached : await api().track_media(song.videoId);
      if (!media || media.error) return media;
      return api().track_subtitles(song.videoId, media.clipId || "", media.lyricsId || "");
    });
    if (!active || !isCurrent(root) || !data) return;
    if (data.kind === "captions") heading.textContent = tr("Субтитры YouTube");
    cues = data.cues || [];
    rows = cues.map(cue => h("button", { class: "track-lyric-line", text: cue.text,
      onclick: () => api().seek(cue.startMs / 1000) }));
    const text = data.text || tr("Текст песни недоступен");
    body.replaceChildren(rows.length ? h("div", { class: "track-lyric-lines" }, rows) :
      h("p", { class: data.text ? "" : "muted", text }),
      ...(data.source ? [h("p", { class: "muted track-lyrics-source", text: data.source })] : []));
    sync(state?.pos || 0);
  }, { root: $("#stage"), rootMargin: "120px 0px" });
  observer.observe(panel);
  return { panel, sync, dispose: () => { active = false; observer.disconnect(); } };
}

function pageTrack(root, arg) {
  const song = state?.track;
  const back = h("button", { class: "btn text track-back", onclick: exitTrack }, icon("back"), tr("Назад"));
  root.classList.add("track-page");
  root.append(back);
  if (!song) {
    root.append(h("p", { class: "muted", text: tr("Ничего не играет") }));
    return;
  }
  const cover = h("img", { class: "track-cover", src: song.art || song.thumb, alt: "",
    onerror: e => e.currentTarget.removeAttribute("src") });
  const canvas = h("div", { class: "track-media", style: art(song.art || song.thumb) }, cover);
  const message = h("span", { class: "muted track-media-status", role: "status" });
  let clipId = "";
  const media = clipSurface(canvas, () => {
    chooseVideo(false);
    message.textContent = tr("Клип недоступен");
  });
  const coverBtn = h("button", { class: "btn tonal", "aria-pressed": "true", onclick: () => chooseVideo(false) }, tr("Обложка"));
  const videoBtn = h("button", { class: "btn tonal", "aria-pressed": "false", onclick: () => chooseVideo(true) }, icon("video"), tr("Видео"));
  const modes = h("div", { class: "track-modes", role: "group" }, coverBtn, videoBtn);
  const controls = h("div", { class: "track-media-controls", hidden: true }, modes, message);
  function chooseVideo(show) {
    arg.video = show;
    message.textContent = "";
    coverBtn.setAttribute("aria-pressed", String(!show));
    videoBtn.setAttribute("aria-pressed", String(show));
    if (show && clipId) media.start(clipId);
    else media.stop();
  }

  const album = song.album ? h("button", { class: "btn text track-album", onclick: () =>
    go("collection", { kind: "album", id: song.albumId, from: railOf(route) }) }, song.album) : null;
  const details = h("dl", { class: "track-facts" });
  const fact = (label, value) => {
    if (value) details.append(h("dt", { text: tr(label) }), h("dd", {}, value));
  };
  fact("Альбом", song.albumId ? album : song.album);
  const duration = h("span", { text: fmt(state.dur || song.duration) });
  fact("Длительность", duration);
  const quality = h("span");
  const focus = h("span");
  fact("Качество звука", quality);
  fact("Фокус", focus);

  const artistName = (song.artists || [])[0] || song.artist;
  const portrait = h("img", { class: "track-portrait", hidden: true, alt: "",
    onerror: e => { e.currentTarget.hidden = true; } });
  const audience = h("div", { class: "track-audience muted", hidden: true });
  const bio = h("p", { class: "track-bio muted", hidden: true });
  const highlights = h("div", { class: "track-artist-highlights", hidden: true });
  const about = artistName ? h("section", { class: "card glass track-about" },
    h("h2", { text: tr("Об исполнителе") }),
    h("div", { class: "track-byline" }, portrait, h("div", {}, artistLinks(song), audience)),
    bio, highlights) : null;
  root.append(h("div", { class: "track-layout" },
    h("section", { class: "glass strong track-media-card" }, canvas, controls),
    h("div", { class: "track-info" },
      h("header", { class: "track-heading" }, h("h1", { text: song.title }), h("div", { class: "muted" }, artistLinks(song))),
      h("section", { class: "card glass" }, h("h2", { text: tr("О треке") }), details),
      about)));
  const lyrics = trackLyricsPanel(root, song);
  root.append(lyrics.panel);
  trackView = { media, duration, quality, focus, lyrics };
  updateTrackView(state);
  mediaFor(song).then(data => {
    if (!isCurrent(root)) return;
    fact("Год", data?.year);
    clipId = data?.clipId || "";
    if (!clipId) return;
    controls.hidden = false;
    if (arg.video) chooseVideo(true);
  });
  if (about) artistPreviewData(song.artistIds?.[0], artistName).then(data => {
    if (!isCurrent(root) || !data || data.error) return;
    showArtistData(data, portrait, audience, bio);
    showTrackArtistHighlights(highlights, data);
  });
}

function updateTrackView(st) {
  if (!trackView) return;
  const { media, duration, quality, focus, lyrics } = trackView;
  const time = fmt(st.dur || st.track?.duration);
  if (duration.textContent !== time) duration.textContent = time;
  const updateFact = (field, value) => {
    if (field.textContent !== value) field.textContent = value;
    field.parentElement.hidden = !value;
    field.parentElement.previousElementSibling.hidden = !value;
  };
  updateFact(quality, st.stream?.label || "");
  updateFact(focus, st.inst ? (st.playbackFocus?.label || "") : "");
  media.sync(st);
  lyrics.sync(st.pos);
}

let npCard = null, npHideTimer = 0, npClipTimer = 0, npClip, npClipTrack = "";
let artistCard = null, artistTimer = 0, artistHideTimer = 0, artistTrigger = null, artistMemo = null;

function anchorPreview(card, anchor) {
  const box = anchor.getBoundingClientRect();
  const left = Math.max(10, Math.min(box.left, innerWidth - card.offsetWidth - 10));
  card.style.left = left + "px";
  card.style.bottom = (innerHeight - $("#player").getBoundingClientRect().top + 8) + "px";
  card.style.transformOrigin = Math.round(box.left + Math.min(box.width / 2, 30) - left) + "px 100%";
}

function artistPreviewData(id, name) {
  const key = id || name;
  if (artistMemo?.key !== key || Date.now() >= artistMemo.expires) {
    artistMemo = { key, expires: Date.now() + 10 * 60_000, task: api().artist(id || "", name).catch(() => null) };
  }
  return artistMemo.task;
}

function showArtistData(data, portrait, audience, bio, preview = false) {
  const url = data?.art;
  portrait.hidden = !url || !url.startsWith("https://");
  if (portrait.hidden) portrait.removeAttribute("src");
  else portrait.src = url;
  const listeners = data?.monthlyListeners;
  const subscribers = data?.subscribers;
  const stats = [
    listeners && tr("Слушателей в месяц · {n}", { n: listeners }),
    subscribers && tr("Подписчики · {n}", { n: subscribers }),
  ].filter(Boolean);
  audience.replaceChildren(...stats.map(text => h("div", { text })));
  const top = preview ? (data?.tracks || []).slice(0, 3).map(track => track.title).filter(Boolean) : [];
  bio.textContent = data?.description || (top.length ? tr("Популярное · {x}", { x: top.join(" · ") }) : "");
  audience.hidden = !stats.length;
  bio.hidden = !bio.textContent;
}

function showTrackArtistHighlights(root, data) {
  const section = (label, items) => items.length ? h("section", {},
    h("h3", { text: tr(label) }), ...items) : null;
  const tracks = (data.tracks || []).filter(t => t.videoId && t.title);
  const popular = tracks.slice(0, 3).map((t, i) =>
    h("button", { class: "track-artist-item", onclick: () => api().play(tracks, i, "artist:" + data.id) },
      icon("play"), h("span", { text: t.title, title: t.title })));
  const albums = (data.albums || []).filter(a => a.id && a.title);
  const singles = (data.singles || []).filter(a => a.id && a.title);
  const releases = [...albums.slice(0, 2), ...singles.slice(0, 3)].slice(0, 3)
    .map(a => h("button", { class: "track-artist-item", onclick: () =>
      go("collection", { kind: "album", id: a.id, from: railOf(route) }) },
      icon("library"), h("span", { text: a.title, title: a.title })));
  root.replaceChildren(...[
    section("Популярные треки", popular),
    section("Альбомы и синглы", releases),
  ].filter(Boolean));
  root.hidden = !root.childElementCount;
}

function showArtistPreview(anchor, id, name) {
  if (popover || route.page === "track") return;
  closeNpHover();
  clearTimeout(artistHideTimer);
  if (anchor === artistTrigger) return;
  closeArtistPreview();
  artistTrigger = anchor;
  artistTimer = setTimeout(async () => {
    const data = await artistPreviewData(id, name);
    if (artistTrigger !== anchor || !anchor.isConnected || popover || !data || data.error) return;
    const portrait = h("img", { class: "artist-preview-image", alt: "",
      onerror: e => { e.currentTarget.hidden = true; } });
    const audience = h("div", { class: "artist-preview-audience muted" });
    const bio = h("p", { class: "artist-preview-bio" });
    artistCard = h("div", { class: "np-hover artist-preview glass strong",
      onpointerenter: () => clearTimeout(artistHideTimer), onpointerleave: hideArtistPreview },
      h("div", { class: "artist-preview-head" }, portrait,
        h("div", {}, h("b", { text: data.title || name }), audience)), bio);
    showArtistData(data, portrait, audience, bio, true);
    if (portrait.hidden && audience.hidden && bio.hidden) return;
    document.body.append(artistCard);
    anchorPreview(artistCard, anchor);
    artistCard.classList.add("open");
  }, 230);
}

function closeArtistPreview() {
  clearTimeout(artistTimer);
  clearTimeout(artistHideTimer);
  artistTrigger = null;
  artistCard?.remove();
  artistCard = null;
}

function hideArtistPreview() {
  clearTimeout(artistHideTimer);
  artistHideTimer = setTimeout(closeArtistPreview, 180);
}

function buildNpHover() {
  if (npCard) return;
  npCard = h("div", { class: "np-hover glass strong", id: "npHover", inert: true },
    h("button", { class: "np-hover-art", id: "npHoverOpen", "aria-label": tr("Открыть трек"), onclick: () => openTrack() },
      h("img", { id: "npHoverArt", alt: "", onerror: e => e.currentTarget.removeAttribute("src") }),
      h("span", { class: "np-video-mark", "aria-hidden": "true" }, icon("video"))));
  document.body.append(npCard);
  npClip = clipSurface($("#npHoverOpen"));
  npCard.addEventListener("pointerenter", () => clearTimeout(npHideTimer));
  npCard.addEventListener("pointerleave", hideNpHover);
  npCard.addEventListener("focusout", e => { if (!npCard.contains(e.relatedTarget)) hideNpHover(); });
}

function updateNpHover(st) {
  if (!npCard?.classList.contains("open")) return;
  const song = st.track;
  if (!song) { closeNpHover(); return; }
  if (npClipTrack !== song.videoId) {
    npClipTrack = song.videoId;
    const img = $("#npHoverArt");
    const cover = song.art || song.thumb;
    if (cover) img.src = cover;
    else img.removeAttribute("src");
    clearTimeout(npClipTimer);
    npClip.stop();
    npClipTimer = setTimeout(async () => {
      const data = await mediaFor(song);
      if (npClipTrack === song.videoId && data?.clipId) npClip.start(data.clipId);
    }, 190);
  }
  npClip.sync(st);
}

function showNpHover(anchor) {
  if (!state?.track || popover || route.page === "track") return;
  closeArtistPreview();
  clearTimeout(npHideTimer);
  buildNpHover();
  npCard.inert = false;
  anchorPreview(npCard, anchor);
  npCard.classList.add("open");
  updateNpHover(state);
}

function closeNpHover() {
  clearTimeout(npHideTimer);
  clearTimeout(npClipTimer);
  if (!npCard?.classList.contains("open")) return;
  npCard.classList.remove("open");
  npClipTrack = "";
  npClip.stop();
  npCard.inert = true;
}

function hideNpHover() {
  clearTimeout(npHideTimer);
  npHideTimer = setTimeout(closeNpHover, 220);
}

function bindNpHover() {
  for (const selector of ["#npOpenTrack", "#npTitle"]) {
    const trigger = $(selector);
    if (!trigger) continue;
    trigger.onclick = () => openTrack();
    trigger.addEventListener("pointerenter", () => showNpHover(trigger));
    trigger.addEventListener("focus", () => showNpHover(trigger));
    trigger.addEventListener("pointerleave", hideNpHover);
    trigger.addEventListener("blur", e => { if (!npCard?.contains(e.relatedTarget)) hideNpHover(); });
  }
  const closePreviews = () => { closeNpHover(); closeArtistPreview(); };
  window.addEventListener("resize", closePreviews);
  window.addEventListener("blur", closePreviews);
  document.addEventListener("scroll", closePreviews, true);
  document.addEventListener("keydown", e => {
    if (e.key !== "Escape") return;
    if (route.page === "track" && !popover) exitTrack();
    else closePreviews();
  }, true);
  document.addEventListener("visibilitychange", () => {
    if (document.hidden) closePreviews();
    updateTrackView(state);
  });
}

function renderPlayer(st) {
  const t = st.track;
  if ((t && t.videoId) !== lastVid) {
    lastVid = t ? t.videoId : null;
    const opener = $("#npOpenTrack");
    if (opener) opener.disabled = !t;
    $("#npTitle").disabled = !t;
    $("#player").classList.toggle("has-track", !!t);
    closeArtistPreview();
    if (route.page === "track") render();
    $("#npTitle").textContent = t ? t.title : tr("Ничего не играет");
    const img = $("#npArt");
    if (t && t.art) { img.src = t.art; Object.assign(glow.style, art(t.art)); } else { img.removeAttribute("src"); glow.style.backgroundImage = ""; }
    document.title = t ? `${t.title} — ${t.artist}` : "xMusic";
    highlightCurrent();
  }
  // artist line doubles as the loading status
  let line = t ? t.artist : tr("Найдите песню в поиске");
  const ld = st.load;
  if (ld) {
    if (ld.state === "error") line = tr("Ошибка: ") + ld.error;
    else if (ld.state === "ad") line = tr("Реклама YouTube · {s} с", { s: Math.ceil(ld.adLeft) });
    else if (ld.state === "resolving") line = tr("Получаю поток…");
    else if (ld.waiting && st.playing) line = tr("Загрузка…");
  }
  const artistEl = $("#npArtist");
  const links = t && line === t.artist;  // the artist names, not a loading line: each one opens its page
  const ak = (links ? "a:" + JSON.stringify(t.artistIds || []) : "s:") + line;
  if (artistEl.dataset.k !== ak) {
    artistEl.dataset.k = ak;
    if (links) artistEl.replaceChildren(...artistLinks(t, true)); else artistEl.textContent = line;
  }

  const badge = $("#npBadge");
  const sq = st.stream;
  badge.hidden = !(t && sq);
  if (sq) {
    const text = sq.label + (sq.premium ? " · Premium" : "");
    if (badge.dataset.k !== text) {
      badge.textContent = sq.label;
      badge.title = tr("Качество потока: {x} кбит/с", { x: sq.label }) + (sq.premium ? " (YouTube Premium)" : "") + " · " + tr("нажмите, чтобы изменить");
      badge.classList.toggle("hi", !!sq.premium);
      badge.dataset.k = text;
    }
  } else if (qPop) closePopover();
  if (qPop) qPop.refresh(st);

  const like = $("#likeBtn");
  like.hidden = !(t && signedIn);
  if (t) {
    const on = t.like === "LIKE";
    like.classList.toggle("on", on);
    like.firstElementChild.firstElementChild.setAttribute("href", on ? "#i-heart" : "#i-heart-o");
  }
  $("#playBtn use").setAttribute("href", st.playing ? "#i-pause" : "#i-play");

  const dur = st.dur || (t && t.duration) || 0;
  const pos = seekDrag != null ? seekDrag * dur : st.pos;
  const frac = dur ? Math.min(1, pos / dur) : 0;
  $("#seekPlayed").style.width = frac * 100 + "%";
  $("#seekThumb").style.left = frac * 100 + "%";
  $("#seekLoaded").style.width = (dur ? Math.min(1, st.loaded / dur) : 0) * 100 + "%";
  $("#tPos").textContent = fmt(pos);
  $("#tDur").textContent = fmt(dur);
  const ranges = st.inst && dur ? JSON.stringify(st.instRanges) : "";
  if (ranges !== lastRanges) {
    lastRanges = ranges;
    $("#seekInst").replaceChildren(...(ranges ? st.instRanges.map(([a, b]) => h("span", { style: { left: a / dur * 100 + "%", width: (b - a) / dur * 100 + "%" } })) : []));
  }

  renderMic(st);

  if (!volDrag) { const v = $("#vol"); v.value = st.volume; v.style.setProperty("--p", st.volume * 100 + "%"); }

  const cs = st.connect || {};
  const devBtn = $("#devicesBtn");
  if (devBtn) devBtn.classList.toggle("on", !!cs.connected);
  const rbar = $("#remoteBar");
  if (rbar) {
    rbar.hidden = !cs.isRemote;
    if (cs.isRemote) {
      const rname = (cs.remoteDevice && cs.remoteDevice.name) || tr("другом устройстве");
      $("#remoteBarText").textContent = tr("Играет на {d}", { d: rname });
    }
  }
  if (dPop) dPop.refresh(st);
  updateNpHover(st);
  updateTrackView(st);
  updateSettingsStatus();
}
let dPop = null;
function openDevicesPopover() {
  if (dPop) { closePopover(); return; }
  if (!signedIn) { beginLogin(); return; }
  const cs = (state && state.connect) || {};
  if (!cs.linked || !cs.connected) { go("settings", { tab: "general" }); return; }
  const list = h("div", { class: "dev-list" });
  const card = h("div", { class: "devices-pop glass strong", role: "dialog", "aria-label": tr("Устройства") },
    h("div", { class: "qp-cap", text: tr("Воспроизведение на устройстве") }), list,
    h("div", { class: "qp-sep" }),
    h("button", { class: "qp-link", onclick: () => go("settings", { tab: "general" }) }, icon("settings"), tr("Настройки устройств")));
  let key = "";
  const refresh = st => {
    const conn = (st && st.connect) || {};
    const devs = (conn.devices || []).filter(d => d.online);
    const k = JSON.stringify([devs, conn.activeDeviceId]);
    if (k === key) return;
    key = k;
    list.replaceChildren(...(devs.length ? devs.map(d =>
      h("button", { class: "dev-row" + (d.is_active ? " active" : "") + (d.online ? "" : " offline"),
        disabled: !d.online,
        onclick: async () => { closePopover(); const r = await api().connect_transfer(d.device_id, true); if (r && r.error) toast(r.error, "error"); } },
        h("span", { class: "dev-dot" + (d.online ? " on" : "") }),
        h("div", { class: "dev-meta" }, h("b", { text: d.name }),
          h("span", { text: d.is_active ? tr("Сейчас играет") : d.online ? d.platform : tr("Не в сети") })))
    ) : [h("div", { class: "muted", text: tr("Нет устройств") })]));
  };
  refresh(state);
  const btn = $("#devicesBtn");
  btn.setAttribute("aria-expanded", "true");
  openPopover(card, { anchor: btn }, () => { dPop = null; btn.setAttribute("aria-expanded", "false"); });
  dPop = { refresh };
}

function openQrSyncModal() {
  const existing = document.querySelector(".qr-modal-backdrop");
  if (existing) existing.remove();
  const box = h("div", { class: "qr-box" });
  const timerLine = h("div", { class: "status-line" }, tr("Генерирую QR-код…"));
  const refreshBtn = h("button", { class: "btn tonal" }, tr("Обновить"));
  const closeBtn = h("button", { class: "btn" }, tr("Закрыть"));
  const modal = h("div", { class: "qr-modal glass strong", role: "dialog", "aria-label": tr("Вход на телефоне по QR") },
    h("h2", { text: tr("Вход на телефоне по QR") }),
    h("div", { class: "muted", style: { fontSize: "13px" }, text: tr("Выберите Google-аккаунт в xMusic на телефоне и наведите камеру на этот код") }),
    box,
    timerLine,
    h("div", { class: "qr-actions" }, refreshBtn, closeBtn),
  );
  const backdrop = h("div", { class: "qr-modal-backdrop" }, modal);
  let closed = false;
  const finish = (cancelOffer = true) => {
    if (closed) return;
    closed = true;
    window.removeEventListener("keydown", onKey);
    backdrop.remove();
    if (cancelOffer) api().yt_sync_qr_cancel();
  };
  const onKey = e => { if (e.key === "Escape") finish(true); };
  window.addEventListener("keydown", onKey);
  backdrop.addEventListener("click", e => { if (e.target === backdrop) finish(true); });
  closeBtn.addEventListener("click", () => finish(true));

  const loadQr = async () => {
    refreshBtn.disabled = true;
    timerLine.textContent = tr("Генерирую QR-код…");
    const r = await api().yt_sync_qr();
    refreshBtn.disabled = false;
    if (closed) return;
    if (!r || r.error || !r.svg) {
      toast((r && r.error) || tr("Не удалось создать QR-код"), "error");
      finish(false);
      return;
    }
    const doc = new DOMParser().parseFromString(r.svg, "image/svg+xml");
    if (doc && doc.documentElement) box.replaceChildren(document.importNode(doc.documentElement, true));
  };
  refreshBtn.addEventListener("click", loadQr);
  document.body.append(backdrop);
  loadQr();

  (async () => {
    while (!closed && backdrop.isConnected) {
      await new Promise(res => setTimeout(res, 700));
      if (closed) break;
      const st = await api().yt_sync_qr_state();
      if (!st) continue;
      if (st.done) {
        finish(false);
        break;
      }
      if (st.active) {
        const m = Math.floor(st.remaining / 60);
        const s = String(st.remaining % 60).padStart(2, "0");
        timerLine.textContent = tr("Код действует {t}", { t: `${m}:${s}` });
      } else {
        timerLine.textContent = tr("Код истёк — нажмите «Обновить»");
      }
    }
  })();
}
/* the quality card: what plays now, the best this track offers, and Авто / Высокое / Экономия */
let qPop = null;
function qualityName(sq) {
  if (sq.premium) return tr("Высокое · Premium");
  if (sq.best && sq.best.same) return tr("Высокое");
  return ["251", "140"].includes(sq.itag) ? tr("Стандартное") : tr("Экономия");
}
function openQualityPopover() {
  if (qPop) { closePopover(); return; }
  if (!state || !state.stream) return;
  const head = h("div", { class: "qp-head" }), lines = h("div", { class: "qp-lines" });
  const best = h("b"), acc = h("b"), note = h("div", { class: "qp-note" });
  const modes = [["auto", tr("Авто"), tr("Подстраивается под интернет")],
                 ["high", tr("Высокое"), tr("Максимум для вашего аккаунта")],
                 ["low", tr("Экономия"), tr("Меньше трафика, звук проще")]];
  let pending = null;
  const choices = h("div", { class: "qp-choices", role: "radiogroup" }, modes.map(([v, name, sub]) =>
    h("button", { class: "qp-choice", role: "radio", "data-v": v, onclick: async () => {
      if (v === (pending || state.audioQuality)) return;
      pending = v;
      paintChoices(v);
      note.textContent = tr("Переключаю текущий трек…");
      const r = await api().set_audio_quality(v);
      if (r && r.error) { toast(r.error, "error"); pending = null; }
    } }, h("span", { class: "qp-dot" }), h("span", {}, h("b", { text: name }), h("span", { text: sub })))));
  const paintChoices = v => choices.querySelectorAll(".qp-choice").forEach(b => {
    b.classList.toggle("sel", b.dataset.v === v); b.setAttribute("aria-checked", String(b.dataset.v === v)); });
  const card = h("div", { class: "quality-pop glass strong", role: "dialog", "aria-label": tr("Качество воспроизведения") },
    h("div", { class: "qp-cap", text: tr("Качество воспроизведения") }), head, lines,
    h("div", { class: "qp-sep" }),
    h("div", { class: "qp-row" }, h("span", { text: tr("Лучшее для этого трека") }), best),
    h("div", { class: "qp-row" }, h("span", { text: tr("Ваш аккаунт") }), acc),
    h("div", { class: "qp-sep" }), choices, note,
    h("div", { class: "qp-sep" }),
    h("button", { class: "qp-link", onclick: () => go("settings", { tab: "playback" }) }, icon("settings"), tr("Все настройки звука")));
  let key = "";
  const refresh = st => {
    const sq = st.stream;
    if (!sq) return;
    if (pending && st.audioQuality === pending && sq.tier) {
      const want = pending === "auto" ? null : pending;
      if (!want || sq.tier === want) { pending = null; note.textContent = ""; }
    }
    const k = JSON.stringify([sq, st.audioQuality, st.premium, st.signedIn, pending]);
    if (k === key) return;
    key = k;
    head.textContent = qualityName(sq);
    const parts = [sq.codec, sq.kbps ? tr("{x} кбит/с", { x: sq.kbps }) : null, sq.hz ? tr("{x} кГц", { x: (sq.hz / 1000).toLocaleString(I18N.lang, { maximumFractionDigits: 1 }) }) : null];
    lines.replaceChildren(
      sq.mbHour ? h("div", { text: tr("До ~{x} МБ/час", { x: sq.mbHour }) }) : null,
      h("div", { text: parts.filter(Boolean).join(" · ") }));
    best.textContent = !sq.best ? "—" : sq.best.same ? tr("Уже играет") : sq.best.label + (sq.best.premium ? " · Premium" : "");
    acc.textContent = !st.signedIn ? tr("Вход не выполнен") : st.premium === true ? "YouTube Premium" : st.premium === false ? tr("Без Premium") : "…";
    paintChoices(pending || st.audioQuality || "auto");
  };
  refresh(state);
  const badge = $("#npBadge");
  badge.setAttribute("aria-expanded", "true");
  openPopover(card, { anchor: badge }, () => { qPop = null; badge.setAttribute("aria-expanded", "false"); });
  qPop = { refresh };
}
function instNote(st) {
  const key = settingsCache.hotkey_instrumental ? ` (${settingsCache.hotkey_instrumental})` : "";
  if (!st.inst) return tr("Режим фокуса") + key;
  if (st.connect?.isRemote) return (st.playbackFocus?.label || tr("Режим фокуса включён")) + key;
  const r = st.render;
  if (r.state === "downloading") return tr("Скачиваю модель · {p} %", { p: Math.round((r.download || 0) * 100) });
  if (r.state === "loading") return tr("Запускаю модель…");
  if (r.state === "error") return tr("Ошибка модели: ") + (r.error || "");
  return tr(st.track && st.instHere ? "Фокус включён — выключить" : "Режим фокуса включён") + key;
}
let micOn = null;
function renderMic(st) {
  const btn = $("#micBtn");
  if (st.inst !== micOn) {
    if (micOn !== null && !reduceMotion.matches) { btn.classList.remove("pop"); void btn.offsetWidth; btn.classList.add("pop"); }
    micOn = st.inst;
    btn.classList.toggle("on", st.inst);
    btn.setAttribute("aria-pressed", String(st.inst));
    btn.querySelector(".mic-icon use").setAttribute("href", st.inst ? "#i-focus-on" : "#i-focus");
  }
  const tip = instNote(st);
  if (btn.title !== tip) { btn.title = tip; btn.setAttribute("aria-label", tip); }
}
function highlightCurrent() {
  document.querySelectorAll(".trow[data-vid]").forEach(r => {
    if (route.page !== "queue") r.classList.toggle("current", r.dataset.vid === lastVid);
  });
}

function bindPlayer() {
  bindNpHover();
  $("#npBadge").onclick = openQualityPopover;
  $("#devicesBtn").onclick = openDevicesPopover;
  $("#queueBtn").onclick = openQueuePanel;
  $("#playBtn").onclick = () => api().toggle_play();
  $("#nextBtn").onclick = () => api().next();
  $("#prevBtn").onclick = () => api().prev();
  $("#likeBtn").onclick = async () => {
    if (!state || !state.track) return;
    const on = state.track.like !== "LIKE";
    const r = await api().like(state.track.videoId, on);
    if (r && r.error) toast(r.error, "error");
  };
  $("#micBtn").onclick = () => {
    const on = !(state ? state.inst : micOn);
    api().set_instrumental(on);
    if (state) { state.inst = on; renderPlayer(state); }
  };
  const vol = $("#vol");
  vol.addEventListener("input", () => { volDrag = true; vol.style.setProperty("--p", vol.value * 100 + "%"); api().set_volume(+vol.value, false); });
  vol.addEventListener("change", () => { volDrag = false; api().set_volume(+vol.value, true); });

  const seek = $("#seek");
  const fracAt = e => { const r = seek.getBoundingClientRect(); return Math.min(1, Math.max(0, (e.clientX - r.left) / r.width)); };
  seek.addEventListener("pointerdown", e => { if (!state || !state.dur) return; seek.setPointerCapture(e.pointerId); seek.classList.add("drag"); seekDrag = fracAt(e); renderPlayer(state); });
  seek.addEventListener("pointermove", e => { if (seekDrag == null) return; seekDrag = fracAt(e); renderPlayer(state); });
  seek.addEventListener("pointerup", e => { if (seekDrag == null) return; const f = fracAt(e); seekDrag = null; seek.classList.remove("drag"); api().seek(f * state.dur); state.pos = f * state.dur; renderPlayer(state); });
  seek.addEventListener("keydown", e => {
    if (!state || !state.dur) return;
    if (e.key === "ArrowRight") api().seek(Math.min(state.dur, state.pos + 5));
    if (e.key === "ArrowLeft") api().seek(Math.max(0, state.pos - 5));
  });
  $("#rail").querySelectorAll(".rail-item").forEach(b => b.onclick = () => go(b.dataset.page));
  $("#accountBtn").onclick = () => signedIn ? go("settings", { tab: "general" }) : beginLogin();
  const bar = $("#player");
  bar.prepend(glow);
  bar.addEventListener("click", e => {
    if (e.target.closest("button, a, [role='link'], input, #seek")) return;
    openTrack();
  });

  window.addEventListener("keydown", e => {
    const typing = /^(INPUT|TEXTAREA|SELECT)$/.test(document.activeElement.tagName);
    if (typing) return;
    if (e.code === "Space") {
      if (e.target.closest(".tile-play, .tile .artist-link")) return;
      if (e.target.closest("button") && e.target.closest(".track-page, .np-hover, #npOpenTrack, #npTitle")) return;
      e.preventDefault();
      api().toggle_play();
    }
    else if (e.key === "ArrowRight" && e.ctrlKey) api().next();
    else if (e.key === "ArrowLeft" && e.ctrlKey) api().prev();
    else if ((e.key === "f" || e.key === "а") && e.ctrlKey) { e.preventDefault(); go("search"); }
  });
}

/* ---------- updates: the button shows only while a new version waits ---------- */
let updState = null;
function renderUpdate(u) {
  updState = u;
  const btn = $("#updateBtn"), txt = $("#updateText");
  const show = u && ["available", "installing", "restarting"].includes(u.state);
  btn.hidden = !show;
  if (!show) return;
  btn.disabled = u.state !== "available";
  const text = u.state === "available" ? tr("Обновить до {v}", { v: u.version }) : (u.progress || tr("Обновляю…"));
  if (txt.textContent !== text) txt.textContent = text;
  btn.title = u.error ? u.error : (u.notes || tr("Версия {a} → {b}", { a: u.current, b: u.version }));
  btn.classList.toggle("err", !!u.error);
}
async function pollUpdate() { try { renderUpdate(await api().update_state()); } catch (e) { /* bridge restarting */ } }
function bindUpdates() {
  $("#updateBtn").onclick = async () => { renderUpdate(await api().update_install()); };
  window.addEventListener("focus", () => api().update_focus());
  const tick = async () => { await pollUpdate(); setTimeout(tick, updState && ["installing", "restarting"].includes(updState.state) ? 700 : 5000); };
  tick();
}

async function refreshAccount() {
  const acc = await api().account();
  signedIn = !!acc.signedIn;
  $("#accountName").textContent = acc.signedIn ? (acc.name || tr("Аккаунт")) : tr("Войти");
  const av = $("#avatar");
  if (acc.photo) { av.replaceChildren(); Object.assign(av.style, art(acc.photo)); }
  else { av.style.backgroundImage = ""; av.replaceChildren(icon("user")); }
}

/* ---------- state loop: polls only while the window is visible (an unseen window costs nothing) ---------- */
let looping = false, lastSigned = null, lastHostId;
async function loop() {
  if (looping) return;
  looping = true;
  while (!document.hidden) {
    try {
      const st = await api().state();
      st.recvAt = performance.now();  // clips extrapolate the position from here (clipSurface.sync)
      state = st;
      if (typeof st.systemDark === "boolean" && st.systemDark !== settingsCache.systemDark) {
        settingsCache.systemDark = st.systemDark;
        applyTheme();
      }
      if (st.signedIn !== lastSigned) {
        const accountChanged = lastSigned !== null || signedIn !== st.signedIn;
        lastSigned = st.signedIn;
        await refreshAccount();
        if (accountChanged) {
          delete pageCache.home;
          homeView.filter = "";
          if (["home", "library", "settings"].includes(route.page)) render();
        }
      }
      const hostNow = st.connect && st.connect.host ? st.connect.host.device_id : null;
      if (hostNow !== lastHostId) {  // the Focus host moved: the switch and the hint on the settings page follow
        const first = lastHostId === undefined;
        lastHostId = hostNow;
        if (!first && route.page === "settings") {
          const keep = $("#stage").scrollTop, t0 = Date.now();
          render();  // the page loads its settings asynchronously: put the scroll back once it is tall enough
          const back = () => { const s = $("#stage"); if (s.scrollHeight - s.clientHeight >= keep || Date.now() - t0 > 1500) s.scrollTop = keep; else requestAnimationFrame(back); };
          requestAnimationFrame(back);
        }
      }
      renderPlayer(st);
      for (const t of st.toasts) if (!seenToasts.has(t.id)) { seenToasts.add(t.id); toast(t.text, t.kind); }
      if (st.queueVer !== lastQueueVer) { lastQueueVer = st.queueVer; if (route.page === "queue") render(); if (queuePanel) { const box = queuePanel; renderQueue(box, () => queuePanel === box); } }
    } catch (e) { /* the bridge restarts with the window */ }
    await new Promise(r => setTimeout(r, state && state.playing ? 250 : 700));
  }
  looping = false;
}
document.addEventListener("visibilitychange", () => { if (!document.hidden) loop(); });

window.addEventListener("error", e => { try { api().log_js(`error: ${e.message} @ ${e.filename}:${e.lineno}`); } catch (_) {} });
window.addEventListener("unhandledrejection", e => { try { api().log_js(`rejection: ${e.reason}`); } catch (_) {} });

/* ---------- living layout: the region under the pointer leads, the others give way a little ---------- */
function initLiveFocus() {
  const app = $(".app");
  let pending, timer = 0;
  const apply = v => { if (v) app.dataset.focus = v; else delete app.dataset.focus; };
  const want = v => {
    if (v === pending) return;
    pending = v;
    clearTimeout(timer);
    timer = setTimeout(() => apply(pending), v ? 90 : 260);  // a quick pass of the mouse changes nothing
  };
  document.addEventListener("pointerover", e => {
    if (seekDrag != null || volDrag) return;  // never shift things during a drag
    const r = e.target.closest(".rail, .stage, .player");
    if (r) want(r.classList.contains("rail") ? "rail" : r.classList.contains("player") ? "player" : "stage");
  }, { passive: true });
  document.documentElement.addEventListener("pointerleave", () => want(null));
  window.addEventListener("blur", () => want(null));
}

window.addEventListener("pywebviewready", async () => {
  try { I18N = await api().i18n(); } catch (_) { /* Russian */ }
  document.documentElement.lang = I18N.lang;
  translateStatic(document.body);
  settingsCache = await api().settings();
  applyTheme();
  bindPlayer();
  bindUpdates();
  initLiveFocus();
  await refreshAccount();
  go("home");
  requestAnimationFrame(() => { const a = $("#rail .rail-item.active"); if (a) moveDrop($("#railDrop"), a.offsetTop, false); });
  loop();
  api().log_js("ready");
});
