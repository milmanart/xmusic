// Dev-only stand-in for the pywebview bridge, so the UI can be checked in a normal browser with real YTM data.
(async () => {
  const data = await (await fetch("/tools/ui_preview/mock-data.json")).json();
  const params = new URLSearchParams(location.search);
  const songs = data.search.songs;
  let st = {
    track: songs[0], playing: true, pos: 74, dur: songs[0].duration || 250, load: { state: "ready", waiting: false, adLeft: 0 },
    inst: params.get("inst") !== "0", instHere: true, instProgress: .46, instRanges: [[0, 118], [150, 190]], loaded: songs[0].duration || 250,
    volume: .7, queueVer: 1, index: 0, render: { state: "rendering", device: "DirectML", precision: "FP16", gpu: "NVIDIA GeForce RTX 3060 Laptop GPU", ms: 214 },
    ramMB: 228, toasts: [], discord: "connected", signedIn: params.get("signed") === "1",
    stream: null, audioQuality: "auto", premium: params.get("premium") === "1",
  };
  const streams = {
    high: params.get("premium") === "1" ? { label: "Opus 256", itag: "774", premium: true, tier: "high", codec: "Opus", kbps: 256, hz: 48000, mbHour: 115 }
                                        : { label: "Opus 134", itag: "251", premium: false, tier: "high", codec: "Opus", kbps: 134, hz: 48000, mbHour: 60 },
    low: { label: "Opus 52", itag: "249", premium: false, tier: "low", codec: "Opus", kbps: 52, hz: 48000, mbHour: 23 },
  };
  const best = { label: streams.high.label, premium: streams.high.premium };
  const setStream = q => { const s = streams[q === "low" ? "low" : "high"]; st.stream = { ...s, best: { ...best, same: s.itag === streams.high.itag } }; };
  setStream("auto");
  let settings = { audio_quality: "auto", signedIn: params.get("signed") === "1", quality: "balanced", device: "auto", low_load: true, instrumental: true, hotkey_instrumental: "Ctrl+Alt+V", media_keys: true,
    discord_enabled: true, discord_client_id: "1234567890", discord_show_instrumental: true, theme: params.get("theme") || "light", volume: .7, output_device: "",
    presets: params.get("lang") === "en" ? { light: "Light", balanced: "Balanced", max: "Maximum" } : { light: "Лёгкое", balanced: "Баланс", max: "Максимум" }, version: "0.3.0", eq_preset: "clarity", eq_custom: "0,0,0,0,0,0,0,0,0,0", eq: {"presets": {"flat": {"title": "Выкл", "gains": [0, 0, 0, 0, 0, 0, 0, 0, 0, 0]}, "clarity": {"title": "Чёткость", "gains": [0, 0, 0, -1, -1, 0, 1.5, 3, 4, 4.5]}, "bass": {"title": "Басы", "gains": [6, 5, 3.5, 1.5, 0, 0, 0, 0, 0, 0]}, "loud": {"title": "Громко", "gains": [5, 4, 2, 0, -1, -1, 0, 2, 4, 5]}, "vocal": {"title": "Вокал", "gains": [-2, -2, -1, 0, 2, 3, 3, 2, 0, -1]}, "acoustic": {"title": "Акустика", "gains": [3, 3, 2, 1, 1, 1, 2, 3, 3, 2]}, "electronic": {"title": "Электроника", "gains": [5, 4, 1, 0, -2, 1, 0, 1, 4, 5]}}, "labels": ["31", "62", "125", "250", "500", "1к", "2к", "4к", "8к", "16к"], "max": 12.0}, hotkeyFailed: [], devices: ["Динамики (Realtek(R) Audio)", "Наушники (WH-1000XM4)"] };
  let firstToast = true;
  const api = {
    state: async () => { if (st.playing) st.pos = Math.min(st.dur, st.pos + .25); const t = firstToast ? [{ id: 1, text: "Вход выполнен", kind: "info" }] : []; firstToast = false; return { ...st, toasts: t }; },
    queue: async () => ({ ver: 1, index: 0, context: "radio", tracks: songs.slice(0, 12) }),
    home: async () => data.home, search: async () => data.search, library: async () => ({ signedIn: true, playlists: data.search.playlists }),
    liked: async () => ({ title: "Понравившиеся", tracks: songs.slice(0, 20) }), playlist: async () => ({ title: "Плейлист", subtitle: "YouTube Music", art: data.search.playlists[0].art, tracks: songs }),
    album: async () => data.album, play: async () => ({ ok: true }), warm: async () => {}, play_next: async () => ({}), enqueue: async () => ({}),
    toggle_play: async () => { st.playing = !st.playing; }, next: async () => {}, prev: async () => {}, seek: async s => { st.pos = s; }, jump: async () => {}, remove: async () => {},
    set_volume: async v => { st.volume = v; }, set_instrumental: async on => { st.inst = on; }, toggle_instrumental: async () => (st.inst = !st.inst), like: async () => ({}),
    settings: async () => settings, save_settings: async v => (settings = { ...settings, ...v }),
    account: async () => st.signedIn ? { signedIn: true, name: "Artem Milman", photo: songs[1].thumbnail } : { signedIn: false },
    login: async () => ({ ok: true }), login_state: async () => ({ open: true, signedIn: false }),
    update_state: async () => ({ state: "available", current: "0.2.1", version: "0.2.2", notes: "Эквалайзер", error: "", progress: "" }),
    update_install: async () => ({ state: "installing", current: "0.2.1", version: "0.2.2", progress: "Распаковываю…" }), update_focus: async () => ({}), update_check: async () => ({}),
    i18n: async () => params.get("lang") === "en" ? { lang: "en", en: await (await fetch("/tools/ui_preview/i18n.json")).json() } : { lang: "ru", en: {} },
    set_audio_quality: async v => { st.audioQuality = v; settings.audio_quality = v; setTimeout(() => setStream(v), 700); return { ok: true }; },
    copy_text: async t => { window.__copied = t; return { ok: true }; },
    artist: async (id, name) => ({ id: id || "UCx", kind: "artist", title: name || "Ado", subtitle: "12,3 млн слушателей за месяц",
      description: "Японская певица. Дебютировала в 2020 году с синглом «Usseewa», который стал вирусным хитом. ".repeat(4),
      art: songs[0].art, allSongs: "PLx", tracks: songs.slice(0, 5), albums: data.search.albums, singles: data.search.albums.slice(0, 4),
      related: data.search.albums.slice(0, 6).map(a => ({ kind: "artist", id: "UCr" + a.id, title: a.title, subtitle: "1,2 млн подписчиков", art: a.art })) }),
    connect_google: async () => { window.__g = "waiting"; setTimeout(() => window.__g = "done", 2500); return { ok: true }; },
    connect_google_state: async () => ({ state: window.__g || "idle", error: "", available: true }),
    connect_google_cancel: async () => { window.__g = "idle"; return { ok: true }; },
    logout: async () => ({}), open_link: async () => ({}), log_js: async () => ({}),
  };
  window.pywebview = { api };
  window.dispatchEvent(new Event("pywebviewready"));
})();
