# Wusper Music

輕量、現代化、**零廣告、零追蹤、快速啟動**的開源音樂播放器，採用**現代黑白平面流線體 UI**，每個項目與操作按鈕皆配備極簡向量圖示，支援**自動主題、杜比／無損高解析音訊、音質取樣率標記、5 段 EQ 與背景播放**。

- **網頁版（Cloudflare Pages）**：https://music.wusper.com
- **Android APK 下載**：前往 [GitHub Releases](https://github.com/wusui1325-dotcom/wusper-music/releases) 下載最新 `.apk`

## 功能特色

- **現代黑白平面流線體 UI + 自動主題**：預設自動跟隨系統深淺色，並可於「自動 / 純黑 / 純白」之間一鍵切換；所有按鈕與列表皆配有一致線條風格的向量 Icon。
- **音質與取樣率自動標記**：自動解析音訊檔案標頭與即時解碼資訊，顯示 `DOLBY ATMOS`、`DOLBY`、`HI-RES`、`無損`、`HQ` 與取樣率（如 `24-bit · 96 kHz`、`48 kHz`、`320 kbps`）。
- **杜比與無損支援**：支援 FLAC、WAV、ALAC、AIFF、AC-3、E-AC-3（Dolby Digital Plus / Atmos）；Android 端啟用 ExoPlayer 高精度 Float AudioSink 與空間音訊屬性。
- **5 段等化器 (EQ)**：雙端皆支援 5 段頻率微調（`60 Hz` – `14 kHz`）與多組預設（原音、重低音、人聲、清澈、劇院／空間），設定自動保存。
- **Android 單曲全螢幕播放器**：主畫面採用輕巧迷你播放列，點擊即可流暢展開單曲全螢幕沉浸播放器，支援內嵌封面顯示、音質標籤、EQ 與完整播放控制。
- **零廣告、背景播放**：Android 端不申請 `INTERNET` 權限，基於 AndroidX Media3 `MediaSessionService` 支援背景與鎖屏控制；網頁版整合 PWA 離線快取與 Media Session API。

## 授權

本專案採用 [MIT License](LICENSE) 開源釋出。
