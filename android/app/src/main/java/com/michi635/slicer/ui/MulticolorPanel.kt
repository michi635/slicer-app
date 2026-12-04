@file:OptIn(ExperimentalLayoutApi::class)

package com.michi635.slicer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoFixOff
import androidx.compose.material.icons.filled.FormatPaint
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.michi635.slicer.MAX_SLOTS
import com.michi635.slicer.MainViewModel
import kotlin.math.roundToInt

private enum class Brush(val label: String) { SURFACE("Fläche"), TRIANGLE("Einzelnes Dreieck"), OBJECT("Ganzes Objekt") }

/**
 * Mehrfarbe: give objects or single surfaces the colour of an ACE slot by tapping the model, and change colour by height.
 */
@Composable
fun MulticolorPanel(vm: MainViewModel, wide: Boolean, modifier: Modifier = Modifier) {
    var objectId by rememberSaveable { mutableStateOf(vm.selectedId ?: vm.objects.firstOrNull()?.id) }
    var slot by rememberSaveable { mutableIntStateOf(2) }
    var brush by rememberSaveable { mutableStateOf(Brush.SURFACE) }
    var angle by rememberSaveable { mutableFloatStateOf(30f) }
    val obj = vm.objects.firstOrNull { it.id == objectId } ?: vm.objects.firstOrNull()
    val slotColors = vm.slots.map { parseColor(it.color) }

    val view: @Composable (Modifier) -> Unit = { m ->
        if (obj == null) {
            Surface(m, shape = RoundedCornerShape(16.dp), tonalElevation = 2.dp) {
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Text("Noch kein Modell auf der Platte.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            PaintView(
                PaintScene(obj.mesh, obj.rotation, obj.scale, slotColors.getOrElse(obj.slot - 1) { Color.White }, obj.paint, slotColors),
                onTap = { t ->
                    val s = slot.coerceIn(0, vm.slots.size)
                    when (brush) {
                        Brush.OBJECT -> if (s > 0) { vm.setObjectSlot(obj.id, s); vm.clearPaint(obj.id) }
                        Brush.TRIANGLE -> vm.paintTriangles(obj.id, intArrayOf(t), s)
                        Brush.SURFACE -> vm.paintTriangles(obj.id, PaintTopology.of(obj.mesh).surface(t, angle), s)
                    }
                },
                modifier = m.clip(RoundedCornerShape(16.dp)),
            )
        }
    }

    val controls: @Composable () -> Unit = {
        PanelCard("Farben (ACE-Slots)") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                vm.slots.forEachIndexed { i, s ->
                    FilterChip(
                        selected = slot == i + 1,
                        onClick = { slot = i + 1 },
                        leadingIcon = { ColorDot(parseColor(s.color), size = 18) },
                        label = { Text("${i + 1} · ${vm.filamentOf(s)?.label ?: ""}".trimEnd(' ', '·')) },
                    )
                }
                FilterChip(
                    selected = slot == 0,
                    onClick = { slot = 0 },
                    leadingIcon = { Icon(Icons.Filled.AutoFixOff, contentDescription = null, Modifier.size(18.dp)) },
                    label = { Text("Radierer") },
                )
            }
            if (vm.slots.size < MAX_SLOTS) {
                TextButton(onClick = { vm.addSlot() }) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Text("Slot hinzufügen")
                }
            }
            Text(
                "Filament und Farbe der Slots stellst du unter Einstellungen → Filamente ein.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        PanelCard("Modell bemalen") {
            if (vm.objects.size > 1) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    vm.objects.forEach { o ->
                        FilterChip(
                            selected = o.id == obj?.id,
                            onClick = { objectId = o.id },
                            leadingIcon = { ColorDot(slotColors.getOrElse(o.slot - 1) { Color.White }, size = 18) },
                            label = { Text(o.name + if (o.painted) " ✎" else "") },
                        )
                    }
                }
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Brush.entries.forEachIndexed { i, b ->
                    SegmentedButton(
                        selected = brush == b,
                        onClick = { brush = b },
                        shape = SegmentedButtonDefaults.itemShape(i, Brush.entries.size),
                    ) { Text(b.label, maxLines = 1) }
                }
            }
            when (brush) {
                Brush.SURFACE -> {
                    Text("Kantenwinkel: ${angle.roundToInt()}°", style = MaterialTheme.typography.bodyMedium)
                    Slider(value = angle, onValueChange = { angle = it }, valueRange = 5f..80f)
                    Text(
                        "Ein Tipp färbt die ganze zusammenhängende Fläche. Wo die Oberfläche stärker knickt als dieser Winkel, " +
                            "hört die Fläche auf: klein für ebene Flächen, groß für Rundungen.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Brush.TRIANGLE -> Text(
                    "Ein Tipp färbt genau ein Dreieck des Modells, für kleine Details.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Brush.OBJECT -> Text(
                    "Ein Tipp gibt dem ganzen Objekt die gewählte Farbe und löscht seine Bemalung.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (obj != null && obj.painted) {
                OutlinedButton(onClick = { vm.clearPaint(obj.id) }, modifier = Modifier.padding(top = 4.dp)) {
                    Icon(Icons.Filled.FormatPaint, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Bemalung von „${obj.name}“ löschen")
                }
            }
        }

        PanelCard("Farbwechsel nach Höhe") {
            ColorChangeSection(vm)
            if (vm.objects.any { it.painted } && vm.colorChanges.isNotEmpty()) {
                Text(
                    "Hinweis: Farbwechsel nach Höhe und bemalte Flächen lassen sich nicht kombinieren. Lösche eins von beiden.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }

    if (wide) {
        Row(modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxHeight().padding(12.dp)) {
                view(Modifier.weight(1f).fillMaxWidth())
                Text(
                    "Tippen färbt · ein Finger dreht · zwei Finger zoomen · Doppeltippen setzt die Ansicht zurück",
                    Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            VerticalDivider()
            Column(Modifier.width(420.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(12.dp)) { controls() }
        }
    } else {
        Column(modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
            view(Modifier.fillMaxWidth().aspectRatio(1f))
            Text(
                "Tippen färbt · ein Finger dreht · zwei Finger zoomen · Doppeltippen setzt zurück",
                Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            controls()
        }
    }
}
