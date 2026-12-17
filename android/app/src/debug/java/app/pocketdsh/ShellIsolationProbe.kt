package app.pocketdsh

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Parcel
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.concurrent.TimeUnit

/** Debug fixture only. Never accepts executable code from the caller. */
class ShellIsolationProbe : Service() {
    override fun onBind(intent: Intent) = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != FIRST_CALL_TRANSACTION || reply == null) return super.onTransact(code, data, reply, flags)
            val path = requireNotNull(data.readString())
            val input = requireNotNull(data.readFileDescriptor()).use {
                val bytes = ByteArray(64)
                bytes.copyOf(Os.read(it.fileDescriptor, bytes, 0, bytes.size))
            }
            val socketErrno = try {
                Os.close(Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0))
                0
            } catch (e: ErrnoException) { e.errno }
            val output = runCatching {
                val child = ProcessBuilder("/system/bin/sh", "-c",
                    """if /system/bin/cat "$1" >/dev/null 2>&1; then echo exposed; else echo blocked; fi
                       if ( : >> "$1" ) 2>/dev/null; then echo writable; else echo denied; fi
                       /system/bin/cat""", "probe", path).directory(File("/")).redirectErrorStream(true).start()
                try {
                    child.outputStream.use { it.write(input) }
                    check(child.waitFor(3, TimeUnit.SECONDS))
                    child.inputStream.bufferedReader().use { it.readText() }
                } finally { child.destroyForcibly() }
            }.getOrElse { it.toString() }
            reply.writeNoException()
            reply.writeInt(Process.myUid())
            reply.writeInt(socketErrno)
            reply.writeString(output)
            return true
        }
    }
}
