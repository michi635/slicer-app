@file:OptIn(ExperimentalMaterial3Api::class)

package com.michi635.slicer.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.filled.Engineering
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.michi635.slicer.MainViewModel

@Composable
fun SlicerApp(vm: MainViewModel) {
    val result = vm.result
    if (result != null) {
        ResultScreen(vm, result)
    } else {
        PlateScreen(vm)
    }
    BusyDialog(vm)
    MessageDialog(vm)
}

/** The four areas of the app. */
private enum class Area(val label: String, val icon: ImageVector) {
    PLATE("Platte", Icons.Filled.ViewInAr),
    COLORS("Mehrfarbe", Icons.Filled.Palette),
    SETTINGS("Einstellungen", Icons.Filled.Tune),
    PRO("Profi", Icons.Filled.Engineering),
}

/** How many things are set in an area, shown as a small badge on its tab. */
private fun badge(vm: MainViewModel, area: Area): Int = when (area) {
    Area.COLORS -> vm.objects.count { it.painted } + vm.colorChanges.size
    Area.PRO -> vm.pauses.size + vm.objects.count { it.overrides.isNotEmpty() }
    else -> 0
}

@Composable
private fun AreaIcon(vm: MainViewModel, area: Area) {
    val n = badge(vm, area)
    BadgedBox(badge = { if (n > 0) Badge { Text("$n") } }) { Icon(area.icon, contentDescription = null) }
}

@Composable
private fun PlateScreen(vm: MainViewModel) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> vm.addFiles(uris) }
    var area by rememberSaveable { mutableStateOf(Area.PLATE) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 720.dp
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("Slicer", style = MaterialTheme.typography.titleLarge)
                            vm.printer?.let {
                                Text(
                                    it.label + (vm.catalog?.processes?.firstOrNull { p -> p.name == vm.catalog?.process }?.label?.let { q -> " · $q" } ?: ""),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    },
                    actions = {
                        IconButton(onClick = { vm.arrange() }, enabled = vm.objects.isNotEmpty()) {
                            Icon(Icons.Filled.GridView, contentDescription = "Anordnen")
                        }
                        IconButton(onClick = { vm.clearPlate() }, enabled = vm.objects.isNotEmpty()) {
                            Icon(Icons.Filled.DeleteSweep, contentDescription = "Platte leeren")
                        }
                        IconButton(onClick = { picker.launch(arrayOf("*/*")) }) {
                            Icon(Icons.Filled.Add, contentDescription = "Modell hinzufügen")
                        }
                        // Outside the plate the big button would cover controls: slicing sits up here instead
                        if (area != Area.PLATE) {
                            IconButton(onClick = { if (vm.catalog != null) vm.slice() }, enabled = vm.objects.isNotEmpty()) {
                                Icon(Icons.Filled.Layers, contentDescription = "Slicen", tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                )
            },
            bottomBar = {
                if (!wide) {
                    NavigationBar {
                        Area.entries.forEach { a ->
                            NavigationBarItem(
                                selected = area == a,
                                onClick = { area = a },
                                icon = { AreaIcon(vm, a) },
                                label = { Text(a.label, maxLines = 1) },
                            )
                        }
                    }
                }
            },
            floatingActionButton = {
                if (vm.objects.isNotEmpty() && area == Area.PLATE) {
                    ExtendedFloatingActionButton(
                        onClick = { if (vm.catalog != null) vm.slice() },
                        modifier = Modifier.testTag("slice"),
                        icon = { Icon(Icons.Filled.Layers, contentDescription = null) },
                        text = { Text("Slicen") },
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            },
        ) { padding ->
            Row(Modifier.padding(padding).fillMaxSize()) {
                if (wide) {
                    NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                        Spacer(Modifier.padding(top = 8.dp))
                        Area.entries.forEach { a ->
                            NavigationRailItem(
                                selected = area == a,
                                onClick = { area = a },
                                icon = { AreaIcon(vm, a) },
                                label = { Text(a.label) },
                            )
                        }
                    }
                }
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    when (area) {
                        Area.PLATE -> if (wide) {
                            // Tablet: plate on the left, settings on the right, as before
                            Row(Modifier.fillMaxSize()) {
                                PlatePane(vm, Modifier.weight(1f).fillMaxHeight()) { picker.launch(arrayOf("*/*")) }
                                VerticalDivider()
                                SettingsPanel(vm, Modifier.width(400.dp).fillMaxHeight())
                            }
                        } else {
                            PlatePane(vm, Modifier.fillMaxSize()) { picker.launch(arrayOf("*/*")) }
                        }
                        Area.COLORS -> MulticolorPanel(vm, wide, Modifier.fillMaxSize())
                        Area.SETTINGS -> Centered { SettingsPanel(vm, Modifier.fillMaxHeight().widthIn(max = 680.dp)) }
                        Area.PRO -> Centered { ProPanel(vm, Modifier.fillMaxHeight().widthIn(max = 680.dp)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) { content() }
}

@Composable
private fun PlatePane(vm: MainViewModel, modifier: Modifier, onOpen: () -> Unit) {
    Column(modifier.padding(12.dp)) {
        if (vm.objects.isEmpty()) {
            Column(
                Modifier.weight(1f).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                PlateView(vm, Modifier.weight(1f).fillMaxWidth())
                Text("Noch kein Modell auf der Platte.", Modifier.padding(top = 12.dp))
                TextButton(onClick = onOpen) { Text("STL-Datei öffnen") }
            }
        } else {
            var threeD by rememberSaveable { mutableStateOf(false) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                FilterChip(selected = !threeD, onClick = { threeD = false }, label = { Text("Draufsicht") })
                FilterChip(selected = threeD, onClick = { threeD = true }, label = { Text("3D") })
            }
            if (threeD) {
                Plate3D(vm, Modifier.weight(1f).fillMaxWidth())
            } else {
                PlateView(vm, Modifier.weight(1f).fillMaxWidth())
            }
            Text(
                if (threeD) "Tippen wählt ein Objekt, Ziehen am Objekt verschiebt es, Ziehen daneben dreht die Ansicht. " +
                    "Zwei Finger zoomen, Doppeltippen setzt zurück."
                else "Tippen wählt ein Objekt, Ziehen verschiebt es.",
                Modifier.padding(vertical = 6.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ObjectPanel(vm)
            // Room for the "Slicen" button
            Spacer(Modifier.padding(top = 64.dp))
        }
    }
}

@Composable
private fun BusyDialog(vm: MainViewModel) {
    val busy = vm.busy ?: return
    AlertDialog(
        onDismissRequest = {},
        title = { Text(busy.title) },
        text = {
            Column {
                if (busy.percent >= 0) {
                    LinearProgressIndicator(progress = { busy.percent / 100f }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (busy.text.isNotEmpty()) {
                    Spacer(Modifier.padding(4.dp))
                    Text(busy.text, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            if (busy.cancellable) TextButton(onClick = { vm.cancel() }) { Text("Abbrechen") }
        },
    )
}

@Composable
private fun MessageDialog(vm: MainViewModel) {
    val message = vm.message ?: return
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = { vm.message = null },
        title = { Text("Hinweis") },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = { vm.message = null }) { Text("OK") } },
        dismissButton = {
            if (vm.logFile.exists() && vm.logFile.length() > 0) {
                TextButton(onClick = { shareFile(context, vm.logFile, "Protokoll teilen") }) { Text("Protokoll teilen") }
            }
        },
    )
}
