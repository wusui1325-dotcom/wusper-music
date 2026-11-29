(() => {
  'use strict';

  // --- IndexedDB Persistence ---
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

  // --- Pure JS Binary Audio Header Inspector ---
  async function inspectAudioHeader(blob, filename = '') {
    const ext = (filename.split('.').pop() || '').toLowerCase();
    const info = {
      format: ext ? ext.toUpperCase().slice(0, 5) : 'AUDIO',
      sampleRate: 0,
      bitDepth: 0,
      bitrateKbps: 0,
      channels: 0,
      isLossless: false,
      isDolby: false,
      qualityTier: ''
    };

    try {
      const slice = blob.slice(0, Math.min(blob.size, 262144));
      const buf = await slice.arrayBuffer();
      const bytes = new Uint8Array(buf);
      const dv = new DataView(buf);

      const ascii = (off, len) => {
        if (off + len > bytes.length) return '';
        let s = '';
        for (let i = 0; i < len; i++) s += String.fromCharCode(bytes[off + i]);
        return s;
      };

      if (bytes.length >= 42 && ascii(0, 4) === 'fLaC') {
        info.format = 'FLAC';
        info.isLossless = true;
        const b18 = bytes[18], b19 = bytes[19], b20 = bytes[20], b21 = bytes[21];
        info.sampleRate = (b18 << 12) | (b19 << 4) | (b20 >> 4);
        info.channels = ((b20 >> 1) & 0x07) + 1;
        info.bitDepth = (((b20 & 0x01) << 4) | (b21 >> 4)) + 1;
      } else if (bytes.length >= 44 && ascii(0, 4) === 'RIFF' && ascii(8, 4) === 'WAVE') {
        info.format = 'WAV';
        info.isLossless = true;
        let off = 12;
        while (off + 8 <= bytes.length) {
          const chunkId = ascii(off, 4);
          const chunkSize = dv.getUint32(off + 4, true);
          if (chunkId === 'fmt ' && off + 24 <= bytes.length) {
            info.channels = dv.getUint16(off + 10, true);
            info.sampleRate = dv.getUint32(off + 12, true);
            info.bitDepth = dv.getUint16(off + 22, true);
            break;
          }
          off += 8 + chunkSize + (chunkSize % 2);
        }
      } else if (bytes.length >= 40 && ascii(0, 4) === 'OggS') {
        const textHead = ascii(0, Math.min(bytes.length, 256));
        if (textHead.includes('OpusHead')) {
          info.format = 'OPUS';
          info.sampleRate = 48000;
        } else if (textHead.includes('vorbis')) {
          info.format = 'OGG';
          const idx = textHead.indexOf('vorbis');
          if (idx > 0 && idx + 15 < bytes.length) {
            info.channels = bytes[idx + 10];
            info.sampleRate = dv.getUint32(idx + 11, true);
          }
        }
      } else if (bytes.length >= 16 && ascii(4, 4) === 'ftyp') {
        const scanStr = ascii(0, Math.min(bytes.length, 65536));
        if (scanStr.includes('ec-3') || scanStr.includes('ac-3') || scanStr.includes('ac-4')) {
          info.format = scanStr.includes('ec-3') ? 'EAC3' : 'AC3';
          info.isDolby = true;
          info.sampleRate = 48000;
        } else if (scanStr.includes('alac')) {
          info.format = 'ALAC';
          info.isLossless = true;
          const pos = scanStr.indexOf('alac');
          if (pos > 0 && pos + 36 < bytes.length) {
            const sr = dv.getUint32(pos + 24, false) >>> 16;
            if (sr >= 8000 && sr <= 192000) info.sampleRate = sr;
          }
        } else {
          info.format = 'M4A';
        }
      } else if (bytes.length >= 8 && bytes[0] === 0x0B && bytes[1] === 0x77) {
        info.format = ext === 'ec3' || ext === 'eac3' ? 'EAC3' : 'AC3';
        info.isDolby = true;
        const fscod = (bytes[4] >> 6) & 0x03;
        info.sampleRate = [48000, 44100, 32000, 48000][fscod] || 48000;
      } else {
        let off = 0;
        if (bytes.length >= 10 && ascii(0, 3) === 'ID3') {
          const sz = ((bytes[6] & 0x7f) << 21) | ((bytes[7] & 0x7f) << 14) | ((bytes[8] & 0x7f) << 7) | (bytes[9] & 0x7f);
          off = 10 + sz;
        }
        const limit = Math.min(bytes.length - 4, off + 4096);
        for (let i = off; i < limit; i++) {
          if (bytes[i] === 0xff && (bytes[i + 1] & 0xe0) === 0xe0) {
            const verBits = (bytes[i + 1] >> 3) & 0x03;
            const layerBits = (bytes[i + 1] >> 1) & 0x03;
            const brIdx = (bytes[i + 2] >> 4) & 0x0f;
            const srIdx = (bytes[i + 2] >> 2) & 0x03;
            if (verBits === 3 && layerBits === 1 && srIdx < 3 && brIdx > 0 && brIdx < 15) {
              const mp3Rates = [44100, 48000, 32000];
              const mp3Brs = [0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320];
              info.format = 'MP3';
              info.sampleRate = mp3Rates[srIdx];
              info.bitrateKbps = mp3Brs[brIdx];
              break;
            }
          }
        }
      }
    } catch {}

    if (['flac', 'wav', 'alac', 'aiff', 'aif', 'wv', 'ape'].includes(ext)) info.isLossless = true;
    if (['ac3', 'ec3', 'eac3'].includes(ext)) info.isDolby = true;
    info.qualityTier = computeQualityTier(info);
    return info;
  }

  function computeQualityTier(info) {
    if (info.isDolby) return 'DOLBY';
    if (info.isLossless) {
      if ((info.sampleRate && info.sampleRate > 48000) || (info.bitDepth && info.bitDepth >= 24)) return 'HI-RES';
      return '無損';
    }
    if (info.bitrateKbps >= 256) return 'HQ';
    return info.format || 'AUDIO';
  }

  function formatSampleRate(sr, bitDepth, bitrateKbps) {
    const parts = [];
    if (bitDepth > 0) parts.push(`${bitDepth}-bit`);
    if (sr > 0) parts.push(`${(sr / 1000).toFixed(sr % 1000 === 0 ? 0 : 1)} kHz`);
    if (!bitDepth && bitrateKbps > 0) parts.push(`${bitrateKbps} kbps`);
    return parts.join(' · ');
  }

  // --- Preferences & Playlists Persistence ---
  const PREFS_KEY = 'wusper_music_prefs_v2';
  const PLAYLISTS_KEY = 'wusper_music_playlists_v1';

  const loadPrefs = () => {
    try { return JSON.parse(localStorage.getItem(PREFS_KEY) || '{}'); }
    catch { return {}; }
  };
  const savePrefs = () => {
    localStorage.setItem(PREFS_KEY, JSON.stringify({
      themeMode: state.themeMode,
      volume: state.volume,
      shuffle: state.shuffle,
      repeat: state.repeat,
      speedIdx: state.speedIdx,
      eqEnabled: state.eqEnabled,
      eqPreset: state.eqPreset,
      eqGains: state.eqGains,
      sortMode: state.sortMode
    }));
  };

  const loadPlaylists = () => {
    try {
      const arr = JSON.parse(localStorage.getItem(PLAYLISTS_KEY) || '[]');
      return Array.isArray(arr) ? arr : [];
    } catch { return []; }
  };
  const savePlaylists = () => {
    localStorage.setItem(PLAYLISTS_KEY, JSON.stringify(state.playlists));
  };

  const SPEEDS = [1.0, 1.25, 1.5, 2.0, 0.75];
  const EQ_BANDS = [
    { freq: 60, label: '60 Hz', type: 'lowshelf' },
    { freq: 230, label: '230 Hz', type: 'peaking' },
    { freq: 910, label: '910 Hz', type: 'peaking' },
    { freq: 3600, label: '3.6 kHz', type: 'peaking' },
    { freq: 14000, label: '14 kHz', type: 'highshelf' }
  ];
  const EQ_PRESETS = [
    { id: 'flat', name: '原音', gains: [0, 0, 0, 0, 0] },
    { id: 'bass', name: '重低音', gains: [6, 4, 0, 1, 2] },
    { id: 'vocal', name: '人聲', gains: [-2, 1, 5, 3, 1] },
    { id: 'crisp', name: '清澈', gains: [1, 0, 2, 4, 6] },
    { id: 'spatial', name: '劇院', gains: [4, 2, -1, 3, 5] },
    { id: 'night', name: '夜間', gains: [-3, 2, 3, 1, -2] }
  ];
  const TIMERS = [0, 15, 30, 60];
  const SORT_MODES = [
    { key: 'newest', label: '最新' },
    { key: 'title', label: '名稱' },
    { key: 'duration', label: '時長' }
  ];

  const prefs = loadPrefs();
  const savedPlaylists = loadPlaylists();
  const state = {
    tracks: [],
    playlists: savedPlaylists,
    activePlaylistId: savedPlaylists[0]?.id || null,
    pickerTrackId: null, // null when creating a standalone playlist
    queue: [],
    currentId: null,
    tab: 'all', // 'all' | 'favorites' | 'playlists' | 'queue'
    search: '',
    themeMode: prefs.themeMode || 'auto',
    volume: typeof prefs.volume === 'number' ? prefs.volume : 0.85,
    muted: false,
    shuffle: !!prefs.shuffle,
    repeat: prefs.repeat || 'all',
    speedIdx: prefs.speedIdx || 0,
    eqEnabled: prefs.eqEnabled !== undefined ? !!prefs.eqEnabled : true,
    eqPreset: prefs.eqPreset || 'flat',
    eqGains: Array.isArray(prefs.eqGains) && prefs.eqGains.length === 5 ? [...prefs.eqGains] : [0, 0, 0, 0, 0],
    timerIdx: 0,
    timerEndAt: 0,
    sortMode: prefs.sortMode || 'newest',
    isSeeking: false
  };

  const objectUrls = new Map();
  const systemDarkMQ = window.matchMedia('(prefers-color-scheme: dark)');

  // --- DOM ---
  const $ = (id) => document.getElementById(id);
  const audio = $('audioEl');
  const trackListEl = $('trackList');
  const emptyStateEl = $('emptyState');
  const dropZoneEl = $('dropZone');
  const seekBar = $('seekBar');
  const volumeBar = $('volumeBar');
  const canvas = $('visualizer');
  const ctx2d = canvas.getContext('2d');

  // --- Web Audio API (5-Band EQ + Visualizer) ---
  let audioCtx = null;
  let analyser = null;
  let eqFilters = [];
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
      eqFilters = EQ_BANDS.map((b) => {
        const f = audioCtx.createBiquadFilter();
        f.type = b.type;
        f.frequency.value = b.freq;
        f.Q.value = 1.0;
        f.gain.value = 0;
        return f;
      });
      analyser = audioCtx.createAnalyser();
      analyser.fftSize = 128;
      analyser.smoothingTimeConstant = 0.82;
      freqData = new Uint8Array(analyser.frequencyBinCount);

      let node = src;
      for (const f of eqFilters) { node.connect(f); node = f; }
      node.connect(analyser);
      analyser.connect(audioCtx.destination);
      applyEqGains();
    } catch {}
  }

  function applyEqGains() {
    if (eqFilters.length === 5) {
      eqFilters.forEach((f, i) => {
        f.gain.value = state.eqEnabled ? (state.eqGains[i] || 0) : 0;
      });
    }
    const isActive = state.eqEnabled && state.eqGains.some((g) => Math.abs(g) > 0.05);
    const presetObj = EQ_PRESETS.find((p) => p.id === state.eqPreset);
    $('eqLabel').textContent = !state.eqEnabled ? 'EQ 關閉' : (presetObj ? `EQ ${presetObj.name}` : 'EQ 自訂');
    $('btnEq').classList.toggle('active', isActive);
    $('eqToggleLabel').textContent = state.eqEnabled ? '開啟' : '關閉';
    $('btnEqToggle').classList.toggle('primary', state.eqEnabled);
  }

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

    if (analyser && !audio.paused) analyser.getByteFrequencyData(freqData);

    for (let i = 0; i < bars; i++) {
      let amp = 0.08;
      if (analyser && !audio.paused && freqData) {
        const idx = Math.floor((i / bars) * (freqData.length * 0.72));
        amp = Math.max(0.08, (freqData[idx] || 0) / 255);
      } else if (!audio.paused) {
        amp = 0.14 + 0.28 * Math.abs(Math.sin(performance.now() / 320 + i * 0.35));
      } else {
        amp = 0.06 + 0.04 * Math.sin(i * 0.45);
      }
      const barH = Math.max(6, amp * (h * 0.68));
      const x = startX + i * (barW + gap);
      const y = centerY - barH / 2;
      ctx2d.fillStyle = audio.paused ? mutedColor : barColor;
      ctx2d.beginPath();
      ctx2d.roundRect(x, y, barW, barH, barW / 2);
      ctx2d.fill();
    }
  }

  // --- Helpers ---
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
    if (parts.length >= 2) return { artist: parts[0].trim(), title: parts.slice(1).join(' - ').trim(), format: ext };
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
      const done = (d) => { a.src = ''; resolve(Number.isFinite(d) ? d : 0); };
      a.onloadedmetadata = () => done(a.duration);
      a.onerror = () => done(0);
      a.src = src;
    });
  }

  // --- Playlists Logic ---
  function getActivePlaylist() {
    return state.playlists.find((p) => p.id === state.activePlaylistId) || null;
  }

  function createPlaylist(name, initialTrackId = null) {
    const clean = name.trim();
    if (!clean) return null;
    const pl = {
      id: `pl-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
      name: clean,
      trackIds: initialTrackId ? [initialTrackId] : [],
      createdAt: Date.now()
    };
    state.playlists.unshift(pl);
    state.activePlaylistId = pl.id;
    savePlaylists();
    return pl;
  }

  function toggleTrackInPlaylist(plId, trackId) {
    const pl = state.playlists.find((p) => p.id === plId);
    if (!pl) return false;
    const idx = pl.trackIds.indexOf(trackId);
    if (idx > -1) {
      pl.trackIds.splice(idx, 1);
      savePlaylists();
      return false;
    } else {
      pl.trackIds.push(trackId);
      savePlaylists();
      return true;
    }
  }

  function openPlaylistModal(trackId = null) {
    state.pickerTrackId = trackId;
    $('plModalHeading').textContent = trackId ? '加入播放清單' : '建立與管理播放清單';
    renderPlaylistPicker();
    $('playlistModal').classList.remove('hidden');
    if (!trackId) $('newPlNameInput').focus();
  }

  function closePlaylistModal() {
    $('playlistModal').classList.add('hidden');
    $('newPlNameInput').value = '';
    state.pickerTrackId = null;
  }

  function renderPlaylistPicker() {
    const listEl = $('plPickerList');
    listEl.innerHTML = '';
    if (state.playlists.length === 0) {
      listEl.innerHTML = '<div style="font-size:12.5px;color:var(--fg-muted);padding:10px 4px;text-align:center;">尚無播放清單，請在下方輸入名稱建立</div>';
      return;
    }
    const tid = state.pickerTrackId;
    for (const pl of state.playlists) {
      const validCount = pl.trackIds.filter((id) => state.tracks.some((t) => t.id === id)).length;
      const inPl = tid ? pl.trackIds.includes(tid) : false;
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = `pl-picker-item${inPl ? ' in-pl' : ''}`;
      btn.innerHTML = `
        <span class="pl-picker-left">
          <svg class="ico xs" viewBox="0 0 24 24">${inPl ? '<path d="M5 12l5 5L20 7"/>' : '<path d="M3 6h14M3 12h14M3 18h8"/>'}</svg>
          <span></span>
        </span>
        <span class="pl-picker-count">${validCount} 首</span>
      `;
      btn.querySelector('.pl-picker-left span').textContent = pl.name;
      btn.onclick = () => {
        if (tid) {
          const added = toggleTrackInPlaylist(pl.id, tid);
          renderPlaylistPicker();
          render();
          toast(added ? `已加入「${pl.name}」` : `已從「${pl.name}」移除`);
        } else {
          state.activePlaylistId = pl.id;
          closePlaylistModal();
          render();
        }
      };
      listEl.appendChild(btn);
    }
  }

  function renderPlaylistBar() {
    const bar = $('playlistBar');
    bar.classList.toggle('hidden', state.tab !== 'playlists');
    if (state.tab !== 'playlists') return;

    const pillsEl = $('playlistPills');
    pillsEl.innerHTML = '';

    if (state.playlists.length > 0 && !getActivePlaylist()) {
      state.activePlaylistId = state.playlists[0].id;
    }

    const activePl = getActivePlaylist();
    $('btnPlayPlaylist').classList.toggle('hidden', !activePl);
    $('btnRenamePlaylist').classList.toggle('hidden', !activePl);
    $('btnDeletePlaylist').classList.toggle('hidden', !activePl);

    if (state.playlists.length === 0) {
      pillsEl.innerHTML = '<span style="font-size:12px;color:var(--fg-muted);padding-left:6px;">尚未建立任何播放清單</span>';
      return;
    }

    for (const pl of state.playlists) {
      const count = pl.trackIds.filter((id) => state.tracks.some((t) => t.id === id)).length;
      const b = document.createElement('button');
      b.type = 'button';
      b.className = `pl-pill${pl.id === state.activePlaylistId ? ' active' : ''}`;
      b.innerHTML = `<svg class="ico xs" viewBox="0 0 24 24"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/></svg><span></span><em>${count}</em>`;
      b.querySelector('span').textContent = pl.name;
      b.onclick = () => {
        state.activePlaylistId = pl.id;
        renderPlaylistBar();
        renderTrackList();
      };
      pillsEl.appendChild(b);
    }
  }

  // --- Offline 48kHz Lossless WAV Demo Generator ---
  function createSynthWavBlob(freqSeq, durationSec, sampleRate = 48000) {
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
      { id: 'demo-nocturne-48k', title: 'Nocturne Pulse (Demo)', artist: 'Wusper Synth', blob: createSynthWavBlob([220, 261.63, 329.63, 293.66, 220, 261.63, 392.0, 329.63], 18, 48000) },
      { id: 'demo-monochrome-48k', title: 'Monochrome Drift (Demo)', artist: 'Wusper Synth', blob: createSynthWavBlob([196, 246.94, 293.66, 392, 329.63, 293.66, 246.94, 196], 18, 48000) }
    ];
    let added = 0;
    for (const d of demos) {
      if (state.tracks.some((t) => t.id === d.id)) continue;
      const q = await inspectAudioHeader(d.blob, 'demo.wav');
      const record = {
        ...d, format: q.format, sampleRate: q.sampleRate, bitDepth: q.bitDepth, bitrateKbps: 768,
        isLossless: q.isLossless, isDolby: false, qualityTier: q.qualityTier,
        duration: 18, favorite: false, addedAt: Date.now() + added
      };
      await dbPutTrack(record);
      state.tracks.push(record);
      added++;
    }
    render();
    if (added > 0) {
      toast(`已加入 ${added} 首 48 kHz 無損示範音軌`);
      if (!state.currentId) playTrackById(demos[0].id);
    } else {
      playTrackById(demos[0].id);
    }
  }

  // --- Media Session ---
  function updateMediaSession(track) {
    if (!('mediaSession' in navigator) || !track) return;
    navigator.mediaSession.metadata = new MediaMetadata({
      title: track.title,
      artist: track.artist || 'Wusper Music',
      album: `${track.qualityTier || track.format || 'MONO'} · Wusper Music`,
      artwork: [{ src: '/icon.svg', sizes: '512x512', type: 'image/svg+xml' }]
    });
    navigator.mediaSession.playbackState = audio.paused ? 'paused' : 'playing';
  }

  function setupMediaSessionHandlers() {
    if (!('mediaSession' in navigator)) return;
    const bind = (action, fn) => { try { navigator.mediaSession.setActionHandler(action, fn); } catch {} };
    bind('play', () => togglePlay(true));
    bind('pause', () => togglePlay(false));
    bind('previoustrack', () => playAdjacent(-1));
    bind('nexttrack', () => playAdjacent(1));
    bind('seekto', (d) => { if (typeof d.seekTime === 'number' && Number.isFinite(audio.duration)) audio.currentTime = Math.max(0, Math.min(audio.duration, d.seekTime)); });
    bind('seekbackward', (d) => { audio.currentTime = Math.max(0, audio.currentTime - (d.seekOffset || 10)); });
    bind('seekforward', (d) => { audio.currentTime = Math.min(audio.duration || 0, audio.currentTime + (d.seekOffset || 10)); });
  }

  // --- Playback ---
  function getVisibleTracks() {
    let list;
    if (state.tab === 'favorites') {
      list = state.tracks.filter((t) => t.favorite);
    } else if (state.tab === 'playlists') {
      const pl = getActivePlaylist();
      list = pl ? pl.trackIds.map((id) => state.tracks.find((t) => t.id === id)).filter(Boolean) : [];
    } else if (state.tab === 'queue') {
      list = state.queue.map((id) => state.tracks.find((t) => t.id === id)).filter(Boolean);
    } else {
      list = [...state.tracks];
    }

    const q = state.search.trim().toLowerCase();
    if (q) {
      list = list.filter((t) =>
        t.title.toLowerCase().includes(q) ||
        (t.artist || '').toLowerCase().includes(q) ||
        (t.format || '').toLowerCase().includes(q) ||
        (t.qualityTier || '').toLowerCase().includes(q) ||
        formatSampleRate(t.sampleRate, t.bitDepth, t.bitrateKbps).toLowerCase().includes(q)
      );
    }

    if (state.tab !== 'queue' && state.tab !== 'playlists') {
      if (state.sortMode === 'title') list.sort((a, b) => a.title.localeCompare(b.title, 'zh-Hant'));
      else if (state.sortMode === 'duration') list.sort((a, b) => (b.duration || 0) - (a.duration || 0));
      else list.sort((a, b) => (b.addedAt || 0) - (a.addedAt || 0));
    }
    return list;
  }

  async function playTrackById(id) {
    const track = state.tracks.find((t) => t.id === id);
    if (!track) return;
    ensureAudioGraph();
    state.currentId = id;
    const src = getTrackSrc(track);
    if (audio.src !== src) audio.src = src;
    audio.playbackRate = SPEEDS[state.speedIdx];
    audio.volume = state.muted ? 0 : state.volume;

    try { await audio.play(); }
    catch { toast('此瀏覽器不支援該編碼或需點擊播放啟動'); }

    updateNowPlayingUI(track);
    updateMediaSession(track);
    renderTrackList();
  }

  function togglePlay(forceState) {
    if (!state.currentId) {
      const list = getVisibleTracks();
      if (list.length > 0) playTrackById(list[0].id);
      else toast('請先匯入音訊或試聽示範音軌');
      return;
    }
    ensureAudioGraph();
    const shouldPlay = typeof forceState === 'boolean' ? forceState : audio.paused;
    if (shouldPlay) audio.play().catch(() => {});
    else audio.pause();
  }

  function playAdjacent(delta) {
    if (delta > 0 && state.queue.length > 0) {
      const nextId = state.queue.shift();
      renderCounts();
      if (state.tracks.some((t) => t.id === nextId)) { playTrackById(nextId); return; }
    }

    let pool;
    if (state.tab === 'favorites') pool = state.tracks.filter((t) => t.favorite);
    else if (state.tab === 'playlists') {
      const pl = getActivePlaylist();
      pool = pl ? pl.trackIds.map((id) => state.tracks.find((t) => t.id === id)).filter(Boolean) : state.tracks;
    } else pool = state.tracks;

    if (pool.length === 0) return;

    if (state.shuffle && pool.length > 1) {
      const candidates = pool.filter((t) => t.id !== state.currentId);
      playTrackById(candidates[Math.floor(Math.random() * candidates.length)].id);
      return;
    }

    const idx = pool.findIndex((t) => t.id === state.currentId);
    let nextIdx = idx + delta;
    if (nextIdx >= pool.length) {
      if (state.repeat === 'off') { audio.pause(); return; }
      nextIdx = 0;
    } else if (nextIdx < 0) nextIdx = pool.length - 1;
    playTrackById(pool[nextIdx].id);
  }

  // --- Import ---
  async function importFiles(fileList) {
    const files = Array.from(fileList || []).filter((f) =>
      f.type.startsWith('audio/') || /\.(mp3|flac|wav|alac|aiff|aif|m4a|ogg|aac|opus|webm|ac3|ec3|eac3)$/i.test(f.name)
    );
    if (files.length === 0) { toast('未偵測到支援的音訊檔案'); return; }

    let firstAddedId = null;
    for (const file of files) {
      const meta = parseFileMeta(file);
      const q = await inspectAudioHeader(file, file.name);
      const id = `local-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
      const tempUrl = URL.createObjectURL(file);
      objectUrls.set(id, tempUrl);
      const duration = await probeDuration(tempUrl);

      if (!q.bitrateKbps && duration > 0) {
        q.bitrateKbps = Math.round((file.size * 8) / duration / 1000);
        q.qualityTier = computeQualityTier(q);
      }

      const record = {
        id, title: meta.title, artist: meta.artist, format: q.format || meta.format,
        sampleRate: q.sampleRate, bitDepth: q.bitDepth, bitrateKbps: q.bitrateKbps,
        isLossless: q.isLossless, isDolby: q.isDolby, qualityTier: q.qualityTier,
        duration, favorite: false, addedAt: Date.now(), blob: file
      };
      await dbPutTrack(record);
      state.tracks.unshift(record);
      if (!firstAddedId) firstAddedId = id;
    }
    render();
    toast(`已匯入 ${files.length} 首音樂`);
    if (!state.currentId && firstAddedId) playTrackById(firstAddedId);
  }

  async function addStreamUrl(url, customTitle) {
    const cleanUrl = url.trim();
    if (!cleanUrl) return;
    let fallbackTitle = '網路音訊串流';
    let ext = 'STREAM';
    try {
      const u = new URL(cleanUrl);
      const seg = decodeURIComponent(u.pathname.split('/').pop() || '');
      if (seg) {
        fallbackTitle = seg.replace(/\.[^/.]+$/, '');
        const e = seg.split('.').pop();
        if (e && e.length <= 5) ext = e.toUpperCase();
      }
    } catch {}

    const isLossless = ['FLAC', 'WAV', 'ALAC'].includes(ext);
    const isDolby = ['AC3', 'EC3', 'EAC3'].includes(ext);
    const id = `url-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
    const record = {
      id, title: (customTitle || '').trim() || fallbackTitle, artist: '串流來源', format: ext,
      sampleRate: 0, bitDepth: 0, bitrateKbps: 0, isLossless, isDolby,
      qualityTier: isDolby ? 'DOLBY' : isLossless ? '無損' : 'STREAM',
      duration: 0, favorite: false, addedAt: Date.now(), url: cleanUrl
    };
    await dbPutTrack(record);
    state.tracks.unshift(record);
    render();
    toast('已新增串流音訊');
    playTrackById(id);
  }

  // --- UI ---
  function renderCounts() {
    $('countAll').textContent = state.tracks.length;
    $('countFav').textContent = state.tracks.filter((t) => t.favorite).length;
    $('countPlaylists').textContent = state.playlists.length;
    $('countQueue').textContent = state.queue.length;
  }

  function updateNowPlayingUI(track) {
    const qBadge = $('qualityBadge');
    const srBadge = $('sampleRateBadge');
    if (!track) {
      $('nowTitle').textContent = '尚未播放曲目';
      $('nowArtist').textContent = '匯入音訊或點選列表開始播放';
      qBadge.querySelector('span').textContent = 'READY';
      qBadge.classList.remove('hi');
      srBadge.classList.add('hidden');
      $('btnNowFav').classList.remove('fav-on');
      return;
    }
    $('nowTitle').textContent = track.title;
    $('nowArtist').textContent = track.artist || '未知演出者';
    const tier = track.qualityTier || track.format || 'AUDIO';
    qBadge.querySelector('span').textContent = track.format && track.format !== tier ? `${tier} · ${track.format}` : tier;
    qBadge.classList.toggle('hi', !!(track.isLossless || track.isDolby));

    const srText = formatSampleRate(track.sampleRate || (audioCtx ? audioCtx.sampleRate : 0), track.bitDepth, track.bitrateKbps);
    if (srText) {
      srBadge.querySelector('span').textContent = srText;
      srBadge.classList.remove('hidden');
    } else srBadge.classList.add('hidden');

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
    const isPlTab = state.tab === 'playlists';
    const activePl = getActivePlaylist();

    if (list.length === 0) {
      emptyStateEl.classList.remove('hidden');
      if (isPlTab) {
        $('emptyTitle').textContent = activePl ? `「${activePl.name}」尚無曲目` : '建立你的專屬播放清單';
        $('emptyDesc').textContent = activePl
          ? '前往「全部音樂」點擊任一曲目右側的播放清單圖示即可加入此清單。'
          : '點擊上方「新建清單」建立清單，隨時整理你的無損與最愛曲目。';
        $('emptyActions').classList.add('hidden');
      } else {
        $('emptyTitle').textContent = '純粹聆聽，零干擾';
        $('emptyDesc').textContent = '拖放 FLAC / WAV / ALAC / Dolby (AC3/EC3) / MP3 / M4A / OGG 到此處，自動解析音質與取樣率，支援播放清單、5 段 EQ 與背景播放。';
        $('emptyActions').classList.remove('hidden');
      }
    } else {
      emptyStateEl.classList.add('hidden');
    }

    trackListEl.innerHTML = '';
    for (const track of list) {
      const isCurrent = track.id === state.currentId;
      const isPlaying = isCurrent && !audio.paused;
      const isHi = !!(track.isLossless || track.isDolby);
      const tier = track.qualityTier || track.format || 'AUDIO';
      const srText = formatSampleRate(track.sampleRate, track.bitDepth, track.bitrateKbps);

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
            <span class="fmt-tag${isHi ? ' hi' : ''}"></span>
            ${srText ? '<span class="sr-tag"></span>' : ''}
            <span class="artist-text"></span>
          </div>
        </div>
        <span class="track-dur">${track.duration ? fmtTime(track.duration) : 'LIVE'}</span>
        <div class="track-actions">
          <button class="icon-btn act-fav${track.favorite ? ' fav-on' : ''}" title="最愛" aria-label="最愛">
            <svg class="ico xs" viewBox="0 0 24 24"><path d="M20.84 4.61a5.5 5.5 0 0 0-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 0 0-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 0 0 0-7.78z"/></svg>
          </button>
          <button class="icon-btn act-pl" title="加入播放清單" aria-label="加入播放清單">
            <svg class="ico xs" viewBox="0 0 24 24"><path d="M3 6h14M3 12h14M3 18h8"/><path d="M19 15v6M16 18h6"/></svg>
          </button>
          <button class="icon-btn act-queue" title="加入佇列" aria-label="加入佇列">
            <svg class="ico xs" viewBox="0 0 24 24"><path d="M4 6h16M4 12h10M4 18h10"/><path d="M17 14l4 2.5-4 2.5v-5z"/></svg>
          </button>
          <button class="icon-btn act-del" title="${isPlTab ? '從此清單移除' : '移除'}" aria-label="移除">
            <svg class="ico xs" viewBox="0 0 24 24"><path d="M18 6L6 18M6 6l12 12"/></svg>
          </button>
        </div>
      `;

      li.querySelector('.track-title').textContent = track.title;
      li.querySelector('.fmt-tag').textContent = tier;
      if (srText) li.querySelector('.sr-tag').textContent = srText;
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

      li.querySelector('.act-pl').addEventListener('click', () => openPlaylistModal(track.id));

      li.querySelector('.act-queue').addEventListener('click', () => {
        state.queue.push(track.id);
        renderCounts();
        toast(`已加入佇列：${track.title}`);
      });

      li.querySelector('.act-del').addEventListener('click', async () => {
        if (state.tab === 'playlists' && activePl) {
          activePl.trackIds = activePl.trackIds.filter((id) => id !== track.id);
          savePlaylists();
          render();
          toast(`已從「${activePl.name}」移除`);
          return;
        }
        if (state.tab === 'queue') {
          const qi = state.queue.indexOf(track.id);
          if (qi > -1) state.queue.splice(qi, 1);
          render();
          return;
        }
        await dbDeleteTrack(track.id);
        state.tracks = state.tracks.filter((t) => t.id !== track.id);
        state.queue = state.queue.filter((qid) => qid !== track.id);
        state.playlists.forEach((pl) => { pl.trackIds = pl.trackIds.filter((id) => id !== track.id); });
        savePlaylists();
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

  // --- Theme ---
  function applyTheme() {
    const resolved = state.themeMode === 'auto' ? (systemDarkMQ.matches ? 'dark' : 'light') : state.themeMode;
    document.documentElement.setAttribute('data-theme', resolved);
    $('metaThemeColor').setAttribute('content', resolved === 'dark' ? '#080808' : '#F5F5F5');
    $('themeLabel').textContent = { auto: '自動', dark: '深色', light: '淺色' }[state.themeMode] || '自動';

    if (state.themeMode === 'auto') {
      $('icoTheme').innerHTML = '<circle cx="12" cy="12" r="9"/><path d="M12 3v18a9 9 0 0 0 0-18z" fill="currentColor" stroke="none"/>';
    } else if (state.themeMode === 'dark') {
      $('icoTheme').innerHTML = '<path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/>';
    } else {
      $('icoTheme').innerHTML = '<circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M4.93 19.07l1.41-1.41M17.66 6.34l1.41-1.41"/>';
    }
  }
  systemDarkMQ.addEventListener('change', () => { if (state.themeMode === 'auto') applyTheme(); });

  // --- EQ Modal ---
  function renderEqModal() {
    const presetsEl = $('eqPresets');
    presetsEl.innerHTML = '';
    for (const p of EQ_PRESETS) {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = `eq-preset-pill${state.eqPreset === p.id ? ' active' : ''}`;
      b.textContent = p.name;
      b.onclick = () => {
        state.eqPreset = p.id;
        state.eqGains = [...p.gains];
        state.eqEnabled = true;
        ensureAudioGraph();
        applyEqGains();
        savePrefs();
        renderEqModal();
      };
      presetsEl.appendChild(b);
    }

    const bandsEl = $('eqBands');
    bandsEl.innerHTML = '';
    EQ_BANDS.forEach((band, idx) => {
      const val = state.eqGains[idx] || 0;
      const row = document.createElement('div');
      row.className = 'eq-band-row';
      row.innerHTML = `
        <span class="eq-band-freq">${band.label}</span>
        <input type="range" class="capsule-slider eq-slider" min="-12" max="12" step="0.5" value="${val}" />
        <span class="eq-band-val">${val > 0 ? '+' : ''}${val.toFixed(1)} dB</span>
      `;
      const slider = row.querySelector('.eq-slider');
      const valEl = row.querySelector('.eq-band-val');
      slider.oninput = () => {
        const g = parseFloat(slider.value);
        state.eqGains[idx] = g;
        state.eqPreset = 'custom';
        state.eqEnabled = true;
        valEl.textContent = `${g > 0 ? '+' : ''}${g.toFixed(1)} dB`;
        ensureAudioGraph();
        applyEqGains();
        savePrefs();
        presetsEl.querySelectorAll('.eq-preset-pill').forEach((el) => el.classList.remove('active'));
      };
      bandsEl.appendChild(row);
    });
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
    renderPlaylistBar();
    renderTrackList();
    applyModeButtons();
    applyEqGains();
  }

  // --- Sleep Timer ---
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
      $('timerLabel').textContent = `${Math.ceil(rem / 60000)}m`;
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
    const order = ['auto', 'dark', 'light'];
    state.themeMode = order[(order.indexOf(state.themeMode) + 1) % order.length];
    applyTheme();
    savePrefs();
    toast({ auto: '主題：自動跟隨系統', dark: '主題：純黑模式', light: '主題：純白模式' }[state.themeMode]);
  };

  // Playlist events
  $('btnNewPlaylist').onclick = () => openPlaylistModal(null);
  $('btnClosePlModal').onclick = closePlaylistModal;
  $('playlistModal').onclick = (e) => { if (e.target === $('playlistModal')) closePlaylistModal(); };
  $('newPlForm').onsubmit = (e) => {
    e.preventDefault();
    const pl = createPlaylist($('newPlNameInput').value, state.pickerTrackId);
    if (!pl) return;
    $('newPlNameInput').value = '';
    if (state.pickerTrackId) {
      toast(`已建立「${pl.name}」並加入曲目`);
      renderPlaylistPicker();
    } else {
      toast(`已建立播放清單「${pl.name}」`);
      closePlaylistModal();
    }
    render();
  };

  $('btnPlayPlaylist').onclick = () => {
    const list = getVisibleTracks();
    if (list.length > 0) playTrackById(list[0].id);
    else toast('此播放清單尚無曲目');
  };

  $('btnRenamePlaylist').onclick = () => {
    const pl = getActivePlaylist();
    if (!pl) return;
    const nextName = prompt('輸入新的清單名稱：', pl.name);
    if (nextName && nextName.trim()) {
      pl.name = nextName.trim();
      savePlaylists();
      render();
      toast(`已更名為「${pl.name}」`);
    }
  };

  $('btnDeletePlaylist').onclick = () => {
    const pl = getActivePlaylist();
    if (!pl) return;
    if (!confirm(`確定要刪除播放清單「${pl.name}」嗎？（不會刪除本機音訊檔案）`)) return;
    state.playlists = state.playlists.filter((p) => p.id !== pl.id);
    state.activePlaylistId = state.playlists[0]?.id || null;
    savePlaylists();
    render();
    toast(`已刪除「${pl.name}」`);
  };

  $('btnNowAddPl').onclick = () => {
    if (!state.currentId) { toast('尚未播放曲目'); return; }
    openPlaylistModal(state.currentId);
  };

  // EQ Modal events
  const closeEq = () => $('eqModal').classList.add('hidden');
  $('btnEq').onclick = () => { renderEqModal(); $('eqModal').classList.remove('hidden'); };
  $('btnCloseEq').onclick = closeEq;
  $('btnEqDone').onclick = closeEq;
  $('eqModal').onclick = (e) => { if (e.target === $('eqModal')) closeEq(); };
  $('btnEqToggle').onclick = () => { state.eqEnabled = !state.eqEnabled; ensureAudioGraph(); applyEqGains(); savePrefs(); };
  $('btnEqReset').onclick = () => {
    state.eqPreset = 'flat';
    state.eqGains = [0, 0, 0, 0, 0];
    state.eqEnabled = true;
    ensureAudioGraph();
    applyEqGains();
    savePrefs();
    renderEqModal();
    toast('EQ 已重設為原音');
  };

  // URL Modal
  $('btnAddUrl').onclick = () => { $('urlModal').classList.remove('hidden'); $('streamUrlInput').focus(); };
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
      renderPlaylistBar();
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
    if (state.tab === 'queue') { state.queue = []; render(); toast('已清空播放佇列'); return; }
    if (state.tab === 'playlists') {
      const pl = getActivePlaylist();
      if (!pl || pl.trackIds.length === 0) return;
      if (!confirm(`確定要清空「${pl.name}」內的所有曲目嗎？`)) return;
      pl.trackIds = [];
      savePlaylists();
      render();
      toast(`已清空「${pl.name}」`);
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

  ['dragenter', 'dragover'].forEach((ev) => dropZoneEl.addEventListener(ev, (e) => { e.preventDefault(); dropZoneEl.classList.add('drag-over'); }));
  ['dragleave', 'drop'].forEach((ev) => dropZoneEl.addEventListener(ev, (e) => { e.preventDefault(); dropZoneEl.classList.remove('drag-over'); }));
  dropZoneEl.addEventListener('drop', (e) => { if (e.dataTransfer?.files?.length) importFiles(e.dataTransfer.files); });

  $('btnPlay').onclick = () => togglePlay();
  $('btnPrev').onclick = () => { if (audio.currentTime > 3) audio.currentTime = 0; else playAdjacent(-1); };
  $('btnNext').onclick = () => playAdjacent(1);

  $('btnShuffle').onclick = () => { state.shuffle = !state.shuffle; savePrefs(); applyModeButtons(); toast(state.shuffle ? '已開啟隨機播放' : '已關閉隨機播放'); };
  $('btnRepeat').onclick = () => {
    const order = ['all', 'one', 'off'];
    state.repeat = order[(order.indexOf(state.repeat) + 1) % order.length];
    savePrefs();
    applyModeButtons();
    toast(state.repeat === 'one' ? '單曲循環' : state.repeat === 'all' ? '列表循環' : '關閉循環');
  };
  $('btnSpeed').onclick = () => { state.speedIdx = (state.speedIdx + 1) % SPEEDS.length; audio.playbackRate = SPEEDS[state.speedIdx]; savePrefs(); applyModeButtons(); };
  $('btnTimer').onclick = () => {
    state.timerIdx = (state.timerIdx + 1) % TIMERS.length;
    const mins = TIMERS[state.timerIdx];
    if (mins === 0) { state.timerEndAt = 0; $('timerLabel').textContent = '定時'; $('btnTimer').classList.remove('active'); toast('已取消睡眠定時'); }
    else { state.timerEndAt = Date.now() + mins * 60000; $('timerLabel').textContent = `${mins}m`; $('btnTimer').classList.add('active'); toast(`將於 ${mins} 分鐘後暫停`); }
  };

  $('btnNowFav').onclick = async () => {
    const t = state.tracks.find((x) => x.id === state.currentId);
    if (!t) return;
    t.favorite = !t.favorite;
    await dbPutTrack(t);
    updateNowPlayingUI(t);
    render();
  };

  seekBar.oninput = () => { state.isSeeking = true; if (Number.isFinite(audio.duration)) $('timeCurrent').textContent = fmtTime((seekBar.value / 1000) * audio.duration); };
  seekBar.onchange = () => { if (Number.isFinite(audio.duration)) audio.currentTime = (seekBar.value / 1000) * audio.duration; state.isSeeking = false; };
  volumeBar.oninput = () => { state.volume = Number(volumeBar.value) / 100; state.muted = state.volume === 0; audio.volume = state.volume; savePrefs(); applyModeButtons(); };
  $('btnMute').onclick = () => { state.muted = !state.muted; audio.volume = state.muted ? 0 : state.volume; applyModeButtons(); };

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
    if (state.repeat === 'one') { audio.currentTime = 0; audio.play().catch(() => {}); }
    else playAdjacent(1);
  });

  document.addEventListener('keydown', (e) => {
    if (['INPUT', 'TEXTAREA'].includes(document.activeElement?.tagName)) return;
    if (e.code === 'Space') { e.preventDefault(); togglePlay(); }
    else if (e.code === 'ArrowRight') audio.currentTime = Math.min(audio.duration || 0, audio.currentTime + 5);
    else if (e.code === 'ArrowLeft') audio.currentTime = Math.max(0, audio.currentTime - 5);
    else if (e.key.toLowerCase() === 'm') $('btnMute').click();
  });

  async function init() {
    applyTheme();
    applyModeButtons();
    applyEqGains();
    setupMediaSessionHandlers();
    audio.volume = state.volume;
    if ('serviceWorker' in navigator) {
      navigator.serviceWorker.getRegistrations().then((regs) => regs.forEach((r) => r.unregister())).catch(() => {});
    }
    if ('caches' in window) {
      caches.keys().then((keys) => keys.forEach((k) => caches.delete(k))).catch(() => {});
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
