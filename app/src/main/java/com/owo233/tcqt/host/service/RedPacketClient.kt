package com.owo233.tcqt.host.service

import android.content.Context
import com.owo233.tcqt.core.env.HookEnv
import com.owo233.tcqt.core.env.loadOrThrow
import com.owo233.tcqt.core.log.Log
import com.owo233.tcqt.host.QQInterfaces
import com.owo233.tcqt.host.service.maple.MapleContact
import com.tencent.mobileqq.qroute.QRoute
import com.tencent.qqnt.kernel.nativeinterface.MsgConstant
import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.kernel.nativeinterface.TextElement
import com.tencent.qqnt.msg.api.IMsgService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.lang.reflect.Constructor
import java.lang.reflect.Proxy
import java.util.Locale
import kotlin.coroutines.resume

internal enum class RedPacketKind {
    NORMAL,
    SPECIFY,
    COMMAND,
    UNSUPPORTED,
}

internal data class RedPacketInfo(
    val billNo: String,
    val authkey: String,
    val channel: Int,
    val title: String,
    val chatType: Int,
    val peerUin: Long,
    val peerUid: String,
    val sendUin: String,
    val grapUins: List<Long>,
    val grabState: Int,
    val msgId: Long,
    val msgSeq: Long,
    val msgTimeSec: Long,
    val peerName: String = "",
    val senderName: String = "",
)

internal data class PreGrabResult(
    val state: Int,
    val preGrabToken: String,
    val totalAmount: Long,
    val totalNum: Long,
    val recvNum: Long,
)

internal data class GrabResult(
    val success: Boolean,
    val retCode: String,
    val retMsg: String,
    val amountFen: Long,
)

internal fun classifyRedPacket(channel: Int): RedPacketKind = when (channel) {
    1024 -> RedPacketKind.SPECIFY
    6, 32 -> RedPacketKind.COMMAND
    2048, 4096, 16384, 65536, 131072, 262144, 524288, 1000001, 1000002, 1000003 ->
        RedPacketKind.UNSUPPORTED
    else -> RedPacketKind.NORMAL
}

internal fun mapGroupType(chatType: Int): Int = when (chatType) {
    2 -> 1
    1 -> 0
    4 -> 11
    else -> 0
}

internal fun resolveGroupId(
    chatType: Int,
    peerUin: Long,
    sendUin: String,
    currentUin: String,
): String = if (chatType == 1 && sendUin != currentUin && currentUin.isNotBlank()) {
    currentUin
} else {
    peerUin.toString()
}

internal fun isPreGrabClaimable(res: PreGrabResult, channel: Int): Boolean {
    if (res.totalNum > 0L && res.recvNum >= res.totalNum) return false
    if (res.totalNum == 0L && res.recvNum == 0L) {
        // QQ 9.3.30+ may return zero counts in HBPreGrabRsp even when claimable.
        return res.state == 16 || res.preGrabToken.isNotEmpty() || (res.state == 0 && channel != 1)
    }
    return true
}

internal fun matchesKeywordFilter(title: String, rawKeywords: String): Boolean {
    if (title.isBlank() || rawKeywords.isBlank()) return false
    return rawKeywords.split(',', '，', ';', '；', '|', '\n', '\r')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .any { title.contains(it, ignoreCase = true) }
}

internal fun parseGrabResultFields(retCode: String, retMsg: String, amountRaw: String): GrabResult =
    GrabResult(
        success = retCode == "0",
        retCode = retCode,
        retMsg = retMsg,
        amountFen = amountRaw.trim().toLongOrNull() ?: 0L,
    )

internal fun formatAmountYuan(amountFen: Long): String =
    String.format(Locale.US, "%.2f", amountFen / 100.0)

internal fun formatGrabSelfNotification(
    info: RedPacketInfo,
    kind: RedPacketKind,
    amountFen: Long,
    groupDisplayName: String = "",
): String = buildList {
    if (amountFen > 0L) {
        add("[自动抢红包] 抢到 ${formatAmountYuan(amountFen)} 元")
    } else {
        add("[自动抢红包] 已领取红包")
    }

    if (info.chatType == 2) {
        val gName = groupDisplayName.trim().ifBlank { info.peerName.trim() }
        if (gName.isNotEmpty()) {
            add("来源：群聊 $gName (${info.peerUin})")
        } else {
            add("来源：群聊 ${info.peerUin}")
        }
        if (info.sendUin.isNotBlank()) {
            val sName = info.senderName.trim()
            if (sName.isNotEmpty()) {
                add("发送者：$sName (${info.sendUin})")
            } else {
                add("发送者：${info.sendUin}")
            }
        }
    } else {
        val fName = info.senderName.trim().ifBlank { info.peerName.trim() }
        if (fName.isNotEmpty()) {
            add("来源：私聊 $fName (${info.sendUin})")
        } else {
            add("来源：私聊 ${info.sendUin}")
        }
    }

    val kindLabel = when (kind) {
        RedPacketKind.NORMAL -> "普通/拼手气红包"
        RedPacketKind.SPECIFY -> "专属红包"
        RedPacketKind.COMMAND -> "口令红包"
        RedPacketKind.UNSUPPORTED -> "其他红包"
    }
    add("类型：$kindLabel")

    val cleanTitle = info.title.trim()
    if (cleanTitle.isNotEmpty()) {
        add("祝福语：$cleanTitle")
    }
}.joinToString("\n")

