package io.github.sofa7320.ohmynfccard.data.bridge

import android.content.Context
import android.content.Intent
import io.github.sofa7320.ohmynfccard.FaceImageLoader
import io.github.sofa7320.ohmynfccard.data.AtomicFiles
import io.github.sofa7320.ohmynfccard.data.EngineProcessStore
import io.github.sofa7320.ohmynfccard.data.FaceRepository
import io.github.sofa7320.ohmynfccard.data.Hashing
import io.github.sofa7320.ohmynfccard.data.OpLog
import io.github.sofa7320.ohmynfccard.data.WalletScope
import io.github.sofa7320.ohmynfccard.hook.BridgeCodec
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Panel-side loopback bridge server (`127.0.0.1:47131..47135`) for wallets that cannot reach the
 * ContentProvider (OPPO/欧加 & Xiaomi smart card).
 *
 * Protocol:
 *   wallet -> panel: HELLO / CARDS / CARD / CARDS_FULL / OPLOG / ORIGINAL / ORIGINAL_INVALID / PONG /
 *                     WALLET_CONFIG / WALLET_FACE / WALLET_STATE_END
 *   panel -> wallet: CONFIG / PUT / DEL / REQ_CARDS / REQ_ORIGINAL / DEL_ORIGINAL / PING / REQ_WALLET_STATE /
 *                     REQ_LOCAL_ORIGINAL
 *
 * CARDS_FULL\t<wallet>\t<json> 为带替换语义的全量卡片快照
 * 按该钱包替换旧卡片集合，用于钱包端移除卡片后同步删除面板里的历史记录
 *
 * CARDS / CARD 保持增量合并语义
 *
 * v0.2.32 architecture & efficiency upgrades:
 *  - Multi-client concurrent RX thread pool (fixes single-thread executor starvation when multiple
 *    wallet processes connect simultaneously).
 *  - Replies to `HELLO` (`pushSnapshotTo` & `REQ_CARDS`) target the exact sender [Client].
 *  - Per-client write lock instead of global server lock.
 *  - In-memory cached `bridge_snapshot.json` with `pushFaceDelete` properly pruning deleted faces
 *    so deleted custom faces never resurrect on wallet reconnect.
 *  - Shares [EngineProcessStore] with [io.github.sofa7320.ohmynfccard.FaceProvider] for lock-safe
 *    heartbeat persistence and zero duplicate JSON parsing.
 */
object PanelBridgeServer {
    const val BASE_PORT = 47131

    /** 钱包端状态恢复完成后通知界面刷新的本地广播 */
    const val ACTION_WALLET_RESTORED = "io.github.sofa7320.ohmynfccard.WALLET_RESTORED"

    /** 钱包侧卡面快照更新后通知首页刷新 */
    const val ACTION_ORIGINAL_UPDATED = "io.github.sofa7320.ohmynfccard.ORIGINAL_UPDATED"

    /** Unified explicit loopback ports (panel + wallet use the same literal list). */
    private val PORTS = intArrayOf(47131, 47132, 47133, 47134, 47135)

    /** Diagnostics literal: the complete loopback port list (visible in logs/HELLO). */
    const val PORTS_LABEL = "47131,47132,47133,47134,47135"

    private const val ORIGINALS_DIR = "originals"
    private const val SNAPSHOT_FILE = "bridge_snapshot.json"
    private const val MAX_FRAME_CHARS = 4 * 1024 * 1024

    private val STARTED = AtomicBoolean(false)
    private val rxThreadSeq = AtomicInteger(0)

