package com.aharou.feature.voice.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.aharou.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 音频会话：统一管理播报期间的音频焦点与「输出设备变化」事件。
 *
 * 此前完全没有这一层，带来两个实际毛病：播报时别的 App（音乐/导航）跟它对吼谁也不让；
 * 拔耳机后外放继续大声念，该停不停。这里申请瞬时焦点，并在失去焦点（被打断）
 * 或输出被切走（[AudioManager.ACTION_AUDIO_BECOMING_NOISY]）时，通过 [onInterrupted]
 * 通知播放方停掉当前音频。
 */
@Singleton
internal class VoiceAudioSession @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val lock = Any()

    /** 当前持有焦点的播放会话令牌 → 被打断回调，支持朗读与通话多播放器并存不互相冲掉焦点。 */
    private val activeTokens = LinkedHashMap<Any, () -> Unit>()

    private var focusRequest: AudioFocusRequest? = null
    private var noisyRegistered = false
    private var commUsers = 0
    private var savedAudioMode = AudioManager.MODE_NORMAL
    private var savedSpeakerphoneOn = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> notifyAllInterrupted()
            else -> Unit
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                notifyAllInterrupted()
            }
        }
    }

    private fun notifyAllInterrupted() {
        val callbacks = synchronized(lock) { activeTokens.values.toList() }
        callbacks.forEach { runCatching { it.invoke() } }
    }

    /** 为单个播放生命周期申请焦点并返回专属令牌；结束时传回 [abandonFocus]，绝不误放其它正在响的播放器焦点。 */
    fun acquireFocus(onInterrupted: () -> Unit): Any {
        val token = Any()
        synchronized(lock) {
            val wasEmpty = activeTokens.isEmpty()
            activeTokens[token] = onInterrupted
            if (wasEmpty) {
                runCatching {
                    val request = focusRequest ?: buildFocusRequest().also { focusRequest = it }
                    if (audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                        registerNoisyReceiver()
                    }
                }.onFailure { FileLogger.w(TAG, "申请音频焦点失败", it) }
            }
        }
        return token
    }

    /** 释放指定令牌对应的焦点注册；仅当全部活跃播放器都已结束时才向系统归还焦点。 */
    fun abandonFocus(token: Any?) {
        if (token == null) return
        synchronized(lock) {
            if (activeTokens.remove(token) == null || activeTokens.isNotEmpty()) return
            runCatching {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            }.onFailure { FileLogger.w(TAG, "释放音频焦点失败", it) }
            focusRequest = null
            unregisterNoisyReceiver()
        }
    }

    /**
     * 进入通话音频模式（启用系统回声消除与通话路由），保存进入前状态以便精确还原。
     * 已连接蓝牙音频或有线耳机时保持当前外设路由，禁止强切手机外放扬声器。
     */
    @Suppress("DEPRECATION")
    fun enterCommunicationMode() = synchronized(lock) {
        commUsers++
        if (commUsers > 1) return@synchronized
        runCatching {
            savedAudioMode = audioManager.mode
            savedSpeakerphoneOn = audioManager.isSpeakerphoneOn
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (!hasExternalHeadsetConnected()) {
                audioManager.isSpeakerphoneOn = true
            }
        }.onFailure { FileLogger.w(TAG, "进入通话音频模式失败", it) }
    }

    /** 退出通话音频模式，最后一个使用者退出时恢复进入前的模式与扬声器状态。 */
    @Suppress("DEPRECATION")
    fun exitCommunicationMode() = synchronized(lock) {
        if (commUsers <= 0) return@synchronized
        commUsers--
        if (commUsers > 0) return@synchronized
        runCatching {
            audioManager.isSpeakerphoneOn = savedSpeakerphoneOn
            audioManager.mode = savedAudioMode
        }.onFailure { FileLogger.w(TAG, "退出通话音频模式失败", it) }
    }

    private fun hasExternalHeadsetConnected(): Boolean = runCatching {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
            when (device.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET -> true
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        }
    }.getOrDefault(false)

    private fun buildFocusRequest(): AudioFocusRequest = AudioFocusRequest.Builder(
        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
    )
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        // 被别的 App 压低音量时直接暂停，比压着嗓子继续念更清楚
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener(focusListener)
        .build()

    private fun registerNoisyReceiver() {
        if (noisyRegistered) return
        runCatching {
            ContextCompat.registerReceiver(
                context,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            noisyRegistered = true
        }.onFailure { FileLogger.w(TAG, "注册输出设备变化监听失败", it) }
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyRegistered) return
        runCatching { context.unregisterReceiver(noisyReceiver) }
            .onFailure { FileLogger.w(TAG, "注销输出设备变化监听失败", it) }
        noisyRegistered = false
    }

    private companion object {
        const val TAG = "VoiceAudioSession"
    }
}
