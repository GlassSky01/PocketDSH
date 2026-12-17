package app.pocketdsh

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale

/** The two-line DTSTART/RRULE subset used by DSH. Work in local wall time
 * through selection and BYSETPOS, then resolve a single valid instant per time.
 * Infinite rules seek by whole recurrence periods instead of replaying years. */
internal class ScheduleRule(raw: String) {
    data class Window(val latest: Long, val next: Long?)
    private data class Day(val day: DayOfWeek, val nth: Int)
    private enum class Frequency(val unit: ChronoUnit, val cycle: Long) {
        MINUTELY(ChronoUnit.MINUTES, 210379680), HOURLY(ChronoUnit.HOURS, 3506328),
        DAILY(ChronoUnit.DAYS, 146097), WEEKLY(ChronoUnit.WEEKS, 20871),
        MONTHLY(ChronoUnit.MONTHS, 4800), YEARLY(ChronoUnit.YEARS, 400)
    }

    companion object {
        private val basic = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT)
        private val local = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssxxx", Locale.ROOT)
        private val instant = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
            .withZone(ZoneOffset.UTC)
        private val lastWall = LocalDateTime.of(9999, 12, 31, 23, 59, 59)
        private val lastInstant = lastWall.toInstant(ZoneOffset.UTC).toEpochMilli() + 999
        private val words = listOf("MO","TU","WE","TH","FR","SA","SU")
        private val fields = setOf("FREQ","INTERVAL","COUNT","UNTIL","WKST","BYDAY","BYSECOND","BYMINUTE",
            "BYHOUR","BYMONTHDAY","BYMONTH","BYYEARDAY","BYWEEKNO","BYSETPOS")

