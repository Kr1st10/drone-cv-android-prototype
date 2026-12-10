package ru.university.dronecv.diagnostics

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.university.dronecv.camera.CaptureTimebase
import ru.university.dronecv.camera.FrameStamp
import ru.university.dronecv.camera.LiveBackend
import ru.university.dronecv.camera.LiveController
import ru.university.dronecv.camera.LiveFrameCapture
import ru.university.dronecv.camera.LiveInference
import ru.university.dronecv.camera.PreparedLiveFrame
import ru.university.dronecv.detection.Detection
import ru.university.dronecv.detection.NormalizedBox
import ru.university.dronecv.weact.SerialIo
import ru.university.dronecv.weact.ClassicCanFrame
import ru.university.dronecv.gimbal.DjiRsGimbalPackets

@RunWith(AndroidJUnit4::class)
class DjiAttitudePanelInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val panelVisible = mutableStateOf(true)

    @Test fun centeringStepPreservesWriteFailureWhenPortCloseAlsoFails() {
        val primary = IllegalStateException("write failure")
        val cleanup = IllegalStateException("close failure")
        val port = FakeWeAct(yawBeforeReply, partialWriteFailure = request.first() to primary,
            closeError = cleanup)
        val device = FakeUsbDevice("001", "same", port)
        val usb = WeActUsb { listOf(device) }
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, { error("Unexpected eager open") },
                initialSequence = 0x1234, prepareWeAct = usb::prepare)
            compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(controller, true, model) } } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            expectCenteringStop(model, CenteringStop.ERROR)
            assertEquals(1, port.closed)
            assertEquals(request.first().take(3), port.partialWrite)
            assertTrue("cleanup must be suppressed on the original exchange failure", primary.suppressed.contains(cleanup))
            assertEquals(setupCommands + request.first(), port.writes)
        }
    }

    @Test fun centeringStepPreservesCancellationWhenCloseFails() {
        val primary = kotlinx.coroutines.CancellationException("exchange cancelled")
        val cleanup = IllegalStateException("close failure")
        val port = FakeWeAct(yawBeforeReply, failOn = { command, _ ->
            if (command == request.first()) throw primary
            false
        }, closeError = cleanup)
        val device = FakeUsbDevice("001", "same", port)
        val usb = WeActUsb { listOf(device) }
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, { error("Unexpected eager open") },
                initialSequence = 0x1234, prepareWeAct = usb::prepare)
            compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(controller, true, model) } } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            expectCenteringStop(model, CenteringStop.STOPPED)
            assertTrue(primary.suppressed.contains(cleanup))
            assertEquals(setupCommands + request.first(), port.writes)
        }
    }

    @Test fun centeringStepReportsCloseFailureAfterSuccessfulExchange() {
        val cleanup = IllegalStateException("close failure")
        val port = FakeWeAct(yawBeforeReply, additionalReplies = mapOf(centerCommand.last() to centerAck,
            afterRequest.last() to movedYawReply, settledRequest.last() to settledYawReply), closeError = cleanup)
        val device = FakeUsbDevice("001", "same", port)
        val usb = WeActUsb { listOf(device) }
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, { error("Unexpected eager open") },
                initialSequence = 0x1234, prepareWeAct = usb::prepare)
            compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(controller, true, model) } } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            expectCenteringStop(model, CenteringStop.ERROR)
            assertEquals(1, port.closed)
            assertEquals(setupCommands + request + centerCommand + afterRequest + settledRequest + "C", port.writes)
        }
    }

    @Test fun physicalModeBContinuesForSevenProductiveSteps() {
        val fixture = TurnFramingInstrumentedTest.Fixture(yoloPeriodNs = 900_000_000L)
        val usb = centerUsb(moreReplies = followingStepReplies(7))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        usb.advanceClock = fixture::tick
        val model = DjiAttitudeViewModel(app, { WeActConnection(usb) { error("Unexpected reconnect") } },
            nowNs = { fixture.now }, initialSequence = 0x1234)
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(fixture.controller, true, model) } } }
        try {
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            listOf(87.0, 83.0, 79.0, 75.0, 71.0, 67.0, 63.0).forEachIndexed { index, x ->
                compose.runOnIdle { fixture.tick(20_000_000); fixture.center = x; fixture.publish() }
                compose.waitUntil(8_000) { model.centering.value.completedSteps >= index + 1 || model.centering.value.reason != null }
                assertTrue(model.centering.value.completedSteps >= index + 1)
                assertTrue(model.centering.value.running)
            }
            assertEquals(7, usb.writes.count { it == centerCommand.first() })
            compose.runOnIdle { model.stopCentering() }
            expectCenteringStop(model, CenteringStop.STOPPED)
        } finally {
            compose.runOnIdle { model.stopCentering(); fixture.controller.close() }
        }
    }

    @Test fun physicalModeBReconnectKeepsNoProgressGuard() {
        val fixture = TurnFramingInstrumentedTest.Fixture(yoloPeriodNs = 900_000_000L)
        val devices = AtomicReference<List<WeActUsbDevice>>(emptyList())
        val first = FakeWeAct(yawBeforeReply, failOn = { command, _ ->
            if (command == request.first()) {
                devices.set(emptyList())
                throw WeActUsbException(WeActUsbIssue.DETACHED)
            }
            false
        })
        val returned = centerUsb(moreReplies = followingStepReplies(9))
        val original = FakeUsbDevice("001", "same", first)
        val delegate = FakeUsbDevice("009", "same", returned)
        val grant = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<Unit>()
        val later = object : WeActUsbDevice by delegate {
            override suspend fun ensurePermission() {
                notifyUsbPermissionRequest(true)
                try { pending.complete(Unit); grant.await(); delegate.ensurePermission() }
                finally { notifyUsbPermissionRequest(false) }
            }
        }
        devices.set(listOf(original))
        val usb = WeActUsb { devices.get() }
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        first.advanceClock = fixture::tick
        returned.advanceClock = fixture::tick
        val model = DjiAttitudeViewModel(app, { error("Unexpected eager open") },
            nowNs = { fixture.now }, initialSequence = 0x1234, prepareWeAct = usb::prepare)
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.setContent { CompositionLocalProvider(LocalLifecycleOwner provides owner) {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(fixture.controller, true, model) } }
        } }
        try {
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            compose.runOnIdle { fixture.tick(20_000_000); fixture.center = 80.0; fixture.publish() }
            compose.waitUntil(8_000) { first.closed == 1 }
            devices.set(listOf(later))
            runBlocking { withTimeout(5_000) { pending.await() } }
            compose.runOnIdle {
                owner.registry.currentState = Lifecycle.State.STARTED
                fixture.controller.configure(false, 0.5f, "activity_paused")
                fixture.controller.syncCameraPreview(false, 0.5f)
            }
            grant.complete(Unit)
            compose.waitUntil(8_000) { returned.closed == 1 }
            var newSource = 0L
            val capture = LiveFrameCapture<TurnFramingInstrumentedTest.Frame, TurnFramingInstrumentedTest.Frame>(fixture.controller) {
                PreparedLiveFrame(TurnFramingInstrumentedTest.Frame(), 0.0)
            }
            fun publish() {
                fixture.tick(20_000_000)
                capture.analyze(TurnFramingInstrumentedTest.Frame(), newSource,
                    FrameStamp(fixture.now, CaptureTimebase.ELAPSED_REALTIME, fixture.now))
            }
            compose.runOnIdle {
                owner.registry.currentState = Lifecycle.State.RESUMED
                newSource = fixture.controller.newSource()
                fixture.controller.configure(true, 0.5f)
                publish()
            }
            compose.waitUntil(8_000) { model.centering.value.ready }
            returned.advanceClock = { duration ->
                var remaining = duration
                while (remaining > 0) {
                    val interval = minOf(remaining, 100_000_000L)
                    fixture.tick(interval)
                    capture.analyze(TurnFramingInstrumentedTest.Frame(), newSource,
                        FrameStamp(fixture.now, CaptureTimebase.ELAPSED_REALTIME, fixture.now))
                    remaining -= interval
                }
            }
            compose.waitUntil(8_000) {
                compose.runOnIdle { publish() }
                fixture.controller.state.value.tracking?.observation?.phase == ru.university.dronecv.tracking.VisualPhase.TRACKING
            }
            repeat(5) { index ->
                compose.waitUntil(8_000) {
                    compose.runOnIdle { publish() }
                    model.centering.value.completedSteps >= index + 1 || model.centering.value.reason != null
                }
                assertEquals(index + 1, model.centering.value.completedSteps)
            }
            // Continue frames through any loss and reacquisition until the guard stops the loop.
            compose.waitUntil(8_000) {
                compose.runOnIdle { publish() }
                model.centering.value.reason != null || model.centering.value.completedSteps >= 6
            }
            assertEquals(CenteringStop.STEP_LIMIT, model.centering.value.reason)
            assertEquals(5, model.centering.value.completedSteps)
            assertEquals(5, returned.writes.count { it == centerCommand.first() })
        } finally {
            grant.complete(Unit)
            compose.runOnIdle { model.stopCentering(); fixture.controller.close() }
        }
    }
    private fun followingStepReplies(count: Int): Map<String, String> {
        fun requestLast(sequence: Int, command: Int, payload: ByteArray): String =
            DjiRsGimbalPackets.encodeRequest(sequence, command, payload).toList().chunked(8)
                .map { ClassicCanFrame(0x223, it.toByteArray()).encode() }.last()
        fun reply(template: String, sequence: Int): String {
            val packet = template.split('\r').filter { it.isNotEmpty() }
                .flatMap { ClassicCanFrame.parse(it).data.toList() }.toByteArray()
            val bytes = java.nio.ByteBuffer.wrap(packet).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            fun crc(end: Int, polynomial: Int): Int {
                var value = 0x3AA3
                repeat(end) { index ->
                    value = value xor (packet[index].toInt() and 0xff)
                    repeat(8) { value = (value ushr 1) xor if (value and 1 != 0) polynomial else 0 }
                }
                return value
            }
            bytes.putShort(8, sequence.toShort())
            bytes.putShort(10, crc(10, 0xA001).toShort())
            bytes.putInt(packet.size - 4, crc(packet.size - 4, 0xEDB88320.toInt()))
            return packet.toList().chunked(8).joinToString("") { ClassicCanFrame(0x222, it.toByteArray()).encode() + "\r" }
        }
        val replies = mutableMapOf<String, String>()
        for (step in 1 until count) {
            val sequence = 0x1234 + step * 7
            replies[requestLast(sequence, 0x02, byteArrayOf(1))] = reply(yawBeforeReply, sequence)
            replies[requestLast(sequence + 3, 0x00, byteArrayOf(30, 0, 0, 0, 0, 0, 12, 10))] = reply(centerAck, sequence + 3)
            replies[requestLast(sequence + 1, 0x02, byteArrayOf(1))] = reply(movedYawReply, sequence + 1)
            replies[requestLast(sequence + 2, 0x02, byteArrayOf(1))] = reply(settledYawReply, sequence + 2)
        }
        return replies
    }

    @Test fun physicalModeBWaitsAtCenterThenMovesOnLkFrame() {
        val fixture = TurnFramingInstrumentedTest.Fixture(yoloPeriodNs = 900_000_000L)
        val usb = centerUsb()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        usb.advanceClock = fixture::tick
        val model = DjiAttitudeViewModel(app, { WeActConnection(usb) { error("Unexpected reconnect") } },
            nowNs = { fixture.now }, initialSequence = 0x1234)
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(fixture.controller, true, model) } } }
        try {
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            compose.runOnIdle { fixture.tick(); fixture.center = 50.0; fixture.publish() }
            compose.waitUntil(8_000) { model.centering.value.hold == CenteringStop.CENTERED }
            val yoloKey = fixture.controller.state.value.tracking!!.observation.lastYoloKey
            compose.runOnIdle { fixture.tick(); fixture.center = 75.0; fixture.publish() }
            compose.waitUntil(8_000) { model.centering.value.completedSteps == 1 || model.centering.value.reason != null }
            assertEquals(1, model.centering.value.completedSteps)
            assertEquals(yoloKey, fixture.controller.state.value.tracking!!.observation.lastYoloKey)
            compose.runOnIdle { model.stopCentering() }
            expectCenteringStop(model, CenteringStop.STOPPED)
            usb.assertWrites(request + centerCommand + afterRequest + settledRequest)
        } finally {
            compose.runOnIdle { model.stopCentering(); fixture.controller.close() }
        }
    }

    @Test fun physicalModeBLossAndRecoveryDuringYawReadRejectsPreparedCommand() {
        val fixture = TurnFramingInstrumentedTest.Fixture(yoloPeriodNs = 500_000_000L)
        val held = HeldReply(request.last(), yawBeforeReply)
        val usb = centerUsb(heldReply = held, moreReplies = secondStepReplies)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        usb.advanceClock = fixture::tick
        val model = DjiAttitudeViewModel(app, { WeActConnection(usb) { error("Unexpected reconnect") } },
            nowNs = { fixture.now }, initialSequence = 0x1234)
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(fixture.controller, true, model) } } }
        try {
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            compose.runOnIdle { fixture.tick(); fixture.publish() }
            held.awaitReading()
            compose.runOnIdle { fixture.tick(); fixture.visible = false; fixture.publish() }
            assertEquals(CenteringStop.TARGET_LOST, model.centering.value.hold)
            compose.runOnIdle { fixture.visible = true }
            compose.waitUntil(8_000) {
                compose.runOnIdle { fixture.tick(100_000_000); fixture.publish() }
                fixture.controller.state.value.tracking?.observation?.phase == ru.university.dronecv.tracking.VisualPhase.TRACKING
            }
            held.release.countDown()
            compose.waitUntil(8_000) { model.centering.value.steps.isEmpty() || model.centering.value.reason != null }
            assertTrue(model.centering.value.running)
            assertTrue(usb.writes.none { it == centerCommand.last() })
            compose.runOnIdle { fixture.tick(10_000_000); fixture.publish() }
            compose.waitUntil(8_000) {
                model.centering.value.completedSteps == 1 || model.centering.value.reason != null
            }
            assertEquals(1, model.centering.value.completedSteps)
            assertTrue(usb.writes.none { it == centerCommand.last() })
            assertEquals(1, usb.writes.count { it == secondStepRequests[6] })
            compose.runOnIdle { model.stopCentering() }
            expectCenteringStop(model, CenteringStop.STOPPED)
            assertTrue(usb.writes.none { it == centerCommand.last() })
        } finally {
            held.release.countDown()
            compose.runOnIdle { model.stopCentering(); fixture.controller.close() }
        }
    }

    @Test fun physicalModeBStopRejectsLateYawAndCameraCallbacks() {
        val fixture = TurnFramingInstrumentedTest.Fixture()
        val held = HeldReply(request.last(), yawBeforeReply)
        val usb = centerUsb(heldReply = held)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        usb.advanceClock = fixture::tick
        val model = DjiAttitudeViewModel(app, { WeActConnection(usb) { error("Unexpected reconnect") } },
            nowNs = { fixture.now }, initialSequence = 0x1234)
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(fixture.controller, true, model) } } }
        try {
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            compose.runOnIdle { fixture.tick(); fixture.publish() }
            held.awaitReading()
            compose.runOnIdle { model.stopCentering(); fixture.tick(); fixture.publish() }
            held.release.countDown()
            expectCenteringStop(model, CenteringStop.STOPPED)
            compose.runOnIdle { fixture.tick(); fixture.publish() }
            assertTrue(!model.centering.value.running)
            assertTrue(usb.writes.none { it == centerCommand.last() })
        } finally {
            held.release.countDown()
            compose.runOnIdle { model.stopCentering(); fixture.controller.close() }
        }
    }

    @Test fun physicalModeBSourceInvalidationRejectsLateYaw() {
        val fixture = TurnFramingInstrumentedTest.Fixture()
        val held = HeldReply(request.last(), yawBeforeReply)
        val usb = centerUsb(heldReply = held)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        usb.advanceClock = fixture::tick
        val model = DjiAttitudeViewModel(app, { WeActConnection(usb) { error("Unexpected reconnect") } },
            nowNs = { fixture.now }, initialSequence = 0x1234)
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(fixture.controller, true, model) } } }
        try {
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            compose.runOnIdle { fixture.tick(); fixture.publish() }
            held.awaitReading()
            compose.runOnIdle { fixture.controller.configure(false, .5f) }
            held.release.countDown()
            expectCenteringStop(model, CenteringStop.SOURCE_CHANGED)
            assertTrue(usb.writes.none { it == centerCommand.last() })
        } finally {
            held.release.countDown()
            compose.runOnIdle { model.stopCentering(); fixture.controller.close() }
        }
    }

    @Test fun readsOneAttitudeAndDisablesAnotherClickWhileBusy() {
        val usb = FakeWeAct(validReply)
        val canOpen = CompletableDeferred<Unit>()
        val opened = AtomicInteger()
        val model = show(usb) {
            opened.incrementAndGet()
            canOpen.await()
            usb
        }

        button().performScrollTo().performClick()
        button().assertIsNotEnabled()
        turnButton().assertIsNotEnabled()
        compose.onNodeWithText("Читаем углы DJI…").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            model.readOnce()
            model.turnOnce()
        }
        canOpen.complete(Unit)

        val angles = String.format(Locale.getDefault(), "yaw %.1f° · pitch %.1f° · roll %.1f°", -179.7, -89.5, 12.3)
        expect(angles)
        assertEquals(1, opened.get())
        usb.assertExchange()
    }

    @Test fun turnsOnceAndShowsMeasuredYawAcrossWrap() {
        val usb = turnUsb(after = movedYawReply)
        val canOpen = CompletableDeferred<Unit>()
        val opened = AtomicInteger()
        val model = show(usb) {
            opened.incrementAndGet()
            canOpen.await()
            usb
        }

        turnButton().performScrollTo().performClick()
        turnButton().assertIsNotEnabled()
        button().assertIsNotEnabled()
        compose.onNodeWithText("Выполняем один поворот DJI…").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            model.turnOnce()
            model.readOnce()
        }
        canOpen.complete(Unit)

        expectTurn("Принята", String.format(Locale.getDefault(), "%+.1f°", 2.7))
        expectTransmission("Подтверждена")
        assertEquals(1, opened.get())
        usb.assertWrites(request + yawCommand + afterRequest)
    }

    @Test fun manualTurnInModeBRetainsFramingAfterLiveBoxClears() {
        val fixture = TurnFramingInstrumentedTest.Fixture()
        val usb = turnUsb(after = movedYawReply)
        val frames = DiagnosticFrames()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        usb.advanceClock = { duration ->
            var remaining = duration
            while (remaining > 0) {
                val interval = minOf(remaining, 100_000_000L)
                fixture.tick(interval)
                fixture.publish()
                remaining -= interval
            }
        }
        val model = DjiAttitudeViewModel(app, { WeActConnection(usb) { error("Unexpected reconnect") } },
            nowNs = { fixture.now }, initialSequence = 0x1234)
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { DjiAttitudePanel(model, fixture.controller, frames) } } }
        try {
            compose.runOnIdle { fixture.tick(); fixture.publish() }
            turnButton().performScrollTo().performClick()
            compose.runOnIdle { fixture.center = 85.0 }
            compose.waitUntil(8_000) {
                compose.runOnIdle { fixture.tick(); fixture.publish() }
                model.ui.value.turn?.yawDelta != null
            }
            try { compose.waitUntil(5_000) {
                compose.runOnIdle {
                    fixture.tick()
                    fixture.center = 85.0
                    fixture.publish()
                }
                model.ui.value.framing?.after != null
            } } catch (error: AssertionError) { throw AssertionError("ui=${model.ui.value} live=${fixture.controller.state.value.tracking}", error) }
            compose.runOnIdle { fixture.controller.configure(false, .5f) }
            assertEquals(25.0, model.ui.value.framing!!.before!!, .01)
            assertEquals(35.0, model.ui.value.framing!!.after!!, .01)
            assertEquals(2.7, model.ui.value.framing!!.yaw!!, .01)
            compose.onNodeWithText(String.format(Locale.getDefault(), "X до: %+.2f%% · X после: %+.2f%%", 25.0, 35.0)).assertExists()
            usb.assertWrites(request + yawCommand + afterRequest)
        } finally {
            compose.runOnIdle { fixture.controller.close() }
        }
    }

    @Test fun closingPanelRejectsLateBaselineAndKeepsButtonsBusyThroughUsbClose() {
        val reply = HeldReply(request.last(), yawBeforeReply)
        val finishClose = CountDownLatch(1)
        val usb = FakeWeAct(heldReply = reply, finishClose = finishClose)
        val opened = AtomicInteger()
        show(usb) {
            if (opened.incrementAndGet() != 1) {
                assertEquals(1, usb.closed)
                throw WeActUsbException(WeActUsbIssue.ABSENT)
            }
            usb
        }

        turnButton().performScrollTo().performClick()
        try {
            reply.awaitReading()
            closePanel()
            reply.release.countDown()
            assertTrue("USB cleanup did not start", usb.closing.await(5, TimeUnit.SECONDS))
            reopenPanel()
            turnButton().assertIsNotEnabled()
            button().assertIsNotEnabled()
            compose.onNodeWithText("Завершаем обмен с DJI…").performScrollTo().assertIsDisplayed()
        } finally {
            reply.release.countDown()
            finishClose.countDown()
        }

        expectTurn("Не отправлена")
        expectTransmission("Не начата")
        compose.onNodeWithText("Попытка поворота отменена").performScrollTo().assertIsDisplayed()
        assertEquals(0L, reply.returned.count)
        usb.assertWrites(request, closeCan = false)
        assertEquals(1, opened.get())

        turnButton().performScrollTo().performClick()
        expect("Адаптер WeAct не найден", firmware = false)
        assertEquals(2, opened.get())
    }

    @Test fun closingPanelRejectsPortReturnedAfterUsbPermission() {
        val usb = FakeWeAct()
        val permission = CompletableDeferred<Continuation<SerialIo>>()
        show(usb) { suspendCoroutine { permission.complete(it) } }
        turnButton().performScrollTo().performClick()
        val grant = runBlocking { withTimeout(5_000) { permission.await() } }
        try {
            closePanel()
        } finally {
            grant.resume(usb)
        }
        reopenPanel()

        expectTurn("Не отправлена", firmware = false)
        expectTransmission("Не начата")
        compose.onNodeWithText("Попытка поворота отменена").performScrollTo().assertIsDisplayed()
        assertEquals(emptyList<String>(), usb.writes)
        assertEquals(1, usb.closed)
    }

    @Test fun closingPanelAfterTransmissionKeepsUnconfirmedDjiStatus() {
        val reply = HeldReply(yawCommand.last())
        val usb = turnUsb(heldReply = reply)
        show(usb)
        turnButton().performScrollTo().performClick()
        reply.awaitReading()
        closePanel()
        reopenPanel()

        expectTurn("Подтверждение не получено")
        expectTransmission("Подтверждена")
        compose.onNodeWithText("Попытка поворота отменена").performScrollTo().assertIsDisplayed()
        usb.assertWrites(request + yawCommand, closeCan = false)
    }

    @Test fun closingPanelAfterPositionAckKeepsAcceptanceAndNoMeasurement() {
        val reply = HeldReply(afterRequest.last())
        val usb = turnUsb(heldReply = reply)
        show(usb)
        turnButton().performScrollTo().performClick()
        reply.awaitReading()
        closePanel()
        reopenPanel()

        expectTurn("Принята")
        expectTransmission("Подтверждена")
        compose.onNodeWithText("Попытка поворота отменена").performScrollTo().assertIsDisplayed()
        usb.assertWrites(request + yawCommand + afterRequest, closeCan = false)
    }

    @Test fun showsAcceptedCommandWithZeroMeasuredMovement() {
        val usb = turnUsb(after = unchangedYawReply)
        show(usb)
        turnButton().performScrollTo().performClick()

        expectTurn("Принята", String.format(Locale.getDefault(), "%.1f°", 0.0))
        usb.assertWrites(request + yawCommand + afterRequest)
    }

    @Test fun stopsOnPositionTimeoutWithoutReadingAgainOrRepeatingTheCommand() {
        val usb = turnUsb(ack = null)
        show(usb)
        turnButton().performScrollTo().performClick()

        expectTurn("Подтверждение не получено")
        compose.onNodeWithText("DJI не подтвердил команду за 2 с").performScrollTo().assertIsDisplayed()
        usb.assertWrites(request + yawCommand)
        assertEquals(2_000_000_000L, usb.nowNs)
    }

    @Test fun baselineTimeoutStopsBeforeAnyPositionCommand() {
        val usb = FakeWeAct()
        show(usb)
        turnButton().performScrollTo().performClick()

        expectTurn("Не отправлена")
        compose.onNodeWithText("Исходный угол: DJI не ответил").performScrollTo().assertIsDisplayed()
        usb.assertExchange()
    }

    @Test fun postMovementReadTimeoutKeepsTheConfirmation() {
        val usb = turnUsb()
        show(usb)
        turnButton().performScrollTo().performClick()

        expectTurn("Принята")
        compose.onNodeWithText("Угол после поворота: DJI не ответил").performScrollTo().assertIsDisplayed()
        usb.assertWrites(request + yawCommand + afterRequest)
    }

    @Test fun manualTurnStopsAfterMissingCanAck() {
        val usb = turnUsb(
            missingCanAcks = setOf(afterRequest[1]),
            moreReplies = mapOf(retryRequest.last() to unchangedYawReply + retryYawReply),
        )
        show(usb)
        turnButton().performScrollTo().performClick()

        expectTurn("Принята")
        usb.assertWrites(request + yawCommand + afterRequest.take(2))
    }

    @Test fun manualTurnStopsAfterMalformedSlcanFrame() {
        val usb = turnUsb(moreReplies = mapOf(
            afterRequest.last() to "t2228AA\r",
            retryRequest.last() to retryYawReply,
        ))
        show(usb)
        turnButton().performScrollTo().performClick()

        expectTurn("Принята")
        usb.assertWrites(request + yawCommand + afterRequest, closeCan = false)
    }

    @Test fun originalWeActReturnsWithNewDeviceNameAndFreshSequence() {
        val original = turnUsb(detachOn = afterRequest[1])
        val reconnected = FakeWeAct(additionalReplies = mapOf(retryRequest.last() to unchangedYawReply + retryYawReply))
        val other = FakeWeAct()
        val originalDevice = FakeUsbDevice("001", "original", original)
        val otherDevice = FakeUsbDevice("002", "other", other)
        val returnedDevice = FakeUsbDevice("003", "original", reconnected)
        val attached = AtomicBoolean()
        val missing = CountDownLatch(1)
        val usb = WeActUsb {
            when {
                original.closed == 0 -> listOf(originalDevice, otherDevice)
                attached.get() -> listOf(otherDevice, returnedDevice)
                else -> listOf(otherDevice).also { missing.countDown() }
            }
        }
        showConnection(original, open = usb::open)
        turnButton().performScrollTo().performClick()

        expectReconnect()
        assertTrue("WeAct absence was not observed", missing.await(5, TimeUnit.SECONDS))
        attached.set(true)

        expectTurn("Принята", String.format(Locale.getDefault(), "%+.1f°", 2.7))
        expectTransmission("Подтверждена")
        original.assertWrites(request + yawCommand + afterRequest.take(2))
        reconnected.assertWrites(retryRequest)
        otherDevice.assertUnused()
    }

    @Test fun fastReconnectWithoutSerialSendsOnlyOneMovementCommand() {
        val original = turnUsb(detachOn = afterRequest[1])
        val reconnected = FakeWeAct(additionalReplies = mapOf(retryRequest.last() to retryYawReply))
        val originalDevice = FakeUsbDevice("001", null, original)
        val returnedDevice = FakeUsbDevice("004", null, reconnected)
        val usb = WeActUsb {
            listOf(if (original.closed == 0) originalDevice else returnedDevice)
        }
        showConnection(original, open = usb::open)
        turnButton().performScrollTo().performClick()

        expectTurn("Принята", String.format(Locale.getDefault(), "%+.1f°", 2.7))
        original.assertWrites(request + yawCommand + afterRequest.take(2))
        reconnected.assertWrites(retryRequest)
    }

    @Test fun waitsForOriginalWhileAnotherWeActStaysConnected() {
        val original = turnUsb(detachOn = afterRequest[1])
        val originalDevice = FakeUsbDevice("001", "original", original)
        val otherDevice = FakeUsbDevice("002", "other", FakeWeAct())
        val usb = WeActUsb {
            if (original.closed == 0) listOf(originalDevice, otherDevice) else listOf(otherDevice)
        }
        showConnection(original, reconnectTimeoutMs = 1_500, open = usb::open)
        turnButton().performScrollTo().performClick()

        expectReconnect()
        expectTurn("Принята")
        compose.onNodeWithText("Истекло время ожидания исходного WeAct").performScrollTo().assertIsDisplayed()
        original.assertWrites(request + yawCommand + afterRequest.take(2))
        otherDevice.assertUnused()
    }

    @Test fun indistinguishableAdaptersKeepAcceptanceWithoutMeasurement() {
        val original = turnUsb(detachOn = afterRequest[1])
        val originalDevice = FakeUsbDevice("001", null, original)
        val otherDevice = FakeUsbDevice("002", null, FakeWeAct())
        val usb = WeActUsb {
            if (original.closed == 0) listOf(originalDevice, otherDevice) else listOf(otherDevice)
        }
        showConnection(original, open = usb::open)
        turnButton().performScrollTo().performClick()

        expectTurn("Принята")
        compose.onNodeWithText("Не удалось однозначно определить исходный WeAct").performScrollTo().assertIsDisplayed()
        original.assertWrites(request + yawCommand + afterRequest.take(2))
        otherDevice.assertUnused()
    }

    @Test fun timeoutAfterReconnectKeepsTheConfirmationAndClosesBothPorts() {
        val original = turnUsb(detachOn = afterRequest[1])
        val reconnected = FakeWeAct()
        showReconnecting(original) { reconnected }
        turnButton().performScrollTo().performClick()

        expectTurn("Принята")
        compose.onNodeWithText("Угол после поворота: DJI не ответил").performScrollTo().assertIsDisplayed()
        original.assertWrites(request + yawCommand + afterRequest.take(2))
        reconnected.assertWrites(retryRequest)
        assertEquals(2_000_000_000L, reconnected.nowNs)
    }

    @Test fun permissionCanCompleteAfterReconnectDeadlineAndReadsOnlyOnce() {
        val original = turnUsb(detachOn = afterRequest[1])
        val returned = FakeWeAct(additionalReplies = mapOf(retryRequest.last() to retryYawReply))
        val grant = CompletableDeferred<Unit>()
        showReconnecting(original) {
            notifyUsbPermissionRequest(true)
            try { grant.await() } finally { notifyUsbPermissionRequest(false) }
            returned
        }
        turnButton().performScrollTo().performClick()
        val prompt = "Подтвердите доступ к WeAct в Android"
        compose.waitUntil(5_000) { compose.onAllNodesWithText(prompt).fetchSemanticsNodes().isNotEmpty() }
        SystemClock.sleep(10_500)
        compose.onNodeWithText(prompt).performScrollTo().assertIsDisplayed()
        grant.complete(Unit)
        expectTurn("Принята", String.format(Locale.getDefault(), "%+.1f°", 2.7))
        original.assertWrites(request + yawCommand + afterRequest.take(2))
        returned.assertWrites(retryRequest)
    }

    @Test fun deniedReconnectPermissionShowsDenial() = permissionFailure(WeActUsbIssue.ACCESS_DENIED,
        "Доступ к WeAct не предоставлен")

    @Test fun timedOutReconnectPermissionShowsPermissionTimeout() = permissionFailure(WeActUsbIssue.PERMISSION_TIMEOUT,
        "Истекло время ожидания USB-разрешения WeAct")

    private fun permissionFailure(issue: WeActUsbIssue, expected: String) {
        val original = turnUsb(detachOn = afterRequest[1])
        val response = CompletableDeferred<Unit>()
        showReconnecting(original) {
            notifyUsbPermissionRequest(true)
            try { response.await() } finally { notifyUsbPermissionRequest(false) }
            throw WeActUsbException(issue)
        }
        turnButton().performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Подтвердите доступ к WeAct в Android").fetchSemanticsNodes().isNotEmpty() }
        response.complete(Unit)
        expect(expected)
        original.assertWrites(request + yawCommand + afterRequest.take(2))
    }

    @Test fun cancellingDuringReconnectPermissionClosesOperation() {
        val original = turnUsb(detachOn = afterRequest[1])
        val released = CompletableDeferred<Unit>()
        showReconnecting(original) {
            notifyUsbPermissionRequest(true)
            try { CompletableDeferred<Unit>().await() } finally { released.complete(Unit) }
            error("cancelled")
        }
        turnButton().performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Подтвердите доступ к WeAct в Android").fetchSemanticsNodes().isNotEmpty() }
        closePanel()
        runBlocking { withTimeout(5_000) { released.await() } }
        reopenPanel()
        expect("Попытка поворота отменена")
        original.assertWrites(request + yawCommand + afterRequest.take(2))
    }

    @Test fun closingPanelWhileWaitingDiscardsLateReconnectedPort() {
        val original = turnUsb(detachOn = afterRequest[1])
        val reconnected = FakeWeAct()
        val permission = CompletableDeferred<Continuation<SerialIo>>()
        val openings = AtomicInteger()
        showReconnecting(original) {
            openings.incrementAndGet()
            suspendCoroutine { permission.complete(it) }
        }
        turnButton().performScrollTo().performClick()
        val grant = runBlocking { withTimeout(5_000) { permission.await() } }
        try {
            expectReconnect()
            closePanel()
        } finally {
            grant.resume(reconnected)
        }
        reopenPanel()

        expectTurn("Принята")
        expectTransmission("Подтверждена")
        compose.onNodeWithText("Попытка поворота отменена").performScrollTo().assertIsDisplayed()
        original.assertWrites(request + yawCommand + afterRequest.take(2))
        assertEquals(1, openings.get())
        assertEquals(emptyList<String>(), reconnected.writes)
        assertEquals(1, reconnected.closed)
    }

    @Test fun rejectedPositionCommandStopsBeforeMeasuringAgain() {
        val usb = turnUsb(ack = positionRejected)
        show(usb)
        turnButton().performScrollTo().performClick()

        expectTurn("Отклонена (код 2)")
        usb.assertWrites(request + yawCommand)
    }

    @Test fun showsFirmwareWhenDjiTimesOut() {
        val usb = FakeWeAct()
        show(usb)
        button().performScrollTo().performClick()
        expect("DJI не ответил")
        compose.onNodeWithText("WeAct не подтвердил передачу CAN").assertDoesNotExist()
        usb.assertExchange()
        assertEquals(2_000_000_000L, usb.nowNs)
    }

    @Test fun showsFirmwareWhenWeActRejectsUnacknowledgedCanTransmission() {
        assertUnconfirmedCanTransmission("\u0007")
    }

    @Test fun showsFirmwareWhenWeActDoesNotAcknowledgeCanTransmission() {
        assertUnconfirmedCanTransmission(null)
    }

    private fun assertUnconfirmedCanTransmission(canAck: String?) {
        val usb = FakeWeAct(firstCanAck = canAck)
        show(usb)
        button().performScrollTo().performClick()
        expect(if (canAck == null) "Тайм-аут подтверждения передачи CAN от WeAct" else "WeAct отклонил передачу CAN")
        compose.onNodeWithText("DJI не ответил").assertDoesNotExist()
        assertEquals(setupCommands + request.first(), usb.writes)
        assertEquals(1, usb.closed)
    }

    @Test fun cancelledReadClosesUsbWithoutResending() {
        assertCancelledReadClosesCanAndUsb(acknowledgeClose = true)
    }

    @Test fun cancelledReadDoesNotWaitForCanClose() {
        assertCancelledReadClosesCanAndUsb(acknowledgeClose = false)
    }

    private fun assertCancelledReadClosesCanAndUsb(acknowledgeClose: Boolean) {
        val reply = HeldReply(request.last())
        val usb = FakeWeAct(heldReply = reply, acknowledgeClose = acknowledgeClose)
        val scope = show(usb).viewModelScope
        button().performScrollTo().performClick()
        try {
            reply.awaitReading()
        } finally {
            compose.runOnIdle { scope.cancel() }
        }
        runBlocking { withTimeout(5_000) { scope.coroutineContext.job.join() } }
        usb.assertWrites(request, closeCan = false)
        assertEquals(0L, usb.nowNs)
    }

    @Test fun reportsBadCrcAndClosesUsb() {
        val usb = FakeWeAct(validReply.replace("t2222F589", "t2222F588"))
        show(usb)
        button().performScrollTo().performClick()
        expect("Некорректный ответ DJI (FRAME_CRC)")
        usb.assertExchange()
    }

    @Test fun closesUsbEvenWhenCanOpenAndItsCleanupFail() {
        val usb = FakeWeAct(failOn = { command, writes -> command == "O" || (command == "C" && "O" in writes) })
        show(usb)
        button().performScrollTo().performClick()
        expect("Ошибка обмена через WeAct")
        assertEquals(setupCommands, usb.writes)
        assertEquals(1, usb.closed)
    }

    @Test fun reportsDetachDuringCanAndClosesUsb() {
        val usb = FakeWeAct(detachOn = request.first())
        show(usb)
        button().performScrollTo().performClick()
        expect("Адаптер WeAct отключён")
        assertEquals(setupCommands + request.first(), usb.writes)
        assertEquals(1, usb.closed)
    }

    @Test fun reportsMissingAdapter() {
        show { throw WeActUsbException(WeActUsbIssue.ABSENT) }
        button().performScrollTo().performClick()
        expect("Адаптер WeAct не найден", firmware = false)
    }

    @Test fun reportsDeniedPermission() {
        show { throw WeActUsbException(WeActUsbIssue.ACCESS_DENIED) }
        button().performScrollTo().performClick()
        expect("Доступ к WeAct не предоставлен", firmware = false)
    }

    @Test fun permissionPauseResumesOnFreshCameraFrameWithoutSecondTap() {
        val usb = centerUsb()
        val grant = CompletableDeferred<Unit>()
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, {
                notifyUsbPermissionRequest(true)
                try { grant.await() } finally { notifyUsbPermissionRequest(false) }
                WeActConnection(usb) { error("Unexpected reconnect") }
            }, initialSequence = 0x1234)
            val owner = object : LifecycleOwner {
                val registry = LifecycleRegistry(this)
                override val lifecycle: Lifecycle get() = registry
            }
            compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
            compose.setContent { CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                    PhysicalCenteringControls(controller, yoloReady = true, model = model)
                    PhysicalCenteringReadings(model)
                } }
            } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.detail == "Подтвердите доступ к WeAct в Android" }
            compose.runOnIdle {
                owner.registry.currentState = Lifecycle.State.STARTED
                controller.configure(false, 0.5f, "activity_paused")
                controller.syncCameraPreview(false, 0.5f)
                controller.syncCameraPreview(false, 0.5f)
            }
            assertTrue(model.centering.value.running)
            grant.complete(Unit)
            compose.waitUntil(8_000) { usb.writes.contains("O") }
            assertTrue(model.centering.value.running)
            assertTrue(!model.centering.value.ready)
            assertEquals(setupCommands, usb.writes)
            compose.runOnIdle {
                owner.registry.currentState = Lifecycle.State.RESUMED
                controller.newSource()
                controller.configure(true, 0.5f)
                publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            }
            compose.waitUntil(8_000) { model.centering.value.ready }
            assertEquals(setupCommands, usb.writes)
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            compose.waitUntil(8_000) { model.centering.value.completedSteps == 1 }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            expectCenteringStop(model, CenteringStop.STOPPED)
            usb.assertWrites(request + centerCommand + afterRequest + settledRequest)
        }
    }

    @Test fun detectionStopDuringPausedPreviewRejectsLateUsbPermission() {
        val usb = centerUsb()
        val permission = CompletableDeferred<Continuation<WeActConnection>>()
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, {
                notifyUsbPermissionRequest(true)
                try { suspendCoroutine { permission.complete(it) } } finally { notifyUsbPermissionRequest(false) }
            })
            compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(controller, true, model) } } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            val response = runBlocking { withTimeout(5_000) { permission.await() } }
            compose.runOnIdle {
                controller.configure(false, 0.5f, "activity_paused")
                controller.syncCameraPreview(false, 0.5f)
                controller.configure(false, 0.5f)
            }
            response.resume(WeActConnection(usb) { error("Unexpected reconnect") })
            expectCenteringStop(model, CenteringStop.SOURCE_CHANGED)
            compose.runOnIdle {
                controller.newSource()
                controller.configure(true, 0.5f)
                publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            }
            assertTrue(!model.centering.value.running)
            assertTrue(!model.centering.value.ready)
            assertEquals(0, usb.writes.count { it.startsWith("t223") })
            assertEquals(1, usb.closed)
        }
    }

    @Test fun lateUsbPermissionAfterStopCannotStartFollow() {
        val usb = centerUsb()
        val permission = CompletableDeferred<Continuation<WeActConnection>>()
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, {
                notifyUsbPermissionRequest(true)
                try { suspendCoroutine { permission.complete(it) } } finally { notifyUsbPermissionRequest(false) }
            })
            compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(controller, true, model) } } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            val response = runBlocking { withTimeout(5_000) { permission.await() } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            response.resume(WeActConnection(usb) { error("Unexpected reconnect") })
            expectCenteringStop(model, CenteringStop.STOPPED)
            assertTrue(!model.centering.value.ready)
            assertEquals(0, usb.writes.count { it.startsWith("t223") })
            assertEquals(1, usb.closed)
        }
    }

    @Test fun deniedUsbPermissionEndsPendingFollowWithReason() {
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, { throw WeActUsbException(WeActUsbIssue.ACCESS_DENIED) })
            compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                PhysicalCenteringControls(controller, true, model)
                PhysicalCenteringReadings(model)
            } } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            expectCenteringStop(model, CenteringStop.ERROR)
            compose.onNodeWithText("Доступ к WeAct не предоставлен").performScrollTo().assertIsDisplayed()
            assertTrue(!model.centering.value.ready)
        }
    }

    @Test fun stoppingDetectionOrChangingSourceCancelsPendingPermission() {
        for (event in listOf("detection_stop", "camera_source_changed")) {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val pending = CompletableDeferred<Unit>()
            centeringController().use { controller ->
                val model = DjiAttitudeViewModel(app, {
                    notifyUsbPermissionRequest(true)
                    try { pending.await() } finally { notifyUsbPermissionRequest(false) }
                    error("Cancelled permission must not open")
                })
                compose.runOnIdle { model.startCentering(controller) }
                compose.waitUntil(8_000) { model.centering.value.detail != null }
                compose.runOnIdle {
                    controller.configure(false, 0.5f, "activity_paused")
                    controller.configure(false, 0.5f, event)
                }
                expectCenteringStop(model, CenteringStop.SOURCE_CHANGED)
                pending.complete(Unit)
                assertTrue(!model.centering.value.ready)
            }
        }
    }

    @Test fun continuousFollowWithClosedDiagnosticsAndUsbPermission() {
        val usb = centerUsb(moreReplies = secondStepReplies)
        val grant = CompletableDeferred<Unit>()
        val opened = AtomicInteger()
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, {
                opened.incrementAndGet()
                notifyUsbPermissionRequest(true)
                try { grant.await() } finally { notifyUsbPermissionRequest(false) }
                WeActConnection(usb) { error("Unexpected reconnect") }
            }, initialSequence = 0x1234)
            compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                PhysicalCenteringControls(controller, yoloReady = true, model = model)
                PhysicalCenteringReadings(model)
            } } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.detail == "Подтвердите доступ к WeAct в Android" }
            assertEquals(0, usb.writes.size)
            grant.complete(Unit)
            compose.waitUntil(8_000) { model.centering.value.ready }
            fun frame(x: Float?) = publishCenteringFrame(controller, x, SystemClock.elapsedRealtimeNanos())
            frame(0.5f)
            compose.waitUntil(8_000) { model.centering.value.hold == CenteringStop.CENTERED }
            compose.onNodeWithText("DJI · По горизонтали в центре · ожидание кадра · шагов: 0").performScrollTo().assertIsDisplayed()
            assertEquals(setupCommands, usb.writes)
            frame(0.78f)
            compose.waitUntil(8_000) { model.centering.value.completedSteps == 1 }
            assertEquals(setupCommands + request + centerCommand + afterRequest + settledRequest, usb.writes)
            frame(0.5f)
            compose.waitUntil(8_000) { model.centering.value.hold == CenteringStop.CENTERED }
            assertEquals(0, model.centering.value.completedSteps)
            frame(null)
            expectCenteringStop(model, CenteringStop.TARGET_LOST)
            compose.onNodeWithText("DJI · Цель потеряна · шагов: 0").performScrollTo().assertIsDisplayed()
            compose.waitUntil(8_000) { usb.closed == 1 }
            assertEquals(setupCommands + request + centerCommand + afterRequest + settledRequest + "C", usb.writes)
            frame(0.78f)
            assertEquals(setupCommands + request + centerCommand + afterRequest + settledRequest + "C", usb.writes)
            usb.assertWrites(request + centerCommand + afterRequest + settledRequest)
            assertEquals(1, opened.get())
        }
    }

    @Test fun baselineDetachWaitsForSameWeActAndFreshFrameBeforeOneCommand() {
        val devices = AtomicReference<List<WeActUsbDevice>>(emptyList())
        val first = FakeWeAct(yawBeforeReply, failOn = { command, _ ->
            if (command == request.first()) { devices.set(emptyList()); throw WeActUsbException(WeActUsbIssue.DETACHED) }
            false
        })
        val returned = centerUsb(moreReplies = secondStepReplies)
        val originalDevice = FakeUsbDevice("001", "same", first)
        val returnedDevice = FakeUsbDevice("009", "same", returned)
        devices.set(listOf(originalDevice))
        val usb = WeActUsb { devices.get() }
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, { error("Unexpected eager open") }, initialSequence = 0x1234,
                prepareWeAct = usb::prepare)
            compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                PhysicalCenteringControls(controller, true, model)
                PhysicalCenteringReadings(model)
            } } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            assertEquals(0, originalDevice.openCount)
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            compose.waitUntil(8_000) { first.closed == 1 }
            devices.set(listOf(returnedDevice))
            compose.waitUntil(8_000) { returned.closed == 1 && model.centering.value.detail == null }
            assertEquals(1, returnedDevice.openCount)
            assertTrue(returned.writes.isEmpty())
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            compose.waitUntil(8_000) { model.centering.value.completedSteps == 1 && returned.closed == 2 }
            assertEquals(setupCommands + secondStepRequests + "C", returned.writes)
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            expectCenteringStop(model, CenteringStop.STOPPED)
            assertEquals(setupCommands + secondStepRequests + "C", returned.writes)
            assertEquals(2, returned.closed)
        }
    }

    @Test fun reconnectPermissionPauseWaitsForResumedCameraAndFreshExposure() {
        val devices = AtomicReference<List<WeActUsbDevice>>(emptyList())
        val first = FakeWeAct(yawBeforeReply, failOn = { command, _ ->
            if (command == request.first()) { devices.set(emptyList()); throw WeActUsbException(WeActUsbIssue.DETACHED) }
            false
        })
        val returned = centerUsb(moreReplies = secondStepReplies)
        val original = FakeUsbDevice("001", "same", first)
        val delegate = FakeUsbDevice("009", "same", returned)
        val grant = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<Unit>()
        val later = object : WeActUsbDevice by delegate {
            override suspend fun ensurePermission() {
                notifyUsbPermissionRequest(true)
                try { pending.complete(Unit); grant.await(); delegate.ensurePermission() }
                finally { notifyUsbPermissionRequest(false) }
            }
        }
        devices.set(listOf(original))
        val usb = WeActUsb { devices.get() }
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, { error("Unexpected eager open") }, initialSequence = 0x1234,
                prepareWeAct = usb::prepare)
            val owner = object : LifecycleOwner {
                val registry = LifecycleRegistry(this)
                override val lifecycle: Lifecycle get() = registry
            }
            compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
            compose.setContent { CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(controller, true, model) } }
            } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            compose.waitUntil(8_000) { first.closed == 1 }
            devices.set(listOf(later))
            runBlocking { withTimeout(5_000) { pending.await() } }
            compose.runOnIdle {
                owner.registry.currentState = Lifecycle.State.STARTED
                controller.configure(false, 0.5f, "activity_paused")
                controller.syncCameraPreview(false, 0.5f)
            }
            grant.complete(Unit)
            compose.waitUntil(8_000) { returned.closed == 1 }
            assertTrue(model.centering.value.running)
            assertTrue(returned.writes.isEmpty())
            compose.runOnIdle {
                owner.registry.currentState = Lifecycle.State.RESUMED
                controller.newSource()
                controller.configure(true, 0.5f)
            }
            publishCenteringFrame(controller, 0.5f, SystemClock.elapsedRealtimeNanos())
            compose.waitUntil(8_000) { model.centering.value.ready }
            assertTrue(returned.writes.isEmpty())
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            compose.waitUntil(8_000) { model.centering.value.completedSteps == 1 }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            expectCenteringStop(model, CenteringStop.STOPPED)
            assertEquals(1, returned.writes.count { it == centerCommand.first() })
        }
    }

    @Test fun secondAbsenceWaitsForOriginalAdapterAndFreshFrame() = secondAbsence("return")
    @Test fun secondAbsenceTimesOut() = secondAbsence("timeout")
    @Test fun secondAbsenceStopIgnoresLateReturn() = secondAbsence("stop")

    private fun secondAbsence(outcome: String) {
        val devices = AtomicReference<List<WeActUsbDevice>>(emptyList())
        val first = FakeWeAct(yawBeforeReply, failOn = { command, _ ->
            if (command == request.first()) { devices.set(emptyList()); throw WeActUsbException(WeActUsbIssue.DETACHED) }
            false
        })
        val returned = centerUsb()
        val original = FakeUsbDevice("001", "same", first)
        val later = FakeUsbDevice("009", "same", returned)
        devices.set(listOf(original))
        val usb = WeActUsb { devices.get() }
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, { error("Unexpected eager open") }, initialSequence = 0x1226,
                reconnectTimeoutMs = if (outcome == "timeout") 400 else 5_000, prepareWeAct = usb::prepare)
            compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                PhysicalCenteringControls(controller, true, model)
                PhysicalCenteringReadings(model)
            } } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            compose.waitUntil(8_000) { first.closed == 1 }
            devices.set(listOf(later))
            compose.waitUntil(8_000) { returned.closed == 1 && model.centering.value.detail == null }
            devices.set(emptyList())
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            compose.waitUntil(8_000) { model.centering.value.detail == "Ожидаем подключения WeAct…" }
            assertTrue(returned.writes.isEmpty())
            when (outcome) {
                "timeout" -> {
                    expectCenteringStop(model, CenteringStop.ERROR)
                    assertEquals("Истекло время ожидания исходного WeAct", model.centering.value.detail)
                }
                "stop" -> {
                    compose.onNodeWithText("Ожидаем подключения WeAct…").performScrollTo().assertIsDisplayed()
                    compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
                    expectCenteringStop(model, CenteringStop.STOPPED)
                    assertEquals(null, model.centering.value.detail)
                    compose.onNodeWithText("Ожидаем подключения WeAct…").assertDoesNotExist()
                    devices.set(listOf(later))
                    publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
                    compose.waitForIdle()
                    assertEquals(CenteringStop.STOPPED, model.centering.value.reason)
                    assertTrue(!model.centering.value.running)
                    assertEquals(null, model.centering.value.detail)
                    compose.onNodeWithText("Ожидаем подключения WeAct…").assertDoesNotExist()
                    assertEquals(1, later.openCount)
                    assertTrue(returned.writes.isEmpty())
                }
                else -> {
                    devices.set(listOf(later))
                    compose.waitUntil(8_000) { returned.closed == 2 && model.centering.value.detail == null }
                    assertTrue(returned.writes.isEmpty())
                    publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
                    compose.waitUntil(8_000) { model.centering.value.completedSteps == 1 }
                    compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
                    expectCenteringStop(model, CenteringStop.STOPPED)
                    assertEquals(1, returned.writes.count { it == centerCommand.first() })
                }
            }
        }
    }

    @Test fun baselineDetachStopRejectsLateAdapterReturn() {
        val devices = AtomicReference<List<WeActUsbDevice>>(emptyList())
        val first = FakeWeAct(yawBeforeReply, failOn = { command, _ ->
            if (command == request.first()) { devices.set(emptyList()); throw WeActUsbException(WeActUsbIssue.DETACHED) }
            false
        })
        val returned = centerUsb()
        val original = FakeUsbDevice("001", "same", first)
        val later = FakeUsbDevice("009", "same", returned)
        devices.set(listOf(original))
        val usb = WeActUsb { devices.get() }
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, { error("Unexpected eager open") }, initialSequence = 0x1234,
                prepareWeAct = usb::prepare)
            compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(controller, true, model) } } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            compose.waitUntil(8_000) { first.closed == 1 }
            devices.set(emptyList())
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            expectCenteringStop(model, CenteringStop.STOPPED)
            devices.set(listOf(later))
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            assertEquals(0, later.openCount)
            assertTrue(returned.writes.isEmpty())
        }
    }

    @Test fun baselineDetachTimesOutWaitingForWeAct() {
        val devices = AtomicReference<List<WeActUsbDevice>>(emptyList())
        val first = FakeWeAct(yawBeforeReply, failOn = { command, _ ->
            if (command == request.first()) { devices.set(emptyList()); throw WeActUsbException(WeActUsbIssue.DETACHED) }
            false
        })
        val original = FakeUsbDevice("001", "same", first)
        devices.set(listOf(original))
        val usb = WeActUsb { devices.get() }
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, { error("Unexpected eager open") }, initialSequence = 0x1234,
                reconnectTimeoutMs = 400, prepareWeAct = usb::prepare)
            compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(controller, true, model) } } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            expectCenteringStop(model, CenteringStop.ERROR)
            assertEquals("Истекло время ожидания исходного WeAct", model.centering.value.detail)
            assertEquals(1, original.openCount)
            assertEquals(1, first.closed)
            assertEquals(0, first.writes.count { it == centerCommand.first() })
        }
    }

    @Test fun detachDuringPositionTransmissionNeverRetriesCommand() {
        val first = centerUsb(detachOn = centerCommand.first())
        val original = FakeUsbDevice("001", "same", first)
        val usb = WeActUsb { listOf(original) }
        centeringController().use { controller ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val model = DjiAttitudeViewModel(app, { error("Unexpected eager open") }, initialSequence = 0x1234,
                prepareWeAct = usb::prepare)
            compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PhysicalCenteringControls(controller, true, model) } } }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            compose.waitUntil(8_000) { model.centering.value.ready }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            expectCenteringStop(model, CenteringStop.ERROR)
            assertEquals(1, first.writes.count { it == centerCommand.first() })
            assertEquals(1, original.openCount)
        }
    }

    @Test fun centeringWaitsForSettledYawThenUsesOnlyNewExposures() {
        val usb = centerUsb(moreReplies = secondStepReplies)
        val opened = AtomicInteger()
        centeringController().use { controller ->
            val model = showCentering(controller) {
                opened.incrementAndGet()
                WeActConnection(usb) { error("Unexpected reconnect") }
            }
            val earlyExposure = SystemClock.elapsedRealtimeNanos()
            publishCenteringFrame(controller, 0.78f, earlyExposure)
            button().assertIsNotEnabled()
            turnButton().assertIsNotEnabled()
            compose.runOnIdle { model.readOnce(); model.turnOnce() }
            compose.waitUntil(8_000) { model.centering.value.completedSteps == 1 }
            assertEquals("Принята", model.centering.value.steps.single().command.confirmation)
            assertEquals(-177.5, checkNotNull(model.centering.value.steps.single().settled), 0.0)

            publishCenteringFrame(controller, 0.22f, earlyExposure + 1)
            publishCenteringFrame(controller, 0.70f, SystemClock.elapsedRealtimeNanos())
            compose.waitUntil(8_000) { model.centering.value.completedSteps == 2 }
            assertEquals(-174.7, checkNotNull(model.centering.value.steps.last().settled), 0.0)

            publishCenteringFrame(controller, 0.5f, SystemClock.elapsedRealtimeNanos())
            compose.waitUntil(8_000) { model.centering.value.hold == CenteringStop.CENTERED }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            expectCenteringStop(model, CenteringStop.STOPPED)
            usb.assertWrites(request + centerCommand + afterRequest + settledRequest + secondStepRequests)
            assertEquals(1, opened.get())
            button().assertIsEnabled()
        }
    }

    @Test fun centeringStopsWithoutMovementWhenTheLatestFrameIsCenteredDuringYawRead() {
        withFrameDuringYawRead(latestX = 0.5f) { model, usb, _ ->
            compose.waitUntil(8_000) { model.centering.value.hold == CenteringStop.CENTERED }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            expectCenteringStop(model, CenteringStop.STOPPED)
            assertEquals(0, model.centering.value.completedSteps)
            assertTrue(model.centering.value.steps.isEmpty())
            assertEquals(0.0, checkNotNull(model.centering.value.offsetPercent), 0.01)
            usb.assertWrites(request)
        }
    }

    @Test fun centeringReplansWhenTheLatestFrameCrossesDuringYawRead() {
        withFrameDuringYawRead(latestX = 0.22f, moreReplies = leftStepReplies) { model, usb, publish ->
            compose.waitUntil(8_000) { model.centering.value.completedSteps == 1 }
            val step = model.centering.value.steps.single()
            assertEquals(1, step.number)
            assertEquals(CenteringDirection.LEFT, step.direction)
            assertEquals(-2.8, checkNotNull(step.command.yawDelta), 0.0)
            publish(0.5f)
            compose.waitUntil(8_000) { model.centering.value.hold == CenteringStop.CENTERED }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            expectCenteringStop(model, CenteringStop.STOPPED)
            usb.assertWrites(request + secondStepRequests.take(3) + leftCommand + secondStepRequests.takeLast(6))
        }
    }

    @Test fun centeringSendsOneCommandWhenTheLatestFrameStaysOnTheSameSideDuringYawRead() {
        withFrameDuringYawRead(latestX = 0.72f) { model, usb, publish ->
            compose.waitUntil(8_000) { model.centering.value.completedSteps == 1 }
            assertEquals(CenteringDirection.RIGHT, model.centering.value.steps.single().direction)
            publish(0.5f)
            compose.waitUntil(8_000) { model.centering.value.hold == CenteringStop.CENTERED }
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            expectCenteringStop(model, CenteringStop.STOPPED)
            usb.assertWrites(request + centerCommand + afterRequest + settledRequest)
        }
    }

    private fun withFrameDuringYawRead(
        latestX: Float,
        moreReplies: Map<String, String> = emptyMap(),
        verify: (DjiAttitudeViewModel, FakeWeAct, (Float) -> Unit) -> Unit,
    ) {
        val baseline = HeldReply(request.last(), yawBeforeReply)
        val usb = centerUsb(heldReply = baseline, moreReplies = moreReplies)
        val clock = AtomicLong(1_000_000_000L)
        usb.advanceClock = { clock.addAndGet(it) }
        centeringController(clock::get).use { controller ->
            val model = showCentering(controller, clock::get) { WeActConnection(usb) { error("Unexpected reconnect") } }
            val publish: (Float) -> Unit = { x ->
                publishCenteringFrame(controller, x, clock.addAndGet(100_000_000L))
            }
            try {
                publish(0.78f)
                baseline.awaitReading()
                publish(0.70f)
                publish(latestX)
            } finally {
                baseline.release.countDown()
            }
            verify(model, usb, publish)
        }
    }

    @Test fun centeringStopsAfterDjiAckTimeoutAndKeepsKnownTransmission() {
        val usb = centerUsb(ack = null)
        centeringController().use { controller ->
            val model = showCentering(controller) { WeActConnection(usb) { error("Unexpected reconnect") } }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            expectCenteringStop(model, CenteringStop.STEP_TIMEOUT)
            val result = model.centering.value.steps.single()
            assertEquals("Подтверждена", result.command.transmission)
            assertEquals("Подтверждение не получено", result.command.confirmation)
            assertEquals(null, result.command.yawDelta)
            usb.assertWrites(request + centerCommand)
        }
    }

    @Test fun centeringStopsWithoutRetryAfterYawAckTimeout() {
        val usb = centerUsb(missingCanAcks = setOf(afterRequest[1]))
        centeringController().use { controller ->
            val model = showCentering(controller) { WeActConnection(usb) { error("Unexpected reconnect") } }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            expectCenteringStop(model, CenteringStop.ERROR)
            val state = model.centering.value
            assertEquals(0, state.completedSteps)
            assertEquals("Принята", state.steps.single().command.confirmation)
            assertEquals(null, state.steps.single().after)
            assertEquals("Угол после поворота: Тайм-аут подтверждения передачи CAN от WeAct", state.detail)
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            usb.assertWrites(request + centerCommand + afterRequest.take(2))
        }
    }

    @Test fun centeringStopsWithoutRetryAfterSettledAckTimeout() {
        val usb = centerUsb(missingCanAcks = setOf(settledRequest[1]))
        centeringController().use { controller ->
            val model = showCentering(controller) { WeActConnection(usb) { error("Unexpected reconnect") } }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            expectCenteringStop(model, CenteringStop.ERROR)
            val state = model.centering.value
            assertEquals(0, state.completedSteps)
            assertEquals("Принята", state.steps.single().command.confirmation)
            assertEquals(null, state.steps.single().settled)
            assertEquals("Угол после поворота: Тайм-аут подтверждения передачи CAN от WeAct", state.detail)
            usb.assertWrites(request + centerCommand + afterRequest + settledRequest.take(2))
        }
    }

    @Test fun centeringReopensForReadOnlyAndDoesNotContinueAfterDetach() {
        val usb = centerUsb(detachOn = settledRequest.last())
        val reconnected = FakeWeAct(additionalReplies = mapOf(reconnectRequest.last() to reconnectReply))
        centeringController().use { controller ->
            val model = showCentering(controller) {
                WeActConnection(usb) {
                    assertEquals(1, usb.closed)
                    reconnected
                }
            }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            expectCenteringStop(model, CenteringStop.ERROR)
            val state = model.centering.value
            assertEquals(0, state.completedSteps)
            val result = state.steps.single()
            assertEquals("Принята", result.command.confirmation)
            assertEquals(-177.4, checkNotNull(result.recovered), 0.0)
            usb.assertWrites(request + centerCommand + afterRequest + settledRequest)
            reconnected.assertWrites(reconnectRequest)
        }
    }

    @Test fun centeringStopKeepsAcknowledgementAndReleasesThePort() {
        val held = HeldReply(afterRequest.last())
        val usb = centerUsb(heldReply = held)
        centeringController().use { controller ->
            val model = showCentering(controller) { WeActConnection(usb) { error("Unexpected reconnect") } }
            publishCenteringFrame(controller, 0.78f, SystemClock.elapsedRealtimeNanos())
            held.awaitReading()
            compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
            expectCenteringStop(model, CenteringStop.STOPPED)
            assertEquals(0, model.centering.value.completedSteps)
            assertEquals("Принята", model.centering.value.steps.single().command.confirmation)
            usb.assertWrites(request + centerCommand + afterRequest, closeCan = false)
            button().assertIsEnabled()
        }
    }

    private class CenteringFrame(val x: Float?) : AutoCloseable {
        override fun close() = Unit
    }

    private fun centeringController(nowNs: () -> Long = SystemClock::elapsedRealtimeNanos) = LiveController(object : LiveBackend<CenteringFrame> {
        override fun infer(frame: CenteringFrame, confidence: Float) = LiveInference(
            frame.x?.let { listOf(Detection("drone", 0.95f, NormalizedBox(it - 0.05f, 0.4f, it + 0.05f, 0.6f))) } ?: emptyList(),
            width = 100, height = 100, inferenceMs = 1.0,
        )
        override fun close() = Unit
    }, worker = { it.run() }, eventTime = nowNs).apply {
        check(setTrackingEnabled(false))
        configure(true, 0.5f)
        publishCenteringFrame(this, 0.5f, nowNs())
    }

    private fun publishCenteringFrame(controller: LiveController<CenteringFrame>, x: Float?, captureNs: Long) =
        controller.analyze(CenteringFrame(x), stamp = FrameStamp(captureNs, CaptureTimebase.ELAPSED_REALTIME, captureNs))

    private fun showCentering(
        controller: LiveController<*>,
        nowNs: () -> Long = SystemClock::elapsedRealtimeNanos,
        open: suspend () -> WeActConnection,
    ): DjiAttitudeViewModel {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = DjiAttitudeViewModel(app, open, nowNs = nowNs, initialSequence = 0x1234)
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PhysicalCenteringControls(controller, yoloReady = true, model = model)
                    PhysicalCenteringReadings(model)
                    DjiAttitudePanel(model)
                }
            }
        }
        compose.onNodeWithTag("physical-centering-toggle").performScrollTo().performClick()
        compose.waitUntil(8_000) { model.centering.value.ready }
        return model
    }

    private fun expectCenteringStop(model: DjiAttitudeViewModel, reason: CenteringStop) {
        compose.waitUntil(15_000) { model.centering.value.reason != null }
        assertEquals(reason, model.centering.value.reason)
    }

    private fun show(
        usb: FakeWeAct? = null,
        open: suspend () -> SerialIo = { checkNotNull(usb) },
    ) = showConnection(usb) { WeActConnection(open()) { error("Unexpected WeAct reconnect") } }

    private fun showConnection(
        usb: FakeWeAct?,
        reconnectTimeoutMs: Long = 10_000,
        open: suspend () -> WeActConnection,
    ): DjiAttitudeViewModel {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val model = DjiAttitudeViewModel(
            application,
            openWeAct = {
                assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
                open()
            },
            nowNs = { usb?.nowNs ?: 0L },
            initialSequence = 0x1234,
            reconnectTimeoutMs = reconnectTimeoutMs,
        )
        compose.setContent {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { if (panelVisible.value) DjiAttitudePanel(model) } }
        }
        return model
    }

    private fun showReconnecting(
        original: FakeWeAct,
        reopen: suspend () -> SerialIo,
    ) {
        showConnection(original) {
            WeActConnection(original) {
                assertEquals(1, original.closed)
                reopen()
            }
        }
    }

    private fun closePanel() {
        compose.runOnIdle { panelVisible.value = false }
        turnButton().assertDoesNotExist()
    }

    private fun reopenPanel() = compose.runOnIdle { panelVisible.value = true }

    private fun button() = compose.onNodeWithText("Прочитать углы DJI")

    private fun turnButton() = compose.onNodeWithText("Один поворот DJI")

    private fun expectTurn(confirmation: String, delta: String = "Не измерен", firmware: Boolean = true) {
        expect("Команда DJI: $confirmation", firmware)
        compose.onNodeWithText("Фактический поворот (yaw): $delta").performScrollTo().assertIsDisplayed()
        turnButton().assertIsEnabled()
    }

    private fun expectTransmission(value: String) =
        compose.onNodeWithText("Передача WeAct: $value").performScrollTo().assertIsDisplayed()

    private fun expect(value: String, firmware: Boolean = true) {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("Прочитать углы DJI") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(value).performScrollTo().assertIsDisplayed()
        if (firmware) compose.onNodeWithText(version).performScrollTo().assertIsDisplayed()
        else compose.onNodeWithText(version).assertDoesNotExist()
        button().assertIsEnabled()
    }

    private fun expectReconnect() {
        val waiting = "Ожидаем подключения WeAct…"
        compose.waitUntil(5_000) { compose.onAllNodesWithText(waiting).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(waiting).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Команда DJI: Принята").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Фактический поворот (yaw): Не измерен").performScrollTo().assertIsDisplayed()
        button().assertIsNotEnabled()
        turnButton().assertIsNotEnabled()
    }

    private fun turnUsb(
        ack: String? = positionAck,
        after: String? = null,
        detachOn: String? = null,
        heldReply: HeldReply? = null,
        missingCanAcks: Set<String> = emptySet(),
        moreReplies: Map<String, String> = emptyMap(),
    ) =
        FakeWeAct(
            yawBeforeReply,
            detachOn = detachOn,
            heldReply = heldReply,
            missingCanAcks = missingCanAcks,
            additionalReplies = mapOf(yawCommand.last() to ack, afterRequest.last() to after) + moreReplies,
        )

    private fun centerUsb(
        ack: String? = centerAck,
        detachOn: String? = null,
        heldReply: HeldReply? = null,
        moreReplies: Map<String, String> = emptyMap(),
        missingCanAcks: Set<String> = emptySet(),
    ) = FakeWeAct(
        yawBeforeReply,
        detachOn = detachOn,
        heldReply = heldReply,
        missingCanAcks = missingCanAcks,
        additionalReplies = mapOf(centerCommand.last() to ack, afterRequest.last() to movedYawReply,
            settledRequest.last() to settledYawReply) + moreReplies,
    )

    private class FakeUsbDevice(
        override val name: String,
        private val serialNumber: String?,
        private val port: FakeWeAct,
    ) : WeActUsbDevice {
        private var permission = false
        private var openings = 0
        val openCount get() = openings

        override fun permittedSerial(): String? = serialNumber.takeIf { permission }

        override suspend fun ensurePermission() {
            permission = true
        }

        override fun open(observeAttachedCount: ((Int) -> Unit)?): SerialIo {
            check(permission)
            openings++
            return port
        }

        fun assertUnused() {
            assertEquals("Unexpected permission request for $name", false, permission)
            assertEquals(0, openings)
            assertEquals(emptyList<String>(), port.writes)
        }
    }

    private class HeldReply(val afterWrite: String, private val lateReply: String? = null) {
        private val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)

        fun awaitReading() {
            assertTrue("DJI reply read did not start", reading.await(5, TimeUnit.SECONDS))
        }

        fun read(): ByteArray {
            reading.countDown()
            while (true) {
                try {
                    check(release.await(10, TimeUnit.SECONDS) && lateReply != null) { "DJI reply was never released" }
                    returned.countDown()
                    return lateReply.toByteArray(Charsets.US_ASCII)
                } catch (error: InterruptedException) {
                    if (lateReply == null) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("DJI reply read interrupted").also { it.initCause(error) }
                    }
                    // Simulate a native read that still delivers data after cancellation.
                }
            }
        }
    }

    private class FakeWeAct(
        private val reply: String? = null,
        private val failOn: (String, List<String>) -> Boolean = { _, _ -> false },
        private val detachOn: String? = null,
        private val firstCanAck: String? = "\r",
        private val heldReply: HeldReply? = null,
        private val acknowledgeClose: Boolean = true,
        private val additionalReplies: Map<String, String?> = emptyMap(),
        private val finishClose: CountDownLatch? = null,
        private val missingCanAcks: Set<String> = emptySet(),
        private val closeError: RuntimeException? = null,
        private val partialWriteFailure: Pair<String, RuntimeException>? = null,
    ) : SerialIo {
        var partialWrite: String? = null
            private set
        private val pending = ArrayDeque<String>()
        val writes = mutableListOf<String>()
        val closing = CountDownLatch(1)
        var nowNs = 0L
            private set
        var advanceClock: ((Long) -> Unit)? = null
        var closed = 0
            private set

        override fun pollAvailable(timeoutNs: Long): ByteArray? {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            return pending.removeFirstOrNull()?.toByteArray(Charsets.US_ASCII)
        }

        override fun read(timeoutNs: Long): ByteArray? {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            val chunk = pending.removeFirstOrNull()
            if (chunk == null) {
                if (heldReply != null && writes.last() == heldReply.afterWrite) return heldReply.read()
                nowNs += timeoutNs
                advanceClock?.invoke(timeoutNs)
            }
            return chunk?.toByteArray(Charsets.US_ASCII)
        }

        override fun write(bytes: ByteArray, timeoutNs: Long) {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("USB write interrupted")
            val command = bytes.toString(Charsets.US_ASCII).removeSuffix("\r")
            writes += command
            if (command == partialWriteFailure?.first) {
                partialWrite = command.take(3)
                throw partialWriteFailure.second
            }
            if (command == detachOn) throw WeActUsbException(WeActUsbIssue.DETACHED)
            if (failOn(command, writes)) throw IOException("USB write failed")
            if (command in missingCanAcks) return
            when (command) {
                "V" -> {
                    pending.addLast(version.take(12))
                    pending.addLast(version.drop(12) + "\r")
                }
                "H0" -> pending.addLast("\u0007")
                "C" -> if (acknowledgeClose || "O" !in writes) pending.addLast("\r")
                heldReply?.afterWrite -> pending.addLast("\r")
                request.first() -> firstCanAck?.let(pending::addLast)
                request.last() -> pending.addLast((reply ?: "") + "\r")
                else -> pending.addLast(additionalReplies[command].orEmpty() + "\r")
            }
        }

        override fun close() {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            closing.countDown()
            check(finishClose?.await(10, TimeUnit.SECONDS) != false) { "USB close was never released" }
            closed++
            closeError?.let { throw it }
        }

        fun assertExchange() = assertWrites(request)

        fun assertWrites(exchange: List<String>, closeCan: Boolean = detachOn !in writes && missingCanAcks.none { it in writes }) {
            assertEquals(setupCommands + exchange + if (closeCan) listOf("C") else emptyList(), writes)
            assertEquals(1, closed)
        }
    }

    private companion object {
        const val version = "WeAct Studio V1.0.0.3_bb264e71"
        val setupCommands = listOf("V", "C", "H0", "M0", "S8", "O")
        val request = listOf("t2238AA13000300000000", "t2238341286730E020188", "t2233556F78")
        val validReply = "t2228AA1A002000000000\rt22283412FEE10E020001\rt2228FBF87B0081FC3859\rt2222F589\r"
        val yawBeforeReply = "t2228AA1A002000000000\rt22283412FEE10E020001\rt222805070A00F8FF21B2\rt22227ED8\r"
        val yawCommand = listOf("t2238AA1A000300000000", "t22383612ED430E001E00", "t2238000000000C0A7235", "t2232B2BF")
        val positionAck = "t2228AA13002000000000\rt2228361295D10E000061\rt2223234C05\r"
        val positionRejected = "t2228AA13002000000000\rt2228361295D10E00024D\rt22234242EB\r"
        val afterRequest = listOf("t2238AA13000300000000", "t2238351287E30E020128", "t223396385E")
        val retryRequest = listOf("t2238AA13000300000000", "t2238371286830E0201B2", "t223359E1CF")
        val movedYawReply = "t2228AA1A002000000000\rt22283512FF710E020001\rt222810F90A00F8FF7893\rt2222DCA3\r"
        val unchangedYawReply = "t2228AA1A002000000000\rt22283512FF710E020001\rt222805070A00F8FF6CEE\rt2222C307\r"
        val retryYawReply = "t2228AA1A002000000000\rt22283712FE110E020001\rt222810F90A00F8FF828D\rt2222C389\r"
        val centerCommand = listOf("t2238AA1A000300000000", "t22383712ECD30E001E00", "t2238000000000C0A3F69", "t22320F60")
        val centerAck = "t2228AA13002000000000\rt2228371294410E0000C1\rt2223E01B23\r"
        val settledRequest = listOf("t2238AA13000300000000", "t2238361287130E020112", "t22339AB6E9")
        val settledYawReply = "t2228AA1A002000000000\rt22283612FF810E020001\rt222811F90A00F8FF6A02\rt2222229D\r"
        val centerRecoveryRequest = listOf("t2238AA13000300000000", "t2238391282E30E02012C", "t2233737851")
        val centerRecoveryReply = "t2228AA1A002000000000\rt22283912FA710E020001\rt222812F90A00F8FF4ED4\rt2222425C\r"
        val afterRecoveryRequest = listOf("t2238AA13000300000000", "t2238381283730E02018C", "t2233B02F77")
        val afterRecoveryReply = "t2228AA1A002000000000\rt22283812FBE10E020001\rt222812F90A00F8FF0388\rt2222FF83\r"
        val reconnectRequest = listOf("t2238AA13000300000000", "t22383A1282130E020116", "t22337FF6E6")
        val reconnectReply = "t2228AA1A002000000000\rt22283A12FA810E020001\rt222812F90A00F8FFF996\rt2222E0A9\r"
        val secondStepRequests = listOf(
            "t2238AA13000300000000", "t22383B1283830E0201B6", "t2233BCA1C0",
            "t2238AA1A000300000000", "t22383E12EA830E001E00", "t2238000000000C0ABBEE", "t2232DA59",
            "t2238AA13000300000000", "t22383C1281B30E0201F9", "t223329ED8F",
            "t2238AA13000300000000", "t22383D1280230E020159", "t2233EABAA9",
        )
        val secondStepReplies = mapOf(
            "t2233BCA1C0" to "t2228AA1A002000000000\rt22283B12FB110E020001\rt222811F90A00F8FF1AB8\rt2222C9F0\r",
            "t2232DA59" to "t2228AA13002000000000\rt22283E1292110E000010\rt22235FCEF2\r",
            "t223329ED8F" to "t2228AA1A002000000000\rt22283C12F9210E020001\rt22282CF90A00F8FF2AD3\rt2222B1E9\r",
            "t2233EABAA9" to "t2228AA1A002000000000\rt22283D12F8B10E020001\rt22282DF90A00F8FFC25C\rt222250FD\r",
        )
        val leftCommand = listOf("t2238AA1A000300000000", "t22383E12EA830E00E2FF", "t2238000000000C0A8EA5", "t22322863")
        val leftStepReplies = mapOf(
            "t2233BCA1C0" to secondStepReplies.getValue("t2233BCA1C0"),
            leftCommand.last() to secondStepReplies.getValue("t2232DA59"),
            "t223329ED8F" to "t2228AA1A002000000000\rt22283C12F9210E020001\rt222806070A00F8FF461B\rt222282B8\r",
            "t2233EABAA9" to "t2228AA1A002000000000\rt22283D12F8B10E020001\rt222805070A00F8FFA535\rt2222ABE1\r",
        )
    }
}
