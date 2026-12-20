# Wusper Music

輕量、現代化、**零廣告、零追蹤、快速啟動**的開源音樂播放器，採用**現代空間美學 UI**，每個項目與操作按鈕皆配備極簡向量圖示，支援**平板雙欄適配、自動主題、杜比／無損高解析音訊、即時碼率與 Media Info、封面／波紋視覺化切換、10 段 EQ（內建全套 Apple Music 官方調音）、A-B 區間循環與背景播放**。

- **網頁版（Cloudflare Pages）**：https://music.wusper.com
- **Android APK 下載**：前往 [GitHub Releases](https://github.com/wusui1325-dotcom/wusper-music/releases) 下載最新 `.apk`

## 功能特色

- **平板端雙欄適配**：Android（`sw600dp+`）與網頁版皆針對平板大螢幕優化，主畫面採雙欄分頁設計，全螢幕播放器切換為左視覺舞台／右控制資訊雙欄佈局。
- **全螢幕封面／音樂波紋視覺化切換**：全螢幕播放器內建一鍵切換「專輯封面」與「隨音樂波動的即時 FFT 波紋」，支援 14 項音訊響應、三頻段權重、幾何動態物理與光效軌跡參數即時微調（Android 端以內部 PCM Tap 實現，維持零 `RECORD_AUDIO` 權限）。
- **即時碼率與 Media Info 檢視器**：全螢幕播放器即時顯示解碼碼率（`kbps`）與取樣規格，並提供一鍵開啟完整 Media Info 技術資訊視窗與複製功能。
- **現代空間美學 UI + 自動主題**：預設自動跟隨系統深淺色，並可於「自動 / 純黑 / 純白」之間一鍵切換；所有按鈕與列表皆配有一致線條風格的向量 Icon。
- **音質與取樣率自動標記**：自動解析音訊檔案標頭與即時解碼資訊，顯示 `DOLBY ATMOS`、`DOLBY`、`HI-RES`、`無損`、`HQ` 與取樣率（如 `24-bit · 96 kHz`、`48 kHz`、`320 kbps`）。
- **更多進階播放功能**：支援 10 段等化器（EQ，含 22 款 Apple Music 官方調音與深夜動態壓縮）、A-B 區間循環、曲目排序（最新／名稱／演出者／時長／音質）、待播清單檢視，以及將「最愛」完整整合為內建播放清單。
- **零廣告、背景播放**：Android 端不申請 `INTERNET` 與 `RECORD_AUDIO` 權限，基於 AndroidX Media3 `MediaSessionService` 支援背景與鎖屏控制；網頁版支援 Media Session API 與內嵌封面解析。

## 授權

本專案採用 [MIT License](LICENSE) 開源釋出。
