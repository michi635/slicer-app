package com.michi635.slicer.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.michi635.slicer.MainViewModel
import kotlin.math.abs
import kotlin.math.roundToLong

/** First entry of a list value: OrcaSlicer keeps speeds etc. per extruder variant ("200,200" → "200"). */
internal fun firstValue(v: String) = v.substringBefore(',').trim()

/** Writes [value] as often as the profile's list has entries, so a list keeps its length. */
internal fun sameLength(old: String, value: String) =
    if (old.contains(',')) List(old.count { it == ',' } + 1) { value }.joinToString(",") else value

private fun number(x: Double, decimals: Int): String =
    if (decimals == 0) x.roundToLong().toString()
    else String.format(java.util.Locale.US, "%.${decimals}f", x)

/**
 * A number with − / + and its unit; tapping the number lets you type it. Lists, percentages ("12%") and "0" for
 * automatic are handled. Hidden when the profile does not have the setting.
 */
@Composable
internal fun NumberRow(
    vm: MainViewModel,
    key: String,
    label: String,
    min: Double,
    max: Double,
    step: Double,
    unit: String,
    decimals: Int = 0,
    zeroLabel: String? = null,
    v: Values = GlobalValues(vm),
) {
    val raw = v.value(key)
    if (raw.isEmpty()) return
    val text = firstValue(raw)
    val percent = text.endsWith("%")
    val value = text.removeSuffix("%").toDoubleOrNull() ?: return
    // A width in mm that the profile gives in percent of the nozzle (e.g. "100%") steps in percent instead;
    // settings that are percentages anyway (ironing flow) keep their own range
    val widthInPercent = percent && unit != "%"
    val lo = if (widthInPercent) 50.0 else min
    val hi = if (widthInPercent) 200.0 else max
    val st = if (widthInPercent) 5.0 else step
    val dec = if (widthInPercent) 0 else decimals
    val shownUnit = if (widthInPercent) "%" else unit
    fun write(x: Double) {
        val snapped = Math.round(x.coerceIn(lo, hi) / st) * st
        v.set(key, sameLength(raw, number(snapped, dec) + if (percent) "%" else ""))
    }
    var typing by remember { mutableStateOf(false) }
    SettingRow(label, v.overridden(key), { v.reset(key) }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { write(value - st) }, enabled = value > lo + 1e-6) { Text("−") }
            val shown = if (abs(value) < 1e-9 && zeroLabel != null) zeroLabel
            else number(value, dec).replace('.', ',') + " " + shownUnit
            Text(
                shown,
                Modifier.width(88.dp).clickable { typing = true }.testTag("value:$key"),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
            TextButton(onClick = { write(value + st) }, enabled = value < hi - 1e-6) { Text("+") }
        }
    }
    if (typing) {
        var input by remember { mutableStateOf(number(value, dec).replace('.', ',')) }
        val parsed = input.replace(',', '.').trim().toDoubleOrNull()
        val valid = parsed != null && parsed >= lo - 1e-9 && parsed <= hi + 1e-9
        AlertDialog(
            onDismissRequest = { typing = false },
            title = { Text(label) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    singleLine = true,
                    suffix = { Text(shownUnit) },
                    isError = !valid,
                    supportingText = { Text("${number(lo, dec)} bis ${number(hi, dec)} $shownUnit".replace('.', ',')) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.testTag("input:$key"),
                )
            },
            confirmButton = {
                TextButton(enabled = valid, onClick = {
                    val x = parsed ?: return@TextButton
                    v.set(key, sameLength(raw, number(x, dec.coerceAtLeast(if (st < 1) 2 else 0)) + if (percent) "%" else ""))
                    typing = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { typing = false }) { Text("Abbrechen") } },
        )
    }
}

