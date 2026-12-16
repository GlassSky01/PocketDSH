package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// Match the three concurrent search slots. No writes run on these workers.
private const val WIDTH = 3
// A stalled provider can ignore interruption. Under saturation, run on the
// requesting agent thread rather than queuing behind another conversation.
private val readers = ThreadPoolExecutor(0, WIDTH, 30, TimeUnit.SECONDS, SynchronousQueue(), { task ->
    Thread(task, "PocketDSH-read-tool").apply { isDaemon = true }
}, ThreadPoolExecutor.CallerRunsPolicy())

/** Start independent reads together. Publish in model order, with exclusive calls as barriers. */
internal fun <C, A, R> runToolBatches(calls: List<C>, parallel: (C) -> Boolean, begin: (C) -> A,
                                     execute: (C) -> R, active: () -> Unit, publish: (C, A, R) -> Unit) {
    var i = 0
    while (i < calls.size) {
        active()
        var end = i
        while (end < calls.size && end - i < WIDTH && parallel(calls[end])) end++
        if (end <= i + 1) {
            val call = calls[i++]
            val activity = begin(call)
            val result = execute(call)
            active()
            publish(call, activity, result)
            continue
        }
        val batch = calls.subList(i, end)
        val activities = batch.map(begin)
        val jobs = mutableListOf<java.util.concurrent.Future<R>>()
        try {
            for (call in batch) {
                active()
                jobs.add(readers.submit<R> { execute(call) })
            }
            for ((index, job) in jobs.withIndex()) {
                while (true) {
                    active()
                    val result = try {
                        job.get(100, TimeUnit.MILLISECONDS)
                    } catch (_: TimeoutException) {
                        continue
                    }
                    active()
                    publish(batch[index], activities[index], result)
                    break
                }
            }
        } finally {
            jobs.forEach { it.cancel(true) }
        }
        i = end
    }
}

internal class ToolRepeats {
    private var previous: Pair<String, String>? = null
    private var count = 0

    private fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
            JSONObject.quote(it) + ":" + canonical(value.opt(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.opt(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    fun observe(name: String, args: JSONObject?): String? {
        when (name) {
            "todo_write", "team_task_update", "update_goal" -> return null
            "wait_agent", "job_output", "ask_user_question" -> {
                previous = null
                return null
            }
        }
        val key = name to canonical(args)
        count = if (previous == key) count + 1 else 1
        previous = key
        return when (count) {
            3 -> "You are repeating the same tool call. Review the previous result and try a different approach or arguments."
            5, 8 -> "Repeated tool call detected: $name, consecutive_calls: $count, arguments: " +
                key.second.take(500) + "\nUse the latest result and change approach before calling again."
            else -> null
        }
    }
}
