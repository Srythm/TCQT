package com.owo233.tcqt.features.general

import com.owo233.tcqt.annotations.RegisterAction
import com.owo233.tcqt.api.Feature
import com.owo233.tcqt.api.Requires
import com.owo233.tcqt.core.action.ActionProcess
import com.owo233.tcqt.core.config.ContactTargetSelection
import com.owo233.tcqt.core.env.isFlagEnabled
import com.owo233.tcqt.core.log.Log
import com.owo233.tcqt.host.QQInterfaces
import com.owo233.tcqt.host.service.ContactHelper
import com.owo233.tcqt.host.service.DailyTaskScheduler
import com.owo233.tcqt.host.service.TimeOfDay
import com.owo233.tcqt.host.service.encodeDoneKeys
import com.owo233.tcqt.host.service.maple.MapleContact
import com.owo233.tcqt.host.service.parseDoneKeys
import com.owo233.tcqt.host.service.parseTimeOfDay
import com.owo233.tcqt.host.service.serverNowMillis
import com.owo233.tcqt.host.service.todayDateKey
import com.owo233.tcqt.host.service.todayTargetMillis
import com.tencent.mobileqq.qroute.QRoute
import com.tencent.qqnt.kernel.nativeinterface.MsgConstant
import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.kernel.nativeinterface.TextElement
import com.tencent.qqnt.msg.api.IMsgService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.random.Random

internal fun pickSparkMessage(raw: String, random: Random = Random.Default): String {
    val lines = raw.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()
    if (lines.isEmpty()) return "续火"
    return lines[random.nextInt(lines.size)]
}

@RegisterAction(processes = [ActionProcess.MAIN])
object AutoKeepSpark : Feature(
    key = "auto_keep_spark",
    name = "自动续火",
    desc = "每日定时向指定好友和群聊发送续火消息，支持多行随机文案与启动补发。",
    requires = Requires(host = Requires.Host.QQOnly),
) {
    private const val TASK_ID = "auto_keep_spark"
    private const val ELEMENT_TYPE_TEXT = 1
    private const val SEND_TIMEOUT_MS = 10_000L
    private const val IDX_COMPENSATE = 0
    private const val OPT_COMPENSATE = 1 shl IDX_COMPENSATE
    private val DEFAULT_TIME = TimeOfDay(0, 5, 0)

    private data class SparkTarget(
        val stableKey: String,
        val chatType: Int,
        val peerId: String,
    )

    private val targets by contactPickerOption(
        settingKey = "targets",
        name = "续火对象",
        desc = "可同时选择好友与群聊",
    )

    private val messageText by stringOption(
        settingKey = "message",
        name = "续火文案",
        defaultValue = "续火",
        desc = "支持多行输入，每行一条文案，每次随机选取一条发送",
        placeholder = "续火",
    )

    private val triggerTime by stringOption(
        settingKey = "time",
        name = "发送时间",
        defaultValue = "00:05:00",
        desc = "24 小时制 HH:mm:ss，默认 00:05:00",
        placeholder = "00:05:00",
    )

    private val runOptions by multiIntOption(
        settingKey = "options",
        name = "运行选项",
        defaultValue = OPT_COMPENSATE,
        options = listOf("启动时补发当日未续火对象"),
    )

    private var doneState by stringOption(
        settingKey = "done_state",
        name = "续火状态",
        defaultValue = "",
        isHide = true,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)

    override fun install() {
        DailyTaskScheduler.registerDaily(
            context = hostApp,
            taskId = TASK_ID,
            timeProvider = { parseTimeOfDay(triggerTime, DEFAULT_TIME) },
            action = { executeKeepSpark() },
        )

        if (runOptions.isFlagEnabled(IDX_COMPENSATE)) {
            scope.launch {
                runCatching {
                    delay(10_000L)
                    val now = serverNowMillis()
                    val targetToday = todayTargetMillis(parseTimeOfDay(triggerTime, DEFAULT_TIME), now)
                    if (QQInterfaces.isLogin && now >= targetToday) {
                        executeKeepSpark()
                    }
                }.onFailure {
                    Log.e("AutoKeepSpark startup compensation failed", it)
                }
            }
        }
    }

    private suspend fun executeKeepSpark() {
        if (!running.compareAndSet(false, true)) return
        try {
            if (!QQInterfaces.isLogin) return
            val selection = ContactTargetSelection.parse(targets)
            val allTargets = buildList {
                selection.groups.forEach { g ->
                    add(SparkTarget("g:${g.groupCode}", MsgConstant.KCHATTYPEGROUP, g.groupCode))
                }
                selection.friends.forEach { f ->
                    val peerId = f.uid.ifBlank { f.uin }
                    if (peerId.isNotBlank()) {
                        add(SparkTarget("f:${f.uid.ifBlank { peerId }}", MsgConstant.KCHATTYPEC2C, peerId))
                    }
                }
            }
            if (allTargets.isEmpty()) return

            val today = todayDateKey()
            val uin = QQInterfaces.currentUin
            if (uin.isBlank()) return

            val done = parseDoneKeys(doneState, today, uin).toMutableSet()
            val pending = allTargets.filterNot { it.stableKey in done }
            if (pending.isEmpty()) return

            pending.forEachIndexed { index, target ->
                val text = pickSparkMessage(messageText)
                val sent = sendText(target, text)
                if (sent) {
                    done.add(target.stableKey)
                    doneState = encodeDoneKeys(today, uin, done)
                }
                if (index < pending.lastIndex) {
                    delay(Random.nextLong(1_200L, 2_801L))
                }
            }
        } finally {
            running.set(false)
        }
    }

    private suspend fun sendText(target: SparkTarget, text: String): Boolean {
        val contact = runCatching {
            ContactHelper.generateContact(target.chatType, target.peerId)
        }.onFailure {
            Log.e("AutoKeepSpark generateContact failed for ${target.stableKey}", it)
        }.getOrNull()

        if (contact !is MapleContact.PublicContact) {
            Log.e("AutoKeepSpark unsupported contact type for ${target.stableKey}")
            return false
        }

        val elements = arrayListOf(
            MsgElement().apply {
                elementType = ELEMENT_TYPE_TEXT
                textElement = TextElement().apply {
                    content = text
                }
            }
        )

        return withTimeoutOrNull(SEND_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { cont ->
                QRoute.api(IMsgService::class.java).sendMsg(contact.inner, elements) { result, errMsg ->
                    if (result != 0) {
                        Log.e("AutoKeepSpark sendMsg failed for ${target.stableKey}: code=$result msg=$errMsg")
                    }
                    if (cont.isActive) cont.resume(result == 0)
                }
            }
        } ?: false
    }
}
