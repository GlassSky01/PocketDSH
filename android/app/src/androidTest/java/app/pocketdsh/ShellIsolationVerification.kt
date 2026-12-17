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
    fun run(cmd: String, policy: String = "read-only", approve: Boolean = false, background: Boolean = false,
            mode: String? = null): String {
        val args = org.json.JSONObject().put("command", cmd).put("run_in_background", background)
        if (mode != null) args.put("sandbox_permissions", mode).put("justification", "test")
        val result = terminal.dispatch(args, policy, LocalHomeStorage(dir), LocalHomeStorage(home), "reply", {}, {
            reviews++
            approve
        }) { _, _, _ -> }
        check(!result.isError) { result.content }
        return result.content
    }
    try {
        check(run("cat note.txt | grep old | wc -l").trim().endsWith("1"))
        check(run("grep -r old .").contains("note.txt"))
        check(run("cat ~/.dsh/secret", "ask").endsWith("global"))
        java.nio.file.Files.createSymbolicLink(File(dir, "link").toPath(), marker.toPath())
        for (bad in listOf("cat link", "cat ../secret", "cat /etc/hosts", "echo hidden > note.txt",
            "cat note.txt; id", "echo hidden >> note.txt", "sh -c id", "sed -i 's/old/new/g' note.txt")) {
            check(runCatching { run(bad) }.isFailure) { bad }
        }
        check(runCatching { run("id", mode = "danger-full-access") }.isFailure)
        check(reviews == 0)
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
        val release = java.util.concurrent.CountDownLatch(1)
        val stopped = java.util.concurrent.CountDownLatch(1)
        val pending = ShellJobs.startSandbox(session, "cancel fixture", "reply") { active ->
            try {
                release.await(3, TimeUnit.SECONDS)
                WorkspaceShell("echo forbidden > cancelled", LocalHomeStorage(dir), null)
                    .execute(true, active, { _, _ -> error("No filter") }) { _, _, _ -> }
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
