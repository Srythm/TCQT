package com.owo233.tcqt.features.general

import com.owo233.tcqt.host.service.PreGrabResult
import com.owo233.tcqt.host.service.RedPacketInfo
import com.owo233.tcqt.host.service.RedPacketKind
import com.owo233.tcqt.host.service.classifyRedPacket
import com.owo233.tcqt.host.service.formatAmountYuan
import com.owo233.tcqt.host.service.formatGrabSelfNotification
import com.owo233.tcqt.host.service.isPreGrabClaimable
import com.owo233.tcqt.host.service.mapGroupType
import com.owo233.tcqt.host.service.matchesKeywordFilter
import com.owo233.tcqt.host.service.parseGrabResultFields
import com.owo233.tcqt.host.service.resolveGroupId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoGrabRedPacketLogicTest {

    @Test
    fun `classifyRedPacket distinguishes supported and unsupported channels`() {
        assertEquals(RedPacketKind.NORMAL, classifyRedPacket(1))
        assertEquals(RedPacketKind.NORMAL, classifyRedPacket(0))
        assertEquals(RedPacketKind.SPECIFY, classifyRedPacket(1024))
        assertEquals(RedPacketKind.COMMAND, classifyRedPacket(6))
        assertEquals(RedPacketKind.COMMAND, classifyRedPacket(32))

        listOf(2048, 4096, 16384, 65536, 131072, 262144, 524288, 1000001, 1000002, 1000003).forEach {
            assertEquals(RedPacketKind.UNSUPPORTED, classifyRedPacket(it), "channel=$it")
        }
    }

    @Test
    fun `mapGroupType and resolveGroupId match QQ protocol rules`() {
        assertEquals(0, mapGroupType(1))
        assertEquals(1, mapGroupType(2))
        assertEquals(11, mapGroupType(4))
        assertEquals(0, mapGroupType(99))

        assertEquals("10001", resolveGroupId(chatType = 1, peerUin = 20002L, sendUin = "20002", currentUin = "10001"))
        assertEquals("20002", resolveGroupId(chatType = 1, peerUin = 20002L, sendUin = "10001", currentUin = "10001"))
        assertEquals("987654", resolveGroupId(chatType = 2, peerUin = 987654L, sendUin = "20002", currentUin = "10001"))
    }

    @Test
    fun `isPreGrabClaimable applies QQ 9_3_30 zero-count bypass`() {
        assertFalse(isPreGrabClaimable(PreGrabResult(state = 0, preGrabToken = "tok", totalAmount = 100, totalNum = 5, recvNum = 5), channel = 1))
        assertTrue(isPreGrabClaimable(PreGrabResult(state = 0, preGrabToken = "", totalAmount = 100, totalNum = 5, recvNum = 2), channel = 1))

        assertTrue(isPreGrabClaimable(PreGrabResult(state = 16, preGrabToken = "", totalAmount = 100, totalNum = 0, recvNum = 0), channel = 1))
        assertTrue(isPreGrabClaimable(PreGrabResult(state = 0, preGrabToken = "abc", totalAmount = 100, totalNum = 0, recvNum = 0), channel = 1))
        assertTrue(isPreGrabClaimable(PreGrabResult(state = 0, preGrabToken = "", totalAmount = 100, totalNum = 0, recvNum = 0), channel = 6))
        assertFalse(isPreGrabClaimable(PreGrabResult(state = 0, preGrabToken = "", totalAmount = 100, totalNum = 0, recvNum = 0), channel = 1))
        assertFalse(isPreGrabClaimable(PreGrabResult(state = 2, preGrabToken = "", totalAmount = 100, totalNum = 0, recvNum = 0), channel = 6))
    }

    @Test
    fun `matchesKeywordFilter handles mixed delimiters and case`() {
        val rules = "测试，挂;外挂|Test\n刷屏"
        assertTrue(matchesKeywordFilter("这是一个测试红包", rules))
        assertTrue(matchesKeywordFilter("TEST packet", rules))
        assertTrue(matchesKeywordFilter("反外挂", rules))
        assertTrue(matchesKeywordFilter("不要刷屏", rules))
        assertFalse(matchesKeywordFilter("恭喜发财，大吉大利", rules))
        assertFalse(matchesKeywordFilter("", rules))
        assertFalse(matchesKeywordFilter("测试", " , \n "))
    }

    @Test
    fun `parseGrabResultFields and formatAmountYuan format amounts cleanly`() {
        val ok = parseGrabResultFields("0", "ok", "1234")
        assertTrue(ok.success)
        assertEquals(1234L, ok.amountFen)
        assertEquals("12.34", formatAmountYuan(ok.amountFen))

        val fail = parseGrabResultFields("66200010", "已领完", "bad")
        assertFalse(fail.success)
        assertEquals(0L, fail.amountFen)
        assertEquals("0.00", formatAmountYuan(fail.amountFen))
    }

    @Test
    fun `formatGrabSelfNotification formats group c2c and fallback messages`() {
        val groupInfo = RedPacketInfo(
            billNo = "b1",
            authkey = "k1",
            channel = 1,
            title = "恭喜发财",
            chatType = 2,
            peerUin = 860324414L,
            peerUid = "",
            sendUin = "10002",
            grapUins = emptyList(),
            grabState = 0,
            msgId = 1L,
            msgSeq = 2L,
            msgTimeSec = 3L,
            peerName = "",
            senderName = "小明",
        )
        assertEquals(
            "[自动抢红包] 抢到 1.25 元\n来源：群聊 测试群 (860324414)\n发送者：小明 (10002)\n类型：普通/拼手气红包\n祝福语：恭喜发财",
            formatGrabSelfNotification(groupInfo, RedPacketKind.NORMAL, 125L, groupDisplayName = "测试群"),
        )

        val c2cInfo = groupInfo.copy(
            chatType = 1,
            peerUin = 10002L,
            peerName = "好友备注",
            senderName = "",
            title = "",
            channel = 1024,
        )
        assertEquals(
            "[自动抢红包] 已领取红包\n来源：私聊 好友备注 (10002)\n类型：专属红包",
            formatGrabSelfNotification(c2cInfo, RedPacketKind.SPECIFY, 0L),
        )

        val bareGroupInfo = groupInfo.copy(peerName = "", senderName = "", sendUin = "", title = "   ", channel = 6)
        assertEquals(
            "[自动抢红包] 抢到 0.05 元\n来源：群聊 860324414\n类型：口令红包",
            formatGrabSelfNotification(bareGroupInfo, RedPacketKind.COMMAND, 5L),
        )
    }
}
