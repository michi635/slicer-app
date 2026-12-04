package com.michi635.slicer.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.michi635.slicer.MainViewModel
import com.michi635.slicer.model.FilamentUse
import com.michi635.slicer.model.Usage
import kotlin.math.roundToInt

/** Short time: "45 s", "12 min", "1 h 05 min". */
fun shortDuration(seconds: Double): String {
    val s = seconds.roundToInt()
    return when {
        s < 60 -> "$s s"
        s < 3600 -> "${(s + 30) / 60} min"
        else -> { val m = (s + 30) / 60; "${m / 60} h %02d min".format(m % 60) }
    }
}

private fun grams(v: Double) = if (v < 10) "%.2f g".format(v).replace('.', ',') else "%.1f g".format(v).replace('.', ',')

/** Time and material per element of the whole print, plus travel, preparation and filament changes. */
@Composable
fun UsageByFeature(u: Usage, totalSeconds: Double) {
    SectionTitle("Aufteilung nach Element")
    Card(Modifier.fillMaxWidth().testTag("usageFeatures")) {
        Column(Modifier.padding(12.dp)) {
            HeaderRow()
            u.features.forEach { f ->
                UsageRow(Color(f.feature.argb), f.label, f.seconds, f.grams, totalSeconds)
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            if (u.travelSeconds > 0.5) UsageRow(Color(0xFF607D8B), "Leerfahrten", u.travelSeconds, null, totalSeconds)
            if (u.changes > 0) {
                UsageRow(Color(0xFFFF8A3D), "Farbwechsel (${u.changes}×)", u.changeSeconds.takeIf { it > 0.5 },
                    u.flushGrams.takeIf { it > 0.005 }, totalSeconds)
            }
            if (u.prepareSeconds > 0.5) UsageRow(Color(0xFF9E9E9E), "Vorbereitung", u.prepareSeconds, null, totalSeconds)
        }
    }
}

/** Per filament: total, and below it the elements printed with it (tap to open or close). */
@Composable
fun UsageByFilament(u: Usage, vm: MainViewModel) {
    SectionTitle("Verbrauch je Filament")
    u.filaments.forEach { f -> FilamentCard(f, vm, startOpen = u.filaments.size <= 2) }
}

@Composable
private fun FilamentCard(f: FilamentUse, vm: MainViewModel, startOpen: Boolean) {
    var open by rememberSaveable(f.slot) { mutableStateOf(startOpen) }
    val slot = vm.slots.getOrNull(f.slot - 1)
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).animateContentSize().testTag("usageFilament:${f.slot}")) {
        Column(Modifier.clickable { open = !open }.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ColorDot(parseColor(slot?.color ?: "#FFFFFF"), size = 22)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Slot ${f.slot} · " + (slot?.let { vm.filamentOf(it)?.label } ?: ""), fontWeight = FontWeight.Medium)
                    Text(
                        "%.2f m · ".format(f.meters).replace('.', ',') + grams(f.grams) + " · " + shortDuration(f.seconds),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (open) "Zuklappen" else "Aufklappen",
                )
            }
            if (open) {
                Spacer(Modifier.height(8.dp))
                HeaderRow()
                f.features.forEach { e -> UsageRow(Color(e.feature.argb), e.label, e.seconds, e.grams, null) }
                if (f.flushGrams > 0.005) UsageRow(Color(0xFFFF8A3D), "Spülen beim Farbwechsel", null, f.flushGrams, null)
            }
        }
    }
}

/** Number and time of filament changes, as in the original slicer. */
@Composable
fun FilamentChanges(u: Usage) {
    if (u.changes <= 0) return
    SectionTitle("Farbwechsel")
    Card(Modifier.fillMaxWidth().testTag("usageChanges")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            InfoLine("Anzahl", "${u.changes}")
            if (u.changeSeconds > 0.5) {
                InfoLine("Zeit für alle Wechsel", shortDuration(u.changeSeconds))
                InfoLine("Zeit je Wechsel", shortDuration(u.changeSeconds / u.changes))
            } else {
                Text(
                    "Das Druckerprofil gibt für den Wechsel selbst keine Zeit an; " +
                        "das Spülen am Reinigungsturm steht oben unter „Reinigungsturm“.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (u.flushGrams > 0.005) InfoLine("Gespültes Filament", grams(u.flushGrams))
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f))
        Text(value, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun HeaderRow() {
    Row(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        Text("Element", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
        Text("Zeit", Modifier.widthIn(min = 72.dp), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End)
        Text("Material", Modifier.widthIn(min = 72.dp), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End)
    }
}

/** One element: colour, name, time and weight; with [totalSeconds] also a bar for its share of the print time. */
@Composable
private fun UsageRow(color: Color, label: String, seconds: Double?, grams: Double?, totalSeconds: Double?) {
    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp).testTag("usage:$label")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(color))
            Spacer(Modifier.width(8.dp))
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(seconds?.let { shortDuration(it) } ?: "–", Modifier.widthIn(min = 72.dp),
                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
            Text(grams?.let { grams(it) } ?: "–", Modifier.widthIn(min = 72.dp),
                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
        }
        if (totalSeconds != null && totalSeconds > 0 && seconds != null) {
            val share = (seconds / totalSeconds).toFloat().coerceIn(0f, 1f)
            Box(
                Modifier.padding(start = 20.dp, top = 2.dp).fillMaxWidth().height(4.dp)
                    .clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Box(Modifier.fillMaxWidth(share).height(4.dp).clip(RoundedCornerShape(2.dp)).background(color))
            }
        }
    }
}
