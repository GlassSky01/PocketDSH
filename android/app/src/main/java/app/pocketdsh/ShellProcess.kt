package app.pocketdsh

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.concurrent.TimeUnit

/** Owns a private process group for an explicitly approved native invocation. */
internal class ShellProcess private constructor(private val child: Process, private val group: Int?) : AutoCloseable {
    val inputStream get() = child.inputStream
    val outputStream get() = child.outputStream
    val errorStream get() = child.errorStream
    val isAlive get() = child.isAlive
    fun waitFor(timeout: Long, unit: TimeUnit) = child.waitFor(timeout, unit)
    fun exitValue() = child.exitValue()

    @Synchronized override fun close() {
        if (!child.isAlive) return
        // Only signal a group we started, while its leader is still our child.
        group?.takeIf { ownsGroup(it) }?.let { id -> runCatching { Os.kill(-id, OsConstants.SIGKILL) } }
        child.destroyForcibly()
    }

    companion object {
        private const val SYSTEM_SH = "/system/bin/sh"
        private const val SETSID = "/system/bin/setsid"

        // Keep the session leader alive while the requested process runs. This
        // also reaps ordinary background descendants on a successful exit.
        private val supervisor = """
            echo $$
            IFS= read -r ready || exit 125
            [ "${'$'}ready" = go ] || exit 125
            "${'$'}@"
            result=${'$'}?
            trap '' TERM
            kill -TERM -- -$$ 2>/dev/null || :
            exit "${'$'}result"
        """.trimIndent()

        private fun ownsGroup(pid: Int): Boolean = runCatching {
            val stat = File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')
            pid > 1 && stat[1].toInt() == android.os.Process.myPid() && stat[2].toInt() == pid && stat[3].toInt() == pid
        }.getOrDefault(false)

        fun start(args: List<String>, directory: File, mergeError: Boolean = false,
                  env: Map<String, String>? = null): ShellProcess {
            val grouped = File(SETSID).canExecute() && File(SYSTEM_SH).canExecute()
            val command = if (grouped) listOf(SETSID, SYSTEM_SH, "-c", supervisor, "pocketdsh") + args else args
            val proc = ProcessBuilder(command).directory(directory).redirectErrorStream(mergeError).apply {
                val vars = environment()
                if (env != null) {
                    vars.clear()
                    vars.putAll(env)
                }
                vars.remove("ENV")
                vars.remove("BASH_ENV")
            }.start()
            if (!grouped) return ShellProcess(proc, null)
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                val header = StringBuilder()
                while (true) {
                    check(proc.isAlive && System.nanoTime() < deadline) { "Could not initialize a private process group." }
                    if (proc.inputStream.available() == 0) {
                        Thread.sleep(5)
                        continue
                    }
                    val c = proc.inputStream.read()
                    if (c == 10) break
                    check(c in 48..57 && header.length < 10) { "Invalid native shell handshake." }
                    header.append(c.toChar())
                }
                val pid = header.toString().toInt()
                check(ownsGroup(pid)) { "Could not verify the native process group." }
                proc.outputStream.write("go\n".toByteArray())
                proc.outputStream.flush()
                return ShellProcess(proc, pid)
            } catch (e: Throwable) {
                proc.destroyForcibly()
                throw e
            }
        }
    }
}
