package com.pococam

import android.content.Intent
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.hardware.camera2.CameraMetadata
import android.net.Uri
import android.view.View
import android.widget.Toast
import androidx.camera.core.ImageCapture
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private val Accent = Color(0xFFFFC233)

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) = Text(
    text, color = if (selected) Color.Black else Color.White, fontSize = 13.sp,
    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
    modifier = Modifier.clip(CircleShape).background(if (selected) Accent else Color(0x33FFFFFF))
        .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 7.dp))

@Composable
private fun Strip(content: @Composable RowScope.() -> Unit) = Row(
    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = content)

@Composable
private fun Dial(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) =
    Row(Modifier.padding(horizontal = 16.dp).height(34.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(96.dp), Color.White, fontSize = 12.sp)
        Slider(value, onChange, valueRange = range)
    }

@Composable
fun CameraScreen() {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val engine = remember { CameraEngine(context) }
    val view = remember { PreviewView(context).apply {
        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        scaleType = PreviewView.ScaleType.FIT_CENTER
    } }
    val processing = remember { Mutex() }

    var mode by remember { mutableStateOf(Mode.PHOTO) }
    var front by remember { mutableStateOf(false) }
    var flash by remember { mutableIntStateOf(0) } // off, auto, on, torch
    var zoom by remember { mutableFloatStateOf(1f) }
    var extraZoom by remember { mutableFloatStateOf(1f) }
    var look by remember { mutableStateOf(Processing.Look.NATURAL) }
    var ar by remember { mutableStateOf(ArFx.OFF) }
    var dr by remember { mutableStateOf(true) }
    var blur by remember { mutableFloatStateOf(0.6f) }
    var manual by remember { mutableStateOf(Manual()) }
    var limits by remember { mutableStateOf(Limits()) }
    var ready by remember { mutableStateOf(false) }
    var shooting by remember { mutableStateOf(false) }
    var pending by remember { mutableIntStateOf(0) }
    var last by remember { mutableStateOf<Uri?>(null) }
    var time by remember { mutableFloatStateOf(0f) }

    fun toast(s: String) = Toast.makeText(context, s, Toast.LENGTH_SHORT).show()
    fun applyFlash() = engine.setFlash(
        when (flash) { 1 -> ImageCapture.FLASH_MODE_AUTO; 2 -> ImageCapture.FLASH_MODE_ON; else -> ImageCapture.FLASH_MODE_OFF },
        flash == 3)

    LaunchedEffect(mode, front) {
        ready = false
        try {
            engine.bind(owner, view, mode, front)
            limits = engine.limits
            manual = Manual()
            extraZoom = engine.setZoom(zoom)
            applyFlash()
            if (mode == Mode.PRO) engine.setManual(manual)
            ready = true
        } catch (e: Exception) { toast("Camera error: ${e.message}") }
    }
    DisposableEffect(Unit) { onDispose { engine.release() } }
    LaunchedEffect(ar) { while (ar != ArFx.OFF) withFrameNanos { time = (it % 1_000_000_000_000L) / 1e9f } }

    // Live colour preview. 50MP saves the untouched sensor image, so it has no look.
    LaunchedEffect(look, mode) {
        val paint = Paint()
        if (mode != Mode.HIRES) paint.colorFilter = ColorMatrixColorFilter(look.matrix)
        view.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
    }

    fun shoot() {
        if (!ready || shooting || pending >= 2) return
        shooting = true
        // Freeze the settings used for this photo.
        val m = mode; val f = front; val z = extraZoom; val l = look; val fx = ar; val t = time; val d = dr; val b = blur
        val vendor = engine.usingExtension
        scope.launch {
            try {
                if (m == Mode.HIRES) {
                    val uri = engine.takeToGallery()
                    last = uri
                    val info = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, info) }
                    toast("Saved ${(info.outWidth * info.outHeight / 1e6).roundToInt()} MP" + if (z > 1f) " (not cropped)" else "")
                    return@launch
                }
                val first = engine.take()
                var stacker: Processing.NightStacker? = null
                val base = withContext(Dispatchers.Default) { Photos.upright(first, f, z) }
                if (m == Mode.NIGHT && !vendor) {
                    val w = base.width; val h = base.height
                    val night = withContext(Dispatchers.Default) { Processing.NightStacker(w, h, Photos.pixels(base)) }
                    stacker = night
                    repeat(5) {
                        val next = engine.take()
                        withContext(Dispatchers.Default) {
                            val bmp = Photos.upright(next, f, z)
                            if (bmp.width == w && bmp.height == h) night.add(Photos.pixels(bmp))
                            bmp.recycle()
                        }
                    }
                }
                pending++
                launch {
                    try {
                        last = processing.withLock { withContext(Dispatchers.Default) {
                            val w = base.width; val h = base.height
                            val px = stacker?.result() ?: Photos.pixels(base)
                            val strength = when {
                                !d || vendor || m == Mode.PRO -> 0f
                                m == Mode.NIGHT -> 0.8f
                                m == Mode.PORTRAIT -> 0.3f
                                else -> 0.5f
                            }
                            if (strength > 0f) Processing.toneMap(px, w, h, strength)
                            if (m == Mode.PORTRAIT) Photos.portrait(base, px, b)
                            base.setPixels(px, 0, w, 0, 0, w, h)
                            Photos.save(context, base, l, fx, t)
                        } }
                    } catch (e: Throwable) { toast("Processing failed: ${e.message}") }
                    finally { pending-- }
                }
            } catch (e: Throwable) { toast("Capture failed: ${e.message}") }
            finally { shooting = false }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Strip {
            Chip("⚡ " + listOf("Off", "Auto", "On", "Torch")[flash], flash != 0) { flash = (flash + 1) % 4; applyFlash() }
            Chip("Tone boost", dr) { dr = !dr }
            if (pending > 0) Text("Processing…", color = Accent, fontSize = 13.sp)
        }

        Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f).clipToBounds()) {
            AndroidView({ view }, Modifier.fillMaxSize().graphicsLayer(scaleX = extraZoom, scaleY = extraZoom))
            Canvas(Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures { p ->
                    val s = extraZoom
                    val x = (p.x - size.width / 2f) / s + size.width / 2f
                    val y = (p.y - size.height / 2f) / s + size.height / 2f
                    engine.focusAt(view.meteringPointFactory.createPoint(x, y))
                }
            }) { drawIntoCanvas { drawAr(it.nativeCanvas, ar, size.width, size.height, time) } }
            if (shooting && mode == Mode.NIGHT) Text("Hold still…", Modifier.align(Alignment.Center), Accent, 20.sp)
            Row(Modifier.align(Alignment.BottomCenter).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1f, 2f, 5f, 10f).forEach { z ->
                    Chip("${z.toInt()}x", zoom == z) { zoom = z; extraZoom = engine.setZoom(z) }
                }
            }
        }

        Column(Modifier.weight(1f), verticalArrangement = Arrangement.SpaceEvenly) {
            if (mode == Mode.PRO) {
                fun update(n: Manual) { manual = n; engine.setManual(n) }
                Strip {
                    Chip("All auto", manual == Manual()) { update(Manual()) }
                    listOf("AWB" to CameraMetadata.CONTROL_AWB_MODE_AUTO, "Sun" to CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT,
                        "Cloud" to CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT, "Bulb" to CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
                        "Tube" to CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT)
                        .forEach { (n, v) -> Chip(n, manual.wb == v) { update(manual.copy(wb = v)) } }
                }
                Column(Modifier.height(136.dp)) {
                    limits.iso?.let { r -> Dial("ISO ${manual.iso ?: "auto"}", (manual.iso ?: r.first).toFloat(),
                        r.first.toFloat()..r.last.toFloat()) { update(manual.copy(iso = it.toInt())) } }
                    limits.shutter?.let { r ->
                        val lo = kotlin.math.ln(r.first.toFloat()); val hi = kotlin.math.ln(r.last.toFloat())
                        val label = manual.shutterNs?.let { "1/${(1e9 / it).roundToInt().coerceAtLeast(1)} s" } ?: "auto"
                        Dial("S $label", kotlin.math.ln((manual.shutterNs ?: 16_666_666L).toFloat()).coerceIn(lo, hi), lo..hi) {
                            update(manual.copy(shutterNs = kotlin.math.exp(it).toLong())) }
                    }
                    if (limits.minFocus > 0f) Dial("Focus ${if (manual.focus == null) "auto" else "manual"}",
                        manual.focus ?: 0f, 0f..limits.minFocus) { update(manual.copy(focus = it)) }
                    if (limits.ev.first < limits.ev.last) Dial("EV ${manual.ev}", manual.ev.toFloat(),
                        limits.ev.first.toFloat()..limits.ev.last.toFloat()) { update(manual.copy(ev = it.roundToInt())) }
                }
            } else {
                if (mode == Mode.PORTRAIT) Dial("Blur", blur, 0.2f..1f) { blur = it }
                if (mode != Mode.HIRES) {
                    Strip { Processing.Look.entries.forEach { Chip(it.label, look == it) { look = it } } }
                    Strip { Text("AR", color = Color.White); ArFx.entries.forEach { Chip(it.label, ar == it) { ar = it } } }
                } else Text("Full-resolution original. Best in bright light.",
                    Modifier.align(Alignment.CenterHorizontally), Color.Gray, 13.sp)
            }

            Strip { Mode.entries.forEach { Chip(it.label, mode == it) { if (!shooting) mode = it } } }

            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                Chip("Gallery", false) {
                    last?.let {
                        try { context.startActivity(Intent(Intent.ACTION_VIEW, it).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                        catch (e: Exception) { toast("No gallery app found") }
                    } ?: toast("Take a photo first")
                }
                Box(Modifier.size(72.dp).border(4.dp, Color.White, CircleShape).padding(8.dp).clip(CircleShape)
                    .background(if (shooting) Color.Gray else if (mode == Mode.NIGHT) Accent else Color.White)
                    .clickable { shoot() })
                Chip("Flip", front) { if (!shooting) front = !front }
            }
        }
    }
}
