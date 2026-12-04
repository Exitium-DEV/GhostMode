package com.ghostmode.app.domain

import com.ghostmode.app.data.BuiltInPresets
import com.ghostmode.app.data.GhostStateRepository
import com.ghostmode.app.data.InMemoryStore
import com.ghostmode.app.data.PresetRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class EmergencyRestorePlanTest {

    @Test
    fun networkTypesComeFirstAndRadioCyclesWaitForTheCallEnd() {
        val plan = EmergencyRestorePlan.of(
            listOf(
                "pm enable org.codeaurora.ims",
                "settings put system voicecall_type 0",
                "cmd phone set-allowed-network-types-for-users -s 0 11001111101111111111",
                "settings put global preferred_network_mode1 10",
                "cmd phone ims enable -s 0",
                "cmd connectivity airplane-mode enable",
                "cmd connectivity airplane-mode disable"
            )
        )

        assertEquals(
            listOf(
                "cmd phone set-allowed-network-types-for-users -s 0 11001111101111111111",
                "settings put global preferred_network_mode1 10"
            ),
            plan.networkCommands
        )
        // Everything else keeps the preset's own order.
        assertEquals(
            listOf("pm enable org.codeaurora.ims", "settings put system voicecall_type 0", "cmd phone ims enable -s 0"),
            plan.otherCommands
        )
        assertEquals(listOf("cmd connectivity airplane-mode enable", "cmd connectivity airplane-mode disable"), plan.afterCall)
    }

    @Test
    fun everyBuiltInOffCommandIsClassified() {
        BuiltInPresets.ALL.forEach { preset ->
            val plan = EmergencyRestorePlan.of(preset.offCommands)
            assertEquals(preset.offCommands.toSet(), (plan.now + plan.afterCall).toSet())
            assertEquals(preset.offCommands.size, plan.now.size + plan.afterCall.size)
        }
        // Only the Android 9–11 preset cycles the radio.
        val withAfterCall = BuiltInPresets.ALL.filter { EmergencyRestorePlan.of(it.offCommands).afterCall.isNotEmpty() }.map { it.id }
        assertEquals(listOf(BuiltInPresets.ID_LEGACY), withAfterCall)
    }

    @Test
    fun radioCyclesAreRecognisedInCustomCommands() {
        assertTrue(EmergencyRestorePlan.mustWaitForCallEnd("settings put global airplane_mode_on 0"))
        assertTrue(EmergencyRestorePlan.mustWaitForCallEnd("cmd phone radio power off"))
        assertTrue(EmergencyRestorePlan.mustWaitForCallEnd("svc power reboot"))
        assertFalse(EmergencyRestorePlan.mustWaitForCallEnd("cmd phone ims enable -s 0"))
        assertFalse(EmergencyRestorePlan.mustWaitForCallEnd("settings put global preferred_network_mode 10"))
    }
}

class ShellBatchTest {

    @Test
    fun parse_readsOutputExitCodeAndTiming() {
        val output = """
            @@GO|1|first line
            @@GM|0|0|100.10|100.25
            @@GO|1|second|with bar
            @@GM|1|3|100.12|100.12
            noise
        """.trimIndent()

        val items = ShellBatch.parse(output)

        assertEquals(ShellBatch.Item(0, "", 100_100, 100_250), items[0])
        assertEquals(150L, items[0]?.durationMs)
        assertEquals(ShellBatch.Item(3, "first line\nsecond|with bar", 100_120, 100_120), items[1])
        assertNull(items[2])
    }

    @Test
    fun parse_missingUptimeStillGivesTheResult() {
        val items = ShellBatch.parse("@@GM|0|1||")
        assertEquals(ShellBatch.Item(1, "", null, null), items[0])
        assertNull(items[0]?.durationMs)
    }

    @Test
    fun quote_survivesSingleQuotes() {
        assertEquals("'it'\\''s'", ShellBatch.quote("it's"))
    }

    @Test
    fun script_runsInARealShell() {
        val sh = File("/bin/sh")
        assumeTrue(sh.canExecute() && File("/proc/uptime").canRead())
        val chains = listOf(
            listOf("echo net", "echo \"it's\"; echo err >&2"),
            listOf("false || true", "exit 3", "printf 'a\\nb'")
        )

        val process = ProcessBuilder(sh.path, "-c", ShellBatch.script(chains)).redirectErrorStream(true).start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        val items = ShellBatch.parse(process.inputStream.bufferedReader().readText())

        assertEquals(5, items.size)
        assertEquals("net", items[0]?.output)
        assertEquals("it's\nerr", items[1]?.output)
        assertEquals(0, items[2]?.exitCode)
        assertEquals(3, items[3]?.exitCode)
        assertEquals("a\nb", items[4]?.output)
        assertNotNull(items[0]?.durationMs)
    }

    @Test
    fun script_emptyWhenNothingToRun() {
        assertEquals("", ShellBatch.script(listOf(emptyList(), emptyList())))
    }
}

class GhostModeControllerEmergencyTest {

    private lateinit var shell: FakeShell
    private lateinit var state: GhostStateRepository
    private lateinit var controller: GhostModeController

    @Before
    fun setUp() {
        shell = FakeShell()
        state = GhostStateRepository(InMemoryStore())
        controller = GhostModeController(shell, PresetRepository(InMemoryStore()), state, bootCount = { 7 }, volteSettleMs = 0)
        shell.on("get-allowed-network-types", stdout = ORIGINAL_MASK)
    }

