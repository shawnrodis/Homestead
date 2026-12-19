package com.shawnrodis.homesteadcompanion

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Live viewfinder QR scanner (the old take-a-photo flow failed on
 *  dense codes off a monitor). Decodes every frame with ML Kit
 *  until a QR code is found, then reports it once. */
@Composable
fun QrScanner(onFound: (String) -> Unit, onCancel: () -> Unit) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var denied by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { ok -> granted = ok; denied = !ok }
    LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }

    Column(
        Modifier.fillMaxSize().background(Color.Black).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Scan the pairing QR code", color = Color.White, fontSize = 18.sp)
        Text(
            "Point the camera at the code on the desktop screen. " +
                "It reads live — no photo needed.",
            color = Color(0xFFBDBDBD), fontSize = 13.sp,
        )
        Box(Modifier.fillMaxWidth().weight(1f)) {
            if (granted) {
                val found = remember { AtomicBoolean(false) }
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { c ->
                        val previewView = PreviewView(c)
                        val providerFuture = ProcessCameraProvider.getInstance(c)
                        providerFuture.addListener({
                            val provider = providerFuture.get()
                            val preview = Preview.Builder().build().also {
                                it.setSurfaceProvider(previewView.surfaceProvider)
                            }
                            val scanner = BarcodeScanning.getClient()
                            val analysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                            analysis.setAnalyzer(Executors.newSingleThreadExecutor()) { proxy: ImageProxy ->
                                val media = proxy.image
                                if (media == null || found.get()) {
                                    proxy.close()
                                } else {
                                    val image = InputImage.fromMediaImage(
                                        media, proxy.imageInfo.rotationDegrees,
                                    )
                                    scanner.process(image)
                                        .addOnSuccessListener { codes ->
                                            val raw = codes.firstOrNull {
                                                it.format == Barcode.FORMAT_QR_CODE
                                            }?.rawValue
                                            if (!raw.isNullOrEmpty() &&
                                                found.compareAndSet(false, true)
                                            ) {
                                                onFound(raw)
                                            }
                                        }
                                        .addOnCompleteListener { proxy.close() }
                                }
                            }
                            try {
                                provider.unbindAll()
                                provider.bindToLifecycle(
                                    lifecycleOwner,
                                    CameraSelector.DEFAULT_BACK_CAMERA,
                                    preview, analysis,
                                )
                            } catch (e: Exception) { /* preview stays blank; cancel works */ }
                        }, ContextCompat.getMainExecutor(c))
                        previewView
                    },
                )
            } else {
                Text(
                    if (denied) "Camera permission denied — paste the pairing code instead."
                    else "Waiting for camera permission…",
                    color = Color(0xFFBDBDBD), fontSize = 14.sp,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
        OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
            Text("Cancel", color = Color.White)
        }
    }
}
