package com.audiobox.app

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class AudioWebServer(
    private val service: AudioPlaybackService
) {
    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private val sockets = CopyOnWriteArraySet<Socket>()
    private var serverSocket: ServerSocket? = null

    var port: Int = 8089
        private set

    fun isRunning(): Boolean = running.get()

    fun getUrl(): String {
        val ip = findLocalIpv4() ?: "127.0.0.1"
        return "http://$ip:$port"
    }

    fun start(): String? {
        if (running.get()) return getUrl()
        var bound: ServerSocket? = null
        for (p in 8089..8099) {
            bound = runCatching { ServerSocket(p) }.getOrNull()
            if (bound != null) {
                port = p
                break
            }
        }
        val ss = bound ?: return null
        serverSocket = ss
        running.set(true)

        executor.execute {
            while (running.get()) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                sockets.add(client)
                executor.execute { handleClient(client) }
            }
        }
        return getUrl()
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
        executor.shutdownNow()
    }

    private fun findLocalIpv4(): String? {
        var fallback: String? = null
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase(Locale.US)
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")) {
                            return ip
                        }
                        if (fallback == null) fallback = ip
                    }
                }
            }
        } catch (_: Exception) {
        }
        return fallback
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream(), 16_384)
            val output = socket.getOutputStream()

            val headerBlock = readHttpHeaderBlock(input) ?: return
            val lines = headerBlock.split("\r\n")
            val reqParts = lines.firstOrNull()?.split(" ") ?: return
            val method = reqParts.getOrNull(0) ?: "GET"
            val fullTarget = reqParts.getOrNull(1) ?: "/"
            val path = fullTarget.substringBefore("?")
            val queryStr = if ('?' in fullTarget) fullTarget.substringAfter("?") else ""
            val query = parseQuery(queryStr)

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers[lines[i].substring(0, idx).trim().lowercase(Locale.US)] =
                        lines[i].substring(idx + 1).trim()
                }
            }

            when {
                path == "/" || path == "/index.html" -> {
                    sendResponse(output, "200 OK", "text/html; charset=utf-8", buildWebHtml().toByteArray(Charsets.UTF_8))
                }
                path == "/icon.svg" -> {
                    sendResponse(output, "200 OK", "image/svg+xml", buildIconSvg().toByteArray(Charsets.UTF_8))
                }
                path == "/api/state" -> {
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", buildStateJson().toByteArray(Charsets.UTF_8))
                }
                path == "/api/cmd" -> {
                    handleCommand(query)
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", buildStateJson().toByteArray(Charsets.UTF_8))
                }
                path == "/api/upload" && method == "POST" -> {
                    val contentLen = headers["content-length"]?.toLongOrNull() ?: -1L
                    val resultJson = handleUpload(input, query, contentLen)
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", resultJson.toByteArray(Charsets.UTF_8))
                }
                else -> {
                    sendResponse(output, "404 Not Found", "text/plain", "Not Found".toByteArray(Charsets.UTF_8))
                }
            }
        } catch (_: Exception) {
        } finally {
            sockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun readHttpHeaderBlock(input: InputStream): String? {
        val buf = ByteArrayOutputStream(1024)
        var state = 0
        while (buf.size() < 16_384) {
            val b = input.read()
            if (b == -1) return null
            buf.write(b)
            state = when (state) {
                0 -> if (b == 13) 1 else 0
                1 -> if (b == 10) 2 else if (b == 13) 1 else 0
                2 -> if (b == 13) 3 else 0
                3 -> if (b == 10) 4 else if (b == 13) 1 else 0
                else -> 0
            }
            if (state == 4) return buf.toString("ISO-8859-1")
        }
        return null
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in q.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault("")
                val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault("")
                if (k.isNotEmpty()) map[k] = v
            }
        }
        return map
    }

    private fun sendResponse(output: OutputStream, status: String, contentType: String, body: ByteArray) {
        val head = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun handleCommand(q: Map<String, String>) {
        when (q["a"]) {
            "toggle" -> service.togglePlayPause()
            "next" -> service.playNext()
            "prev" -> service.playPrev()
            "play" -> q["i"]?.toIntOrNull()?.let { service.playAtIndex(it) }
            "seek" -> q["v"]?.toIntOrNull()?.let { service.seekTo(it) }
            "vol" -> q["v"]?.toIntOrNull()?.let { service.setVolume(it) }
            "dsp" -> service.toggleDsp()
            "preset" -> q["v"]?.toIntOrNull()?.let { service.setPreset(it) }
            "rescan" -> service.reloadLibrary()
        }
    }

    private fun sanitizeName(raw: String, fallback: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trim('.')
        return if (cleaned.isEmpty()) fallback else cleaned
    }

    private fun handleUpload(input: InputStream, q: Map<String, String>, contentLen: Long): String {
        if (contentLen <= 0L) return "{\"ok\":false,\"msg\":\"File rỗng\"}"
        val rawFolder = q["folder"]?.trim().orEmpty()
        val rawFile = q["file"]?.trim().orEmpty()
        val safeFile = sanitizeName(rawFile, "track_${System.currentTimeMillis()}.mp3")
        val targetDir = if (rawFolder.isEmpty()) {
            AudioLibrary.audioBoxDir
        } else {
            File(AudioLibrary.audioBoxDir, sanitizeName(rawFolder, "Album"))
        }
        targetDir.mkdirs()

        val dest = File(targetDir, safeFile)
        val ok = runCatching {
            FileOutputStream(dest).use { fos ->
                val buf = ByteArray(16_384)
                var remaining = contentLen
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                    remaining -= n.toLong()
                }
                fos.flush()
            }
            true
        }.getOrDefault(false)

        if (ok) {
            service.onWifiFileUploaded(safeFile)
            return "{\"ok\":true,\"file\":${jsonStr(safeFile)}}"
        }
        return "{\"ok\":false,\"msg\":\"Không ghi được tệp (kiểm tra quyền bộ nhớ)\"}"
    }

    private fun jsonStr(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun buildStateJson(): String {
        val tracks = service.getCurrentQueue()
        val cur = service.getCurrentTrack()
        val curIdx = service.getCurrentIndex()
        val sb = StringBuilder(4096)
        sb.append("{")
        sb.append("\"playing\":").append(service.isPlaying()).append(",")
        sb.append("\"title\":").append(jsonStr(service.getCurrentTitle())).append(",")
        sb.append("\"artist\":").append(jsonStr(service.getCurrentArtist())).append(",")
        sb.append("\"ext\":").append(jsonStr(cur?.ext ?: "")).append(",")
        sb.append("\"index\":").append(curIdx).append(",")
        sb.append("\"pos\":").append(service.getPositionMs()).append(",")
        sb.append("\"dur\":").append(service.getDurationMs()).append(",")
        sb.append("\"vol\":").append(service.getVolume()).append(",")
        sb.append("\"volMax\":").append(service.getMaxVolume()).append(",")
        sb.append("\"dspOn\":").append(AudioPrefs.isDspEnabled(service)).append(",")
        sb.append("\"preset\":").append(AudioPrefs.getPreset(service)).append(",")
        sb.append("\"dspStatus\":").append(jsonStr(service.getDspStatus())).append(",")
        sb.append("\"tracks\":[")
        tracks.forEachIndexed { idx, t ->
            if (idx > 0) sb.append(",")
            sb.append("{\"i\":").append(idx)
            sb.append(",\"t\":").append(jsonStr(t.title))
            sb.append(",\"a\":").append(jsonStr(t.artist))
            sb.append(",\"f\":").append(jsonStr(t.folder))
            sb.append(",\"e\":").append(jsonStr(t.ext)).append("}")
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun buildIconSvg(): String {
        val sb = StringBuilder(1200)
        sb.appendLine("<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 108 108'>")
        sb.appendLine("<defs><linearGradient id='g' x1='0' y1='0' x2='1' y2='1'>")
        sb.appendLine("<stop offset='0%' stop-color='#0E2133'/><stop offset='50%' stop-color='#10131D'/><stop offset='100%' stop-color='#291B0E'/>")
        sb.appendLine("</linearGradient></defs>")
        sb.appendLine("<rect width='108' height='108' rx='24' fill='url(#g)'/>")
        sb.appendLine("<circle cx='54' cy='54' r='36' fill='none' stroke='#38BDF8' stroke-opacity='0.26' stroke-width='1.5'/>")
        sb.appendLine("<path d='M31 56A23 23 0 0 1 77 56' fill='none' stroke='#E2E8F0' stroke-width='3.2' stroke-linecap='round'/>")
        sb.appendLine("<rect x='27' y='50.5' width='8' height='18' rx='3.5' fill='#38BDF8'/>")
        sb.appendLine("<rect x='73' y='50.5' width='8' height='18' rx='3.5' fill='#38BDF8'/>")
        sb.appendLine("<circle cx='54' cy='58' r='15' fill='#171E2E' stroke='#F59E0B' stroke-width='2'/>")
        sb.appendLine("<line x1='54' y1='51' x2='54' y2='65' stroke='#FBBF24' stroke-width='2.6' stroke-linecap='round'/>")
        sb.appendLine("<line x1='48.5' y1='54' x2='48.5' y2='62' stroke='#38BDF8' stroke-width='2.4' stroke-linecap='round'/>")
        sb.appendLine("<line x1='59.5' y1='54' x2='59.5' y2='62' stroke='#38BDF8' stroke-width='2.4' stroke-linecap='round'/>")
        sb.appendLine("</svg>")
        return sb.toString()
    }

    private fun buildWebHtml(): String {
        val sb = StringBuilder(8192)
        sb.appendLine("<!DOCTYPE html><html lang='vi'><head><meta charset='utf-8'>")
        sb.appendLine("<meta name='viewport' content='width=device-width,initial-scale=1,viewport-fit=cover'>")
        sb.appendLine("<meta name='apple-mobile-web-app-capable' content='yes'>")
        sb.appendLine("<meta name='apple-mobile-web-app-title' content='AudioBox'>")
        sb.appendLine("<link rel='icon' type='image/svg+xml' href='/icon.svg'>")
        sb.appendLine("<link rel='apple-touch-icon' href='/icon.svg'>")
        sb.appendLine("<title>AudioBox Wi-Fi Remote & Upload</title><style>")
        sb.appendLine("*{box-sizing:border-box}body{margin:0;background:#0B0E14;color:#F1F5F9;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,Roboto,sans-serif;padding:14px;max-width:680px;margin-inline:auto}")
        sb.appendLine("h1{margin:0 0 12px;font-size:20px;color:#38BDF8;letter-spacing:.06em;display:flex;justify-content:space-between;align-items:center}")
        sb.appendLine(".badge{font-size:11px;background:#1E293B;color:#FBBF24;padding:3px 8px;border-radius:99px;border:1px solid #334155}")
        sb.appendLine(".card{background:#131824;border:1px solid #1F2A3C;border-radius:14px;padding:14px;margin-bottom:12px}")
        sb.appendLine(".title{font-size:16px;font-weight:800;margin-bottom:2px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}")
        sb.appendLine(".sub{font-size:12.5px;color:#94A3B8;margin-bottom:10px}")
        sb.appendLine("input[type=range]{width:100%;accent-color:#38BDF8}")
        sb.appendLine(".row{display:flex;gap:8px;align-items:center;margin-top:8px}")
        sb.appendLine("button{background:#1E293B;color:#fff;border:1px solid #334155;border-radius:10px;padding:10px 12px;font-weight:700;font-size:13px;cursor:pointer}")
        sb.appendLine("button.pri{background:#0284C7;border-color:#38BDF8}button.act{background:#B45309;border-color:#FBBF24}")
        sb.appendLine(".ctrl button{flex:1;font-size:15px;padding:11px 0}")
        sb.appendLine(".chips{display:flex;flex-wrap:wrap;gap:6px;margin-top:8px}.chips button{flex:1 1 30%;padding:8px 6px;font-size:12px}")
        sb.appendLine(".lbl{font-size:11.5px;color:#94A3B8;font-weight:700;margin-bottom:6px;letter-spacing:.05em}")
        sb.appendLine("input[type=text],input[type=file]{width:100%;padding:9px 10px;border-radius:9px;border:1px solid #334155;background:#0D111A;color:#fff;font-size:13px;margin-bottom:8px}")
        sb.appendLine(".list{max-height:320px;overflow-y:auto;display:flex;flex-direction:column;gap:6px;margin-top:8px}")
        sb.appendLine(".item{display:flex;justify-content:space-between;align-items:center;padding:9px 11px;border-radius:10px;background:#161C2B;border:1px solid #242E42;cursor:pointer}")
        sb.appendLine(".item.on{background:#122B3E;border-color:#38BDF8}.it-t{font-size:13.5px;font-weight:700}.it-s{font-size:11.5px;color:#94A3B8}")
        sb.appendLine("</style></head><body>")
        sb.appendLine("<h1><span>AUDIOBOX</span><span id='dspBadge' class='badge'>DSP</span></h1>")
        sb.appendLine("<div class='card'><div id='tTitle' class='title'>Chưa chọn bài</div><div id='tArtist' class='sub'>---</div>")
        sb.appendLine("<input id='seek' type='range' min='0' max='1000' value='0'>")
        sb.appendLine("<div style='display:flex;justify-content:space-between;font-size:11.5px;color:#94A3B8'><span id='tPos'>00:00</span><span id='tDur'>00:00</span></div>")
        sb.appendLine("<div class='row ctrl'><button onclick=\"cmd('prev')\">⏮</button><button id='btnPlay' class='pri' onclick=\"cmd('toggle')\">▶</button><button onclick=\"cmd('next')\">⏭</button></div>")
        sb.appendLine("<div class='row'><span style='font-size:12px;color:#94A3B8;min-width:66px'>Âm lượng</span><input id='vol' type='range' min='0' max='15' value='8'></div>")
        sb.appendLine("<div class='row'><button id='btnDsp' style='flex:1' onclick=\"cmd('dsp')\">🔊 BoomSound</button><button onclick=\"cmd('rescan')\">↻ Quét nhạc</button></div>")
        sb.appendLine("<div id='presets' class='chips'></div></div>")
        sb.appendLine("<div class='card'><div class='lbl'>GỬI NHẠC / ALBUM VÀO /AudioBox</div>")
        sb.appendLine("<input id='upFolder' type='text' placeholder='Tên thư mục album (để trống = thư mục gốc AudioBox)'>")
        sb.appendLine("<input id='upFiles' type='file' multiple accept='audio/*,.flac,.mp3,.wav,.m4a,.ogg,.aac,.opus'>")
        sb.appendLine("<button class='pri' style='width:100%' onclick='doUpload()'>📤 Tải nhạc lên điện thoại</button>")
        sb.appendLine("<div id='upLog' style='font-size:12px;color:#38BDF8;margin-top:8px'></div></div>")
        sb.appendLine("<div class='card'><div class='lbl'>DANH SÁCH PHÁT (<span id='tCnt'>0</span> bài)</div><div id='list' class='list'></div></div>")
        sb.appendLine("<script>")
        sb.appendLine("var pNames=['BoomSound','Bass Đầm','Vocal Sáng','Tự nhiên','Tùy chỉnh'],draggingSeek=false,lastCount=-1,lastIdx=-2;")
        sb.appendLine("function fmt(ms){var s=Math.max(0,Math.floor(ms/1000));var m=Math.floor(s/60);s=s%60;return (m<10?'0':'')+m+':'+(s<10?'0':'')+s;}")
        sb.appendLine("function renderState(d){")
        sb.appendLine("  document.getElementById('tTitle').textContent=d.title||'Chưa có bài nhạc';")
        sb.appendLine("  document.getElementById('tArtist').textContent=(d.artist||'')+(d.ext?' • '+d.ext:'');")
        sb.appendLine("  document.getElementById('btnPlay').textContent=d.playing?'⏸':'▶';")
        sb.appendLine("  document.getElementById('dspBadge').textContent=d.dspStatus||'DSP';")
        sb.appendLine("  var bd=document.getElementById('btnDsp');bd.textContent=d.dspOn?'🔊 BoomSound: BẬT':'🔇 BoomSound: TẮT';bd.className=d.dspOn?'act':'';")
        sb.appendLine("  if(!draggingSeek){var sk=document.getElementById('seek');sk.max=Math.max(1,d.dur||1);sk.value=d.pos||0;}")
        sb.appendLine("  document.getElementById('tPos').textContent=fmt(d.pos||0);document.getElementById('tDur').textContent=fmt(d.dur||0);")
        sb.appendLine("  var v=document.getElementById('vol');v.max=d.volMax||15;v.value=d.vol||0;")
        sb.appendLine("  var ps=document.getElementById('presets');ps.innerHTML='';")
        sb.appendLine("  for(var i=0;i<pNames.length;i++){var b=document.createElement('button');b.textContent=pNames[i];if(d.preset===i)b.className='pri';(function(k){b.onclick=function(){cmd('preset',k);};})(i);ps.appendChild(b);}")
        sb.appendLine("  var arr=d.tracks||[];document.getElementById('tCnt').textContent=arr.length;")
        sb.appendLine("  if(arr.length!==lastCount||d.index!==lastIdx){lastCount=arr.length;lastIdx=d.index;var box=document.getElementById('list');box.innerHTML='';")
        sb.appendLine("    for(var j=0;j<arr.length;j++){var it=arr[j],el=document.createElement('div');el.className='item'+(it.i===d.index?' on':'');")
        sb.appendLine("      el.innerHTML='<div><div class=it-t>'+it.t+'</div><div class=it-s>'+it.a+' • '+it.f+'</div></div><span class=badge>'+it.e+'</span>';")
        sb.appendLine("      (function(idx){el.onclick=function(){cmd('play',idx);};})(it.i);box.appendChild(el);}}}")
        sb.appendLine("function cmd(a,v){var u='/api/cmd?a='+encodeURIComponent(a);if(v!==undefined){u+=(a==='play'?'&i=':'&v=')+encodeURIComponent(v);}fetch(u).then(function(r){return r.json();}).then(renderState).catch(function(){});}")
        sb.appendLine("function poll(){fetch('/api/state').then(function(r){return r.json();}).then(renderState).catch(function(){});}")
        sb.appendLine("var skEl=document.getElementById('seek');skEl.oninput=function(){draggingSeek=true;document.getElementById('tPos').textContent=fmt(parseInt(skEl.value,10));};")
        sb.appendLine("skEl.onchange=function(){draggingSeek=false;cmd('seek',skEl.value);};")
        sb.appendLine("document.getElementById('vol').onchange=function(e){cmd('vol',e.target.value);};")
        sb.appendLine("async function doUpload(){var files=document.getElementById('upFiles').files,folder=document.getElementById('upFolder').value.trim(),log=document.getElementById('upLog');")
        sb.appendLine("  if(!files||files.length===0){log.textContent='Hãy chọn ít nhất 1 file nhạc!';return;}")
        sb.appendLine("  for(var i=0;i<files.length;i++){var f=files[i];log.textContent='Đang gửi ('+(i+1)+'/'+files.length+'): '+f.name+'...';")
        sb.appendLine("    var res=await fetch('/api/upload?folder='+encodeURIComponent(folder)+'&file='+encodeURIComponent(f.name),{method:'POST',body:f});")
        sb.appendLine("    var js=await res.json();if(!js.ok){log.textContent='Lỗi: '+(js.msg||f.name);return;}}")
        sb.appendLine("  log.textContent='Đã gửi xong '+files.length+' bài nhạc vào AudioBox!';document.getElementById('upFiles').value='';lastCount=-1;poll();}")
        sb.appendLine("poll();setInterval(poll,1200);")
        sb.appendLine("</script></body></html>")
        return sb.toString()
    }
}
// END AudioWebServer
