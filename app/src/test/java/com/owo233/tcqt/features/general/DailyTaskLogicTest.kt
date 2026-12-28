package com.owo233.tcqt.features.general

import com.owo233.tcqt.host.service.TimeOfDay
import com.owo233.tcqt.host.service.computeNextTriggerMillis
import com.owo233.tcqt.host.service.encodeDoneKeys
import com.owo233.tcqt.host.service.parseDoneKeys
import com.owo233.tcqt.host.service.parseTimeOfDay
import com.owo233.tcqt.host.service.todayDateKey
import com.owo233.tcqt.host.service.todayTargetMillis
import java.util.Calendar
import java.util.TimeZone
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DailyTaskLogicTest {

    @Test
    fun `parseTimeOfDay supports HHmmss and HHmm and falls back on invalid input`() {
        val fallback = TimeOfDay(0, 0, 5)
        assertEquals(TimeOfDay(7, 30, 15), parseTimeOfDay("07:30:15", fallback))
        assertEquals(TimeOfDay(23, 59, 0), parseTimeOfDay(" 23:59 ", fallback))
        assertEquals(fallback, parseTimeOfDay("", fallback))
        assertEquals(fallback, parseTimeOfDay("24:00:00", fallback))
        assertEquals(fallback, parseTimeOfDay("12:60:00", fallback))
        assertEquals(fallback, parseTimeOfDay("12:00:60", fallback))
        assertEquals(fallback, parseTimeOfDay("invalid", fallback))
        assertEquals(fallback, parseTimeOfDay("12", fallback))
    }

    @Test
    fun `computeNextTriggerMillis schedules same day before target and next day after`() {
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        val target = TimeOfDay(8, 0, 0)

        val before = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 25, 7, 59, 59)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val expectedSameDay = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 25, 8, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals(expectedSameDay, computeNextTriggerMillis(target, before, tz))
        assertEquals(expectedSameDay, todayTargetMillis(target, before, tz))

        val expectedNextDay = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 26, 8, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals(expectedNextDay, computeNextTriggerMillis(target, expectedSameDay, tz))
        assertEquals(expectedNextDay, computeNextTriggerMillis(target, expectedSameDay + 1_000L, tz))
    }

    @Test
    fun `done state encodes and resets cleanly by date and uin`() {
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        val now = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 25, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val today = todayDateKey(now, tz)
        assertEquals("2026-12-25", today)

        val encoded = encodeDoneKeys(today, "123456", setOf("g:200", "g:100", "f:u_abc"))
        assertEquals("2026-12-25|123456|f:u_abc,g:100,g:200", encoded)
        assertEquals(setOf("f:u_abc", "g:100", "g:200"), parseDoneKeys(encoded, today, "123456"))
        assertEquals(emptySet(), parseDoneKeys(encoded, "2026-12-26", "123456"))
        assertEquals(emptySet(), parseDoneKeys(encoded, today, "654321"))
        assertEquals(emptySet(), parseDoneKeys("", today, "123456"))
        assertEquals(emptySet(), parseDoneKeys("corrupt", today, "123456"))
    }

    @Test
    fun `pickSparkMessage filters blanks and falls back safely`() {
        assertEquals("续火", pickSparkMessage(""))
        assertEquals("续火", pickSparkMessage("   \n\t\n  "))
        assertEquals("早安", pickSparkMessage("  早安  "))

        val options = setOf("早安", "打卡", "续火啦")
        val raw = "\n 早安 \n\n 打卡 \n  \n 续火啦 \n"
        val picked = pickSparkMessage(raw, Random(42))
        assertTrue(picked in options)
    }

    @Test
    fun `isClockInResponseSuccess verifies errCode retCode and doneDesc`() {
        assertTrue(isClockInResponseSuccess(errCode = 0, retCode = 0, doneDesc = ""))
        assertTrue(isClockInResponseSuccess(errCode = 0, retCode = null, doneDesc = ""))
        assertTrue(isClockInResponseSuccess(errCode = 0, retCode = 1001, doneDesc = "今日已打卡"))
        assertTrue(!isClockInResponseSuccess(errCode = 0, retCode = 4, doneDesc = ""))
        assertTrue(!isClockInResponseSuccess(errCode = 2, retCode = 0, doneDesc = "今日已打卡"))
        assertTrue(!isClockInResponseSuccess(errCode = -1, retCode = null, doneDesc = ""))
    }
}
