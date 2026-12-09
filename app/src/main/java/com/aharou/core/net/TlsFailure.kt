package com.aharou.core.net

import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * 把「TLS 握手失败」拆成用户能据此动手的三种原因。
 *
 * 原先这两类异常只被笼统判成「TLS 失败、不重试」，用户看到的就是一句「SSL 握手失败」——
 * 但证书过期（多半是设备时间不对）和证书不受信任（代理/抓包软件/公司网关重签，或服务端没带
 * 中间证书）的处置方式完全不同，混在一句里等于什么都没说。
 *
 * 关键点是必须沿 `Throwable.cause` 链找：OkHttp 会把真正的原因包在
 * `SSLHandshakeException` 底下，只看顶层类型永远只能得到「握手失败」。
 *
 * 纯函数、无副作用、不依赖 Android 框架，便于单测。
 */
object TlsFailure {

    enum class Kind {
        /** 证书链没有落在受信任的根上：代理 / VPN / 抓包工具重签、自签服务端、缺中间证书。 */
        UNTRUSTED,

        /** 链上某张证书已过期或还没生效——最常见的原因是设备时间不对。 */
        EXPIRED_OR_CLOCK,

        /** 证书本身有效但签给了别的域名：门户劫持（captive portal）或连接被改写。 */
        HOSTNAME_MISMATCH,
    }

    /**
     * 归类失败原因；不是证书类失败（普通断线、超时）返回 null，调用方保留原有归类。
     *
     * 匹配顺序按「越具体越先」：过期证书同样会包在 `CertPathValidatorException` 里，
     * 先判时间问题，否则会被「不受信任」吃掉。
     */
    fun classify(error: Throwable): Kind? {
        val chain = causeChain(error)
        if (chain.none { it is SSLException || it is CertificateException }) return null
        if (chain.any { it is CertificateExpiredException || it is CertificateNotYetValidException }) {
            return Kind.EXPIRED_OR_CLOCK
        }
        if (chain.any { it is SSLPeerUnverifiedException }) return Kind.HOSTNAME_MISMATCH
        if (chain.any {
                it is CertPathValidatorException ||
                    it.message?.contains("Trust anchor for certification path not found") == true
            }
        ) {
            return Kind.UNTRUSTED
        }
        return null
    }

    /**
     * 是否是证书类失败（用于「不重试」判定）。
     *
     * 保持旧语义：顶层 `SSLHandshakeException` 一律算（握手谈崩了重试也没用）；
     * 额外补上「被包装在下层 cause 里的 CertificateException」——以前只看顶层类型，撞到包装层时
     * 会被下面的 IOException 分支当成可重试，白白重试 6 次才失败。
     */
    fun isCertificateFailure(error: Throwable): Boolean =
        error is javax.net.ssl.SSLHandshakeException || causeChain(error).any { it is CertificateException }

    /** 一步到位：证书类失败返回那一句人话，其它异常返回 null。供错误信息生成处直接调用。 */
    fun detailOrNull(error: Throwable): String? = classify(error)?.let { humanHint(it) }

    /**
     * 一句话人话，直接拼进错误文案。
     *
     * 文案写在这里而不是 strings.xml：本次改动的约束是不动资源文件；这几句属于「错误详情」，
     * 与上游返回的服务端错误文本同一条通路下发，后续可整体迁到资源里。
     */
    fun humanHint(kind: Kind, host: String? = null): String {
        val where = if (host.isNullOrBlank()) "" else "（$host）"
        return when (kind) {
            Kind.EXPIRED_OR_CLOCK ->
                "服务器证书不在有效期内$where，通常是手机时间不对，校准时间后重试"
            Kind.HOSTNAME_MISMATCH ->
                "服务器证书签给了别的域名$where，可能连到了公共 Wi-Fi 登录页或连接被改写"
            Kind.UNTRUSTED ->
                "服务器证书不受本机信任$where，如果开了代理、VPN 或抓包软件，先关掉再试"
        }
    }

    /** 从 URL 里取出主机名，仅用于错误文案；取不到就返回 null（不展示半截地址）。 */
    fun hostOf(baseUrl: String?): String? =
        runCatching { java.net.URI(baseUrl?.trim().orEmpty()).host }.getOrNull()?.takeIf { it.isNotBlank() }

    /** 沿 cause 链取最多 [LIMIT] 层，同时防自引用死循环。 */
    private fun causeChain(error: Throwable): List<Throwable> {
        val chain = ArrayList<Throwable>(8)
        var current: Throwable? = error
        while (current != null && chain.size < LIMIT) {
            chain.add(current)
            val next = current.cause
            if (next === current) break
            current = next
        }
        return chain
    }

    private const val LIMIT = 12
}