    private val acceptExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ohmynfccard-bridge-accept").apply { isDaemon = true }
    }

    /** Multi-client reader pool so multiple wallet processes (main/:nfc/:remote) never starve. */
    private val rxExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "ohmynfccard-bridge-rx-${rxThreadSeq.incrementAndGet()}").apply { isDaemon = true }
    }

    private val pushExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ohmynfccard-face-push").apply { isDaemon = true }
    }

    private val clients = CopyOnWriteArrayList<Client>()
    private val snapshotLock = Any()

    @Volatile private var cachedSnapshotFile: File? = null
    @Volatile private var cachedSnapshotStamp: Long = -1L
    @Volatile private var cachedSnapshotLength: Long = -1L
    @Volatile private var cachedSnapshot: JSONObject? = null

    @Volatile private var appContext: Context? = null
    @Volatile private var listenPort: Int = 0
    @Volatile private var lastHelloAt: Long = 0L
    @Volatile private var lastHelloProcess: String = ""
    private val reportVersion = AtomicLong(0L)

    /** 钱包回传的本地状态缓冲 */
    private data class WalletRestoreFace(
        val fileKey: String,
        val version: Int,
        val bytes: ByteArray,
    )

    private class WalletRestoreBuffer {
        var configJson: String? = null
        val faces = ArrayList<WalletRestoreFace>()
    }

    private val walletRestoreLock = Any()
    private val walletRestoreBuffers = HashMap<String, WalletRestoreBuffer>()

    /** 本地路径卡面缺原图时的请求节流 */
    private val localOriginalRequestAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val boundPorts = CopyOnWriteArrayList<Int>()

    private class Client(
        val socket: Socket,
        val writer: OutputStreamWriter,
    ) {
        val writeLock = Any()
    }

    // ================================================================ lifecycle

    /** Starts the loopback listener once (safe to call from Activity/Provider onCreate). */
    fun ensureStarted(ctx: Context) {
        appContext = ctx.applicationContext ?: ctx
        if (!STARTED.compareAndSet(false, true)) return
        acceptExecutor.execute { acceptLoop() }
    }

    fun isConnected(): Boolean = clients.isNotEmpty()
    fun lastHelloAt(): Long = lastHelloAt
    fun lastHelloProcess(): String = lastHelloProcess

    /** Increments whenever cards are merged from the wallet (UI watcher can refresh). */
    fun reportVersion(): Long = reportVersion.get()
    fun port(): Int = listenPort

    /**
     * Bind EVERY port in 47131..47135 explicitly on IPv4 loopback `127.0.0.1` first (`::1` fallback),
     * because `InetAddress.getLoopbackAddress()` can resolve to IPv6-only `[::1]` on some devices.
     */
    private fun acceptLoop() {
        for (port in PORTS) {
            val server = bindLoopback(port) ?: continue
            synchronized(boundPorts) {
                if (boundPorts.isEmpty()) listenPort = port
                boundPorts.add(port)
            }
            val thread = Thread({ acceptOn(server) }, "ohmynfccard-bridge-$port").apply {
                isDaemon = true
            }
            thread.start()
        }
        if (boundPorts.isEmpty()) {
            OpLog.record(appContext, "bridge", "bind-failed", "ports=${PORTS.joinToString(",")}")
        } else {
            OpLog.record(
                appContext,
                "bridge",
                "listening",
                "bind=127.0.0.1(ipv4-first)/::1-fallback ports=$PORTS_LABEL bound=$boundPorts",
            )
        }
    }

    private fun bindLoopback(port: Int): ServerSocket? {
        for (host in listOf("127.0.0.1", "::1")) {
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress(InetAddress.getByName(host), port), 8)
                return server
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun acceptOn(server: ServerSocket) {
        while (true) {
            try {
                val socket = server.accept()
                socket.tcpNoDelay = true
                val client = Client(socket, OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                clients.add(client)
                rxExecutor.execute { readLoop(client) }
            } catch (_: Throwable) {
                try {
                    Thread.sleep(500L)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun readLoop(client: Client) {
        try {
            BufferedReader(InputStreamReader(client.socket.getInputStream(), Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) continue
                    try {
                        handleUpstream(client, line)
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            clients.remove(client)
            try { client.socket.close() } catch (_: Throwable) {}
        }
    }

    // ================================================================ upstream (wallet -> panel)

    private fun handleUpstream(client: Client, line: String) {
        val ctx = appContext ?: return
        val parts = line.split('\t')
        when (parts[0]) {
            "HELLO" -> {
                if (parts.size >= 2) {
                    val json = parts[1]
                    val hb = EngineProcessStore.recordHeartbeat(ctx, json, updateLegacy = false)
                    lastHelloAt = System.currentTimeMillis()
                    lastHelloProcess = hb?.processName ?: ""
                    if (hb != null) {
                        OpLog.record(
                            ctx,
                            hb.walletSource,
                            "heartbeat-ok",
                            "proc=${hb.processName} armed=${hb.armed} hooks=${hb.installedCount}",
                        )
                    }
                    pushSnapshotTo(client)
                    sendTo(client, "REQ_CARDS")
                    val helloWallet = try {
                        JSONObject(json).optString("walletPackage")
                    } catch (_: Throwable) {
                        ""
                    }
                    if (helloWallet.isNotEmpty() && FaceRepository.needsWalletRestore(ctx, helloWallet)) {
                        sendTo(client, "REQ_WALLET_STATE")
                        OpLog.record(ctx, "bridge", "wallet-restore-request", "wallet=$helloWallet")
                    }
                }
            }
            "CARDS" -> {
                if (parts.size >= 2) {
                    try {
                        val arr = JSONArray(parts[1])
                        if (arr.length() > 0) {
                            FaceRepository.reportCards(ctx, arr.toString())
                            reportVersion.incrementAndGet()
                            OpLog.record(ctx, "bridge", "cards-merge", "n=${arr.length()}")
                            requestMissingLocalOriginals(ctx, client, arr)
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            "CARDS_FULL" -> {
                if (parts.size >= 3) {
                    try {
                        val wallet = parts[1]
                        val arr = JSONArray(parts[2])
                        if (FaceRepository.reportCards(ctx, arr.toString(), replaceWallet = wallet)) {
                            reportVersion.incrementAndGet()
                            OpLog.record(
                                ctx,
                                "bridge",
                                "cards-replace",
                                "wallet=$wallet n=${arr.length()}",
                            )
                        }
                        requestMissingLocalOriginals(ctx, client, arr)
                    } catch (_: Throwable) {
                    }
                }
            }
            "CARD" -> {
                if (parts.size >= 2) {
                    try {
                        val arr = JSONArray().put(JSONObject(parts[1]))
                        FaceRepository.reportCards(ctx, arr.toString())
                        reportVersion.incrementAndGet()
                        requestMissingLocalOriginals(ctx, client, arr)
                    } catch (_: Throwable) {
                    }
                }
            }
            "WALLET_CONFIG" -> {
                val first = line.indexOf('\t')
                val second = if (first >= 0) line.indexOf('\t', first + 1) else -1
                if (first > 0 && second > first) {
                    val wallet = line.substring(first + 1, second)
                    val json = line.substring(second + 1)
                    if (wallet.isNotEmpty() && json.isNotBlank()) {
                        synchronized(walletRestoreLock) {
                            walletRestoreBuffers.getOrPut(wallet) { WalletRestoreBuffer() }.configJson = json
                        }
                    }
                }
            }
            "WALLET_FACE" -> {
                if (parts.size >= 5) {
                    val bytes = BridgeCodec.decode(parts[4])
                    if (bytes != null && bytes.isNotEmpty() && parts[1].isNotEmpty()) {
                        val face = WalletRestoreFace(parts[2], parts[3].toIntOrNull() ?: 0, bytes)
                        synchronized(walletRestoreLock) {
                            walletRestoreBuffers.getOrPut(parts[1]) { WalletRestoreBuffer() }.faces.add(face)
                        }
                    }
                }
            }
            "WALLET_STATE_END" -> {
                if (parts.size >= 2 && parts[1].isNotEmpty()) {
                    finishWalletRestore(ctx, parts[1])
                }
            }
            "OPLOG" -> {
                if (parts.size >= 4) {
                    OpLog.record(ctx, parts[1], parts[2], parts[3])
                }
            }
            "ORIGINAL" -> {
                if (parts.size >= 4) {
                    val bytes = BridgeCodec.decode(parts[3]) ?: return
                    writeOriginal(ctx, parts[1], parts[2], bytes)
                }
            }
            "LSPLOG" -> {
                if (parts.size >= 3) {
                    val bytes = BridgeCodec.decode(parts[2]) ?: return
                    val text = String(bytes, Charsets.UTF_8)
                    LspLogStore.save(ctx, parts[1], text)
                    OpLog.record(
                        ctx, "bridge", "lsp-log",
                        "proc=${parts[1]} lines=${text.lineSequence().count { it.isNotBlank() }}",
                    )
                }
            }
            "ORIGINAL_INVALID" -> {
                if (parts.size >= 3) {
                    try {
                        val name = Hashing.sha256Hex("${parts[1]}:${parts[2]}") + ".jpg"
                        val file = File(File(ctx.filesDir, ORIGINALS_DIR), name)
                        file.delete()
                        FaceImageLoader.evict(file.absolutePath)
                        // The URL-download cache is equally stale: the wallet's native face
                        // changed, so a cached default download must not outrank the new snapshot.
                        val cached = File(File(ctx.filesDir, FaceRepository.CACHE_ORIGINAL_DIR), name)
                        cached.delete()
                        FaceImageLoader.evict(cached.absolutePath)
                        OpLog.record(ctx, "oppo", "original-invalid", OpLog.maskKey("${parts[1]}:${parts[2]}"))
                    } catch (_: Throwable) {
                    }
                }
            }
            "PONG" -> {
            }
        }
    }

    /** 为上报中只有钱包私有路径的卡面补发本地原图请求 */
    private fun requestMissingLocalOriginals(ctx: Context, client: Client, arr: JSONArray) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val type = obj.optString("type")
            val id = obj.optString("identity")
            val url = obj.optString("faceUrl")
            if (type.isEmpty() || id.isEmpty() || url.isBlank()) continue
            if (!(url.startsWith("file://") || url.startsWith("/"))) continue
            val snapshot = FaceRepository.originalSnapshotFile(ctx, type, id)
            if (snapshot != null && snapshot.isFile && snapshot.length() > 0L) continue
            val key = "$type:$id"
            val now = System.currentTimeMillis()
            val last = localOriginalRequestAt[key] ?: 0L
            if (now - last < 5_000L) continue
            localOriginalRequestAt[key] = now
            val path = url.removePrefix("file://")
            sendTo(
                client,
                "REQ_LOCAL_ORIGINAL\t$type\t$id\t" + BridgeCodec.encode(path.toByteArray(Charsets.UTF_8)),
            )
            OpLog.record(ctx, "bridge", "local-original-request", OpLog.maskKey(key))
        }
    }

    private fun writeOriginal(ctx: Context, type: String, id: String, bytes: ByteArray) {
        try {
            val file = File(File(ctx.filesDir, ORIGINALS_DIR), Hashing.sha256Hex("$type:$id") + ".jpg")
            val changed = !file.isFile || file.length() != bytes.size.toLong() || !file.readBytes().contentEquals(bytes)
            if (changed) {
                AtomicFiles.writeBytes(file, bytes)
                FaceImageLoader.evict(file.absolutePath)
                OpLog.record(ctx, "oppo", "original-saved", "${OpLog.maskKey("$type:$id")} ${bytes.size}B")
                try {
                    ctx.sendBroadcast(Intent(ACTION_ORIGINAL_UPDATED).setPackage(ctx.packageName))
                } catch (_: Throwable) {
                }
            } else {
                OpLog.record(ctx, "oppo", "original-unchanged", "${OpLog.maskKey("$type:$id")} ${bytes.size}B")
            }
        } catch (_: Throwable) {
        }
    }

    /** 钱包端本地状态回传结束 */
    private fun finishWalletRestore(ctx: Context, wallet: String) {
        val buffer = synchronized(walletRestoreLock) { walletRestoreBuffers.remove(wallet) } ?: return
        val config = buffer.configJson ?: return
        val faces = buffer.faces.toList()
        if (!FaceRepository.needsWalletRestore(ctx, wallet)) {
            OpLog.record(ctx, "bridge", "wallet-restore-skip", "wallet=$wallet")
            return
        }
        val restored = try {
            FaceRepository.restoreFromWalletState(
                ctx,
                wallet,
                config,
                faces.map { FaceRepository.RestoredFace(it.fileKey, it.version, it.bytes) },
            )
        } catch (_: Throwable) {
            false
        }
        if (!restored) {
            OpLog.record(ctx, "bridge", "wallet-restore-skip", "wallet=$wallet faces=${faces.size}")
            return
        }
        reportVersion.incrementAndGet()
        OpLog.record(ctx, "bridge", "wallet-restore", "wallet=$wallet faces=${faces.size}")
        try {
            ctx.sendBroadcast(Intent(ACTION_WALLET_RESTORED).setPackage(ctx.packageName))
        } catch (_: Throwable) {
        }
    }

    // ================================================================ downstream (panel -> wallet)

    fun pushConfig(ctx: Context, configJson: String) {
        synchronized(snapshotLock) {
            val snapshot = loadSnapshotLocked(ctx)
            snapshot.put("config", configJson)
            persistSnapshotLocked(ctx, snapshot)
        }
        broadcast("CONFIG\t$configJson")
    }

    fun pushFace(
        ctx: Context,
        fileKey: String,
        version: Int,
        jpeg: ByteArray,
        faceUrl: String? = null,
        walletPackage: String? = null,
    ) {
        val encodedJpeg = BridgeCodec.encode(jpeg)
        synchronized(snapshotLock) {
            val snapshot = loadSnapshotLocked(ctx)
            val faces = snapshot.optJSONObject("faces") ?: JSONObject().also { snapshot.put("faces", it) }
            faces.put(
                fileKey,
                JSONObject()
                    .put("version", version)
                    .put("bytes", jpeg.size)
                    .put("encoded", encodedJpeg)
                    .put("faceUrl", faceUrl ?: ""),
            )
            persistSnapshotLocked(ctx, snapshot)
        }
        val urlSegment = BridgeCodec.encode((faceUrl ?: "").toByteArray(Charsets.UTF_8))
        broadcast("PUT\t$fileKey\t$version\t$encodedJpeg\t$urlSegment")

        // Only the OPPO/欧加 family wallet runs the request/response face server (47121..47123).
        // Xiaomi receives PUT frames over the loopback broadcast above (XiaomiBridge).
        val url = faceUrl.orEmpty()
        val needsWalletSidePush = walletPackage == null || WalletScope.isOppo(walletPackage)
        if (url.isNotBlank() && needsWalletSidePush) {
            pushExecutor.execute {
                try {
                    WalletFaceClient.putWithRetry(ctx, url, fileKey, jpeg, walletPackage = walletPackage)
                    refreshOriginalAfterPush(ctx, fileKey)
                } catch (_: Throwable) {
                }
            }
        } else if (url.isNotBlank()) {
            OpLog.record(ctx, "bridge", "push-face-broadcast", "key=${OpLog.maskKey(fileKey)} wallet=${walletPackage.orEmpty()}")
        } else {
            OpLog.record(ctx, "bridge", "push-face-skip", "key=${OpLog.maskKey(fileKey)} (no faceUrl)")
        }
    }

    fun pushFaceDelete(ctx: Context, fileKey: String) {
        synchronized(snapshotLock) {
            val snapshot = loadSnapshotLocked(ctx)
            val faces = snapshot.optJSONObject("faces")
            if (faces != null && faces.has(fileKey)) {
                faces.remove(fileKey)
                persistSnapshotLocked(ctx, snapshot)
            }
        }
        broadcast("DEL\t$fileKey")
    }

    private fun refreshOriginalAfterPush(ctx: Context, fileKey: String) {
        try {
            OpLog.record(ctx, "bridge", "push-face-remote-ok", "key=${OpLog.maskKey(fileKey)}")
        } catch (_: Throwable) {
        }
    }

    fun refreshOriginal(ctx: Context, type: String, id: String) {
        val faceUrl = try {
            FaceRepository.reportSnapshot(ctx).cards
                .firstOrNull { it.key.type == type && it.key.id == id }
                ?.faceUrl
        } catch (_: Throwable) {
            null
        }
        if (!faceUrl.isNullOrBlank() && (faceUrl.startsWith("/") || faceUrl.startsWith("file://"))) {
            val path = faceUrl.removePrefix("file://")
            broadcast(
                "REQ_LOCAL_ORIGINAL\t$type\t$id\t" + BridgeCodec.encode(path.toByteArray(Charsets.UTF_8)),
            )
            OpLog.record(ctx, "bridge", "refresh-original-local", OpLog.maskKey("$type:$id"))
            return
        }
        broadcast("DEL_ORIGINAL\t$type\t$id")
        OpLog.record(ctx, "bridge", "refresh-original", OpLog.maskKey("$type:$id"))
    }

    private fun pushSnapshotTo(client: Client?) {
        client ?: return
        val ctx = appContext ?: return
        val frames = ArrayList<String>()
        synchronized(snapshotLock) {
            val snapshot = loadSnapshotLocked(ctx)
            val config = snapshot.optString("config", "")
            if (config.isNotEmpty()) {
                frames.add("CONFIG\t$config")
            }
            snapshot.optJSONObject("faces")?.let { faces ->
                val keys = faces.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val entry = faces.optJSONObject(key) ?: continue
                    val encoded = entry.optString("encoded", "")
                    if (encoded.isEmpty()) continue
                    val urlSegment = BridgeCodec.encode(entry.optString("faceUrl", "").toByteArray(Charsets.UTF_8))
                    frames.add("PUT\t$key\t${entry.optInt("version", 0)}\t$encoded\t$urlSegment")
                }
            }
        }
        for (frame in frames) {
            sendTo(client, frame)
        }
    }

    private fun broadcast(line: String) {
        for (client in clients) sendTo(client, line)
    }

    private fun sendTo(client: Client?, line: String) {
        client ?: return
        try {
            val keep = if (line.length > MAX_FRAME_CHARS) line.substring(0, MAX_FRAME_CHARS) else line
            synchronized(client.writeLock) {
                client.writer.write(keep)
                client.writer.write("\n")
                client.writer.flush()
            }
        } catch (_: Throwable) {
            clients.remove(client)
            try { client.socket.close() } catch (_: Throwable) {}
        }
    }

    // ================================================================ data access (UI / adapters)

    /** Existing report.json (cards include wallet/balance for OPPO cards). */
    fun reportJson(ctx: Context): String = FaceRepository.reportJson(ctx)

    /** Merged engine state: per-process heartbeats + bridge connection state. */
    fun engineStateJson(ctx: Context): String =
        EngineProcessStore.mergedStateJson(ctx) { merged ->
            merged.put("reportVersion", reportVersion.get())
            merged.put("bridgeConnected", isConnected())
            merged.put("bridgePort", listenPort)
            merged.put("bridgePorts", JSONArray(boundPorts.toList()))
            merged.put("lastHelloAt", lastHelloAt)
        }

    fun processes(ctx: Context): JSONArray = EngineProcessStore.processes(ctx)

    // ================================================================ snapshot cache helpers

    private fun snapshotFile(ctx: Context): File = File(ctx.filesDir, SNAPSHOT_FILE)

    private fun loadSnapshotLocked(ctx: Context): JSONObject {
        val file = snapshotFile(ctx)
        val exists = file.isFile
        val stamp = if (exists) file.lastModified() else 0L
        val length = if (exists) file.length() else 0L
        val cached = cachedSnapshot
        if (cached != null && cachedSnapshotFile == file && stamp == cachedSnapshotStamp && length == cachedSnapshotLength) {
            return cached
        }
        val parsed = if (exists) {
            try {
                JSONObject(file.readText(Charsets.UTF_8))
            } catch (_: Throwable) {
                JSONObject()
            }
        } else {
            JSONObject()
        }
        cachedSnapshotFile = file
        cachedSnapshotStamp = stamp
        cachedSnapshotLength = length
        cachedSnapshot = parsed
        return parsed
    }

    private fun persistSnapshotLocked(ctx: Context, snapshot: JSONObject) {
        val file = snapshotFile(ctx)
        try {
            AtomicFiles.writeText(file, snapshot.toString())
            cachedSnapshotFile = file
            cachedSnapshotStamp = if (file.isFile) file.lastModified() else System.currentTimeMillis()
            cachedSnapshotLength = if (file.isFile) file.length() else 0L
            cachedSnapshot = snapshot
        } catch (_: Throwable) {
        }
    }

}
