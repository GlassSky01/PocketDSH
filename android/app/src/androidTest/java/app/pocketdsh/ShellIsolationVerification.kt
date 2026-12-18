package app.pocketdsh

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.OsConstants
import java.io.File
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

private fun verifyBroker(context: Context) {
    val dir = File(context.cacheDir, UUID.randomUUID().toString()).apply { check(mkdir()) }
    val home = File(context.cacheDir, UUID.randomUUID().toString()).apply { check(mkdir()) }
    val session = UUID.randomUUID().toString()
    val terminal = AndroidShell.acquire(session, dir, context)
    val file = File(dir, "note.txt")
    file.writeText("old data\nline two\n")
    val marker = File(home, "secret").apply { writeText("global") }
    var reviews = 0
    val tools = TextTools(LocalHomeStorage(dir), LocalHomeStorage(home), File(context.cacheDir, "test-transactions"), active = {})
    val changes = WorkspaceChanges(File(context.cacheDir, "shell-verification"))
    val recorded = mutableListOf<String>()
    fun run(cmd: String, policy: String = "read-only", approve: Boolean = false, background: Boolean = false,
            mode: String? = null): String {
        val args = org.json.JSONObject().put("command", cmd).put("run_in_background", background).put("timeoutMs", 60_000)
        if (mode != null) args.put("sandbox_permissions", mode).put("justification", "test")
        val result = terminal.dispatch(args, policy, LocalHomeStorage(dir), LocalHomeStorage(home), "reply", {}, {
            reviews++
            approve
        }, tools::observe, changes::record) { path, _, _ -> recorded.add(path) }
        check(!result.isError) { result.content }
        return result.content
    }
    try {
        check(run("cat note.txt | grep old | wc -l").trim().endsWith("1"))
        check(run("grep -r old .").contains("note.txt"))
        val big = File(dir, "big.log")
        try {
            big.bufferedWriter().use { out ->
                repeat(100_000) { row -> out.write("line-" + row + " payload for the filter pipeline\n") }
            }
            check(run("wc -l big.log").trim().toInt() == 100_000)
            check(run("cat big.log | grep -F line-99 | wc -l").trim().toInt() == 1111)
            check(run("head -n 1 big.log").startsWith("line-0 "))
            check(run("tail -n 1 big.log").startsWith("line-99999 "))
            check(run("cat big.log | head -n 2 | wc -l").trim().toInt() == 2)
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(big.readBytes()).gitHex()
            check(run("sha256sum big.log").startsWith(hash))
            val existing = File(dir, "too-big.bin").apply { writeBytes(byteArrayOf(0, -1)) }
            try {
                val failure = runCatching { run("cat big.log | cat > too-big.bin", "workspace-write") }.exceptionOrNull()
                check(failure?.message?.contains("128 KiB") == true) { failure.toString() }
                check(existing.readBytes().contentEquals(byteArrayOf(0, -1)))
            } finally { existing.delete() }
        } finally { big.delete() }
        val script = File(dir, "entry.sh")
        val library = File(dir, "lib.sh")
        try {
            library.writeText("twice() { echo \"\$1\$1\"; }\n")
            script.writeText("#!/bin/sh\nsource ./lib.sh\ntwice \"\$1\"\n")
            check(run("./entry.sh 'hello world'").trim() == "hello worldhello world")
            check(run("bash entry.sh test").trim() == "testtest")
            check(run("echo '[1,2,3]' | jq 'add'").trim() == "6")
            check(run("sed -n '2p' note.txt").trim() == "line two")
            check(run("printf '3 5\\n' | awk '{print $1 + $2}'").trim() == "8")
            check(run("rg -n old note.txt").contains("1:old"))
        } finally { script.delete(); library.delete() }
        check(run("cat ~/.dsh/secret", "ask").endsWith("global"))
        java.nio.file.Files.createSymbolicLink(File(dir, "link").toPath(), marker.toPath())
        for (bad in listOf("cat link", "cat ../secret", "cat /etc/hosts", "echo hidden > note.txt",
            "cat note.txt; id", "echo hidden >> note.txt", "sh -c id", "sed -i 's/old/new/g' note.txt")) {
            check(runCatching { run(bad) }.isFailure) { bad }
        }
        check(runCatching { run("id", mode = "danger-full-access") }.isFailure)
        check(reviews == 0)
        check(shellFailure(runCatching { run("cat ../secret") }.exceptionOrNull()!!, null).first == "SANDBOX_DENIED")
        check(shellFailure(runCatching { run("unknown") }.exceptionOrNull()!!, null).first == "SHELL_UNSUPPORTED")
        check(shellFailure(IllegalStateException(), "rejected").first == "SANDBOX_REJECTED")
        check(shellResult(0, "").content == "(no output)")
        check(shellResult(2, "oops").content == "oops\n[exit code: 2]")
        check(runCatching { run("echo no > note.txt", "ask") }.isFailure)
        check(file.readText().startsWith("old"))
        run("sed -i 's/old/new/g' note.txt", "ask", true, mode = "workspace-write")
        check(file.readText() == "new data\nline two\n")
        run("echo more >> note.txt", "workspace-write")
        check(file.readText().endsWith("more\n") && reviews == 2)
        val id = run("cat note.txt | head -n 1", background = true).substringAfterLast(" ")
        val output = ShellJobs.call(session, "job_output", org.json.JSONObject().put("job_id", id).put("wait", true)) {}
        check("new data" in output && "line two" !in output) { output }
        check(runCatching { run("id", "workspace-write", mode = "danger-full-access") }.isFailure)
        check(run("echo escalated", "ask", true, mode = "danger-full-access").contains("escalated"))
        check(run("echo full", "danger-full-access").contains("full") && reviews == 4)
        check(marker.readText() == "global")
        check(runCatching { run("echo changed > link", "workspace-write") }.isFailure)
        check(marker.readText() == "global")
        val writeJob = run("echo background > job.txt", "workspace-write", background = true).substringAfterLast(" ")
        val done = ShellJobs.call(session, "job_output", org.json.JSONObject().put("job_id", writeJob).put("wait", true)) {}
        check("completed" in done && File(dir, "job.txt").readText() == "background\n")
        check(ShellJobs.collectChanges(session, writeJob)?.getJSONObject(0)?.getString("path") == "job.txt")
        check(ShellJobs.collectChanges(session, writeJob) == null)
        fun write(cmd: String) = run(cmd, "workspace-write")
        write("mkdir -p sub/deep && cd sub && export NAME=first.txt")
        check(run("pwd").trim() == "sub")
        write("echo alpha > \$NAME && echo beta > second.txt")
        check("sub/first.txt" in recorded && "sub/second.txt" in recorded)
        check(run("cat *.txt | tr a-z A-Z").trim() == "ALPHA\nBETA")
        check(run("cat first.txt second.txt | cut -c 1").trim() == "a\nb")
        check(run("echo 'hello world' | awk '{print $2}'").trim() == "world")
        check(run("grep missing first.txt || echo fallback").trim() == "fallback")
        check(run("ls -la").contains("first.txt"))
        check(run("find . -name 'f?rst.*'").trim() == "./first.txt")
        check("deep/" in run("tree"))
        check(run("cat first.txt").trim() == "alpha")
        tools.call("edit", org.json.JSONObject().put("file_path", "sub/first.txt")
            .put("old_string", "alpha").put("new_string", "changed"), {}, { _, _, _ -> })
        write("cp first.txt copy.txt && mv copy.txt moved.txt; touch empty.txt")
        check(run("diff -u first.txt moved.txt").trim() == "(no output)")
        check(run("cat moved.txt").trim() == "changed")
        for (cmd in listOf("rm *.txt", "cat ../../outside", "awk '{system(1)}' first.txt", "echo x > /tmp/bad",
            "cat first.txt && rm moved.txt", "export OP=rm; \$OP first.txt")) {
            check(runCatching { run(cmd, if (cmd.startsWith("rm")) "workspace-write" else "read-only") }.isFailure) { cmd }
        }
        check(File(dir, "sub/moved.txt").isFile)
        write("rm moved.txt && rm empty.txt")
        check(!File(dir, "sub/moved.txt").exists())
        val isolated = run("cd deep && pwd", background = true).substringAfterLast(" ")
        val folder = ShellJobs.call(session, "job_output", org.json.JSONObject().put("job_id", isolated).put("wait", true)) {}
        check("sub/deep" in folder && run("pwd").trim() == "sub")
        run("cd ..")
        val notified = run("echo notify > notify.txt", "workspace-write", background = true).substringAfterLast(" ")
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (ShellJobs.running() && System.nanoTime() < until) Thread.sleep(20)
        val notice = ShellJobs.finished(session).single { it.text.contains(notified) }
        check(notice.changes?.getJSONObject(0)?.getString("path") == "notify.txt")
        check(ShellJobs.collectChanges(session, notified) == null)
        val release = java.util.concurrent.CountDownLatch(1)
        val stopped = java.util.concurrent.CountDownLatch(1)
        val pending = ShellJobs.startSandbox(session, "cancel fixture", "reply") { active ->
            try {
                release.await(3, TimeUnit.SECONDS)
                WorkspaceShell("echo forbidden > cancelled", LocalHomeStorage(dir), null)
                    .execute(true, context.fileTransactions, active, { _, _ -> error("No filter") }) { _, _, _ -> }
            } finally { stopped.countDown() }
        }.substringAfterLast(" ")
        ShellJobs.call(session, "job_kill", org.json.JSONObject().put("job_id", pending)) {}
        release.countDown()
        check(stopped.await(5, TimeUnit.SECONDS) && !File(dir, "cancelled").exists())
    } finally {
        AndroidShell.reset(session)
        File(dir, "link").delete()
        dir.deleteRecursively()
        home.deleteRecursively()
    }
}

