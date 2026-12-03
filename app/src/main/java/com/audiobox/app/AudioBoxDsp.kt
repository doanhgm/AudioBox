package com.audiobox.app

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import kotlin.math.ln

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

    // Tầng 1: DynamicsProcessing (ROM hỗ trợ)
    private var dynamics: DynamicsProcessing? = null

    // Tầng 2: Fallback tương thích mọi ROM LineageOS
    private var equalizer: Equalizer? = null
    private var loudness: LoudnessEnhancer? = null
    private var bassBoost: BassBoost? = null

    // Dùng chung cho cả 2 tầng
    private var virtualizer: Virtualizer? = null

    private var attachedSessionId: Int = -1
    private var effectsReady: Boolean = false
    private var usingFallback: Boolean = false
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

    private val speakerBassStrength = shortArrayOf(220, 420, 80, 100)
    private val headphoneBassStrength = shortArrayOf(450, 750, 180, 150)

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
        if (attachedSessionId == sessionId && effectsReady) return
        releaseEffectsOnly()
        attachedSessionId = sessionId

        // Thử Tầng 1: DynamicsProcessing
        val dpOk = runCatching {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                true, 10,
                true, 3,
                false, 0,
                true
            ).build()
            dynamics = DynamicsProcessing(0, sessionId, config)
            true
        }.getOrDefault(false)

        virtualizer = runCatching { Virtualizer(0, sessionId) }.getOrNull()

        if (dpOk && dynamics != null) {
            usingFallback = false
            effectsReady = true
            return
        }

        // Chuyển Tầng 2: Equalizer + LoudnessEnhancer + BassBoost
        equalizer = runCatching { Equalizer(0, sessionId) }.getOrNull()
        loudness = runCatching { LoudnessEnhancer(sessionId) }.getOrNull()
        bassBoost = runCatching { BassBoost(0, sessionId) }.getOrNull()

        if (equalizer != null || loudness != null || bassBoost != null || virtualizer != null) {
            usingFallback = true
            effectsReady = true
        } else {
            effectsReady = false
            usingFallback = false
        }
    }

    @Synchronized
    fun applyFromPrefs(isPlaying: Boolean) {
        isHeadphoneActive = resolveHeadphone()
        val enabled = AudioPrefs.isDspEnabled(context)

        // Báo cho BoomBox tạm nghỉ khi AudioBox đang chạy DSP riêng
        notifyBoomBox(enabled && isPlaying && effectsReady)

        if (!enabled) {
            setAllEnabled(false)
            statusText = "DSP nội bộ đang tắt"
            return
        }

        if (!effectsReady) {
            statusText = if (attachedSessionId > 0) {
                "ROM không hỗ trợ gắn DSP cho phiên phát này"
            } else {
                "Sẵn sàng gắn DSP khi phát nhạc"
            }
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

        val ok = if (!usingFallback && dynamics != null) {
            applyDynamics(dynamics!!, preGainDb, gains)
        } else {
            applyLegacyEffects(preset, preGainDb, gains)
        }

        if (ok) {
            applyVirtualizer(widening)
            val outName = if (isHeadphoneActive) "Tai nghe" else "Loa ngoài"
            val tag = if (usingFallback) "EQ+Boost" else "DSP Pro"
            statusText = "DSP BẬT ($tag) • $outName • ${AudioPrefs.PRESET_NAMES[preset]}"
        }
    }

    private fun applyDynamics(dp: DynamicsProcessing, preGainDb: Float, gains: FloatArray): Boolean {
        return runCatching {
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
            true
        }.getOrElse { e ->
            statusText = "Lỗi áp dụng DSP: ${e.message ?: e.javaClass.simpleName}"
            false
        }
    }

    private fun applyLegacyEffects(preset: Int, preGainDb: Float, gains: FloatArray): Boolean {
        var anyApplied = false

        equalizer?.let { eq ->
            runCatching {
                val range = eq.bandLevelRange
                val minMb = range[0].toInt()
                val maxMb = range[1].toInt()
                val numBands = eq.numberOfBands.toInt()
                for (b in 0 until numBands) {
                    val bandIdx = b.toShort()
                    val centerHz = eq.getCenterFreq(bandIdx) / 1000f
                    val targetDb = interpolateGainDb(centerHz, gains)
                    val targetMb = (targetDb * 100f).toInt().coerceIn(minMb, maxMb)
                    eq.setBandLevel(bandIdx, targetMb.toShort())
                }
                eq.enabled = true
                anyApplied = true
            }
        }

        loudness?.let { ld ->
            runCatching {
                val gainMb = (preGainDb * 100f).toInt().coerceIn(0, 1000)
                ld.setTargetGain(gainMb)
                ld.enabled = gainMb > 0
                anyApplied = true
            }
        }

        bassBoost?.let { bb ->
            runCatching {
                val strength: Short = if (preset in 0..3) {
                    if (isHeadphoneActive) headphoneBassStrength[preset] else speakerBassStrength[preset]
                } else {
                    val avgLow = (gains[0] + gains[1]) / 2f
                    val scale = if (isHeadphoneActive) 65f else 35f
                    (avgLow * scale).toInt().coerceIn(0, 750).toShort()
                }
                if (bb.strengthSupported && strength > 0) {
                    bb.setStrength(strength)
                    bb.enabled = true
                } else {
                    bb.enabled = false
                }
                anyApplied = true
            }
        }

        if (!anyApplied) {
            statusText = "Không thể kích hoạt bộ EQ/Boost"
        }
        return anyApplied
    }

    private fun applyVirtualizer(widening: Int) {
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
    }

    private fun interpolateGainDb(freqHz: Float, gains: FloatArray): Float {
        if (freqHz <= EQ_FREQS.first()) return gains.first()
        if (freqHz >= EQ_FREQS.last()) return gains.last()
        for (i in 0 until EQ_FREQS.size - 1) {
            val f0 = EQ_FREQS[i]
            val f1 = EQ_FREQS[i + 1]
            if (freqHz in f0..f1) {
                val t = (ln(freqHz) - ln(f0)) / (ln(f1) - ln(f0))
                return gains[i] + (gains[i + 1] - gains[i]) * t
            }
        }
        return 0f
    }

    private fun setAllEnabled(enabled: Boolean) {
        runCatching { dynamics?.enabled = enabled }
        runCatching { equalizer?.enabled = enabled }
        runCatching { loudness?.enabled = enabled }
        runCatching { bassBoost?.enabled = enabled }
        runCatching { virtualizer?.enabled = enabled }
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
        effectsReady = false
        usingFallback = false
        runCatching { dynamics?.enabled = false; dynamics?.release() }
        dynamics = null
        runCatching { equalizer?.enabled = false; equalizer?.release() }
        equalizer = null
        runCatching { loudness?.enabled = false; loudness?.release() }
        loudness = null
        runCatching { bassBoost?.enabled = false; bassBoost?.release() }
        bassBoost = null
        runCatching { virtualizer?.enabled = false; virtualizer?.release() }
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
