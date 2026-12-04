package com.ghostmode.app.domain

/**
 * How the restore commands are run when an emergency call is being placed.
 *
 * Telecom places an emergency call before any app hears about it, so the call is already being
 * attempted when Ghost Mode starts to step aside. What helps it is speed and not touching the call:
 * - the network-type commands (allowed network types, `preferred_network_mode`) go first and run in
 *   parallel with the rest: they are what lets the modem fall back to 2G/3G for the call;
 * - everything else (IMS packages, IMS service override, `ims enable`, Samsung switches) keeps the
 *   preset's own order in a second chain;
 * - commands that power-cycle the radio (airplane mode) would end the call, so they wait until it
 *   is over ([Plan.afterCall]).
 * Both chains run in one shell invocation, so there is no shell start-up per command.
 */
object EmergencyRestorePlan {

    data class Plan(
        val networkCommands: List<String>,
        val otherCommands: List<String>,
        val afterCall: List<String>
    ) {
        val now: List<String> get() = networkCommands + otherCommands
    }

    fun of(commands: List<String>): Plan {
        val (later, now) = commands.partition(::mustWaitForCallEnd)
        val (network, other) = now.partition(::isNetworkTypeCommand)
        return Plan(network, other, later)
    }

    /** Commands that only change which networks the modem may use. */
    fun isNetworkTypeCommand(command: String): Boolean =
        NETWORK_TYPES.containsMatchIn(command.trim())

    /** Commands that switch the radio off and on again, or restart the phone: never during a call. */
    fun mustWaitForCallEnd(command: String): Boolean = RADIO_CYCLE.containsMatchIn(command)

    private val NETWORK_TYPES =
        Regex("^(cmd phone set-allowed-network-types-for-users\\s|settings put global preferred_network_mode\\d*\\s)")
    private val RADIO_CYCLE =
        Regex("airplane[-_ ]mode|AIRPLANE_MODE|\\bradio power\\b|\\bsvc power\\b|\\breboot\\b", RegexOption.IGNORE_CASE)
}

/**
 * Runs several commands in one `sh -c` and reads back each command's output, exit code and timing.
 *
 * Each command prints its output lines as `@@GO|<index>|<line>` and then `@@GM|<index>|<exit>|<start>|<end>`,
 * where start and end are `/proc/uptime` readings (seconds, 10 ms resolution, read with the shell's own
 * `read`, so timing costs no extra process). Chains run in parallel; commands inside a chain run in order.
 */
object ShellBatch {

    data class Item(val exitCode: Int, val output: String, val startMs: Long?, val endMs: Long?) {
        val durationMs: Long? get() = if (startMs != null && endMs != null) endMs - startMs else null
    }

    const val RESULT_PREFIX = "@@GM|"
    const val OUTPUT_PREFIX = "@@GO|"

    /**
     * A command running in the background chain would keep the output pipe open even after the shell
     * that started it is killed, so each command gets its own time limit where `timeout` exists (toybox).
     */
    private const val COMMAND_TIME_LIMIT_S = 10
    private const val TIME_LIMIT =
        "if command -v timeout >/dev/null 2>&1; then gm_t=\"timeout $COMMAND_TIME_LIMIT_S\"; else gm_t=; fi"
    private const val RUNNER =
        "gm_run() { gm_i=\$1; read -r gm_s gm_x </proc/uptime; gm_o=\$(\$gm_t sh -c \"\$2\" 2>&1); gm_c=\$?; " +
            "read -r gm_e gm_x </proc/uptime; " +
            "if [ -n \"\$gm_o\" ]; then printf '%s\\n' \"\$gm_o\" | while IFS= read -r gm_l || [ -n \"\$gm_l\" ]; do " +
            "printf '$OUTPUT_PREFIX%s|%s\\n' \"\$gm_i\" \"\$gm_l\"; done; fi; " +
            "printf '$RESULT_PREFIX%s|%s|%s|%s\\n' \"\$gm_i\" \"\$gm_c\" \"\$gm_s\" \"\$gm_e\"; }"

    /**
     * A script running [chains] side by side. Commands are numbered across all chains in the given
     * order, which is the index [parse] reports them under.
     */
    fun script(chains: List<List<String>>): String {
        var index = 0
        val numbered = chains.filter { it.isNotEmpty() }.map { chain -> chain.map { (index++) to it } }
        if (numbered.isEmpty()) return ""
        val lines = mutableListOf(TIME_LIMIT, RUNNER)
        numbered.forEachIndexed { position, chain ->
            val body = chain.joinToString("; ") { (i, command) -> "gm_run $i ${quote(command)}" }
            lines += if (position < numbered.lastIndex) "{ $body; } &" else body
        }
        lines += "wait"
        return lines.joinToString("\n")
    }

    /** Results by command index. A command missing from the map did not report back. */
    fun parse(output: String): Map<Int, Item> {
        val outputs = mutableMapOf<Int, MutableList<String>>()
        val results = mutableMapOf<Int, Item>()
        output.lineSequence().forEach { line ->
            when {
                line.startsWith(OUTPUT_PREFIX) -> {
                    val rest = line.removePrefix(OUTPUT_PREFIX)
                    val index = rest.substringBefore('|').toIntOrNull() ?: return@forEach
                    outputs.getOrPut(index) { mutableListOf() } += rest.substringAfter('|')
                }
                line.startsWith(RESULT_PREFIX) -> {
                    val parts = line.removePrefix(RESULT_PREFIX).split('|')
                    val index = parts.getOrNull(0)?.toIntOrNull() ?: return@forEach
                    val exit = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: return@forEach
                    results[index] = Item(exit, "", uptimeMs(parts.getOrNull(2)), uptimeMs(parts.getOrNull(3)))
                }
            }
        }
        return results.mapValues { (index, item) -> item.copy(output = outputs[index].orEmpty().joinToString("\n")) }
    }

    fun quote(command: String): String = "'" + command.replace("'", "'\\''") + "'"

    private fun uptimeMs(value: String?): Long? =
        value?.trim()?.toBigDecimalOrNull()?.movePointRight(3)?.toLong()
}
