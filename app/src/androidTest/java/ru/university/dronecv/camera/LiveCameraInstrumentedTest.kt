package ru.university.dronecv.camera

import android.app.Application
import android.Manifest
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.university.dronecv.MainActivity
import ru.university.dronecv.detection.DetectorWorker
import ru.university.dronecv.diagnostics.DiagnosticViewModel
import ru.university.dronecv.journals.JournalArchives
import ru.university.dronecv.journals.JournalArchiveViewModel
import ru.university.dronecv.journals.JournalKind
import ru.university.dronecv.journals.JournalState

/** Real app UI -> CameraX RGBA -> local model -> rendered result, with no fake detections.
 * Emulator results cover integration, not real-drone quality, physical alignment, or phone speed.
 */
@RunWith(AndroidJUnit4::class)
class LiveCameraInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Before fun grantCamera() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue("Camera hardware required", context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
        instrumentation.uiAutomation.executeShellCommand(
            "pm grant ${context.packageName} ${Manifest.permission.CAMERA}"
        ).use { FileInputStream(it.fileDescriptor).use { input -> input.readBytes() } }
    }

    private fun openAndStart() {
        compose.onNodeWithText("Камера").performClick()
        compose.onNodeWithText("Начать детекцию").performTouchInput { click() }
        showDiagnostics()
        awaitResult()
    }

    private fun showDiagnostics() {
        val panel = compose.onNodeWithTag("camera-diagnostics")
        if (panel.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription) != "Развёрнуто") {
            panel.performClick()
        }
    }

    private fun awaitResult() {
        // Three consecutive results prove that showing statistics does not resize/rebind the preview.
        compose.waitUntil(90_000) {
            compose.onAllNodesWithTag("live-frame-ready").fetchSemanticsNodes().any { node ->
                val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }.orEmpty()
                val frames = Regex("кадров: ([0-9]+)").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0
                frames >= 3
            }
        }
    }

    private fun drainNativeWork() {
        // Ordered after any native call and release. No sleeping and no fabricated FPS assertion.
        compose.waitForIdle() // Apply disposal before queueing the worker barrier.
        DetectorWorker.executor.submit {}.get(90, TimeUnit.SECONDS)
        VisionWorker.executor.submit {}.get(90, TimeUnit.SECONDS)
        compose.waitForIdle()
    }

    @Test fun expandedPanelsKeepPreviewBoundsAndLastSettingReachable() {
        compose.onNodeWithText("Камера").performClick()
        val preview = compose.onNodeWithTag("live-preview-region").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("camera-settings").performClick()
        compose.onNodeWithTag("camera-panel-expand").performTouchInput { swipeUp() }
        compose.onNodeWithText("Свернуть").assertIsDisplayed()
        compose.onNodeWithTag("zoom-five").performScrollTo().assertIsDisplayed()
        assertEquals(preview, compose.onNodeWithTag("live-preview-region").fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithTag("camera-panel-expand").performClick()
        assertEquals(preview, compose.onNodeWithTag("live-preview-region").fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithTag("camera-diagnostics").performClick()
        compose.onNodeWithTag("camera-panel-expand").performClick()
        compose.onNodeWithTag("build-identity").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Свернуть").assertIsDisplayed()
        compose.onNodeWithTag("physical-centering-toggle").performScrollTo().assertIsDisplayed()
        assertEquals(preview, compose.onNodeWithTag("live-preview-region").fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithTag("camera-panel-expand").performClick()
        assertEquals(preview, compose.onNodeWithTag("live-preview-region").fetchSemanticsNode().boundsInRoot)
    }

    @Test fun cameraRunsRealModelAndStopClearsLateResults() {
        compose.onNodeWithText("Камера").performClick()
        compose.onNodeWithTag("build-identity").assertDoesNotExist()
        compose.onNodeWithText("Открыть журналы").assertDoesNotExist()
        val initialPreview = compose.onNodeWithTag("live-preview-region").fetchSemanticsNode().boundsInRoot
        val toggle = compose.onNodeWithTag("camera-detection-toggle")
        val initialToggle = toggle.fetchSemanticsNode().boundsInRoot
        toggle.assertIsDisplayed().performTouchInput { click() }
        showDiagnostics()
        awaitResult()
        compose.onNodeWithTag("diagnostic-start").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("build-identity").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(ru.university.dronecv.PackagedBuild.identity.label()).assertExists()
        assertEquals(initialToggle, toggle.fetchSemanticsNode().boundsInRoot)
        assertEquals(initialPreview, compose.onNodeWithTag("live-preview-region").fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithTag("live-frame-ready").assertExists()
        // LK can publish a search observation without a box; YOLO completion does not imply a fresh signal.
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("capture-to-signal").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("camera-settings").performClick()
        compose.onNodeWithContentDescription("Порог уверенности детектора").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(0.8f) }
        compose.onNodeWithText("Порог уверенности: 80%").assertExists()
        showDiagnostics()
        awaitResult()
        assertEquals(initialToggle, toggle.fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithText("Остановить детекцию").performTouchInput { click() }
        drainNativeWork()
        compose.onNodeWithText("Детекция остановлена").assertExists()
        compose.onNodeWithTag("live-frame-ready").assertDoesNotExist()
        compose.onNodeWithTag("capture-to-signal").assertDoesNotExist()
        assertEquals(initialToggle, toggle.fetchSemanticsNode().boundsInRoot)
        assertEquals(initialPreview, compose.onNodeWithTag("live-preview-region").fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithText("Начать детекцию").performClick()
        awaitResult()
        // Switching to Photo disposes camera/model and retains the original photo entry point.
        compose.onNodeWithText("Фото").performClick()
        drainNativeWork()
        compose.onNodeWithTag("live-frame-ready").assertDoesNotExist()
        compose.onNodeWithText("Выбрать фото").assertExists()
        compose.onNodeWithText("Камера").performClick()
        compose.onNodeWithTag("camera-settings").performClick()
        compose.onNodeWithText("Порог уверенности: 80%").assertExists()
        compose.onNodeWithText("Начать детекцию").assertExists()
    }

    @Test fun threadSwitchStopsBeforeRecreatingAndCameraRunsAgain() {
        openAndStart()
        compose.onNodeWithTag("camera-settings").performClick()
        compose.onNodeWithTag("ort-threads-1").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Остановить детекцию").performTouchInput { click() }
        drainNativeWork()
        for (threads in listOf(1, 4, 2)) {
            compose.onNodeWithTag("ort-threads-$threads").performScrollTo().performClick()
            drainNativeWork()
            compose.onNodeWithText("Потоки ORT: $threads").assertExists()
            compose.onNodeWithText("Начать детекцию").performTouchInput { click() }
            showDiagnostics()
            awaitResult()
            compose.onNodeWithText("Остановить детекцию").performTouchInput { click() }
            drainNativeWork()
            compose.onNodeWithTag("camera-settings").performClick()
        }
    }

    @Test fun yoloOnlyOmitsTransientCandidateRowEvenWithFreshResult() {
        compose.onNodeWithText("Камера").performClick()
        compose.onNodeWithTag("camera-settings").performClick()
        compose.onNodeWithText("A: YOLO").performScrollTo().performClick()
        compose.onNodeWithText("Режим: A: YOLO").assertExists()
        compose.onNodeWithText("Начать детекцию").performTouchInput { click() }
        showDiagnostics()

        val ready = hasTestTag("live-frame-ready")
        val transient = hasText("Последний YOLO:", substring = true)
        compose.waitUntil(90_000) {
            val nodes = compose.onAllNodes(ready or transient).fetchSemanticsNodes()
            if (nodes.any(ready::matches)) {
                assertTrue("Candidate row must stay out of the YOLO-only controls", nodes.none(transient::matches))
                true
            } else false
        }
    }

    @Test fun zoomRequestKeepsCameraRunningAndCanReturnToOne() {
        openAndStart()
        compose.onNodeWithTag("camera-settings").performClick()
        compose.onNodeWithTag("zoom-five").performScrollTo().performClick()
        // 5x may be unsupported on the emulator; either an explanation or a successful rebind is valid.
        compose.waitUntil(90_000) { compose.onAllNodesWithText("Переключение камеры…").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("zoom-one").performScrollTo().performClick()
        showDiagnostics()
        awaitResult()
        compose.onNodeWithTag("live-frame-ready").assertExists()
    }

    @Test fun diagnosticSessionIsInterruptedOnTabSwitchAndReportRemainsAvailable() {
        openAndStart()
        val diagnostics = compose.runOnIdle {
            ViewModelProvider(compose.activity)[DiagnosticViewModel::class.java]
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val archive = JournalArchives.get(context.applicationContext as Application)
        // Read on the instrumentation thread, not Main. File IDs are independent of UI session IDs.
        val previousIds = archive.inventory().entries.map { it.id }.toSet()
        compose.onNodeWithTag("diagnostic-start").performScrollTo().performClick()
        compose.waitUntil(15_000) {
            val state = diagnostics.ui.value
            assertNull("Diagnostic start failed: ${state.exportStatus}", state.exportStatus)
            assertNull("Diagnostic writer failed: ${state.recordingIssue}", state.recordingIssue)
            compose.onAllNodesWithTag("diagnostic-stop").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("diagnostic-stop").assertExists()
        val newRecords = archive.inventory().entries.filter {
            it.kind == JournalKind.DIAGNOSTIC && it.id !in previousIds
        }
        assertEquals("Exactly one diagnostic file must belong to this start", 1, newRecords.size)
        val archiveId = newRecords.single().id
        assertEquals(JournalState.RECORDING, newRecords.single().state)

        compose.onNodeWithText("Фото").performClick()
        drainNativeWork()
        compose.onNodeWithTag("live-frame-ready").assertDoesNotExist()
        compose.onNodeWithText("Камера").performClick()
        showDiagnostics()
        compose.onNodeWithText("Прервана:", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("diagnostic-stop").assertDoesNotExist()

        compose.onNodeWithText("Журналы").performClick()
        val archiveModel = compose.runOnIdle {
            ViewModelProvider(compose.activity)[JournalArchiveViewModel::class.java]
        }
        compose.waitUntil(15_000) {
            val state = archiveModel.ui.value
            assertNull("Archive refresh failed: ${state.loadError}", state.loadError)
            val entry = state.inventory?.entries?.singleOrNull { it.id == archiveId }
            entry != null && entry.state !in setOf(JournalState.RECORDING, JournalState.FINISHING)
        }
        val saved = archiveModel.ui.value.inventory!!.entries.single { it.id == archiveId }
        assertEquals("Writer must finish this interrupted session without recording damage", JournalState.COMPLETE, saved.state)
        val exportTag = "archive-export-$archiveId"
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(exportTag))
        compose.onNodeWithTag(exportTag).assertIsDisplayed().assertIsEnabled()
    }

    @Test fun diagnosticStopNamesOnlyItsJournalAndArchiveCanRenameIt() {
        openAndStart()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val archive = JournalArchives.get(context.applicationContext as Application)
        val previousIds = archive.inventory().entries.map { it.id }.toSet()

        fun finishSession() {
            compose.onNodeWithTag("diagnostic-start").performScrollTo().performClick()
            compose.waitUntil(15_000) {
                compose.onAllNodesWithTag("diagnostic-stop").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("diagnostic-stop").performScrollTo().performClick()
        }

        finishSession()
        compose.onNodeWithText("Пропустить").performClick()
        compose.waitUntil(15_000) {
            archive.inventory().entries.any { it.id !in previousIds && it.state == JournalState.COMPLETE }
        }
        val skipped = archive.inventory().entries.single { it.id !in previousIds }
        assertTrue(skipped.title.matches(Regex("""\d{4}-\d{2}-\d{2} \d{2}-\d{2}-\d{2}""")))

        finishSession()
        val title = "Фронт · лес · 150 м · 5×"
        compose.onNodeWithTag("journal-title").performTextInput(title)
        compose.onNodeWithText("Сохранить название").performClick()

        compose.onNodeWithText("Журналы").performClick()
        val archiveModel = compose.runOnIdle {
            ViewModelProvider(compose.activity)[JournalArchiveViewModel::class.java]
        }
        compose.waitUntil(15_000) {
            archiveModel.ui.value.inventory?.entries?.any {
                it.id !in previousIds && it.id != skipped.id && it.state == JournalState.COMPLETE && it.title == title
            } == true
        }
        val saved = archiveModel.ui.value.inventory!!.entries.single { it.id !in previousIds && it.id != skipped.id }
        val rename = "archive-rename-${saved.id}"
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(rename))
        compose.onNodeWithTag(rename).performClick()
        compose.onNodeWithTag("journal-title").performTextReplacement("Фронт · чистый фон · 150 м · 5×")
        compose.onNodeWithText("Сохранить название").performClick()
        compose.waitUntil(15_000) {
            archiveModel.ui.value.inventory?.entries?.any {
                it.id == saved.id && it.title == "Фронт · чистый фон · 150 м · 5×"
            } == true
        }
        val restored = archive.inventory().entries.single { it.id == saved.id }
        assertEquals(saved.bytes, restored.bytes)
        assertEquals(JournalState.COMPLETE, restored.state)
        assertEquals(skipped.title, archive.inventory().entries.single { it.id == skipped.id }.title)
    }

    @Test fun backgroundRecreationAndBothLandscapeDirectionsResumeInference() {
        // Start from a known orientation even if an earlier test/device session left reverse landscape.
        compose.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        compose.waitUntil(15_000) {
            compose.activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        }
        openAndStart()
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        drainNativeWork()
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        awaitResult()
        for (orientation in listOf(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE)) {
            val oldRotation = compose.activity.window.decorView.display.rotation
            compose.activityRule.scenario.onActivity { it.requestedOrientation = orientation }
            compose.waitUntil(15_000) {
                compose.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                    compose.activity.window.decorView.display.rotation != oldRotation
            }
            showDiagnostics()
            awaitResult()
        }
        compose.activityRule.scenario.recreate()
        showDiagnostics()
        awaitResult()
        compose.onNodeWithText("Остановить детекцию").performTouchInput { click() }
        compose.activityRule.scenario.recreate()
        drainNativeWork()
        showDiagnostics()
        compose.onNodeWithText("Детекция остановлена").assertExists()
        compose.onNodeWithTag("live-frame-ready").assertDoesNotExist()
        assertEquals(Configuration.ORIENTATION_LANDSCAPE, compose.activity.resources.configuration.orientation)
    }
}
