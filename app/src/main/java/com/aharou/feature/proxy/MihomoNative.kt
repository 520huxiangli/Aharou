package com.aharou.feature.proxy

import android.content.Context
import android.net.VpnService
import android.util.AtomicFile
import androidx.annotation.Keep
import java.io.File
import java.security.MessageDigest

@Keep
object MihomoNative {
    private const val GEO_SHA256 = "ad4dfb7dea31c94bb637721f43cf0e9adba27cb6ea0910327d16d53d228ce7eb"

    init {
        System.loadLibrary("aharou_mihomo")
    }

    @Synchronized
    fun prepare(context: Context, yaml: ByteArray): String {
        require(yaml.isNotEmpty())
        val home = File(context.noBackupFilesDir, "mihomo")
        check(home.isDirectory || home.mkdirs())
        val db = AtomicFile(File(home, "geoip.metadb"))
        val expected = GEO_SHA256.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val digest = MessageDigest.getInstance("SHA-256")
        val valid = runCatching {
            db.openRead().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val n = input.read(buffer)
                    if (n == -1) break
                    digest.update(buffer, 0, n)
                }
                digest.digest().contentEquals(expected)
            }
        }.getOrDefault(false)
        if (!valid) {
            val output = db.startWrite()
            try {
                context.assets.open("mihomo/geoip.metadb").use { it.copyTo(output) }
                db.finishWrite(output)
            } catch (e: Throwable) {
                db.failWrite(output)
                throw e
            }
        }
        return home.absolutePath
    }

    external fun validate(home: String, yaml: ByteArray): String
    external fun start(home: String, yaml: ByteArray, fd: Int, protector: VpnService): String
    external fun stop()
    external fun select(group: String, node: String): Boolean
    external fun delay(node: String): Int
    external fun speed(node: String): Int
    external fun dns(video: Boolean): String
    external fun selected(): String
}