    @Test
    fun turnOffForEmergency_restoresWhatTurnOffRestores_networkTypesFirst() = runTest {
        shell.on("get-ims-service -s \\d -c", stdout = IMS_PACKAGE)
        shell.on("pm disable-user", stdout = "Package $IMS_PACKAGE new state: disabled-user")
        controller.turnOn()
        shell.executed.clear()

        val result = controller.turnOffForEmergency(reportedAtMs = 0)

        assertNotNull(result)
        assertFalse(state.isOn.value)
        assertNull(state.appliedSnapshot.value)
        // The fake shell does not understand the batch script, so every command was run on its own afterwards.
        val script = shell.executed.first()
        assertTrue(script.contains(ShellBatch.RESULT_PREFIX))
        val run = shell.executed.drop(1)
        assertEquals(
            listOf(
                "cmd phone set-allowed-network-types-for-users -s 0 $ORIGINAL_MASK",
                "cmd phone set-allowed-network-types-for-users -s 1 $ORIGINAL_MASK",
                "pm enable $IMS_PACKAGE",
                "cmd phone ims enable -s 0",
                "cmd phone ims enable -s 1"
            ),
            run
        )
        assertTrue(result!!.afterCall.isEmpty())
        assertTrue(state.logEntries.value.any { it.command == GhostModeController.NOTE_EMERGENCY_RESTORE_COMMAND })
    }

    @Test
    fun turnOffForEmergency_usesTheBatchResults() = runTest {
        state.setActivePresetId(BuiltInPresets.ID_STOCK_PIXEL)
        controller.turnOn()
        shell.executed.clear()
        // Four commands: two network-type commands, two `ims enable`.
        shell.on("gm_run\\(\\)", stdout = (0..3).joinToString("\n") { "@@GM|$it|0|1.00|1.05" })

        val result = controller.turnOffForEmergency(reportedAtMs = 0)

        assertEquals(1, shell.executed.size)
        assertTrue(result!!.outcome is TurnOutcome.Success)
        assertFalse(state.isOn.value)
        assertEquals(
            listOf(
                "cmd phone set-allowed-network-types-for-users -s 0 $ORIGINAL_MASK",
                "cmd phone set-allowed-network-types-for-users -s 1 $ORIGINAL_MASK",
                "cmd phone ims enable -s 0",
                "cmd phone ims enable -s 1"
            ),
            state.logEntries.value.filter { it.command.startsWith("cmd phone") && it.exitCode == 0 }.map { it.command }.takeLast(4)
        )
    }

    @Test
    fun turnOffForEmergency_leavesAirplaneModeUntilTheCallEnds() = runTest {
        state.setActivePresetId(BuiltInPresets.ID_LEGACY)
        controller.turnOn()
        shell.executed.clear()

        val result = controller.turnOffForEmergency(reportedAtMs = 0)

        assertFalse(state.isOn.value)
        assertTrue(shell.executedMatching("^cmd connectivity airplane-mode").isEmpty())
        assertEquals(
            listOf("cmd connectivity airplane-mode enable", "cmd connectivity airplane-mode disable"),
            result!!.afterCall
        )

        controller.runAfterCall(result.afterCall)

        assertEquals(result.afterCall, shell.executedMatching("^cmd connectivity airplane-mode"))
    }

    @Test
    fun turnOffForEmergency_whenOff_doesNothing() = runTest {
        assertNull(controller.turnOffForEmergency(reportedAtMs = 0))
        assertTrue(shell.executed.isEmpty())
    }

    @Test
    fun turnOffForEmergency_whileBusy_reportsBusy() = runTest {
        controller.turnOn()
        val gate = CompletableDeferred<Unit>()
        shell.gate = gate
        val running = async { controller.turnOff() }
        yield()

        val result = controller.turnOffForEmergency(reportedAtMs = 0)

        assertEquals(TurnOutcome.Failure(FailureReason.BUSY), result!!.outcome)
        gate.complete(Unit)
        running.await()
    }

    @Test
    fun emergencyStop_cutsARunningTurnOnShort() = runTest {
        state.setActivePresetId(BuiltInPresets.ID_STOCK_PIXEL)
        val gate = CompletableDeferred<Unit>()
        shell.gate = gate
        val turningOn = async { controller.turnOn() }
        yield()

        controller.beginEmergencyStop()
        gate.complete(Unit)
        turningOn.await()

        // The mask capture was already waiting at the gate; no ON command ran after the stop.
        assertTrue(shell.executedMatching("ims disable").isEmpty())
        assertTrue(shell.executedMatching("set-allowed-network-types").isEmpty())
        assertTrue(state.logEntries.value.any { it.stdout == GhostModeController.NOTE_STOPPED_FOR_EMERGENCY })
        assertFalse(state.isOn.value)

        controller.endEmergencyStop()
        controller.turnOn()
        assertTrue(state.isOn.value)
    }

    @Test
    fun emergencyStop_afterSomeCommands_leavesTheModeOnForTheEmergencyRestore() = runTest {
        state.setActivePresetId(BuiltInPresets.ID_STOCK_PIXEL)
        shell.onDynamic("ims disable -s 1") {
            controller.beginEmergencyStop()
            ""
        }

        controller.turnOn()

        // `ims disable` for both slots ran, the stop came in before the network types.
        assertEquals(2, shell.executedMatching("ims disable").size)
        assertTrue(shell.executedMatching("set-allowed-network-types").isEmpty())
        assertTrue(state.isOn.value)

        val result = controller.turnOffForEmergency(reportedAtMs = 0)
        assertNotNull(result)
        assertFalse(state.isOn.value)
        assertEquals(2, shell.executedMatching("^cmd phone ims enable").size)
        controller.endEmergencyStop()
    }

    private companion object {
        const val ORIGINAL_MASK = "11001111101111111111"
        const val IMS_PACKAGE = "org.codeaurora.ims"
    }
}
