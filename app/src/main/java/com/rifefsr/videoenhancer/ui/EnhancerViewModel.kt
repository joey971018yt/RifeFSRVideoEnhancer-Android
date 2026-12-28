package com.rifefsr.videoenhancer.ui

import android.app.Application
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rifefsr.videoenhancer.engine.BitratePreset
import com.rifefsr.videoenhancer.engine.EnhancementCancelledException
import com.rifefsr.videoenhancer.engine.EnhancementOptions
import com.rifefsr.videoenhancer.engine.EnhancementResult
import com.rifefsr.videoenhancer.engine.FsrScaleOption
import com.rifefsr.videoenhancer.engine.HdrDeviceCapabilities
import com.rifefsr.videoenhancer.engine.PipelineCancelToken
import com.rifefsr.videoenhancer.engine.ProcessingProgress
import com.rifefsr.videoenhancer.engine.VideoEnhancementPipeline
import com.rifefsr.videoenhancer.engine.VideoMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.roundToInt

data class EnhancerUiState(
    val sourceMetadata: VideoMetadata? = null,
    val options: EnhancementOptions = EnhancementOptions(),
    val deviceHdrCapabilities: HdrDeviceCapabilities? = null,
    val isLoadingSource: Boolean = false,
    val isProcessing: Boolean = false,
    val progress: ProcessingProgress? = null,
    val result: EnhancementResult? = null,
    val errorMessage: String? = null,
    val statusBanner: String? = null
) {
    val availableRifeMultipliers: List<Int>
        get() = EnhancementOptions.validMultipliers(sourceMetadata?.nominalFps)

    val canStartProcessing: Boolean
        get() {
            val meta = sourceMetadata ?: return false
            if (isProcessing || isLoadingSource) return false
            if (!options.isAnyEnabled) return false
            if (options.enableRife && EnhancementOptions.validMultipliers(meta.nominalFps).isEmpty()) {
                return false
            }
            return true
        }
}

