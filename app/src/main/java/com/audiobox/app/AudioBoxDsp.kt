package com.audiobox.app

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Virtualizer

class AudioBoxDsp(private val context: Context) {

    companion object {
        const val ACTION_BOOMBOX_SYNC = "com.audiobox.app.DSP_STATE"
        val EQ_FREQS = floatArrayOf(
            31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f
        )
        val EQ_LABELS = arrayOf(
            "31Hz", "62Hz", "125Hz", "250Hz", "500Hz", "1kHz", "2kHz", "4kHz", "8kHz", "16kHz"
        )
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var dynamics: DynamicsProcessing? = null
    private var virtualizer: Virtualizer? = null
    private var attachedSessionId: Int = -1
    private var lastBoomBoxYieldSent: Boolean = false

    @Volatile
    var statusText: String = "DSP đang tắt"
        private set

    @Volatile
    var isHeadphoneActive: Boolean = false
        private set

    private val speakerPresets = arrayOf(
        floatArrayOf(-9.0f, -4.0f, 4.5f, 3.5f, 0.5f, 1.5f, 3.5f, 4.0f, 4.5f, 3.5f),   // BoomSound
        floatArrayOf(-7.0f, -1.5f, 6.5f, 5.0f, 1.0f, 0.5f, 2.0f, 2.5f, 3.0f, 2.0f),   // Bass Đầm
        floatArrayOf(-10.0f, -5.0f, 1.5f, 1.5f, 2.0f, 3.5f, 5.0f, 4.5f, 3.0f, 2.0f),  // Vocal Sáng
        floatArrayOf(-4.0f, -1.0f, 1.5f, 1.0f, 0.0f, 0.5f, 1.5f, 1.5f, 1.5f, 1.0f)    // Tự nhiên
    )

    private val headphonePresets = arrayOf(
        floatArrayOf(4.0f, 5.0f, 3.5f, 1.5f, 0.0f, 1.0f, 2.5f, 3.0f, 4.0f, 3.5f),     // BoomSound
        floatArrayOf(6.5f, 7.0f, 5.0f, 2.5f, 0.5f, 0.0f, 1.5f, 2.0f, 2.5f, 2.0f),     // Bass Đầm
        floatArrayOf(1.0f, 1.5f, 1.0f, 1.5f, 2.5f, 4.0f, 4.5f, 3.5f, 2.5f, 2.0f),     // Vocal Sáng
        floatArrayOf(0.5f, 0.5f, 0.0f, 0.0f, 0.0f, 0.0f, 0.5f, 0.5f, 0.5f, 0.5f)      // Tự nhiên
    )

    fun detectHeadphone(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        for (dev in outputs) {
            when (dev.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_LINE_ANALOG,
                AudioDeviceInfo.TYPE_LINE_DIGITAL -> return true
            }
        }
        return false
    }

    private fun resolveHeadphone(): Boolean = when (AudioPrefs.getOutputMode(context)) {
        AudioPrefs.MODE_SPEAKER -> false
        AudioPrefs.MODE_HEADPHONE -> true
        else -> detectHeadphone()
    }

    fun getCurrentBandTenths(): IntArray {
        val preset = AudioPrefs.getPreset(context)
        if (preset == 4) return AudioPrefs.getCustomEqTenths(context)
        val arr = if (resolveHeadphone()) headphonePresets[preset] else speakerPresets[preset]
        return IntArray(10) { i -> (arr[i] * 10f).toInt() }
    }

    @Synchronized
    fun attach(sessionId: Int) {
        if (sessionId <= 0) return
        if (attachedSessionId == sessionId && dynamics != null) return
        releaseEffectsOnly()
        attachedSessionId = sessionId
        runCatching {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                true, 10,
                true, 3,
                false, 0,
                true
            ).build()
            dynamics = DynamicsProcessing(0, sessionId, config)
            virtualizer = runCatching { Virtualizer(0, sessionId) }.getOrNull()
        }
    }