/** A section that opens and closes; shows how many of its settings differ from the profile. */
@Composable
internal fun FoldSection(vm: MainViewModel, title: String, keys: List<String>, content: @Composable () -> Unit) {
    var open by rememberSaveable(title) { mutableStateOf(false) }
    val changed = keys.count { vm.isOverridden(it) }
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        Row(
            Modifier.fillMaxWidth().clickable { open = !open }.testTag("fold:$title"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                SectionTitle(title)
                if (changed > 0) {
                    Text(
                        if (changed == 1) "1 Wert geändert" else "$changed Werte geändert",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Icon(
                if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = if (open) "$title zuklappen" else "$title aufklappen",
                Modifier.padding(top = 16.dp),
            )
        }
        if (open) content()
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        Modifier.padding(vertical = 4.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private val SPEED = listOf(
    "outer_wall_speed", "inner_wall_speed", "sparse_infill_speed", "internal_solid_infill_speed", "top_surface_speed",
    "gap_infill_speed", "bridge_speed", "support_speed", "initial_layer_speed", "initial_layer_infill_speed",
    "travel_speed", "enable_overhang_speed", "slowdown_for_curled_perimeters",
)
private val ACCEL = listOf(
    "default_acceleration", "outer_wall_acceleration", "inner_wall_acceleration", "top_surface_acceleration",
    "initial_layer_acceleration",
)
private val FLOW = listOf(
    "print_flow_ratio", "top_solid_infill_flow_ratio", "bottom_solid_infill_flow_ratio", "bridge_flow",
    "internal_bridge_flow",
)
private val SEAM_WALLS = listOf(
    "seam_position", "seam_slope_type", "staggered_inner_seams", "wall_generator", "wall_sequence",
    "precise_outer_wall", "detect_overhang_wall", "ensure_vertical_shell_thickness", "reduce_crossing_wall",
)
private val SURFACE = listOf(
    "top_surface_pattern", "bottom_surface_pattern", "only_one_wall_top", "ironing_type", "ironing_flow",
    "ironing_spacing", "ironing_speed",
)
private val ACCURACY = listOf("elefant_foot_compensation", "xy_hole_compensation", "xy_contour_compensation")
private val WIDTHS = listOf(
    "line_width", "outer_wall_line_width", "inner_wall_line_width", "top_surface_line_width", "sparse_infill_line_width",
)

/** Speed, flow and the settings with direct influence on print quality, as in Anycubic Slicer Next. */
@Composable
fun QualitySections(vm: MainViewModel) {
    FoldSection(vm, "Geschwindigkeit", SPEED) {
        Hint("In mm/s. Langsamere Außenwand und Deckfläche geben die schönste Oberfläche; Füllung und Innenwand dürfen schneller sein. Tippe auf eine Zahl, um sie einzugeben.")
        NumberRow(vm, "outer_wall_speed", "Außenwand", 10.0, 500.0, 5.0, "mm/s")
        NumberRow(vm, "inner_wall_speed", "Innenwand", 10.0, 600.0, 5.0, "mm/s")
        NumberRow(vm, "sparse_infill_speed", "Füllung", 10.0, 600.0, 5.0, "mm/s")
        NumberRow(vm, "internal_solid_infill_speed", "Massive Füllung", 10.0, 600.0, 5.0, "mm/s")
        NumberRow(vm, "top_surface_speed", "Deckfläche", 10.0, 500.0, 5.0, "mm/s")
        NumberRow(vm, "gap_infill_speed", "Lückenfüllung", 10.0, 500.0, 5.0, "mm/s")
        NumberRow(vm, "bridge_speed", "Brücken", 5.0, 300.0, 5.0, "mm/s")
        NumberRow(vm, "support_speed", "Stützen", 10.0, 500.0, 5.0, "mm/s")
        NumberRow(vm, "initial_layer_speed", "Erste Schicht", 5.0, 200.0, 5.0, "mm/s")
        NumberRow(vm, "initial_layer_infill_speed", "Erste Schicht Füllung", 5.0, 300.0, 5.0, "mm/s")
        NumberRow(vm, "travel_speed", "Leerfahrt", 50.0, 1000.0, 10.0, "mm/s")
        ListBoolRow(vm, "enable_overhang_speed", "Bei Überhängen langsamer")
        ListBoolRow(vm, "slowdown_for_curled_perimeters", "Bei hochgebogenen Kanten langsamer")
    }
    FoldSection(vm, "Beschleunigung", ACCEL) {
        Hint("In mm/s². Weniger Beschleunigung an der Außenwand reduziert Wellen (Ghosting) an Kanten.")
        NumberRow(vm, "default_acceleration", "Standard", 500.0, 20000.0, 500.0, "mm/s²")
        NumberRow(vm, "outer_wall_acceleration", "Außenwand", 500.0, 20000.0, 500.0, "mm/s²")
        NumberRow(vm, "inner_wall_acceleration", "Innenwand", 500.0, 20000.0, 500.0, "mm/s²")
        NumberRow(vm, "top_surface_acceleration", "Deckfläche", 500.0, 20000.0, 500.0, "mm/s²")
        NumberRow(vm, "initial_layer_acceleration", "Erste Schicht", 200.0, 10000.0, 100.0, "mm/s²")
    }
    FoldSection(vm, "Fluss", FLOW) {
        Hint("1,00 = so viel wie berechnet. Kleiner bei Wulsten und zu breiten Linien, größer bei Lücken. Wirkt zusätzlich zum Fluss des Filaments.")
        NumberRow(vm, "print_flow_ratio", "Fluss gesamt", 0.80, 1.20, 0.01, "", decimals = 2)
        NumberRow(vm, "top_solid_infill_flow_ratio", "Fluss Deckfläche", 0.70, 1.20, 0.01, "", decimals = 2)
        NumberRow(vm, "bottom_solid_infill_flow_ratio", "Fluss Bodenfläche", 0.70, 1.20, 0.01, "", decimals = 2)
        NumberRow(vm, "bridge_flow", "Fluss Brücken", 0.50, 1.50, 0.05, "", decimals = 2)
        NumberRow(vm, "internal_bridge_flow", "Fluss Brücken innen", 0.50, 1.50, 0.05, "", decimals = 2)
    }
    FoldSection(vm, "Naht und Wände", SEAM_WALLS) {
        EnumRow(vm, "seam_position", "Naht-Position")
        EnumRow(vm, "seam_slope_type", "Schräge Naht (Scarf)")
        BoolRow(vm, "staggered_inner_seams", "Innere Nähte versetzen")
        EnumRow(vm, "wall_generator", "Wandgenerator")
        EnumRow(vm, "wall_sequence", "Wandreihenfolge")
        BoolRow(vm, "precise_outer_wall", "Präzise Außenwand")
        BoolRow(vm, "detect_overhang_wall", "Überhangwände erkennen")
        EnumRow(vm, "ensure_vertical_shell_thickness", "Wandstärke senkrecht sichern")
        BoolRow(vm, "reduce_crossing_wall", "Wände nicht überfahren")
        Hint("„Außen, dann innen“ gibt genauere Maße, „Innen, dann außen“ meist schönere Überhänge. Arachne passt die Linienbreite an dünne Stellen an.")
    }
    FoldSection(vm, "Oberfläche und Glätten", SURFACE) {
        EnumRow(vm, "top_surface_pattern", "Muster Deckfläche")
        EnumRow(vm, "bottom_surface_pattern", "Muster Bodenfläche")
        BoolRow(vm, "only_one_wall_top", "Nur eine Wand auf Deckflächen")
        EnumRow(vm, "ironing_type", "Glätten (Ironing)")
        if (firstValue(vm.valueOf("ironing_type")).let { it.isNotEmpty() && it != "no ironing" }) {
            NumberRow(vm, "ironing_flow", "Fluss beim Glätten", 1.0, 50.0, 1.0, "%")
            NumberRow(vm, "ironing_spacing", "Linienabstand", 0.05, 1.0, 0.01, "mm", decimals = 2)
            NumberRow(vm, "ironing_speed", "Tempo beim Glätten", 5.0, 200.0, 5.0, "mm/s")
            Hint("Glätten fährt die Deckfläche ein zweites Mal mit wenig Material ab: sehr glatt, dauert aber länger.")
        }
    }
    FoldSection(vm, "Maßhaltigkeit", ACCURACY) {
        NumberRow(vm, "elefant_foot_compensation", "Elefantenfuß-Ausgleich", 0.0, 1.0, 0.05, "mm", decimals = 2)
        NumberRow(vm, "xy_hole_compensation", "Löcher größer/kleiner", -1.0, 1.0, 0.01, "mm", decimals = 2)
        NumberRow(vm, "xy_contour_compensation", "Außenmaß größer/kleiner", -1.0, 1.0, 0.01, "mm", decimals = 2)
        Hint("Positive Werte machen Löcher bzw. Außenmaße größer. Gut für Passungen und Schraubenlöcher.")
    }
    FoldSection(vm, "Linienbreiten", WIDTHS) {
        NumberRow(vm, "line_width", "Standard", 0.2, 1.0, 0.01, "mm", decimals = 2, zeroLabel = "Auto")
        NumberRow(vm, "outer_wall_line_width", "Außenwand", 0.2, 1.0, 0.01, "mm", decimals = 2, zeroLabel = "Auto")
        NumberRow(vm, "inner_wall_line_width", "Innenwand", 0.2, 1.0, 0.01, "mm", decimals = 2, zeroLabel = "Auto")
        NumberRow(vm, "top_surface_line_width", "Deckfläche", 0.2, 1.0, 0.01, "mm", decimals = 2, zeroLabel = "Auto")
        NumberRow(vm, "sparse_infill_line_width", "Füllung", 0.2, 1.0, 0.01, "mm", decimals = 2, zeroLabel = "Auto")
        Hint("Bei 0,4-mm-Düse sind 0,40–0,50 mm üblich. Schmaler = feinere Details, breiter = stabiler und schneller.")
    }
}

/** A switch for a setting OrcaSlicer keeps as a list ("1,1"). */
@Composable
internal fun ListBoolRow(vm: MainViewModel, key: String, label: String, v: Values = GlobalValues(vm)) {
    val raw = v.value(key)
    if (raw.isEmpty()) return
    SettingRow(label, v.overridden(key), { v.reset(key) }) {
        androidx.compose.material3.Switch(
            checked = firstValue(raw) == "1",
            onCheckedChange = { v.set(key, sameLength(raw, if (it) "1" else "0")) },
        )
    }
}
