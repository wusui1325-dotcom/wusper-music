# Wusper Music

輕量、現代化、**零廣告、零追蹤、快速啟動**的開源音樂播放器，採用**現代黑白平面流線體 UI**，每個項目與操作按鈕皆配備極簡向量圖示，並完整支援**背景與鎖屏播放**。

- **網頁版（Cloudflare Pages）**：https://wusper-music.pages.dev
- **Android APK 下載**：前往 [GitHub Releases](https://github.com/wusui1325-dotcom/wusper-music/releases) 下載最新 `.apk`

## 設計特色

- **現代黑白平面流線體 UI**：高對比純黑／純白雙模式一鍵切換、膠囊流線圓角與極細邊框，無任何多餘裝飾。
- **全圖示化介面**：頂部工具列、分頁標籤、搜尋框、每首曲目列、播放控制、倍速、音效與睡眠定時按鈕皆配備統一線條風格的極簡 Icon。
- **零廣告、零污染**：網頁版零第三方追蹤與外部 CDN；Android 版甚至不申請 `INTERNET` 網路權限，完全本地運行。
- **背景播放支援**：
  - **Android**：基於 AndroidX Media3 (`ExoPlayer` + `MediaSessionService`) 前景媒體服務，支援背景播放、鎖屏與通知欄控制、耳機拔除自動暫停與音訊焦點管理。
  - **Web / PWA**：整合 Media Session API 系統媒體控制、Service Worker 離線快取、IndexedDB 本機曲庫持久化、即時黑白頻譜視覺化、3 段式 EQ、倍速與睡眠定時。

## 專案結構

```text
wusper-music/
├── web/                          # 零依賴 PWA 網頁播放器（部署於 Cloudflare Pages）
│   ├── index.html
│   ├── styles.css
│   ├── app.js
│   ├── manifest.json
│   ├── sw.js
│   └── icon.svg
├── android/                      # 原生 Kotlin + Media3 Android 應用程式
│   ├── app/src/main/java/com/wusper/music/
│   │   ├── MainActivity.kt
│   │   ├── PlaybackService.kt
│   │   ├── MusicRepository.kt
│   │   ├── TrackAdapter.kt
│   │   └── Track.kt
│   └── app/src/main/res/         # 黑白流線體介面佈局與全套向量圖示
└── .github/workflows/
    └── android-build.yml         # 自動編譯與發布 Android APK
```

## 授權

本專案採用 [MIT License](LICENSE) 開源釋出。
