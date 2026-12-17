package app.pocketdsh

import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun verifyShell(cache: File) {
    val executable = System.getProperty("pocketdsh.test.sh") ?: when {
        File("/system/bin/sh").isFile -> "/system/bin/sh"
        File("/bin/sh").isFile -> "/bin/sh"
        else -> return
    }
    check(File(executable).canExecute()) { "Missing test shell: $executable" }
    val dir = File(cache, "shell-${UUID.randomUUID()}").apply { check(mkdir()) }
    try {
        val escalation = JSONObject().put("sandbox_permissions", "danger-full-access")
        val legacy = JSONObject()
        check(runCatching { ShellJobs.authorize("read-only", legacy, JSONObject()) { true } }.isFailure)
        check(runCatching { ShellJobs.authorize("workspace-write", escalation, JSONObject()) { true } }.isFailure)
        escalation.put("justification", "test operation")
        for (policy in listOf("ask", "workspace-write", "request-write")) {
            var reviews = 0
            repeat(2) {
                check(ShellJobs.authorize(policy, escalation, JSONObject()) { details ->
                    reviews++
                    details.getString("justification") == "test operation"
                })
            }
            check(reviews == 2)
            check(!ShellJobs.authorize(policy, legacy, JSONObject()) { false })
        }
        for (args in listOf(legacy, escalation)) {
            check(ShellJobs.authorize("danger-full-access", args, JSONObject()) { error("Unexpected prompt") })
        }
        val suffix = "\n[status: completed, exit code 0]"
        val text = "a".repeat(40_000) + suffix
        val preview = WorkspaceToolOutputs(File(dir, "outputs"), null).job(text)
        check(preview.ref != null && preview.text.endsWith(suffix) && preview.inline(text).endsWith(suffix))
        for (openAI in listOf(false, true)) {
            val definitions = ShellJobs.declarations(openAI, dir.path).map { it.optJSONObject("function") ?: it }
            check(definitions.map { it.getString("name") }.toSet() == ShellJobs.controls + "android_shell")
            val schema = definitions.first().getJSONObject(if (openAI) "parameters" else "input_schema")
            check(schema.getJSONArray("required").length() == 1)
            check(schema.getJSONObject("properties").getJSONObject("run_in_background").getString("type") == "boolean")
        }
        File(dir, "sub").mkdir()
        AndroidShell("fixture", dir, executable).use { shell ->
            check(runCatching { shell.run("echo denied > marker", {}) { false } }.isFailure)
            check(!File(dir, "marker").exists())
            val first = shell.run("cd sub && export VALUE='persisted'", {}) { true }
            check(!first.isError && shell.cwd.endsWith("/sub")) { first.content }
            val second = shell.run("printf '%s' \"\$VALUE\"", {}) { it.getString("directory").endsWith("/sub") }
            check(second.content.endsWith("persisted")) { second.content }
            check(shell.run("false", {}) { true }.isError)
            val multiline = shell.run("echo 'first'\necho 'second' >&2", {}) { true }
            check("first" in multiline.content && "second" in multiline.content)
            val timeout = runCatching { shell.run("sleep 1", {}, 80) { true } }.exceptionOrNull()
            check(timeout is ToolTimeoutError)
            check(runCatching { shell.run("echo after", {}) { true } }.isFailure)
        }
        AndroidShell("promote", dir, executable).use { shell ->
            fun dispatch(cmd: String, wait: Long) = shell.dispatch(JSONObject().put("command", cmd).put("timeoutMs", wait),
                "danger-full-access", null, null, "fixture", {}, { error("Unexpected approval") }) { _, _, _ -> }
            check(dispatch("export TEST_NATIVE=kept", 5000).content == "(no output)")
            check(dispatch("echo \$TEST_NATIVE", 5000).content.trim() == "kept")
            check(ShellJobs.notices("promote").isEmpty())
            val started = dispatch("echo once >> count; echo before; sleep 1; echo after", 100)
            val id = started.content.substringAfter("background job ").removeSuffix("]")
            check("still running after 100ms" in started.content)
            check(dispatch("echo fresh\$TEST_NATIVE", 5000).content.trim() == "fresh")
            val result = ShellJobs.call("promote", "job_output", JSONObject().put("job_id", id).put("wait", true)) {}
            check("after" in result && "completed" in result)
            check(("before" in started.content) xor ("before" in result))
            check(File(dir, "count").readLines() == listOf("once"))
            val live = dispatch("printf begin; sleep 1; printf middle; sleep 2; printf end; false", 100)
            val liveId = live.content.substringAfter("background job ").removeSuffix("]")
            val args = JSONObject().put("job_id", liveId)
            val until = System.nanoTime() + 5_000_000_000L
            while ("middle" !in ShellJobs.inspect("promote", liveId).getString("output") &&
                System.nanoTime() < until) Thread.sleep(25)
            val partial = ShellJobs.call("promote", "job_output", args) {}
            check("middle" in partial && "[status: running]" in partial) { partial }
            check(("begin" in live.content) xor ("begin" in partial))
            check("middle" !in ShellJobs.call("promote", "job_output", args) {})
            val last = ShellJobs.call("promote", "job_output", args.put("wait", true)) {}
            check(last == "end\n[status: failed, exit code 1]") { last }
            check(ShellJobs.inspect("promote", liveId).getString("output") == "beginmiddleend")
            val slow = dispatch("sleep 3; echo unexpected", 100)
            val stop = JSONObject().put("job_id", slow.content.substringAfter("background job ").removeSuffix("]"))
            ShellJobs.call("promote", "job_kill", stop) {}
            val stopped = ShellJobs.call("promote", "job_output", stop.put("wait", true)) {}
            check("killed" in stopped && "unexpected" !in stopped) { stopped }
            ShellJobs.reset("promote")
        }
        AndroidShell("jobs", dir, executable).use { shell ->
            fun launch(command: String) = shell.run(command, {}, background = true) {
                it.getBoolean("run_in_background") && it.getString("command") == command
            }.content.substringAfterLast(' ')
            fun read(id: String, timeout: Long = 5000) = ShellJobs.call("jobs", "job_output",
                JSONObject().put("job_id", id).put("wait", true).put("timeout_ms", timeout)) {}
            check(runCatching { shell.run("echo blocked", {}, background = true) { false } }.isFailure)
            check(ShellJobs.call("jobs", "job_list", JSONObject()) {} == "(no background jobs)")
            val spilled = launch("i=0; while [ \$i -lt 3000 ]; do echo 12345678901234567890123456789012345678901234567890; i=\$((i+1)); done")
            val full = read(spilled, 15000)
            check(full == "12345678901234567890123456789012345678901234567890\n".repeat(3000).trimEnd() + suffix) { full.takeLast(150) }
            check(ShellJobs.inspect("jobs", spilled).getBoolean("gap"))
            check(read(spilled).startsWith("(no new output)"))
            val first = launch("printf out; printf err >&2; exit 3")
            check(first in ShellJobs.call("jobs", "job_list", JSONObject()) {})
            check(runCatching { ShellJobs.call("other", "job_kill", JSONObject().put("job_id", first)) {} }.isFailure)
            check(runCatching { ShellJobs.inspect("other", first) }.isFailure)
            check(read(first) == "out\n[stderr]\nerr\n[status: failed, exit code 3]")
            val retained = ShellJobs.inspect("jobs", first).getString("output")
            check("out" in retained && "err" in retained)
            check(!ShellJobs.claim("jobs", first))
            check(read(first).startsWith("(no new output)"))
            check(ShellJobs.notices("jobs").isEmpty())
            val second = launch("exec sleep 4")
            check("[status: running]" in read(second, 10))
            check(ShellJobs.call("jobs", "job_kill", JSONObject().put("job_id", second)) {}.startsWith("requested"))
            check("[status: killed]" in read(second))
            if (File("/system/bin/setsid").canExecute()) {
                val group = launch("(sleep 2; echo survived > leaked) & echo ready > ready; wait")
                val limit = System.nanoTime() + 5_000_000_000L
                while (!File(dir, "ready").exists() && System.nanoTime() < limit) Thread.sleep(10)
                check(File(dir, "ready").isFile)
                ShellJobs.call("jobs", "job_kill", JSONObject().put("job_id", group)) {}
                check("[status: killed]" in read(group))
                val detached = launch("(sleep 1; echo survived > orphan) & echo done")
                check("completed" in read(detached))
                Thread.sleep(2200)
                check(!File(dir, "leaked").exists()) { "A cancelled native command left descendants" }
                check(!File(dir, "orphan").exists()) { "A completed native command left descendants" }
            }
            val third = launch("printf 'hello'")
            val deadline = System.nanoTime() + 5_000_000_000L
            while (ShellJobs.running() && System.nanoTime() < deadline) Thread.sleep(10)
            check(ShellJobs.notices("jobs", setOf("other-branch")).isEmpty())
            check(!ShellJobs.claim("other", third))
            check(ShellJobs.claim("jobs", third) && !ShellJobs.claim("jobs", third))
            check(ShellJobs.inspect("jobs", third).getString("output") == "hello")
            check(ShellJobs.notices("jobs").single().endsWith("Output:\nhello"))
            check(ShellJobs.notices("jobs").isEmpty())
            check(ShellJobs.inspect("jobs", third).getString("output") == "hello")
            check(read(third).startsWith("(no new output)"))
            // Android printf is an external executable. Test the output threshold without 300 process launches.
            val large = launch("printf " + "1234567890".repeat(300))
            val end = System.nanoTime() + 5_000_000_000L
            while (ShellJobs.running() && System.nanoTime() < end) Thread.sleep(10)
            check(ShellJobs.notices("jobs").single().endsWith("with job_output."))
            check(read(large).startsWith("1234567890".repeat(300)))
            launch("exec sleep 4")
            AndroidShell.reset("jobs")
            check(!ShellJobs.running())
            check(ShellJobs.call("jobs", "job_list", JSONObject()) {} == "(no background jobs)")
        }
        AndroidShell("cancel", dir, executable).use { shell ->
            val start = System.nanoTime()
            val error = runCatching {
                shell.run("sleep 1", { check(System.nanoTime() - start < 100_000_000) { "cancelled" } }, 3000) { true }
            }.exceptionOrNull()
            check(error?.message == "cancelled")
            check(runCatching { shell.run("echo after", {}) { true } }.isFailure)
        }
    } finally {
        dir.deleteRecursively()
    }
}
