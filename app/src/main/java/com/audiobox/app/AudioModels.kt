package com.audiobox.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Environment
import java.io.File
import java.util.Locale

data class AudioTrack(
    val path: String,
    val title: String,
    val artist: String,
    val folder: String,
    val ext: String
)

data class TrackDetail(
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val artwork: Bitmap?
)

object AudioPrefs {
    private const val FILE = "audiobox_prefs"
    private const val KEY_DSP_ON = "dsp_on"
    private const val KEY_PRESET = "preset"
    private const val KEY_PREGAIN = "pregain"
    private const val KEY_WIDE = "wide"
    private const val KEY_OUT_MODE = "out_mode"
    private const val KEY_REPEAT = "repeat"
    private const val KEY_SHUFFLE = "shuffle"
    private const val KEY_LAST_PATH = "last_path"
    private const val KEY_LAST_POS = "last_pos"
    private const val KEY_LAST_FOLDER = "last_folder"
    private const val KEY_CUSTOM_EQ = "custom_eq"

    const val MODE_AUTO = 0
    const val MODE_SPEAKER = 1
    const val MODE_HEADPHONE = 2

    const val REPEAT_ALL = 0
    const val REPEAT_ONE = 1
    const val REPEAT_OFF = 2

    val PRESET_NAMES = arrayOf(
        "BoomSound",
        "Bass Đầm",
        "Vocal Sáng",
        "Tự nhiên",
        "Tùy chỉnh"
    )

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isDspEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_DSP_ON, false)
    fun setDspEnabled(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(KEY_DSP_ON, v).apply()

    fun getPreset(ctx: Context): Int = sp(ctx).getInt(KEY_PRESET, 0).coerceIn(0, 4)
    fun setPreset(ctx: Context, v: Int) = sp(ctx).edit().putInt(KEY_PRESET, v.coerceIn(0, 4)).apply()

    fun getPreGainTenths(ctx: Context): Int = sp(ctx).getInt(KEY_PREGAIN, 30).coerceIn(0, 100)
    fun setPreGainTenths(ctx: Context, v: Int) = sp(ctx).edit().putInt(KEY_PREGAIN, v.coerceIn(0, 100)).apply()

    fun getWidening(ctx: Context): Int = sp(ctx).getInt(KEY_WIDE, 50).coerceIn(0, 100)
    fun setWidening(ctx: Context, v: Int) = sp(ctx).edit().putInt(KEY_WIDE, v.coerceIn(0, 100)).apply()

    fun getOutputMode(ctx: Context): Int = sp(ctx).getInt(KEY_OUT_MODE, MODE_AUTO).coerceIn(0, 2)
    fun setOutputMode(ctx: Context, v: Int) = sp(ctx).edit().putInt(KEY_OUT_MODE, v.coerceIn(0, 2)).apply()

    fun getRepeatMode(ctx: Context): Int = sp(ctx).getInt(KEY_REPEAT, REPEAT_ALL).coerceIn(0, 2)
    fun setRepeatMode(ctx: Context, v: Int) = sp(ctx).edit().putInt(KEY_REPEAT, v.coerceIn(0, 2)).apply()

    fun isShuffle(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_SHUFFLE, false)
    fun setShuffle(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(KEY_SHUFFLE, v).apply()

    fun getLastPath(ctx: Context): String? = sp(ctx).getString(KEY_LAST_PATH, null)
    fun setLastPath(ctx: Context, p: String?) = sp(ctx).edit().putString(KEY_LAST_PATH, p).apply()

    fun getLastPos(ctx: Context): Int = sp(ctx).getInt(KEY_LAST_POS, 0).coerceAtLeast(0)
    fun setLastPos(ctx: Context, pos: Int) = sp(ctx).edit().putInt(KEY_LAST_POS, pos.coerceAtLeast(0)).apply()

    fun getLastFolder(ctx: Context): String = sp(ctx).getString(KEY_LAST_FOLDER, "Tất cả") ?: "Tất cả"
    fun setLastFolder(ctx: Context, f: String) = sp(ctx).edit().putString(KEY_LAST_FOLDER, f).apply()

    fun getCustomEqTenths(ctx: Context): IntArray {
        val raw = sp(ctx).getString(KEY_CUSTOM_EQ, null) ?: return IntArray(10) { 0 }
        val parts = raw.split(",")
        return IntArray(10) { i ->
            parts.getOrNull(i)?.toIntOrNull()?.coerceIn(-120, 120) ?: 0
        }
    }

    fun setCustomEqTenths(ctx: Context, bands: IntArray) {
        val str = bands.take(10).joinToString(",") { it.coerceIn(-120, 120).toString() }
        sp(ctx).edit().putString(KEY_CUSTOM_EQ, str).apply()
    }
}

object AudioLibrary {

    private val AUDIO_EXTS = setOf("mp3", "flac", "wav", "m4a", "ogg", "aac", "opus")

    val audioBoxDir: File
        get() = File(Environment.getExternalStorageDirectory(), "AudioBox")

    val musicDir: File
        get() = File(Environment.getExternalStorageDirectory(), "Music")

    fun ensureBaseFolder() {
        runCatching { audioBoxDir.mkdirs() }
    }

    fun scanAllTracks(): List<AudioTrack> {
        ensureBaseFolder()
        val seenPaths = HashSet<String>()
        val results = ArrayList<AudioTrack>()

        val roots = listOf(
            audioBoxDir to "AudioBox",
            musicDir to "Music"
        )
        for ((dir, rootLabel) in roots) {
            if (dir.exists() && dir.isDirectory) {
                scanRecursive(dir, rootLabel, 0, seenPaths, results)
            }
        }
        return results.sortedWith(
            compareBy<AudioTrack>({ it.folder.lowercase(Locale.ROOT) }, { it.title.lowercase(Locale.ROOT) })
        )
    }

    private fun scanRecursive(
        dir: File,
        label: String,
        depth: Int,
        seen: MutableSet<String>,
        out: MutableList<AudioTrack>
    ) {
        if (depth > 3) return
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.name.startsWith(".")) continue
            if (f.isDirectory) {
                val subLabel = if (depth == 0) f.name else "$label/${f.name}"
                scanRecursive(f, subLabel, depth + 1, seen, out)
            } else if (f.isFile) {
                val ext = f.extension.lowercase(Locale.US)
                if (ext in AUDIO_EXTS && seen.add(f.absolutePath)) {
                    val base = f.nameWithoutExtension
                    val dash = base.indexOf(" - ")
                    val artist = if (dash > 0) base.substring(0, dash).trim() else label
                    val title = if (dash > 0) base.substring(dash + 3).trim().ifEmpty { base } else base
                    out.add(
                        AudioTrack(
                            path = f.absolutePath,
                            title = title,
                            artist = artist,
                            folder = label,
                            ext = ext.uppercase(Locale.US)
                        )
                    )
                }
            }
        }
    }

    fun extractDetail(track: AudioTrack): TrackDetail {
        val mmr = MediaMetadataRetriever()
        var title = track.title
        var artist = track.artist
        var album = track.folder
        var duration = 0L
        var art: Bitmap? = null
        try {
            mmr.setDataSource(track.path)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.trim()?.takeIf { it.isNotEmpty() }?.let { title = it }
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.trim()?.takeIf { it.isNotEmpty() }?.let { artist = it }
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                ?.trim()?.takeIf { it.isNotEmpty() }?.let { album = it }
            duration = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val pic = mmr.embeddedPicture
            if (pic != null && pic.isNotEmpty()) {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(pic, 0, pic.size, opts)
                var sample = 1
                while (opts.outWidth / sample > 640 || opts.outHeight / sample > 640) {
                    sample *= 2
                }
                val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                art = BitmapFactory.decodeByteArray(pic, 0, pic.size, decOpts)
            }
        } catch (_: Exception) {
        } finally {
            runCatching { mmr.release() }
        }
        return TrackDetail(title, artist, album, duration, art)
    }

    fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d", min, sec)
    }
}
// END AudioModels
