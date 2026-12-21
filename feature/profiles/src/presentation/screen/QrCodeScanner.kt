/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.feature.profiles.presentation.screen

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.suanran.dreambox.locale.FlyTxt
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import timber.log.Timber
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import java.util.concurrent.Executors
import kotlin.coroutines.resume

@Composable
internal fun StableQrScanner(onScanned: (String) -> Unit) {
    val coroutineScope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    // 重试计数：递增后重建扫描器与预览并重新绑定（PM-15）。
    var retryCount by remember { mutableIntStateOf(0) }
    var bindFailed by remember { mutableStateOf(false) }
    val barcodeScanner = remember(retryCount) { createBarcodeScannerOrNull() }

    val currentOnScanned by rememberUpdatedState(onScanned)
    val hasScanned = remember(retryCount) {
        java.util.concurrent.atomic.AtomicBoolean(false)
    }
    // 自己绑定的 use case，释放时只 unbind 这些，不误伤其他相机使用者（PM-15）。
    val boundUseCases = remember { mutableListOf<androidx.camera.core.UseCase>() }

    DisposableEffect(barcodeScanner) { onDispose { barcodeScanner?.close() } }

    DisposableEffect(cameraExecutor) { onDispose { cameraExecutor.shutdown() } }

    // 扫描器不可用或绑定失败：显示错误 + 重试，不再静默黑屏（PM-15）。
    if (barcodeScanner == null || bindFailed) {
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            Text(text = FlyTxt.ProfilesPage.QrScanner.Unavailable)
            TextButton(
                text = FlyTxt.ProfilesPage.QrScanner.Retry,
                onClick = {
                    bindFailed = false
                    retryCount++
                },
            )
        }
        return
    }

    key(retryCount) {
        AndroidView(
            modifier = Modifier.fillMaxSize().clipToBounds(),
            factory = { context ->
                val previewView =
                    PreviewView(context).apply {
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                        layoutParams =
                            ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                    }

                val previewUseCase =
                    Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }

                val imageAnalysisUseCase =
                    ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                        .also {
                            it.setAnalyzer(cameraExecutor) { imageProxy ->
                                processStableQrImage(barcodeScanner, imageProxy) { text ->
                                    if (hasScanned.compareAndSet(false, true)) {
                                        currentOnScanned(text)
                                    }
                                }
                            }
                        }

                boundUseCases.clear()
                boundUseCases.add(previewUseCase)
                boundUseCases.add(imageAnalysisUseCase)

                coroutineScope.launch {
                    // Camera bind fault barrier: CameraX/OEM failures must not crash the scanner UI.
                    @Suppress("TooGenericExceptionCaught")
                    try {
                        val cameraProvider = context.getStableCameraProvider()
                        cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            previewUseCase,
                            imageAnalysisUseCase,
                        )
                    } catch (error: Exception) {
                        Timber.w(error, "Failed to bind camera lifecycle")
                        bindFailed = true
                    }
                }

                previewView
            },
            onRelease = { previewView ->
                // 异步取 provider，只 unbind 自己绑的 use case（PM-15）。
                val useCases = boundUseCases.toList()
                boundUseCases.clear()
                if (useCases.isNotEmpty()) {
                    val context = previewView.context
                    ProcessCameraProvider.getInstance(context).addListener(
                        {
                            runCatching {
                                ProcessCameraProvider.getInstance(context).get()
                                    .unbind(*useCases.toTypedArray())
                            }
                        },
                        ContextCompat.getMainExecutor(context),
                    )
                }
            },
        )
    }
}

@SuppressLint("UnsafeOptInUsageError")
internal fun processStableQrImage(
    barcodeScanner: BarcodeScanner,
    imageProxy: ImageProxy,
    onScanned: (String) -> Unit,
) {
    imageProxy.image?.let { image ->
        val inputImage = InputImage.fromMediaImage(image, imageProxy.imageInfo.rotationDegrees)

        barcodeScanner
            .process(inputImage)
            .addOnSuccessListener { barcodeList ->
                barcodeList
                    .firstOrNull { it.format == Barcode.FORMAT_QR_CODE }
                    ?.rawValue
                    ?.let { text -> onScanned(text) }
            }
            .addOnCompleteListener {
                imageProxy.image?.close()
                imageProxy.close()
            }
    } ?: imageProxy.close()
}

internal suspend fun Context.getStableCameraProvider(): ProcessCameraProvider =
    suspendCancellableCoroutine { continuation ->
        ProcessCameraProvider.getInstance(this).also { future ->
            future.addListener(
                {
                    if (continuation.isActive) {
                        continuation.resume(future.get())
                    }
                },
                ContextCompat.getMainExecutor(this),
            )
        }
    }

internal suspend fun readQrFromImage(context: Context, uri: Uri): String? =
    suspendCancellableCoroutine { continuation ->
        try {
            val inputImage = InputImage.fromFilePath(context, uri)
            val scanner =
                createBarcodeScannerOrNull()
                    ?: run {
                        if (continuation.isActive) {
                            continuation.resume(null)
                        }
                        return@suspendCancellableCoroutine
                    }
            continuation.invokeOnCancellation { scanner.close() }
            scanner
                .process(inputImage)
                .addOnSuccessListener { barcodes ->
                    val barcode = barcodes.firstOrNull { it.format == Barcode.FORMAT_QR_CODE }
                    if (continuation.isActive) {
                        continuation.resume(barcode?.rawValue)
                    }
                }
                .addOnFailureListener {
                    if (continuation.isActive) {
                        continuation.resume(null)
                    }
                }
                .addOnCompleteListener { scanner.close() }
        } catch (_: Exception) {
            if (continuation.isActive) {
                continuation.resume(null)
            }
        }
    }

private fun createBarcodeScannerOrNull(): BarcodeScanner? =
    runCatching { BarcodeScanning.getClient() }.getOrNull()
