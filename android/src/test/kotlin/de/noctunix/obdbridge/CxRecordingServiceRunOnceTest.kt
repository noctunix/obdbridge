package de.noctunix.obdbridge

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File

/** Drives [CxRecordingService.beginRecording] and [CxRecordingService.startPolling] over a
 * scripted adapter, the way a start and a later reconnect reach them in production. */
@RunWith(RobolectricTestRunner::class)
class CxRecordingServiceRunOnceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class ScriptedIo : CxBleIo {
        private var callback: CxBleIoCallback? = null
        val writtenCommands = mutableListOf<String>()

        override fun hasRequiredPermissions() = true

        override fun isBluetoothEnabled() = true

        override fun startScan(durationMs: Long, onResult: (CxAdapterInfo) -> Unit, onScanEnded: (CxLinkFailure?) -> Unit) {
            onScanEnded(null)
        }

        override fun stopScan() {}

        override fun connect(handle: CxAdapterHandle, callback: CxBleIoCallback) {
            this.callback = callback
            callback.onConnected(20)
        }

        override fun disconnect() {
            callback?.onDisconnected()
        }

        override fun write(bytes: ByteArray): Boolean {
            val command = String(bytes, Charsets.US_ASCII).removeSuffix("\r")
            writtenCommands.add(command)
            callback?.onNotification("${if (command == "ATZ") "ELM327 v1.5" else "OK"}\r>".toByteArray())
            return true
        }
    }

    private class ManualClock : CxCommandClock {
        private class Entry(val dueAt: Long, val action: () -> Unit) {
            var cancelled = false
        }

        private val entries = mutableListOf<Entry>()
        private var currentTime = 0L

        override fun now() = currentTime

        override fun schedule(delayMs: Long, action: () -> Unit): CxScheduledTask {
            val entry = Entry(currentTime + delayMs, action)
            entries.add(entry)
            return object : CxScheduledTask {
                override fun cancel() {
                    entry.cancelled = true
                }
            }
        }

        fun advanceBy(ms: Long) {
            val target = currentTime + ms
            while (true) {
                val entry = entries.filter { !it.cancelled && it.dueAt <= target }.minByOrNull { it.dueAt } ?: break
                currentTime = maxOf(currentTime, entry.dueAt)
                entries.remove(entry)
                entry.action()
            }
            currentTime = target
        }
    }

    private class Recording(
        val service: CxRecordingService,
        val api: ObdApi,
        val io: ScriptedIo,
        val clock: ManualClock,
        val request: ObdStartRecordingRequest,
        val buffer: File,
    )

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun newRecording(maxBufferBytes: Long = 1_000_000L): Recording {
        val io = ScriptedIo()
        val clock = ManualClock()
        val api = ObdApi(CxBleClient(io), clock, context)
        ObdApi::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, api)
        var connected = false
        api.connect("handle-1") { connected = it.isSuccess }
        assertTrue(connected)
        val buffer = tempFolder.newFile()
        val request = sampleRequest(buffer.absolutePath).copy(
            sessionId = "session-1",
            options = ObdRecordingOptionsMessage(holdWakeLock = false, resumeAfterSystemKill = false),
            plan = samplePlan().copy(limits = sampleLimits().copy(maxBufferBytes = maxBufferBytes)),
        )
        val service = Robolectric.buildService(CxRecordingService::class.java).create().get()
        return Recording(service, api, io, clock, request, buffer)
    }

    private fun Recording.begin() = assertTrue(service.beginRecording(api, request))

    private fun Recording.reads(command: String) = io.writtenCommands.count { it == command }

    @Test
    fun beginningARecordingForgetsWhatAnEarlierRecordingDidWithItsRunOnceSteps() {
        val recording = newRecording()
        recording.service.runOnceLedger.markDone("stale")

        recording.begin()

        assertFalse(recording.service.runOnceLedger.isDone("stale"))
    }

    @Test
    fun aRunOnceStepRunsOnceEvenThoughAReconnectStartsAnotherPollerForTheSameRecording() {
        val recording = newRecording()
        recording.begin()
        recording.clock.advanceBy(1_000L)
        assertEquals(1, recording.reads("1902FF"))
        assertTrue(recording.service.runOnceLedger.isDone("dtcMemory"))
        val readsBefore = recording.reads("220101")

        val session = checkNotNull(recording.api.prepareConnectionForRecording(4096))
        recording.service.startPolling(recording.api, recording.request, session, checkNotNull(recording.api.currentTimebase()))
        recording.clock.advanceBy(5_000L)

        assertTrue("the second poller is polling", recording.reads("220101") > readsBefore)
        assertEquals(1, recording.reads("1902FF"))
    }

    @Test
    fun endingTheRecordingOnTheBufferLimitWhilePollerStopReportsItsCancelledStepEndsItOnlyOnce() {
        val probe = newRecording()
        probe.begin()
        val bytesBeforeStop = probe.service.currentState().bufferBytes

        val recording = newRecording(maxBufferBytes = bytesBeforeStop + 60L)
        recording.begin()
        assertFalse(recording.service.currentState().phase == CxRecordingPhase.STOPPED)
        recording.service.requestStop()
        shadowOf(Looper.getMainLooper()).idle()

        val closingReason = recording.buffer.readLines().map(::JSONObject).last { it.has("gap") }.getString("reason")
        assertEquals("stopped by user", closingReason)
        assertEquals(CxRecordingPhase.STOPPED, recording.service.currentState().phase)
    }
}
