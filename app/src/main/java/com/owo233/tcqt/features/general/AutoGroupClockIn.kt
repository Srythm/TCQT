package com.owo233.tcqt.features.general

import com.owo233.tcqt.annotations.RegisterAction
import com.owo233.tcqt.api.Feature
import com.owo233.tcqt.api.Requires
import com.owo233.tcqt.core.action.ActionProcess
import com.owo233.tcqt.core.config.ContactTargetSelection
import com.owo233.tcqt.core.env.isFlagEnabled
import com.owo233.tcqt.core.env.loadOrThrow
import com.owo233.tcqt.core.hook.paramCount
import com.owo233.tcqt.core.log.Log
import com.owo233.tcqt.host.QQInterfaces
import com.owo233.tcqt.host.service.DailyTaskScheduler
import com.owo233.tcqt.host.service.TimeOfDay
import com.owo233.tcqt.host.service.encodeDoneKeys
import com.owo233.tcqt.host.service.parseDoneKeys
import com.owo233.tcqt.host.service.parseTimeOfDay
import com.owo233.tcqt.host.service.serverNowMillis
import com.owo233.tcqt.host.service.todayDateKey
import com.owo233.tcqt.host.service.todayTargetMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

@RegisterAction(processes = [ActionProcess.MAIN])
object AutoGroupClockIn : Feature(
    key = "auto_group_clock_in",
    name = "自动群打卡",
    desc = "每日定时自动完成已选群聊打卡，并在错过时间后于启动时补打。",
    requires = Requires(host = Requires.Host.QQOnly),
) {
    private const val TASK_ID = "auto_group_clock_in"
    private const val HANDLER_CLASS = "com.tencent.mobileqq.troop.clockin.handler.TroopClockInHandler"
    private const val IDX_COMPENSATE = 0
    private const val IDX_RETRY = 1
    private const val OPT_COMPENSATE = 1 shl IDX_COMPENSATE
    private val DEFAULT_TIME = TimeOfDay(0, 0, 5)

    private val targets by contactPickerOption(
        settingKey = "targets",
        name = "打卡群聊",
        desc = "仅群聊生效，已选好友会被忽略",
    )

    private val triggerTime by stringOption(
        settingKey = "time",
        name = "打卡时间",
        defaultValue = "00:00:05",
        desc = "24 小时制 HH:mm:ss，默认 00:00:05",
        placeholder = "00:00:05",
    )

    private val runOptions by multiIntOption(
        settingKey = "options",
        name = "运行选项",
        defaultValue = OPT_COMPENSATE,
        options = listOf("启动时补打当日未打卡群", "准点打卡 1 秒后重试一次"),
    )

    private var doneState by stringOption(
        settingKey = "done_state",
        name = "打卡状态",
        defaultValue = "",
        isHide = true,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)

    private val handlerClass: Class<*> by lazy { loadOrThrow(HANDLER_CLASS) }
    private val clockInMethod: Method by lazy {
        handlerClass.declaredMethods.firstOrNull {
            it.returnType == Void.TYPE &&
                it.paramCount == 2 &&
                it.parameterTypes[0] == String::class.java &&
                it.parameterTypes[1] == String::class.java
        }?.apply { isAccessible = true }
            ?: error("TroopClockInHandler clockIn method not found")
    }

    override fun install() {
        DailyTaskScheduler.registerDaily(
            context = hostApp,
            taskId = TASK_ID,
            timeProvider = { parseTimeOfDay(triggerTime, DEFAULT_TIME) },
            action = { executeClockIn(allowRetry = runOptions.isFlagEnabled(IDX_RETRY)) },
        )

        if (runOptions.isFlagEnabled(IDX_COMPENSATE)) {
            scope.launch {
                runCatching {
                    delay(8_000L)
                    val now = serverNowMillis()
                    val targetToday = todayTargetMillis(parseTimeOfDay(triggerTime, DEFAULT_TIME), now)
                    if (QQInterfaces.isLogin && now >= targetToday) {
                        executeClockIn(allowRetry = false)
                    }
                }.onFailure {
                    Log.e("AutoGroupClockIn startup compensation failed", it)
                }
            }
        }
    }

    private suspend fun executeClockIn(allowRetry: Boolean) {
        if (!running.compareAndSet(false, true)) return
        try {
            if (!QQInterfaces.isLogin) return
            val groupCodes = ContactTargetSelection.parse(targets).groupCodes
            if (groupCodes.isEmpty()) return

            val today = todayDateKey()
            val uin = QQInterfaces.currentUin
            if (uin.isBlank()) return

            val done = parseDoneKeys(doneState, today, uin).toMutableSet()
            val pending = groupCodes.filterNot { it in done }
            if (pending.isEmpty()) return

            val handler = QQInterfaces.appRuntime.getBusinessHandler(handlerClass.name)
                ?: run {
                    Log.e("AutoGroupClockIn handler is null")
                    return
                }

            pending.forEachIndexed { index, groupCode ->
                val ok = runCatching {
                    clockInMethod.invoke(handler, groupCode, uin)
                }.onFailure {
                    Log.e("AutoGroupClockIn failed for $groupCode", it)
                }.isSuccess

                if (ok) {
                    done.add(groupCode)
                    doneState = encodeDoneKeys(today, uin, done)
                }
                if (index < pending.lastIndex) {
                    delay(Random.nextLong(800L, 1_501L))
                }
            }

            if (allowRetry) {
                delay(1_000L)
                pending.forEachIndexed { index, groupCode ->
                    runCatching {
                        clockInMethod.invoke(handler, groupCode, uin)
                    }.onFailure {
                        Log.e("AutoGroupClockIn retry failed for $groupCode", it)
                    }
                    if (index < pending.lastIndex) {
                        delay(Random.nextLong(500L, 1_001L))
                    }
                }
            }
        } finally {
            running.set(false)
        }
    }
}
