package com.owo233.tcqt.features.general

import com.owo233.tcqt.annotations.RegisterAction
import com.owo233.tcqt.api.Feature
import com.owo233.tcqt.api.Requires
import com.owo233.tcqt.core.action.ActionProcess
import com.owo233.tcqt.core.config.ContactTargetSelection
import com.owo233.tcqt.core.env.HookEnv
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.random.Random

internal fun isClockInResponseSuccess(
    errCode: Int,
    retCode: Int?,
    doneDesc: String,
): Boolean = errCode == 0 && (retCode == null || retCode == 0 || doneDesc.isNotBlank())

@RegisterAction(processes = [ActionProcess.MAIN])
object AutoGroupClockIn : Feature(
    key = "auto_group_clock_in",
    name = "自动群打卡",
    desc = "每日定时自动完成已选群聊打卡，并在错过时间后于启动时补打。",
    requires = Requires(host = Requires.Host.QQOnly),
) {
    private const val TASK_ID = "auto_group_clock_in"
    private const val HANDLER_CLASS = "com.tencent.mobileqq.troop.clockin.handler.TroopClockInHandler"
    private const val RPC_TIMEOUT_MS = 10_000L
    private const val STATUS_DONE_SIGN_IN = 1
    private const val IDX_COMPENSATE = 0
    private const val IDX_RETRY = 1
    private const val OPT_COMPENSATE = 1 shl IDX_COMPENSATE
    private val DEFAULT_TIME = TimeOfDay(0, 0, 5)
    private val RETRY_DELAYS_MS = longArrayOf(30_000L, 60_000L, 180_000L, 300_000L, 600_000L)

    private data class KernelSignInResult(
        val errCode: Int,
        val errMsg: String,
        val retCode: Int?,
        val retMsg: String,
        val doneDesc: String,
    )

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
        settingKey = "done_state_v2",
        name = "打卡状态",
        defaultValue = "",
        isHide = true,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private val retryScheduled = AtomicBoolean(false)

    @Volatile
    private var retryAttempt = 0

    @Volatile
    private var retryDateKey = ""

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

            if (retryDateKey != today) {
                retryDateKey = today
                retryAttempt = 0
            }

            val done = parseDoneKeys(doneState, today, uin).toMutableSet()
            val pending = groupCodes.filterNot { it in done }
            if (pending.isEmpty()) return

            val failed = mutableListOf<String>()
            pending.forEachIndexed { index, groupCode ->
                if (clockInGroup(groupCode, uin)) {
                    done.add(groupCode)
                    doneState = encodeDoneKeys(today, uin, done)
                } else {
                    failed.add(groupCode)
                }
                if (index < pending.lastIndex) {
                    delay(Random.nextLong(800L, 1_501L))
                }
            }

            if (allowRetry && failed.isNotEmpty()) {
                delay(1_000L)
                val stillFailed = mutableListOf<String>()
                failed.forEachIndexed { index, groupCode ->
                    if (clockInGroup(groupCode, uin)) {
                        done.add(groupCode)
                        doneState = encodeDoneKeys(today, uin, done)
                    } else {
                        stillFailed.add(groupCode)
                    }
                    if (index < failed.lastIndex) {
                        delay(Random.nextLong(500L, 1_001L))
                    }
                }
                failed.clear()
                failed.addAll(stillFailed)
            }

            if (failed.isNotEmpty()) {
                val attemptIdx = retryAttempt
                if (attemptIdx < RETRY_DELAYS_MS.size && retryScheduled.compareAndSet(false, true)) {
                    val waitMs = RETRY_DELAYS_MS[attemptIdx]
                    retryAttempt = attemptIdx + 1
                    Log.w("AutoGroupClockIn scheduling retry #${retryAttempt} in ${waitMs / 1000}s for ${failed.joinToString(",")}")
                    scope.launch {
                        runCatching {
                            delay(waitMs)
                            retryScheduled.set(false)
                            executeClockIn(allowRetry = false)
                        }.onFailure {
                            retryScheduled.set(false)
                            Log.e("AutoGroupClockIn backoff retry failed", it)
                        }
                    }
                }
            } else {
                retryAttempt = 0
            }
        } finally {
            running.set(false)
        }
    }

    private suspend fun clockInGroup(groupCode: String, uin: String): Boolean {
        val kernelResult = clockInViaKernel(groupCode, uin)
        if (kernelResult == true) return true

        val legacyInvoked = runCatching {
            val handler = QQInterfaces.appRuntime.getBusinessHandler(handlerClass.name)
                ?: error("TroopClockInHandler is null")
            clockInMethod.invoke(handler, groupCode, uin)
        }.onFailure {
            Log.e("AutoGroupClockIn [Legacy] invoke failed group=$groupCode", it)
        }.isSuccess

        if (!legacyInvoked) return false

        delay(1_500L)
        val status = queryClockInStatus(groupCode, uin)
        return if (status == STATUS_DONE_SIGN_IN) {
            Log.i("AutoGroupClockIn [Legacy+Verify] confirmed group=$groupCode status=$status")
            true
        } else {
            Log.w("AutoGroupClockIn [Legacy+Verify] unconfirmed group=$groupCode status=$status")
            false
        }
    }

    private suspend fun clockInViaKernel(groupCode: String, uin: String): Boolean? {
        val res = runCatching {
            val writeReqCls = loadOrThrow("com.tencent.qqnt.kernel.nativeinterface.StSignInWriteReq")
            val writeReq = writeReqCls.getDeclaredConstructor().newInstance()
            writeField(writeReq, "groupId", groupCode)
            writeField(writeReq, "uin", uin)
            writeField(writeReq, "clientVersion", resolveClientVersion())

            val reqCls = loadOrThrow("com.tencent.qqnt.kernel.nativeinterface.SetGroupSignInStatusReq")
            val req = reqCls.getDeclaredConstructor().newInstance()
            writeField(req, "signInWriteReq", writeReq)

            val cbIface = loadOrThrow("com.tencent.qqnt.kernel.nativeinterface.ISetGroupSignInStatusCallback")
            val groupService = QQInterfaces.groupService
            val method = groupService.javaClass.methods.firstOrNull {
                it.name == "setGroupSignInStatus" && it.paramCount == 2
            } ?: error("IKernelGroupService.setGroupSignInStatus not found")

            withTimeoutOrNull(RPC_TIMEOUT_MS) {
                suspendCancellableCoroutine<KernelSignInResult> { cont ->
                    val callback = Proxy.newProxyInstance(
                        HookEnv.hostClassLoader,
                        arrayOf(cbIface),
                    ) { proxy, m, args ->
                        when (m.name) {
                            "toString" -> "TCQT-SetGroupSignInCallback"
                            "hashCode" -> System.identityHashCode(proxy)
                            "equals" -> proxy === args?.firstOrNull()
                            "onResult" -> {
                                val errCode = (args?.getOrNull(0) as? Number)?.toInt() ?: -1
                                val errMsg = args?.getOrNull(1)?.toString().orEmpty()
                                val rsp = args?.getOrNull(2)
                                val writeRsp = readField(rsp, "signInWriteRsp")
                                val ret = readField(writeRsp, "ret")
                                val retCode = (readField(ret, "code") as? Number)?.toInt()
                                val retMsg = readField(ret, "msg")?.toString().orEmpty()
                                val doneInfo = readField(writeRsp, "doneInfo")
                                val leftWord = readField(doneInfo, "leftTitleWrod")?.toString().orEmpty()
                                val rightWord = readField(doneInfo, "rightDescWord")?.toString().orEmpty()
                                val doneDesc = listOf(leftWord, rightWord).filter { it.isNotBlank() }.joinToString(" ")
                                if (cont.isActive) {
                                    cont.resume(KernelSignInResult(errCode, errMsg, retCode, retMsg, doneDesc))
                                }
                                null
                            }
                            else -> defaultPrimitiveReturn(m.returnType)
                        }
                    }
                    method.invoke(groupService, req, callback)
                }
            }
        }.onFailure {
            Log.w("AutoGroupClockIn [NT] unavailable group=$groupCode: ${it.message}")
            return null
        }.getOrNull()

        if (res == null) {
            Log.w("AutoGroupClockIn [NT] timeout group=$groupCode")
            return false
        }

        val ok = isClockInResponseSuccess(res.errCode, res.retCode, res.doneDesc)
        val detail = "group=$groupCode errCode=${res.errCode} errMsg=${res.errMsg} retCode=${res.retCode} retMsg=${res.retMsg} desc=${res.doneDesc}"
        if (ok) {
            Log.i("AutoGroupClockIn [NT] success $detail")
        } else {
            Log.w("AutoGroupClockIn [NT] failed $detail")
        }
        return ok
    }

    private suspend fun queryClockInStatus(groupCode: String, uin: String): Int? = runCatching {
        val statusReqCls = loadOrThrow("com.tencent.qqnt.kernel.nativeinterface.StSignInStatusReq")
        val statusReq = statusReqCls.getDeclaredConstructor().newInstance()
        writeField(statusReq, "groupId", groupCode)
        writeField(statusReq, "uin", uin)
        writeField(statusReq, "scene", 2)
        writeField(statusReq, "clientVersion", resolveClientVersion())

        val reqCls = loadOrThrow("com.tencent.qqnt.kernel.nativeinterface.GetGroupSignInStatusReq")
        val req = reqCls.getDeclaredConstructor().newInstance()
        writeField(req, "signInStatusReq", statusReq)

        val cbIface = loadOrThrow("com.tencent.qqnt.kernel.nativeinterface.IGetGroupSignInStatusCallback")
        val groupService = QQInterfaces.groupService
        val method = groupService.javaClass.methods.firstOrNull {
            it.name == "getGroupSignInStatus" && it.paramCount == 2
        } ?: return@runCatching null

        withTimeoutOrNull(RPC_TIMEOUT_MS) {
            suspendCancellableCoroutine<Int?> { cont ->
                val callback = Proxy.newProxyInstance(
                    HookEnv.hostClassLoader,
                    arrayOf(cbIface),
                ) { proxy, m, args ->
                    when (m.name) {
                        "toString" -> "TCQT-GetGroupSignInCallback"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        "onResult" -> {
                            val errCode = (args?.getOrNull(0) as? Number)?.toInt() ?: -1
                            val rsp = args?.getOrNull(2)
                            val status = if (errCode == 0) {
                                val statusRsp = readField(rsp, "signInStatusRsp")
                                val base = readField(statusRsp, "base")
                                (readField(base, "status") as? Number)?.toInt()
                            } else {
                                null
                            }
                            if (cont.isActive) cont.resume(status)
                            null
                        }
                        else -> defaultPrimitiveReturn(m.returnType)
                    }
                }
                method.invoke(groupService, req, callback)
            }
        }
    }.onFailure {
        Log.w("AutoGroupClockIn [NT] queryStatus failed group=$groupCode: ${it.message}")
    }.getOrNull()

    private fun resolveClientVersion(): String = runCatching {
        loadOrThrow("com.tencent.common.config.AppSetting")
            .getDeclaredField("k")
            .apply { isAccessible = true }
            .get(null) as? String
    }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: runCatching { HookEnv.versionName }.getOrDefault("")

    private fun readField(obj: Any?, name: String): Any? {
        if (obj == null) return null
        return runCatching {
            obj.javaClass.getField(name).get(obj)
        }.getOrElse {
            runCatching {
                obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(obj)
            }.getOrNull()
        }
    }

    private fun writeField(obj: Any, name: String, value: Any?) {
        runCatching {
            obj.javaClass.getField(name).set(obj, value)
        }.getOrElse {
            obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(obj, value)
        }
    }

    private fun defaultPrimitiveReturn(returnType: Class<*>): Any? = when (returnType) {
        Boolean::class.javaPrimitiveType -> false
        Byte::class.javaPrimitiveType -> 0.toByte()
        Short::class.javaPrimitiveType -> 0.toShort()
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        Char::class.javaPrimitiveType -> '\u0000'
        else -> null
    }
}
