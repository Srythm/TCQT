package com.owo233.tcqt.features.general

import com.owo233.tcqt.annotations.RegisterAction
import com.owo233.tcqt.api.Feature
import com.owo233.tcqt.api.Requires
import com.owo233.tcqt.core.action.ActionProcess
import com.owo233.tcqt.core.config.ContactTargetSelection
import com.owo233.tcqt.core.env.HookEnv
import com.owo233.tcqt.core.env.Toasts
import com.owo233.tcqt.core.env.isFlagEnabled
import com.owo233.tcqt.core.env.loadOrThrow
import com.owo233.tcqt.core.hook.hookAfter
import com.owo233.tcqt.core.hook.paramCount
import com.owo233.tcqt.core.log.Log
import com.owo233.tcqt.host.QQInterfaces
import com.owo233.tcqt.host.service.AccountContactsRepository
import com.owo233.tcqt.host.service.RedPacketClient
import com.owo233.tcqt.host.service.RedPacketInfo
import com.owo233.tcqt.host.service.RedPacketKind
import com.owo233.tcqt.host.service.classifyRedPacket
import com.owo233.tcqt.host.service.formatAmountYuan
import com.owo233.tcqt.host.service.formatGrabSelfNotification
import com.owo233.tcqt.host.service.isPreGrabClaimable
import com.owo233.tcqt.host.service.matchesKeywordFilter
import com.owo233.tcqt.host.service.serverNowMillis
import com.tencent.qqnt.kernel.nativeinterface.MsgConstant
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.random.Random

