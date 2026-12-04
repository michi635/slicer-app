@file:OptIn(ExperimentalLayoutApi::class)

package com.michi635.slicer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.michi635.slicer.model.Feature
import com.michi635.slicer.model.GcodePreview
import com.michi635.slicer.model.PreviewLayer
import com.michi635.slicer.model.Printer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Layer-by-layer view of the sliced G-code, from above or in 3D (the whole part up to the chosen layer, or only that
 * layer), coloured by feature or by filament.
 */
@Composable
fun LayerPreview(gcode: File, printer: Printer?, slotColors: List<Color>, modifier: Modifier = Modifier) {
    var layers by remember(gcode) { mutableStateOf<List<PreviewLayer>?>(null) }
    var paths by remember(gcode) { mutableStateOf<Toolpaths?>(null) }
    var failed by remember(gcode) { mutableStateOf(false) }
    DisposableEffect(gcode) {
        onDispose {
            // The toolpaths sit in native memory, which is only given back after a garbage collection
            layers = null; paths = null
            System.gc()
        }
    }
    LaunchedEffect(gcode) {
        val read = withContext(Dispatchers.IO) {
            runCatching { GcodePreview.read(gcode).let { it to Toolpaths.of(it) } }.getOrNull()
        }
        if (read == null) failed = true else { layers = read.first; paths = read.second }
    }
    val list = layers
    Column(modifier) {
        if (list == null) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!failed) CircularProgressIndicator(Modifier.width(24.dp))
                Spacer(Modifier.width(12.dp))
                Text(if (failed) "Vorschau nicht verfügbar." else "Vorschau wird geladen …")
            }
            return@Column
        }
        if (list.isEmpty()) {
            Text("Keine Schichten im G-code gefunden.", Modifier.padding(16.dp))
            return@Column
        }
        var index by remember(list) { mutableIntStateOf(list.size - 1) }
        var mode by rememberSaveable { mutableStateOf(ColorMode.FEATURE) }
        var threeD by rememberSaveable { mutableStateOf(true) }
        var onlyLayer by rememberSaveable { mutableStateOf(false) }
        val layer = list[index.coerceIn(0, list.size - 1)]
        val bedColor = MaterialTheme.colorScheme.surfaceVariant
        val outline = MaterialTheme.colorScheme.outline

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 6.dp)) {
            FilterChip(selected = threeD, onClick = { threeD = true }, label = { Text("3D") })
            FilterChip(selected = !threeD, onClick = { threeD = false }, label = { Text("Draufsicht") })
        }
        val toolpaths = paths
        if (threeD && toolpaths != null) {
            Gcode3D(
                ToolpathView(
                    paths = toolpaths,
                    bed = doubleArrayOf(printer?.bedMinX ?: 0.0, printer?.bedMinY ?: 0.0, printer?.bedMaxX ?: 250.0, printer?.bedMaxY ?: 250.0),
                    layer = index.coerceIn(0, list.size - 1),
                    onlyLayer = onlyLayer,
                    mode = mode,
                    toolColors = slotColors,
                ),
                Modifier.fillMaxWidth().aspectRatio(1f),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                FilterChip(selected = !onlyLayer, onClick = { onlyLayer = false }, label = { Text("Ganzes Teil") })
                FilterChip(selected = onlyLayer, onClick = { onlyLayer = true }, label = { Text("Nur aktuelle Schicht") })
            }
            Text(
                "Ein Finger dreht, zwei Finger zoomen, Doppeltippen setzt zurück. Der Regler wählt die Schicht.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else Canvas(Modifier.fillMaxWidth().aspectRatio(1f)) {
            val minX = printer?.bedMinX ?: 0.0; val minY = printer?.bedMinY ?: 0.0
            val maxX = printer?.bedMaxX ?: 250.0; val maxY = printer?.bedMaxY ?: 250.0
            val pad = 8f
            val s = min((size.width - 2 * pad) / (maxX - minX), (size.height - 2 * pad) / (maxY - minY)).toFloat()
            val ox = (size.width - ((maxX - minX) * s).toFloat()) / 2
            val oy = (size.height - ((maxY - minY) * s).toFloat()) / 2
            fun sx(x: Float) = ox + ((x - minX) * s).toFloat()
            fun sy(y: Float) = oy + ((maxY - y) * s).toFloat()
            val bedSize = Size(((maxX - minX) * s).toFloat(), ((maxY - minY) * s).toFloat())
            drawRoundRect(bedColor, Offset(ox, oy), bedSize, CornerRadius(8f, 8f))
            drawRoundRect(outline, Offset(ox, oy), bedSize, CornerRadius(8f, 8f), style = Stroke(2f))

            // The layer below, faint, for orientation
            if (index > 0) {
                val below = list[index - 1]
                val seg = below.segments
                for (i in 0 until below.count) {
                    drawLine(outline.copy(alpha = 0.25f), Offset(sx(seg[4 * i]), sy(seg[4 * i + 1])),
                        Offset(sx(seg[4 * i + 2]), sy(seg[4 * i + 3])), strokeWidth = 1f)
                }
            }
            val width = (0.45f * s).coerceIn(1f, 6f)
            val seg = layer.segments
            val features = Feature.entries
            val speedRange = toolpaths?.speedRange ?: layer.speedRange
            val heightRange = toolpaths?.heightRange ?: floatArrayOf(layer.height, layer.height)
            val layerHeightColor = scaleColor(layer.height, heightRange[0], heightRange[1])
            for (i in 0 until layer.count) {
                val color = when (mode) {
                    ColorMode.FILAMENT -> slotColors.getOrElse(layer.tools[i].toInt()) { Color.Gray }
                    ColorMode.FEATURE -> Color(features[layer.features[i].toInt()].argb)
                    ColorMode.SPEED -> scaleColor(layer.speeds[i], speedRange[0], speedRange[1])
                    ColorMode.HEIGHT -> layerHeightColor
                }
                drawLine(color, Offset(sx(seg[4 * i]), sy(seg[4 * i + 1])), Offset(sx(seg[4 * i + 2]), sy(seg[4 * i + 3])),
                    strokeWidth = width, cap = StrokeCap.Round)
            }
        }
        Text(
            "Schicht ${index + 1} von ${list.size} · Höhe ${mm(layer.z)} mm",
            Modifier.padding(top = 8.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
        val sr = layer.speedRange
        Text(
            "Schichthöhe ${mm(layer.height)} mm · Geschwindigkeit " +
                if (sr[1] <= 0f) "–" else if (sr[1] - sr[0] < 1f) "${sr[1].roundToInt()} mm/s"
                else "${sr[0].roundToInt()}–${sr[1].roundToInt()} mm/s",
            Modifier.testTag("layerInfo"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Slider(
            value = index.toFloat(),
            onValueChange = { index = it.roundToInt().coerceIn(0, list.size - 1) },
            valueRange = 0f..(list.size - 1).coerceAtLeast(1).toFloat(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ColorMode.entries.forEach { m ->
                FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.label) })
            }
        }
        when (mode) {
            ColorMode.SPEED -> {
                val r = toolpaths?.speedRange ?: layer.speedRange
                ScaleLegend("${r[0].roundToInt()} mm/s", "${r[1].roundToInt()} mm/s", "Geschwindigkeit")
            }
            ColorMode.HEIGHT -> {
                val r = toolpaths?.heightRange ?: floatArrayOf(layer.height, layer.height)
                ScaleLegend("${mm(r[0])} mm", "${mm(r[1])} mm", "Schichthöhe")
            }
            else -> {}
        }
        if (mode == ColorMode.FEATURE) {
            val used = layer.features.map { it.toInt() }.toSet()
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 4.dp)) {
                Feature.entries.filter { it.ordinal in used }.forEach { f ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ColorDot(Color(f.argb), size = 12)
                        Spacer(Modifier.width(4.dp))
                        Text(f.label, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

private fun mm(v: Float) = "%.2f".format(v).replace('.', ',')

/** A horizontal colour bar from the lowest to the highest value. */
@Composable
private fun ScaleLegend(low: String, high: String, title: String) {
    Column(Modifier.fillMaxWidth().padding(top = 6.dp).testTag("scaleLegend")) {
        if (low == high) {
            Text("$title: überall $low", style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        Text(title, style = MaterialTheme.typography.labelMedium)
        Canvas(Modifier.fillMaxWidth().height(12.dp).padding(vertical = 2.dp)) {
            drawRoundRect(Brush.horizontalGradient(SCALE_COLORS), cornerRadius = CornerRadius(6f, 6f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(low, style = MaterialTheme.typography.bodySmall)
            Text(high, style = MaterialTheme.typography.bodySmall)
        }
    }
}
