@file:OptIn(ExperimentalLayoutApi::class)

package com.michi635.slicer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.michi635.slicer.MainViewModel

/** Profi: pause at a height, and settings that apply to one object only. */
@Composable
fun ProPanel(vm: MainViewModel, modifier: Modifier = Modifier) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
        PanelCard("Pause bei Höhe") { PauseSection(vm) }
        PanelCard("Einstellungen pro Objekt") { ObjectSettingsSection(vm) }
    }
}

@Composable
private fun PauseSection(vm: MainViewModel) {
    var adding by remember { mutableStateOf(false) }
    vm.pauses.forEachIndexed { i, z ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.PauseCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Text("vor der Schicht bei ${fmt(z).replace('.', ',')} mm", Modifier.weight(1f))
            IconButton(onClick = { vm.removePause(i) }) { Icon(Icons.Filled.Close, contentDescription = "Pause entfernen") }
        }
    }
    TextButton(onClick = { adding = true }) {
        Icon(Icons.Filled.Add, contentDescription = null)
        Text("Pause hinzufügen")
    }
    Text(
        "Der Drucker hält an dieser Höhe an, z. B. um Magnete, Muttern oder Gewichte einzulegen. " +
            "Weiter geht es am Drucker. Die Höhe der Schicht siehst du in der Schichtvorschau nach dem Slicen.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (adding) {
        HeightDialog("Pause", vm.plateHeight, onDismiss = { adding = false }) { z -> vm.addPause(z); adding = false }
    }
}

/** Asks for a height on the plate in mm. */
@Composable
internal fun HeightDialog(title: String, height: Double, onDismiss: () -> Unit, onConfirm: (Double) -> Unit) {
    var text by remember { mutableStateOf("") }
    val z = text.replace(',', '.').toDoubleOrNull()
    val valid = z != null && z > 0.0 && (height <= 0.0 || z < height)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("Ab Höhe (mm)") },
                singleLine = true,
                isError = text.isNotEmpty() && !valid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                supportingText = {
                    Text(if (height > 0.0) "Höchstes Objekt: ${fmt(height).replace('.', ',')} mm" else "Noch kein Objekt auf der Platte")
                },
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(z!!) }, enabled = valid) { Text("Hinzufügen") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}

@Composable
private fun ObjectSettingsSection(vm: MainViewModel) {
    if (vm.objects.isEmpty()) {
        Text("Noch kein Modell auf der Platte.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    var objectId by rememberSaveable { mutableStateOf(vm.selectedId ?: vm.objects.first().id) }
    val obj = vm.objects.firstOrNull { it.id == objectId } ?: vm.objects.first()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        vm.objects.forEach { o ->
            FilterChip(
                selected = o.id == obj.id,
                onClick = { objectId = o.id },
                label = { Text(o.name + if (o.overrides.isNotEmpty()) " · ${o.overrides.size}" else "") },
            )
        }
    }
    Text(
        "Diese Werte gelten nur für „${obj.name}“. Farbig markierte Werte weichen von den Einstellungen der Platte ab.",
        Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val v = ObjectValues(vm, obj.id)
    FloatRow(vm, "layer_height", "Schichthöhe (mm)", 0.06, 0.32, 0.02, v)
    PercentSlider(vm, "sparse_infill_density", "Fülldichte", v)
    EnumRow(vm, "sparse_infill_pattern", "Füllmuster", v)
    IntRow(vm, "wall_loops", "Wandlinien", 1..10, v)
    IntRow(vm, "top_shell_layers", "Deckschichten", 0..15, v)
    IntRow(vm, "bottom_shell_layers", "Bodenschichten", 0..15, v)
    BoolRow(vm, "enable_support", "Stützen erzeugen", v)
    if (v.value("enable_support") == "1") EnumRow(vm, "support_type", "Art der Stützen", v)
    EnumRow(vm, "brim_type", "Brim", v)
    FuzzySkinRows(vm, v, details = false)
    if (obj.overrides.isNotEmpty()) {
        TextButton(onClick = { vm.resetObjectValues(obj.id) }) { Text("Alle Werte von „${obj.name}“ zurücksetzen") }
    }
    Text(
        "Eine eigene Schichthöhe geht nicht zusammen mit Mehrfarbdruck (Reinigungsturm): dann meldet das Slicen einen Fehler.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