        fun utc(epoch: Long): String = instant.format(Instant.ofEpochMilli(epoch))
        private fun parseTime(value: String): LocalDateTime {
            require(value.matches(Regex("[0-9]{8}T[0-9]{6}"))) { "Expected YYYYMMDDTHHMMSS." }
            return LocalDateTime.parse(value, basic).also { require(it.year >= 100) }
        }
        private fun weekday(word: String) = DayOfWeek.of(1 + words.indexOf(word))
        private fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)
    }

    val expression: String
    val zone: ZoneId
    private val start: LocalDateTime
    private val base: LocalDateTime
    private val frequency: Frequency
    private val every: Long
    private val count: Int?
    private val until: Long
    private val week: WeekFields
    private val days: List<Day>?
    private val plain: Set<DayOfWeek>
    private val ordinals: List<Day>
    private val months: Set<Int>?
    private val monthDays: Set<Int>?
    private val yearDays: Set<Int>?
    private val weekNos: Set<Int>?
    private val positions: Set<Int>?
    private val hours: List<Int>
    private val minutes: List<Int>
    private val second: Int
    private val lastIndex: Long
    private val emptyLimit: Long

    init {
        require(raw.length <= 8192)
        val lines = raw.trim().lines().map { it.trim() }
        require(lines.size == 2 && lines[1].startsWith("RRULE:")) { "Expected DTSTART and RRULE lines." }
        expression = lines.joinToString("\n")
        val first = lines.first()
        when {
            first.startsWith("DTSTART:") && first.endsWith('Z') -> {
                zone = ZoneId.of("UTC")
                start = parseTime(first.substringAfter(':').dropLast(1))
            }
            first.startsWith("DTSTART;TZID=") -> {
                val zoneName = first.substringAfter('=').substringBefore(':')
                require(zoneName in ZoneId.getAvailableZoneIds() || zoneName == "UTC") { "Expected IANA TZID." }
                zone = ZoneId.of(zoneName)
                start = parseTime(first.substringAfter(':'))
            }
            else -> error("DTSTART requires UTC with Z or an explicit TZID.")
        }
        require(epoch(start) != null) { "DTSTART does not exist in this time zone." }
        val parts = mutableMapOf<String, String>()
        for (part in lines[1].substringAfter(':').split(';')) {
            val key = part.substringBefore('=')
            val value = part.substringAfter('=', "")
            require(key in fields && value.isNotBlank() && parts.put(key, value) == null) { "Invalid RRULE field $key." }
        }
        frequency = Frequency.valueOf(parts.getValue("FREQ"))
        val weekStart = weekday(parts["WKST"] ?: "MO")
        week = WeekFields.of(weekStart, 4)
        fun positive(key: String, max: Long): Long? = parts[key]?.let { text ->
            require(text.matches(Regex("[0-9]+")) && text.toLong() in 1..max) { "Invalid $key." }
            text.toLong()
        }
        every = positive("INTERVAL", 9_007_199_254_740_991) ?: 1
        count = positive("COUNT", 1000)?.toInt()
        until = parts["UNTIL"]?.let {
            require(count == null && it.endsWith("Z")) { "UNTIL must use UTC and cannot have COUNT." }
            parseTime(it.dropLast(1)).toInstant(ZoneOffset.UTC).toEpochMilli()
        } ?: lastInstant
        fun numbers(key: String, min: Int, max: Int): Set<Int>? = parts[key]?.let { values ->
            val pattern = if (min < 0) Regex("[+-]?[0-9]+") else Regex("[0-9]+")
            val list = values.split(',').map {
                require(it.matches(pattern) && it.toInt() in min..max && (min >= 0 || it.toInt() != 0)) { "Invalid $key." }
                it.toInt()
            }
            list.toSet().also { require(it.size == list.size) { "Duplicate $key." } }
        }
        require(frequency >= Frequency.DAILY || parts.keys.none { it.startsWith("BY") }) {
            "MINUTELY and HOURLY do not accept BY parts."
        }
        hours = numbers("BYHOUR", 0, 23)?.sorted() ?: listOf(start.hour)
        minutes = numbers("BYMINUTE", 0, 59)?.sorted() ?: listOf(start.minute)
        second = numbers("BYSECOND", 0, 59)?.single() ?: start.second
        weekNos = numbers("BYWEEKNO", -53, 53)
        yearDays = numbers("BYYEARDAY", -366, 366)
        positions = numbers("BYSETPOS", -366, 366)
        val default = listOf("BYDAY", "BYMONTHDAY", "BYYEARDAY", "BYWEEKNO").none(parts::containsKey)
        months = numbers("BYMONTH", 1, 12) ?: if (default && frequency == Frequency.YEARLY) setOf(start.monthValue) else null
        monthDays = numbers("BYMONTHDAY", -31, 31) ?: if (default && frequency >= Frequency.MONTHLY) setOf(start.dayOfMonth) else null
        days = parts["BYDAY"]?.split(',')?.map {
            require(it.matches(Regex("(?:[+-]?[1-9][0-9]?)?[A-Z]{2}"))) { "Invalid BYDAY." }
            Day(weekday(it.takeLast(2)), it.dropLast(2).ifEmpty { "0" }.toInt().also { n -> require(n in -53..53) })
        } ?: if (frequency == Frequency.WEEKLY) listOf(Day(start.dayOfWeek, 0)) else null
        require(days == null || days.distinct().size == days.size)
        plain = days.orEmpty().filter { it.nth == 0 }.map { it.day }.toSet()
        ordinals = days.orEmpty().filter { it.nth != 0 }
        require(frequency == Frequency.YEARLY || weekNos == null && yearDays == null)
        require(frequency >= Frequency.MONTHLY || monthDays == null)
        require(days.orEmpty().none { it.nth != 0 } || frequency >= Frequency.MONTHLY && weekNos == null)
        validateDensity()
        val date = start.toLocalDate()
        base = when (frequency) {
            Frequency.MINUTELY, Frequency.HOURLY -> start
            Frequency.DAILY -> date.atStartOfDay()
            Frequency.WEEKLY -> date.with(TemporalAdjusters.previousOrSame(weekStart)).atStartOfDay()
            Frequency.MONTHLY -> date.withDayOfMonth(1).atStartOfDay()
            Frequency.YEARLY -> date.withDayOfYear(1).atStartOfDay()
        }
        lastIndex = frequency.unit.between(base, lastWall) / every
        emptyLimit = frequency.cycle / gcd(every, frequency.cycle) + 1
    }

    private fun validateDensity() {
        fun selectors(factor: Int) = days?.sumOf { if (it.nth == 0) factor else 1 } ?: 366
        val length = when (frequency) {
            Frequency.MINUTELY, Frequency.HOURLY, Frequency.DAILY -> 1
            Frequency.WEEKLY -> minOf(7, selectors(1))
            Frequency.MONTHLY -> minOf(31, monthDays?.size ?: 31, selectors(5))
            Frequency.YEARLY -> {
                val m = months?.size ?: 12
                minOf(366, m * 31, yearDays?.size ?: 366, m * (monthDays?.size ?: 31), 9 * (weekNos?.size ?: 53),
                    if (months == null) selectors(53) else m * selectors(5))
            }
        }
        val size = length * hours.size * minutes.size
        require(size <= 10080) { "More than 10080 candidates in a recurrence period." }
        require(positions == null || size > 1 && positions.size <= 31 && positions.all { it in -size..size }) {
            "Invalid or ineffective BYSETPOS."
        }
    }

    private fun epoch(wall: LocalDateTime): Long? {
        val offset = zone.rules.getValidOffsets(wall).firstOrNull() ?: return null
        return wall.toInstant(offset).toEpochMilli().takeIf { it <= lastInstant }
    }

    fun localTime(epoch: Long): String = local.format(Instant.ofEpochMilli(epoch).atZone(zone))

    private fun matches(date: LocalDate): Boolean {
        fun selected(keys: Set<Int>, position: Int, length: Int) =
            position in keys || position - length - 1 in keys
        if (months != null && date.monthValue !in months) return false
        if (monthDays != null && !selected(monthDays, date.dayOfMonth, date.lengthOfMonth())) return false
        if (yearDays != null && !selected(yearDays, date.dayOfYear, date.lengthOfYear())) return false
        if (weekNos != null) {
            val number = week.weekOfWeekBasedYear()
            if (!selected(weekNos, date.get(number), date.range(number).maximum.toInt())) return false
        }
        // Desktop rrule applies ordinary weekdays and ordinal weekdays as
        // separate filters if the rule contains both forms.
        if (plain.isNotEmpty() && date.dayOfWeek !in plain) return false
        if (ordinals.isEmpty()) return true
        val yearly = frequency == Frequency.YEARLY && months == null
        val position = if (yearly) date.dayOfYear else date.dayOfMonth
        val length = if (yearly) date.lengthOfYear() else date.lengthOfMonth()
        return ordinals.any { selector ->
            selector.day == date.dayOfWeek && (selector.nth == (position - 1) / 7 + 1 ||
                selector.nth == -1 - (length - position) / 7)
        }
    }

    private fun period(index: Long): Sequence<Long> = sequence {
        val wall = base.plus(index * every, frequency.unit)
        if (frequency < Frequency.DAILY) {
            val value = epoch(wall)
            if (value != null && value <= until) yield(value)
            return@sequence
        }
        val first = wall.toLocalDate()
        val length = when (frequency) {
            Frequency.WEEKLY -> 7
            Frequency.MONTHLY -> first.lengthOfMonth()
            Frequency.YEARLY -> first.lengthOfYear()
            else -> 1
        }
        val skip = if (index == 0L && frequency == Frequency.WEEKLY)
            ChronoUnit.DAYS.between(first, start.toLocalDate()).toInt() else 0
        val dates = mutableListOf<LocalDate>()
        for (offset in skip until length) {
            val date = first.plusDays(offset.toLong())
            if (matches(date)) dates.add(date)
        }
        val slots = hours.size * minutes.size
        val size = dates.size * slots
        val indexes = positions?.map { if (it > 0) it - 1 else size + it }
            ?.filter { it in 0 until size }?.distinct()?.sorted() ?: (0 until size)
        for (i in indexes) {
            val candidate = dates[i / slots].atTime(hours[(i % slots) / minutes.size], minutes[i % minutes.size], second)
            if (candidate < start || candidate > lastWall) continue
            val value = epoch(candidate) ?: continue
            if (value > until) break
            yield(value)
        }
    }

    private fun seek(epoch: Long): Long {
        val instant = Instant.ofEpochMilli(epoch)
        var wall = LocalDateTime.ofInstant(instant, zone)
        // During the second half of a repeated hour all ambiguous wall times
        // have already occurred using the earlier offset.
        val transition = zone.rules.getTransition(wall)
        if (transition != null && transition.isOverlap && instant >= transition.instant) {
            wall = transition.dateTimeBefore.minusSeconds(1)
        }
        return (frequency.unit.between(base, wall) / every).coerceIn(0, lastIndex)
    }

    private fun window(floor: Long, after: Long): Window {
        var latest = floor
        val last = seek(until)
        var index = if (count == null) seek(minOf(after, until)) else 0
        var empty = 0L
        var emitted = 0
        if (count == null && floor != Long.MIN_VALUE) {
            // Search back only as far as the committed occurrence. A rule
            // with no matches repeats after one Gregorian cycle.
            var previous = index
            val low = seek(floor)
            while (previous >= low && index - previous <= emptyLimit) {
                val due = period(previous).lastOrNull { it <= after }
                if (due != null) { latest = maxOf(latest, due); break }
                previous--
            }
        }
        while (index <= last && empty <= emptyLimit) {
            empty++
            for (candidate in period(index)) {
                empty = 0
                if (candidate > after) return Window(latest, candidate)
                latest = maxOf(latest, candidate)
                if (count != null && ++emitted >= count) return Window(latest, null)
            }
            index++
        }
        return Window(latest, null)
    }

    fun next(after: Long): Long? = if (after >= until) null else window(Long.MIN_VALUE, after).next

    fun resolve(scheduledAt: Long, now: Long): Window {
        require(now >= scheduledAt)
        return window(scheduledAt, now)
    }
}
