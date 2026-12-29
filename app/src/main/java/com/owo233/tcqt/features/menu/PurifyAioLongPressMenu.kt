package com.owo233.tcqt.features.menu

import com.owo233.tcqt.annotations.RegisterAction
import com.owo233.tcqt.api.Feature
import com.owo233.tcqt.api.Requires
import com.owo233.tcqt.core.action.ActionProcess
import com.owo233.tcqt.core.env.load
import com.owo233.tcqt.core.hook.hookBefore
import com.owo233.tcqt.core.hook.paramCount
import com.owo233.tcqt.core.log.Log

internal const val AIO_LONGPRESS_SUBTITLE_SWITCH_KEY = "9330_aio_longpress_menu_subtitle"
internal const val IDX_HIDE_SUBTITLE = 0
internal const val IDX_HIDE_YUANBAO_ENTRY = 1
internal const val OPT_HIDE_SUBTITLE = 1 shl IDX_HIDE_SUBTITLE
internal const val OPT_HIDE_YUANBAO_ENTRY = 1 shl IDX_HIDE_YUANBAO_ENTRY

internal fun isHideSubtitleEnabled(flags: Int): Boolean =
    (flags and OPT_HIDE_SUBTITLE) != 0

internal fun isHideYuanbaoEntryEnabled(flags: Int): Boolean =
    (flags and OPT_HIDE_YUANBAO_ENTRY) != 0

internal fun shouldBlockUnitedConfigSwitch(key: String?, flags: Int): Boolean =
    isHideSubtitleEnabled(flags) && key == AIO_LONGPRESS_SUBTITLE_SWITCH_KEY

internal fun shouldClearYuanbaoSubtitle(flags: Int): Boolean =
    isHideSubtitleEnabled(flags)

internal fun shouldBlockYuanbaoEntry(flags: Int): Boolean =
    isHideYuanbaoEntryEnabled(flags)

@RegisterAction(processes = [ActionProcess.MAIN])
object PurifyAioLongPressMenu : Feature(
    key = "purify_aio_long_press_menu",
    name = "净化聊天长按菜单",
    desc = "屏蔽消息长按菜单副标题以及元宝「识图 / 总结」入口（适配 QQ 9.3.35+，旧版本自动跳过）。",
    requires = Requires(host = Requires.Host.QQOnly),
) {
    private const val UNITED_CONFIG_IMPL =
        "com.tencent.mobileqq.unitedconfig_android.api.impl.UnitedConfigManagerImpl"

    private val YUANBAO_API_IMPLS = listOf(
        "com.tencent.qqnt.aio.adapter.api.impl.YuanbaoAiEntryApiImpl",
        "com.tencent.mobileqq.ad.yuanbao.api.impl.YuanbaoAdEntryApiImpl",
    )

    private val purifyOptions by multiIntOption(
        settingKey = "options",
        name = "屏蔽项目",
        defaultValue = OPT_HIDE_SUBTITLE or OPT_HIDE_YUANBAO_ENTRY,
        options = listOf(
            "屏蔽所有长按菜单副标题（含「由元宝提供」等）",
            "屏蔽元宝「识图 / 总结」入口",
        ),
    )

    override fun install() {
        val flags = purifyOptions
        if (flags == 0) return

        if (isHideSubtitleEnabled(flags)) {
            installSubtitleSwitchHook()
            installYuanbaoSubtitleFallbackHooks()
        }

        if (isHideYuanbaoEntryEnabled(flags)) {
            installYuanbaoEntryBlockHooks()
        }
    }

    private fun installSubtitleSwitchHook() {
        runCatching {
            val configCls = load(UNITED_CONFIG_IMPL)
            if (configCls == null) {
                Log.i("PurifyAioLongPressMenu skip subtitle switch hook: $UNITED_CONFIG_IMPL not found")
                return
            }
            val method = configCls.declaredMethods.firstOrNull {
                it.name == "isSwitchOn" &&
                    it.paramCount == 2 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            } ?: run {
                Log.w("PurifyAioLongPressMenu skip subtitle switch hook: isSwitchOn(String, boolean) not found")
                return
            }

            method.hookBefore { param ->
                val key = param.args.getOrNull(0) as? String
                if (shouldBlockUnitedConfigSwitch(key, purifyOptions)) {
                    param.result = false
                }
            }
            Log.i("PurifyAioLongPressMenu subtitle switch hook installed")
        }.onFailure {
            Log.e("PurifyAioLongPressMenu subtitle switch hook failed", it)
        }
    }

    private fun installYuanbaoSubtitleFallbackHooks() {
        for (className in YUANBAO_API_IMPLS) {
            runCatching {
                val cls = load(className) ?: run {
                    Log.i("PurifyAioLongPressMenu skip subtitle fallback hook: $className not found")
                    return@runCatching
                }
                val method = cls.declaredMethods.firstOrNull {
                    it.name == "getMenuSubTitle" && it.paramCount == 2
                } ?: run {
                    Log.w("PurifyAioLongPressMenu skip subtitle fallback hook: $className.getMenuSubTitle not found")
                    return@runCatching
                }

                method.hookBefore { param ->
                    if (shouldClearYuanbaoSubtitle(purifyOptions)) {
                        param.result = ""
                    }
                }
                Log.i("PurifyAioLongPressMenu subtitle fallback hook installed for $className")
            }.onFailure {
                Log.e("PurifyAioLongPressMenu subtitle fallback hook failed for $className", it)
            }
        }
    }

    private fun installYuanbaoEntryBlockHooks() {
        for (className in YUANBAO_API_IMPLS) {
            runCatching {
                val cls = load(className) ?: run {
                    Log.i("PurifyAioLongPressMenu skip entry block hook: $className not found")
                    return@runCatching
                }
                val method = cls.declaredMethods.firstOrNull {
                    it.name == "isEntryEnabled" && it.paramCount == 1
                } ?: run {
                    Log.w("PurifyAioLongPressMenu skip entry block hook: $className.isEntryEnabled not found")
                    return@runCatching
                }

                method.hookBefore { param ->
                    if (shouldBlockYuanbaoEntry(purifyOptions)) {
                        param.result = false
                    }
                }
                Log.i("PurifyAioLongPressMenu entry block hook installed for $className")
            }.onFailure {
                Log.e("PurifyAioLongPressMenu entry block hook failed for $className", it)
            }
        }
    }
}
