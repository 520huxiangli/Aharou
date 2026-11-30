package com.aharou.feature.im.data

import com.aharou.core.config.ConfigAccess
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigValue
import com.aharou.feature.im.data.repository.DingTalkSettingsRepository
import com.aharou.feature.im.data.repository.FeishuSettingsRepository
import com.aharou.feature.im.data.repository.QqSettingsRepository
import com.aharou.feature.im.data.repository.TelegramSettingsRepository
import com.aharou.feature.im.data.repository.WeComSettingsRepository
import com.aharou.feature.im.data.repository.WeixinSettingsRepository
import com.aharou.feature.im.domain.ImBotBridge
import com.aharou.feature.im.domain.ImChannelDiagnostic
import com.aharou.feature.im.domain.ImChannelState
import com.aharou.feature.im.domain.ImFailureKind
import com.aharou.feature.im.domain.ImStage
import com.aharou.feature.im.domain.WeixinIlinkClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigImFieldsTest {
    @Test fun `六个渠道的状态与错误只读字段读取真实桥接状态且脱敏`() {
        val states = MutableStateFlow<ImChannelState>(ImChannelState.Stopped)
        val bridge = mockk<ImBotBridge>()
        every { bridge.state } returns states
        every { bridge.lastOperationDiagnostic } returns null
        val weixinClient = mockk<WeixinIlinkClient>()
        every { weixinClient.lastQrDiagnostic } returns null
        val registry = registerFields(
            telegramBridge = bridge,
            weixinBridge = bridge,
            feishuBridge = bridge,
            qqBridge = bridge,
            dingTalkBridge = bridge,
            weComBridge = bridge,
            weixinClient = weixinClient,
        )
        for (channel in listOf("telegram", "weixin", "feishu", "qq", "dingtalk", "wecom")) {
            val field = requireNotNull(registry.resolveField("im.$channel.state"))
            assertEquals(ConfigAccess.READONLY, field.access)
            assertEquals(ConfigValue.Str("stopped"), field.read())
        }
        states.value = ImChannelState.Connected("private-identity")
        assertEquals(ConfigValue.Str("connected"), registry.resolveField("im.telegram.state")!!.read())
        assertFalse(registry.resolveField("im.telegram.state")!!.read().toString().contains("private-identity"))
        states.value = ImChannelState.Error("Authorization: Bearer fixtureCredential1234")
        assertFalse(registry.resolveField("im.telegram.error")!!.read().toString().contains("fixtureCredential1234"))
    }

    @Test fun `六个渠道的操作诊断字段为只读且无诊断时返回空串有诊断时返回脱敏格式`() {
        val bridgeMap = listOf("telegram", "weixin", "feishu", "qq", "dingtalk", "wecom").associateWith {
            mockk<ImBotBridge>().apply {
                every { state } returns MutableStateFlow<ImChannelState>(ImChannelState.Stopped)
                every { lastOperationDiagnostic } returns null
            }
        }
        val weixinClient = mockk<WeixinIlinkClient>()
        every { weixinClient.lastQrDiagnostic } returns null
        val registry = registerFields(
            telegramBridge = bridgeMap.getValue("telegram"),
            weixinBridge = bridgeMap.getValue("weixin"),
            feishuBridge = bridgeMap.getValue("feishu"),
            qqBridge = bridgeMap.getValue("qq"),
            dingTalkBridge = bridgeMap.getValue("dingtalk"),
            weComBridge = bridgeMap.getValue("wecom"),
            weixinClient = weixinClient,
        )

        for (channel in bridgeMap.keys) {
            val field = requireNotNull(registry.resolveField("im.$channel.diagnostic"))
            assertEquals(ConfigAccess.READONLY, field.access)
            assertEquals(ConfigValue.Str(""), field.read())
        }

        every { bridgeMap.getValue("feishu").lastOperationDiagnostic } returns ImChannelDiagnostic(
            kind = ImFailureKind.NETWORK,
            stage = ImStage.SEND,
            reason = "ConnectException: Authorization: Bearer secretTokenValue9999",
            referenceId = "IM-FEISHU-0001",
        )
        val formatted = (registry.resolveField("im.feishu.diagnostic")!!.read() as ConfigValue.Str).value
        assertTrue(formatted.startsWith("IM-FEISHU-0001 | SEND | NETWORK | "))
        assertFalse(formatted.contains("secretTokenValue9999"))
        assertTrue(formatted.contains("已脱敏"))
    }

    @Test fun `微信扫码诊断字段为只读且无诊断时返回空串有诊断时返回脱敏格式`() {
        val bridge = mockk<ImBotBridge>().apply {
            every { state } returns MutableStateFlow<ImChannelState>(ImChannelState.Stopped)
            every { lastOperationDiagnostic } returns null
        }
        var qrDiagnostic: ImChannelDiagnostic? = null
        val weixinClient = mockk<WeixinIlinkClient>()
        every { weixinClient.lastQrDiagnostic } answers { qrDiagnostic }

        val registry = registerFields(
            telegramBridge = bridge,
            weixinBridge = bridge,
            feishuBridge = bridge,
            qqBridge = bridge,
            dingTalkBridge = bridge,
            weComBridge = bridge,
            weixinClient = weixinClient,
        )

        val field = requireNotNull(registry.resolveField("im.weixin.qr_diagnostic"))
        assertEquals(ConfigAccess.READONLY, field.access)
        assertEquals(ConfigValue.Str(""), field.read())

        qrDiagnostic = ImChannelDiagnostic(
            kind = ImFailureKind.TIMEOUT,
            stage = ImStage.QR_POLL,
            reason = "SocketTimeoutException: token=wxSecretToken123456",
            referenceId = "IM-WEIXIN-000A",
        )
        val formatted = (field.read() as ConfigValue.Str).value
        assertTrue(formatted.startsWith("IM-WEIXIN-000A | QR_POLL | TIMEOUT | "))
        assertFalse(formatted.contains("wxSecretToken123456"))
        assertTrue(formatted.contains("已脱敏"))
    }

    private fun registerFields(
        telegramBridge: ImBotBridge,
        weixinBridge: ImBotBridge,
        feishuBridge: ImBotBridge,
        qqBridge: ImBotBridge,
        dingTalkBridge: ImBotBridge,
        weComBridge: ImBotBridge,
        weixinClient: WeixinIlinkClient,
    ): ConfigRegistry {
        val telegram = mockk<TelegramSettingsRepository>(relaxed = true)
        val weixin = mockk<WeixinSettingsRepository>(relaxed = true)
        val feishu = mockk<FeishuSettingsRepository>(relaxed = true)
        val qq = mockk<QqSettingsRepository>(relaxed = true)
        val dingTalk = mockk<DingTalkSettingsRepository>(relaxed = true)
        val weCom = mockk<WeComSettingsRepository>(relaxed = true)
        val napCat = mockk<ConfigNapCatFields>(relaxed = true)
        val registry = ConfigRegistry::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        ConfigImFields(
            telegram, weixin, feishu, qq, dingTalk, weCom, napCat,
            mockk<ConfigMaiBotFields>(relaxed = true),
            telegramBridge, weixinBridge, feishuBridge, qqBridge, dingTalkBridge, weComBridge,
            weixinClient,
        ).registerInto(registry)
        return registry
    }
}
