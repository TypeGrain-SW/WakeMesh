package dev.wakemesh.app.ui.pairing

import android.content.Context
import android.util.Size
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraUnavailableException
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.InitializationException
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.wakemesh.app.R
import dev.wakemesh.runtime.pairing.isPairingCode
import java.util.concurrent.Executors
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

/** Enough for a code that fills a third of the picture. */
private val FrameSize = Size(1280, 720)
private const val KEEP_OPEN_MS = 10_000L

/** A forgotten scanner closes after two minutes. */
private const val KEEP_OPEN_TIMES = 12

/** Nothing is stored: a frame lives until the next one. */
@Composable
internal fun Scanner(onFound: (String) -> Unit, onKeepOpen: () -> Unit, onStop: () -> Unit) {
    var isForeign by remember { mutableStateOf(false) }
    var hasFailed by remember { mutableStateOf(false) }
    val currentKeepOpen by rememberUpdatedState(onKeepOpen)
    val currentStop by rememberUpdatedState(onStop)
    LaunchedEffect(Unit) {
        repeat(KEEP_OPEN_TIMES) {
            currentKeepOpen()
            delay(KEEP_OPEN_MS)
        }
        currentStop()
    }
    Said(stringResource(if (hasFailed) R.string.pair_scan_failed else R.string.pair_scan_text))
    if (isForeign) Text(stringResource(R.string.pair_scan_foreign), color = MaterialTheme.colorScheme.error)
    // Above the picture, which takes the whole height of a tablet on its side.
    OutlinedButton(onStop) { Text(stringResource(R.string.editor_cancel)) }
    if (!hasFailed) {
        CameraView(
            onText = { if (isPairingCode(it)) onFound(it) else isForeign = true },
            onFailed = { hasFailed = true },
        )
    }
}

@Composable
private fun CameraView(onText: (String) -> Unit, onFailed: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val currentText by rememberUpdatedState(onText)
    val currentFailed by rememberUpdatedState(onFailed)
    var request by remember { mutableStateOf<SurfaceRequest?>(null) }
    var seen by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(seen) { seen?.let { currentText(it) } }
    LaunchedEffect(owner) {
        try {
            watch(context.applicationContext, owner, onRequest = { request = it }, onText = { seen = it })
        } catch (_: InitializationException) {
            currentFailed()
        } catch (_: CameraUnavailableException) {
            currentFailed()
        } catch (_: IllegalArgumentException) {
            // No camera of the device can do both, the picture and the reading.
            currentFailed()
        }
    }
    Box(Modifier.widthIn(max = 480.dp).fillMaxWidth().aspectRatio(1f).clipToBounds()) {
        request?.let { CameraXViewfinder(surfaceRequest = it, modifier = Modifier.matchParentSize()) }
    }
}

/** Runs until it is cancelled. */
private suspend fun watch(context: Context, owner: LifecycleOwner, onRequest: (SurfaceRequest) -> Unit, onText: (String) -> Unit) {
    val provider = ProcessCameraProvider.awaitInstance(context)
    val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
        CameraSelector.DEFAULT_BACK_CAMERA
    } else {
        CameraSelector.DEFAULT_FRONT_CAMERA
    }
    val preview = Preview.Builder().build().apply { setSurfaceProvider(onRequest) }
    val size = ResolutionStrategy(FrameSize, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
    val analysis = ImageAnalysis.Builder()
        .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(size).build())
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .build()
    val executor = Executors.newSingleThreadExecutor()
    val session = SessionConfig(preview, analysis)
    try {
        analysis.setAnalyzer(executor) { frame -> frame.use { it.readQr()?.let(onText) } }
        val _ = provider.bindToLifecycle(owner, selector, session)
        awaitCancellation()
    } finally {
        provider.unbind(session)
        analysis.clearAnalyzer()
        executor.shutdown()
    }
}

private fun ImageProxy.readQr(): String? {
    val plane = planes[0]
    // The last row may end without its padding.
    val luma = ByteArray(plane.rowStride * height)
    plane.buffer.get(luma, 0, minOf(plane.buffer.remaining(), luma.size))
    return readQr(luma, plane.rowStride, width, height)
}
