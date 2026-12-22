package com.aharou.feature.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

class ProxyYamlTest {
    private val sample = """
        proxies:
          - {name: First, type: anytls, server: first.example.org, port: 443, sni: edge.example.org, password: 00123, udp: true}
          - {name: Second, type: anytls, server: second.example.org, port: 8443, password: off}
        proxy-groups:
          - {name: Choice, type: select, proxies: [Auto, Failover, First, Second, DIRECT]}
          - {name: Auto, type: url-test, proxies: [First, Second], url: 'http://localhost/', interval: 300, tolerance: 40}
          - {name: Failover, type: fallback, proxies: [First, Second], interval: 600}
        rules:
          - DOMAIN,example.org,Choice
          - DOMAIN-SUFFIX,example.com,Auto
          - DOMAIN-KEYWORD,example,Failover
          - IP-CIDR,192.0.2.0/24,DIRECT,no-resolve
          - IP-CIDR6,2001:db8::/32,DIRECT,no-resolve
          - GEOIP,CN,DIRECT
          - MATCH,Choice
    """.trimIndent()

    private fun load(bytes: ByteArray) = Yaml(SafeConstructor(LoaderOptions())).load<Map<String, Any>>(bytes.inputStream())

    @Test
    fun `preserves AnyTLS scalar credentials, supported rules and group choices`() {
        val parsed = ProxyYaml.parse(("\uFEFF" + sample).toByteArray())
        assertEquals(listOf("First", "Second"), parsed.nodes)
        assertEquals(7, parsed.ruleCount)
        assertEquals(listOf("select", "url-test", "fallback", "select"), parsed.groups.map { it.type })
        assertEquals(listOf("DIRECT", "REJECT", "First", "Second", "Choice", "Auto", "Failover"), parsed.groups.last().choices)
        val selected = parsed.selections(mapOf("Choice" to "Second", "Auto" to "First", "Gone" to "Second"))
        assertEquals(mapOf("GLOBAL" to "Auto", "Choice" to "Second"), selected)
        assertEquals(
            mapOf("GLOBAL" to "Choice", "Choice" to "Auto"),
            parsed.selections(mapOf("GLOBAL" to "Choice", "Choice" to "Gone"))
        )
        assertEquals(
            mapOf("GLOBAL" to "Auto", "Choice" to "Second"),
            parsed.selections(mapOf("GLOBAL" to "Gone", "Choice" to "Second"))
        )
        assertEquals("Choice", parsed.ruleTarget)
        for (mode in RoutingMode.entries) {
            val result = load(parsed.render(mode, selected))
            assertEquals(mode.name.lowercase(), result["mode"])
            val rules = result["rules"] as List<*>
            assertEquals("IP-CIDR6,2001:db8::/32,DIRECT,no-resolve", rules[4])
            assertEquals("GEOIP,CN,DIRECT", rules[5])
            assertEquals("MATCH,Choice", rules.last())
            val nodes = result["proxies"] as List<*>
            assertEquals("00123", (nodes[0] as Map<*, *>)["password"])
            assertEquals("off", (nodes[1] as Map<*, *>)["password"])
            assertEquals(true, (nodes[0] as Map<*, *>)["udp"])
            val groups = result["proxy-groups"] as List<*>
            assertEquals(3, groups.size)
            assertEquals("Second", ((groups[0] as Map<*, *>)["proxies"] as List<*>).first())
            assertEquals(40, (groups[1] as Map<*, *>)["tolerance"])
            assertEquals(600, (groups[2] as Map<*, *>)["interval"])
        }
    }