@RegisterAction(processes = [ActionProcess.MAIN])
object AutoGrabRedPacket : Feature(
    key = "auto_grab_red_packet",
    name = "自动抢红包",
    desc = "自动领取普通、拼手气、专属和口令红包，支持随机延迟、名单与关键词过滤。",
    requires = Requires(host = Requires.Host.QQOnly),
) {
    private const val IDX_NORMAL = 0
    private const val IDX_SPECIFY = 1
    private const val IDX_COMMAND = 2
    private const val IDX_SELF = 3
    private const val OPT_NORMAL = 1 shl IDX_NORMAL
    private const val OPT_SPECIFY = 1 shl IDX_SPECIFY

    private const val IDX_GROUP = 0
    private const val IDX_C2C = 1
    private const val IDX_TOAST = 2
    private const val IDX_SELF_MSG = 3
    private const val OPT_GROUP = 1 shl IDX_GROUP
    private const val OPT_C2C = 1 shl IDX_C2C
    private const val OPT_TOAST = 1 shl IDX_TOAST
    private const val OPT_SELF_MSG = 1 shl IDX_SELF_MSG

    private const val FILTER_ALL = 1
    private const val FILTER_WHITELIST = 2
    private const val FILTER_BLACKLIST = 3

    private const val MAX_AGE_SECONDS = 90L
    private const val MAX_SEEN_BILLS = 500

    private val hbTypes by multiIntOption(
        settingKey = "types",
        name = "领取类型",
        defaultValue = OPT_NORMAL or OPT_SPECIFY,
        options = listOf("普通/拼手气红包", "专属红包（仅限自己）", "口令红包（自动发口令）", "自己发送的红包"),
    )

    private val chatScopes by multiIntOption(
        settingKey = "scopes",
        name = "生效范围与提示",
        defaultValue = OPT_GROUP or OPT_C2C or OPT_TOAST or OPT_SELF_MSG,
        options = listOf("群聊红包", "私聊红包", "抢到后弹出金额提示", "抢到后给自己发消息通知"),
    )

    private val minDelayMs by sliderOption(
        settingKey = "min_delay",
        name = "最小延迟",
        defaultValue = 400,
        desc = "模拟人工领取的最小等待时间",
        min = 0,
        max = 5000,
        step = 100,
        suffix = "ms",
    )

    private val maxDelayMs by sliderOption(
        settingKey = "max_delay",
        name = "最大延迟",
        defaultValue = 1200,
        desc = "模拟人工领取的最大等待时间",
        min = 0,
        max = 5000,
        step = 100,
        suffix = "ms",
    )

    private val filterMode by intOption(
        settingKey = "filter_mode",
        name = "名单模式",
        defaultValue = FILTER_ALL,
        desc = "配合下方名单对象使用",
        options = listOf("不限制", "仅以下对象（白名单）", "排除以下对象（黑名单）"),
    )

    private val filterTargets by contactPickerOption(
        settingKey = "filter_targets",
        name = "名单对象",
        desc = "支持同时选择群聊与好友",
    )

    private val blockKeywords by stringOption(
        settingKey = "block_keywords",
        name = "标题屏蔽词",
        defaultValue = "测试,挂,外挂",
        desc = "红包祝福语或口令命中任意关键词时不抢（逗号或换行分隔）",
        placeholder = "测试,挂,外挂",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serviceRegistryLock = Any()
    private val registeredServices = mutableListOf<WeakReference<Any>>()
    private val pendingServices = mutableListOf<WeakReference<Any>>()
    private val seenBillNos = LinkedHashSet<String>()

    @Volatile
    private var listenerProxy: Any? = null

    override fun install() {
        val proxyCls = loadOrThrow("com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService\$CppProxy")
        val addListenerMethod = proxyCls.declaredMethods.firstOrNull {
            it.name == "addKernelMsgListener" && it.paramCount == 1
        } ?: error("IKernelMsgService\$CppProxy.addKernelMsgListener not found")

        addListenerMethod.hookAfter { param ->
            val incoming = param.args.getOrNull(0)
            if (incoming != null && incoming === listenerProxy) return@hookAfter
            val service = param.thisObject ?: return@hookAfter
            scheduleRegisterListener(service, addListenerMethod)
        }

        scope.launch {
            runCatching {
                delay(6_000L)
                if (!QQInterfaces.isLogin) return@runCatching
                val msgService = QQInterfaces.msgService
                val method = msgService.javaClass.methods.firstOrNull {
                    it.name == "addKernelMsgListener" && it.paramCount == 1
                } ?: addListenerMethod
                scheduleRegisterListener(msgService, method)
            }.onFailure {
                Log.e("AutoGrabRedPacket fallback init failed", it)
            }
        }
    }

    private fun getOrCreateListenerProxy(): Any {
        listenerProxy?.let { return it }
        synchronized(serviceRegistryLock) {
            listenerProxy?.let { return it }
            val listenerIface = loadOrThrow("com.tencent.qqnt.kernel.nativeinterface.IKernelMsgListener")
            val proxy = Proxy.newProxyInstance(
                HookEnv.hostClassLoader,
                arrayOf(listenerIface),
            ) { self, method, args ->
                when (method.name) {
                    "toString" -> "TCQT-AutoGrabMsgListener"
                    "hashCode" -> System.identityHashCode(self)
                    "equals" -> self === args?.firstOrNull()
                    "onRecvMsg" -> {
                        val list = args?.getOrNull(0) as? ArrayList<*>
                        list?.forEach { item ->
                            val msg = item as? MsgRecord ?: return@forEach
                            handleIncomingMsg(msg, isSelfSend = false)
                        }
                        null
                    }
                    "onAddSendMsg" -> {
                        val msg = args?.getOrNull(0) as? MsgRecord
                        if (msg != null) handleIncomingMsg(msg, isSelfSend = true)
                        null
                    }
                    else -> defaultPrimitiveReturn(method.returnType)
                }
            }
            listenerProxy = proxy
            return proxy
        }
    }

    private fun scheduleRegisterListener(service: Any, addListenerMethod: Method) {
        synchronized(serviceRegistryLock) {
            registeredServices.removeAll { it.get() == null }
            pendingServices.removeAll { it.get() == null }
            if (registeredServices.any { it.get() === service } ||
                pendingServices.any { it.get() === service }
            ) {
                return
            }
            pendingServices.add(WeakReference(service))
        }

        scope.launch {
            val ok = runCatching {
                val proxy = getOrCreateListenerProxy()
                addListenerMethod.isAccessible = true
                addListenerMethod.invoke(service, proxy)
            }.onFailure {
                Log.e("AutoGrabRedPacket register listener failed", it)
            }.isSuccess

            synchronized(serviceRegistryLock) {
                pendingServices.removeAll {
                    val ref = it.get()
                    ref == null || ref === service
                }
                if (ok) {
                    registeredServices.removeAll { it.get() == null }
                    if (registeredServices.none { it.get() === service }) {
                        registeredServices.add(WeakReference(service))
                    }
                }
            }
            if (ok) {
                Log.i("AutoGrabRedPacket listener registered")
            }
        }
    }

    private fun handleIncomingMsg(msg: MsgRecord, isSelfSend: Boolean) {
        runCatching {
            val wallet = msg.elements?.firstNotNullOfOrNull { it.walletElement } ?: return
            val billNo = wallet.billNo.orEmpty()
            if (billNo.isBlank() || wallet.grabState != 0) return

            val nowSec = serverNowMillis() / 1000L
            if (msg.msgTime > 0L && nowSec - msg.msgTime > MAX_AGE_SECONDS) return

            val isGroup = msg.chatType == MsgConstant.KCHATTYPEGROUP
            val isC2c = msg.chatType == MsgConstant.KCHATTYPEC2C
            if (isGroup && !chatScopes.isFlagEnabled(IDX_GROUP)) return
            if (isC2c && !chatScopes.isFlagEnabled(IDX_C2C)) return
            if (!isGroup && !isC2c) return

            val currentUin = QQInterfaces.currentUin
            if (currentUin.isBlank()) return
            val sendUin = if (wallet.sendUin > 0L) wallet.sendUin.toString() else msg.senderUin.toString()
            if ((isSelfSend || sendUin == currentUin) && !hbTypes.isFlagEnabled(IDX_SELF)) return

            if (!passesContactFilter(msg)) return

            val kind = classifyRedPacket(wallet.redChannel)
            val title = wallet.receiver?.title.orEmpty().trim()
            when (kind) {
                RedPacketKind.NORMAL -> if (!hbTypes.isFlagEnabled(IDX_NORMAL)) return
                RedPacketKind.SPECIFY -> {
                    val myUinLong = currentUin.toLongOrNull() ?: return
                    if (!hbTypes.isFlagEnabled(IDX_SPECIFY)) return
                    if (wallet.grapUin?.contains(myUinLong) != true) return
                }
                RedPacketKind.COMMAND -> {
                    if (!hbTypes.isFlagEnabled(IDX_COMMAND) || title.isBlank()) return
                }
                RedPacketKind.UNSUPPORTED -> return
            }

            if (matchesKeywordFilter(title, blockKeywords)) return
            if (!markBillSeen(billNo)) return

            val info = RedPacketInfo(
                billNo = billNo,
                authkey = wallet.authkey.orEmpty(),
                channel = wallet.redChannel,
                title = title,
                chatType = msg.chatType,
                peerUin = msg.peerUin,
                peerUid = msg.peerUid.orEmpty(),
                sendUin = sendUin,
                grapUins = wallet.grapUin?.toList().orEmpty(),
                grabState = wallet.grabState,
                msgId = msg.msgId,
                msgSeq = msg.msgSeq,
                msgTimeSec = msg.msgTime,
                peerName = msg.peerName.orEmpty().trim(),
                senderName = msg.sendRemarkName.orEmpty().trim()
                    .ifBlank { msg.sendMemberName.orEmpty().trim() }
                    .ifBlank { msg.sendNickName.orEmpty().trim() },
            )

            scope.launch {
                executeGrab(info, kind, currentUin)
            }
        }.onFailure {
            Log.e("AutoGrabRedPacket handleIncomingMsg error", it)
        }
    }

    private suspend fun executeGrab(info: RedPacketInfo, kind: RedPacketKind, currentUin: String) {
        val minD = minDelayMs.coerceAtLeast(0)
        val maxD = maxDelayMs.coerceAtLeast(minD)
        val waitMs = if (maxD > minD) Random.nextLong(minD.toLong(), maxD.toLong() + 1L) else minD.toLong()
        if (waitMs > 0L) delay(waitMs)

        val pre = RedPacketClient.preGrab(info, currentUin) ?: return
        if (!isPreGrabClaimable(pre, info.channel)) {
            Log.i("AutoGrabRedPacket skip unclaimable billNo=${info.billNo} state=${pre.state} recv=${pre.recvNum}/${pre.totalNum}")
            return
        }

        val answer = if (kind == RedPacketKind.COMMAND) info.title else ""
        if (kind == RedPacketKind.COMMAND) {
            val peerId = if (info.chatType == MsgConstant.KCHATTYPEGROUP) {
                info.peerUin.toString()
            } else {
                info.peerUid.ifBlank { info.peerUin.toString() }
            }
            if (!RedPacketClient.sendCommandMessage(info.chatType, peerId, info.title)) return
            delay(Random.nextLong(400L, 801L))
        }

        val nick = runCatching { QQInterfaces.appRuntime.currentNickname.orEmpty() }.getOrDefault("")
        val res = RedPacketClient.grab(info, pre.preGrabToken, currentUin, nick, answer)
        if (res.success) {
            Log.i("AutoGrabRedPacket success billNo=${info.billNo} amountFen=${res.amountFen}")
            if (chatScopes.isFlagEnabled(IDX_TOAST)) {
                val msgText = if (res.amountFen > 0L) {
                    "抢到红包 ${formatAmountYuan(res.amountFen)} 元"
                } else {
                    "已领取红包"
                }
                Toasts.success(msgText)
            }
            if (chatScopes.isFlagEnabled(IDX_SELF_MSG)) {
                val groupDisplayName = if (info.chatType == MsgConstant.KCHATTYPEGROUP && info.peerName.isBlank()) {
                    runCatching {
                        AccountContactsRepository.loadContacts()
                            .groups
                            .firstOrNull { it.targetKey == info.peerUin.toString() }
                            ?.displayName
                            .orEmpty()
                    }.getOrDefault("")
                } else {
                    ""
                }
                val notice = formatGrabSelfNotification(info, kind, res.amountFen, groupDisplayName)
                val sent = RedPacketClient.sendSelfNotification(currentUin, notice)
                if (sent) {
                    Log.i("AutoGrabRedPacket self notification sent billNo=${info.billNo}")
                } else {
                    Log.w("AutoGrabRedPacket self notification failed billNo=${info.billNo}")
                }
            }
        } else {
            Log.w("AutoGrabRedPacket fail billNo=${info.billNo} code=${res.retCode} msg=${res.retMsg}")
        }
    }

    private fun passesContactFilter(msg: MsgRecord): Boolean {
        val mode = filterMode
        if (mode == FILTER_ALL) return true
        val selection = ContactTargetSelection.parse(filterTargets)
        val matched = if (msg.chatType == MsgConstant.KCHATTYPEGROUP) {
            msg.peerUin.toString() in selection.groupCodes
        } else {
            msg.peerUid in selection.friendUids || msg.peerUin.toString() in selection.friendUins
        }
        return when (mode) {
            FILTER_WHITELIST -> matched
            FILTER_BLACKLIST -> !matched
            else -> true
        }
    }

    private fun markBillSeen(billNo: String): Boolean {
        synchronized(seenBillNos) {
            if (!seenBillNos.add(billNo)) return false
            if (seenBillNos.size > MAX_SEEN_BILLS) {
                val it = seenBillNos.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            return true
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
