# RIFE + AMD FSR 1.0 影片補幀與超分 Android App

原生 Android 版本的影片補幀與超分工具（支援 Android 8.0 / API 26 以上），結合 **RIFE v4.7 (ONNX Runtime Android)** 光流補幀模型與 **AMD FidelityFX Super Resolution 1.0 (OpenGL ES 3.0 EASU + RCAS)** GPU 著色器。

## 核心功能

- **獨立開關與倍率選擇**：
  - **RIFE AI 補幀**：獨立開關，載入影片後自動依原片幀率開放可用的整數倍率，**最高支援 120 FPS**，內建轉場硬切偵測避免果凍偽影。
  - **AMD FSR 1.0 超分**：獨立開關，支援 **1.5x** 與 **2.0x** 倍率，採用官方 12-tap EASU 邊緣自適應放大 + RCAS 去噪自適應銳化。
  - **同時開啟補幀 + 超分**：自動依 **「先於原解析度 RIFE 補幀 → 後 AMD FSR 1.0 超分」** 流程在 GPU 上無損串接。
- **硬體串流架構**：`MediaExtractor` + `MediaCodec` 硬體解碼（`SurfaceTexture` OES 零拷貝）→ OpenGL ES 3.0 GPU 運算 → `MediaCodec` 硬體編碼（HEVC / H.264）+ `MediaMuxer` 原音軌交錯混流，支援直向／旋轉影片自動保留方向。

## 重新轉換 RIFE v4.7 ONNX 模型

```bash
python3 scripts/convert_rife_to_onnx.py
```

## 自行編譯 APK

```bash
gradle assembleRelease
```

編譯產出的已簽名 APK 位於 `app/build/outputs/apk/release/app-release.apk`。
