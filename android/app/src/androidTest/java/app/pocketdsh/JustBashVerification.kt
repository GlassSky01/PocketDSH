package app.pocketdsh

import android.app.Instrumentation
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal class JustBashVerification(private val test: Instrumentation) : AutoCloseable {
    private val session = UUID.randomUUID().toString()
    private val context = test.targetContext
    private fun run(input: JSONObject) = ScriptWorker(context) {}.execute(input)

    private fun execute(storage: WorkspaceStorage, path: String, cmd: String, policy: String,
                        active: () -> Unit = {}, approve: () -> Boolean = { error("Unexpected approval") }): String {
        val directory = path.substringBeforeLast('/', ".")
        val name = path.substringAfterLast('/')
        val args = JSONObject()
            .put("command", cmd.replace("note.md", name))
        val result = ScriptSnapshot(context, storage, null, ShellState(directory), args, policy, { _, _ -> })
            .execute(active, { approve() }) { _, _, _ -> }
        check(!result.isError) { result.content }
        return result.content
    }

    private fun measure(storage: WorkspaceStorage, label: String, block: () -> Unit) {
        if (storage !is DocumentWorkspaceStorage) return block()
        val start = SystemClock.elapsedRealtime()
        block()
        val elapsed = SystemClock.elapsedRealtime() - start
        test.sendStatus(0, android.os.Bundle().apply {
            putString("stream", "SAF $label took $elapsed ms\n")
        })
    }

    fun verifyStorage(storage: WorkspaceStorage, path: String) = measure(storage, "shell suite") {
        verifyBinaryScripts(context, storage)

        val original = WorkspaceFiles.readText(storage, path)
        val cmd = "for f in note.md; do echo verified >> \"\$f\"; done"
        check(execute(storage, path, "cat note.md", "read-only") == original)
        check(runCatching { execute(storage, path, cmd, "read-only") }.exceptionOrNull()?.message?.contains("Read-only") == true)
        check(runCatching { execute(storage, path, cmd, "ask") { false } }.exceptionOrNull()?.message?.contains("rejected") == true)
        check(WorkspaceFiles.readText(storage, path) == original)
        execute(storage, path, cmd, "ask") { true }
        check(WorkspaceFiles.readText(storage, path) == original + "verified\n")
        WorkspaceFiles.writeText(storage, path, original)
        execute(storage, path, "mkdir -p example/inner; echo content > example/inner/a.txt", "workspace-write")
        execute(storage, path, "mv example renamed", "workspace-write")
        val parent = path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        check(WorkspaceFiles.readText(storage, parent + "renamed/inner/a.txt") == "content\n")
        check(runCatching { execute(storage, path, "rm -r renamed", "ask") { false } }.isFailure)
        check(storage.exists(parent + "renamed/inner/a.txt"))
        execute(storage, path, "rm -r renamed", "workspace-write")
        check(!storage.exists(parent + "renamed"))
        val late = parent + "late.txt"
        for (different in listOf(false, true)) {
            var failed = false
            val broken = object : WorkspaceStorage by storage {
                override fun write(path: String, writer: (java.io.OutputStream) -> Unit) {
                    if (path == late && !failed) {
                        failed = true
                        val requested = java.io.ByteArrayOutputStream().also(writer).toByteArray()
                        check(requested.decodeToString() == "later\n")
                        storage.write(path) {
                            if (different) it.write('x'.code) else it.write(requested, 0, 1)
                        }
                        error("Simulated partial provider write")
                    }
                    storage.write(path, writer)
                }
            }
            val partial = runCatching {
                execute(broken, path, "echo early > note.md; echo later > late.txt", "workspace-write")
            }.exceptionOrNull()
            check(failed && WorkspaceFiles.readText(storage, path) == original)
            val saved = if (different) "x" else "l"
            check(partial?.message?.contains("rollback incomplete") == true) { "Expected conflict: $partial" }
            check(WorkspaceFiles.readText(storage, late) == saved)
            var kept = false
            WorkspaceTransaction.recover(context.fileTransactions, storage, null, true) {
                check(it.path == late && !kept && it.previousBytes == null)
                kept = true
                true
            }
            check(kept && WorkspaceFiles.readText(storage, late) == saved)
            storage.deleteFile(late)
            check(!storage.exists(late))
        }
        measure(storage, "repository operations") { verifyGit(storage, path, parent) }
        measure(storage, "init and branches") { verifyFirstCommit(storage, parent) }
    }

    private fun verifyFirstCommit(storage: WorkspaceStorage, parent: String) {
        val dir = parent + "local-repo"
        check(!storage.exists(dir) && storage.createFolder(dir) == dir)
        val path = "$dir/first.txt"
        fun runGit(cmd: String, policy: String = "workspace-write") = execute(storage, path, cmd, policy)
        try {
            check(runCatching { runGit("git init", "read-only") }.isFailure)
            check(runCatching { execute(storage, path, "git init", "ask") { false } }.isFailure)
            check(!storage.exists("$dir/.git"))
            runGit("git init")
            check(runGit("git branch --show-current", "read-only") == "main\n")
            check(runCatching { runGit("git init -b other") }.isFailure)
            check(runCatching { runGit("git config user.name Wrong", "read-only") }.isFailure)
            runGit("git config --local user.name 'Device Fixture'")
            runGit("git config user.email test@example.invalid")
            check(runGit("git config --get user.name", "read-only") == "Device Fixture\n")
            check(runCatching { runGit("git commit --amend --no-edit") }
                .exceptionOrNull()?.message?.contains("No commit to amend") == true)
            WorkspaceFiles.writeText(storage, "$dir/.gitignore", "*.tmp\n")
            WorkspaceFiles.writeText(storage, "$dir/skipped.tmp", "ignored")
            WorkspaceFiles.writeText(storage, path, "first\n")
            val review = ScriptSnapshot(context, storage, null, ShellState(dir), JSONObject().put("command", "git add ."),
                "ask", { _, _ -> })
            var listed = emptyList<String>()
            val rejection = runCatching {
                review.execute({}, { request ->
                    val paths = request.getJSONArray("changes")
                    listed = List(paths.length()) { paths.getString(it) }
                    false
                }) { _, _, _ -> error("Rejected operation wrote changes") }
            }
            check(rejection.exceptionOrNull()?.message?.contains("rejected") == true)
            check("git add $path" in listed && "git add $dir/.gitignore" in listed && listed.none { it.contains("skipped.tmp") })
            check(!storage.exists("$dir/.git/index"))
            runGit("git add .")
            check(runGit("git ls-files", "read-only") == ".gitignore\nfirst.txt\n")
            runGit("git commit -m 'first commit'")
            check(runGit("git show HEAD:first.txt", "read-only") == "first\n")
            check(runGit("git status --short", "read-only") == "(no output)")
            WorkspaceFiles.writeText(storage, path, "draft\n")
            check(runCatching { execute(storage, path, "git stash", "ask") { false } }.isFailure)
            check(!storage.exists("$dir/.git/refs/stash"))
            check(runGit("git stash push -m draft").contains("Saved"))
            check(WorkspaceFiles.readText(storage, path) == "first\n")
            check(runGit("git stash list", "read-only").contains("stash@{0}: On main: draft"))
            WorkspaceFiles.writeText(storage, path, "conflict\n")
            check(runCatching { runGit("git stash pop") }.isFailure)
            check(storage.exists("$dir/.git/refs/stash"))
            WorkspaceFiles.writeText(storage, path, "first\n")
            check(runGit("git stash pop").contains("Applied"))
            check(WorkspaceFiles.readText(storage, path) == "draft\n")
            check(!storage.exists("$dir/.git/refs/stash"))
            WorkspaceFiles.writeText(storage, path, "first\n")
            val extra = "$dir/extra.txt"
            WorkspaceFiles.writeText(storage, extra, "extra\n")
            runGit("git stash push -u -m extra")
            check(!storage.exists(extra) && storage.exists("$dir/skipped.tmp"))
            WorkspaceFiles.writeText(storage, path, "newer\n")
            runGit("git stash")
            WorkspaceFiles.writeText(storage, extra, "conflict\n")
            check(runCatching { runGit("git stash pop 'stash@{1}'") }.isFailure)
            check(WorkspaceFiles.readText(storage, extra) == "conflict\n")
            storage.deleteFile(extra)
            check(runGit("git stash pop 'stash@{1}'").contains("Applied"))
            check(WorkspaceFiles.readText(storage, extra) == "extra\n")
            check(runGit("git status --short", "read-only") == "?? extra.txt\n")
            check(runCatching { runGit("git stash drop", "read-only") }.isFailure)
            check(runGit("git stash drop").contains("Dropped"))
            check(!storage.exists("$dir/.git/refs/stash"))
            storage.deleteFile(extra)
            WorkspaceFiles.writeText(storage, path, "staged\n")
            runGit("git add first.txt")
            WorkspaceFiles.writeText(storage, path, "working\n")
            runGit("git stash")
            check(runGit("git status --short", "read-only") == "(no output)")
            check(runCatching { execute(storage, path, "git stash pop --index", "ask") { false } }.isFailure)
            check(runGit("git show :first.txt", "read-only") == "first\n")
            check(WorkspaceFiles.readText(storage, path) == "first\n")
            runGit("git stash pop --index")
            check(runGit("git show :first.txt", "read-only") == "staged\n")
            check(WorkspaceFiles.readText(storage, path) == "working\n")
            check(runGit("git status --short", "read-only") == "MM first.txt\n")
            WorkspaceFiles.writeText(storage, path, "first\n")
            runGit("git stash")
            val conflict = runCatching {
                execute(storage, path, "git stash pop --index", "ask") {
                    WorkspaceFiles.writeText(storage, path, "during approval\n")
                    true
                }
            }
            check(conflict.exceptionOrNull()?.message?.contains("Git input changed") == true)
            check(WorkspaceFiles.readText(storage, path) == "during approval\n")
            WorkspaceFiles.writeText(storage, path, "first\n")
            runGit("git stash apply --index 0")
            check(runGit("git show :first.txt", "read-only") == "staged\n")
            check(WorkspaceFiles.readText(storage, path) == "first\n")
            runGit("git stash drop")
            runGit("git restore --staged -- first.txt")
            runGit("git branch saved")
            runGit("git branch -d saved")
            check(runCatching { runGit("git switch -c blocked", "read-only") }.isFailure)
            check(!storage.exists("$dir/.git/refs/heads/blocked"))
            runGit("git switch -c feature")
            WorkspaceFiles.writeText(storage, path, "feature\n")
            WorkspaceFiles.writeText(storage, "$dir/new.txt", "added\n")
            runGit("git add .")
            runGit("git commit -m 'feature'")
            val tip = runGit("git rev-parse HEAD", "read-only")
            check(runGit("git reflog -n 1", "read-only") == tip.take(7) + " HEAD@{0}: commit: feature\n")
            check(runGit("git reflog show feature", "read-only").contains("feature@{1}: branch: Created from HEAD"))
            check(runCatching { runGit("git reset --soft HEAD~1", "read-only") }.isFailure)
            check(runCatching { execute(storage, path, "git reset --mixed HEAD~1", "ask") { false } }.isFailure)
            check(!storage.exists("$dir/.git/ORIG_HEAD"))
            check(runGit("git rev-parse HEAD", "read-only") == tip)
            runGit("git reset --soft HEAD~1")
            check(WorkspaceFiles.readText(storage, "$dir/.git/ORIG_HEAD") == tip)
            check(runGit("git show :first.txt", "read-only") == "feature\n")
            runGit("git reset --mixed HEAD")
            check(runGit("git show :first.txt", "read-only") == "first\n")
            check(WorkspaceFiles.readText(storage, path) == "feature\n")
            check(WorkspaceFiles.readText(storage, "$dir/new.txt") == "added\n")
            check(runGit("git show 'HEAD@{2}:first.txt'", "read-only") == "feature\n")
            runGit("git reset 'HEAD@{2}'")
            check(runGit("git status --short", "read-only") == "(no output)")
            if (storage is LocalHomeStorage) {
                val history = runGit("git reflog", "read-only")
                val backup = WorkspaceFiles.readText(storage, "$dir/.git/ORIG_HEAD")
                var failRef = true
                val failing = object : WorkspaceStorage by storage {
                    override fun write(path: String, writer: (java.io.OutputStream) -> Unit) {
                        if (failRef && path == "$dir/.git/refs/heads/feature") {
                            failRef = false
                            error("Simulated reset failure")
                        }
                        storage.write(path, writer)
                    }
                }
                val failed = runCatching { execute(failing, path, "git reset --hard HEAD~1", "workspace-write") }
                check(failed.exceptionOrNull()?.message == "Simulated reset failure")
                check(runGit("git rev-parse HEAD", "read-only") == tip)
                check(WorkspaceFiles.readText(storage, "$dir/.git/ORIG_HEAD") == backup)
                check(runGit("git reflog", "read-only") == history)
                check(runGit("git status --short", "read-only") == "(no output)")
            }
            WorkspaceFiles.writeText(storage, path, "edited\n")
            check(runCatching { runGit("git reset --hard HEAD~1", "read-only") }.isFailure)
            check(runCatching { execute(storage, path, "git reset --hard", "ask") { false } }.isFailure)
            check(WorkspaceFiles.readText(storage, path) == "edited\n")
            runGit("git restore --source=HEAD^ -- first.txt")
            check(WorkspaceFiles.readText(storage, path) == "first\n")
            runGit("git reset --hard HEAD")
            check(WorkspaceFiles.readText(storage, path) == "feature\n")
            storage.createFolder("$dir/temp")
            WorkspaceFiles.writeText(storage, "$dir/temp/draft", "original")
            check(runGit("git clean -nd", "read-only") == "Would remove temp/\n")
            check(runCatching { runGit("git clean -fd", "read-only") }.isFailure)
            check(runCatching {
                execute(storage, path, "git clean -fd", "ask") {
                    WorkspaceFiles.writeText(storage, "$dir/temp/draft", "newer")
                    true
                }
            }.exceptionOrNull()?.message?.contains("Git input changed") == true)
            check(WorkspaceFiles.readText(storage, "$dir/temp/draft") == "newer")
            check(runGit("git clean -fd") == "Removing temp/\n")
            check(!storage.exists("$dir/temp") && storage.exists("$dir/skipped.tmp"))
            check(runCatching { execute(storage, path, "git switch main", "ask") { false } }.isFailure)
            check(WorkspaceFiles.readText(storage, path) == "feature\n")
            check(runCatching {
                execute(storage, path, "git switch main", "ask") {
                    WorkspaceFiles.writeText(storage, path, "concurrent\n")
                    true
                }
            }.exceptionOrNull()?.message?.contains("Git input changed") == true)
            check(WorkspaceFiles.readText(storage, path) == "concurrent\n")
            check(runGit("git branch --show-current", "read-only") == "feature\n")
            WorkspaceFiles.writeText(storage, path, "feature\n")
            if (storage is LocalHomeStorage) {
                var failOnce = true
                val broken = object : WorkspaceStorage by storage {
                    override fun write(path: String, writer: (java.io.OutputStream) -> Unit) {
                        if (failOnce && path == "$dir/.git/HEAD") {
                            failOnce = false
                            error("Simulated HEAD failure")
                        }
                        storage.write(path, writer)
                    }
                }
                val failure = runCatching { execute(broken, path, "git switch main", "workspace-write") }
                check(failure.exceptionOrNull()?.message == "Simulated HEAD failure")
                check(runGit("git branch --show-current", "read-only") == "feature\n")
                check(runGit("git status --short", "read-only") == "(no output)")
                check(WorkspaceFiles.readText(storage, "$dir/new.txt") == "added\n")
            }
            runGit("git switch main")
            check(!storage.exists("$dir/new.txt") && WorkspaceFiles.readText(storage, path) == "first\n")
            check(runCatching { runGit("git branch -d feature") }.isFailure)
            if (storage is LocalHomeStorage) {
                check(runCatching { runGit("git merge feature", "read-only") }.isFailure)
                check(runCatching { execute(storage, path, "git merge --ff-only feature", "ask") { false } }.isFailure)
                check(WorkspaceFiles.readText(storage, path) == "first\n")
                check(runGit("git merge --ff-only feature").contains("Fast-forward"))
                check(runGit("git branch --show-current", "read-only") == "main\n")
                check(runGit("git merge feature").contains("Already up to date"))
            }
            runGit("git checkout feature")
            check(WorkspaceFiles.readText(storage, "$dir/new.txt") == "added\n")
            check(runGit("git status --short", "read-only") == "(no output)")
            measure(storage, "amend") { verifyAmend(storage, dir, path) }
        } finally {
            storage.deleteFolder(dir, true)
        }
    }

    private fun verifyAmend(storage: WorkspaceStorage, dir: String, path: String) {
        fun read(cmd: String) = execute(storage, path, cmd, "read-only")
        val ref = "$dir/.git/refs/heads/feature"
        if (storage is LocalHomeStorage) {
            val create = "git tag -a v1 -m '发布' HEAD^"
            check(runCatching { read(create) }.isFailure)
            execute(storage, path, create, "workspace-write")
            check(read("git tag -l 'v*'") == "v1\n")
            check(read("git rev-parse 'v1^{commit}'") == read("git rev-parse HEAD^"))
            check(read("git log --format=%s v1..HEAD -- first.txt") == "feature\n")
            val tag = "$dir/.git/refs/tags/v1"
            val id = WorkspaceFiles.readText(storage, tag).trim()
            val base = read("git rev-parse HEAD^").trim()
            val packed = "$dir/.git/packed-refs"
            WorkspaceFiles.writeText(storage, packed, "$base refs/tags/keep\n$id refs/tags/v1\n^$base\n")
            storage.deleteFile(tag)
            execute(storage, path, "git tag -d v1", "workspace-write")
            check(WorkspaceFiles.readText(storage, packed) == "$base refs/tags/keep\n")
            execute(storage, path, "git tag v1", "workspace-write")
            execute(storage, path, "git tag -d v1", "workspace-write")
            check(read("git tag") == "keep\n")
            storage.deleteFile(packed)
        }
        val initial = WorkspaceFiles.readText(storage, ref)
        val reword = "git commit --amend --only -m '修订标题'"
        val amend = "git commit --amend --no-edit"
        check(runCatching { read(reword) }.exceptionOrNull()?.message?.contains("Read-only") == true)
        val review = ScriptSnapshot(context, storage, null, ShellState(dir), JSONObject().put("command", reword),
            "ask", { _, _ -> })
        var change = ""
        val refusal = runCatching {
            review.execute({}, { request ->
                change = request.getJSONArray("changes").getString(0)
                false
            }) { _, _, _ -> error("Rejected amendment was written") }
        }
        check(refusal.exceptionOrNull()?.message?.contains("rejected") == true)
        check(change.startsWith("git commit --amend " + initial.take(7) + " → "))
        check(WorkspaceFiles.readText(storage, ref) == initial)

        WorkspaceFiles.writeText(storage, path, "staged for amend\n")
        execute(storage, path, "git add first.txt", "workspace-write")
        WorkspaceFiles.writeText(storage, path, "still editing\n")
        execute(storage, path, reword, "ask") { true }
        val renamed = WorkspaceFiles.readText(storage, ref)
        check(renamed != initial)
        check(read("git show HEAD:first.txt") == "feature\n")
        check(read("git show :first.txt") == "staged for amend\n")

        val conflict = runCatching {
            execute(storage, path, amend, "ask") {
                WorkspaceFiles.writeText(storage, ref, initial)
                true
            }
        }
        check(conflict.exceptionOrNull()?.message?.contains("Git input changed") == true)
        check(WorkspaceFiles.readText(storage, ref) == initial)
        WorkspaceFiles.writeText(storage, ref, renamed)
        if (storage is LocalHomeStorage) {
            val logs = listOf("$dir/.git/logs/HEAD", "$dir/.git/logs/refs/heads/feature")
            val before = logs.map { WorkspaceFiles.readText(storage, it) }
            var failOnce = true
            val broken = object : WorkspaceStorage by storage {
                override fun write(path: String, writer: (java.io.OutputStream) -> Unit) {
                    storage.write(path, writer)
                    if (path == ref && failOnce) {
                        failOnce = false
                        error("Simulated amend failure")
                    }
                }
            }
            val failure = runCatching { execute(broken, path, amend, "workspace-write") }
            check(failure.exceptionOrNull()?.message == "Simulated amend failure")
            check(WorkspaceFiles.readText(storage, ref) == renamed)
            check(logs.map { WorkspaceFiles.readText(storage, it) } == before)
        }
        execute(storage, path, amend, "workspace-write")
        check(read("git show HEAD:first.txt") == "staged for amend\n")
        check(read("git show 'HEAD@{1}:first.txt'") == "feature\n")
        check(read("git rev-parse --verify 'HEAD@{1}'") == renamed)
        check(read("git show HEAD^:first.txt") == "first\n")
        check(read("git reflog -n 1").contains("commit (amend): 修订标题"))
        check(read("git log --oneline -1").contains("修订标题"))
        check(WorkspaceFiles.readText(storage, path) == "still editing\n")
        execute(storage, path, "git branch '修订/检查'", "workspace-write")
        check(read("git rev-parse --verify '修订/检查'") == WorkspaceFiles.readText(storage, ref))
        check(read("git rev-parse '修订/检查@{0}~1'") == read("git rev-parse 'HEAD@{1}^'"))
        if (storage is LocalHomeStorage) {
            val packed = WorkspaceFiles.readText(storage, ref).trim()
            WorkspaceFiles.writeText(storage, "$dir/.git/packed-refs", "$packed refs/heads/feature\n")
            storage.deleteFile(ref)
            execute(storage, path, "git commit --amend --only -m 'packed'", "workspace-write")
            check(read("git rev-parse 'feature@{1}'").trim() == packed)
            check(read("git reflog feature -1").contains("commit (amend): packed"))
        }
    }

    private fun verifyGit(storage: WorkspaceStorage, path: String, parent: String) {
        val meta = parent + ".git"
        check(!storage.exists(meta))
        check(storage.createFolder(meta) == meta)
        try {
            fun objectId(type: String, data: ByteArray): String {
                val bytes = ("$type " + data.size + "\u0000").toByteArray() + data
                val hash = java.security.MessageDigest.getInstance("SHA-1").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                val dir = "$meta/objects/" + hash.take(2)
                if (!storage.exists(dir)) storage.createFolder(dir)
                storage.write("$dir/" + hash.drop(2)) { output ->
                    java.util.zip.DeflaterOutputStream(output).apply { write(bytes); finish() }
                }
                return hash
            }
            for (dir in listOf("objects", "refs", "refs/heads")) storage.createFolder("$meta/$dir")
            val blob = objectId("blob", "history\n".toByteArray())
            val rawId = blob.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val tree = objectId("tree", "100644 history.txt\u0000".toByteArray() + rawId)
            val who = "Fixture <test@example.invalid> 1700000000 +0000"
            val head = objectId("commit", "tree $tree\nauthor $who\ncommitter $who\n\ninitial\n".toByteArray())
            WorkspaceFiles.writeText(storage, "$meta/HEAD", "ref: refs/heads/main\n")
            WorkspaceFiles.writeText(storage, "$meta/refs/heads/main", "$head\n")
            val summary = execute(storage, path, "git branch --show-current && git log --oneline -n 1", "read-only")
            check(summary == "main\n" + head.take(7) + " initial\n") { summary }
            val history = execute(storage, path, "git show HEAD:history.txt", "read-only")
            check(history == "history\n") { history }
            val patch = execute(storage, path, "git show --oneline HEAD", "read-only")
            check("new file mode 100644" in patch && "+history\n" in patch) { patch }
            val staged = execute(storage, path, "git diff --cached --name-status", "read-only")
            check(staged == "D\thistory.txt\n") { staged }
            measure(storage, "git status x3") {
                repeat(3) {
                    val status = execute(storage, path, "git status --short", "read-only")
                    check("?? " + path.substringAfterLast('/') in status) { status }
                }
            }
            val repo = AndroidShell.acquire(session, context.cacheDir, context)
            val query = if (parent.isEmpty()) "git rev-parse HEAD" else "cd " + parent.trimEnd('/') + " && git rev-parse HEAD"
            val result = repo.dispatch(JSONObject().put("command", query), "read-only", storage, null, "git-test",
                {}, { error("Unexpected approval") }) { _, _, _ -> error("Unexpected mutation") }
            check(result.content.trim() == head) { result.content }
            WorkspaceFiles.writeText(storage, "$meta/config", "[user]\n\tname = Fixture\n\temail = test@example.invalid\n")
            val add = "git add -- note.md"
            check(runCatching { execute(storage, path, add, "read-only") }.exceptionOrNull()?.message?.contains("Read-only") == true)
            check(runCatching { execute(storage, path, add, "ask") { false } }.exceptionOrNull()?.message?.contains("rejected") == true)
            check(!storage.exists("$meta/index"))
            val original = WorkspaceFiles.readText(storage, path)
            check(runCatching {
                execute(storage, path, add, "ask") {
                    WorkspaceFiles.writeText(storage, path, "concurrent\n")
                    true
                }
            }.exceptionOrNull()?.message?.contains("Git input changed") == true)
            check(!storage.exists("$meta/index"))
            WorkspaceFiles.writeText(storage, path, original)
            val lock = "$meta/index.lock"
            val busy = runCatching {
                execute(storage, path, add, "ask") {
                    WorkspaceFiles.writeText(storage, lock, "busy")
                    true
                }
            }
            check(busy.exceptionOrNull()?.message?.contains("Repository busy") == true)
            check(!storage.exists("$meta/index"))
            storage.deleteFile(lock)
            // Race between the last approval check and publishing the index.
            // Inject a competing lock or save through the actual provider.
            for (withLock in listOf(true, false)) {
                var injected = false
                val racing = object : WorkspaceStorage by storage {
                    override fun write(path: String, writer: (java.io.OutputStream) -> Unit) {
                        storage.write(path, writer)
                        if (injected || !path.startsWith("$meta/objects/")) return
                        injected = true
                        if (withLock) WorkspaceFiles.writeText(storage, lock, "late lock")
                        else WorkspaceFiles.writeText(storage, sourcePath, "concurrent save")
                    }
                    private val sourcePath = path
                }
                val error = runCatching { execute(racing, path, add, "workspace-write") }.exceptionOrNull()
                val reason = if (withLock) "Repository busy" else "Git input changed"
                check(injected && error?.message?.contains(reason) == true) { "Expected $reason, got $error" }
                check(!storage.exists("$meta/index"))
                if (withLock) {
                    check(WorkspaceFiles.readText(storage, lock) == "late lock")
                    storage.deleteFile(lock)
                } else {
                    check(WorkspaceFiles.readText(storage, path) == "concurrent save")
                    WorkspaceFiles.writeText(storage, path, original)
                }
            }
            execute(storage, path, add, "ask") { true }
            check(execute(storage, path, "git show :note.md", "read-only") == original)
            WorkspaceFiles.writeText(storage, path, "changed\n")
            execute(storage, path, "git restore -- note.md", "workspace-write")
            check(WorkspaceFiles.readText(storage, path) == original)
            execute(storage, path, "git restore --staged -- note.md", "workspace-write")
            check(execute(storage, path, "git ls-files", "read-only") == "(no output)")
            execute(storage, path, add, "workspace-write")
            val commit = "git commit -m 'local fixture'"
            check(runCatching { execute(storage, path, commit, "ask") { false } }.isFailure)
            check(WorkspaceFiles.readText(storage, "$meta/refs/heads/main").trim() == head)
            execute(storage, path, commit, "workspace-write")
            check(execute(storage, path, "git show HEAD:note.md", "read-only") == original)
            check(execute(storage, path, "git log --oneline -n 1", "read-only").contains("local fixture"))
        } finally {
            storage.deleteFolder(meta, true)
        }
    }

    private fun verifyDispatch(dir: File, storage: WorkspaceStorage) {
        val terminal = AndroidShell.acquire(session, dir, context)
        val args = JSONObject()
            .put("command", "for f in *.md; do cat \"\$f\"; done > report.txt")
        val changes = mutableListOf<String>()
        var reviews = 0
        val owner = checkNotNull(WorkspaceHistory.owner(session, "probe"))
        fun dispatch(policy: String) = terminal.dispatch(args, policy, storage, null, "probe", {}, { request ->
            reviews++
            check(request.getJSONArray("changes").getString(0) == "+ report.txt")
            true
        }, historyOwner = owner) { path, _, _ -> changes.add(path) }
        val ignored = File(dir, "large.bin").apply { writeBytes(ByteArray(300000)) }
        val second = File(dir, "second.md").apply { writeText("second\n") }
        val report = File(dir, "report.txt")
        val folder = File(dir, "nested").apply { check(mkdir()) }
        val source = File(folder, "one.txt").apply { writeText("nested\n") }
        val renamed = File(folder, "one.txt.new")
        try {
            check(!dispatch("ask").isError)
            check(reviews == 1 && changes == listOf("report.txt"))
            check(report.readText() == "Metadata 笔记\nsecond\n")
            args.put("command", "for f in nested/*.txt; do if [ -s \"\$f\" ]; then mv \"\$f\" \"\$f.new\"; fi; done")
            check(!dispatch("workspace-write").isError)
            check(!source.exists() && renamed.readText() == "nested\n")
            check(changes.containsAll(listOf("nested/one.txt", "nested/one.txt.new")))
            args.put("command", "if true; then echo wrong > second.md; echo outside > ../undeclared; fi")
            check(runCatching { dispatch("workspace-write").isError }.getOrDefault(true))
            check(second.readText() == "second\n" && !File(dir, "undeclared").exists())
            args.put("command", "for n in updated; do echo \$n > report.txt; done").put("run_in_background", true)
            val job = dispatch("workspace-write").content.substringAfterLast(' ')
            val output = ShellJobs.call(session, "job_output", JSONObject().put("job_id", job).put("wait", true)) {}
            check(report.readText() == "updated\n" && "completed" in output) { output }
            check(reviews == 1)
            args.remove("run_in_background")
            args.put("command", "if true; then cd nested; export PERSIST=kept; LOCAL=private; fi")
            check(!dispatch("read-only").isError)
            args.put("command", "pwd; echo \$PERSIST")
            check(dispatch("read-only").content.trim() == "nested\nkept")
            args.put("command", "if true; then cd ..; unset PERSIST; fi")
            check(!dispatch("read-only").isError)
            args.put("command", "pwd")
            check(dispatch("read-only").content.trim() == ".")
            for (name in listOf("LOCAL", "PERSIST")) {
                args.put("command", "echo \$$name")
                check(runCatching { dispatch("read-only") }.exceptionOrNull()?.message?.contains("Undefined variable") == true)
            }
            args.put("timeoutMs", 1).put("command", "if true; then echo once >> report.txt; cd nested; fi")
            val promoted = dispatch("workspace-write").content
            check("moved to background job" in promoted) { promoted }
            val id = promoted.substringAfter("background job ").removeSuffix("]")
            val finished = ShellJobs.call(session, "job_output", JSONObject().put("job_id", id).put("wait", true)) {}
            check("completed" in finished && report.readText() == "updated\nonce\n") { finished }
            args.remove("timeoutMs")
            args.put("command", "pwd")
            check(dispatch("read-only").content.trim() == ".")
            val history = WorkspaceHistory(context.fileTransactions)
            val review = history.review(owner)
            check(review.items.map { it.path }.toSet() == setOf("report.txt", "nested/one.txt", "nested/one.txt.new"))
            history.undo(storage, null, owner, review.revision)
            check(!report.exists() && source.readText() == "nested\n" && !renamed.exists())
        } finally {
            source.delete()
            renamed.delete()
            folder.delete()
            ignored.delete()
            second.delete()
            report.delete()
        }
    }

    fun verifyGuests(): String {
        val dir = File(context.cacheDir, session).apply { check(mkdir()) }
        val storage = LocalHomeStorage(dir)
        val start = SystemClock.elapsedRealtime()
        val note = File(dir, "note.md").apply { writeText("中文") }
        val large = File(dir, "too-big.bin").apply { writeBytes(ByteArray(SCRIPT_FILE_LIMIT + 1)) }
        fun script(command: String) = execute(storage, note.name, command, "read-only")
        fun expect(command: String, expected: String) {
            val result = script(command)
            check(result == expected) { "Result '$result' for $command" }
        }
        try {
            File(dir, "helper.js").writeText("module.exports = require('fs').readFileSync('note.md')")
            File(dir, "helper.py").writeText("from pathlib import Path\nvalue = Path('note.md').read_text()\n")
            expect("node -e 'console.log(require(\"./helper\"),typeof fetch)'", "中文 undefined\n")
            val loaded = SystemClock.elapsedRealtime() - start
            expect("python -c 'import helper; print(helper.value)'", "中文\n")
            val python = SystemClock.elapsedRealtime() - start - loaded
            test.runOnMainSync {
                (context.applicationContext as android.app.Application)
                    .onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            }
            expect("printf '一' | python3 -c 'import sys; print(sys.stdin.read()+\"二\")' | " +
                "js -e 'console.log(require(\"fs\").readFileSync(0).trim())'", "一二\n")
            val update = "python3 -c 'open(\"note.md\",\"w\").write(\"已修改\")'"
            check(runCatching { script(update) }.exceptionOrNull()?.message?.contains("Read-only") == true)
            check(runCatching { execute(storage, note.name, update, "ask") { false } }
                .exceptionOrNull()?.message?.contains("rejected") == true)
            check(note.readText() == "中文")
            execute(storage, note.name, update, "ask") { true }
            check(note.readText() == "已修改")
            val bad = "node -e 'require(\"fs\").writeFileSync(\"too-big.bin\",\"bad\")'"
            check(runCatching { execute(storage, note.name, bad, "workspace-write") }
                .exceptionOrNull()?.message?.contains("skipped file") == true)
            check(large.length() == SCRIPT_FILE_LIMIT + 1L)
            check(large.delete())
            // Exercise the real WebView/worker bridge at the raw-byte boundary.
            // A plain JVM test misses Base64 and JSON expansion on Android.
            val boundary = File(dir, "boundary.bin")
            val expected = ByteArray(SCRIPT_FILE_LIMIT) { (it xor (it ushr 4)).toByte() }
            boundary.writeBytes(expected)
            execute(storage, note.name, """python3 -c 'from pathlib import Path
p=Path("boundary.bin")
data=bytearray(p.read_bytes())
data[-1]=123
p.write_bytes(data)'""", "workspace-write")
            expected[expected.lastIndex] = 123
            check(boundary.readBytes().contentEquals(expected))
            execute(storage, note.name, """node -e 'const fs=require("fs"), b=fs.readFileSync("boundary.bin",null);
b[15]=240; fs.writeFileSync("boundary.bin",b)'""", "workspace-write")
            expected[15] = -16
            check(boundary.readBytes().contentEquals(expected))
            check(boundary.delete())
            verifyBinaryScripts(context, storage)
            check(runCatching { script("python -c 'open(\"/system/build.prop\")'") }.isFailure)
            return "PASS: guest scripts, imports, loader restart after memory trim, text and binary pipelines, ZIP, permissions, stale-write protection, undo and skipped files. JS cold $loaded ms, Python $python ms.\n"
        } finally {
            dir.deleteRecursively()
        }
    }

    fun verifyReplay(): String {
        val dir = File(test.targetContext.cacheDir, session).apply { check(mkdir()) }
        val storage = LocalHomeStorage(dir)
        val path = "note.md"
        val note = File(dir, path)
        fun git(cmd: String, policy: String = "workspace-write") = execute(storage, path, "git $cmd", policy)
        fun save(text: String) {
            note.writeText(text + "\n")
            git("add -- note.md")
            git("commit -m $text")
        }
        try {
            git("init")
            git("config user.name Fixture")
            git("config user.email test@example.invalid")
            save("base")
            git("switch -c side")
            save("other")
            val side = git("rev-parse HEAD", "read-only")
            git("switch main")
            save("main")
            val main = git("rev-parse HEAD", "read-only")
            check(runCatching { git("merge side", "read-only") }.isFailure)
            check(runCatching { execute(storage, path, "git merge side", "ask") { false } }.isFailure)
            check(note.readText() == "main\n" && !storage.exists(".git/PDSH_SEQUENCE"))
            fun conflict(cmd: String) {
                val failure = runCatching { git(cmd) }.exceptionOrNull()
                check(failure?.message?.contains("CONFLICT") == true) { "Expected conflict for $cmd, got $failure" }
                check(git("status --short", "read-only") == "UU note.md\n")
                check(git("ls-files -u", "read-only").trim().lines().size == 3)
                check(git("show :1:note.md", "read-only") == "base\n")
                check(storage.exists(".git/PDSH_SEQUENCE"))
            }
            conflict("merge side")
            git("merge --abort")
            check(note.readText() == "main\n")
            conflict("cherry-pick side")
            git("restore --theirs -- note.md")
            git("add note.md")
            git("cherry-pick --continue")
            check(note.readText() == "other\n" && !storage.exists(".git/PDSH_SEQUENCE"))
            git("revert --no-edit HEAD")
            check(note.readText() == "main\n")
            git("reset --hard " + main.trim())
            conflict("rebase side")
            git("rebase --abort")
            check(git("rev-parse HEAD", "read-only") == main)
            conflict("merge side")
            note.writeText("resolved\n")
            git("add .")
            git("merge --continue")
            check(git("rev-parse HEAD^2", "read-only") == side)
            check(git("rev-parse HEAD^1", "read-only") == main)
            check(git("show HEAD:note.md", "read-only") == "resolved\n")
            check(git("status --short", "read-only") == "(no output)")
            return "PASS: Git merge, cherry-pick, revert, rebase and conflict recovery.\n"
        } finally {
            dir.deleteRecursively()
        }
    }

    fun verify(): String {
        val start = SystemClock.elapsedRealtime()
        val cases = JSONArray(test.context.assets.open("cases.json").bufferedReader().use { it.readText() })
        for (i in 0 until cases.length()) {
            val row = cases.getJSONArray(i)
            val result = run(JSONObject().put("command", row.getString(1))
                .put("files", JSONObject().put("/work/a.md", "Metadata\n")))
            check(result.getInt("exitCode") == 0 && result.getString("stdout") == row.getString(2)) { row.getString(0) + result }
        }
        val passed = cases.length()
        val elapsed = SystemClock.elapsedRealtime() - start
        fun isolated(command: String) = run(JSONObject().put("command", command).put("files", JSONObject()))
        check(isolated("export PDSH_TEMP=old; echo old > /work/temp").getInt("exitCode") == 0)
        val fresh = isolated("if [ -e /work/temp ]; then echo stale; else echo fresh\$PDSH_TEMP; fi")
        check(fresh.getString("stdout") == "fresh\n") { fresh }
        val dir = File(test.targetContext.cacheDir, session).apply { check(mkdir()) }
        val storage = LocalHomeStorage(dir)
        val note = File(dir, "note.md").apply { writeText("Metadata 笔记\n") }
        try {
            verifyStorage(storage, note.name)
            verifyDispatch(dir, storage)
            val global = JSONObject().put("command", "for f in ~/.dsh/*.md; do cat \"\$f\"; done")
            val globalResult = ScriptSnapshot(context, null, storage, ShellState("~/.dsh"), global, "read-only") { _, _ -> }
                .execute({}, { error("Unexpected review") }) { _, _, _ -> error("Unexpected mutation") }
            check(globalResult.content == note.readText()) { globalResult.content }
            val original = note.readText()
            // Even a path known to exist on the device must be absent in the worker.
            val hidden = File(dir, "hidden.txt").apply { writeText("private fixture") }
            try {
                val isolated = execute(storage, note.name,
                    "if [ -e '${hidden.absolutePath}' ]; then echo exposed; else echo isolated; fi", "read-only")
                check(isolated.trim() == "isolated")
            } finally { hidden.delete() }
            check(runCatching {
                execute(storage, note.name, "echo temporary > note.md; exit 3", "workspace-write")
            }.exceptionOrNull()?.message?.contains("exit code: 3") == true)
            check(note.readText() == original)
            var cancelled = false
            check(runCatching {
                execute(storage, note.name, "echo cancelled > note.md", "ask",
                    active = { check(!cancelled) { "Cancelled" } }) { cancelled = true; true }
            }.exceptionOrNull()?.message == "Cancelled")
            check(note.readText() == original)
            check(runCatching {
                execute(storage, note.name, "echo updated > note.md", "ask") {
                    note.writeText("concurrent")
                    true
                }
            }.exceptionOrNull()?.message?.contains("File changed") == true)
            check(note.readText() == "concurrent")
            val job = ShellJobs.startSandbox(session, "script fixture", "probe") { active ->
                WorkspaceMcp.Result(execute(storage, note.name, "echo job > note.md; cat note.md", "workspace-write", active))
            }.substringAfterLast(' ')
            val output = ShellJobs.call(session, "job_output", JSONObject().put("job_id", job).put("wait", true)) {}
            check(note.readText() == "job\n" && "completed" in output) { output }
            return "PASS: $passed cases including worker startup in $elapsed ms. Snapshot review, isolation, cancellation, conflict and job passed.\n"
        } finally {
            ShellJobs.reset(session)
            note.delete()
            dir.delete()
        }
    }

    override fun close() = AndroidShell.reset(session)
}
