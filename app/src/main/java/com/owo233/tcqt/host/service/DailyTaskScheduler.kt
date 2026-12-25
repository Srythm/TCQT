package com.owo233.tcqt.host.service

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import com.owo233.tcqt.core.log.Log
import com.owo233.tcqt.host.QQInterfaces
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class TimeOfDay(
    val hour: Int,
    val minute: Int,
    val second: Int,
)

internal fun parseTimeOfDay(raw: String, fallback: TimeOfDay): TimeOfDay {
    val parts = raw.trim().split(':')
    if (parts.size != 2 && parts.size != 3) return fallback
    val hour = parts[0].toIntOrNull() ?: return fallback
    val minute = parts[1].toIntOrNull() ?: return fallback
    val second = if (parts.size == 3) parts[2].toIntOrNull() ?: return fallback else 0
    if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return fallback
    return TimeOfDay(hour, minute, second)
}

internal fun todayTargetMillis(
    time: TimeOfDay,
    nowMillis: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
): Long {
    val cal = Calendar.getInstance(timeZone).apply {
        timeInMillis = nowMillis
        set(Calendar.HOUR_OF_DAY, time.hour)
        set(Calendar.MINUTE, time.minute)
        set(Calendar.SECOND, time.second)
        set(Calendar.MILLISECOND, 0)
    }
    return cal.timeInMillis
}

internal fun computeNextTriggerMillis(
    time: TimeOfDay,
    nowMillis: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
): Long {
    val cal = Calendar.getInstance(timeZone).apply {
        timeInMillis = todayTargetMillis(time, nowMillis, timeZone)
    }
    if (cal.timeInMillis <= nowMillis) {
        cal.add(Calendar.DAY_OF_YEAR, 1)
    }
    return cal.timeInMillis
}

internal fun serverNowMillis(): Long =
    QQInterfaces.getServiceTime().takeIf { it > 0L } ?: System.currentTimeMillis()

internal fun todayDateKey(
    nowMillis: Long = serverNowMillis(),
    timeZone: TimeZone = TimeZone.getDefault(),
): String {
    val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    sdf.timeZone = timeZone
    return sdf.format(Date(nowMillis))
}

internal fun parseDoneKeys(raw: String, today: String, uin: String): Set<String> {
    if (raw.isBlank() || today.isBlank() || uin.isBlank()) return emptySet()
    val parts = raw.split('|', limit = 3)
    if (parts.size != 3) return emptySet()
    if (parts[0] != today || parts[1] != uin) return emptySet()
    if (parts[2].isBlank()) return emptySet()
    return parts[2].split(',').filterTo(linkedSetOf()) { it.isNotBlank() }
}

internal fun encodeDoneKeys(today: String, uin: String, keys: Set<String>): String {
    val body = keys.filter { it.isNotBlank() }.sorted().joinToString(",")
    return "$today|$uin|$body"
}

internal object DailyTaskScheduler {
    private const val ALARM_REQUEST_CODE = 0x5443
    private const val PRE_WAKE_MS = 15_000L
    private const val DUE_WINDOW_MS = PRE_WAKE_MS + 10_000L
    private const val WAKELOCK_TIMEOUT_MS = 45_000L
    private const val WAKELOCK_TAG = "TCQT:DailyTaskScheduler"

    private data class RegisteredTask(
        val taskId: String,
        val timeProvider: () -> TimeOfDay,
        @Volatile var nextTargetMillis: Long,
        val action: suspend () -> Unit,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tasks = ConcurrentHashMap<String, RegisteredTask>()
    private val receiverRegistered = AtomicBoolean(false)
    private val alarmHandling = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var alarmAction: String = ""

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == alarmAction) {
                onAlarmTriggered(context.applicationContext)
            }
        }
    }

    fun registerDaily(
        context: Context,
        taskId: String,
        timeProvider: () -> TimeOfDay,
        action: suspend () -> Unit,
    ) {
        val appCtx = context.applicationContext
        appContext = appCtx
        ensureReceiverRegistered(appCtx)

        val nextMillis = computeNextTriggerMillis(timeProvider(), serverNowMillis())
        tasks[taskId] = RegisteredTask(taskId, timeProvider, nextMillis, action)
        scheduleNextAlarm(appCtx)
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun ensureReceiverRegistered(context: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) return
        val action = "${context.packageName}.tcqt.DAILY_TASK_ALARM"
        alarmAction = action
        val filter = IntentFilter(action)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
        }.onFailure {
            receiverRegistered.set(false)
            Log.e("DailyTaskScheduler registerReceiver failed", it)
        }
    }

    private fun scheduleNextAlarm(context: Context) {
        val earliest = tasks.values.minOfOrNull { it.nextTargetMillis } ?: return
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

        val nowLocal = System.currentTimeMillis()
        val serverOffset = serverNowMillis() - nowLocal
        val triggerLocal = (earliest - serverOffset - PRE_WAKE_MS).coerceAtLeast(nowLocal + 1_000L)

        val intent = Intent(alarmAction).setPackage(context.packageName)
        val pi = PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        if (canExact) {
            val exactOk = runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerLocal, pi)
            }.isSuccess
            if (exactOk) return
        }
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerLocal, pi)
        }.onFailure {
            Log.e("DailyTaskScheduler scheduleAlarm failed", it)
        }
    }

    private fun onAlarmTriggered(context: Context) {
        if (!alarmHandling.compareAndSet(false, true)) return
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)?.apply {
            setReferenceCounted(false)
            runCatching { acquire(WAKELOCK_TIMEOUT_MS) }
        }

        scope.launch {
            try {
                while (true) {
                    val now = serverNowMillis()
                    val due = tasks.values
                        .filter { it.nextTargetMillis - now <= DUE_WINDOW_MS }
                        .sortedBy { it.nextTargetMillis }
                    if (due.isEmpty()) break

                    val target = due.first().nextTargetMillis
                    val waitMs = target - serverNowMillis()
                    if (waitMs > 0L) {
                        delay(waitMs)
                    }

                    val firedAt = serverNowMillis()
                    val ready = due.filter { it.nextTargetMillis <= firedAt + 500L }
                    ready.forEach { task ->
                        task.nextTargetMillis = computeNextTriggerMillis(task.timeProvider(), firedAt + 1_000L)
                        scope.launch {
                            runCatching { task.action() }
                                .onFailure { Log.e("DailyTaskScheduler task failed: ${task.taskId}", it) }
                        }
                    }
                }
            } finally {
                if (wakeLock != null && wakeLock.isHeld) {
                    runCatching { wakeLock.release() }
                }
                alarmHandling.set(false)
                appContext?.let(::scheduleNextAlarm)
            }
        }
    }
}