internal object RedPacketClient {
    private const val PREGRAB_SERVICE = "trpc.qqhb.access.MqqHbTrpc"
    private const val PREGRAB_METHOD = "HBPreGrab"
    private const val PREGRAB_GATEWAY_CMD = "trpc.qpay.gateway.Gateway.SsoSecure"
    private const val ELEMENT_TYPE_TEXT = 1
    private const val PREGRAB_TIMEOUT_MS = 10_000L
    private const val GRAB_TIMEOUT_MS = 12_000L
    private const val SEND_TIMEOUT_MS = 10_000L

    private val gatewayServletClass by lazy {
        loadOrThrow("com.tenpay.sdk.net.gateway.QWalletGatewayServlet")
    }
    private val gatewaySendMethod by lazy {
        gatewayServletClass.declaredMethods.firstOrNull {
            it.name == "sendRequest" && it.parameterTypes.size == 6
        }?.apply { isAccessible = true }
            ?: error("QWalletGatewayServlet.sendRequest(6) not found")
    }
    private val gatewayInstance by lazy {
        gatewayServletClass.getField("INSTANCE").get(null)
            ?: error("QWalletGatewayServlet.INSTANCE is null")
    }
    private val preGrabReqClass by lazy {
        loadOrThrow("com.tencent.trpcprotocol.qqhb.access.mobile_hb_cgi.MobileHbCgiPB\$HBPreGrabReq")
    }
    private val preGrabRspClass by lazy {
        loadOrThrow("com.tencent.trpcprotocol.qqhb.access.mobile_hb_cgi.MobileHbCgiPB\$HBPreGrabRsp")
    }
    private val preGrabAuthClass by lazy {
        loadOrThrow("com.tencent.trpcprotocol.qqhb.access.mobile_hb_cgi.MobileHbCgiPB\$Auth")
    }
    private val cgiClass by lazy { loadOrThrow("com.tenpay.sdk.Cgi") }
    private val netSenderClass by lazy { loadOrThrow("com.tenpay.sdk.net.cgi.NetSender") }
    private val netListenerClass by lazy { loadOrThrow("com.tenpay.sdk.paynet.Net\$NetListener") }
    private val netSenderWithMethod by lazy {
        netSenderClass.getMethod(
            "with",
            Context::class.java,
            String::class.java,
            Map::class.java,
            String::class.java,
        )
    }

