# RifeFSRVideoEnhancer-Android Agent 接力交接文件 (`HANDOFF.md`)

> 最後更新於 2027-01-01 15:52 (UTC+8)。目前最新發布版本為 **v1.1.0**（`versionCode = 2`）。

## 1. 當前最新狀態

- **最新版本**：[`v1.1.0`](https://github.com/joey971018yt/RifeFSRVideoEnhancer-Android/releases/tag/v1.1.0)（`versionName = "1.1.0"`、`versionCode = 2`、`minSdk = 26`、`targetSdk = 35`、`arm64-v8a` / `armeabi-v7a`）
- **近期主要變更**：
  - `v1.1.0`：修復處理後無聲音問題（強化 MP4 音軌直通與 AAC-LC 轉碼備援、修正負 PTS），整合 10-bit HDR 端到端管線、影片格式參數狀態欄與自訂輸出碼率控制，並修復永久正式 APK 簽章設定。
  - `v1.0.0`：初始版本（RIFE v4.7 ONNX Runtime 補幀最高 120 FPS + AMD FSR 1.0 OpenGL ES 3.0 超分）。

---

## 2. Agent 接力協作規範與交接紀錄

> **本專案可能由多個 Agent 輪流協作開發。** 每位 Agent 接手前請先閱讀本節規則與最新紀錄，結束／交接前請在「交接紀錄」**最上方**補上一筆交接紀錄。

### 接力規則
1. **接手前**：先執行 `git status -sb && git log -n 5 --oneline`，確認當前分支、基準 Commit 與未提交改動。
2. **Release 文案須含白話說明（置於更新細節前）**：每次更新的 Release 文案說明（包含 GitHub Release 說明與更新日誌），**除了專業技術術語外，必須同時附上給一般大眾用戶閱讀的白話說明**，讓大眾用戶更容易理解這次更新帶來的變化。
   - **排版順序**：請將**白話說明放在技術／更新細節前面**。
   - **建議結構**：
     1. **白話說明（給一般用戶）**：用淺顯直白的語句說明這版修好了什麼問題、新增什麼實用功能、升級後看影片或匯出時會有什麼實際感受。
     2. **技術／更新細節（給進階用戶與開發者）**：保留完整的專業術語（如 `MediaCodec`、`EGL14`、`RGB10_A2`、`BT.2020 PQ/HLG`、AAC-LC、PTS、簽章與架構資訊等）。
   - **注意**：`.github/workflows/build-apk.yml` 目前直接於腳本內產生 `NOTES` 發布 Release，更新版本時請同步修改該處文案，確保白話說明放在更新細節前面。
3. **純文件提交**：若僅更新文件並推送至 `main`，commit message 請務必加上 `[skip ci]`，避免觸發不必要的 APK 建置與發布流程。
4. **永久簽章保護（嚴禁破壞）**：
   - Release 建置**禁止退回 debug keystore**，必須使用 GitHub Actions Secrets（`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`）對應的永久正式金鑰。
   - CI 內建憑證指紋比對保護：不可使用不同簽章憑證覆蓋已發布的 APK；若更換金鑰必須遞增 `versionName` 與 `versionCode`。
   - 嚴禁將任何 `*.jks` / `*.keystore` / `*.p12` 提交進版本庫。
5. **交接前**：在下方「交接紀錄」最上方新增一筆紀錄（時間、Agent／環境、Commit 狀態、完成內容、主要異動檔案、驗證結果、待辦與注意事項）。

### 標準紀錄模板
```markdown
### YYYY-MM-DD HH:mm (UTC+8) — <Agent 名稱>（<環境>）
- **Commit / 狀態**：`<基準 SHA>` → `<結束 SHA>`（或標註本地未提交改動）
- **完成內容**：...
- **主要異動檔案**：...
- **驗證結果**：...
- **待辦與注意事項**：...
```

### 交接紀錄（最新在前）

#### 2027-01-01 15:52 (UTC+8) — Antigravity（遠端文件維護）
- **Commit / 狀態**：`927faf5` → 本次純文件提交（`[skip ci]`）
- **完成內容**：建立專案首份 Agent 接力文件 `HANDOFF.md`，並納入「Release 文案除專業術語外須含白話說明，且白話說明置於更新細節前面」的規範。
- **主要異動檔案**：`HANDOFF.md`
- **驗證結果**：純文件新增，未修改程式碼或 workflow。
- **待辦與注意事項**：下次發布新版時，請一併將 `.github/workflows/build-apk.yml` 的 Release `NOTES` 模板調整為「白話說明在前、技術細節在後」的格式，並同步遞增 `app/build.gradle.kts` 的 `versionName` 與 `versionCode`。

---

## 3. 核心架構與關鍵檔案

- `app/build.gradle.kts`：應用程式版本（`versionName`、`versionCode`）、SDK、Compose 與 ONNX Runtime 相依設定及 Release 簽章檢核。
- `app/src/main/assets/rife_flownet.onnx`：RIFE v4.7 ONNX 模型（已設 `noCompress`）。
- `app/src/main/java/com/rifefsr/videoenhancer/engine/`：
  - `AudioTrackHelper.kt`：音軌直通檢查、AAC-LC 轉碼備援與 PTS 正規化。
  - `EnhancementConfig.kt`：增強設定與 HDR / 碼率參數。
  - `GlEnhancerContext.kt`：OpenGL ES 3.0 / EGL14 與 AMD FSR 1.0 著色器環境。
  - `RifeOnnxRunner.kt`：ONNX Runtime Android 補幀執行器。
  - `VideoEnhancementPipeline.kt`：`MediaExtractor` + `MediaCodec` + `MediaMuxer` 串流處理管線。
- `app/src/main/java/com/rifefsr/videoenhancer/ui/`：`EnhancerScreen.kt`、`EnhancerViewModel.kt`。
- `app/src/test/.../HdrPipelineLogicTest.kt`：HDR 管線邏輯單元測試。
- `scripts/convert_rife_to_onnx.py`：PyTorch RIFE v4.7 → ONNX 轉換腳本。
- `scripts/configure-release-signing.sh`：一次性永久簽章金鑰設定腳本（不可於 CI 執行）。

---

## 4. 建置與發布流程

- **本地編譯**：`gradle assembleRelease`（Release 需設定四個 `ANDROID_KEYSTORE_*` 環境變數；未設定時僅可執行 Debug 建置）。
- **CI 自動化（`.github/workflows/build-apk.yml`）**：
  - 使用 JDK 21、Gradle 8.8 與 `ANDROID_KEYSTORE_*` Secrets 建置已簽名 APK，並依 `app/build.gradle.kts` 的 `versionName` 動態發布 GitHub Release（`v<versionName>`）。
  - `.github/workflows/discord-notify.yml` 負責在公開 Release 發布後觸發 Discord 通知去重檢查。
