(() => {
  'use strict';

  // --- IndexedDB Persistence ---
  const DB_NAME = 'wusper_music_db';
  const DB_VER = 1;
  const STORE_TRACKS = 'tracks';
  const FAVORITES_PL_ID = '__favorites__';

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

  // --- Pure JS Binary Audio Header Inspector + Embedded Cover Art Extractor ---
  async function inspectAudioHeader(blob, filename = '') {
    const ext = (filename.split('.').pop() || '').toLowerCase();
    const info = {
      format: ext ? ext.toUpperCase().slice(0, 5) : 'AUDIO',
      sampleRate: 0,
      bitDepth: 0,
      bitrateKbps: 0,
      channels: 0,
      fileSize: blob ? blob.size : 0,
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

  async function extractEmbeddedCoverUrl(blob) {
    if (!blob) return null;
    try {
      const slice = blob.slice(0, Math.min(blob.size, 4 * 1024 * 1024));
      const buf = await slice.arrayBuffer();
      const bytes = new Uint8Array(buf);
      const dv = new DataView(buf);
      const ascii = (off, len) => {
        if (off + len > bytes.length) return '';
        let s = '';
        for (let i = 0; i < len; i++) s += String.fromCharCode(bytes[off + i]);
        return s;
      };

      // ID3v2 APIC
      if (bytes.length > 20 && ascii(0, 3) === 'ID3') {
        const ver = bytes[3];
        const tagSize = ((bytes[6] & 0x7f) << 21) | ((bytes[7] & 0x7f) << 14) | ((bytes[8] & 0x7f) << 7) | (bytes[9] & 0x7f);
        let off = 10;
        const end = Math.min(bytes.length, 10 + tagSize);
        while (off + 10 < end) {
          const fid = ascii(off, 4);
          if (!fid || fid[0] === '\0') break;
          const fsize = ver === 4
            ? ((bytes[off + 4] & 0x7f) << 21) | ((bytes[off + 5] & 0x7f) << 14) | ((bytes[off + 6] & 0x7f) << 7) | (bytes[off + 7] & 0x7f)
            : dv.getUint32(off + 4, false);
          if (fsize <= 0 || off + 10 + fsize > bytes.length) break;
          if (fid === 'APIC') {
            let p = off + 10;
            const enc = bytes[p++];
            let mimeEnd = p;
            while (mimeEnd < off + 10 + fsize && bytes[mimeEnd] !== 0) mimeEnd++;
            const mime = ascii(p, mimeEnd - p) || 'image/jpeg';
            p = mimeEnd + 2; // skip null + pic type
            if (enc === 1 || enc === 2) {
              while (p + 1 < off + 10 + fsize && !(bytes[p] === 0 && bytes[p + 1] === 0)) p += 2;
              p += 2;
            } else {
              while (p < off + 10 + fsize && bytes[p] !== 0) p++;
              p += 1;
            }
            const imgBytes = bytes.slice(p, off + 10 + fsize);
            if (imgBytes.length > 64) {
              return URL.createObjectURL(new Blob([imgBytes], { type: mime }));
            }
          }
          off += 10 + fsize;
        }
      }

      // FLAC METADATA_BLOCK_PICTURE (type 6)
      if (bytes.length > 42 && ascii(0, 4) === 'fLaC') {
        let off = 4;
        while (off + 4 < bytes.length) {
          const header = bytes[off];
          const isLast = (header & 0x80) !== 0;
          const blockType = header & 0x7f;
          const len = (bytes[off + 1] << 16) | (bytes[off + 2] << 8) | bytes[off + 3];
          off += 4;
          if (blockType === 6 && off + len <= bytes.length) {
            let p = off + 4;
            const mimeLen = dv.getUint32(p, false); p += 4;
            const mime = ascii(p, mimeLen) || 'image/jpeg'; p += mimeLen;
            const descLen = dv.getUint32(p, false); p += 4 + descLen + 16;
            const dataLen = dv.getUint32(p, false); p += 4;
            if (p + dataLen <= bytes.length && dataLen > 64) {
              return URL.createObjectURL(new Blob([bytes.slice(p, p + dataLen)], { type: mime }));
            }
          }
          off += len;
          if (isLast) break;
        }
      }
    } catch {}
    return null;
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

  function formatFileSize(bytes) {
    if (!bytes || bytes <= 0) return '未知';
    if (bytes >= 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
    if (bytes >= 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
    if (bytes >= 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    return `${bytes} B`;
  }

  // --- Visualizer Defaults (exact parameters from user's screenshots) ---
  const DEFAULT_VIZ_PARAMS = {
    sensitivity: 1.30,
    smoothing: 0.82,
    fftSize: 4096,
    bassWeight: 1.10,
    midWeight: 1.00,
    trebleWeight: 1.10,
    density: 128,
    scale: 1.10,
    rotationSpeed: 0.05,
    lineWidth: 2.5,
    beatPulseScale: 1.20,
    trail: 0.92,
    glow: 0,
    beatShake: 1.00,
    showGrid: false,
    showPeakCaps: true,
    showHud: true
  };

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
      sortMode: state.sortMode,
      fullStageMode: state.fullStageMode,
      vizParams: state.vizParams
    }));
  };

  const loadPlaylists = () => {
    try {
      const arr = JSON.parse(localStorage.getItem(PLAYLISTS_KEY) || '[]');
      return Array.isArray(arr) ? arr.filter((p) => p && p.id !== FAVORITES_PL_ID) : [];
    } catch { return []; }
  };
  const savePlaylists = () => {
    localStorage.setItem(PLAYLISTS_KEY, JSON.stringify(state.playlists));
  };

  const SPEEDS = [1.0, 1.25, 1.5, 2.0, 0.75];
  const EQ_BANDS = [
    { freq: 32, label: '32 Hz', type: 'lowshelf' },
    { freq: 64, label: '64 Hz', type: 'peaking' },
    { freq: 125, label: '125 Hz', type: 'peaking' },
    { freq: 250, label: '250 Hz', type: 'peaking' },
    { freq: 500, label: '500 Hz', type: 'peaking' },
    { freq: 1000, label: '1 kHz', type: 'peaking' },
    { freq: 2000, label: '2 kHz', type: 'peaking' },
    { freq: 4000, label: '4 kHz', type: 'peaking' },
    { freq: 8000, label: '8 kHz', type: 'peaking' },
    { freq: 16000, label: '16 kHz', type: 'highshelf' }
  ];
  const EQ_PRESETS = [
    // Wusper 精選調音
    { id: 'flat', name: '原音 (Flat)', category: 'wusper', gains: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0] },
    { id: 'bass', name: '重低音', category: 'wusper', gains: [5.5, 6.0, 4.5, 2.5, 0.5, 0, 0.5, 1.0, 1.5, 2.0] },
    { id: 'vocal', name: '人聲', category: 'wusper', gains: [-2.0, -1.5, -0.5, 1.0, 3.5, 5.0, 4.0, 2.5, 1.0, 0.5] },
    { id: 'crisp', name: '清澈', category: 'wusper', gains: [0.5, 1.0, 0.5, 0, 0.5, 2.0, 3.0, 4.0, 5.0, 6.0] },
    { id: 'spatial', name: '空間劇院', category: 'wusper', gains: [4.0, 3.5, 2.0, 0.5, -1.0, -0.5, 1.5, 3.0, 4.5, 5.0] },
    // Apple Music 官方 10 段調音 (32Hz – 16kHz)
    { id: 'apple_acoustic', name: 'Apple 原聲', shortName: '原聲', category: 'apple', gains: [5.0, 4.9, 4.0, 1.1, 2.2, 1.8, 3.5, 4.1, 3.6, 2.2] },
    { id: 'apple_bass_booster', name: 'Apple 增強低音', shortName: '增強低音', category: 'apple', gains: [5.5, 4.3, 3.5, 2.5, 1.3, 0, 0, 0, 0, 0] },
    { id: 'apple_bass_reducer', name: 'Apple 減少低音', shortName: '減少低音', category: 'apple', gains: [-5.5, -4.3, -3.5, -2.5, -1.3, 0, 0, 0, 0, 0] },
    { id: 'apple_classical', name: 'Apple 古典', shortName: '古典', category: 'apple', gains: [4.8, 3.8, 3.0, 2.5, -1.5, -1.5, 0, 2.3, 3.3, 3.8] },
    { id: 'apple_dance', name: 'Apple 舞曲', shortName: '舞曲', category: 'apple', gains: [3.6, 6.6, 5.0, 0, 1.9, 3.7, 5.2, 4.5, 3.6, 0] },
    { id: 'apple_deep', name: 'Apple 深沉', shortName: '深沉', category: 'apple', gains: [5.0, 3.6, 1.8, 1.0, 2.9, 2.5, 1.5, -2.2, -3.6, -4.6] },
    { id: 'apple_electronic', name: 'Apple 電子', shortName: '電子', category: 'apple', gains: [4.3, 3.8, 1.2, 0, -2.2, 2.3, 0.9, 1.3, 4.0, 4.8] },
    { id: 'apple_hiphop', name: 'Apple 嘻哈', shortName: '嘻哈', category: 'apple', gains: [5.0, 4.3, 1.5, 3.0, -1.0, -1.0, 1.5, -0.5, 2.0, 3.0] },
    { id: 'apple_jazz', name: 'Apple 爵士', shortName: '爵士', category: 'apple', gains: [4.0, 3.0, 1.5, 2.3, -1.5, -1.5, 0, 1.5, 3.0, 3.8] },
    { id: 'apple_latin', name: 'Apple 拉丁', shortName: '拉丁', category: 'apple', gains: [4.5, 3.0, 0, 0, -1.5, -1.5, -1.5, 0, 3.0, 4.5] },
    { id: 'apple_late_night', name: 'Apple 深夜', shortName: '深夜 (動態壓縮)', category: 'apple', gains: [1.5, 1.0, 0.5, 1.0, 2.0, 2.5, 2.0, 1.0, 0, -1.0], lateNightComp: true },
    { id: 'apple_loudness', name: 'Apple 響度', shortName: '響度', category: 'apple', gains: [6.0, 4.0, 0, 0, -2.0, 0, -1.0, -5.0, 5.0, 1.0] },
    { id: 'apple_lounge', name: 'Apple 沙發音樂', shortName: '沙發音樂', category: 'apple', gains: [-3.0, -1.5, -0.5, 1.5, 4.0, 2.5, 0, -1.5, 2.0, 1.0] },
    { id: 'apple_piano', name: 'Apple 鋼琴', shortName: '鋼琴', category: 'apple', gains: [3.0, 2.0, 0, 2.5, 3.0, 1.5, 3.5, 4.5, 3.0, 3.5] },
    { id: 'apple_pop', name: 'Apple 流行', shortName: '流行', category: 'apple', gains: [-1.5, -1.0, 0, 2.0, 4.0, 4.0, 2.0, 0, -1.0, -1.5] },
    { id: 'apple_rnb', name: 'Apple R&B', shortName: 'R&B', category: 'apple', gains: [2.6, 6.9, 5.7, 1.3, -2.2, -1.5, 2.3, 2.7, 3.0, 3.8] },
    { id: 'apple_rock', name: 'Apple 搖滾', shortName: '搖滾', category: 'apple', gains: [5.0, 4.0, 3.0, 1.5, -0.5, -1.0, 0.5, 2.5, 3.5, 4.5] },
    { id: 'apple_small_speakers', name: 'Apple 小型揚聲器', shortName: '小型揚聲器', category: 'apple', gains: [5.5, 4.3, 3.5, 2.5, 1.3, 0, -1.3, -2.5, -3.5, -4.3] },
    { id: 'apple_spoken_word', name: 'Apple 人聲朗讀', shortName: '人聲朗讀', category: 'apple', gains: [-3.5, -0.5, 0, 0.7, 3.5, 4.6, 4.8, 4.3, 2.5, 0] },
    { id: 'apple_treble_booster', name: 'Apple 增強高音', shortName: '增強高音', category: 'apple', gains: [0, 0, 0, 0, 0, 1.3, 2.5, 3.5, 4.3, 5.5] },
    { id: 'apple_treble_reducer', name: 'Apple 減少高音', shortName: '減少高音', category: 'apple', gains: [0, 0, 0, 0, 0, -1.3, -2.5, -3.5, -4.3, -5.5] },
    { id: 'apple_vocal_booster', name: 'Apple 增強人聲', shortName: '增強人聲', category: 'apple', gains: [-1.5, -3.0, -3.0, 1.5, 3.8, 3.8, 3.0, 1.5, 0, -1.5] }
  ];
  const TIMERS = [0, 15, 30, 60];
  const SORT_MODES = [
    { key: 'newest', label: '最新' },
    { key: 'title', label: '名稱' },
    { key: 'artist', label: '演出者' },
    { key: 'duration', label: '時長' },
    { key: 'quality', label: '音質' }
  ];

  const prefs = loadPrefs();
  const savedPlaylists = loadPlaylists();
  const state = {
    tracks: [],
    playlists: savedPlaylists,
    activePlaylistId: FAVORITES_PL_ID,
    pickerTrackId: null,
    queue: [],
    currentId: null,
    tab: 'all',
    search: '',
    themeMode: prefs.themeMode || 'auto',
    volume: typeof prefs.volume === 'number' ? prefs.volume : 0.85,
    muted: false,
    shuffle: !!prefs.shuffle,
    repeat: prefs.repeat || 'all',
    speedIdx: prefs.speedIdx || 0,
    eqEnabled: prefs.eqEnabled !== undefined ? !!prefs.eqEnabled : true,
    eqPreset: prefs.eqPreset || 'flat',
    eqGains: Array.isArray(prefs.eqGains) && prefs.eqGains.length === 10
      ? [...prefs.eqGains]
      : (Array.isArray(prefs.eqGains) && prefs.eqGains.length === 5
        ? prefs.eqGains.flatMap((v) => [v, v])
        : [0, 0, 0, 0, 0, 0, 0, 0, 0, 0]),
    timerIdx: 0,
    timerEndAt: 0,
    sortMode: prefs.sortMode || 'newest',
    isSeeking: false,
    isFullOpen: false,
    fullStageMode: prefs.fullStageMode || 'cover', // 'cover' | 'ripple'
    vizParams: { ...DEFAULT_VIZ_PARAMS, ...(prefs.vizParams || {}) },
    loopA: -1,
    loopB: -1
  };

  const objectUrls = new Map();
  const coverUrls = new Map();
  const systemDarkMQ = window.matchMedia('(prefers-color-scheme: dark)');

  // --- DOM ---
  const $ = (id) => document.getElementById(id);
  const audio = $('audioEl');
  const trackListEl = $('trackList');
  const emptyStateEl = $('emptyState');
  const dropZoneEl = $('dropZone');
  const seekBar = $('seekBar');
  const fullSeekBar = $('fullSeekBar');
  const volumeBar = $('volumeBar');
  const canvas = $('visualizer');
  const ctx2d = canvas.getContext('2d');
  const fullCanvas = $('fullRippleCanvas');
  const fullCtx = fullCanvas.getContext('2d');

  // --- Web Audio API (10-Band EQ + Preamp Headroom + Late Night Compressor + Analyser) ---
  let audioCtx = null;
  let analyser = null;
  let preampGain = null;
  let lateNightComp = null;
  let eqFilters = [];
  let freqData = null;
  let idleSuspendTimer = null;

  function syncAnalyserSettings() {
    if (!analyser) return;
    const valid = [256, 512, 1024, 2048, 4096].includes(state.vizParams.fftSize) ? state.vizParams.fftSize : 4096;
    if (analyser.fftSize !== valid) {
      analyser.fftSize = valid;
      freqData = new Uint8Array(analyser.frequencyBinCount);
    }
    analyser.smoothingTimeConstant = Math.max(0, Math.min(0.97, state.vizParams.smoothing));
  }

  function ensureAudioGraph() {
    if (idleSuspendTimer) { clearTimeout(idleSuspendTimer); idleSuspendTimer = null; }
    if (audioCtx) {
      if (audioCtx.state === 'suspended') audioCtx.resume().catch(() => {});
      syncAnalyserSettings();
      return;
    }
    const AC = window.AudioContext || window.webkitAudioContext;
    if (!AC) return;
    try {
      audioCtx = new AC();
      const src = audioCtx.createMediaElementSource(audio);
      preampGain = audioCtx.createGain();
      preampGain.gain.value = 1.0;

      eqFilters = EQ_BANDS.map((b) => {
        const f = audioCtx.createBiquadFilter();
        f.type = b.type;
        f.frequency.value = b.freq;
        f.Q.value = b.type === 'peaking' ? 1.41 : 0.71;
        f.gain.value = 0;
        return f;
      });

      lateNightComp = audioCtx.createDynamicsCompressor();
      lateNightComp.threshold.value = 0;
      lateNightComp.knee.value = 0;
      lateNightComp.ratio.value = 1;
      lateNightComp.attack.value = 0.01;
      lateNightComp.release.value = 0.18;

      analyser = audioCtx.createAnalyser();
      syncAnalyserSettings();
      freqData = new Uint8Array(analyser.frequencyBinCount);

      let node = src;
      node.connect(preampGain);
      node = preampGain;
      for (const f of eqFilters) { node.connect(f); node = f; }
      node.connect(lateNightComp);
      lateNightComp.connect(analyser);
      analyser.connect(audioCtx.destination);
      applyEqGains();
    } catch {}
  }

  function applyEqGains() {
    const presetObj = EQ_PRESETS.find((p) => p.id === state.eqPreset);
    const useLateNight = !!(state.eqEnabled && presetObj?.lateNightComp);

    if (eqFilters.length === EQ_BANDS.length) {
      let maxBoost = 0;
      eqFilters.forEach((f, i) => {
        const g = state.eqEnabled ? (state.eqGains[i] || 0) : 0;
        f.gain.value = g;
        if (g > maxBoost) maxBoost = g;
      });
      if (preampGain) {
        // Gentle automatic headroom protection when presets boost heavily (> +3 dB)
        const cutDb = maxBoost > 3 ? -Math.min(5.5, (maxBoost - 2.5) * 0.6) : 0;
        preampGain.gain.value = Math.pow(10, cutDb / 20);
      }
      if (lateNightComp) {
        if (useLateNight) {
          lateNightComp.threshold.value = -24;
          lateNightComp.knee.value = 18;
          lateNightComp.ratio.value = 6;
        } else {
          lateNightComp.threshold.value = 0;
          lateNightComp.knee.value = 0;
          lateNightComp.ratio.value = 1;
        }
      }
    }

    const isActive = state.eqEnabled && (state.eqGains.some((g) => Math.abs(g) > 0.05) || useLateNight);
    const label = !state.eqEnabled
      ? 'EQ 關閉'
      : (presetObj ? (presetObj.id === 'flat' ? 'EQ 原音' : presetObj.name) : 'EQ 自訂');
    $('eqLabel').textContent = label;
    $('fullEqLabel').textContent = label;
    $('btnEq').classList.toggle('active', isActive);
    $('btnFullEqChip').classList.toggle('active', isActive);
    $('btnFullEqTop').classList.toggle('active', isActive);
    $('eqToggleLabel').textContent = state.eqEnabled ? '開啟' : '關閉';
    $('btnEqToggle').classList.toggle('primary', state.eqEnabled);
    const hintEl = $('eqDspHint');
    if (hintEl) {
      hintEl.textContent = useLateNight ? '已啟用動態範圍壓縮 (Late Night)' : '自動防破音電平保護';
    }
  }

  // --- Visualizers (Mini Bar + Full-Screen Audio-Reactive Ripple with 14 params) ---
  const rippleState = {
    smoothBins: new Float32Array(128),
    peakCaps: new Float32Array(128),
    peakHold: new Float32Array(128),
    ripples: [],
    rotation: 0,
    beatEnergy: 0,
    prevBass: 0,
    bassAvg: 0.12,
    lastTs: performance.now(),
    fps: 60
  };

  function drawMiniVisualizer() {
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

    for (let i = 0; i < bars; i++) {
      let amp = 0.08;
      if (analyser && !audio.paused && freqData) {
        const idx = Math.floor(Math.pow(freqData.length * 0.65, i / bars));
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

  function drawFullRippleVisualizer(now) {
    if (!state.isFullOpen || state.fullStageMode !== 'ripple') return;
    const rect = fullCanvas.getBoundingClientRect();
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const cw = Math.max(200, Math.round(rect.width * dpr));
    const ch = Math.max(200, Math.round(rect.height * dpr));
    if (fullCanvas.width !== cw || fullCanvas.height !== ch) {
      fullCanvas.width = cw;
      fullCanvas.height = ch;
    }

    const dt = Math.min(0.064, Math.max(0.004, (now - rippleState.lastTs) / 1000));
    rippleState.lastTs = now;
    rippleState.fps = rippleState.fps * 0.9 + (1 / dt) * 0.1;

    const p = state.vizParams;
    const n = Math.max(24, Math.min(256, Math.round(p.density)));
    if (rippleState.smoothBins.length !== n) {
      rippleState.smoothBins = new Float32Array(n);
      rippleState.peakCaps = new Float32Array(n);
      rippleState.peakHold = new Float32Array(n);
    }

    const isLight = document.documentElement.getAttribute('data-theme') === 'light';
    const bgRgb = isLight ? '239,239,239' : '25,25,25';
    const fgRgb = isLight ? '10,10,10' : '245,245,245';
    const mutedRgb = isLight ? '102,102,107' : '142,142,147';

    // Trail fade
    const fadeAlpha = Math.max(0.04, Math.min(1, 1 - p.trail));
    fullCtx.fillStyle = `rgba(${bgRgb},${fadeAlpha.toFixed(3)})`;
    fullCtx.fillRect(0, 0, cw, ch);

    let bassSum = 0, bassCnt = 0, midSum = 0, midCnt = 0, trebSum = 0, trebCnt = 0;
    const playing = !audio.paused;
    const smooth = Math.max(0, Math.min(0.96, p.smoothing));

    for (let i = 0; i < n; i++) {
      const f0 = i / n;
      const f1 = (i + 1) / n;
      let raw = 0;
      if (analyser && playing && freqData) {
        const len = freqData.length;
        const b0 = Math.max(1, Math.floor(Math.pow(len, f0)));
        const b1 = Math.max(b0 + 1, Math.min(len - 1, Math.floor(Math.pow(len, f1))));
        let sum = 0;
        for (let b = b0; b <= b1; b++) sum += freqData[b];
        raw = (sum / (b1 - b0 + 1)) / 255;
      } else if (playing) {
        raw = 0.16 + 0.14 * Math.abs(Math.sin(now / 380 + i * 0.25));
      } else {
        raw = 0.04 + 0.025 * Math.sin(now / 900 + i * 0.18);
      }

      const wBand = f0 < 0.22 ? p.bassWeight : f0 < 0.62 ? p.midWeight : p.trebleWeight;
      const target = Math.min(1.5, raw * p.sensitivity * wBand);
      rippleState.smoothBins[i] = rippleState.smoothBins[i] * smooth + target * (1 - smooth);

      if (f0 < 0.22) { bassSum += rippleState.smoothBins[i]; bassCnt++; }
      else if (f0 < 0.62) { midSum += rippleState.smoothBins[i]; midCnt++; }
      else { trebSum += rippleState.smoothBins[i]; trebCnt++; }

      if (rippleState.smoothBins[i] >= rippleState.peakCaps[i]) {
        rippleState.peakCaps[i] = rippleState.smoothBins[i];
        rippleState.peakHold[i] = 0.22;
      } else {
        rippleState.peakHold[i] -= dt;
        if (rippleState.peakHold[i] <= 0) {
          rippleState.peakCaps[i] = Math.max(rippleState.smoothBins[i], rippleState.peakCaps[i] - dt * 0.55);
        }
      }
    }

    const bassE = bassCnt ? bassSum / bassCnt : 0;
    const midE = midCnt ? midSum / midCnt : 0;
    const trebE = trebCnt ? trebSum / trebCnt : 0;

    rippleState.bassAvg = rippleState.bassAvg * 0.94 + bassE * 0.06;
    const bassDelta = bassE - rippleState.prevBass;
    rippleState.prevBass = bassE;
    const minDim = Math.min(cw, ch);

    if (playing && bassE > Math.max(0.24, rippleState.bassAvg * 1.16) && bassDelta > 0.02) {
      rippleState.beatEnergy = Math.min(1, rippleState.beatEnergy + 0.6);
      if (rippleState.ripples.length < 12) {
        rippleState.ripples.push({
          r: minDim * 0.18 * p.scale,
          a: 0.72,
          speed: minDim * (0.28 + bassE * 0.22),
          w: Math.max(1, p.lineWidth * dpr * 0.55)
        });
      }
    }
    rippleState.beatEnergy = Math.max(0, rippleState.beatEnergy - dt * 3.2);
    rippleState.rotation += p.rotationSpeed * dt * (1 + rippleState.beatEnergy * 0.6);

    const shakeAmp = rippleState.beatEnergy * p.beatShake * 3.8 * dpr;
    const sx = shakeAmp > 0.1 ? (Math.random() * 2 - 1) * shakeAmp : 0;
    const sy = shakeAmp > 0.1 ? (Math.random() * 2 - 1) * shakeAmp : 0;
    const cx = cw * 0.5 + sx;
    const cy = ch * 0.5 + sy;
    const pulseMult = 1 + rippleState.beatEnergy * (p.beatPulseScale - 1) * 0.42;
    const baseR = minDim * 0.205 * p.scale * pulseMult;
    const maxLen = minDim * 0.195 * p.scale * pulseMult;

    // Optional architectural reference grid
    if (p.showGrid) {
      fullCtx.save();
      fullCtx.strokeStyle = `rgba(${fgRgb},0.14)`;
      fullCtx.lineWidth = 1 * dpr;
      for (let g = 1; g <= 4; g++) {
        fullCtx.beginPath();
        fullCtx.arc(cw * 0.5, ch * 0.5, minDim * 0.11 * g, 0, Math.PI * 2);
        fullCtx.stroke();
      }
      fullCtx.beginPath();
      fullCtx.moveTo(0, ch * 0.5); fullCtx.lineTo(cw, ch * 0.5);
      fullCtx.moveTo(cw * 0.5, 0); fullCtx.lineTo(cw * 0.5, ch);
      fullCtx.stroke();
      fullCtx.restore();
    }

    fullCtx.save();
    fullCtx.lineCap = 'round';
    if (p.glow > 0.5) {
      fullCtx.shadowColor = `rgba(${fgRgb},0.85)`;
      fullCtx.shadowBlur = p.glow * dpr;
    } else {
      fullCtx.shadowBlur = 0;
    }

    // Expanding ripples
    for (let i = rippleState.ripples.length - 1; i >= 0; i--) {
      const rp = rippleState.ripples[i];
      rp.r += rp.speed * dt;
      rp.a -= dt * 0.58;
      if (rp.a <= 0.02 || rp.r > minDim * 0.68) {
        rippleState.ripples.splice(i, 1);
      } else {
        fullCtx.strokeStyle = `rgba(${fgRgb},${(rp.a * 0.65).toFixed(3)})`;
        fullCtx.lineWidth = rp.w;
        fullCtx.beginPath();
        fullCtx.arc(cx, cy, rp.r, 0, Math.PI * 2);
        fullCtx.stroke();
      }
    }

    // Continuous inner ripple wave
    const strokePx = Math.max(1, p.lineWidth * dpr * 0.72);
    fullCtx.strokeStyle = `rgba(${fgRgb},0.55)`;
    fullCtx.lineWidth = strokePx * 0.75;
    fullCtx.beginPath();
    for (let i = 0; i <= n; i++) {
      const idx = i % n;
      const ang = rippleState.rotation + (idx / n) * Math.PI * 2;
      const r = baseR * (0.86 + rippleState.smoothBins[idx] * 0.22);
      const x = cx + Math.cos(ang) * r;
      const y = cy + Math.sin(ang) * r;
      if (i === 0) fullCtx.moveTo(x, y); else fullCtx.lineTo(x, y);
    }
    fullCtx.closePath();
    fullCtx.stroke();

    // Radial rays + Peak Caps
    fullCtx.lineWidth = strokePx;
    for (let i = 0; i < n; i++) {
      const ang = rippleState.rotation + (i / n) * Math.PI * 2;
      const cosA = Math.cos(ang);
      const sinA = Math.sin(ang);
      const mag = rippleState.smoothBins[i];
      const r0 = baseR;
      const r1 = baseR + Math.max(2 * dpr, mag * maxLen);

      const alpha = Math.min(1, 0.42 + mag * 0.58);
      fullCtx.strokeStyle = `rgba(${fgRgb},${alpha.toFixed(3)})`;
      fullCtx.beginPath();
      fullCtx.moveTo(cx + cosA * r0, cy + sinA * r0);
      fullCtx.lineTo(cx + cosA * r1, cy + sinA * r1);
      fullCtx.stroke();

      if (p.showPeakCaps) {
        const capR = baseR + Math.max(4 * dpr, rippleState.peakCaps[i] * maxLen) + 4 * dpr;
        fullCtx.fillStyle = `rgba(${fgRgb},0.9)`;
        fullCtx.beginPath();
        fullCtx.arc(cx + cosA * capR, cy + sinA * capR, Math.max(1.4 * dpr, strokePx * 0.45), 0, Math.PI * 2);
        fullCtx.fill();
      }
    }

    // Center ring
    fullCtx.strokeStyle = `rgba(${fgRgb},0.35)`;
    fullCtx.lineWidth = Math.max(1.2 * dpr, strokePx * 0.55);
    fullCtx.beginPath();
    fullCtx.arc(cx, cy, baseR * 0.62, 0, Math.PI * 2);
    fullCtx.stroke();
    fullCtx.restore();

    // Corner HUD
    if (p.showHud) {
      fullCtx.save();
      fullCtx.shadowBlur = 0;
      fullCtx.font = `600 ${Math.round(11 * dpr)}px ui-monospace, SFMono-Regular, Menlo, monospace`;
      fullCtx.fillStyle = `rgba(${mutedRgb},0.92)`;
      const pad = 16 * dpr;
      const lh = 16 * dpr;
      fullCtx.fillText(`FFT ${p.fftSize} · ${Math.round(rippleState.fps)} FPS`, pad, pad + lh);
      const curTrack = state.tracks.find((t) => t.id === state.currentId);
      const br = computeLiveBitrateKbps(curTrack);
      if (br > 0) fullCtx.fillText(`${br} kbps`, pad, pad + lh * 2.1);

      fullCtx.fillText(
        `BASS ${Math.round(bassE * 100)}%  MID ${Math.round(midE * 100)}%  TREBLE ${Math.round(trebE * 100)}%`,
        pad,
        ch - pad
      );
      const rightTxt = `N=${n} · ${p.sensitivity.toFixed(2)}x`;
      const rw = fullCtx.measureText(rightTxt).width;
      fullCtx.fillText(rightTxt, cw - pad - rw, ch - pad);
      fullCtx.restore();
    }
  }

  let vizRafId = null;

  function shouldAnimateVisualizers() {
    return !document.hidden && !audio.paused;
  }

  function renderIdleVisualizerOnce() {
    if (document.hidden) return;
    if (!state.isFullOpen) {
      drawMiniVisualizer();
    } else if (state.fullStageMode === 'ripple') {
      drawFullRippleVisualizer(performance.now());
    }
  }

  function startVisualizerLoop() {
    if (vizRafId !== null || !shouldAnimateVisualizers()) return;
    vizRafId = renderIdleVisualizerOnce();
  }

  function stopVisualizerLoop() {
    if (vizRafId !== null) {
      cancelAnimationFrame(vizRafId);
      vizRafId = null;
    }
  }

  function animateVisualizers(now) {
    vizRafId = null;
    if (!shouldAnimateVisualizers()) {
      renderIdleVisualizerOnce();
      return;
    }
    if (analyser && freqData) {
      analyser.getByteFrequencyData(freqData);
    }
    if (!state.isFullOpen) {
      drawMiniVisualizer();
    } else if (state.fullStageMode === 'ripple') {
      drawFullRippleVisualizer(now);
    }
    vizRafId = requestAnimationFrame(animateVisualizers);
  }

  document.addEventListener('visibilitychange', () => {
    if (document.hidden) {
      stopVisualizerLoop();
    } else if (!audio.paused) {
      startVisualizerLoop();
    } else {
      renderIdleVisualizerOnce();
    }
  });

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

  function computeLiveBitrateKbps(track) {
    if (!track) return 0;
    if (track.bitrateKbps > 0) return track.bitrateKbps;
    const sz = track.fileSize || (track.blob ? track.blob.size : 0);
    const dur = track.duration || (Number.isFinite(audio.duration) ? audio.duration : 0);
    if (sz > 0 && dur > 1) return Math.round((sz * 8) / dur / 1000);
    return 0;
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

  // --- Playlists Logic (Favorites is ALWAYS treated as a built-in Playlist) ---
  function getActiveCustomPlaylist() {
    if (state.activePlaylistId === FAVORITES_PL_ID) return null;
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
    const tid = state.pickerTrackId;

    // 1. Always render built-in "最愛" playlist at the top
    const favCount = state.tracks.filter((t) => t.favorite).length;
    const targetTrack = tid ? state.tracks.find((t) => t.id === tid) : null;
    const isFav = targetTrack ? !!targetTrack.favorite : false;

    const favBtn = document.createElement('button');
    favBtn.type = 'button';
    favBtn.className = `pl-picker-item${isFav ? ' in-pl' : ''}`;
    favBtn.innerHTML = `
      <span class="pl-picker-left">
        <svg class="ico xs" viewBox="0 0 24 24"><path d="M20.84 4.61a5.5 5.5 0 0 0-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 0 0-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 0 0 0-7.78z"/></svg>
        <span>最愛</span>
      </span>
      <span class="pl-picker-count">${favCount} 首</span>
    `;
    favBtn.onclick = async () => {
      if (targetTrack) {
        targetTrack.favorite = !targetTrack.favorite;
        await dbPutTrack(targetTrack);
        if (state.currentId === targetTrack.id) updateNowPlayingUI(targetTrack);
        renderPlaylistPicker();
        render();
        toast(targetTrack.favorite ? '已加入「最愛」清單' : '已從「最愛」清單移除');
      } else {
        state.activePlaylistId = FAVORITES_PL_ID;
        closePlaylistModal();
        render();
      }
    };
    listEl.appendChild(favBtn);

    // 2. Render user custom playlists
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

    if (state.activePlaylistId !== FAVORITES_PL_ID && !getActiveCustomPlaylist()) {
      state.activePlaylistId = FAVORITES_PL_ID;
    }

    const activeCustom = getActiveCustomPlaylist();
    $('btnPlayPlaylist').classList.remove('hidden');
    $('btnRenamePlaylist').classList.toggle('hidden', !activeCustom);
    $('btnDeletePlaylist').classList.toggle('hidden', !activeCustom);

    // 1. Built-in Favorites playlist pill
    const favCount = state.tracks.filter((t) => t.favorite).length;
    const favPill = document.createElement('button');
    favPill.type = 'button';
    favPill.className = `pl-pill${state.activePlaylistId === FAVORITES_PL_ID ? ' active' : ''}`;
    favPill.innerHTML = `<svg class="ico xs" viewBox="0 0 24 24"><path d="M20.84 4.61a5.5 5.5 0 0 0-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 0 0-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 0 0 0-7.78z"/></svg><span>最愛</span><em>${favCount}</em>`;
    favPill.onclick = () => {
      state.activePlaylistId = FAVORITES_PL_ID;
      renderPlaylistBar();
      renderTrackList();
    };
    pillsEl.appendChild(favPill);

    // 2. Custom playlists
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

  // --- Full-Screen Player & Stage Mode ---
  function applyFullStageMode() {
    const isRipple = state.fullStageMode === 'ripple';
    const hasArt = !!($('fullArtworkImg').getAttribute('src'));
    $('fullRippleCanvas').classList.toggle('hidden', !isRipple);
    $('btnFullVizParams').classList.toggle('hidden', !isRipple);
    $('fullArtworkImg').classList.toggle('hidden', isRipple || !hasArt);
    $('fullArtPlaceholder').classList.toggle('hidden', isRipple || hasArt);

    $('stageModeLabel').textContent = isRipple ? '封面' : '波紋';
    $('btnFullStageMode').classList.toggle('primary', isRipple);
    $('icoStageMode').innerHTML = isRipple
      ? '<rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="8.5" cy="8.5" r="1.5"/><path d="M21 15l-5-5L5 21"/>'
      : '<path d="M2 12h3l2.5-7 3.5 14 3.5-11 2.5 6 2-2h3"/>';
  }

  function openFullPlayer() {
    requestAnimationFrame(() => renderIdleVisualizerOnce());
    state.isFullOpen = true;
    $('fullPlayerOverlay').classList.remove('hidden');
    applyFullStageMode();
    const cur = state.tracks.find((t) => t.id === state.currentId) || null;
    updateNowPlayingUI(cur);
  }

  function closeFullPlayer() {
    requestAnimationFrame(() => renderIdleVisualizerOnce());
    state.isFullOpen = false;
    $('fullPlayerOverlay').classList.add('hidden');
  }

  // --- Media Info Modal ---
  function openMediaInfoModal() {
    const track = state.tracks.find((t) => t.id === state.currentId);
    if (!track) { toast('尚未播放曲目'); return; }
    const br = computeLiveBitrateKbps(track);
    const sr = track.sampleRate || (audioCtx ? audioCtx.sampleRate : 0);
    const chLabel = track.channels === 1 ? '1 ch (Mono)'
      : track.channels === 2 ? '2 ch (Stereo)'
      : track.channels >= 6 ? `${track.channels} ch (Surround)`
      : track.channels ? `${track.channels} ch` : '未知';
    const rows = [
      ['曲目標題', track.title],
      ['演出者', track.artist || '未知演出者'],
      ['音質等級', track.qualityTier || track.format || 'AUDIO'],
      ['音訊格式', track.format || 'AUDIO'],
      ['即時 / 音訊碼率', br > 0 ? `${br} kbps` : '未知'],
      ['取樣率', sr > 0 ? `${sr} Hz (${(sr / 1000).toFixed(sr % 1000 === 0 ? 0 : 1)} kHz)` : '未知'],
      ['位元深度', track.bitDepth > 0 ? `${track.bitDepth}-bit` : '未知 / 壓縮格式'],
      ['聲道配置', chLabel],
      ['時長', track.duration ? fmtTime(track.duration) : 'LIVE / 串流'],
      ['檔案大小', formatFileSize(track.fileSize || (track.blob ? track.blob.size : 0))],
      ['Web Audio 輸出', audioCtx ? `${audioCtx.sampleRate} Hz · Float32 · FFT ${state.vizParams.fftSize}` : '待機中'],
      ['來源類型', track.url ? `網路串流 (${track.url})` : '本機檔案 (IndexedDB)']
    ];

    const listEl = $('mediaInfoList');
    listEl.innerHTML = '';
    for (const [label, val] of rows) {
      const div = document.createElement('div');
      div.className = 'media-info-row';
      div.innerHTML = `<span class="media-info-label"></span><span class="media-info-val"></span>`;
      div.querySelector('.media-info-label').textContent = label;
      div.querySelector('.media-info-val').textContent = val;
      listEl.appendChild(div);
    }

    $('btnCopyMediaInfo').onclick = () => {
      const txt = rows.map(([k, v]) => `${k}: ${v}`).join('\n');
      navigator.clipboard?.writeText(txt).then(() => toast('已複製 Media Info')).catch(() => toast('複製失敗'));
    };
    $('mediaInfoModal').classList.remove('hidden');
  }

  // --- Visualizer Params Modal ---
  function renderVizParamsModal() {
    const body = $('vizParamsBody');
    body.innerHTML = '';
    const p = state.vizParams;

    const addSec = (title) => {
      const h = document.createElement('div');
      h.className = 'viz-sec-title';
      h.textContent = title;
      body.appendChild(h);
    };
    const addSlider = (label, key, min, max, step, fmt) => {
      const wrap = document.createElement('div');
      wrap.className = 'viz-slider-row';
      wrap.innerHTML = `
        <div class="viz-slider-head"><span>${label}</span><strong>${fmt(p[key])}</strong></div>
        <input type="range" class="capsule-slider" min="${min}" max="${max}" step="${step}" value="${p[key]}" />
      `;
      const input = wrap.querySelector('input');
      const strong = wrap.querySelector('strong');
      input.oninput = () => {
        p[key] = parseFloat(input.value);
        strong.textContent = fmt(p[key]);
        syncAnalyserSettings();
        savePrefs();
      };
      body.appendChild(wrap);
    };
    const addToggle = (label, key) => {
      const row = document.createElement('label');
      row.className = 'viz-toggle-row';
      row.innerHTML = `<span>${label}</span><input type="checkbox" ${p[key] ? 'checked' : ''} />`;
      row.querySelector('input').onchange = (e) => {
        p[key] = e.target.checked;
        savePrefs();
      };
      body.appendChild(row);
    };

    addSec('音訊響應參數');
    addSlider('靈敏度 / 增益', 'sensitivity', 0.3, 3.0, 0.05, (v) => `${v.toFixed(2)}x`);
    addSlider('平滑阻尼', 'smoothing', 0.0, 0.96, 0.01, (v) => v.toFixed(2));

    const fftWrap = document.createElement('div');
    fftWrap.className = 'viz-slider-row';
    fftWrap.innerHTML = `<div class="viz-slider-head"><span>FFT 解析度</span><strong>${p.fftSize}</strong></div><div class="viz-fft-pills"></div>`;
    const pillsRow = fftWrap.querySelector('.viz-fft-pills');
    [[256, '256'], [512, '512'], [1024, '1K'], [2048, '2K'], [4096, '4K']].forEach(([sz, lbl]) => {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = `eq-preset-pill${p.fftSize === sz ? ' active' : ''}`;
      b.textContent = lbl;
      b.onclick = () => {
        p.fftSize = sz;
        syncAnalyserSettings();
        savePrefs();
        renderVizParamsModal();
      };
      pillsRow.appendChild(b);
    });
    body.appendChild(fftWrap);

    addSec('三頻段視覺權重');
    addSlider('低頻 Bass', 'bassWeight', 0.2, 2.5, 0.05, (v) => `${v.toFixed(2)}x`);
    addSlider('中頻 Mid', 'midWeight', 0.2, 2.5, 0.05, (v) => `${v.toFixed(2)}x`);
    addSlider('高頻 Treble', 'trebleWeight', 0.2, 2.5, 0.05, (v) => `${v.toFixed(2)}x`);

    addSec('幾何與動態物理');
    addSlider('元素密度', 'density', 32, 192, 4, (v) => `${Math.round(v)}`);
    addSlider('整體縮放', 'scale', 0.5, 1.8, 0.05, (v) => `${v.toFixed(2)}x`);
    addSlider('旋轉速度', 'rotationSpeed', -0.5, 0.5, 0.01, (v) => v.toFixed(2));
    addSlider('線條粗細', 'lineWidth', 1.0, 6.0, 0.1, (v) => `${v.toFixed(1)} px`);
    addSlider('節拍脈衝縮放', 'beatPulseScale', 1.0, 1.5, 0.01, (v) => v.toFixed(2));

    addSec('光效與軌跡氛圍');
    addSlider('殘影軌跡 (Trail)', 'trail', 0.0, 0.96, 0.01, (v) => v.toFixed(2));
    addSlider('發光輝度 (Glow)', 'glow', 0, 24, 1, (v) => `${Math.round(v)} px`);
    addSlider('節拍鏡頭微震', 'beatShake', 0.0, 1.5, 0.05, (v) => v.toFixed(2));
    addToggle('建築參考格線', 'showGrid');
    addToggle('峰值殘留頂帽', 'showPeakCaps');
    addToggle('畫面角落 HUD 資訊', 'showHud');
  }

  // --- A-B Loop ---
  function updateAbLoopUi() {
    let text = 'A-B';
    let active = false;
    if (state.loopA >= 0 && state.loopB < 0) {
      text = `A ${fmtTime(state.loopA)}`;
      active = true;
    } else if (state.loopA >= 0 && state.loopB > state.loopA) {
      text = 'A-B ON';
      active = true;
    }
    $('abLoopLabel').textContent = text;
    $('fullAbLoopLabel').textContent = text;
    $('btnAbLoop').classList.toggle('active', active);
    $('btnFullAbLoop').classList.toggle('active', active);
  }

  function handleAbLoopToggle() {
    if (!state.currentId) { toast('尚未播放曲目'); return; }
    if (state.loopA < 0) {
      state.loopA = audio.currentTime;
      state.loopB = -1;
      toast(`已設定 A 點 (${fmtTime(state.loopA)})`);
    } else if (state.loopB < 0) {
      if (audio.currentTime <= state.loopA + 0.5) { toast('B 點需晚於 A 點'); return; }
      state.loopB = audio.currentTime;
      audio.currentTime = state.loopA;
      toast(`A-B 循環：${fmtTime(state.loopA)} → ${fmtTime(state.loopB)}`);
    } else {
      state.loopA = -1;
      state.loopB = -1;
      toast('已關閉 A-B 循環');
    }
    updateAbLoopUi();
  }

  function resetAbLoop() {
    state.loopA = -1;
    state.loopB = -1;
    updateAbLoopUi();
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
        ...d, format: q.format, sampleRate: q.sampleRate, bitDepth: q.bitDepth, channels: q.channels || 1,
        bitrateKbps: 768, fileSize: d.blob.size, isLossless: q.isLossless, isDolby: false,
        qualityTier: q.qualityTier, duration: 18, favorite: false, addedAt: Date.now() + added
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
      if (state.activePlaylistId === FAVORITES_PL_ID) {
        list = state.tracks.filter((t) => t.favorite);
      } else {
        const pl = getActiveCustomPlaylist();
        list = pl ? pl.trackIds.map((id) => state.tracks.find((t) => t.id === id)).filter(Boolean) : [];
      }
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

    const isCustomPl = state.tab === 'playlists' && state.activePlaylistId !== FAVORITES_PL_ID;
    if (state.tab !== 'queue' && !isCustomPl) {
      if (state.sortMode === 'title') list.sort((a, b) => a.title.localeCompare(b.title, 'zh-Hant'));
      else if (state.sortMode === 'artist') list.sort((a, b) => (a.artist || '').localeCompare(b.artist || '', 'zh-Hant'));
      else if (state.sortMode === 'duration') list.sort((a, b) => (b.duration || 0) - (a.duration || 0));
      else if (state.sortMode === 'quality') {
        const score = (t) => (t.isDolby ? 1e6 : 0) + (t.isLossless ? 5e5 : 0) + (t.bitrateKbps || 0);
        list.sort((a, b) => score(b) - score(a));
      } else list.sort((a, b) => (b.addedAt || 0) - (a.addedAt || 0));
    }
    return list;
  }

  async function loadCoverForTrack(track) {
    const img = $('fullArtworkImg');
    if (!track || !track.blob) {
      img.removeAttribute('src');
      applyFullStageMode();
      return;
    }
    if (coverUrls.has(track.id)) {
      const cached = coverUrls.get(track.id);
      if (cached) img.src = cached; else img.removeAttribute('src');
      applyFullStageMode();
      return;
    }
    const url = await extractEmbeddedCoverUrl(track.blob);
    coverUrls.set(track.id, url);
    if (state.currentId === track.id) {
      if (url) img.src = url; else img.removeAttribute('src');
      applyFullStageMode();
    }
  }

  async function playTrackById(id) {
    const track = state.tracks.find((t) => t.id === id);
    if (!track) return;
    resetAbLoop();
    ensureAudioGraph();
    state.currentId = id;
    const src = getTrackSrc(track);
    if (audio.src !== src) audio.src = src;
    audio.playbackRate = SPEEDS[state.speedIdx];
    audio.volume = state.muted ? 0 : state.volume;

    try { await audio.play(); }
    catch { toast('此瀏覽器不支援該編碼或需點擊播放啟動'); }

    updateNowPlayingUI(track);
    loadCoverForTrack(track);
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
    if (state.tab === 'favorites' || (state.tab === 'playlists' && state.activePlaylistId === FAVORITES_PL_ID)) {
      pool = state.tracks.filter((t) => t.favorite);
    } else if (state.tab === 'playlists') {
      const pl = getActiveCustomPlaylist();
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
        sampleRate: q.sampleRate, bitDepth: q.bitDepth, channels: q.channels,
        bitrateKbps: q.bitrateKbps, fileSize: file.size,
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
      sampleRate: 0, bitDepth: 0, channels: 0, bitrateKbps: 0, fileSize: 0, isLossless, isDolby,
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
    $('countPlaylists').textContent = state.playlists.length + 1; // Always includes built-in Favorites playlist
    $('countQueue').textContent = state.queue.length;
  }

  function updateNowPlayingUI(track) {
    const qBadge = $('qualityBadge');
    const srBadge = $('sampleRateBadge');
    const fullQ = $('fullQualityBadge');
    const fullBr = $('fullLiveBitrate');

    if (!track) {
      $('nowTitle').textContent = '尚未播放曲目';
      $('nowArtist').textContent = '匯入音訊或點選列表開始播放';
      $('fullTitle').textContent = '尚未播放曲目';
      $('fullArtist').textContent = '匯入音訊或點選列表開始播放';
      qBadge.querySelector('span').textContent = 'READY';
      qBadge.classList.remove('hi');
      srBadge.classList.add('hidden');
      fullQ.textContent = 'READY';
      fullQ.classList.remove('hi');
      fullBr.textContent = '即時碼率 -- kbps';
      $('btnNowFav').classList.remove('fav-on');
      $('btnFullFav').classList.remove('fav-on');
      return;
    }

    $('nowTitle').textContent = track.title;
    $('nowArtist').textContent = track.artist || '未知演出者';
    $('fullTitle').textContent = track.title;
    $('fullArtist').textContent = track.artist || '未知演出者';

    const tier = track.qualityTier || track.format || 'AUDIO';
    const tierText = track.format && track.format !== tier ? `${tier} · ${track.format}` : tier;
    const isHi = !!(track.isLossless || track.isDolby);
    qBadge.querySelector('span').textContent = tierText;
    qBadge.classList.toggle('hi', isHi);

    const srText = formatSampleRate(track.sampleRate || (audioCtx ? audioCtx.sampleRate : 0), track.bitDepth, track.bitrateKbps);
    if (srText) {
      srBadge.querySelector('span').textContent = srText;
      srBadge.classList.remove('hidden');
    } else srBadge.classList.add('hidden');

    fullQ.textContent = [tierText, srText].filter(Boolean).join(' · ') || 'READY';
    fullQ.classList.toggle('hi', isHi);

    const br = computeLiveBitrateKbps(track);
    const livePrefix = !audio.paused ? '● ' : '';
    fullBr.textContent = br > 0 ? `${livePrefix}即時碼率 ${br} kbps` : '即時碼率 -- kbps';

    $('btnNowFav').classList.toggle('fav-on', !!track.favorite);
    $('btnFullFav').classList.toggle('fav-on', !!track.favorite);
  }

  function updatePlayButtonUI() {
    const isPlaying = !audio.paused && !!state.currentId;
    const svg = isPlaying
      ? '<rect x="6" y="4.5" width="4.2" height="15" rx="1.6" fill="currentColor" stroke="none"/><rect x="13.8" y="4.5" width="4.2" height="15" rx="1.6" fill="currentColor" stroke="none"/>'
      : '<path d="M7 4.5l13 7.5-13 7.5v-15z" fill="currentColor" stroke="none"/>';
    $('icoPlay').innerHTML = svg;
    $('icoFullPlay').innerHTML = svg;

    const cur = state.tracks.find((t) => t.id === state.currentId);
    if (cur) updateNowPlayingUI(cur);
    if ('mediaSession' in navigator && state.currentId) {
      navigator.mediaSession.playbackState = isPlaying ? 'playing' : 'paused';
    }
    renderTrackList();
  }

  function renderTrackList() {
    const list = getVisibleTracks();
    const isPlTab = state.tab === 'playlists';
    const isFavPl = isPlTab && state.activePlaylistId === FAVORITES_PL_ID;
    const activePl = getActiveCustomPlaylist();

    if (list.length === 0) {
      emptyStateEl.classList.remove('hidden');
      if (state.tab === 'favorites' || isFavPl) {
        $('emptyTitle').textContent = '「最愛」播放清單尚無曲目';
        $('emptyDesc').textContent = '點擊任一曲目右側的愛心圖示，即可收藏到「最愛」播放清單。';
        $('emptyActions').classList.add('hidden');
      } else if (isPlTab) {
        $('emptyTitle').textContent = activePl ? `「${activePl.name}」尚無曲目` : '建立你的專屬播放清單';
        $('emptyDesc').textContent = activePl
          ? '前往「全部音樂」點擊任一曲目右側的播放清單圖示即可加入此清單。'
          : '點擊上方「新建清單」建立清單，隨時整理你的無損與最愛曲目。';
        $('emptyActions').classList.add('hidden');
      } else {
        $('emptyTitle').textContent = '純粹聆聽，零干擾';
        $('emptyDesc').textContent = '拖放 FLAC / WAV / ALAC / Dolby (AC3/EC3) / MP3 / M4A / OGG 到此處，自動解析音質與取樣率，支援播放清單、波紋視覺化、5 段 EQ 與平板雙欄模式。';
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
        if (isFavPl || state.tab === 'favorites') {
          track.favorite = false;
          await dbPutTrack(track);
          if (state.currentId === track.id) updateNowPlayingUI(track);
          render();
          toast('已從「最愛」移除');
          return;
        }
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
        if (coverUrls.has(track.id)) {
          const cu = coverUrls.get(track.id);
          if (cu) URL.revokeObjectURL(cu);
          coverUrls.delete(track.id);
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
    const wusperEl = $('eqPresetsWusper');
    const appleEl = $('eqPresetsApple');
    wusperEl.innerHTML = '';
    appleEl.innerHTML = '';
    for (const p of EQ_PRESETS) {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = `eq-preset-pill${state.eqPreset === p.id ? ' active' : ''}`;
      b.textContent = p.shortName || p.name;
      b.onclick = () => {
        state.eqPreset = p.id;
        state.eqGains = [...p.gains];
        state.eqEnabled = true;
        ensureAudioGraph();
        applyEqGains();
        savePrefs();
        renderEqModal();
      };
      (p.category === 'apple' ? appleEl : wusperEl).appendChild(b);
    }

    const bandsEl = $('eqBands');
    bandsEl.innerHTML = '';
    EQ_BANDS.forEach((band, idx) => {
      const val = state.eqGains[idx] || 0;
      const row = document.createElement('div');
      row.className = 'eq-band-row';
      row.innerHTML = `
        <span class="eq-band-freq">${band.label}</span>
        <input type="range" class="capsule-slider eq-slider" min="-12" max="12" step="0.1" value="${val}" />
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
        document.querySelectorAll('.eq-preset-pill').forEach((el) => el.classList.remove('active'));
      };
      bandsEl.appendChild(row);
    });
  }

  function applyModeButtons() {
    $('btnShuffle').classList.toggle('active', state.shuffle);
    $('btnFullShuffle').classList.toggle('active', state.shuffle);
    $('btnRepeat').classList.toggle('active', state.repeat !== 'off');
    $('btnFullRepeat').classList.toggle('active', state.repeat !== 'off');
    const repSvg = state.repeat === 'one'
      ? '<path d="M17 1l4 4-4 4"/><path d="M3 11V9a4 4 0 0 1 4-4h14"/><path d="M7 23l-4-4 4-4"/><path d="M21 13v2a4 4 0 0 1-4 4H3"/><path d="M11 10h1v4"/>'
      : '<path d="M17 1l4 4-4 4"/><path d="M3 11V9a4 4 0 0 1 4-4h14"/><path d="M7 23l-4-4 4-4"/><path d="M21 13v2a4 4 0 0 1-4 4H3"/>';
    $('icoRepeat').innerHTML = repSvg;
    $('icoFullRepeat').innerHTML = repSvg;

    const spd = SPEEDS[state.speedIdx];
    const spdTxt = `${spd.toFixed(spd % 1 === 0 ? 1 : 2)}×`;
    $('speedLabel').textContent = spdTxt;
    $('fullSpeedLabel').textContent = spdTxt;
    $('btnSpeed').classList.toggle('active', spd !== 1.0);
    $('btnFullSpeed').classList.toggle('active', spd !== 1.0);

    const sortObj = SORT_MODES.find((s) => s.key === state.sortMode) || SORT_MODES[0];
    $('sortLabel').textContent = sortObj.label;

    const pct = Math.round((state.muted ? 0 : state.volume) * 100);
    volumeBar.value = pct;
    $('volPct').textContent = `${pct}%`;
    $('icoVolume').innerHTML = pct === 0
      ? '<path d="M11 5L6 9H2v6h4l5 4V5z"/><path d="M23 9l-6 6M17 9l6 6"/>'
      : '<path d="M11 5L6 9H2v6h4l5 4V5z"/><path d="M15.54 8.46a5 5 0 0 1 0 7.07M19.07 4.93a10 10 0 0 1 0 14.14"/>';
    updateAbLoopUi();
  }

  function render() {
    renderCounts();
    renderPlaylistBar();
    renderTrackList();
    applyModeButtons();
    applyEqGains();
  }

  // --- Sleep Timer (On-Demand, Zero Idle Polling) ---
  let sleepTimerHandle = null;

  function stopSleepTimerHandle() {
    if (sleepTimerHandle !== null) {
      clearInterval(sleepTimerHandle);
      sleepTimerHandle = null;
    }
  }

  function startSleepTimerHandle() {
    stopSleepTimerHandle();
    sleepTimerHandle = setInterval(() => {
      if (!state.timerEndAt) { stopSleepTimerHandle(); return; }
      const rem = state.timerEndAt - Date.now();
      if (rem <= 0) {
        state.timerEndAt = 0;
        state.timerIdx = 0;
        stopSleepTimerHandle();
        $('timerLabel').textContent = '定時';
        $('fullTimerLabel').textContent = '定時';
        $('btnTimer').classList.remove('active');
        $('btnFullTimer').classList.remove('active');
        audio.pause();
        toast('睡眠定時結束，已自動暫停');
      } else {
        const m = `${Math.ceil(rem / 60000)}m`;
        $('timerLabel').textContent = m;
        $('fullTimerLabel').textContent = m;
      }
    }, 5000);
  }

  function cycleTimer() {
    state.timerIdx = (state.timerIdx + 1) % TIMERS.length;
    const mins = TIMERS[state.timerIdx];
    if (mins === 0) {
      state.timerEndAt = 0;
      stopSleepTimerHandle();
      $('timerLabel').textContent = '定時';
      $('fullTimerLabel').textContent = '定時';
      $('btnTimer').classList.remove('active');
      $('btnFullTimer').classList.remove('active');
      toast('已取消睡眠定時');
    } else {
      state.timerEndAt = Date.now() + mins * 60000;
      startSleepTimerHandle();
      $('timerLabel').textContent = `${mins}m`;
      $('fullTimerLabel').textContent = `${mins}m`;
      $('btnTimer').classList.add('active');
      $('btnFullTimer').classList.add('active');
      toast(`將於 ${mins} 分鐘後暫停`);
    }
  }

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

  // Full-screen player triggers
  $('btnExpandFull').onclick = (e) => { e.stopPropagation(); openFullPlayer(); };
  $('miniStageTrigger').onclick = () => openFullPlayer();
  $('btnCollapseFull').onclick = closeFullPlayer;
  $('btnFullStageMode').onclick = () => {
    state.fullStageMode = state.fullStageMode === 'ripple' ? 'cover' : 'ripple';
    savePrefs();
    applyFullStageMode();
  };
  $('btnFullVizParams').onclick = () => { renderVizParamsModal(); $('vizParamsModal').classList.remove('hidden'); };
  const closeVizParams = () => $('vizParamsModal').classList.add('hidden');
  $('btnCloseVizParams').onclick = closeVizParams;
  $('btnVizDone').onclick = closeVizParams;
  $('vizParamsModal').onclick = (e) => { if (e.target === $('vizParamsModal')) closeVizParams(); };
  $('btnVizReset').onclick = () => {
    state.vizParams = { ...DEFAULT_VIZ_PARAMS };
    syncAnalyserSettings();
    savePrefs();
    renderVizParamsModal();
    toast('已重設為預設波紋參數');
  };

  // Media Info events
  $('btnNowInfo').onclick = openMediaInfoModal;
  $('btnFullMediaInfo').onclick = openMediaInfoModal;
  const closeMediaInfo = () => $('mediaInfoModal').classList.add('hidden');
  $('btnCloseMediaInfo').onclick = closeMediaInfo;
  $('mediaInfoModal').onclick = (e) => { if (e.target === $('mediaInfoModal')) closeMediaInfo(); };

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
    const pl = getActiveCustomPlaylist();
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
    const pl = getActiveCustomPlaylist();
    if (!pl) return;
    if (!confirm(`確定要刪除播放清單「${pl.name}」嗎？（不會刪除本機音訊檔案）`)) return;
    state.playlists = state.playlists.filter((p) => p.id !== pl.id);
    state.activePlaylistId = FAVORITES_PL_ID;
    savePlaylists();
    render();
    toast(`已刪除「${pl.name}」`);
  };

  const openCurrentPlPicker = () => {
    if (!state.currentId) { toast('尚未播放曲目'); return; }
    openPlaylistModal(state.currentId);
  };
  $('btnNowAddPl').onclick = openCurrentPlPicker;
  $('btnFullAddPl').onclick = openCurrentPlPicker;

  // EQ Modal events
  const openEq = () => { renderEqModal(); $('eqModal').classList.remove('hidden'); };
  const closeEq = () => $('eqModal').classList.add('hidden');
  $('btnEq').onclick = openEq;
  $('btnFullEqTop').onclick = openEq;
  $('btnFullEqChip').onclick = openEq;
  $('btnCloseEq').onclick = closeEq;
  $('btnEqDone').onclick = closeEq;
  $('eqModal').onclick = (e) => { if (e.target === $('eqModal')) closeEq(); };
  $('btnEqToggle').onclick = () => { state.eqEnabled = !state.eqEnabled; ensureAudioGraph(); applyEqGains(); savePrefs(); };
  $('btnEqReset').onclick = () => {
    state.eqPreset = 'flat';
    state.eqGains = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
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

  let searchDebounce = null;
  $('searchInput').oninput = (e) => {
    state.search = e.target.value;
    $('btnClearSearch').classList.toggle('hidden', !state.search);
    if (searchDebounce) clearTimeout(searchDebounce);
    searchDebounce = setTimeout(() => renderTrackList(), 70);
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
    if (state.tab === 'favorites' || (state.tab === 'playlists' && state.activePlaylistId === FAVORITES_PL_ID)) {
      const favs = state.tracks.filter((t) => t.favorite);
      if (favs.length === 0) return;
      if (!confirm('確定要清空「最愛」播放清單嗎？（不會刪除曲目）')) return;
      for (const t of favs) { t.favorite = false; await dbPutTrack(t); }
      render();
      toast('已清空「最愛」清單');
      return;
    }
    if (state.tab === 'playlists') {
      const pl = getActiveCustomPlaylist();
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
    coverUrls.forEach((u) => { if (u) URL.revokeObjectURL(u); });
    coverUrls.clear();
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

  const doPrev = () => { if (audio.currentTime > 3) audio.currentTime = 0; else playAdjacent(-1); };
  const doNext = () => playAdjacent(1);
  const doShuffle = () => { state.shuffle = !state.shuffle; savePrefs(); applyModeButtons(); toast(state.shuffle ? '已開啟隨機播放' : '已關閉隨機播放'); };
  const doRepeat = () => {
    const order = ['all', 'one', 'off'];
    state.repeat = order[(order.indexOf(state.repeat) + 1) % order.length];
    savePrefs();
    applyModeButtons();
    toast(state.repeat === 'one' ? '單曲循環' : state.repeat === 'all' ? '列表循環' : '關閉循環');
  };
  const doSpeed = () => { state.speedIdx = (state.speedIdx + 1) % SPEEDS.length; audio.playbackRate = SPEEDS[state.speedIdx]; savePrefs(); applyModeButtons(); };
  const doFavCurrent = async () => {
    const t = state.tracks.find((x) => x.id === state.currentId);
    if (!t) return;
    t.favorite = !t.favorite;
    await dbPutTrack(t);
    updateNowPlayingUI(t);
    render();
  };

  $('btnPlay').onclick = () => togglePlay();
  $('btnFullPlay').onclick = () => togglePlay();
  $('btnPrev').onclick = doPrev;
  $('btnFullPrev').onclick = doPrev;
  $('btnNext').onclick = doNext;
  $('btnFullNext').onclick = doNext;
  $('btnShuffle').onclick = doShuffle;
  $('btnFullShuffle').onclick = doShuffle;
  $('btnRepeat').onclick = doRepeat;
  $('btnFullRepeat').onclick = doRepeat;
  $('btnSpeed').onclick = doSpeed;
  $('btnFullSpeed').onclick = doSpeed;
  $('btnAbLoop').onclick = handleAbLoopToggle;
  $('btnFullAbLoop').onclick = handleAbLoopToggle;
  $('btnTimer').onclick = cycleTimer;
  $('btnFullTimer').onclick = cycleTimer;
  $('btnNowFav').onclick = doFavCurrent;
  $('btnFullFav').onclick = doFavCurrent;

  const bindSeek = (bar) => {
    bar.oninput = () => {
      state.isSeeking = true;
      if (Number.isFinite(audio.duration)) {
        const t = fmtTime((bar.value / 1000) * audio.duration);
        $('timeCurrent').textContent = t;
        $('fullTimeCurrent').textContent = t;
      }
    };
    bar.onchange = () => {
      if (Number.isFinite(audio.duration)) audio.currentTime = (bar.value / 1000) * audio.duration;
      state.isSeeking = false;
    };
  };
  bindSeek(seekBar);
  bindSeek(fullSeekBar);

  volumeBar.oninput = () => { state.volume = Number(volumeBar.value) / 100; state.muted = state.volume === 0; audio.volume = state.volume; savePrefs(); applyModeButtons(); };
  $('btnMute').onclick = () => { state.muted = !state.muted; audio.volume = state.muted ? 0 : state.volume; applyModeButtons(); };

  function syncMediaPositionState() {
    if (!('mediaSession' in navigator) || !navigator.mediaSession.setPositionState) return;
    if (!Number.isFinite(audio.duration) || audio.duration <= 0) return;
    try {
      navigator.mediaSession.setPositionState({
        duration: audio.duration,
        playbackRate: audio.playbackRate || 1,
        position: Math.min(audio.duration, Math.max(0, audio.currentTime || 0))
      });
    } catch {}
  }

  audio.addEventListener('play', () => {
    if (idleSuspendTimer) { clearTimeout(idleSuspendTimer); idleSuspendTimer = null; }
    if (audioCtx && audioCtx.state === 'suspended') audioCtx.resume().catch(() => {});
    updatePlayButtonUI();
    startVisualizerLoop();
    syncMediaPositionState();
  });
  audio.addEventListener('pause', () => {
    updatePlayButtonUI();
    stopVisualizerLoop();
    renderIdleVisualizerOnce();
    syncMediaPositionState();
    if (idleSuspendTimer) clearTimeout(idleSuspendTimer);
    idleSuspendTimer = setTimeout(() => {
      if (audio.paused && audioCtx && audioCtx.state === 'running') {
        audioCtx.suspend().catch(() => {});
      }
    }, 4000);
  });
  audio.addEventListener('seeked', syncMediaPositionState);
  audio.addEventListener('ratechange', syncMediaPositionState);
  audio.addEventListener('timeupdate', () => {
    if (state.loopA >= 0 && state.loopB > state.loopA && audio.currentTime >= state.loopB) {
      audio.currentTime = state.loopA;
    }
    if (!state.isSeeking && Number.isFinite(audio.duration) && audio.duration > 0) {
      const val = Math.round((audio.currentTime / audio.duration) * 1000);
      seekBar.value = val;
      fullSeekBar.value = val;
      const curStr = fmtTime(audio.currentTime);
      const totStr = fmtTime(audio.duration);
      $('timeCurrent').textContent = curStr;
      $('timeTotal').textContent = totStr;
      $('fullTimeCurrent').textContent = curStr;
      $('fullTimeTotal').textContent = totStr;
    }
  });
  audio.addEventListener('loadedmetadata', () => {
    const totStr = fmtTime(audio.duration);
    $('timeTotal').textContent = totStr;
    $('fullTimeTotal').textContent = totStr;
    const t = state.tracks.find((x) => x.id === state.currentId);
    if (t && (!t.duration || t.duration === 0) && Number.isFinite(audio.duration)) {
      t.duration = audio.duration;
      if (!t.bitrateKbps && t.fileSize > 0 && t.duration > 0) {
        t.bitrateKbps = Math.round((t.fileSize * 8) / t.duration / 1000);
      }
      dbPutTrack(t).catch(() => {});
      updateNowPlayingUI(t);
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
    else if (e.key.toLowerCase() === 'f') { state.isFullOpen ? closeFullPlayer() : openFullPlayer(); }
    else if (e.key.toLowerCase() === 'i') openMediaInfoModal();
    else if (e.key.toLowerCase() === 'v' && state.isFullOpen) $('btnFullStageMode').click();
    else if (e.key === 'Escape' && state.isFullOpen) closeFullPlayer();
  });

  async function init() {
    applyTheme();
    applyModeButtons();
    applyEqGains();
    applyFullStageMode();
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
    requestAnimationFrame(animateVisualizers);
  }

  init();
})();