    suspend fun preGrab(info: RedPacketInfo, currentUin: String): PreGrabResult? =
        withTimeoutOrNull(PREGRAB_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    val req = preGrabReqClass.getDeclaredConstructor().newInstance()
                    setPbString(req, "listid", info.billNo)
                    setPbInt(req, "group_type", mapGroupType(info.chatType))
                    setPbString(req, "groupid", resolveGroupId(info.chatType, info.peerUin, info.sendUin, currentUin))
                    setPbString(req, "send_uin", info.sendUin)

                    val auth = preGrabAuthClass.getDeclaredConstructor().newInstance()
                    setPbString(auth, "authkey", info.authkey)
                    setPbMessage(req, "auth", auth)

                    val rsp = preGrabRspClass.getDeclaredConstructor().newInstance()
                    val optionsType = gatewaySendMethod.parameterTypes[4]
                    val callbackType = gatewaySendMethod.parameterTypes[5]
                    val options = buildGatewayOptions(optionsType)

                    val callback = Proxy.newProxyInstance(
                        HookEnv.hostClassLoader,
                        arrayOf(callbackType),
                    ) { proxy, method, args ->
                        when (method.name) {
                            "toString" -> "TCQT-PreGrabCallback"
                            "hashCode" -> System.identityHashCode(proxy)
                            "equals" -> proxy === args?.firstOrNull()
                            "getActivity" -> null
                            "getContext" -> QQInterfaces.context
                            "isAlive" -> true
                            "onSuccess" -> {
                                val respObj = args?.firstOrNull()
                                val parsed = if (respObj != null) {
                                    val sendObj = readField(respObj, "send_object")
                                    PreGrabResult(
                                        state = readPbInt(respObj, "state", -1),
                                        preGrabToken = readPbString(respObj, "pre_grap_token", ""),
                                        totalAmount = readPbLong(sendObj, "total_amount", 0L),
                                        totalNum = readPbLong(sendObj, "total_num", 0L),
                                        recvNum = readPbLong(sendObj, "recv_num", 0L),
                                    )
                                } else {
                                    null
                                }
                                if (cont.isActive) cont.resume(parsed)
                                null
                            }
                            "onFail" -> {
                                val code = args?.getOrNull(0)
                                val msg = args?.getOrNull(1)
                                Log.e("AutoGrabRedPacket preGrab failed: code=$code msg=$msg listid=${info.billNo}")
                                if (cont.isActive) cont.resume(null)
                                null
                            }
                            else -> defaultValueFor(method.returnType)
                        }
                    }

                    gatewaySendMethod.invoke(
                        gatewayInstance,
                        PREGRAB_SERVICE,
                        PREGRAB_METHOD,
                        req,
                        rsp,
                        options,
                        callback,
                    )
                }.onFailure {
                    Log.e("AutoGrabRedPacket preGrab invoke error: listid=${info.billNo}", it)
                    if (cont.isActive) cont.resume(null)
                }
            }
        }

    suspend fun grab(
        info: RedPacketInfo,
        preGrabToken: String,
        currentUin: String,
        currentNick: String,
        answer: String,
    ): GrabResult {
        val timeoutFallback = GrabResult(success = false, retCode = "-100", retMsg = "timeout", amountFen = 0L)
        return withTimeoutOrNull(GRAB_TIMEOUT_MS) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    runCatching {
                        val uri = cgiClass.getField("URI_HB_NA_GRAP").get(null) as String
                        val params = hashMapOf(
                            "listid" to info.billNo,
                            "groupid" to resolveGroupId(info.chatType, info.peerUin, info.sendUin, currentUin),
                            "grouptype" to mapGroupType(info.chatType).toString(),
                            "groupuin" to info.sendUin,
                            "name" to currentNick.ifBlank { currentUin },
                            "answer" to answer,
                            "authkey" to info.authkey,
                            "uin" to currentUin,
                            "senderuin" to info.sendUin,
                            "channel" to info.channel.toString(),
                            "agreement" to "0",
                            "hb_from" to "0",
                            "msg_id" to info.msgId.toString(),
                            "msg_seq" to info.msgSeq.toString(),
                        )
                        if (preGrabToken.isNotEmpty()) {
                            params["pre_grap_token"] = preGrabToken
                        }

                        val listener = Proxy.newProxyInstance(
                            HookEnv.hostClassLoader,
                            arrayOf(netListenerClass),
                        ) { proxy, method, args ->
                            when (method.name) {
                                "toString" -> "TCQT-GrabNetListener"
                                "hashCode" -> System.identityHashCode(proxy)
                                "equals" -> proxy === args?.firstOrNull()
                                "onSuccess" -> {
                                    val json = args?.getOrNull(1) as? JSONObject
                                    val retCode = json?.optString("retcode", "-1").orEmpty()
                                    val retMsg = json?.optString("retmsg", "").orEmpty()
                                    val amountRaw = json?.optJSONObject("recv_object")?.optString("amount", "")
                                        ?.takeIf { it.isNotBlank() }
                                        ?: json?.optString("amount", "0").orEmpty()
                                    if (cont.isActive) cont.resume(parseGrabResultFields(retCode, retMsg, amountRaw))
                                    null
                                }
                                "onError", "onBlError" -> {
                                    val json = args?.getOrNull(1) as? JSONObject
                                    val retCode = json?.optString("retcode", "-1").orEmpty()
                                    val retMsg = json?.optString("retmsg", method.name).orEmpty()
                                    if (cont.isActive) cont.resume(GrabResult(false, retCode, retMsg, 0L))
                                    null
                                }
                                else -> defaultValueFor(method.returnType)
                            }
                        }

                        val sender = netSenderWithMethod.invoke(null, QQInterfaces.context, uri, params, currentUin)
                            ?: error("NetSender.with returned null")
                        val senderCls = sender.javaClass
                        senderCls.getMethod("comeFrom", String::class.java).invoke(sender, "2")
                        senderCls.getMethod("encrypt", Boolean::class.javaPrimitiveType).invoke(sender, true)
                        senderCls.getMethod("tokenID", String::class.java).invoke(sender, "")
                        senderCls.getMethod("request", netListenerClass).invoke(sender, listener)
                    }.onFailure {
                        Log.e("AutoGrabRedPacket grab invoke error: listid=${info.billNo}", it)
                        if (cont.isActive) cont.resume(GrabResult(false, "-101", it.message.orEmpty(), 0L))
                    }
                }
            }
        } ?: timeoutFallback
    }

    suspend fun sendCommandMessage(chatType: Int, peerId: String, text: String): Boolean =
        sendTextMessage(chatType, peerId, text, "sendCommand")

    suspend fun sendSelfNotification(currentUin: String, text: String): Boolean {
        val selfPeerId = runCatching { QQInterfaces.currentUid }.getOrDefault("").ifBlank { currentUin }
        if (selfPeerId.isBlank()) return false
        return sendTextMessage(MsgConstant.KCHATTYPEC2C, selfPeerId, text, "sendSelfNotification")
    }

    private suspend fun sendTextMessage(chatType: Int, peerId: String, text: String, tag: String): Boolean {
        val contact = runCatching {
            ContactHelper.generateContact(chatType, peerId)
        }.onFailure {
            Log.e("AutoGrabRedPacket $tag generateContact failed for $peerId", it)
        }.getOrNull()

        if (contact !is MapleContact.PublicContact) {
            Log.e("AutoGrabRedPacket $tag unsupported contact type for $peerId")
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
                        Log.e("AutoGrabRedPacket $tag failed: code=$result msg=$errMsg")
                    }
                    if (cont.isActive) cont.resume(result == 0)
                }
            }
        } ?: false
    }

    private fun buildGatewayOptions(optionsType: Class<*>): Any {
        val kotlinDefaultCtor: Constructor<*>? = optionsType.declaredConstructors.firstOrNull { ctor ->
            val p = ctor.parameterTypes
            p.size == 12 &&
                p[0] == String::class.java &&
                p[1] == Boolean::class.javaPrimitiveType &&
                p[10] == Int::class.javaPrimitiveType
        }
        if (kotlinDefaultCtor != null) {
            kotlinDefaultCtor.isAccessible = true
            return kotlinDefaultCtor.newInstance(
                PREGRAB_GATEWAY_CMD,
                true,
                null,
                false,
                true,
                false,
                false,
                null,
                null,
                null,
                0x3ec,
                null,
            )
        }
        return optionsType.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    }

    private fun readField(obj: Any?, name: String): Any? {
        if (obj == null) return null
        return runCatching { obj.javaClass.getField(name).get(obj) }.getOrNull()
    }

    private fun setPbString(pb: Any, fieldName: String, value: String) {
        val field = pb.javaClass.getField(fieldName).get(pb) ?: return
        field.javaClass.getMethod("set", String::class.java).invoke(field, value)
    }

    private fun setPbInt(pb: Any, fieldName: String, value: Int) {
        val field = pb.javaClass.getField(fieldName).get(pb) ?: return
        field.javaClass.getMethod("set", Int::class.javaPrimitiveType).invoke(field, value)
    }

    private fun setPbMessage(pb: Any, fieldName: String, value: Any) {
        val field = pb.javaClass.getField(fieldName).get(pb) ?: return
        val setMethod = field.javaClass.methods.firstOrNull {
            it.name == "set" && it.parameterTypes.size == 1 && it.parameterTypes[0].isAssignableFrom(value.javaClass)
        } ?: return
        setMethod.invoke(field, value)
    }

    private fun readPbInt(pb: Any?, fieldName: String, default: Int): Int {
        val field = readField(pb, fieldName) ?: return default
        val raw = runCatching { field.javaClass.getMethod("get").invoke(field) }.getOrNull() ?: return default
        return (raw as? Number)?.toInt() ?: raw.toString().toIntOrNull() ?: default
    }

    private fun readPbLong(pb: Any?, fieldName: String, default: Long): Long {
        val field = readField(pb, fieldName) ?: return default
        val raw = runCatching { field.javaClass.getMethod("get").invoke(field) }.getOrNull() ?: return default
        return (raw as? Number)?.toLong() ?: raw.toString().toLongOrNull() ?: default
    }

    private fun readPbString(pb: Any?, fieldName: String, default: String): String {
        val field = readField(pb, fieldName) ?: return default
        return runCatching { field.javaClass.getMethod("get").invoke(field)?.toString() }.getOrNull() ?: default
    }

    private fun defaultValueFor(returnType: Class<*>): Any? = when (returnType) {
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
