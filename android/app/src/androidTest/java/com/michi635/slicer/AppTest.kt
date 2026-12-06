package com.michi635.slicer

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.test.espresso.Espresso
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.Intents.intending
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.michi635.slicer.ui.PlateCamera
import androidx.compose.ui.semantics.getOrNull
import java.io.File
import kotlin.math.abs
import kotlin.math.min

/**
 * Drives the whole app like a user, with the 3DBenchy and the Orca calibration cube: every area, button and dialog,
 * three slices (multi-colour painting + pause + per-object settings, colour change by height, Kobra X) and the result
 * screen with share, open and save. Each check goes to uitest/<layout>/report.txt, each step to a screenshot.
 * A failing check does not stop the test: all steps run, and the test fails at the end if any check failed.
 */
@RunWith(AndroidJUnit4::class)
class AppTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val target get() = instrumentation.targetContext
    private val layout = InstrumentationRegistry.getArguments().getString("layout") ?: "phone"
    private lateinit var vm: MainViewModel
    private lateinit var out: File
    private var failures = 0
    /** What the test was doing last, for the report when something goes wrong. */
    private var doing = ""
    private var shots = 0
    private val savedFile by lazy { File(target.cacheDir, "saved.gcode") }

    // ---------------------------------------------------------------------------------------------------------------
    // Reporting

    private fun line(text: String) {
        android.util.Log.i("AppTest", text)
        File(out, "report.txt").appendText(text + "\n")
    }

    private fun check(name: String, ok: Boolean, detail: Any? = null) {
        if (!ok) failures++
        line((if (ok) "ok   " else "FAIL ") + name + (detail?.let { " ($it)" } ?: ""))
    }

    /** Memory of the app process: number of mappings and the largest kinds, resident and virtual size. */
    private fun memory(): String {
        val maps = runCatching { File("/proc/self/maps").readLines() }.getOrDefault(emptyList())
        val kinds = maps.groupingBy { l -> l.split(' ').filter { it.isNotEmpty() }.getOrNull(5)?.substringBefore(" (")?.substringAfterLast('/')?.take(40) ?: "anon" }
            .eachCount().entries.sortedByDescending { it.value }.take(4).joinToString { "${it.key.ifEmpty { "anon" }}=${it.value}" }
        val status = runCatching { File("/proc/self/status").readLines() }.getOrDefault(emptyList())
        fun kb(k: String) = status.firstOrNull { it.startsWith(k) }?.filter { it.isDigit() }?.toLongOrNull()?.div(1024) ?: -1
        val rt = Runtime.getRuntime()
        return "maps ${maps.size} ($kinds) · RSS ${kb("VmRSS")} MB · virt ${kb("VmSize")} MB · Java ${(rt.totalMemory() - rt.freeMemory()) shr 20} MB"
    }

    private fun step(name: String, block: () -> Unit) {
        line("== $name")
        line("     Speicher: ${memory()}")
        try {
            block()
        } catch (t: Throwable) {
            failures++
            line("FAIL $name: ${t::class.simpleName}: ${t.message?.lineSequence()?.firstOrNull()} — bei: $doing")
            shot("fehler_" + name.take(30).replace(Regex("[^A-Za-z0-9]+"), "_"))
            // Close an open dialog, menu or keyboard so the next step starts clean (never "back" on the main screen:
            // that would close the app)
            runCatching { Espresso.closeSoftKeyboard() }
            val open = runCatching { rule.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty() || rule.onAllNodes(isPopup()).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
            if (open) runCatching { Espresso.pressBack() }
            idle(500)
        }
    }

    private fun shot(name: String) {
        idle(900)
        val bmp = instrumentation.uiAutomation.takeScreenshot() ?: return
        File(out, "%02d_%s.png".format(++shots, name)).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun idle(ms: Long = 300) {
        rule.waitForIdle()
        Thread.sleep(ms)
        rule.waitForIdle()
    }

    private fun waitFor(what: String, timeout: Long = 120_000, cond: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (!cond()) {
            if (System.currentTimeMillis() - start > timeout) throw AssertionError("Zeitüberschreitung: $what")
            Thread.sleep(200)
            rule.waitForIdle()
        }
    }

    private fun busyDone(timeout: Long = 300_000) = waitFor("App beschäftigt", timeout) { vm.busy == null }

    // ---------------------------------------------------------------------------------------------------------------
    // Finding and pressing things

    private fun SemanticsNodeInteraction.go(): SemanticsNodeInteraction {
        runCatching { doing = fetchSemanticsNode().config.toString().take(160) }
        runCatching { performScrollTo() }
        try {
            performClick()
        } catch (e: AssertionError) {
            // The emulator sometimes refuses injected touches for a moment (window focus); then press the button
            // the way accessibility services do: it still runs that very button's action
            if (e.message?.contains("inject") != true) throw e
            idle(500)
            // Gone from the screen: the tap did land and the app moved on (e.g. a new area was built)
            if (runCatching { fetchSemanticsNode() }.isFailure) return this
            line("     (Tipp abgewiesen, Knopf über die Bedienungshilfe ausgelöst)")
            performSemanticsAction(SemanticsActions.OnClick)
        }
        idle()
        return this
    }

    private fun button(text: String, substring: Boolean = false) =
        rule.onAllNodes(hasText(text, substring = substring) and hasClickAction()).onFirst()

    private fun described(text: String) = rule.onAllNodes(hasContentDescription(text) and hasClickAction()).onFirst()

    private fun inRow(label: String) = hasAnyAncestor(hasTestTag("row:$label"))

    private fun area(name: String) {
        button(name).go()
        idle(600)
        val selected = rule.onAllNodes(hasText(name) and SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Selected, true))
            .fetchSemanticsNodes().isNotEmpty()
        if (!selected) throw AssertionError("Bereich $name nicht geöffnet")
    }

    private fun plus(label: String) = rule.onAllNodes(hasText("+") and inRow(label)).onFirst().go()
    private fun minus(label: String) = rule.onAllNodes(hasText("−") and inRow(label)).onFirst().go()
    private fun resetRow(label: String) = rule.onAllNodes(hasContentDescription("Auf Profilwert zurücksetzen") and inRow(label)).onFirst().go()
    private fun toggle(label: String) = rule.onAllNodes(isToggleable() and inRow(label)).onFirst().go()

    /** Opens the drop-down of a setting row and picks an entry. */
    private fun choose(label: String, entry: String, substring: Boolean = false) {
        rule.onAllNodes(hasClickAction() and inRow(label) and !hasContentDescription("Auf Profilwert zurücksetzen")).onFirst().go()
        menuItem(entry, substring)
    }

    private fun menuItem(entry: String, substring: Boolean = false) {
        // Long menus scroll: bring the entry into view first
        rule.onAllNodes(hasText(entry, substring = substring) and hasClickAction() and hasAnyAncestor(isPopup())).onFirst().go()
    }

    /** Text into the dialog's field, then the keyboard away (it would cover what the next tap aims at). */
    private fun type(text: String) {
        doing = "Eingabe $text"
        rule.onNode(hasSetTextAction()).performTextInput(text)
        idle()
        runCatching { Espresso.closeSoftKeyboard() }
        idle(400)
    }

    /** Picks an entry from the filament list in the dialog (a lazy list: scroll to it first). */
    private fun pickInList(text: String) {
        doing = "Liste $text"
        rule.onNode(hasScrollToNodeAction() and hasAnyAncestor(isDialog())).performScrollToNode(hasText(text, substring = true))
        idle()
        rule.onAllNodes(hasText(text, substring = true) and hasClickAction() and hasAnyAncestor(isDialog())).onFirst().go()
    }

    private fun slider(value: Float, index: Int = 0) {
        val sliders = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        sliders[index].also { runCatching { it.performScrollTo() } }.performSemanticsAction(SemanticsActions.SetProgress) { it(value) }
        idle()
    }

    private fun tapPaint(dx: Float = 0f, dy: Float = 0f) {
        doing = "Tippen ins 3D-Modell"
        runCatching { rule.onNode(hasTestTag("paint3d")).performScrollTo() }
        idle(300)
        rule.onNode(hasTestTag("paint3d")).performTouchInput { click(center + Offset(dx, dy)) }
        Thread.sleep(700) // single tap is confirmed after the double-tap timeout
        idle()
    }

    private fun obj(name: String) = vm.objects.first { it.name == name }

    /** The big "Slicen" button on the plate; reports whether a tap on it started slicing. */
    private fun sliceFromPlate() {
        area("Platte")
        idle(800)
        val fab = rule.onAllNodes(hasTestTag("slice"))
        check("Slicen-Knopf auf der Platte vorhanden", fab.fetchSemanticsNodes().size == 1, fab.fetchSemanticsNodes().size)
        doing = "Slicen-Knopf"
        line("     Slicen-Knopf: ${fab.onFirst().fetchSemanticsNode().config.toString().take(200)}")
        fab.onFirst().performTouchInput { click(center) }
        Thread.sleep(400)
        rule.waitForIdle()
        val started = vm.busy != null || vm.result != null
        check("Tipp auf Slicen startet das Slicen", started, "busy=${vm.busy?.title}, result=${vm.result != null}")
        if (!started) {
            shot("slicen_knopf_ohne_wirkung")
            fab.onFirst().performSemanticsAction(SemanticsActions.OnClick)
            idle()
            line("     Slicen über die Bedienungshilfe: busy=${vm.busy?.title}")
        }
    }

    // ---------------------------------------------------------------------------------------------------------------

    @Before
    fun setUp() {
        out = File(target.getExternalFilesDir(null), "uitest/$layout").apply { deleteRecursively(); mkdirs() }
        vm = ViewModelProvider(rule.activity)[MainViewModel::class.java]
        Intents.init()
    }

    @After
    fun tearDown() {
        Intents.release()
    }

    /** Copies a test model from the test APK into a file the stubbed file picker can hand to the app. */
    private fun model(name: String): Uri {
        val f = File(target.cacheDir, name)
        instrumentation.context.assets.open("models/$name").use { input -> f.outputStream().use { input.copyTo(it) } }
        return Uri.fromFile(f)
    }

    /** Lets the next "open file" return these files, as the system file picker would. */
    private fun pickerReturns(vararg uris: Uri) {
        val data = Intent()
        val clip = ClipData.newRawUri(null, uris.first())
        uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
        data.clipData = clip
        intending(hasAction(Intent.ACTION_OPEN_DOCUMENT)).respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK, data))
    }

    private fun gcode(): String = vm.result?.gcode?.readText() ?: ""
    /** "T1" or "T1 ; comment" (no regex per line: Android's regex lives in native memory until GC). */
    private fun isTool(line: String): Boolean {
        val t = line.substringBefore(';').trim()
        return t.length >= 2 && t[0] == 'T' && t.substring(1).all { it.isDigit() }
    }
    private fun toolChanges(g: String) = g.lineSequence().count { isTool(it) }
    private fun paintInfo(g: String) = g.lineSequence().firstOrNull { it.startsWith("; paint_info = [") }
    private fun lineCount(g: String, line: String) = g.lineSequence().count { it.substringBefore(';').trim() == line }

    @Test
    fun everyFunction() {
        line("Layout: $layout, Bildschirm ${target.resources.displayMetrics.widthPixels}x${target.resources.displayMetrics.heightPixels}, " +
            "${target.resources.configuration.screenWidthDp} dp breit")

        step("Start: Profile laden") {
            waitFor("Profile", 180_000) { vm.catalog != null && vm.busy == null }
            // A clean start, also for the second run (tablet) after the first (phone)
            vm.resetAll()
            while (vm.slots.size > 1) vm.removeSlot(vm.slots.size - 1)
            idle()
            check("Profile geladen", vm.catalog != null, vm.catalog?.printer)
            check("Drei Drucker", vm.printers.map { it.model }.containsAll(listOf("Anycubic Kobra S1", "Anycubic Kobra 3 Max", "Anycubic Kobra X")), vm.printers.map { it.label })
            shot("start")
        }

        // --- Settings: printers ---------------------------------------------------------------------------------------
        step("Einstellungen: Drucker wechseln") {
            area("Einstellungen")
            choose("Drucker", "Kobra X", substring = true)
            busyDone()
            check("Kobra X gewählt", vm.printer?.model == "Anycubic Kobra X", vm.printer?.name)
            check("Kobra X Platte 260 mm", vm.printer?.bedMaxX == 260.0, vm.printer?.bedMaxX)
            check("Kobra X Qualität 0,20 Standard", vm.catalog?.process == "0.20mm Standard @Anycubic Kobra X", vm.catalog?.process)
            check("Kobra X hat 16 Qualitäten", (vm.catalog?.processes?.size ?: 0) >= 16, vm.catalog?.processes?.size)
            shot("einstellungen_kobra_x")
            choose("Drucker", "Kobra 3 Max", substring = true)
            busyDone()
            check("Kobra 3 Max gewählt", vm.printer?.model == "Anycubic Kobra 3 Max", vm.printer?.name)
            choose("Drucker", "Kobra S1", substring = true)
            busyDone()
            check("Kobra S1 gewählt", vm.printer?.model == "Anycubic Kobra S1", vm.printer?.name)
            check("S1 hat 15 Qualitäten", (vm.catalog?.processes?.size ?: 0) >= 15, vm.catalog?.processes?.size)
        }

        // --- Plate: load the two models through the "+" button ---------------------------------------------------------
        step("Platte: Benchy und Orca-Würfel laden") {
            area("Platte")
            pickerReturns(model("3DBenchy.stl"), model("OrcaCube_v2.stl"))
            described("Modell hinzufügen").go()
            busyDone()
            waitFor("zwei Objekte") { vm.objects.size == 2 && vm.busy == null }
            val names = vm.objects.map { it.name }
            check("Zwei Objekte geladen", names == listOf("3DBenchy", "OrcaCube_v2"), names)
            val b = obj("3DBenchy").mesh
            check("Benchy-Maße 60 × 31 × 48 mm", abs(b.sizeX - 60f) < 0.5f && abs(b.sizeY - 31f) < 0.5f && abs(b.sizeZ - 48f) < 0.5f, "${b.sizeX} × ${b.sizeY} × ${b.sizeZ}")
            check("Benchy 225154 Dreiecke", b.triangles == 225154, b.triangles)
            shot("platte_zwei_modelle")
        }

        step("Platte: 3D-Ansicht und Draufsicht") {
            PlateCamera.viewProjection = null
            button("3D").go()
            check("3D-Ansicht da", rule.onAllNodes(hasTestTag("plate3d")).fetchSemanticsNodes().isNotEmpty())
            idle(800)
            shot("platte_3d")

            // Same functions as in the top view: tap selects, dragging an object moves it
            vm.selectedId = null; idle()
            val cube = obj("OrcaCube_v2")
            val zMid = (cube.height / 2).toFloat()
            val at = PlateCamera.project(cube.x.toFloat(), cube.y.toFloat(), zMid)
            check("3D-Kamera bereit", at != null)
            if (at != null) {
                rule.onNode(hasTestTag("plate3d")).performTouchInput { click(Offset(at[0], at[1])) }
                idle()
                check("3D: Würfel per Antippen ausgewählt", vm.selectedId == cube.id, vm.selected?.name)
                val x0 = obj("OrcaCube_v2").x
                // Selecting shows the object panel, so the 3D view gets smaller: find the cube again
                idle(800)
                val from = PlateCamera.project(cube.x.toFloat(), cube.y.toFloat(), zMid)!!
                val to = PlateCamera.project(cube.x.toFloat() + 40f, cube.y.toFloat(), zMid)!!
                rule.onNode(hasTestTag("plate3d")).performTouchInput { swipe(Offset(from[0], from[1]), Offset(to[0], to[1]), 800) }
                idle()
                val moved = obj("OrcaCube_v2").x - x0
                check("3D: Würfel nach rechts gezogen", moved > 20.0, "%.1f mm".format(moved))
                check("3D: Ziehen am Objekt dreht die Ansicht nicht", vm.selectedId == cube.id)
                shot("platte_3d_verschoben")
                // Tap on the empty plate corner: deselect, as in the top view
                val p = vm.printer!!
                PlateCamera.project((p.bedMinX + 5).toFloat(), (p.bedMinY + 5).toFloat(), 0f)?.let { corner ->
                    rule.onNode(hasTestTag("plate3d")).performTouchInput { click(Offset(corner[0], corner[1])) }
                    idle()
                    check("3D: Tippen daneben hebt Auswahl auf", vm.selectedId == null, vm.selected?.name)
                }
                // Dragging next to the objects orbits the view (the objects stay)
                val before = vm.objects.map { it.x to it.y }
                rule.onNode(hasTestTag("plate3d")).performTouchInput {
                    swipe(Offset(width * 0.1f, height * 0.9f), Offset(width * 0.4f, height * 0.9f), 500)
                }
                idle()
                check("3D: Drehen verschiebt nichts", vm.objects.map { it.x to it.y } == before)
                vm.setPosition(cube.id, x0, cube.y); idle()
            }
            button("Draufsicht").go()
            check("Draufsicht da", rule.onAllNodes(hasTestTag("plate")).fetchSemanticsNodes().isNotEmpty())
        }

        step("Platte: Objekt antippen und verschieben") {
            vm.selectedId = null
            idle()
            val node = rule.onNode(hasTestTag("plate")).fetchSemanticsNode()
            val p = vm.printer!!
            val pad = 12f * target.resources.displayMetrics.density
            val w = node.size.width.toFloat(); val h = node.size.height.toFloat()
            val scale = min((w - 2 * pad) / p.bedWidth.toFloat(), (h - 2 * pad) / p.bedDepth.toFloat())
            val ox = (w - p.bedWidth.toFloat() * scale) / 2; val oy = (h - p.bedDepth.toFloat() * scale) / 2
            fun screen(x: Double, y: Double) = Offset(ox + ((x - p.bedMinX) * scale).toFloat(), oy + ((p.bedMaxY - y) * scale).toFloat())
            val cube = obj("OrcaCube_v2")
            rule.onNode(hasTestTag("plate")).performTouchInput { click(screen(cube.x, cube.y)) }
            idle()
            check("Würfel ausgewählt", vm.selectedId == cube.id, vm.selected?.name)
            val x0 = cube.x
            rule.onNode(hasTestTag("plate")).performTouchInput {
                val s = screen(cube.x, cube.y)
                swipe(s, s + Offset(30 * scale, 0f), 800)
            }
            idle()
            // The first few pixels of a drag are the touch slop
            val moved = obj("OrcaCube_v2").x - x0
            check("Würfel nach rechts gezogen", moved > 15.0, "%.1f mm".format(moved))
            shot("platte_auswahl")
        }

        step("Objekt-Werkzeuge: drehen, kippen, skalieren, Mitte, kopieren, löschen") {
            val id = obj("OrcaCube_v2").id
            vm.selectedId = id; idle()
            button("↺ 90°").go(); check("↺ 90°", obj("OrcaCube_v2").rotation.z == 90.0, obj("OrcaCube_v2").rotation)
            button("↻ 90°").go(); check("↻ 90°", obj("OrcaCube_v2").rotation.z == 0.0, obj("OrcaCube_v2").rotation)
            button("↺ 15°").go(); check("↺ 15°", obj("OrcaCube_v2").rotation.z == 15.0, obj("OrcaCube_v2").rotation)
            button("Kippen X").go(); check("Kippen X", obj("OrcaCube_v2").rotation.x == 90.0, obj("OrcaCube_v2").rotation)
            button("Kippen Y").go(); check("Kippen Y", obj("OrcaCube_v2").rotation.y == 90.0, obj("OrcaCube_v2").rotation)
            shot("objekt_gedreht")
            button("Drehung zurück").go(); val r = obj("OrcaCube_v2").rotation
            check("Drehung zurück", r.x == 0.0 && r.y == 0.0 && r.z == 0.0, r)
            button("+ 10 %").go(); check("+ 10 %", abs(obj("OrcaCube_v2").scale - 1.1) < 1e-6, obj("OrcaCube_v2").scale)
            button("− 10 %").go(); check("− 10 %", abs(obj("OrcaCube_v2").scale - 1.0) < 1e-6, obj("OrcaCube_v2").scale)
            button("+ 10 %").go(); button("100 %").go(); check("100 %", obj("OrcaCube_v2").scale == 1.0, obj("OrcaCube_v2").scale)
            button("Mitte").go(); check("Mitte", obj("OrcaCube_v2").x == vm.printer!!.centerX && obj("OrcaCube_v2").y == vm.printer!!.centerY)
            described("Kopieren").go(); busyDone()
            check("Kopieren: drei Objekte", vm.objects.size == 3, vm.objects.size)
            val copy = vm.selected
            check("Kopie ausgewählt", copy != null && copy.id != id)
            described("Entfernen").go()
            check("Entfernen: zwei Objekte", vm.objects.size == 2 && vm.objects.none { it.id == copy?.id }, vm.objects.map { it.name })
            vm.selectedId = id; idle()
            described("Schließen").go()
            check("Schließen hebt Auswahl auf", vm.selectedId == null)
        }

        step("Anordnen") {
            described("Anordnen").go(); busyDone()
            val a = vm.objects[0].bounds(); val b = vm.objects[1].bounds()
            val gap = maxOf(b[0] - a[2], a[0] - b[2], b[1] - a[3], a[1] - b[3])
            check("Abstand ≥ 12 mm", gap >= 11.5, "%.1f mm".format(gap))
            val p = vm.printer!!
            val inside = vm.objects.all { o -> o.bounds().let { it[0] >= p.bedMinX && it[1] >= p.bedMinY && it[2] <= p.bedMaxX && it[3] <= p.bedMaxY } }
            check("Beide auf der Platte", inside)
            val cx = (minOf(a[0], b[0]) + maxOf(a[2], b[2])) / 2; val cy = (minOf(a[1], b[1]) + maxOf(a[3], b[3])) / 2
            check("Gruppe mittig", abs(cx - p.centerX) < 2 && abs(cy - p.centerY) < 2, "%.1f / %.1f".format(cx, cy))
            shot("angeordnet")
        }

        // --- Settings: every control ----------------------------------------------------------------------------------
        step("Einstellungen: Qualität") {
            area("Einstellungen")
            choose("Qualität", "Schöne Oberfläche", substring = true); busyDone()
            check("Qualität Schöne Oberfläche", vm.catalog?.process?.startsWith("0.16mm Schöne Oberfläche") == true, vm.catalog?.process)
            check("Schichthöhe folgt Profil (0,16)", vm.valueOf("layer_height") == "0.16", vm.valueOf("layer_height"))
            choose("Qualität", "0,20 mm Standard"); busyDone()
            check("Qualität 0,20 Standard", vm.catalog?.process?.startsWith("0.20mm Standard") == true, vm.catalog?.process)
        }

        step("Einstellungen: Schichthöhe und erste Schicht") {
            plus("Schichthöhe (mm)"); check("Schichthöhe +", vm.valueOf("layer_height") == "0.22", vm.valueOf("layer_height"))
            minus("Schichthöhe (mm)"); minus("Schichthöhe (mm)"); check("Schichthöhe −", vm.valueOf("layer_height") == "0.18", vm.valueOf("layer_height"))
            resetRow("Schichthöhe (mm)"); check("Schichthöhe zurück", !vm.isOverridden("layer_height"))
            plus("Erste Schicht (mm)"); check("Erste Schicht +", vm.valueOf("initial_layer_print_height") == "0.22", vm.valueOf("initial_layer_print_height"))
            resetRow("Erste Schicht (mm)"); check("Erste Schicht zurück", !vm.isOverridden("initial_layer_print_height"))
            shot("einstellungen_qualitaet")
        }

        step("Einstellungen: Filamente und ACE-Slots") {
            button("Slot hinzufügen (Mehrfarbe mit ACE)").go()
            button("Slot hinzufügen (Mehrfarbe mit ACE)").go()
            check("Drei Slots", vm.slots.size == 3, vm.slots.size)
            described("Farbe Slot 2").go(); described("Farbe #D32F2F").go()
            check("Slot 2 rot", vm.slots[1].color.equals("#D32F2F", true), vm.slots[1].color)
            described("Farbe Slot 3").go(); described("Farbe #1976D2").go()
            check("Slot 3 blau", vm.slots[2].color.equals("#1976D2", true), vm.slots[2].color)
            rule.onNode(hasTestTag("filament:3")).go()
            button("Bambu Lab").go()
            shot("filament_auswahl_bambu")
            pickInList("PLA Basic")
            check("Slot 3 Bambu PLA Basic", vm.slots[2].preset.contains("Bambu PLA Basic"), vm.slots[2].preset)
            rule.onNode(hasTestTag("filament:2")).go()
            button("Extrudr").go()
            pickInList("PLA NX2")
            check("Slot 2 Extrudr PLA NX2", vm.slots[1].preset.contains("Extrudr PLA NX2"), vm.slots[1].preset)
            rule.onNode(hasTestTag("filament:2")).go()
            button("Anycubic").go()
            rule.onNode(hasScrollToNodeAction() and hasAnyAncestor(isDialog())).performScrollToNode(hasText("PLA"))
            rule.onAllNodes(hasText("PLA") and hasClickAction() and hasAnyAncestor(isDialog())).onFirst().go()
            check("Slot 2 Anycubic PLA", vm.slots[1].preset.startsWith("Anycubic PLA @"), vm.slots[1].preset)
            shot("einstellungen_slots")
        }

        step("Einstellungen: Füllung, Wände, Stützen, Haftung, Spezial") {
            slider(40f); check("Fülldichte 40 %", vm.valueOf("sparse_infill_density") == "40%", vm.valueOf("sparse_infill_density"))
            choose("Füllmuster", "Gyroid"); check("Füllmuster Gyroid", vm.valueOf("sparse_infill_pattern") == "gyroid", vm.valueOf("sparse_infill_pattern"))
            val combine = vm.valueOf("infill_combination")
            toggle("Füllung kombinieren"); check("Füllung kombinieren umgeschaltet", vm.valueOf("infill_combination") != combine, vm.valueOf("infill_combination"))
            val walls = vm.valueOf("wall_loops").toInt()
            plus("Wandlinien"); check("Wandlinien +1", vm.valueOf("wall_loops") == "${walls + 1}", vm.valueOf("wall_loops"))
            plus("Deckschichten"); check("Deckschichten +1", vm.isOverridden("top_shell_layers"), vm.valueOf("top_shell_layers"))
            plus("Bodenschichten"); check("Bodenschichten +1", vm.isOverridden("bottom_shell_layers"), vm.valueOf("bottom_shell_layers"))
            toggle("Stützen erzeugen"); check("Stützen an", vm.valueOf("enable_support") == "1")
            choose("Art", "Normal (automatisch)"); check("Stützart normal", vm.valueOf("support_type") == "normal(auto)", vm.valueOf("support_type"))
            choose("Stützmaterial", "Slot 2", substring = true); check("Stützmaterial Slot 2", vm.valueOf("support_filament") == "2", vm.valueOf("support_filament"))
            shot("einstellungen_stuetzen")
            toggle("Stützen erzeugen"); check("Stützen aus", vm.valueOf("enable_support") == "0")
            choose("Brim", "Kein Brim"); check("Brim aus", vm.valueOf("brim_type") == "no_brim", vm.valueOf("brim_type"))
            plus("Skirt-Linien"); check("Skirt +1", vm.isOverridden("skirt_loops"), vm.valueOf("skirt_loops"))
            toggle("Vasenmodus"); check("Vasenmodus an", vm.valueOf("spiral_mode") == "1")
            check("Vasenmodus-Hinweis", rule.onAllNodes(hasText("Lampenschirme", substring = true)).fetchSemanticsNodes().isNotEmpty())
            toggle("Vasenmodus"); check("Vasenmodus aus", vm.valueOf("spiral_mode") == "0")
            toggle("Dicke Brücken"); check("Dicke Brücken umgeschaltet", vm.isOverridden("thick_bridges"))
            choose("Zusätzliche Brückenschicht", "Alle Brücken"); check("Brückenschicht alle", vm.valueOf("enable_extra_bridge_layer") == "apply_to_all", vm.valueOf("enable_extra_bridge_layer"))
            choose("Fuzzy Skin", "Nur außen", substring = true); check("Fuzzy Skin außen", vm.valueOf("fuzzy_skin") == "external", vm.valueOf("fuzzy_skin"))
            plus("Stärke (mm)"); check("Fuzzy-Stärke +", vm.isOverridden("fuzzy_skin_thickness"), vm.valueOf("fuzzy_skin_thickness"))
            plus("Punktabstand (mm)"); check("Fuzzy-Punktabstand +", vm.isOverridden("fuzzy_skin_point_distance"), vm.valueOf("fuzzy_skin_point_distance"))
            shot("einstellungen_fuzzy")
            button("Alle Einstellungen zurücksetzen").go()
            check("Alle Einstellungen zurückgesetzt", vm.overrides.isEmpty(), vm.overrides.keys)
        }

        step("Einstellungen: Geschwindigkeit, Beschleunigung, Fluss, Qualität") {
            fun fold(title: String) = rule.onNode(hasTestTag("fold:$title")).go()
            fun first(key: String) = vm.valueOf(key).substringBefore(',')
            // Speed: + steps 5 mm/s, typing sets an exact value
            fold("Geschwindigkeit")
            val outer = first("outer_wall_speed").toDouble()
            plus("Außenwand"); check("Außenwand +5 mm/s", first("outer_wall_speed").toDouble() == outer + 5, vm.valueOf("outer_wall_speed"))
            rule.onNode(hasTestTag("value:outer_wall_speed"), useUnmergedTree = true).go()
            rule.onNode(hasTestTag("input:outer_wall_speed")).performTextClearance()
            type("45")
            button("OK").go()
            check("Außenwand eingetippt: 45 mm/s", first("outer_wall_speed") == "45", vm.valueOf("outer_wall_speed"))
            check("Liste behält ihre Länge", vm.valueOf("outer_wall_speed").count { it == ',' } == vm.catalog!!.values["outer_wall_speed"]!!.count { it == ',' })
            minus("Leerfahrt"); check("Leerfahrt −10", vm.isOverridden("travel_speed"), vm.valueOf("travel_speed"))
            val overhang = first("enable_overhang_speed")
            toggle("Bei Überhängen langsamer"); check("Überhang-Verlangsamung umgeschaltet", first("enable_overhang_speed") != overhang, vm.valueOf("enable_overhang_speed"))
            check("Hinweis „1 Wert“ oder mehr geändert", rule.onAllNodes(hasText("Werte geändert", substring = true)).fetchSemanticsNodes().isNotEmpty())
            shot("einstellungen_geschwindigkeit")
            resetRow("Leerfahrt"); resetRow("Bei Überhängen langsamer")
            fold("Geschwindigkeit")
            // Acceleration
            fold("Beschleunigung")
            minus("Außenwand"); check("Beschleunigung Außenwand −500", vm.isOverridden("outer_wall_acceleration"), vm.valueOf("outer_wall_acceleration"))
            resetRow("Außenwand")
            fold("Beschleunigung")
            // Flow
            fold("Fluss")
            val flow = first("print_flow_ratio").toDouble()
            minus("Fluss gesamt"); minus("Fluss gesamt")
            check("Fluss gesamt −0,02", kotlin.math.abs(first("print_flow_ratio").toDouble() - (flow - 0.02)) < 1e-6, vm.valueOf("print_flow_ratio"))
            plus("Fluss Deckfläche"); check("Fluss Deckfläche +0,01", vm.isOverridden("top_solid_infill_flow_ratio"), vm.valueOf("top_solid_infill_flow_ratio"))
            shot("einstellungen_fluss")
            resetRow("Fluss Deckfläche")
            fold("Fluss")
            // Seam and walls
            fold("Naht und Wände")
            choose("Naht-Position", "Hinten"); check("Naht hinten", vm.valueOf("seam_position") == "back", vm.valueOf("seam_position"))
            choose("Wandreihenfolge", "Außen, dann innen"); check("Wandreihenfolge außen zuerst", vm.valueOf("wall_sequence") == "outer wall/inner wall", vm.valueOf("wall_sequence"))
            choose("Wandgenerator", "Klassisch"); check("Wandgenerator klassisch", vm.valueOf("wall_generator") == "classic", vm.valueOf("wall_generator"))
            shot("einstellungen_naht")
            resetRow("Wandreihenfolge"); resetRow("Wandgenerator")
            fold("Naht und Wände")
            // Surface and ironing
            fold("Oberfläche und Glätten")
            choose("Glätten (Ironing)", "Nur oberste Fläche"); check("Glätten oberste Fläche", vm.valueOf("ironing_type") == "topmost", vm.valueOf("ironing_type"))
            check("Glätten-Einstellungen erscheinen", rule.onAllNodes(hasTestTag("row:Fluss beim Glätten")).fetchSemanticsNodes().isNotEmpty())
            val ironFlow = vm.catalog!!.values["ironing_flow"]!!.removeSuffix("%").toDouble()
            plus("Fluss beim Glätten")
            check("Fluss beim Glätten +1 %", vm.valueOf("ironing_flow").removeSuffix("%").toDouble() == ironFlow + 1, "${vm.catalog!!.values["ironing_flow"]} → ${vm.valueOf("ironing_flow")}")
            choose("Muster Deckfläche", "Konzentrisch"); check("Deckfläche konzentrisch", vm.valueOf("top_surface_pattern") == "concentric", vm.valueOf("top_surface_pattern"))
            shot("einstellungen_oberflaeche")
            resetRow("Fluss beim Glätten"); resetRow("Glätten (Ironing)"); resetRow("Muster Deckfläche")
            fold("Oberfläche und Glätten")
            // Accuracy and line widths
            fold("Maßhaltigkeit")
            plus("Löcher größer/kleiner"); check("Loch-Ausgleich +0,01", vm.isOverridden("xy_hole_compensation"), vm.valueOf("xy_hole_compensation"))
            resetRow("Löcher größer/kleiner")
            fold("Maßhaltigkeit")
            fold("Linienbreiten")
            plus("Außenwand"); check("Linienbreite Außenwand +", vm.isOverridden("outer_wall_line_width"), vm.valueOf("outer_wall_line_width"))
            shot("einstellungen_linienbreiten")
            resetRow("Außenwand")
            fold("Linienbreiten")
            // Kept for slice 1: outer wall 45 mm/s, flow −0.02, seam at the back
            line("     bleibt für Slicen 1: outer_wall_speed=${vm.valueOf("outer_wall_speed")}, print_flow_ratio=${vm.valueOf("print_flow_ratio")}, seam_position=${vm.valueOf("seam_position")}")
            check("Nur die drei Werte bleiben geändert", vm.overrides.keys == setOf("outer_wall_speed", "print_flow_ratio", "seam_position"), vm.overrides.keys)
        }

        // --- Multicolour ----------------------------------------------------------------------------------------------
        step("Mehrfarbe: Orca-Würfel bemalen") {
            area("Mehrfarbe")
            button("OrcaCube_v2", substring = true).go()
            button("Fläche").go()
            button("2 ·", substring = true).go()
            Thread.sleep(1500) // the 3D view draws its first frame
            shot("mehrfarbe_start")
            tapPaint()
            val painted1 = obj("OrcaCube_v2").paint?.count { it.toInt() == 2 } ?: 0
            check("Antippen färbt eine Fläche (Slot 2)", painted1 > 0, "$painted1 Dreiecke")
            rule.onNode(hasTestTag("paint3d")).performTouchInput { swipe(center, center + Offset(250f, 0f), 500) }
            idle()
            button("3 ·", substring = true).go()
            tapPaint()
            val painted3 = obj("OrcaCube_v2").paint?.count { it.toInt() == 3 } ?: 0
            check("Nach Drehen zweite Fläche (Slot 3)", painted3 > 0, "$painted3 Dreiecke")
            shot("mehrfarbe_bemalt")
            button("Dreieck").go()
            button("Radierer").go()
            val before = obj("OrcaCube_v2").paint?.count { it.toInt() != 0 } ?: 0
            tapPaint()
            val after = obj("OrcaCube_v2").paint?.count { it.toInt() != 0 } ?: 0
            check("Radierer + Dreieck entfernt genau eins", before - after == 1, "$before → $after")
            button("Objekt").go()
            button("3 ·", substring = true).go()
            tapPaint()
            check("Ganzes Objekt: Würfel Slot 3, Bemalung weg", obj("OrcaCube_v2").slot == 3 && !obj("OrcaCube_v2").painted, obj("OrcaCube_v2").slot)
            button("1 ·", substring = true).go(); tapPaint()
            check("Ganzes Objekt: zurück auf Slot 1", obj("OrcaCube_v2").slot == 1)
            // Final painting for the print: two faces in red, one in blue
            button("Fläche").go()
            button("2 ·", substring = true).go(); tapPaint()
            rule.onNode(hasTestTag("paint3d")).performTouchInput { swipe(center, center + Offset(-250f, 0f), 500) }; idle()
            tapPaint()
            button("3 ·", substring = true).go()
            rule.onNode(hasTestTag("paint3d")).performTouchInput { swipe(center, center + Offset(0f, 250f), 500) }; idle()
            tapPaint()
            val o = obj("OrcaCube_v2")
            check("Würfel bemalt in Rot und Blau", o.paint?.any { it.toInt() == 2 } == true && o.paint?.any { it.toInt() == 3 } == true,
                "Rot ${o.paint?.count { it.toInt() == 2 }}, Blau ${o.paint?.count { it.toInt() == 3 }}")
            shot("mehrfarbe_wuerfel_fertig")
        }

        step("Mehrfarbe: Bemalung löschen und wiederholen") {
            button("Bemalung von", substring = true).go()
            check("Bemalung gelöscht", !obj("OrcaCube_v2").painted)
            button("Fläche").go(); button("2 ·", substring = true).go(); tapPaint()
            check("Neu bemalt", obj("OrcaCube_v2").painted)
        }

        step("Mehrfarbe: Farbwechsel nach Höhe (Dialog) und Hinweis") {
            button("Farbwechsel hinzufügen").go()
            type("24")
            shot("farbwechsel_dialog")
            button("Hinzufügen").go()
            check("Farbwechsel bei 24 mm", vm.colorChanges.size == 1 && vm.colorChanges[0].z == 24.0, vm.colorChanges)
            check("Hinweis: nicht mit Bemalung kombinierbar", rule.onAllNodes(hasText("nicht kombinieren", substring = true)).fetchSemanticsNodes().isNotEmpty())
            described("Farbwechsel entfernen").go()
            check("Farbwechsel entfernt", vm.colorChanges.isEmpty())
        }

        // --- Profi ----------------------------------------------------------------------------------------------------
        step("Profi: Pause und Einstellungen pro Objekt") {
            area("Profi")
            button("Pause hinzufügen").go()
            type("12,5")
            button("Hinzufügen").go()
            check("Pause bei 12,5 mm", vm.pauses == listOf(12.5), vm.pauses)
            button("3DBenchy", substring = true).go()
            val walls = vm.valueOf("wall_loops").toInt()
            plus("Wandlinien"); check("Benchy: eigene Wandlinien", obj("3DBenchy").overrides["wall_loops"] == "${walls + 1}", obj("3DBenchy").overrides)
            slider(25f); check("Benchy: eigene Fülldichte 25 %", obj("3DBenchy").overrides["sparse_infill_density"] == "25%", obj("3DBenchy").overrides)
            choose("Füllmuster", "Gyroid"); check("Benchy: eigenes Füllmuster", obj("3DBenchy").overrides["sparse_infill_pattern"] == "gyroid")
            check("Platte unverändert", !vm.isOverridden("wall_loops") && !vm.isOverridden("sparse_infill_density"))
            shot("profi")
            button("Alle Werte von", substring = true).go()
            check("Benchy-Werte zurückgesetzt", obj("3DBenchy").overrides.isEmpty())
            plus("Wandlinien"); slider(25f)
            check("Benchy: Werte für den Druck gesetzt", obj("3DBenchy").overrides.size == 2, obj("3DBenchy").overrides)
        }

        // --- Slice 1: painted cube + Benchy, pause, per-object settings --------------------------------------------------
        step("Slicen 1: bemalter Würfel + Benchy, Pause, eigene Werte") {
            sliceFromPlate()
            busyDone(600_000)
            check("Keine Fehlermeldung", vm.message == null, vm.message)
            val r = vm.result
            check("Ergebnis da", r != null)
            r ?: return@step
            val g = gcode()
            check("Farbwechsel im G-code", toolChanges(g) >= 2, toolChanges(g))
            check("Pause (M601) genau einmal", lineCount(g, "M601") == 1, lineCount(g, "M601"))
            check("Filamentliste für Anycubic-App: 2 Filamente", paintInfo(g)?.split("paint_index")?.size == 3, paintInfo(g))
            check("Vorschaubild", g.contains("; thumbnail begin"))
            check("G-code: Außenwand 45 mm/s", g.contains("; outer_wall_speed = 45"), g.lineSequence().firstOrNull { it.startsWith("; outer_wall_speed =") })
            check("G-code: Naht hinten", g.contains("; seam_position = back\n"))
            check("G-code: Fluss gesamt geändert", g.contains("; print_flow_ratio = ${vm.valueOf("print_flow_ratio")}\n"),
                g.lineSequence().firstOrNull { it.startsWith("; print_flow_ratio =") })
            check("Zeit und Gewicht plausibel", r.timeSeconds > 600 && r.weightGrams > 10, "${(r.timeSeconds / 60).toInt()} min, ${r.weightGrams} g")
            line("     Ergebnis: ${(r.timeSeconds / 60).toInt()} min, %.1f g, ${r.layers} Schichten, ${r.filamentChanges} Farbwechsel".format(r.weightGrams))
            shot("ergebnis_1")
        }

        step("Ergebnis: Aufteilung nach Element, Filament und Farbwechsel") {
            val u = vm.result?.usage
            check("Aufteilung von der Engine", u != null)
            u ?: return@step
            check("Elemente: Außenwand, Innenwand, Füllung", u.features.map { it.label }.containsAll(listOf("Außenwand", "Innenwand", "Füllung")),
                u.features.joinToString { it.label })
            check("Zwei Filamente aufgeteilt", u.filaments.size == 2 && u.filaments.all { it.features.isNotEmpty() }, u.filaments.size)
            val sum = u.filaments.sumOf { it.grams }
            check("Summe je Filament = Gesamtgewicht", kotlin.math.abs(sum - vm.result!!.weightGrams) < 0.05 * vm.result!!.weightGrams,
                "%.1f g / %.1f g".format(sum, vm.result!!.weightGrams))
            check("Farbwechsel mit Zeit", u.changes == vm.result!!.filamentChanges && u.changeSeconds > 0,
                "${u.changes}× · ${u.changeSeconds.toInt()} s")
            u.features.take(6).forEach { line("     %-22s %6.0f s  %6.2f g".format(it.label, it.seconds, it.grams)) }
            line("     Farbwechsel: ${u.changes}×, ${u.changeSeconds.toInt()} s, gespült %.2f g".format(u.flushGrams))
            rule.onNode(hasTestTag("usageFeatures")).performScrollTo()
            check("Tabelle Elemente sichtbar", rule.onAllNodes(hasTestTag("usage:Außenwand"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            shot("ergebnis_1_elemente")
            rule.onNode(hasTestTag("usageFilament:1")).performScrollTo()
            shot("ergebnis_1_je_filament")
            // Close and open a filament card
            rule.onNode(hasTestTag("usageFilament:1")).performClick(); idle()
            check("Filament zugeklappt", rule.onAllNodes(hasContentDescription("Aufklappen"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            rule.onNode(hasTestTag("usageFilament:1")).performClick(); idle()
            rule.onNode(hasTestTag("usageChanges")).performScrollTo()
            check("Farbwechsel-Block", rule.onAllNodes(hasText("Zeit je Wechsel"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            shot("ergebnis_1_farbwechsel")
            rule.onNode(hasText("Druckzeit (Schätzung)")).performScrollTo()
        }

        step("Ergebnis: Vorschau-Schalter") {
            button("Nur aktuelle Schicht").go(); shot("vorschau_schicht")
            button("Ganzes Teil").go()
            button("Nach Filament").go(); shot("vorschau_nach_filament")
            button("Nach Geschwindigkeit").go(); idle(500); shot("vorschau_geschwindigkeit")
            check("Farbskala Geschwindigkeit", rule.onAllNodes(hasText("Geschwindigkeit")).fetchSemanticsNodes().isNotEmpty() &&
                rule.onAllNodes(hasTestTag("scaleLegend")).fetchSemanticsNodes().isNotEmpty())
            button("Nach Schichthöhe").go(); idle(500); shot("vorschau_schichthoehe")
            check("Farbskala Schichthöhe", rule.onAllNodes(hasTestTag("scaleLegend")).fetchSemanticsNodes().isNotEmpty())
            val info = rule.onNode(hasTestTag("layerInfo")).fetchSemanticsNode()
                .config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.joinToString { it.text } ?: ""
            check("Schichthöhe und Geschwindigkeit angezeigt", info.contains("Schichthöhe") && info.contains("mm/s"), info)
            button("Draufsicht").go(); shot("vorschau_draufsicht_geschwindigkeit")
            button("Nach Art").go()
            vm.result?.gcode?.let { f ->
                val layers = com.michi635.slicer.model.GcodePreview.read(f)
                val hs = layers.map { it.height }
                val vmax = layers.maxOf { it.speedRange[1] }
                check("Vorschau liest Schichthöhen", hs.all { it in 0.04f..0.45f }, "%.2f–%.2f mm".format(hs.min(), hs.max()))
                check("Vorschau liest Geschwindigkeiten", vmax in 20f..1000f, "max %.0f mm/s".format(vmax))
                line("     Vorschau: Schichthöhe %.2f–%.2f mm, Geschwindigkeit bis %.0f mm/s".format(hs.min(), hs.max(), vmax))
            }
            shot("vorschau_draufsicht")
            check("Draufsicht ohne 3D", rule.onAllNodes(hasTestTag("gcode3d")).fetchSemanticsNodes().isEmpty())
            button("3D").go()
            check("3D-Vorschau da", rule.onAllNodes(hasTestTag("gcode3d")).fetchSemanticsNodes().isNotEmpty())
        }

        step("Ergebnis: Teilen, Öffnen mit, Speichern") {
            intending(hasAction(Intent.ACTION_CHOOSER)).respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK, null))
            button("Teilen (z. B. an Anycubic-App)").go()
            val chooser = Intents.getIntents().lastOrNull { it.action == Intent.ACTION_CHOOSER }
            @Suppress("DEPRECATION") val inner = chooser?.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            @Suppress("DEPRECATION") val stream = inner?.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            check("Teilen: G-code als Datei", inner?.action == Intent.ACTION_SEND && stream != null, stream)
            val head = stream?.let { u -> target.contentResolver.openInputStream(u)?.use { it.readBytes().size } } ?: 0
            check("Geteilte Datei lesbar", head > 1000, "$head Bytes")
            button("Öffnen mit …").go()
            @Suppress("DEPRECATION") val view = Intents.getIntents().lastOrNull { it.action == Intent.ACTION_CHOOSER }?.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            check("Öffnen mit: Ansehen-Anfrage", view?.action == Intent.ACTION_VIEW && view.data != null, view?.data)
            savedFile.delete()
            intending(hasAction(Intent.ACTION_CREATE_DOCUMENT)).respondWith(
                Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(savedFile))))
            button("Speichern unter …").go()
            waitFor("gespeichert", 30_000) { savedFile.length() > 0 }
            check("Speichern unter: Datei geschrieben", savedFile.length() == vm.result?.gcode?.length(), "${savedFile.length()} Bytes")
            check("Meldung „G-code gespeichert.“", vm.message == "G-code gespeichert.", vm.message)
            button("OK").go()
            check("Meldung mit OK geschlossen", vm.message == null)
            described("Zurück").go()
            check("Zurück zur Platte", vm.result == null)
        }

        // --- Slice 2: Benchy alone, colour change by height --------------------------------------------------------------
        step("Slicen 2: Benchy mit Farbwechsel nach Höhe") {
            area("Platte")
            vm.selectedId = obj("OrcaCube_v2").id; idle()
            described("Entfernen").go()
            check("Nur noch Benchy", vm.objects.map { it.name } == listOf("3DBenchy"))
            area("Profi")
            described("Pause entfernen").go()
            check("Pause entfernt", vm.pauses.isEmpty())
            area("Mehrfarbe")
            button("Farbwechsel hinzufügen").go()
            type("8")
            button("Hinzufügen").go()
            button("Farbwechsel hinzufügen").go()
            type("27")
            // Slot choice in the dialog: open its menu and take slot 3
            button("Slot 2", substring = true).go()
            menuItem("Slot 3", substring = true)
            button("Hinzufügen").go()
            check("Zwei Farbwechsel (8 mm → Slot 2, 27 mm → Slot 3)",
                vm.colorChanges.map { it.z to it.slot } == listOf(8.0 to 2, 27.0 to 3), vm.colorChanges)
            shot("farbwechsel_benchy")
            sliceFromPlate()
            busyDone(600_000)
            check("Keine Fehlermeldung", vm.message == null, vm.message)
            val g = gcode()
            val tools = g.lineSequence().filter { isTool(it) }.map { it.trim().take(2) }.toList()
            check("Werkzeugfolge T0 → T1 → T2", tools.distinct() == listOf("T0", "T1", "T2"), tools)
            check("Genau zwei Farbwechsel", tools.size in 3..4, tools.size)
            vm.result?.let { line("     Ergebnis: ${(it.timeSeconds / 60).toInt()} min, %.1f g, ${it.layers} Schichten".format(it.weightGrams)) }
            button("Nach Filament").go()
            shot("ergebnis_2_benchy_dreifarbig")
            described("Zurück").go()
        }

        // --- Slice 3: Kobra X, quality profile, Benchy + cube again -----------------------------------------------------
        step("Slicen 3: Kobra X, Extra stabil, zwei Farben") {
            area("Mehrfarbe")
            while (vm.colorChanges.isNotEmpty()) described("Farbwechsel entfernen").go()
            area("Einstellungen")
            choose("Drucker", "Kobra X", substring = true); busyDone()
            choose("Qualität", "Extra stabil", substring = true); busyDone()
            check("Kobra X + Extra stabil", vm.catalog?.process == "0.20mm Extra stabil @Anycubic Kobra X", vm.catalog?.process)
            area("Platte")
            pickerReturns(model("OrcaCube_v2.stl"))
            described("Modell hinzufügen").go(); busyDone()
            check("Benchy + Würfel", vm.objects.size == 2, vm.objects.map { it.name })
            vm.selectedId = obj("OrcaCube_v2").id; idle()
            described("Slot 2").go()
            check("Würfel auf Slot 2", obj("OrcaCube_v2").slot == 2)
            described("Anordnen").go(); busyDone()
            check("Reinigungsturm geplant", vm.primeTower != null, vm.primeTower)
            shot("kobra_x_platte")
            sliceFromPlate()
            busyDone(600_000)
            check("Keine Fehlermeldung", vm.message == null, vm.message)
            val g = gcode()
            check("Kobra-X-Start (G9111)", g.contains("G9111"))
            check("Wandlinien 5 (Extra stabil)", g.contains("; wall_loops = 5"))
            check("Zwei Farben", toolChanges(g) > 10, toolChanges(g))
            vm.result?.let { line("     Ergebnis: ${(it.timeSeconds / 60).toInt()} min, %.1f g, ${it.layers} Schichten, ${it.filamentChanges} Farbwechsel".format(it.weightGrams)) }
            shot("ergebnis_3_kobra_x")
            described("Zurück").go()
        }

        step("Slicen über das Symbol oben (ausserhalb der Platte)") {
            area("Profi")
            described("Slicen").go()
            busyDone(600_000)
            check("Slicen vom Symbol oben", vm.result != null && vm.message == null, vm.message)
            if (vm.result != null) described("Zurück").go()
        }

        step("Doppeltes Antippen von Slicen startet nur einen Vorgang") {
            area("Platte")
            // Two taps within one frame, before the busy dialog can appear
            rule.runOnUiThread { vm.slice(); vm.slice() }
            busyDone(600_000)
            check("Kein Fehler nach doppeltem Antippen", vm.message == null && vm.result?.gcode?.exists() == true, vm.message)
            if (vm.result != null) described("Zurück").go()
        }

        step("Platte leeren") {
            described("Platte leeren").go()
            check("Platte leer", vm.objects.isEmpty() && vm.colorChanges.isEmpty() && vm.pauses.isEmpty())
            shot("ende")
        }

        line("== $failures Fehler")
        assertEquals("Fehlgeschlagene Prüfungen, siehe report.txt", 0, failures)
    }
}
