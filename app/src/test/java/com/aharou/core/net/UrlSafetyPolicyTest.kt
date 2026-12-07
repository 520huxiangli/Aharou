package com.aharou.core.net

import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.search.WebFetchTool
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlSafetyPolicyTest {

    @Test
    fun `isBlockedAddress 拦截环回与私网及链路本地并放行公网地址`() {
        assertTrue(UrlSafetyPolicy.isBlockedAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(UrlSafetyPolicy.isBlockedAddress(InetAddress.getByName("::1")))
        assertTrue(UrlSafetyPolicy.isBlockedAddress(InetAddress.getByName("10.0.0.1")))
        assertTrue(UrlSafetyPolicy.isBlockedAddress(InetAddress.getByName("172.16.5.4")))
        assertTrue(UrlSafetyPolicy.isBlockedAddress(InetAddress.getByName("192.168.1.10")))
        assertTrue(UrlSafetyPolicy.isBlockedAddress(InetAddress.getByName("169.254.169.254")))
        assertTrue(UrlSafetyPolicy.isBlockedAddress(InetAddress.getByName("100.64.0.1")))
        assertTrue(
            UrlSafetyPolicy.isBlockedAddress(
                InetAddress.getByAddress(
                    byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 127, 0, 0, 1)
                )
            )
        )
        assertFalse(UrlSafetyPolicy.isBlockedAddress(InetAddress.getByName("93.184.216.34")))
    }

    @Test
    fun `safeDns 对连接阶段解析出内网地址的域名直接抛 BlockedAddressException`() {
        val rebindingDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                if (hostname == "rebind.attacker.example") {
                    listOf(InetAddress.getByName("127.0.0.1"))
                } else {
                    listOf(InetAddress.getByName("93.184.216.34"))
                }
        }
        val guarded = UrlSafetyPolicy.safeDns(rebindingDns)

        val allowed = guarded.lookup("public.example")
        assertEquals(1, allowed.size)
        assertEquals("93.184.216.34", allowed.first().hostAddress)

        assertThrows(UrlSafetyPolicy.BlockedAddressException::class.java) {
            guarded.lookup("rebind.attacker.example")
        }
    }

    @Test
    fun `WebFetchTool 单次连接走 safeDns 阻断短 TTL DNS Rebinding 且不二次预检`() = runTest {
        val lookupCalls = AtomicInteger(0)
        // 模拟攻击者 DNS：若存在预检 + 真实请求两次解析，第二次将切到 127.0.0.1；
        // 修复后预检不再调 DNS，连接阶段唯一一次解析若返回 127.0.0.1 会被 safeDns 当场拦下。
        val dns = UrlSafetyPolicy.safeDns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                lookupCalls.incrementAndGet()
                return listOf(InetAddress.getByName("127.0.0.1"))
            }
        })
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .dns(dns)
            .build()
        val tool = WebFetchTool(client, enforceSafetyPolicy = true)

        val result = tool.execute(mapOf("url" to JsonPrimitive("http://rebind.attacker.example/secret")))
        assertTrue("预期返回安全拒绝 Error，实际为 $result", result is ToolResult.Error)
        val message = (result as ToolResult.Error).message
        assertTrue("错误信息应包含内网拒绝提示：$message", message.contains("拒绝访问本机或内网地址"))
        assertEquals("DNS 只应在建连阶段解析一次，不应存在预检二次解析", 1, lookupCalls.get())
    }

    @Test
    fun `WebFetchTool 关闭安全策略开关时允许本地环回服务供离线单测使用`() = runTest {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val acceptThread = Thread {
                runCatching {
                    server.accept().use { socket ->
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val html = "<html><body><h1>Hello Local Test</h1><p>Safe switch works.</p></body></html>"
                        val bodyBytes = html.toByteArray(Charsets.UTF_8)
                        val header = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/html; charset=utf-8\r\n" +
                            "Content-Length: ${bodyBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(header.toByteArray(Charsets.UTF_8))
                            write(bodyBytes)
                            flush()
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

            val testClient = OkHttpClient.Builder().followRedirects(false).build()
            val tool = WebFetchTool(testClient, enforceSafetyPolicy = false)
            val res = tool.execute(mapOf("url" to JsonPrimitive("http://127.0.0.1:${server.localPort}/page")))
            acceptThread.join(2000)

            assertTrue("测试模式应允许本地环回抓取，实际返回 $res", res is ToolResult.Success)
            val data = (res as ToolResult.Success).data as JsonObject
            val content = data["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            assertTrue(content.contains("Hello Local Test"))
            assertTrue(content.contains("Safe switch works."))
        }
    }
}