    @Synchronized
    fun applyFromPrefs(isPlaying: Boolean) {
        isHeadphoneActive = resolveHeadphone()
        val enabled = AudioPrefs.isDspEnabled(context)

        // Tự báo cho BoomBox tạm nghỉ khi AudioBox đang phát bằng DSP riêng
        notifyBoomBox(enabled && isPlaying)

        val dp = dynamics
        if (!enabled || dp == null) {
            runCatching { dynamics?.enabled = false }
            runCatching { virtualizer?.enabled = false }
            statusText = if (!enabled) "DSP nội bộ đang tắt" else "Sẵn sàng gắn DSP khi phát nhạc"
            return
        }

        val preset = AudioPrefs.getPreset(context)
        val preGainDb = AudioPrefs.getPreGainTenths(context) / 10.0f
        val widening = AudioPrefs.getWidening(context)
        val gains = if (preset == 4) {
            val custom = AudioPrefs.getCustomEqTenths(context)
            FloatArray(10) { i -> custom[i] / 10.0f }
        } else {
            if (isHeadphoneActive) headphonePresets[preset] else speakerPresets[preset]
        }

        runCatching {
            dp.setInputGainAllChannelsTo(preGainDb)

            val preEq = DynamicsProcessing.Eq(true, true, EQ_FREQS.size)
            for (i in EQ_FREQS.indices) {
                preEq.setBand(i, DynamicsProcessing.EqBand(true, EQ_FREQS[i], gains[i]))
            }
            dp.setPreEqAllChannelsTo(preEq)

            val mbc = DynamicsProcessing.Mbc(true, true, 3)
            if (isHeadphoneActive) {
                mbc.setBand(0, DynamicsProcessing.MbcBand(true, 250f, 12f, 110f, 2.0f, -22f, 6f, -90f, 1.0f, 0.5f, 1.0f))
                mbc.setBand(1, DynamicsProcessing.MbcBand(true, 2500f, 8f, 90f, 1.8f, -22f, 6f, -90f, 1.0f, 0.0f, 1.0f))
                mbc.setBand(2, DynamicsProcessing.MbcBand(true, 20000f, 5f, 70f, 1.8f, -22f, 6f, -90f, 1.0f, 0.5f, 1.0f))
            } else {
                mbc.setBand(0, DynamicsProcessing.MbcBand(true, 250f, 10f, 100f, 3.0f, -18f, 6f, -90f, 1.0f, 1.5f, 2.0f))
                mbc.setBand(1, DynamicsProcessing.MbcBand(true, 2500f, 5f, 80f, 2.5f, -20f, 6f, -90f, 1.0f, 1.0f, 2.5f))
                mbc.setBand(2, DynamicsProcessing.MbcBand(true, 20000f, 3f, 60f, 2.5f, -20f, 6f, -90f, 1.0f, 1.0f, 2.0f))
            }
            dp.setMbcAllChannelsTo(mbc)

            val limiter = DynamicsProcessing.Limiter(
                true, true, 0, 1.0f, 60.0f, 10.0f, -1.0f, 0.0f
            )
            dp.setLimiterAllChannelsTo(limiter)
            dp.enabled = true

            virtualizer?.let { virt ->
                runCatching {
                    val eff = if (isHeadphoneActive) widening else (widening * 0.45f).toInt()
                    if (eff > 0 && virt.strengthSupported) {
                        virt.setStrength((eff * 10).coerceIn(0, 1000).toShort())
                        virt.enabled = true
                    } else {
                        virt.enabled = false
                    }
                }
            }

            val outName = if (isHeadphoneActive) "Tai nghe" else "Loa ngoài"
            statusText = "DSP BẬT • $outName • ${AudioPrefs.PRESET_NAMES[preset]}"
        }
    }

    private fun notifyBoomBox(active: Boolean) {
        if (lastBoomBoxYieldSent == active) return
        lastBoomBoxYieldSent = active
        runCatching {
            context.sendBroadcast(
                Intent(ACTION_BOOMBOX_SYNC)
                    .putExtra("active", active)
                    .setPackage("com.boombox.app")
            )
        }
    }

    private fun releaseEffectsOnly() {
        runCatching {
            dynamics?.enabled = false
            dynamics?.release()
        }
        dynamics = null
        runCatching {
            virtualizer?.enabled = false
            virtualizer?.release()
        }
        virtualizer = null
        attachedSessionId = -1
    }

    @Synchronized
    fun release() {
        notifyBoomBox(false)
        releaseEffectsOnly()
    }
}
// END AudioBoxDsp
