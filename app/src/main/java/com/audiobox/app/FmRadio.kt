package com.audiobox.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.caf.fmradio.IFMRadioService
import java.util.Locale
import java.util.concurrent.Executors

internal class FmRadio(context: Context, private val onChange: () -> Unit) {
    data class State(
        val busy: Boolean = false,
        val frequency: Int? = null,
        val stations: List<Int> = emptyList(),
        val message: String = "Đang tắt",
    )

    data class Favorite(val frequency: Int, val name: String)

    companion object {
        private const val TAG = "AudioBoxFM"
        private const val FM_PACKAGE = "com.caf.fmradio"
        private const val FM_SERVICE = "$FM_PACKAGE.FMRadioService"
        private const val FM_DESCRIPTOR = "$FM_PACKAGE.IFMRadioService"
        private const val BIND_TIMEOUT_MS = 5000L
        private const val SCAN_TIMEOUT_MS = 45_000L
        private const val SCAN_POLL_MS = 400L
        private const val MAX_SCAN_STATIONS = 12
        private const val FAVORITE_KEY = "favorite_"
        val band = 87_500..108_000

        fun format(khz: Int): String {
            val pattern = when {
                khz % 100 == 0 -> "%.1f"
                khz % 10 == 0 -> "%.2f"
                else -> "%.3f"
            }
            return String.format(Locale.US, pattern, khz / 1000.0)
        }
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
    private var scanningTuner: IFMRadioService? = null

    var state = State()
        private set

    val lastFrequency: Int
        get() = preferences.getInt("frequency_khz", 99_900).coerceIn(band)

    val favorites: List<Favorite>
        get() = preferences.all.mapNotNull { (key, value) ->
            if (!key.startsWith(FAVORITE_KEY) || value !is String) return@mapNotNull null
            val khz = key.removePrefix(FAVORITE_KEY).toIntOrNull() ?: return@mapNotNull null
            if (khz in band) Favorite(khz, value) else null
        }.sortedBy { it.frequency }

    fun saveFavorite(khz: Int, name: String) {
        if (khz !in band) return
        preferences.edit().putString(FAVORITE_KEY + khz, name.trim().take(48)).apply()
        onChange()
    }

    fun removeFavorite(khz: Int) {
        preferences.edit().remove(FAVORITE_KEY + khz).apply()
        onChange()
    }

    fun tune(khz: Int, beforePlayback: () -> Unit) {
        if (khz !in band) return
        withTuner(beforePlayback) { tuner, operation -> startTuning(tuner, khz, operation) }
    }

    fun scan(beforePlayback: () -> Unit) {
        val keepPlaying = state.frequency != null
        withTuner(beforePlayback) { tuner, operation -> startScan(tuner, operation, keepPlaying) }
    }

    private fun withTuner(beforePlayback: () -> Unit, action: (IFMRadioService, Int) -> Unit) {
        if (closed || state.busy) return
        val operation = ++generation
        update(state.copy(busy = true, message = "Đang kết nối bộ thu FM…"))
        val connected = remote
        if (connected != null) {
            checkAntenna(connected, operation, beforePlayback, action)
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
                checkAntenna(tuner, operation, beforePlayback, action)
            }

            override fun onServiceDisconnected(name: ComponentName) = disconnected()
            override fun onBindingDied(name: ComponentName) = disconnected()
            override fun onNullBinding(name: ComponentName) = disconnected()

            private fun disconnected() {
                if (!closed && connection === this) unavailable("Đã mất kết nối với bộ thu FM.")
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
        operation: Int,
        beforePlayback: () -> Unit,
        action: (IFMRadioService, Int) -> Unit,
    ) {
        executor.execute {
            val available = runCatching { tuner.isAntennaAvailable() }
            main.post {
                if (closed || operation != generation) return@post
                when {
                    available.isFailure -> unavailable("Không đọc được trạng thái bộ thu FM.")
                    available.getOrDefault(false) -> {
                        beforePlayback()
                        action(tuner, operation)
                    }
                    else -> update(state.copy(busy = false, message = "Cắm tai nghe dây làm ăng-ten rồi thử lại."))
                }
            }
        }
    }

    private fun startTuning(tuner: IFMRadioService, khz: Int, operation: Int) {
        executor.execute {
            val frequency = "${format(khz)} MHz"
            val error = runCatching {
                when {
                    !powerOn(tuner) -> "LineageOS không bật được bộ thu FM. Thử mở ứng dụng Đài FM của máy."
                    !tuner.tune(khz) -> "Bộ thu FM từ chối chỉnh tới $frequency."
                    else -> {
                        activeTuner = tuner
                        null
                    }
                }
            }.getOrElse { cause ->
                Log.w(TAG, "Error requesting FM tune at $khz kHz", cause)
                "Không gửi được lệnh chỉnh $frequency tới bộ thu FM."
            }
            if (error != null) stopTuner()
            main.post {
                if (closed || operation != generation) return@post
                if (error == null) {
                    preferences.edit().putInt("frequency_khz", khz).apply()
                    update(state.copy(busy = false, frequency = khz, message = "FM · $frequency"))
                } else {
                    update(state.copy(busy = false, frequency = null, message = error))
                }
            }
        }
    }

    // The scan runs in the Qualcomm service. Poll its state so we don't replace
    // the system FM app's single Binder callback.
    private fun startScan(tuner: IFMRadioService, operation: Int, keepPlaying: Boolean) {
        update(state.copy(message = "Đang dò đài FM…"))
        executor.execute {
            val error = runCatching {
                when {
                    !powerOn(tuner) -> "LineageOS không bật được bộ thu FM. Thử mở ứng dụng Đài FM của máy."
                    !tuner.searchStrongStationList(MAX_SCAN_STATIONS) -> "Bộ thu FM từ chối bắt đầu dò đài."
                    else -> null
                }
            }.getOrElse { cause ->
                Log.w(TAG, "Error starting FM scan", cause)
                "Không gửi được lệnh dò đài tới bộ thu FM."
            }
            if (error == null) {
                scanningTuner = tuner
                val deadline = SystemClock.elapsedRealtime() + SCAN_TIMEOUT_MS
                scheduleScanPoll(tuner, operation, keepPlaying, deadline)
            } else {
                finishScan(operation, keepPlaying, null, error)
            }
        }
    }

    private fun scheduleScanPoll(tuner: IFMRadioService, operation: Int, keepPlaying: Boolean, deadline: Long) {
        main.postDelayed({
            if (closed || operation != generation) return@postDelayed
            executor.execute {
                when (runCatching { tuner.isSearchInProgress() }.getOrNull()) {
                    false -> {
                        val stations = runCatching {
                            tuner.getSearchList()?.filter { it in band }?.distinct()?.sorted().orEmpty()
                        }.getOrNull()
                        scanningTuner = null
                        val message = when {
                            stations == null -> "Không đọc được danh sách đài."
                            stations.isEmpty() -> "Chưa tìm thấy đài. Kiểm tra ăng-ten và thử lại."
                            else -> "Tìm thấy ${stations.size} đài. Chạm tên đài để nghe."
                        }
                        finishScan(operation, keepPlaying, stations, message)
                    }
                    true -> {
                        if (SystemClock.elapsedRealtime() < deadline) {
                            scheduleScanPoll(tuner, operation, keepPlaying, deadline)
                        } else {
                            finishScan(operation, keepPlaying, null, "Dò đài quá lâu. Thử lại ở nơi có sóng tốt hơn.")
                        }
                    }
                    null -> finishScan(operation, keepPlaying, null, "Mất kết nối khi dò đài.")
                }
            }
        }, SCAN_POLL_MS)
    }

    private fun finishScan(operation: Int, keepPlaying: Boolean, stations: List<Int>?, message: String) {
        cancelScan()
        if (!keepPlaying) stopTuner()
        main.post {
            if (closed || operation != generation) return@post
            if (!keepPlaying) detach()
            update(state.copy(busy = false, stations = stations ?: state.stations, message = message))
        }
    }

    private fun powerOn(tuner: IFMRadioService): Boolean {
        if (tuner.isFmOn()) return true
        if (!tuner.fmOn()) return false
        activeTuner = tuner
        return true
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
            update(state.copy(busy = false, frequency = null, message = "Đang tắt"))
            afterStop()
            return
        }
        update(state.copy(busy = true, message = "Đang tắt FM…"))
        executor.execute {
            stopTuner()
            main.post {
                if (closed || operation != generation) return@post
                detach()
                update(state.copy(busy = false, frequency = null, message = "Đang tắt"))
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

    private fun cancelScan() {
        val tuner = scanningTuner ?: return
        scanningTuner = null
        runCatching { tuner.cancelSearch() }
    }

    private fun stopTuner() {
        cancelScan()
        val tuner = activeTuner ?: return
        activeTuner = null
        runCatching { tuner.fmOff() }
    }

    private fun unavailable(message: String) {
        generation++
        detach()
        executor.execute { stopTuner() }
        update(state.copy(busy = false, frequency = null, message = message))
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
