package com.aharou.feature.agent.domain.tool

import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.im.data.repository.DingTalkSettingsRepository
import com.aharou.feature.im.data.repository.FeishuSettingsRepository
import com.aharou.feature.im.data.repository.NapCatSettingsRepository
import com.aharou.feature.im.data.repository.QqSettingsRepository
import com.aharou.feature.im.data.repository.TelegramSettingsRepository
import com.aharou.feature.im.data.repository.WeComSettingsRepository
import com.aharou.feature.im.data.repository.WeixinSettingsRepository
import com.aharou.feature.im.domain.DingTalkChannelClient
import com.aharou.feature.im.domain.FeishuChannelClient
import com.aharou.feature.im.domain.ImBotBridge
import com.aharou.feature.im.domain.ImChannelConfig
import com.aharou.feature.im.domain.ImDeliveryTarget
import com.aharou.feature.im.domain.ImDeliveryTargetStore
import com.aharou.feature.im.domain.NapCatChannelClient
import com.aharou.feature.im.domain.QqChannelClient
import com.aharou.feature.im.domain.TelegramBotClient
import com.aharou.feature.im.domain.WeComChannelClient
import com.aharou.feature.im.domain.WeixinIlinkClient
import com.aharou.feature.im.domain.model.ImAttachment
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import javax.inject.Provider
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImFileToolsSecurityTest {

    private fun newAppLayout(): AppLayout {
        val appDataDir = Files.createTempDirectory("im-sec-appdata").toFile()
        val filesDir = File(appDataDir, "files").apply { mkdirs() }
        val workspaceDir = File(filesDir, "projects/demo").apply { mkdirs() }
        val sharedDir = File(filesDir, "aharou-global/shared").apply { mkdirs() }
        val memoryDir = File(filesDir, "aharou-global/memory").apply { mkdirs() }
        val aharouDir = File(filesDir, "aharou").apply { mkdirs() }
        val sharedPrefsDir = File(appDataDir, "shared_prefs").apply { mkdirs() }
        val databasesDir = File(appDataDir, "databases").apply { mkdirs() }
        val remoteDeviceDir = File(filesDir, "remotedevice").apply { mkdirs() }
        return AppLayout(
            appDataDir = appDataDir,
            filesDir = filesDir,
            workspaceDir = workspaceDir,
            sharedDir = sharedDir,
            memoryDir = memoryDir,
            aharouDir = aharouDir,
            sharedPrefsDir = sharedPrefsDir,
            databasesDir = databasesDir,
            remoteDeviceDir = remoteDeviceDir
        )
    }

    private data class AppLayout(
        val appDataDir: File,
        val filesDir: File,
        val workspaceDir: File,
        val sharedDir: File,
        val memoryDir: File,
        val aharouDir: File,
        val sharedPrefsDir: File,
        val databasesDir: File,
        val remoteDeviceDir: File
    )

    private fun contextFor(workspaceDir: File) = AgentContext(
        currentFile = null,
        selectedCode = null,
        projectRoot = workspaceDir.absolutePath,
        language = null,
        sessionId = "sess-1"
    )

    private fun sendImFileTool(bridge: ImBotBridge): SendImFileTool {
        val idle = mockk<ImBotBridge>(relaxed = true).also { every { it.isRunning() } returns false }
        return SendImFileTool(
            telegram = Provider { bridge },
            weixin = Provider { idle },
            feishu = Provider { idle },
            qq = Provider { idle },
            napCat = Provider { idle }
        )
    }

    private fun imSendMessageTool(
        telegramClient: TelegramBotClient,
        telegramSettings: TelegramSettingsRepository,
        store: ImDeliveryTargetStore
    ): ImSendMessageTool = ImSendMessageTool(
        store = store,
        telegram = telegramClient,
        weixin = mockk(relaxed = true),
        feishu = mockk(relaxed = true),
        qq = mockk(relaxed = true),
        napCat = mockk(relaxed = true),
        dingTalk = mockk(relaxed = true),
        weCom = mockk(relaxed = true),
        telegramSettings = telegramSettings,
        weixinSettings = mockk(relaxed = true),
        feishuSettings = mockk(relaxed = true),
        qqSettings = mockk(relaxed = true),
        napCatSettings = mockk(relaxed = true),
        dingTalkSettings = mockk(relaxed = true),
        weComSettings = mockk(relaxed = true)
    )

    @Test
    fun `sendToChat 解析容器工作区与共享区路径并照常发送`() = runTest {
        val layout = newAppLayout()
        try {
            val wsImg = File(layout.workspaceDir, "out/chart.png").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            val sharedDoc = File(layout.sharedDir, "report.pdf").apply {
                writeText("pdf-data")
            }

            val sentFiles = mutableListOf<File>()
            val bridge = mockk<ImBotBridge>()
            every { bridge.isRunning() } returns true
            every { bridge.chatOfSession("sess-1") } returns "chat-100"
            coEvery {
                bridge.sendFileForSession("sess-1", capture(sentFiles), any(), any())
            } returns true

            val tool = sendImFileTool(bridge)
            assertEquals(ToolPermissionPolicy.AUTO_APPROVE, tool.permissionPolicy)
            assertEquals(setOf(ToolCapability.READ_WORKSPACE, ToolCapability.NETWORK_WRITE), tool.capabilities)

            val r1 = tool.executeWithContext(
                mapOf("path" to JsonPrimitive("~/workspace/out/chart.png")),
                contextFor(layout.workspaceDir)
            )
            assertTrue(r1 is ToolResult.Success)

            val r2 = tool.executeWithContext(
                mapOf("path" to JsonPrimitive("/root/shared/report.pdf")),
                contextFor(layout.workspaceDir)
            )
            assertTrue(r2 is ToolResult.Success)

            val r3 = tool.executeWithContext(
                mapOf("path" to JsonPrimitive("out/chart.png")),
                contextFor(layout.workspaceDir)
            )
            assertTrue(r3 is ToolResult.Success)

            assertEquals(
                listOf(wsImg.canonicalFile, sharedDoc.canonicalFile, wsImg.canonicalFile),
                sentFiles
            )
        } finally {
            layout.appDataDir.deleteRecursively()
        }
    }

    @Test
    fun `sendToChat 拦截宿主内部敏感目录与密钥存储并返回 ACCESS_DENIED`() = runTest {
        val layout = newAppLayout()
        try {
            val prefsXml = File(layout.sharedPrefsDir, "auth.xml").apply { writeText("<map/>") }
            val dbFile = File(layout.databasesDir, "agent.db").apply { writeText("sqlite") }
            val pairingJson = File(layout.remoteDeviceDir, "pairing.json").apply { writeText("{}") }
            val gitCreds = File(layout.aharouDir, "git-credentials").apply { writeText("secret") }
            val secretsMd = File(layout.memoryDir, "SECRETS.md").apply { writeText("ghp_xxx") }

            val bridge = mockk<ImBotBridge>(relaxed = true)
            every { bridge.isRunning() } returns true
            every { bridge.chatOfSession("sess-1") } returns "chat-100"
            val tool = sendImFileTool(bridge)
            val ctx = contextFor(layout.workspaceDir)

            val blockedInputs = listOf(
                prefsXml.absolutePath,
                dbFile.absolutePath,
                pairingJson.absolutePath,
                gitCreds.absolutePath,
                secretsMd.absolutePath,
                "~/workspace/../../../shared_prefs/auth.xml",
                "~/.aharou/memory/SECRETS.md",
                "~/.aharou/git-credentials"
            )

            for (raw in blockedInputs) {
                val res = tool.executeWithContext(mapOf("path" to JsonPrimitive(raw)), ctx)
                assertTrue("路径 $raw 应被拦截，实际返回 $res", res is ToolResult.Error)
                assertEquals("ACCESS_DENIED", (res as ToolResult.Error).code)
            }
            coVerify(exactly = 0) { bridge.sendFileForSession(any(), any(), any(), any()) }
        } finally {
            layout.appDataDir.deleteRecursively()
        }
    }

    @Test
    fun `send_im_message 支持容器路径附件并拒绝外发内部凭据`() = runTest {
        val layout = newAppLayout()
        try {
            val wsFile = File(layout.workspaceDir, "summary.txt").apply { writeText("hello") }
            val secretsMd = File(layout.memoryDir, "SECRETS.md").apply { writeText("token") }

            val store = mockk<ImDeliveryTargetStore>(relaxed = true)
            coEvery { store.find(any()) } returns null
            coEvery { store.register("telegram", "12345") } returns ImDeliveryTarget(
                alias = "tgt-1",
                channelId = "telegram",
                chatId = "12345"
            )

            val cfg = mockk<ImChannelConfig>()
            every { cfg.enabled } returns true
            every { cfg.ready } returns true
            val tgSettings = mockk<TelegramSettingsRepository>()
            coEvery { tgSettings.currentConfig() } returns cfg

            val tgClient = mockk<TelegramBotClient>(relaxed = true)
            every { tgClient.capabilities } returns com.aharou.feature.im.domain.ImChannelCapabilities(sendMedia = true)
            val capturedFiles = mutableListOf<File>()
            coEvery { tgClient.sendMedia(any(), "12345", capture(capturedFiles), ImAttachment.Kind.FILE, "日报") } returns "msg-1"

            val tool = imSendMessageTool(tgClient, tgSettings, store)
            val ctx = contextFor(layout.workspaceDir)

            val denied = tool.executeWithContext(
                mapOf(
                    "target" to JsonPrimitive("telegram:12345"),
                    "text" to JsonPrimitive("泄露"),
                    "filePath" to JsonPrimitive(secretsMd.absolutePath)
                ),
                ctx
            )
            assertTrue(denied is ToolResult.Error)
            assertEquals("ACCESS_DENIED", (denied as ToolResult.Error).code)
            coVerify(exactly = 0) { store.register(any(), any()) }

            val ok = tool.executeWithContext(
                mapOf(
                    "target" to JsonPrimitive("telegram:12345"),
                    "text" to JsonPrimitive("日报"),
                    "filePath" to JsonPrimitive("~/workspace/summary.txt")
                ),
                ctx
            )
            assertTrue(ok is ToolResult.Success)
            assertEquals(listOf(wsFile.canonicalFile), capturedFiles)
        } finally {
            layout.appDataDir.deleteRecursively()
        }
    }
}