class EnhancerViewModel(application: Application) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(EnhancerUiState())
    val uiState: StateFlow<EnhancerUiState> = _uiState.asStateFlow()

    private var cancelToken: PipelineCancelToken? = null

    init {
        viewModelScope.launch {
            val caps = withContext(Dispatchers.Default) { HdrDeviceCapabilities.probe() }
            _uiState.update { it.copy(deviceHdrCapabilities = caps) }
        }
    }

    fun onVideoSelected(uri: Uri) {
        val app = getApplication<Application>()
        _uiState.update { it.copy(isLoadingSource = true, errorMessage = null, statusBanner = null) }

        viewModelScope.launch {
            try {
                val displayName = withContext(Dispatchers.IO) { queryDisplayName(app, uri) }
                val meta = withContext(Dispatchers.IO) { VideoMetadata.load(app, uri, displayName) }

                // Clean up previous temporary output video
                _uiState.value.result?.outputFile?.let { oldFile ->
                    withContext(Dispatchers.IO) { runCatching { oldFile.delete() } }
                }

                _uiState.update { state ->
                    val validMults = EnhancementOptions.validMultipliers(meta.nominalFps)
                    val rifeAdjusted = when {
                        validMults.isEmpty() -> state.options.copy(enableRife = false)
                        !validMults.contains(state.options.rifeMultiplier) -> {
                            state.options.copy(rifeMultiplier = validMults.last())
                        }
                        else -> state.options
                    }
                    val adjustedOpts = if (!rifeAdjusted.hasUserEditedCustomBitrate) {
                        val recMed = rifeAdjusted.recommendedBitrates(meta).mediumMbps
                        rifeAdjusted.copy(customBitrateMbps = recMed)
                    } else {
                        rifeAdjusted
                    }
                    state.copy(
                        sourceMetadata = meta,
                        options = adjustedOpts,
                        isLoadingSource = false,
                        progress = null,
                        result = null,
                        errorMessage = null
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingSource = false,
                        errorMessage = e.localizedMessage ?: "載入影片失敗。"
                    )
                }
            }
        }
    }

    fun setEnableRife(enabled: Boolean) {
        _uiState.update { it.copy(options = it.options.copy(enableRife = enabled), errorMessage = null) }
    }

    fun setRifeMultiplier(multiplier: Int) {
        _uiState.update { it.copy(options = it.options.copy(rifeMultiplier = multiplier), errorMessage = null) }
    }

    fun setEnableFsr(enabled: Boolean) {
        _uiState.update { it.copy(options = it.options.copy(enableFsr = enabled), errorMessage = null) }
    }

    fun setFsrScale(scale: FsrScaleOption) {
        _uiState.update { it.copy(options = it.options.copy(fsrScale = scale), errorMessage = null) }
    }

    fun setEnableHdr10BitPipeline(enabled: Boolean) {
        _uiState.update {
            it.copy(options = it.options.copy(enableHdr10BitPipeline = enabled), errorMessage = null)
        }
    }

    fun setBitratePreset(preset: BitratePreset) {
        _uiState.update { state ->
            val updatedOptions = if (preset == BitratePreset.CUSTOM && !state.options.hasUserEditedCustomBitrate) {
                val recMed = state.options.recommendedBitrates(state.sourceMetadata).mediumMbps
                state.options.copy(
                    bitratePreset = preset,
                    customBitrateMbps = recMed
                )
            } else {
                state.options.copy(bitratePreset = preset)
            }
            state.copy(options = updatedOptions, errorMessage = null)
        }
    }

    fun setCustomBitrateMbps(mbps: Float) {
        val clamped = mbps.coerceIn(
            EnhancementOptions.MIN_CUSTOM_BITRATE_MBPS,
            EnhancementOptions.MAX_CUSTOM_BITRATE_MBPS
        )
        val rounded = (clamped * 10f).roundToInt() / 10f
        _uiState.update {
            it.copy(
                options = it.options.copy(
                    bitratePreset = BitratePreset.CUSTOM,
                    customBitrateMbps = rounded,
                    hasUserEditedCustomBitrate = true
                ),
                errorMessage = null
            )
        }
    }

    fun startEnhancement() {
        val current = _uiState.value
        val meta = current.sourceMetadata ?: return
        if (current.isProcessing) return

        current.result?.outputFile?.let { oldFile ->
            runCatching { oldFile.delete() }
        }

        val token = PipelineCancelToken()
        cancelToken = token

        _uiState.update {
            it.copy(
                isProcessing = true,
                result = null,
                errorMessage = null,
                statusBanner = null,
                progress = ProcessingProgress(
                    fractionCompleted = 0f,
                    processedOutputFrames = 0,
                    estimatedTotalOutputFrames = meta.estimatedFrameCount,
                    currentProcessingFps = 0.0,
                    stageDescription = "正在初始化 OpenGL ES 與 RIFE ONNX 引擎..."
                )
            )
        }

        val app = getApplication<Application>()
        val selectedOptions = current.options

        viewModelScope.launch {
            try {
                val res = VideoEnhancementPipeline.processVideo(
                    context = app,
                    metadata = meta,
                    options = selectedOptions,
                    cancelToken = token,
                    onProgress = { prog ->
                        _uiState.update { st ->
                            if (st.isProcessing) st.copy(progress = prog) else st
                        }
                    }
                )
                _uiState.update {
                    it.copy(
                        isProcessing = false,
                        result = res,
                        statusBanner = "影片處理完成！"
                    )
                }
            } catch (_: EnhancementCancelledException) {
                _uiState.update {
                    it.copy(
                        isProcessing = false,
                        progress = null,
                        statusBanner = "已取消處理。"
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isProcessing = false,
                        progress = null,
                        errorMessage = e.localizedMessage ?: "影片處理失敗。"
                    )
                }
            } finally {
                cancelToken = null
            }
        }
    }

    fun cancelEnhancement() {
        cancelToken?.cancel()
    }

    fun saveResultToGallery() {
        val outputFile = _uiState.value.result?.outputFile ?: return
        val app = getApplication<Application>()

        viewModelScope.launch {
            _uiState.update { it.copy(errorMessage = null, statusBanner = null) }
            try {
                withContext(Dispatchers.IO) {
                    val fileName = "RifeFSR_${System.currentTimeMillis()}.mp4"
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/RifeFSR")
                            put(MediaStore.Video.Media.IS_PENDING, 1)
                        }
                        val resolver = app.contentResolver
                        val itemUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("無法建立相簿檔案項目")

                        try {
                            resolver.openOutputStream(itemUri)?.use { out ->
                                FileInputStream(outputFile).use { input ->
                                    input.copyTo(out)
                                }
                            } ?: throw IllegalStateException("無法開啟相簿寫入串流")

                            values.clear()
                            values.put(MediaStore.Video.Media.IS_PENDING, 0)
                            resolver.update(itemUri, values, null, null)
                        } catch (e: Exception) {
                            resolver.delete(itemUri, null, null)
                            throw e
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        val moviesDir = File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                            "RifeFSR"
                        ).apply { mkdirs() }
                        val dest = File(moviesDir, fileName)
                        FileInputStream(outputFile).use { input ->
                            FileOutputStream(dest).use { out ->
                                input.copyTo(out)
                            }
                        }
                        val values = ContentValues().apply {
                            put(MediaStore.Video.Media.DATA, dest.absolutePath)
                            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        }
                        app.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    }
                }
                _uiState.update { it.copy(statusBanner = "已成功儲存至手機相簿（Movies/RifeFSR）！") }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(errorMessage = "儲存至相簿失敗：${e.localizedMessage ?: "請改用右側「分享 / 存檔」"}")
                }
            }
        }
    }

    fun buildShareIntent(): Intent? {
        val outputFile = _uiState.value.result?.outputFile ?: return null
        val app = getApplication<Application>()
        val contentUri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", outputFile)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, "分享增強後的影片")
    }

    private fun queryDisplayName(app: Application, uri: Uri): String {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(0)
                if (!name.isNullOrBlank()) return name
            }
        }
        return uri.lastPathSegment ?: "影片"
    }

    override fun onCleared() {
        super.onCleared()
        cancelToken?.cancel()
    }
}