    @Test
    fun `runtime projection cannot supply listeners scripts paths providers or DNS`() {
        val hostile = """
            external-controller: 0.0.0.0:9090
            allow-lan: true
            mixed-port: 7890
            tun: {enable: true}
            script: {code: forbidden}
            geodata-mode: true
            proxy-providers: {config: {path: forbidden}}
            rule-providers: {config: {url: 'http://localhost/'}}
            dns: {listen: 0.0.0.0:53, nameserver: [localhost]}
        """.trimIndent() + "\n" + sample.replace("udp: true", "udp: true, path: forbidden, private-key: forbidden")
        val bytes = ProxyYaml.parse(hostile.toByteArray()).render(RoutingMode.RULE, emptyMap())
        assertFalse(bytes.decodeToString().contains("forbidden"))
        assertFalse(bytes.decodeToString().contains("localhost"))
        val result = load(bytes)
        assertEquals(false, result["allow-lan"])
        assertTrue(result.keys.intersect(setOf("external-controller", "mixed-port", "tun", "script", "geodata-mode", "proxy-providers", "rule-providers")).isEmpty())
        val dns = result["dns"] as Map<*, *>
        assertEquals(true, dns["enable"])
        assertFalse(dns.containsKey("listen"))
        assertTrue((dns["nameserver"] as List<*>).all { it.toString().startsWith("https://") })
    }

    @Test
    fun `runtime produces no anchors even for empty collections`() {
        val minimal = sample.substringBefore("proxy-groups:").replace("password: off", "password: off, alpn: []")
        for (input in listOf(minimal, sample)) {
            val bytes = ProxyYaml.parse(input.toByteArray()).render(RoutingMode.RULE, emptyMap())
            assertFalse(Regex("[&*]id\\d+").containsMatchIn(bytes.decodeToString()))
            assertEquals(2, ProxyYaml.parse(bytes).nodes.size)
        }
    }

    @Test
    fun `invalid or ambiguous input fails with no source data in exception`() {
        listOf(
            "proxies: []\n$sample", "$sample\n---\n$sample", "data: !custom forbidden\n$sample",
            "data: &a [*a]\n$sample", "data: " + "[".repeat(40) + "0" + "]".repeat(40) + "\n$sample",
            sample.replace("name: Second", "name: First"), sample.replace("name: First", "name: GLOBAL"),
            sample.replace("first.example.org", "127.0.0.1"), sample.replace("first.example.org", "localhost"),
            sample.replace("port: 443", "port: 65536"), sample.replace("MATCH,Choice", "MATCH,Gone"),
            sample.replace("MATCH,Choice", "RULE-SET,remote,Choice"), sample.replace("password: off", "password: []"),
            sample.replace("MATCH,Choice", "IP-ASN,64496,Choice"), sample.replace("DOMAIN,example.org", "DOMAIN,"),
            sample.replace("type: anytls", "type: ss"), sample.replace("type: anytls", "type: vmess"),
            sample.replace("type: anytls", "type: vless"), sample.replace("udp: true", "fingerprint: invalid"),
            sample.replace("[Auto, Failover, First, Second, DIRECT]", "[Choice]"),
            sample.replace("[First, Second]", "[Choice, Second]")
        ).forEach { raw ->
            val error = assertThrows(IllegalArgumentException::class.java) { ProxyYaml.parse(raw.toByteArray()) }
            assertEquals("PROXY_YAML_INVALID", error.message)
            assertEquals(null, error.cause)
        }
        assertThrows(IllegalArgumentException::class.java) { ProxyYaml.parse(ByteArray(ProxyYaml.MAX_BYTES + 1)) }
        assertThrows(IllegalArgumentException::class.java) { ProxyYaml.parse(byteArrayOf(0xff.toByte())) }
    }

    @Test
    fun `subscription URL check rejects insecure and local literals without fetching`() {
        assertEquals("feed.example.org", ProxyYaml.subscriptionUrl("https://feed.example.org/sub").host)
        listOf("http://feed.example.org", "https://name@feed.example.org", "https://localhost/",
            "https://[::1]/", "https://[fd00::1]/", "https://10.20.30.1/", "https://169.254.169.254/",
            "https://127.1/", "file:///forbidden").forEach { input ->
            val error = assertThrows(IllegalArgumentException::class.java) { ProxyYaml.subscriptionUrl(input) }
            assertEquals("PROXY_URL_INVALID", error.message)
            assertEquals(null, error.cause)
        }
    }
}
