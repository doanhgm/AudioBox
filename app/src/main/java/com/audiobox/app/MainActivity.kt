package com.audiobox.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var service: AudioPlaybackService? = null
    private var bound = false
    private var activeTab = 0
    private var isDraggingSeek = false
    private var waitingStoragePerm = false
    private var lastQueueSignature = ""

    private val uiHandler = Handler(Looper.getMainLooper())
    private val progressTicker = object : Runnable {
        override fun run() {
            updateProgressOnly()
            uiHandler.postDelayed(this, 500L)
        }
    }

    // Tab views
    private lateinit var tabContainers: List<View>
    private val navButtons = mutableListOf<TextView>()

    // Tab 0: Now Playing
    private lateinit var artImage: ImageView
    private lateinit var artFallback: TextView
    private lateinit var formatBadge: TextView
    private lateinit var nowTitle: TextView
    private lateinit var nowArtist: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var timePos: TextView
    private lateinit var timeDur: TextView
    private lateinit var btnShuffle: TextView
    private lateinit var btnPlayPause: TextView
    private lateinit var btnRepeat: TextView
    private lateinit var chipQuickDsp: TextView
    private lateinit var chipSleep: TextView
    private lateinit var chipSpeed: TextView
    private lateinit var volLabel: TextView
    private lateinit var volSeek: SeekBar

    // Tab 1: Library
    private lateinit var folderChipsRow: LinearLayout
    private lateinit var libraryCountText: TextView
    private lateinit var tracksListContainer: LinearLayout

    // Tab 2: DSP & 10-band EQ
    private lateinit var btnDspPower: TextView
    private lateinit var dspStatusText: TextView
    private val presetChips = mutableListOf<TextView>()
    private val outModeChips = mutableListOf<TextView>()
    private lateinit var gainLabel: TextView
    private lateinit var gainSeek: SeekBar
    private lateinit var wideLabel: TextView
    private lateinit var wideSeek: SeekBar
    private val eqLabels = mutableListOf<TextView>()
    private val eqSeeks = mutableListOf<SeekBar>()
    private var updatingEqUi = false

    // Tab 3: Wi-Fi
    private lateinit var btnWifiToggle: TextView
    private lateinit var wifiUrlText: TextView
    private lateinit var wifiActionRow: LinearLayout

    // Tab 4: FM radio
    private lateinit var fmFrequency: EditText
    private lateinit var fmStatus: TextView
    private lateinit var btnFmTune: TextView
    private lateinit var btnFmStop: TextView
    private lateinit var btnFmScan: TextView
    private lateinit var fmFavoritesList: LinearLayout
    private lateinit var fmFoundList: LinearLayout
    private var fmFrequencyLoaded = false
    private var lastFmRows: Triple<List<FmRadio.Favorite>, List<Int>, Boolean>? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as AudioPlaybackService.LocalBinder).getService()
            bound = true
            refreshAllUi()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            service = null
        }
    }

    private val uiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                AudioPlaybackService.ACTION_UI_SYNC -> refreshAllUi()
                "android.media.VOLUME_CHANGED_ACTION" -> updateVolumeUi()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0B0E14")
        window.navigationBarColor = Color.parseColor("#0B0E14")

        buildLayout()
        requestPermissionsIfNeeded()

        val svcIntent = Intent(this, AudioPlaybackService::class.java)
        startService(svcIntent)
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(AudioPlaybackService.ACTION_UI_SYNC)
            addAction("android.media.VOLUME_CHANGED_ACTION")
        }
        ContextCompat.registerReceiver(this, uiReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        uiHandler.post(progressTicker)
        if (waitingStoragePerm) {
            waitingStoragePerm = false
            service?.reloadLibrary(restoreLast = true)
        }
        refreshAllUi()
    }

    override fun onStop() {
        uiHandler.removeCallbacks(progressTicker)
        runCatching { unregisterReceiver(uiReceiver) }
        super.onStop()
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    private fun requestPermissionsIfNeeded() {
        val toAsk = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) toAsk.add(Manifest.permission.READ_MEDIA_AUDIO)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) toAsk.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) toAsk.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) toAsk.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (toAsk.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, toAsk.toTypedArray(), 201)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            waitingStoragePerm = true
            Toast.makeText(this, "Cấp quyền tệp để AudioBox đọc & lưu nhạc vào /AudioBox", Toast.LENGTH_LONG).show()
            val ok = runCatching {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
                true
            }.getOrDefault(false)
            if (!ok) {
                runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        service?.reloadLibrary(restoreLast = true)
    }

    private fun buildLayout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0E14"))
        }

        // Top Brand Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        val brand = TextView(this).apply {
            text = "AUDIOBOX"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        formatBadge = TextView(this).apply {
            text = "HI-RES DSP"
            setTextColor(Color.parseColor("#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = rounded("#182030", "#334155", 99)
        }
        topBar.addView(brand)
        topBar.addView(formatBadge)
        root.addView(topBar)

        // Content stack
        val contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val tab0 = buildNowPlayingTab()
        val tab1 = buildLibraryTab()
        val tab2 = buildDspTab()
        val tab3 = buildWifiTab()
        val tab4 = buildRadioTab()
        tabContainers = listOf(tab0, tab1, tab2, tab3, tab4)
        tabContainers.forEach { contentHost.addView(it) }
        root.addView(contentHost)

        // Bottom Navigation
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#111622"))
            setPadding(dp(8), dp(8), dp(8), dp(10))
        }
        val labels = listOf("▶ Phát", "📁 Nhạc", "🎛 DSP", "📡 Wi-Fi", "FM")
        labels.forEachIndexed { idx, label ->
            val btn = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(4), dp(10), dp(4), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                setOnClickListener { switchTab(idx) }
            }
            navButtons.add(btn)
            navBar.addView(btn)
        }
        root.addView(navBar)

        setContentView(root)
        switchTab(0)
    }

    private fun buildNowPlayingTab(): View {
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(6), dp(18), dp(16))
        }

        val artBox = FrameLayout(this).apply {
            background = rounded("#141B29", "#243248", 20)
            layoutParams = LinearLayout.LayoutParams(dp(220), dp(220)).apply {
                topMargin = dp(4)
                bottomMargin = dp(16)
            }
        }
        artFallback = TextView(this).apply {
            text = "♫"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 68f)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        artImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        artBox.addView(artFallback)
        artBox.addView(artImage)
        col.addView(artBox)

        nowTitle = TextView(this).apply {
            text = "Chưa có bài nhạc"
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        nowArtist = TextView(this).apply {
            text = "Vào tab 📁 Nhạc hoặc 📡 Wi-Fi để thêm bài"
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setPadding(0, dp(4), 0, dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        col.addView(nowTitle)
        col.addView(nowArtist)

        seekBar = SeekBar(this).apply {
            max = 1000
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) timePos.text = AudioLibrary.formatMs(p.toLong())
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { isDraggingSeek = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isDraggingSeek = false
                    sb?.let { service?.seekTo(it.progress) }
                }
            })
        }
        col.addView(seekBar)

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        timePos = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        timeDur = TextView(this).apply {
            text = "00:00"
            gravity = Gravity.END
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        timeRow.addView(timePos)
        timeRow.addView(timeDur)
        col.addView(timeRow)

        // Main transport controls
        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }
        btnShuffle = makeCircleCtrl("🔀", 44, "#151B28") {
            val next = !AudioPrefs.isShuffle(this)
            AudioPrefs.setShuffle(this, next)
            refreshAllUi()
        }
        val btnPrev = makeCircleCtrl("⏮", 52, "#1A2233") { service?.playPrev() }
        btnPlayPause = makeCircleCtrl("▶", 66, "#0284C7") {
            service?.togglePlayPause()
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 24f)
        }
        val btnNext = makeCircleCtrl("⏭", 52, "#1A2233") { service?.playNext() }
        btnRepeat = makeCircleCtrl("🔁", 44, "#151B28") {
            val next = (AudioPrefs.getRepeatMode(this) + 1) % 3
            AudioPrefs.setRepeatMode(this, next)
            refreshAllUi()
        }
        ctrlRow.addView(btnShuffle)
        ctrlRow.addView(btnPrev)
        ctrlRow.addView(btnPlayPause)
        ctrlRow.addView(btnNext)
        ctrlRow.addView(btnRepeat)
        col.addView(ctrlRow)

        // Quick chips
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        chipQuickDsp = makeChip("🔊 DSP: BẬT") { service?.toggleDsp() }
        chipSleep = makeChip("⏱ Hẹn giờ") { cycleSleepTimer() }
        chipSpeed = makeChip("⚡ 1.0x") { service?.cyclePlaybackSpeed() }
        chipRow.addView(chipQuickDsp)
        chipRow.addView(chipSleep)
        chipRow.addView(chipSpeed)
        col.addView(chipRow)

        // In-app volume card
        val volCard = makeCard()
        volLabel = TextView(this).apply {
            text = "Âm lượng Media"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(4))
        }
        volSeek = SeekBar(this).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) service?.setVolume(p)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        volCard.addView(volLabel)
        volCard.addView(volSeek)
        col.addView(volCard)

        scroll.addView(col)
        return scroll
    }

    private fun buildLibraryTab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(8))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        libraryCountText = TextView(this).apply {
            text = "Thư viện nhạc"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnRescan = TextView(this).apply {
            text = "↻ Quét lại"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = rounded("#1E293B", "#38BDF8", 9)
            setOnClickListener {
                lastQueueSignature = ""
                service?.reloadLibrary(restoreLast = false)
                Toast.makeText(this@MainActivity, "Đang quét lại /AudioBox và /Music...", Toast.LENGTH_SHORT).show()
            }
        }
        topRow.addView(libraryCountText)
        topRow.addView(btnRescan)
        col.addView(topRow)

        val folderScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        folderChipsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        folderScroll.addView(folderChipsRow)
        col.addView(folderScroll)

        val listScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        tracksListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listScroll.addView(tracksListContainer)
        col.addView(listScroll)
        return col
    }

    private fun buildDspTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(18))
        }

        val pCard = makeCard()
        btnDspPower = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(13), dp(16), dp(13))
            setOnClickListener { service?.toggleDsp() }
        }
        dspStatusText = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setPadding(0, dp(8), 0, 0)
        }
        pCard.addView(btnDspPower)
        pCard.addView(dspStatusText)
        col.addView(pCard)

        val presetCard = makeCard()
        presetCard.addView(sectionHeader("CẤU HÌNH BOOMSOUND"))
        val pr1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pr2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        AudioPrefs.PRESET_NAMES.forEachIndexed { idx, name ->
            val chip = makeChip(name) { service?.setPreset(idx) }
            presetChips.add(chip)
            if (idx < 3) pr1.addView(chip) else pr2.addView(chip)
        }
        presetCard.addView(pr1)
        presetCard.addView(pr2)
        col.addView(presetCard)

        val outCard = makeCard()
        outCard.addView(sectionHeader("ĐẦU RA & KHUẾCH ĐẠI"))
        val outRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        listOf("Tự động", "Ép Loa", "Ép Tai nghe").forEachIndexed { idx, label ->
            val chip = makeChip(label) {
                AudioPrefs.setOutputMode(this, idx)
                service?.refreshDsp()
            }
            outModeChips.add(chip)
            outRow.addView(chip)
        }
        outCard.addView(outRow)

        gainLabel = sliderLabel("Pre-gain: +3.0 dB")
        gainSeek = SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(simpleSeek { p ->
                AudioPrefs.setPreGainTenths(this@MainActivity, p)
                gainLabel.text = String.format(Locale.US, "Pre-gain (Độ lực): +%.1f dB", p / 10f)
                service?.refreshDsp()
            })
        }
        wideLabel = sliderLabel("Mở rộng âm trường: 50%")
        wideSeek = SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(simpleSeek { p ->
                AudioPrefs.setWidening(this@MainActivity, p)
                wideLabel.text = "Mở rộng âm trường (Spatial): $p%"
                service?.refreshDsp()
            })
        }
        outCard.addView(gainLabel)
        outCard.addView(gainSeek)
        outCard.addView(wideLabel)
        outCard.addView(wideSeek)
        col.addView(outCard)

        val eqCard = makeCard()
        val eqHeadRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val eqTitle = sectionHeader("EQUALIZER 10 CẦN (-12dB → +12dB)").apply {
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnResetEq = TextView(this).apply {
            text = "Đặt lại 0dB"
            setTextColor(Color.parseColor("#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = rounded("#1E2433", "#475569", 8)
            setOnClickListener {
                AudioPrefs.setCustomEqTenths(this@MainActivity, IntArray(10) { 0 })
                AudioPrefs.setPreset(this@MainActivity, 4)
                service?.refreshDsp()
            }
        }
        eqHeadRow.addView(eqTitle)
        eqHeadRow.addView(btnResetEq)
        eqCard.addView(eqHeadRow)

        AudioBoxDsp.EQ_LABELS.forEachIndexed { idx, freq ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(3), 0, dp(3))
            }
            val lbl = TextView(this).apply {
                text = "$freq  0.0"
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                typeface = Typeface.MONOSPACE
                layoutParams = LinearLayout.LayoutParams(dp(92), LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            val sk = SeekBar(this).apply {
                max = 240
                progress = 120
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnSeekBarChangeListener(simpleSeek { p ->
                    if (updatingEqUi) return@simpleSeek
                    val bands = service?.getDspEngine()?.getCurrentBandTenths()
                        ?: AudioPrefs.getCustomEqTenths(this@MainActivity)
                    bands[idx] = p - 120
                    AudioPrefs.setCustomEqTenths(this@MainActivity, bands)
                    AudioPrefs.setPreset(this@MainActivity, 4)
                    lbl.text = formatEqBand(freq, p - 120)
                    service?.refreshDsp()
                })
            }
            eqLabels.add(lbl)
            eqSeeks.add(sk)
            row.addView(lbl)
            row.addView(sk)
            eqCard.addView(row)
        }
        col.addView(eqCard)

        scroll.addView(col)
        return scroll
    }

    private fun buildWifiTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(20))
        }

        val card = makeCard()
        card.addView(sectionHeader("TRẠM WI-FI (GỬI NHẠC & ĐIỀU KHIỂN TỪ XA)"))

        val desc = TextView(this).apply {
            text = "Mở link dưới trên trình duyệt máy tính hoặc iPhone (chung mạng Wi-Fi) để:\n" +
                "• Kéo thả nhiều file MP3 / FLAC / WAV vào thư mục /AudioBox.\n" +
                "• Điều khiển phát nhạc, chọn bài, chỉnh âm lượng và bật/tắt BoomSound từ xa."
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, 0, 0, dp(14))
        }
        card.addView(desc)

        btnWifiToggle = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(13), dp(16), dp(13))
            setOnClickListener {
                val url = service?.toggleWebServer()
                if (url != null) {
                    Toast.makeText(this@MainActivity, "Đã mở trạm Wi-Fi: $url", Toast.LENGTH_SHORT).show()
                }
                refreshAllUi()
            }
        }
        card.addView(btnWifiToggle)

        wifiUrlText = TextView(this).apply {
            text = "Trạm Wi-Fi đang tắt"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#4ADE80"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded("#0B0E14", "#263348", 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(10)
            }
        }
        card.addView(wifiUrlText)

        wifiActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        val btnCopy = makeChip("📋 Sao chép link") {
            val url = service?.getWebServerUrl() ?: return@makeChip
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("AudioBox Wi-Fi", url))
            Toast.makeText(this, "Đã chép: $url", Toast.LENGTH_SHORT).show()
        }
        val btnShare = makeChip("📤 Chia sẻ link") {
            val url = service?.getWebServerUrl() ?: return@makeChip
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "Mở link này để gửi nhạc & điều khiển AudioBox: $url")
            }
            runCatching { startActivity(Intent.createChooser(intent, "Chia sẻ link AudioBox")) }
        }
        wifiActionRow.addView(btnCopy)
        wifiActionRow.addView(btnShare)
        card.addView(wifiActionRow)

        col.addView(card)
        scroll.addView(col)
        return scroll
    }

    private fun buildRadioTab(): View {
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(20))
            isFocusableInTouchMode = true
            descendantFocusability = LinearLayout.FOCUS_BEFORE_DESCENDANTS
        }
        val card = makeCard()
        card.addView(sectionHeader("RADIO FM"))
        card.addView(TextView(this).apply {
            text = "Bắt sóng FM trực tiếp trên HTC One M8. Cắm tai nghe dây vào jack 3,5 mm để làm ăng-ten."
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(10))
        })
        val label = sliderLabel("Tần số (MHz)")
        fmFrequency = EditText(this).apply {
            id = View.generateViewId()
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, action, event ->
                val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP
                if ((action == EditorInfo.IME_ACTION_GO || enter) && btnFmTune.isEnabled) {
                    tuneRadio()
                    true
                } else false
            }
            hint = "99.9"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded("#0B0E14", "#263348", 10)
        }
        label.labelFor = fmFrequency.id
        card.addView(label)
        card.addView(fmFrequency)
        fmStatus = TextView(this).apply {
            text = "Đang tắt"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(12), 0, dp(12))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        card.addView(fmStatus)

        btnFmTune = makeChip("Bật FM") { tuneRadio() }
        btnFmStop = makeChip("Tắt FM") { service?.stopFm() }
        btnFmScan = makeChip("Dò đài") { service?.scanFm() }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btnFmTune)
            addView(btnFmStop)
            addView(btnFmScan)
        }
        card.addView(actions)
        content.addView(card)

        val favoriteCard = makeCard()
        favoriteCard.addView(sectionHeader("ĐÀI YÊU THÍCH"))
        val saveRow = LinearLayout(this).apply {
            addView(makeChip("Lưu tần số đang nhập") {
                readRadioFrequency()?.let { khz ->
                    val existing = service?.getFmFavorites()?.firstOrNull { it.frequency == khz }
                    editFmFavorite(khz, existing)
                }
            })
        }
        favoriteCard.addView(saveRow)
        fmFavoritesList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        favoriteCard.addView(fmFavoritesList)
        content.addView(favoriteCard)

        val foundCard = makeCard()
        foundCard.addView(sectionHeader("ĐÀI TÌM THẤY"))
        fmFoundList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        foundCard.addView(fmFoundList)
        content.addView(foundCard)
        scroll.addView(content)
        return scroll
    }

    private fun tuneRadio() {
        readRadioFrequency()?.let { service?.tuneFm(it) }
    }

    private fun readRadioFrequency(): Int? {
        val input = fmFrequency.text.toString().trim().replace(',', '.')
        val khz = if (input.matches(Regex("[0-9]{2,3}(\\.[0-9]{1,3})?"))) {
            input.toBigDecimal().movePointRight(3).toInt()
        } else {
            0
        }
        if (khz !in FmRadio.band) {
            fmFrequency.error = "Nhập tần số từ 87,5 đến 108,0 MHz."
            return null
        }
        fmFrequency.error = null
        return khz
    }

    private fun playFmStation(khz: Int) {
        fmFrequency.setText(FmRadio.format(khz))
        fmFrequency.error = null
        service?.tuneFm(khz)
    }

    private fun editFmFavorite(khz: Int, existing: FmRadio.Favorite?) {
        val frequencyLabel = "${FmRadio.format(khz)} MHz"
        val input = EditText(this).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            hint = "Tên đài"
            setText(existing?.name.orEmpty())
        }
        val panel = FrameLayout(this).apply {
            setPadding(dp(24), dp(12), dp(24), 0)
            addView(input, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(frequencyLabel)
            .setView(panel)
            .setPositiveButton("Lưu") { _, _ -> service?.saveFmFavorite(khz, input.text.toString()) }
            .setNegativeButton("Hủy", null)
        if (existing != null) {
            dialog.setNeutralButton("Xóa đài") { _, _ -> service?.removeFmFavorite(khz) }
        }
        dialog.show()
    }

    private fun addFmRow(container: LinearLayout, label: String, khz: Int, favorite: FmRadio.Favorite?, busy: Boolean) {
        val row = LinearLayout(this).apply {
            setPadding(0, dp(5), 0, 0)
        }
        val play = makeChip(label) { playFmStation(khz) }.apply {
            isEnabled = !busy
            alpha = if (busy) 0.5f else 1f
        }
        row.addView(play)
        val action = makeChip(if (favorite != null) "Sửa" else "Lưu") {
            editFmFavorite(khz, favorite)
        }.apply {
            contentDescription = if (favorite != null) "Sửa đài $label" else "Lưu đài $label"
            layoutParams = LinearLayout.LayoutParams(dp(80), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
        }
        row.addView(action)
        container.addView(row)
    }

    private fun refreshFmLists(favorites: List<FmRadio.Favorite>, stations: List<Int>, busy: Boolean) {
        val key = Triple(favorites, stations, busy)
        if (lastFmRows == key) return
        lastFmRows = key
        fmFavoritesList.removeAllViews()
        fmFoundList.removeAllViews()
        if (favorites.isEmpty()) fmFavoritesList.addView(sliderLabel("Chưa có đài đã lưu."))
        if (stations.isEmpty()) fmFoundList.addView(sliderLabel("Bấm Dò đài để tìm tối đa 12 đài có tín hiệu mạnh."))
        favorites.forEach { favorite ->
            val frequency = "${FmRadio.format(favorite.frequency)} MHz"
            val label = if (favorite.name.isEmpty()) frequency else "${favorite.name} · $frequency"
            addFmRow(fmFavoritesList, label, favorite.frequency, favorite, busy)
        }
        val favoritesByFrequency = favorites.associateBy { it.frequency }
        stations.forEach { khz ->
            addFmRow(fmFoundList, "${FmRadio.format(khz)} MHz", khz, favoritesByFrequency[khz], busy)
        }
    }

    private fun updateRadioUi(svc: AudioPlaybackService) {
        if (!fmFrequencyLoaded) {
            fmFrequency.setText(FmRadio.format(svc.getLastFmFrequency()))
            fmFrequencyLoaded = true
        }
        val current = svc.getFmState()
        fmStatus.text = current.message
        fmStatus.setTextColor(Color.parseColor(if (current.frequency != null) "#4ADE80" else "#CBD5E1"))
        btnFmTune.text = if (current.frequency != null) "Đổi tần số" else "Bật FM"
        btnFmTune.isEnabled = !current.busy
        btnFmTune.alpha = if (btnFmTune.isEnabled) 1f else 0.5f
        btnFmStop.isEnabled = current.frequency != null || current.busy
        btnFmStop.alpha = if (btnFmStop.isEnabled) 1f else 0.5f
        btnFmScan.isEnabled = !current.busy
        btnFmScan.alpha = if (btnFmScan.isEnabled) 1f else 0.5f
        refreshFmLists(svc.getFmFavorites(), current.stations, current.busy)
    }

    private fun switchTab(idx: Int) {
        activeTab = idx
        tabContainers.forEachIndexed { i, v -> v.visibility = if (i == idx) View.VISIBLE else View.GONE }
        navButtons.forEachIndexed { i, btn ->
            val on = i == idx
            btn.background = rounded(
                if (on) "#13293D" else "#111622",
                if (on) "#38BDF8" else "#111622",
                10
            )
            btn.setTextColor(if (on) Color.parseColor("#38BDF8") else Color.parseColor("#94A3B8"))
        }
        refreshAllUi()
    }

    private fun cycleSleepTimer() {
        val svc = service ?: return
        val cur = svc.getSleepRemainingMinutes()
        val next = when {
            cur <= 0 -> 15
            cur <= 15 -> 30
            cur <= 30 -> 45
            cur <= 45 -> 60
            else -> 0
        }
        svc.setSleepTimerMinutes(next)
        val msg = if (next == 0) "Đã tắt hẹn giờ" else "Hẹn tắt nhạc sau $next phút"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun refreshAllUi() {
        val svc = service ?: return
        updateRadioUi(svc)
        val track = svc.getCurrentTrack()
        val playing = svc.isPlaying()

        // Now Playing
        nowTitle.text = svc.getCurrentTitle()
        nowArtist.text = svc.getCurrentArtist()
        formatBadge.text = track?.ext?.takeIf { it.isNotEmpty() } ?: "AUDIOBOX"

        val art = svc.getCurrentArtwork()
        if (art != null) {
            artImage.setImageBitmap(art)
            artImage.visibility = View.VISIBLE
            artFallback.visibility = View.GONE
        } else {
            artImage.visibility = View.GONE
            artFallback.visibility = View.VISIBLE
        }

        btnPlayPause.text = if (playing) "⏸" else "▶"
        btnPlayPause.background = rounded(if (playing) "#0284C7" else "#0369A1", "#38BDF8", 99)

        val shuf = AudioPrefs.isShuffle(this)
        btnShuffle.background = rounded(if (shuf) "#1D4ED8" else "#151B28", if (shuf) "#60A5FA" else "#263348", 99)

        val rep = AudioPrefs.getRepeatMode(this)
        btnRepeat.text = when (rep) {
            AudioPrefs.REPEAT_ONE -> "🔂"
            AudioPrefs.REPEAT_OFF -> "➡"
            else -> "🔁"
        }
        btnRepeat.background = rounded(
            if (rep != AudioPrefs.REPEAT_OFF) "#1D4ED8" else "#151B28",
            if (rep != AudioPrefs.REPEAT_OFF) "#60A5FA" else "#263348",
            99
        )

        val dspOn = AudioPrefs.isDspEnabled(this)
        chipQuickDsp.text = if (dspOn) "🔊 DSP: BẬT" else "🔇 DSP: TẮT"
        chipQuickDsp.background = rounded(if (dspOn) "#78350F" else "#161C2B", if (dspOn) "#FBBF24" else "#2A364D", 10)

        val sleepMin = svc.getSleepRemainingMinutes()
        chipSleep.text = if (sleepMin > 0) "⏱ ${sleepMin}p" else "⏱ Hẹn giờ"
        chipSleep.background = rounded(if (sleepMin > 0) "#134E4A" else "#161C2B", if (sleepMin > 0) "#2DD4BF" else "#2A364D", 10)

        val spd = svc.getPlaybackSpeed()
        chipSpeed.text = String.format(Locale.US, "⚡ %.2gx", spd)
        chipSpeed.background = rounded(if (spd != 1.0f) "#312E81" else "#161C2B", if (spd != 1.0f) "#818CF8" else "#2A364D", 10)

        updateProgressOnly()
        updateVolumeUi()

        // Library tab
        val queue = svc.getCurrentQueue()
        val folders = svc.getFolders()
        val curFolder = svc.getSelectedFolder()
        val curIdx = svc.getCurrentIndex()
        val sig = "$curFolder|${queue.size}|$curIdx|${folders.size}|${queue.firstOrNull()?.path}"
        if (sig != lastQueueSignature) {
            lastQueueSignature = sig
            rebuildLibraryViews(folders, curFolder, queue, curIdx)
        }

        // DSP tab
        if (dspOn) {
            btnDspPower.text = "🔊  BOOMSOUND DSP: ĐANG BẬT"
            btnDspPower.background = rounded("#0891B2", "#38BDF8", 12)
        } else {
            btnDspPower.text = "🔇  BOOMSOUND DSP: ĐANG TẮT"
            btnDspPower.background = rounded("#1E2433", "#334155", 12)
        }
        dspStatusText.text = svc.getDspStatus()
        dspStatusText.setTextColor(if (dspOn) Color.parseColor("#38BDF8") else Color.parseColor("#94A3B8"))

        val preset = AudioPrefs.getPreset(this)
        presetChips.forEachIndexed { idx, tv ->
            val on = idx == preset
            tv.background = rounded(if (on) "#0284C7" else "#161C2B", if (on) "#38BDF8" else "#2A364D", 10)
            tv.setTextColor(if (on) Color.WHITE else Color.parseColor("#CBD5E1"))
        }

        val outMode = AudioPrefs.getOutputMode(this)
        outModeChips.forEachIndexed { idx, tv ->
            val on = idx == outMode
            tv.background = rounded(if (on) "#BE123C" else "#161C2B", if (on) "#FB7185" else "#2A364D", 10)
            tv.setTextColor(if (on) Color.WHITE else Color.parseColor("#CBD5E1"))
        }

        val preGain = AudioPrefs.getPreGainTenths(this)
        gainLabel.text = String.format(Locale.US, "Pre-gain (Độ lực): +%.1f dB", preGain / 10f)
        if (gainSeek.progress != preGain) gainSeek.progress = preGain

        val wide = AudioPrefs.getWidening(this)
        wideLabel.text = "Mở rộng âm trường (Spatial): $wide%"
        if (wideSeek.progress != wide) wideSeek.progress = wide

        val bands = svc.getDspEngine().getCurrentBandTenths()
        updatingEqUi = true
        for (i in 0 until 10) {
            val target = (bands[i] + 120).coerceIn(0, 240)
            if (eqSeeks[i].progress != target) eqSeeks[i].progress = target
            eqLabels[i].text = formatEqBand(AudioBoxDsp.EQ_LABELS[i], bands[i])
        }
        updatingEqUi = false

        // Wi-Fi tab
        val wifiOn = svc.isWebServerRunning()
        if (wifiOn) {
            btnWifiToggle.text = "⏹  TẮT TRẠM WI-FI"
            btnWifiToggle.background = rounded("#991B1B", "#F87171", 12)
            wifiUrlText.text = svc.getWebServerUrl() ?: ""
            wifiActionRow.visibility = View.VISIBLE
        } else {
            btnWifiToggle.text = "📡  BẬT TRẠM WI-FI"
            btnWifiToggle.background = rounded("#15803D", "#4ADE80", 12)
            wifiUrlText.text = "Trạm Wi-Fi đang tắt"
            wifiActionRow.visibility = View.GONE
        }
    }

    private fun rebuildLibraryViews(
        folders: List<String>,
        curFolder: String,
        queue: List<AudioTrack>,
        curIdx: Int
    ) {
        libraryCountText.text = "$curFolder • ${queue.size} bài nhạc"
        folderChipsRow.removeAllViews()
        folders.forEach { f ->
            val on = f == curFolder
            val chip = TextView(this).apply {
                text = f
                setTextColor(if (on) Color.WHITE else Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = rounded(if (on) "#0284C7" else "#161C2B", if (on) "#38BDF8" else "#2A364D", 99)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(6) }
                setOnClickListener { service?.selectFolder(f) }
            }
            folderChipsRow.addView(chip)
        }

        tracksListContainer.removeAllViews()
        if (queue.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Chưa tìm thấy bài nhạc nào.\n\n• Chép file MP3 / FLAC / WAV vào thư mục /AudioBox hoặc /Music.\n• Hoặc chuyển sang tab 📡 Wi-Fi để gửi cả album nhạc từ máy tính / iPhone."
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                setLineSpacing(dp(4).toFloat(), 1f)
                setPadding(dp(8), dp(20), dp(8), dp(12))
            }
            tracksListContainer.addView(empty)
            return
        }

        queue.forEachIndexed { idx, track ->
            val active = idx == curIdx
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = rounded(
                    if (active) "#122B3E" else "#141A26",
                    if (active) "#38BDF8" else "#1F2937",
                    11
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(7) }
                setOnClickListener {
                    service?.playAtIndex(idx)
                    switchTab(0)
                }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tTitle = TextView(this).apply {
                text = if (active) "▶  ${track.title}" else track.title
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(if (active) Color.parseColor("#38BDF8") else Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val tSub = TextView(this).apply {
                text = "${track.artist} • ${track.folder}"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            }
            textCol.addView(tTitle)
            textCol.addView(tSub)

            val extTag = TextView(this).apply {
                text = track.ext
                setTextColor(Color.parseColor("#FBBF24"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(7), dp(3), dp(7), dp(3))
                background = rounded("#1E2433", "#334155", 6)
            }
            row.addView(textCol)
            row.addView(extTag)
            tracksListContainer.addView(row)
        }
    }

    private fun updateProgressOnly() {
        val svc = service ?: return
        val dur = svc.getDurationMs()
        val pos = svc.getPositionMs()
        if (!isDraggingSeek) {
            seekBar.max = dur.coerceAtLeast(1)
            seekBar.progress = pos.coerceIn(0, seekBar.max)
            timePos.text = AudioLibrary.formatMs(pos.toLong())
        }
        timeDur.text = AudioLibrary.formatMs(dur.toLong())
    }

    private fun updateVolumeUi() {
        val svc = service ?: return
        val max = svc.getMaxVolume()
        val cur = svc.getVolume()
        volSeek.max = max
        if (volSeek.progress != cur) volSeek.progress = cur
        val pct = if (max > 0) (cur * 100) / max else 0
        volLabel.text = "Âm lượng Media: $pct% ($cur/$max)"
    }

    private fun formatEqBand(freq: String, tenths: Int): String {
        val sign = if (tenths > 0) "+" else ""
        return String.format(Locale.US, "%-5s %s%.1f", freq, sign, tenths / 10f)
    }

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(14))
        background = rounded("#131824", "#1F2A3C", 14)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
    }

    private fun sectionHeader(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#94A3B8"))
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.08f
        setPadding(0, 0, 0, dp(10))
    }

    private fun sliderLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#E2E8F0"))
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(6), 0, dp(2))
    }

    private fun makeChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(6), dp(9), dp(6), dp(9))
        background = rounded("#161C2B", "#2A364D", 10)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(dp(3), 0, dp(3), 0)
        }
        setOnClickListener { onClick() }
    }

    private fun makeCircleCtrl(label: String, sizeDp: Int, bgHex: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            background = rounded(bgHex, "#334155", 99)
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
                setMargins(dp(6), 0, dp(6), 0)
            }
            setOnClickListener { onClick() }
        }

    private fun rounded(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun simpleSeek(onChanged: (Int) -> Unit): SeekBar.OnSeekBarChangeListener =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) onChanged(p)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
// END MainActivity
