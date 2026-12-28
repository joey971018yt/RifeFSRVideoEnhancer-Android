package com.rifefsr.videoenhancer

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rifefsr.videoenhancer.ui.EnhancerScreen
import com.rifefsr.videoenhancer.ui.EnhancerViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val darkTheme = isSystemInDarkTheme()
            val ctx = LocalContext.current
            val colorScheme = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    if (darkTheme) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
                }
                darkTheme -> darkColorScheme()
                else -> lightColorScheme()
            }

            MaterialTheme(colorScheme = colorScheme) {
                val vm: EnhancerViewModel = viewModel()
                val uiState by vm.uiState.collectAsState()

                // Keep screen awake during video interpolation / upscaling
                LaunchedEffect(uiState.isProcessing) {
                    if (uiState.isProcessing) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                // Request HDR window color mode when previewing an HDR output video
                val previewIsHdr = uiState.result?.isHdrOutput == true
                LaunchedEffect(previewIsHdr) {
                    window.colorMode = if (previewIsHdr) {
                        ActivityInfo.COLOR_MODE_HDR
                    } else {
                        ActivityInfo.COLOR_MODE_DEFAULT
                    }
                }

                val galleryPicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.PickVisualMedia()
                ) { uri ->
                    if (uri != null) vm.onVideoSelected(uri)
                }

                val filePicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) vm.onVideoSelected(uri)
                }

                val legacyWritePermission = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { granted ->
                    if (granted) vm.saveResultToGallery()
                }

                EnhancerScreen(
                    state = uiState,
                    onPickFromGallery = {
                        galleryPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        )
                    },
                    onPickFromFiles = {
                        filePicker.launch(arrayOf("video/*"))
                    },
                    onToggleHdr10Bit = vm::setEnableHdr10BitPipeline,
                    onToggleRife = vm::setEnableRife,
                    onSelectRifeMultiplier = vm::setRifeMultiplier,
                    onToggleFsr = vm::setEnableFsr,
                    onSelectFsrScale = vm::setFsrScale,
                    onSelectBitratePreset = vm::setBitratePreset,
                    onChangeCustomBitrateMbps = vm::setCustomBitrateMbps,
                    onStartEnhancement = vm::startEnhancement,
                    onCancelEnhancement = vm::cancelEnhancement,
                    onSaveToGallery = {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
                        ) {
                            legacyWritePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        } else {
                            vm.saveResultToGallery()
                        }
                    },
                    onShareResult = {
                        vm.buildShareIntent()?.let { startActivity(it) }
                    }
                )
            }
        }
    }
}
