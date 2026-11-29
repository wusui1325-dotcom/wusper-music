(() => {
  'use strict';

  // --- IndexedDB Persistence (Zero Bloat, Offline Ready) ---
  const DB_NAME = 'wusper_music_db';
  const DB_VER = 1;
  const STORE_TRACKS = 'tracks';

  function openDB() {
    return new Promise((resolve, reject) => {
      const req = indexedDB.open(DB_NAME, DB_VER);
      req.onupgradeneeded = () => {
        const db = req.result;
        if (!db.objectStoreNames.contains(STORE_TRACKS)) {
          db.createObjectStore(STORE_TRACKS, { keyPath: 'id' });
        }
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
  }

  async function dbPutTrack(record) {
    const db = await openDB();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(STORE_TRACKS, 'readwrite');
      tx.objectStore(STORE_TRACKS).put(record);
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    });
  }

  async function dbDeleteTrack(id) {
    const db = await openDB();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(STORE_TRACKS, 'readwrite');
      tx.objectStore(STORE_TRACKS).delete(id);
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    });
  }

  async function dbClearTracks() {
    const db = await openDB();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(STORE_TRACKS, 'readwrite');
      tx.objectStore(STORE_TRACKS).clear();
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    });
  }

  async function dbGetAllTracks() {
    const db = await openDB();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(STORE_TRACKS, 'readonly');
      const req = tx.objectStore(STORE_TRACKS).getAll();
      req.onsuccess = () => resolve(req.result || []);
      req.onerror = () => reject(req.error);
    });
  }

  // --- State ---
  const PREFS_KEY = 'wusper_music_prefs_v1';
  const loadPrefs = () => {
    try {
      return JSON.parse(localStorage.getItem(PREFS_KEY) || '{}');
    } catch {
      return {};
    }
  };
  const savePrefs = () => {
    localStorage.setItem(PREFS_KEY, JSON.stringify({
      theme: state.theme,
      volume: state.volume,
      shuffle: state.shuffle,
      repeat: state.repeat,
      speedIdx: state.speedIdx,
      eqIdx: state.eqIdx,
      sortMode: state.sortMode
    }));
  };

  const SPEEDS = [1.0, 1.25, 1.5, 2.0, 0.75];
  const EQ_PRESETS = [
    { name: '原音', low: 0, mid: 0, high: 0 },
    { name: '重低音', low: 6, mid: -1, high: 1 },
    { name: '人聲', low: -2, mid: 5, high: 2 },
    { name: '清澈', low: 1, mid: 1, high: 6 }
  ];
  const TIMERS = [0, 15, 30, 60];
  const SORT_MODES = [
    { key: 'newest', label: '最新' },
    { key: 'title', label: '名稱' },
    { key: 'duration', label: '時長' }
  ];

  const prefs = loadPrefs();
  const state = {
    tracks: [],
    queue: [],
    currentId: null,
    tab: 'all',
    search: '',
    theme: prefs.theme || 'dark',
    volume: typeof prefs.volume === 'number' ? prefs.volume : 0.85,
    muted: false,
    shuffle: !!prefs.shuffle,
    repeat: prefs.repeat || 'all', // 'off' | 'all' | 'one'
    speedIdx: prefs.speedIdx || 0,
    eqIdx: prefs.eqIdx || 0,
    timerIdx: 0,
    timerEndAt: 0,
    sortMode: prefs.sortMode || 'newest',
    isSeeking: false
  };

  const objectUrls = new Map();

  // --- DOM Elements ---
  const $ = (id) => document.getElementById(id);
  const audio = $('audioEl');
  const trackListEl = $('trackList');
  const emptyStateEl = $('emptyState');
  const dropZoneEl = $('dropZone');
  const seekBar = $('seekBar');
  const volumeBar = $('volumeBar');
  const canvas = $('visualizer');
  const ctx2d = canvas.getContext('2d');

  // --- Web Audio API (Visualizer + 3-Band EQ) ---
  let audioCtx = null;
  let analyser = null;
  let lowFilter = null;
  let midFilter = null;
  let highFilter = null;
  let freqData = null;

  function ensureAudioGraph() {
    if (audioCtx) {
      if (audioCtx.state === 'suspended') audioCtx.resume().catch(() => {});
      return;
    }
    const AC = window.AudioContext || window.webkitAudioContext;
    if (!AC) return;
    try {
      audioCtx = new AC();
      const src = audioCtx.createMediaElementSource(audio);
      lowFilter = audioCtx.createBiquadFilter();
      lowFilter.type = 'lowshelf';
      lowFilter.frequency.value = 180;

      midFilter = audioCtx.createBiquadFilter();
      midFilter.type = 'peaking';
      midFilter.frequency.value = 1200;
      midFilter.Q.value = 1.0;

      highFilter = audioCtx.createBiquadFilter();
      highFilter.type = 'highshelf';
      highFilter.frequency.value = 4200;

      analyser = audioCtx.createAnalyser();
      analyser.fftSize = 128;
      analyser.smoothingTimeConstant = 0.82;
      freqData = new Uint8Array(analyser.frequencyBinCount);

      src.connect(lowFilter);
      lowFilter.connect(midFilter);
      midFilter.connect(highFilter);
      highFilter.connect(analyser);
      analyser.connect(audioCtx.destination);
      applyEq();
    } catch {
      // Fallback gracefully if CORS stream blocks WebAudio graph
    }
  }

  function applyEq() {
    const preset = EQ_PRESETS[state.eqIdx];
    $('eqLabel').textContent = preset.name;
    $('btnEq').classList.toggle('active', state.eqIdx !== 0);
    if (lowFilter && midFilter && highFilter) {
      lowFilter.gain.value = preset.low;
      midFilter.gain.value = preset.mid;
      highFilter.gain.value = preset.high;
    }
  }

  // --- Minimalist Monochrome Streamlined Visualizer ---
  function drawVisualizer() {
    requestAnimationFrame(drawVisualizer);
    const w = canvas.width;
    const h = canvas.height;
    ctx2d.clearRect(0, 0, w, h);

    const isLight = document.documentElement.getAttribute('data-theme') === 'light';
    const barColor = isLight ? '#0A0A0A' : '#FFFFFF';
    const mutedColor = isLight ? 'rgba(10,10,10,0.16)' : 'rgba(255,255,255,0.16)';

    const bars = 36;
    const gap = 6;
    const totalW = w - 48;
    const barW = Math.max(4, (totalW - gap * (bars - 1)) / bars);
    const startX = (w - (bars * barW + (bars - 1) * gap)) / 2;
    const centerY = h / 2;

    if (analyser && !audio.paused) {
      analyser.getByteFrequencyData(freqData);
    }

    for (let i = 0; i < bars; i++) {
      let amp = 0.08;
      if (analyser && !audio.paused && freqData) {
        const idx = Math.floor((i / bars) * (freqData.length * 0.72));
        amp = Math.max(0.08, (freqData[idx] || 0) / 255);
      } else if (!audio.paused) {
        const t = performance.now() / 320;
        amp = 0.14 + 0.28 * Math.abs(Math.sin(t + i * 0.35));
      } else {
        amp = 0.06 + 0.04 * Math.sin(i * 0.45);
      }

      const barH = Math.max(6, amp * (h * 0.68));
      const x = startX + i * (barW + gap);
      const y = centerY - barH / 2;
      const r = barW / 2;

      ctx2d.fillStyle = audio.paused ? mutedColor : barColor;
      ctx2d.beginPath();
      ctx2d.roundRect(x, y, barW, barH, r);
      ctx2d.fill();
    }
  }

  // --- Utilities ---
  function fmtTime(sec) {
    if (!Number.isFinite(sec) || sec < 0) return '0:00';
    const m = Math.floor(sec / 60);
    const s = Math.floor(sec % 60);
    return `${m}:${s < 10 ? '0' : ''}${s}`;
  }

  function toast(msg) {
    const el = $('toast');
    el.textContent = msg;
    el.classList.remove('hidden');
    clearTimeout(toast._t);
    toast._t = setTimeout(() => el.classList.add('hidden'), 2200);
  }

  function parseFileMeta(file) {
    const raw = file.name.replace(/\.[^/.]+$/, '');
    const ext = (file.name.split('.').pop() || 'AUDIO').toUpperCase().slice(0, 5);
    const parts = raw.split(/\s+-\s+/);
    if (parts.length >= 2) {
      return { artist: parts[0].trim(), title: parts.slice(1).join(' - ').trim(), format: ext };
    }
    return { artist: '本機音樂', title: raw.trim() || '未命名音軌', format: ext };
  }

  function getTrackSrc(track) {
    if (track.url) return track.url;
    if (objectUrls.has(track.id)) return objectUrls.get(track.id);
    if (track.blob) {
      const u = URL.createObjectURL(track.blob);
      objectUrls.set(track.id, u);
      return u;
    }
    return '';
  }

  function probeDuration(src) {
    return new Promise((resolve) => {
      const a = new Audio();
      a.preload = 'metadata';
      const done = (d) => {
        a.src = '';
        resolve(Number.isFinite(d) ? d : 0);
      };
      a.onloadedmetadata = () => done(a.duration);
      a.onerror = () => done(0);
      a.src = src;
    });
  }

  // --- Offline Demo Synth WAV Generator (Zero Network Needed) ---
  function createSynthWavBlob(freqSeq, durationSec) {
    const sampleRate = 22050;
    const totalSamples = Math.floor(sampleRate * durationSec);
    const buffer = new ArrayBuffer(44 + totalSamples * 2);
    const view = new DataView(buffer);

    const writeStr = (off, s) => { for (let i = 0; i < s.length; i++) view.setUint8(off + i, s.charCodeAt(i)); };
    writeStr(0, 'RIFF');
    view.setUint32(4, 36 + totalSamples * 2, true);
    writeStr(8, 'WAVE');
    writeStr(12, 'fmt ');
    view.setUint32(16, 16, true);
    view.setUint16(20, 1, true);
    view.setUint16(22, 1, true);
    view.setUint32(24, sampleRate, true);
    view.setUint32(28, sampleRate * 2, true);
    view.setUint16(32, 2, true);
    view.setUint16(34, 16, true);
    writeStr(36, 'data');
    view.setUint32(40, totalSamples * 2, true);

    const stepDur = durationSec / freqSeq.length;
    for (let i = 0; i < totalSamples; i++) {
      const t = i / sampleRate;
      const stepIdx = Math.min(freqSeq.length - 1, Math.floor(t / stepDur));
      const localT = t - stepIdx * stepDur;
      const f = freqSeq[stepIdx];
      const env = Math.min(1, localT * 12) * Math.exp(-localT * 1.6);
      const pad = 0.22 * Math.sin(2 * Math.PI * (f * 0.5) * t);
      const tone = 0.48 * Math.sin(2 * Math.PI * f * t) + 0.14 * Math.sin(2 * Math.PI * f * 2 * t);
      const fadeOut = t > durationSec - 1.2 ? Math.max(0, (durationSec - t) / 1.2) : 1;
      const sample = Math.max(-1, Math.min(1, (tone * env + pad) * 0.55 * fadeOut));
      view.setInt16(44 + i * 2, sample * 32767, true);
    }
    return new Blob([buffer], { type: 'audio/wav' });
  }

  async function addDemoTracks() {
    const demos = [
      {
        id: 'demo-nocturne-pulse',
        title: 'Nocturne Pulse (Demo)',
        artist: 'Wusper Synth',
        format: 'WAV',
        blob: createSynthWavBlob([220, 261.63, 329.63, 293.66, 220, 261.63, 392.0, 329.63], 18)
      },
      {
        id: 'demo-monochrome-drift',
        title: 'Monochrome Drift (Demo)',
        artist: 'Wusper Synth',
        format: 'WAV',
        blob: createSynthWavBlob([196, 246.94, 293.66, 392, 329.63, 293.66, 246.94, 196], 18)
      }
    ];

    let added = 0;
    for (const d of demos) {
      if (state.tracks.some((t) => t.id === d.id)) continue;
      const record = {
        ...d,
        duration: 18,
        favorite: false,
        addedAt: Date.now() + added
      };
      await dbPutTrack(record);
      state.tracks.push(record);
      added++;
    }
    render();
    if (added > 0) {
      toast(`已加入 ${added} 首離線示範音軌`);
      if (!state.currentId) playTrackById(demos[0].id);
    } else {
      toast('示範音軌已在播放庫中');
      playTrackById(demos[0].id);
    }
  }

  // --- Media Session API (Background & Lock Screen Controls) ---
  function updateMediaSession(track) {
    if (!('mediaSession' in navigator) || !track) return;
    navigator.mediaSession.metadata = new MediaMetadata({
      title: track.title,
      artist: track.artist || 'Wusper Music',
      album: 'Wusper Music · Mono',
      artwork: [
        { src: '/icon.svg', sizes: '512x512', type: 'image/svg+xml' }
      ]
    });
    navigator.mediaSession.playbackState = audio.paused ? 'paused' : 'playing';
  }

  function setupMediaSessionHandlers() {
    if (!('mediaSession' in navigator)) return;
    const bind = (action, fn) => {
      try { navigator.mediaSession.setActionHandler(action, fn); } catch {}
    };
    bind('play', () => togglePlay(true));
    bind('pause', () => togglePlay(false));
    bind('previoustrack', () => playAdjacent(-1));
    bind('nexttrack', () => playAdjacent(1));
    bind('seekto', (details) => {
      if (typeof details.seekTime === 'number' && Number.isFinite(audio.duration)) {
        audio.currentTime = Math.max(0, Math.min(audio.duration, details.seekTime));
      }
    });
    bind('seekbackward', (d) => {
      audio.currentTime = Math.max(0, audio.currentTime - (d.seekOffset || 10));
    });
    bind('seekforward', (d) => {
      audio.currentTime = Math.min(audio.duration || 0, audio.currentTime + (d.seekOffset || 10));
    });
  }

  // --- Playback Engine ---
  function getVisibleTracks() {
    let list;
    if (state.tab === 'favorites') {
      list = state.tracks.filter((t) => t.favorite);
    } else if (state.tab === 'queue') {
      list = state.queue
        .map((id) => state.tracks.find((t) => t.id === id))
        .filter(Boolean);
    } else {
      list = [...state.tracks];
    }

    const q = state.search.trim().toLowerCase();
    if (q) {
      list = list.filter((t) =>
        t.title.toLowerCase().includes(q) ||
        (t.artist || '').toLowerCase().includes(q) ||
        (t.format || '').toLowerCase().includes(q)
      );
    }

    if (state.tab !== 'queue') {
      if (state.sortMode === 'title') {
        list.sort((a, b) => a.title.localeCompare(b.title, 'zh-Hant'));
      } else if (state.sortMode === 'duration') {
        list.sort((a, b) => (b.duration || 0) - (a.duration || 0));
      } else {
        list.sort((a, b) => (b.addedAt || 0) - (a.addedAt || 0));
      }
    }
    return list;
  }

  async function playTrackById(id) {
    const track = state.tracks.find((t) => t.id === id);
    if (!track) return;

    ensureAudioGraph();
    state.currentId = id;
    const src = getTrackSrc(track);
    if (audio.src !== src) {
      audio.src = src;
    }
    audio.playbackRate = SPEEDS[state.speedIdx];
    audio.volume = state.muted ? 0 : state.volume;

    try {
      await audio.play();
    } catch {
      toast('請點擊播放按鈕以啟動音訊');
    }

    updateNowPlayingUI(track);
    updateMediaSession(track);
    renderTrackList();
  }

  function togglePlay(forceState) {
    if (!state.currentId) {
      const list = getVisibleTracks();
      if (list.length > 0) {
        playTrackById(list[0].id);
      } else {
        toast('請先匯入音訊或試聽示範音軌');
      }
      return;
    }
    ensureAudioGraph();
    const shouldPlay = typeof forceState === 'boolean' ? forceState : audio.paused;
    if (shouldPlay) {
      audio.play().catch(() => {});
    } else {
      audio.pause();
    }
  }

  function playAdjacent(delta) {
    // Consume explicit queue first when moving forward
    if (delta > 0 && state.queue.length > 0) {
      const nextId = state.queue.shift();
      renderCounts();
      if (state.tracks.some((t) => t.id === nextId)) {
        playTrackById(nextId);
        return;
      }
    }

    const pool = state.tab === 'favorites'
      ? state.tracks.filter((t) => t.favorite)
      : state.tracks;
    if (pool.length === 0) return;

    if (state.shuffle && pool.length > 1) {
      const candidates = pool.filter((t) => t.id !== state.currentId);
      const pick = candidates[Math.floor(Math.random() * candidates.length)];
      playTrackById(pick.id);
      return;
    }

    const idx = pool.findIndex((t) => t.id === state.currentId);
    let nextIdx = idx + delta;
    if (nextIdx >= pool.length) {
      if (state.repeat === 'off') {
        audio.pause();
        return;
      }
      nextIdx = 0;
    } else if (nextIdx < 0) {
      nextIdx = pool.length - 1;
    }
    playTrackById(pool[nextIdx].id);
  }

  // --- Import Handlers ---
  async function importFiles(fileList) {
    const files = Array.from(fileList || []).filter((f) =>
      f.type.startsWith('audio/') || /\.(mp3|flac|wav|m4a|ogg|aac|opus|webm)$/i.test(f.name)
    );
    if (files.length === 0) {
      toast('未偵測到支援的音訊檔案');
      return;
    }

    let firstAddedId = null;
    for (const file of files) {
      const meta = parseFileMeta(file);
      const id = `local-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
      const tempUrl = URL.createObjectURL(file);
      objectUrls.set(id, tempUrl);
      const duration = await probeDuration(tempUrl);

      const record = {
        id,
        title: meta.title,
        artist: meta.artist,
        format: meta.format,
        duration,
        favorite: false,
        addedAt: Date.now(),
        blob: file
      };
      await dbPutTrack(record);
      state.tracks.unshift(record);
      if (!firstAddedId) firstAddedId = id;
    }

    render();
    toast(`已匯入 ${files.length} 首音樂`);
    if (!state.currentId && firstAddedId) {
      playTrackById(firstAddedId);
    }
  }

  async function addStreamUrl(url, customTitle) {
    const cleanUrl = url.trim();
    if (!cleanUrl) return;
    let fallbackTitle = '網路音訊串流';
    try {
      const u = new URL(cleanUrl);
      const seg = decodeURIComponent(u.pathname.split('/').pop() || '');
      if (seg) fallbackTitle = seg.replace(/\.[^/.]+$/, '');
    } catch {}

    const id = `url-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
    const record = {
      id,
      title: (customTitle || '').trim() || fallbackTitle,
      artist: '串流來源',
      format: 'STREAM',
      duration: 0,
      favorite: false,
      addedAt: Date.now(),
      url: cleanUrl
    };
    await dbPutTrack(record);
    state.tracks.unshift(record);
    render();
    toast('已新增串流音訊');
    playTrackById(id);
  }

  // --- UI Rendering ---
  function renderCounts() {
    $('countAll').textContent = state.tracks.length;
    $('countFav').textContent = state.tracks.filter((t) => t.favorite).length;
    $('countQueue').textContent = state.queue.length;
  }

  function updateNowPlayingUI(track) {
    if (!track) {
      $('nowTitle').textContent = '尚未播放曲目';
      $('nowArtist').textContent = '匯入音訊或點選列表開始播放';
      $('formatBadge').querySelector('span').textContent = 'READY';
      $('btnNowFav').classList.remove('fav-on');
      return;
    }
    $('nowTitle').textContent = track.title;
    $('nowArtist').textContent = track.artist || '未知演出者';
    $('formatBadge').querySelector('span').textContent = track.format || 'AUDIO';
    $('btnNowFav').classList.toggle('fav-on', !!track.favorite);
  }

  function updatePlayButtonUI() {
    const isPlaying = !audio.paused && !!state.currentId;
    $('icoPlay').innerHTML = isPlaying
      ? '<rect x="6" y="4.5" width="4.2" height="15" rx="1.6" fill="currentColor" stroke="none"/><rect x="13.8" y="4.5" width="4.2" height="15" rx="1.6" fill="currentColor" stroke="none"/>'
      : '<path d="M7 4.5l13 7.5-13 7.5v-15z" fill="currentColor" stroke="none"/>';

    if ('mediaSession' in navigator && state.currentId) {
      navigator.mediaSession.playbackState = isPlaying ? 'playing' : 'paused';
    }
    renderTrackList();
  }

  function renderTrackList() {
    const list = getVisibleTracks();
    emptyStateEl.classList.toggle('hidden', list.length > 0);
    trackListEl.innerHTML = '';

    for (const track of list) {
      const isCurrent = track.id === state.currentId;
      const isPlaying = isCurrent && !audio.paused;

      const li = document.createElement('li');
      li.className = `track-item${isCurrent ? ' active' : ''}`;
      li.dataset.id = track.id;

      const leadingHtml = isCurrent
        ? `<span class="eq-bars${isPlaying ? '' : ' paused'}" aria-hidden="true"><i></i><i></i><i></i></span>`
        : `<svg class="ico" viewBox="0 0 24 24"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>`;

      li.innerHTML = `
        <div class="track-leading">${leadingHtml}</div>
        <div class="track-info">
          <div class="track-title"></div>
          <div class="track-sub">
            <span class="fmt-tag"></span>
            <span class="artist-text"></span>
          </div>
        </div>
        <span class="track-dur">${track.duration ? fmtTime(track.duration) : 'LIVE'}</span>
        <div class="track-actions">
          <button class="icon-btn act-fav${track.favorite ? ' fav-on' : ''}" title="最愛" aria-label="最愛">
            <svg class="ico xs" viewBox="0 0 24 24"><path d="M20.84 4.61a5.5 5.5 0 0 0-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 0 0-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 0 0 0-7.78z"/></svg>
          </button>
          <button class="icon-btn act-queue" title="加入佇列" aria-label="加入佇列">
            <svg class="ico xs" viewBox="0 0 24 24"><path d="M4 6h16M4 12h10M4 18h10M18 14v6M15 17h6"/></svg>
          </button>
          <button class="icon-btn act-del" title="移除" aria-label="移除">
            <svg class="ico xs" viewBox="0 0 24 24"><path d="M18 6L6 18M6 6l12 12"/></svg>
          </button>
        </div>
      `;

      li.querySelector('.track-title').textContent = track.title;
      li.querySelector('.fmt-tag').textContent = track.format || 'AUDIO';
      li.querySelector('.artist-text').textContent = track.artist || '本機音樂';

      li.addEventListener('click', (e) => {
        if (e.target.closest('.track-actions')) return;
        if (isCurrent) togglePlay();
        else playTrackById(track.id);
      });

      li.querySelector('.act-fav').addEventListener('click', async () => {
        track.favorite = !track.favorite;
        await dbPutTrack(track);
        if (state.currentId === track.id) updateNowPlayingUI(track);
        render();
      });

      li.querySelector('.act-queue').addEventListener('click', () => {
        state.queue.push(track.id);
        renderCounts();
        toast(`已加入佇列：${track.title}`);
      });

      li.querySelector('.act-del').addEventListener('click', async () => {
        if (state.tab === 'queue') {
          const qi = state.queue.indexOf(track.id);
          if (qi > -1) state.queue.splice(qi, 1);
          render();
          return;
        }
        await dbDeleteTrack(track.id);
        state.tracks = state.tracks.filter((t) => t.id !== track.id);
        state.queue = state.queue.filter((qid) => qid !== track.id);
        if (objectUrls.has(track.id)) {
          URL.revokeObjectURL(objectUrls.get(track.id));
          objectUrls.delete(track.id);
        }
        if (state.currentId === track.id) {
          audio.pause();
          audio.removeAttribute('src');
          state.currentId = null;
          updateNowPlayingUI(null);
        }
        render();
        toast('已移除曲目');
      });

      trackListEl.appendChild(li);
    }
  }

  function applyTheme() {
    document.documentElement.setAttribute('data-theme', state.theme);
    $('metaThemeColor').setAttribute('content', state.theme === 'dark' ? '#080808' : '#F5F5F5');
    $('icoTheme').innerHTML = state.theme === 'dark'
      ? '<circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M4.93 19.07l1.41-1.41M17.66 6.34l1.41-1.41"/>'
      : '<path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/>';
  }

  function applyModeButtons() {
    $('btnShuffle').classList.toggle('active', state.shuffle);
    $('btnRepeat').classList.toggle('active', state.repeat !== 'off');
    $('icoRepeat').innerHTML = state.repeat === 'one'
      ? '<path d="M17 1l4 4-4 4"/><path d="M3 11V9a4 4 0 0 1 4-4h14"/><path d="M7 23l-4-4 4-4"/><path d="M21 13v2a4 4 0 0 1-4 4H3"/><path d="M11 10h1v4"/>'
      : '<path d="M17 1l4 4-4 4"/><path d="M3 11V9a4 4 0 0 1 4-4h14"/><path d="M7 23l-4-4 4-4"/><path d="M21 13v2a4 4 0 0 1-4 4H3"/>';

    const spd = SPEEDS[state.speedIdx];
    $('speedLabel').textContent = `${spd.toFixed(spd % 1 === 0 ? 1 : 2)}×`;
    $('btnSpeed').classList.toggle('active', spd !== 1.0);

    const sortObj = SORT_MODES.find((s) => s.key === state.sortMode) || SORT_MODES[0];
    $('sortLabel').textContent = sortObj.label;

    const pct = Math.round((state.muted ? 0 : state.volume) * 100);
    volumeBar.value = pct;
    $('volPct').textContent = `${pct}%`;
    $('icoVolume').innerHTML = pct === 0
      ? '<path d="M11 5L6 9H2v6h4l5 4V5z"/><path d="M23 9l-6 6M17 9l6 6"/>'
      : '<path d="M11 5L6 9H2v6h4l5 4V5z"/><path d="M15.54 8.46a5 5 0 0 1 0 7.07M19.07 4.93a10 10 0 0 1 0 14.14"/>';
  }

  function render() {
    renderCounts();
    renderTrackList();
    applyModeButtons();
  }

  // --- Sleep Timer Loop ---
  setInterval(() => {
    if (!state.timerEndAt) return;
    const rem = state.timerEndAt - Date.now();
    if (rem <= 0) {
      state.timerEndAt = 0;
      state.timerIdx = 0;
      $('timerLabel').textContent = '定時';
      $('btnTimer').classList.remove('active');
      audio.pause();
      toast('睡眠定時結束，已自動暫停');
    } else {
      const m = Math.ceil(rem / 60000);
      $('timerLabel').textContent = `${m}m`;
    }
  }, 5000);

  // --- Events ---
  $('btnImportFiles').onclick = () => $('fileInput').click();
  $('btnEmptyImport').onclick = () => $('fileInput').click();
  $('btnImportFolder').onclick = () => $('folderInput').click();
  $('fileInput').onchange = (e) => { importFiles(e.target.files); e.target.value = ''; };
  $('folderInput').onchange = (e) => { importFiles(e.target.files); e.target.value = ''; };

  $('btnDemo').onclick = addDemoTracks;
  $('btnEmptyDemo').onclick = addDemoTracks;

  $('btnTheme').onclick = () => {
    state.theme = state.theme === 'dark' ? 'light' : 'dark';
    applyTheme();
    savePrefs();
  };

  $('btnAddUrl').onclick = () => {
    $('urlModal').classList.remove('hidden');
    $('streamUrlInput').focus();
  };
  const closeModal = () => $('urlModal').classList.add('hidden');
  $('btnCloseModal').onclick = closeModal;
  $('btnCancelUrl').onclick = closeModal;
  $('urlModal').onclick = (e) => { if (e.target === $('urlModal')) closeModal(); };
  $('urlForm').onsubmit = async (e) => {
    e.preventDefault();
    await addStreamUrl($('streamUrlInput').value, $('streamTitleInput').value);
    $('urlForm').reset();
    closeModal();
  };

  document.querySelectorAll('.nav-pill').forEach((btn) => {
    btn.onclick = () => {
      document.querySelectorAll('.nav-pill').forEach((b) => {
        b.classList.remove('active');
        b.setAttribute('aria-selected', 'false');
      });
      btn.classList.add('active');
      btn.setAttribute('aria-selected', 'true');
      state.tab = btn.dataset.tab;
      renderTrackList();
    };
  });

  $('searchInput').oninput = (e) => {
    state.search = e.target.value;
    $('btnClearSearch').classList.toggle('hidden', !state.search);
    renderTrackList();
  };
  $('btnClearSearch').onclick = () => {
    state.search = '';
    $('searchInput').value = '';
    $('btnClearSearch').classList.add('hidden');
    renderTrackList();
  };

  $('btnSort').onclick = () => {
    const idx = SORT_MODES.findIndex((s) => s.key === state.sortMode);
    state.sortMode = SORT_MODES[(idx + 1) % SORT_MODES.length].key;
    savePrefs();
    render();
  };

  $('btnClearAll').onclick = async () => {
    if (state.tab === 'queue') {
      state.queue = [];
      render();
      toast('已清空播放佇列');
      return;
    }
    if (state.tracks.length === 0) return;
    if (!confirm('確定要清空本機播放庫嗎？')) return;
    await dbClearTracks();
    objectUrls.forEach((u) => URL.revokeObjectURL(u));
    objectUrls.clear();
    state.tracks = [];
    state.queue = [];
    state.currentId = null;
    audio.pause();
    audio.removeAttribute('src');
    updateNowPlayingUI(null);
    render();
    toast('已清空播放庫');
  };

  // Drag & Drop
  ['dragenter', 'dragover'].forEach((ev) => {
    dropZoneEl.addEventListener(ev, (e) => {
      e.preventDefault();
      dropZoneEl.classList.add('drag-over');
    });
  });
  ['dragleave', 'drop'].forEach((ev) => {
    dropZoneEl.addEventListener(ev, (e) => {
      e.preventDefault();
      dropZoneEl.classList.remove('drag-over');
    });
  });
  dropZoneEl.addEventListener('drop', (e) => {
    if (e.dataTransfer?.files?.length) importFiles(e.dataTransfer.files);
  });

  // Transport
  $('btnPlay').onclick = () => togglePlay();
  $('btnPrev').onclick = () => {
    if (audio.currentTime > 3) audio.currentTime = 0;
    else playAdjacent(-1);
  };
  $('btnNext').onclick = () => playAdjacent(1);

  $('btnShuffle').onclick = () => {
    state.shuffle = !state.shuffle;
    savePrefs();
    applyModeButtons();
    toast(state.shuffle ? '已開啟隨機播放' : '已關閉隨機播放');
  };

  $('btnRepeat').onclick = () => {
    const order = ['all', 'one', 'off'];
    state.repeat = order[(order.indexOf(state.repeat) + 1) % order.length];
    savePrefs();
    applyModeButtons();
    const label = state.repeat === 'one' ? '單曲循環' : state.repeat === 'all' ? '列表循環' : '關閉循環';
    toast(label);
  };

  $('btnSpeed').onclick = () => {
    state.speedIdx = (state.speedIdx + 1) % SPEEDS.length;
    audio.playbackRate = SPEEDS[state.speedIdx];
    savePrefs();
    applyModeButtons();
  };

  $('btnEq').onclick = () => {
    state.eqIdx = (state.eqIdx + 1) % EQ_PRESETS.length;
    ensureAudioGraph();
    applyEq();
    savePrefs();
    toast(`音效模式：${EQ_PRESETS[state.eqIdx].name}`);
  };

  $('btnTimer').onclick = () => {
    state.timerIdx = (state.timerIdx + 1) % TIMERS.length;
    const mins = TIMERS[state.timerIdx];
    if (mins === 0) {
      state.timerEndAt = 0;
      $('timerLabel').textContent = '定時';
      $('btnTimer').classList.remove('active');
      toast('已取消睡眠定時');
    } else {
      state.timerEndAt = Date.now() + mins * 60000;
      $('timerLabel').textContent = `${mins}m`;
      $('btnTimer').classList.add('active');
      toast(`將於 ${mins} 分鐘後暫停`);
    }
  };

  $('btnNowFav').onclick = async () => {
    const t = state.tracks.find((x) => x.id === state.currentId);
    if (!t) return;
    t.favorite = !t.favorite;
    await dbPutTrack(t);
    updateNowPlayingUI(t);
    render();
  };

  // Seek & Volume
  seekBar.oninput = () => {
    state.isSeeking = true;
    if (Number.isFinite(audio.duration)) {
      $('timeCurrent').textContent = fmtTime((seekBar.value / 1000) * audio.duration);
    }
  };
  seekBar.onchange = () => {
    if (Number.isFinite(audio.duration)) {
      audio.currentTime = (seekBar.value / 1000) * audio.duration;
    }
    state.isSeeking = false;
  };

  volumeBar.oninput = () => {
    state.volume = Number(volumeBar.value) / 100;
    state.muted = state.volume === 0;
    audio.volume = state.volume;
    savePrefs();
    applyModeButtons();
  };

  $('btnMute').onclick = () => {
    state.muted = !state.muted;
    audio.volume = state.muted ? 0 : state.volume;
    applyModeButtons();
  };

  // Audio Element Lifecycle
  audio.addEventListener('play', updatePlayButtonUI);
  audio.addEventListener('pause', updatePlayButtonUI);
  audio.addEventListener('timeupdate', () => {
    if (!state.isSeeking && Number.isFinite(audio.duration) && audio.duration > 0) {
      seekBar.value = Math.round((audio.currentTime / audio.duration) * 1000);
      $('timeCurrent').textContent = fmtTime(audio.currentTime);
      $('timeTotal').textContent = fmtTime(audio.duration);
    }
  });
  audio.addEventListener('loadedmetadata', () => {
    $('timeTotal').textContent = fmtTime(audio.duration);
    const t = state.tracks.find((x) => x.id === state.currentId);
    if (t && (!t.duration || t.duration === 0) && Number.isFinite(audio.duration)) {
      t.duration = audio.duration;
      dbPutTrack(t).catch(() => {});
      renderTrackList();
    }
  });
  audio.addEventListener('ended', () => {
    if (state.repeat === 'one') {
      audio.currentTime = 0;
      audio.play().catch(() => {});
    } else {
      playAdjacent(1);
    }
  });

  // Keyboard Shortcuts (Space, ArrowLeft/Right, M)
  document.addEventListener('keydown', (e) => {
    if (['INPUT', 'TEXTAREA'].includes(document.activeElement?.tagName)) return;
    if (e.code === 'Space') { e.preventDefault(); togglePlay(); }
    else if (e.code === 'ArrowRight') { audio.currentTime = Math.min(audio.duration || 0, audio.currentTime + 5); }
    else if (e.code === 'ArrowLeft') { audio.currentTime = Math.max(0, audio.currentTime - 5); }
    else if (e.key.toLowerCase() === 'm') { $('btnMute').click(); }
  });

  // --- Init ---
  async function init() {
    applyTheme();
    applyEq();
    applyModeButtons();
    setupMediaSessionHandlers();
    audio.volume = state.volume;

    if ('serviceWorker' in navigator) {
      navigator.serviceWorker.register('/sw.js').catch(() => {});
    }

    try {
      const saved = await dbGetAllTracks();
      state.tracks = saved.sort((a, b) => (b.addedAt || 0) - (a.addedAt || 0));
    } catch {}
    render();
    drawVisualizer();
  }

  init();
})();
