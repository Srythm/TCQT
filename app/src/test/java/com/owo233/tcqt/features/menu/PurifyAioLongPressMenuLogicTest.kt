package com.owo233.tcqt.features.menu

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PurifyAioLongPressMenuLogicTest {

    @Test
    fun `option flags decode independently`() {
        val none = 0
        val onlySubtitle = OPT_HIDE_SUBTITLE
        val onlyEntry = OPT_HIDE_YUANBAO_ENTRY
        val both = OPT_HIDE_SUBTITLE or OPT_HIDE_YUANBAO_ENTRY

        assertFalse(isHideSubtitleEnabled(none))
        assertFalse(isHideYuanbaoEntryEnabled(none))

        assertTrue(isHideSubtitleEnabled(onlySubtitle))
        assertFalse(isHideYuanbaoEntryEnabled(onlySubtitle))

        assertFalse(isHideSubtitleEnabled(onlyEntry))
        assertTrue(isHideYuanbaoEntryEnabled(onlyEntry))

        assertTrue(isHideSubtitleEnabled(both))
        assertTrue(isHideYuanbaoEntryEnabled(both))
    }

    @Test
    fun `shouldBlockUnitedConfigSwitch only matches subtitle switch when enabled`() {
        val both = OPT_HIDE_SUBTITLE or OPT_HIDE_YUANBAO_ENTRY

        assertTrue(shouldBlockUnitedConfigSwitch(AIO_LONGPRESS_SUBTITLE_SWITCH_KEY, OPT_HIDE_SUBTITLE))
        assertTrue(shouldBlockUnitedConfigSwitch(AIO_LONGPRESS_SUBTITLE_SWITCH_KEY, both))

        assertFalse(shouldBlockUnitedConfigSwitch(AIO_LONGPRESS_SUBTITLE_SWITCH_KEY, 0))
        assertFalse(shouldBlockUnitedConfigSwitch(AIO_LONGPRESS_SUBTITLE_SWITCH_KEY, OPT_HIDE_YUANBAO_ENTRY))

        assertFalse(shouldBlockUnitedConfigSwitch("other_switch_key", both))
        assertFalse(shouldBlockUnitedConfigSwitch("", both))
        assertFalse(shouldBlockUnitedConfigSwitch(null, both))
    }

    @Test
    fun `subtitle fallback and yuanbao entry blockers follow their own flags`() {
        val both = OPT_HIDE_SUBTITLE or OPT_HIDE_YUANBAO_ENTRY

        assertFalse(shouldClearYuanbaoSubtitle(0))
        assertTrue(shouldClearYuanbaoSubtitle(OPT_HIDE_SUBTITLE))
        assertFalse(shouldClearYuanbaoSubtitle(OPT_HIDE_YUANBAO_ENTRY))
        assertTrue(shouldClearYuanbaoSubtitle(both))

        assertFalse(shouldBlockYuanbaoEntry(0))
        assertFalse(shouldBlockYuanbaoEntry(OPT_HIDE_SUBTITLE))
        assertTrue(shouldBlockYuanbaoEntry(OPT_HIDE_YUANBAO_ENTRY))
        assertTrue(shouldBlockYuanbaoEntry(both))
    }
}
