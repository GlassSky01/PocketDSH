package app.pocketdsh

import android.content.Context
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Uses only the instrumentation fixture in the app's private cache. The test
 * runner force-stops the target between begin and restore. */
internal class TransactionRecoveryFixture(context: Context) {
    private val dir = File(context.cacheDir, "instrumentation-interrupted-write")
    private val workspace = File(dir, "work")
    private val home = File(dir, "home")
    private val journals = File(dir, "journals")
    private val original = byteArrayOf(0, 0x7f, -1, 21, 0)
    private val modified = byteArrayOf(0, 0x7e, 21, 13)
    private val untouched = File(workspace, "unchanged.txt")
    private val edited = File(workspace, "data/updated.bin")
    private val removed = File(workspace, "data/obsolete.txt")
    private val added = File(workspace, "new/sub/added.txt")
    private val earlier = File(home, "earlier.txt")
    private val last = File(home, "last.txt")

    fun begin() {
        if (dir.exists()) check(dir.deleteRecursively())
        check(edited.parentFile!!.mkdirs() && home.mkdir())
        edited.writeBytes(original)
        removed.writeText("deleted")
        untouched.writeText("not attempted")
        earlier.writeText("before")
        last.writeText("original")
        val entered = CountDownLatch(1)
        val failed = AtomicReference<Throwable>()
        val global = LocalHomeStorage(home)
        val paused = object : WorkspaceStorage by global {
            override fun write(path: String, writer: (OutputStream) -> Unit) {
                global.write(path, writer)
                entered.countDown()
                // If the driver fails to stop the process, time out and roll back.
                Thread.sleep(90_000)
                error("Test driver did not terminate the test process")
            }
        }
        val local = LocalHomeStorage(workspace)
        var parentLookups = 0
        val counted = object : WorkspaceStorage by local {
            override fun exists(path: String): Boolean {
                if (path == "data") parentLookups++
                return local.exists(path)
            }
        }
        fun path(name: String) = ShellPath(counted, name, name)
        val batch = WorkspaceTransaction(journals) {}
        batch.parents(path("data/updated.bin"))
        batch.parents(path("data/obsolete.txt"))
        check(parentLookups == 1)
        batch.put(path("data/updated.bin"), original, modified)
        batch.put(path("data/obsolete.txt"), "deleted".toByteArray(), null)
        batch.parents(path("new/sub/added.txt"))
        batch.put(path("new/sub/added.txt"), null, "added".toByteArray())
        batch.put(ShellPath(global, "earlier.txt", "~/.dsh/earlier.txt"), "before".toByteArray(), "after".toByteArray())
        batch.put(ShellPath(paused, "last.txt", "~/.dsh/last.txt"), "original".toByteArray(), "changed".toByteArray())
        batch.put(path("unchanged.txt"), "not attempted".toByteArray(), null)
        thread(name = "PocketDSH-interruption-test", isDaemon = true) {
            try { batch.commit() } catch (error: Throwable) {
                failed.set(error)
                entered.countDown()
            }
        }
        check(entered.await(15, TimeUnit.SECONDS))
        failed.get()?.let { throw it }
        check(journals.listFiles()?.single()?.extension == "pending")
        check(edited.readBytes().contentEquals(modified) && !removed.exists())
        check(added.readText() == "added" && last.readText() == "changed" && untouched.exists())
    }

    private fun reviewConflict(work: WorkspaceStorage, global: WorkspaceStorage) {
        val options = org.json.JSONObject().put("origin", "user").put("filePolicy", "ask")
            .put("fileObservation", org.json.JSONObject().put("session", "recovery-fixture"))
        var allow = false
        var approvals = 0
        lateinit var gate: UserQuestions
        gate = UserQuestions { waiting ->
            if (waiting == true) {
                val batch = checkNotNull(gate.snapshot())
                val approval = batch.getJSONObject("approval")
                check(approval.getString("tool") == "workspace_recovery")
                val args = approval.getJSONObject("arguments")
                check(args.getString("path") == "~/.dsh/last.txt" && args.getInt("previousBytes") == 8)
                check(!args.getBoolean("folder") && args.length() == 3)
                check(!Thread.holdsLock(WorkspaceFiles))
                approvals++
                gate.decide(batch.getString("token"), allow)
            }
        }
        fun review() = StreamRequests.recoverFiles(journals, work, global, options, gate) {}
        for (origin in listOf("schedule", "job", "relay", "goal", "recovery")) {
            options.put("origin", origin)
            check(runCatching { review() }.isFailure)
            check(approvals == 0)
        }
        options.put("origin", "user")
        check(runCatching { review() }.isFailure)
        check(approvals == 1 && last.readText() == "external update" && added.exists())
        allow = true
        review()
        check(approvals == 2 && last.readText() == "external update" && !added.exists())
        check(journals.listFiles()!!.isEmpty())
    }

    fun restore() {
        val work = LocalHomeStorage(workspace)
        val global = LocalHomeStorage(home)
        check(journals.listFiles()?.single()?.extension == "pending")
        check(earlier.readText() == "after" && last.readText() == "changed" && added.exists())
        // A missing second grant, read-only access or an intervening external
        // change must keep the undo data and leave the newer content untouched.
        check(runCatching { WorkspaceTransaction.recover(journals, work, null, true) }.isFailure)
        check(runCatching { WorkspaceTransaction.recover(journals, work, global, false) }.isFailure)
        last.writeText("external update")
        check(runCatching { WorkspaceTransaction.recover(journals, work, global, true) }.isFailure)
        check(last.readText() == "external update" && edited.readBytes().contentEquals(modified))
        check(journals.listFiles()?.single()?.extension == "pending")
        untouched.writeText("external update on untouched file")
        reviewConflict(work, global)
        check(journals.listFiles()?.isEmpty() == true)
        check(last.readText() == "external update" && edited.readBytes().contentEquals(original))
        check(earlier.readText() == "before")
        check(removed.readText() == "deleted" && !File(workspace, "new").exists())
        check(untouched.readText() == "external update on untouched file")
        WorkspaceTransaction.recover(journals, work, global, true)
        check(dir.deleteRecursively())
    }
}
