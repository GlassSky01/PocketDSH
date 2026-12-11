package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** Samples the same wall clock across the native steps in a single request. */
internal class WorkspaceTimeContext(options: JSONObject) {
    private val interval = options.optLong("refreshIntervalMs", 600_000)
    private val turn = options.getInt("turn")
    val firstStep = options.getInt("firstStep")
    private var lastInjection = options.nonNullLong("lastInjectionAt")
    private var lastInTurn = options.nonNullLong("lastTurnInjectionAt")
    private val lastMessage = options.nonNullLong("lastMessageAt")
    private val zones = options.optJSONArray("browserTimeZones")?.let { input ->
        (0 until input.length()).map { input.getString(it) }.toSortedSet().toList()
    }.orEmpty()
    private val zone = ZoneId.of(zones.singleOrNull() ?: options.optString("timeZone")
        .ifBlank { ZoneId.systemDefault().id })
    private val formatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssxxx", Locale.ROOT).withZone(zone)

    data class Reading(val at: Long, val step: Int, val text: String) {
        fun event() = JSONObject().put("type", "pocketdsh_context").put("context", JSONObject()
            .put("id", UUID.randomUUID().toString()).put("clockStep", step).put("at", at).put("text", text)
            .put("source", JSONObject().put("kind", "time-context").put("form", "snapshot")
                .put("sections", JSONArray().put(JSONObject().put("name", "time-context").put("text", text)))))
    }

    fun sample(step: Int, now: Long = System.currentTimeMillis()): Reading? {
        val last = lastInjection
        if (last != null && now >= last && now - last < interval) return null
        val previous = if (step == 1) lastMessage else lastInTurn
        val label = if (step == 1) "model-visible message" else "step context"
        val timestamp = formatter.format(Instant.ofEpochMilli(now))
        val policy = if (zones.size == 1) {
            "Browser time zone for this request: ${zone.id}. Interpret otherwise-unqualified dates and times in this zone."
        } else {
            val description = if (zones.isEmpty()) "unavailable"
                else "mixed " + JSONArray(zones).toString().replace("\\/", "/")
            "Browser time zone for this request: $description. Ask the user to clarify otherwise-unqualified dates and times."
        }
        val elapsed = if (previous == null) "unavailable" else elapsed((now - previous).coerceAtLeast(0) / 1000)
        lastInjection = now
        lastInTurn = now
        return Reading(now, step, "Time sampled while preparing turn $turn, step $step: $timestamp[${zone.id}]\n" +
            "$policy\nElapsed since the preceding $label: $elapsed.")
    }

    private fun JSONObject.nonNullLong(key: String): Long? = if (isNull(key)) null else getLong(key)

    private fun elapsed(seconds: Long): String = buildList {
        val days = seconds / 86400
        val hours = seconds / 3600 % 24
        val minutes = seconds / 60 % 60
        if (days > 0) add("${days}d")
        if (hours > 0) add("${hours}h")
        if (minutes > 0) add("${minutes}m")
        add("${seconds % 60}s")
    }.joinToString(" ")
}