internal fun verifyShellIsolation(context: Context): String {
    val connected = ArrayBlockingQueue<IBinder>(1)
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) { connected.offer(binder) }
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }
    val intent = Intent(context, ShellIsolationProbe::class.java)
    check(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
    try {
        val remote = checkNotNull(connected.poll(10, TimeUnit.SECONDS)) { "Isolation probe unavailable" }
        val file = File.createTempFile("probe", ".txt", context.cacheDir)
        val request = Parcel.obtain()
        val response = Parcel.obtain()
        try {
            val marker = UUID.randomUUID().toString()
            file.writeText(marker)
            val control = ProcessBuilder("/system/bin/sh", "-c", "cat \"$1\"", "control", file.path).start()
            check(control.waitFor(3, TimeUnit.SECONDS) && control.inputStream.bufferedReader().use { it.readText() } == marker)
            request.writeString(file.path)
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
                request.writeFileDescriptor(it.fileDescriptor)
                check(remote.transact(IBinder.FIRST_CALL_TRANSACTION, request, response, 0))
            }
            response.readException()
            val uid = response.readInt()
            val errno = response.readInt()
            val output = response.readString()
            val result = "UID=$uid socket errno=$errno shell=$output"
            check(uid != Process.myUid() && errno in listOf(OsConstants.EACCES, OsConstants.EPERM) &&
                output == "blocked\ndenied\n$marker") { result }
            verifyBroker(context)
            return "PASS: shell broker, $result\n"
        } finally {
            request.recycle()
            response.recycle()
            file.delete()
        }
    } finally {
        context.unbindService(connection)
    }
}
