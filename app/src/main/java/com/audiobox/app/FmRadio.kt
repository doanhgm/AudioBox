package com.audiobox.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.caf.fmradio.IFMRadioService
import java.util.Locale
import java.util.concurrent.Executors

internal class FmRadio(context: Context, private val onChange: () -> Unit) {
    data class State(
        val busy: Boolean = false,
        val frequency: Int? = null,
        val message: String = "Đang tắt",
    )

    companion object {
        private const val FM_PACKAGE = "com.caf.fmradio"
        private const val FM_SERVICE = "$FM_PACKAGE.FMRadioService"
        private const val FM_DESCRIPTOR = "$FM_PACKAGE.IFMRadioService"
        private const val BIND_TIMEOUT_MS = 5000L
        val band = 87_500..108_000

        fun format(khz: Int): String = String.format(Locale.US, "%.1f", khz / 1000.0)
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val preferences = app.getSharedPreferences("audiobox_fm", Context.MODE_PRIVATE)
    private var remote: IFMRadioService? = null
    private var connection: ServiceConnection? = null
    private var bindTimeout: Runnable? = null
    private var generation = 0
    private var closed = false

    // Accessed on the executor so a stop always follows any running tune.
    private var activeTuner: IFMRadioService? = null

    var state = State()
        private set

    val lastFrequency: Int
        get() = preferences.getInt("frequency_khz", 99_900).coerceIn(band)

    fun tune(khz: Int, beforePlayback: () -> Unit) {
        if (closed || state.busy || khz !in band) return
        val operation = ++generation
        update(state.copy(busy = true, message = "Đang kết nối bộ thu FM…"))
        val connected = remote
        if (connected != null) {
            checkAntenna(connected, khz, operation, beforePlayback)
            return
        }

        val systemFm = runCatching {
            app.packageManager.getApplicationInfo(FM_PACKAGE, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
        }.getOrDefault(false)
        if (!systemFm) {
            unavailable("Không thấy bộ thu FM của LineageOS trên máy này.")
            return
        }

        val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (closed || connection !== this || operation != generation) return
                clearBindTimeout()
                // A different driver's Binder may expose different method IDs.
                if (runCatching { binder.interfaceDescriptor }.getOrNull() != FM_DESCRIPTOR) {
                    unavailable("Dịch vụ FM trên ROM này không tương thích.")
                    return
                }
                val tuner = IFMRadioService.Stub.asInterface(binder)
                remote = tuner
                checkAntenna(tuner, khz, operation, beforePlayback)
            }

            override fun onServiceDisconnected(name: ComponentName) = disconnected()
            override fun onBindingDied(name: ComponentName) = disconnected()
            override fun onNullBinding(name: ComponentName) = disconnected()

            private fun disconnected() {
                if (connection === this) unavailable("Đã mất kết nối với bộ thu FM.")
            }
        }
        connection = serviceConnection
        val intent = Intent().setClassName(FM_PACKAGE, FM_SERVICE)
        val bound = runCatching {
            app.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) {
            connection = null
            unavailable("Không thấy bộ thu FM của LineageOS trên máy này.")
            return
        }
        bindTimeout = Runnable {
            if (connection === serviceConnection && remote == null) {
                unavailable("Bộ thu FM không phản hồi.")
            }
        }.also { main.postDelayed(it, BIND_TIMEOUT_MS) }
    }

    private fun checkAntenna(
        tuner: IFMRadioService,
        khz: Int,
        operation: Int,
        beforePlayback: () -> Unit,
    ) {
        executor.execute {
            val available = runCatching { tuner.isAntennaAvailable() }
            main.post {
                if (closed || operation != generation) return@post
                when {
                    available.isFailure -> unavailable("Không đọc được trạng thái bộ thu FM.")
                    available.getOrDefault(false) -> {
                        beforePlayback()
                        startTuning(tuner, khz, operation)
                    }
                    else -> update(state.copy(busy = false, message = "Cắm tai nghe dây làm ăng-ten rồi thử lại."))
                }
            }
        }
    }

    private fun startTuning(tuner: IFMRadioService, khz: Int, operation: Int) {
        executor.execute {
            val tuned = runCatching {
                if (!tuner.isFmOn()) {
                    if (!tuner.fmOn()) return@runCatching false
                    activeTuner = tuner
                }
                tuner.tune(khz).also { if (it) activeTuner = tuner }
            }.getOrDefault(false)
            if (!tuned) stopTuner()
            main.post {
                if (closed || operation != generation) return@post
                if (tuned) {
                    preferences.edit().putInt("frequency_khz", khz).apply()
                    update(State(frequency = khz, message = "FM · ${format(khz)} MHz"))
                } else {
                    update(State(message = "Không dò được tần số. Kiểm tra ăng-ten hoặc thử tần số khác."))
                }
            }
        }
    }

    fun stop(afterStop: () -> Unit = {}) {
        if (closed) return
        if (connection == null) {
            afterStop()
            return
        }
        val operation = ++generation
        if (remote == null || (!state.busy && state.frequency == null)) {
            detach()
            update(State())
            afterStop()
            return
        }
        update(state.copy(busy = true, message = "Đang tắt FM…"))
        executor.execute {
            stopTuner()
            main.post {
                if (closed || operation != generation) return@post
                detach()
                update(State())
                afterStop()
            }
        }
    }

    fun release() {
        closed = true
        clearBindTimeout()
        executor.execute {
            stopTuner()
            main.post { detach() }
        }
        executor.shutdown()
    }

    private fun stopTuner() {
        val tuner = activeTuner ?: return
        activeTuner = null
        runCatching { tuner.fmOff() }
    }

    private fun unavailable(message: String) {
        generation++
        detach()
        update(State(message = message))
    }

    private fun detach() {
        clearBindTimeout()
        connection?.let { runCatching { app.unbindService(it) } }
        connection = null
        remote = null
    }

    private fun clearBindTimeout() {
        bindTimeout?.let { main.removeCallbacks(it) }
        bindTimeout = null
    }

    private fun update(newState: State) {
        if (newState == state) return
        state = newState
        onChange()
    }
}
