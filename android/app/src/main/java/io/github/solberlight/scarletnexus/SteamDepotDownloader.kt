package io.github.solberlight.scarletnexus

import android.os.StatFs
import android.util.Log
import `in`.dragonbra.javasteam.enums.EDepotFileFlag
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.cdn.Client
import `in`.dragonbra.javasteam.steam.cdn.Server
import `in`.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest
import `in`.dragonbra.javasteam.steam.handlers.steamapps.SteamApps
import `in`.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSProductInfoCallback
import `in`.dragonbra.javasteam.steam.handlers.steamcontent.SteamContent
import `in`.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails
import `in`.dragonbra.javasteam.steam.handlers.steamuser.SteamUser
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback
import `in`.dragonbra.javasteam.types.ChunkData
import `in`.dragonbra.javasteam.types.DepotManifest
import `in`.dragonbra.javasteam.types.FileData
import com.squareup.zstd.okio.zstdDecompress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.buffer
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class SteamDepotDownloader(
    private val accountName: String,
    private val refreshToken: String
) {
    interface ProgressListener {
        fun onProgress(progress: Progress)
        fun onStatus(message: String)
    }

    data class Progress(
        val totalBytes: Long,
        val downloadedBytes: Long,
        val totalFiles: Int,
        val completedFiles: Int,
        val currentFile: String
    ) {
        val percent: Int
            get() = if (totalBytes > 0) ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100) else 0
    }

    data class Result(val steamId: String, val accountName: String, val message: String)

    private data class DepotContext(val id: Int, val key: ByteArray, val manifest: DepotManifest)

    private val client = SteamClient()
    private val manager = CallbackManager(client)
    private val steamUser: SteamUser = client.getHandler(SteamUser::class.java)!!
    private val steamApps: SteamApps = client.getHandler(SteamApps::class.java)!!
    private val steamContent: SteamContent = client.getHandler(SteamContent::class.java)!!
    private val cdn = Client(client)
    private val scope = CoroutineScope(Dispatchers.IO)
    @Volatile private var pumping = false
    @Volatile private var cancelled = false
    private var pumpThread: Thread? = null
    private val serverCursor = AtomicInteger()
    private val tokenCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun cancel() {
        cancelled = true
    }

    fun connect(): String {
        val loggedOn = CountDownLatch(1)
        var result: EResult? = null
        manager.subscribe(ConnectedCallback::class.java) {
            steamUser.logOn(LogOnDetails().apply {
                username = accountName
                accessToken = refreshToken
                shouldRememberPassword = false
            })
        }
        manager.subscribe(LoggedOnCallback::class.java) { callback ->
            result = callback.result
            loggedOn.countDown()
        }
        startPump()
        client.connect()
        if (!loggedOn.await(30, TimeUnit.SECONDS)) {
            throw IllegalStateException("Steam sign-in timed out.")
        }
        if (result != EResult.OK) {
            throw IllegalStateException("Steam sign-in failed: $result")
        }
        return client.steamID?.toString()
            ?: throw IllegalStateException("Steam did not provide an account ID.")
    }

    fun download(destination: File, listener: ProgressListener): Result {
        destination.mkdirs()
        listener.onStatus("Reading Scarlet Nexus depot information from Steam…")
        val accessToken = steamApps.picsGetAccessTokens(APP_ID).runBlock().appTokens[APP_ID] ?: 0L
        val appInfo = steamApps.picsGetProductInfo(PICSRequest(APP_ID, accessToken)).runBlock()
            .results.filterIsInstance<PICSProductInfoCallback>()
            .firstNotNullOfOrNull { it.apps[APP_ID] }
            ?: throw IllegalStateException("Steam did not return Scarlet Nexus depot information.")

        val depots = parseDepots(appInfo.keyValues.get("depots"), listener)
        if (depots.isEmpty()) throw IllegalStateException("Steam returned no Windows game depots.")
        listener.onStatus("Finding Steam content servers…")
        val servers = runBlocking { steamContent.getServersForSteamPipe(parentScope = scope).await() }
            .let { all ->
                val preferred = all.filter { it.type == "SteamCache" || it.type == "CDN" }
                if (preferred.isEmpty()) all else preferred
            }
        if (servers.isEmpty()) throw IllegalStateException("Steam returned no content servers.")

        val depotsWithManifests = ArrayList<DepotContext>()
        var owned = false
        for ((depotId, manifestId) in depots) {
            checkCancelled()
            val keyReply = steamApps.getDepotDecryptionKey(depotId, APP_ID).runBlock()
            if (keyReply.result != EResult.OK) {
                listener.onStatus("Steam did not grant access to Windows depot $depotId (${keyReply.result}).")
                continue
            }
            owned = true
            val requestCode = runBlocking {
                steamContent.getManifestRequestCode(
                    depotId, APP_ID, manifestId, BRANCH, parentScope = scope
                ).await()
            }.toLong()
            if (requestCode == 0L) {
                listener.onStatus("Steam denied access to the manifest for depot $depotId.")
                continue
            }
            val manifest = downloadManifest(depotId, manifestId, requestCode, servers, keyReply.depotKey, listener)
                ?: throw IllegalStateException("Could not download the manifest for depot $depotId.")
            depotsWithManifests.add(DepotContext(depotId, keyReply.depotKey, manifest))
        }
        if (!owned) throw IllegalStateException("This Steam account does not have access to Scarlet Nexus.")
        if (depotsWithManifests.isEmpty()) throw IllegalStateException("No accessible Scarlet Nexus depots were found.")

        val listedFiles = depotsWithManifests.flatMap { depot ->
            depot.manifest.files
                .filter { !it.flags.contains(EDepotFileFlag.Directory) }
                .filter { safeRelativePath(it.fileName) != null && !GameImporter.skipped(it.fileName) }
                .map { depot to it }
        }
        val files = LinkedHashMap<String, Pair<DepotContext, FileData>>().apply {
            listedFiles.forEach { (depot, file) -> put(file.fileName.replace('\\', '/'), depot to file) }
        }.values.toList()
        if (files.isEmpty()) throw IllegalStateException("The Steam manifests contained no usable game files.")

        val totalBytes = files.sumOf { it.second.totalSize }
        val remainingAtStart = files.filter { (_, file) ->
            val target = targetFile(destination, file.fileName)
            !target.isFile || !verifyFile(target, file)
        }
        val neededBytes = remainingAtStart.sumOf { (_, file) -> missingBytes(destination, file) }
        val free = StatFs(destination.absolutePath).availableBytes
        if (neededBytes > free - STORAGE_RESERVE) {
            throw IllegalStateException(
                "Not enough free storage: need %.1f GB, have %.1f GB.".format(
                    neededBytes / 1e9, free / 1e9
                )
            )
        }

        val marker = File(destination, GameImporter.STEAM_DOWNLOAD_MARKER)
        if (!marker.exists() && !marker.createNewFile()) {
            throw IllegalStateException("Could not mark the Steam download as in progress.")
        }
        val downloaded = AtomicLong(totalBytes - neededBytes)
        val completed = AtomicInteger(files.size - remainingAtStart.size)
        listener.onStatus("Downloading ${files.size} files (%.1f GB)…".format(totalBytes / 1e9))
        listener.onProgress(Progress(totalBytes, downloaded.get(), files.size, completed.get(), ""))

        var remaining = remainingAtStart
        var pass = 0
        while (remaining.isNotEmpty() && pass < FILE_PASSES) {
            checkCancelled()
            pass++
            val failed = java.util.concurrent.CopyOnWriteArrayList<Pair<DepotContext, FileData>>()
            val pool = Executors.newFixedThreadPool(CONCURRENCY)
            try {
                pool.invokeAll(remaining.map { (depot, file) ->
                    Callable {
                        try {
                            downloadFile(depot, file, destination, servers, listener) { delta ->
                                val count = downloaded.addAndGet(delta)
                                listener.onProgress(
                                    Progress(totalBytes, count, files.size, completed.get(), file.fileName)
                                )
                            }
                            val done = completed.incrementAndGet()
                            listener.onProgress(
                                Progress(totalBytes, downloaded.get(), files.size, done, file.fileName)
                            )
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            failed.add(depot to file)
                        } catch (e: Exception) {
                            listener.onStatus("Retrying ${file.fileName}: ${e.message ?: "download error"}")
                            failed.add(depot to file)
                        }
                    }
                })
            } finally {
                pool.shutdownNow()
            }
            remaining = failed.toList()
        }
        if (remaining.isNotEmpty()) {
            throw IllegalStateException(
                "Steam download did not finish ${remaining.size} file(s): " +
                    remaining.take(5).joinToString { it.second.fileName }
            )
        }
        if (!GameImporter.hasRequiredFiles(destination)) {
            throw IllegalStateException("Steam download finished without all required game files.")
        }
        if (marker.exists() && !marker.delete()) {
            throw IllegalStateException("Could not mark the Steam download as complete.")
        }
        return Result(
            client.steamID?.toString() ?: accountName,
            accountName,
            "Steam download complete."
        )
    }

    private fun parseDepots(depots: `in`.dragonbra.javasteam.types.KeyValue, listener: ProgressListener): List<Pair<Int, Long>> {
        val result = ArrayList<Pair<Int, Long>>()
        for (depot in depots.children) {
            val id = depot.name?.toIntOrNull() ?: continue
            val config = depot.get("config")
            val os = config.get("oslist").value
            if (!os.isNullOrEmpty() && !os.split(',').any { it.trim().equals("windows", true) }) continue
            val manifest = depot.get("manifests").get(BRANCH).get("gid").value?.toLongOrNull() ?: continue
            result.add(id to manifest)
        }
        listener.onStatus("Found ${result.size} Windows depot(s).")
        return result
    }

    private fun downloadManifest(
        depotId: Int,
        manifestId: Long,
        requestCode: Long,
        servers: List<Server>,
        key: ByteArray,
        listener: ProgressListener
    ): DepotManifest? {
        repeat(MAX_RETRIES) { attempt ->
            checkCancelled()
            val server = nextServer(servers)
            try {
                return cdn.downloadManifestFuture(
                    depotId, manifestId, requestCode, server, key, null, tokenFor(depotId, server.host)
                ).get()
            } catch (e: Exception) {
                listener.onStatus("Manifest retry ${attempt + 1} for depot $depotId: ${e.message ?: "network error"}")
            }
        }
        return null
    }

    private fun downloadFile(
        depot: DepotContext,
        file: FileData,
        destination: File,
        servers: List<Server>,
        listener: ProgressListener,
        onDelta: (Long) -> Unit
    ) {
        val target = targetFile(destination, file.fileName)
        target.parentFile?.mkdirs()
        val partial = File(target.parentFile, target.name + ".downloading")
        RandomAccessFile(partial, "rw").use { raf ->
            raf.setLength(file.totalSize)
            for (chunk in file.chunks.sortedBy { it.offset }) {
                checkCancelled()
                if (chunkIsPresent(raf, chunk)) {
                    onDelta(chunk.uncompressedLength.toLong())
                    continue
                }
                val buffer = ByteArray(chunk.uncompressedLength)
                var written = 0
                var attempt = 0
                while (attempt < MAX_RETRIES && written == 0) {
                    attempt++
                    checkCancelled()
                    val server = nextServer(servers)
                    try {
                        written = runBlocking {
                            cdn.downloadDepotChunk(
                                depot.id, chunk, server, buffer, depot.key, null,
                                tokenFor(depot.id, server.host)
                            )
                        }
                    } catch (e: Exception) {
                        listener.onStatus("Steam chunk retry for ${file.fileName}: ${e.message ?: "network error"}")
                    }
                    if (written != chunk.uncompressedLength || !verifyChunk(buffer, written, chunk.chunkID)) {
                        val raw = try {
                            fetchDecryptRaw(depot.id, chunk, server, depot.key, tokenFor(depot.id, server.host), buffer)
                        } catch (e: Exception) {
                            listener.onStatus("Raw chunk retry for ${file.fileName}: ${e.message ?: "network error"}")
                            -1
                        }
                        written = if (raw == chunk.uncompressedLength &&
                            verifyChunk(buffer, raw, chunk.chunkID)
                        ) raw else 0
                    }
                }
                if (written != chunk.uncompressedLength) {
                    throw IllegalStateException("Could not fetch chunk for ${file.fileName}.")
                }
                raf.seek(chunk.offset)
                raf.write(buffer, 0, written)
                onDelta(written.toLong())
            }
        }
        if (!verifyFile(partial, file)) {
            throw IllegalStateException("SHA-1 verification failed for ${file.fileName}.")
        }
        if (target.exists() && !target.delete()) throw IllegalStateException("Could not replace ${target.name}.")
        if (!partial.renameTo(target)) throw IllegalStateException("Could not finalize ${target.name}.")
    }

    private fun chunkIsPresent(raf: RandomAccessFile, chunk: ChunkData): Boolean {
        val expected = chunk.chunkID ?: return false
        if (expected.isEmpty() || chunk.uncompressedLength <= 0) return false
        val data = ByteArray(chunk.uncompressedLength)
        return try {
            raf.seek(chunk.offset)
            raf.readFully(data)
            MessageDigest.getInstance("SHA-1").digest(data).contentEquals(expected)
        } catch (_: Exception) {
            false
        }
    }

    private fun missingBytes(destination: File, file: FileData): Long {
        val target = targetFile(destination, file.fileName)
        val partial = File(target.parentFile, target.name + ".downloading")
        if (!partial.isFile || file.chunks.isEmpty()) return file.totalSize
        return try {
            RandomAccessFile(partial, "r").use { raf ->
                file.chunks.sumOf { chunk ->
                    if (chunkIsPresent(raf, chunk)) 0L else chunk.uncompressedLength.toLong()
                }
            }
        } catch (_: Exception) {
            file.totalSize
        }
    }

    private fun verifyChunk(bytes: ByteArray, length: Int, expected: ByteArray?): Boolean {
        if (length <= 0 || length > bytes.size) return false
        return length == bytes.size && expected != null &&
            MessageDigest.getInstance("SHA-1").digest(bytes).contentEquals(expected)
    }

    private fun verifyFile(file: File, data: FileData): Boolean {
        if (!file.isFile || file.length() != data.totalSize) return false
        val expected = data.fileHash ?: return true
        return try {
            val digest = MessageDigest.getInstance("SHA-1")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            digest.digest().contentEquals(expected)
        } catch (_: Exception) {
            false
        }
    }

    private fun fetchDecryptRaw(
        depotId: Int,
        chunk: ChunkData,
        server: Server,
        key: ByteArray,
        token: String?,
        destination: ByteArray
    ): Int {
        val hash = chunk.chunkID?.joinToString("") { "%02X".format(it) } ?: return -1
        val protocol = if (server.protocol == Server.ConnectionProtocol.HTTP) "http" else "https"
        val query = token?.let { "?$it" } ?: ""
        val connection = URL("$protocol://${server.vHost}:${server.port}/depot/$depotId/chunk/$hash$query")
            .openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        val encrypted = try {
            if (connection.responseCode !in 200..299) return -1
            connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
        if (encrypted.size <= 16) return -1

        val keySpec = SecretKeySpec(key, "AES")
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.DECRYPT_MODE, keySpec)
        val iv = ByteArray(16)
        ecb.doFinal(encrypted, 0, 16, iv)
        val cbc = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cbc.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))
        val plain = cbc.doFinal(encrypted, 16, encrypted.size - 16)

        if (plain.size >= 8 && plain[0] == 0x56.toByte() && plain[1] == 0x53.toByte() &&
            plain[2] == 0x5A.toByte()
        ) {
            var offset = 4
            while (offset <= plain.size - 4 &&
                !(plain[offset] == 0x28.toByte() && plain[offset + 1] == 0xB5.toByte() &&
                    plain[offset + 2] == 0x2F.toByte() && plain[offset + 3] == 0xFD.toByte())
            ) offset++
            if (offset > plain.size - 4) return -1
            val output = Buffer().write(plain, offset, plain.size - offset).zstdDecompress().buffer()
                .use { it.readByteArray(chunk.uncompressedLength.toLong()) }
            if (output.size > destination.size) return -1
            System.arraycopy(output, 0, destination, 0, output.size)
            return output.size
        }
        if ((plain.size >= 2 && plain[0] == 'V'.code.toByte() && plain[1] == 'Z'.code.toByte()) ||
            (plain.size >= 2 && plain[0] == 'P'.code.toByte() && plain[1] == 'K'.code.toByte())
        ) return -1
        if (plain.size > destination.size) return -1
        System.arraycopy(plain, 0, destination, 0, plain.size)
        return plain.size
    }

    private fun tokenFor(depotId: Int, host: String): String {
        return tokenCache.computeIfAbsent("$depotId|$host") {
            val reply = runBlocking {
                steamContent.getCDNAuthToken(APP_ID, depotId, host, parentScope = scope).await()
            }
            if (reply.result != EResult.OK || reply.token.isNullOrEmpty()) {
                throw IllegalStateException("Steam did not authorize CDN access to depot $depotId.")
            }
            reply.token
        }
    }

    private fun targetFile(root: File, name: String): File {
        val relative = safeRelativePath(name)
            ?: throw IllegalStateException("Steam manifest contained an unsafe path.")
        val base = root.canonicalFile
        val target = File(base, relative).canonicalFile
        if (!target.path.startsWith(base.path + File.separator)) {
            throw IllegalStateException("Steam manifest path escaped the game directory.")
        }
        return target
    }

    private fun safeRelativePath(name: String): String? {
        val normalized = name.replace('\\', '/')
        if (normalized.isBlank() || normalized.startsWith("/") || normalized.contains(':')) return null
        if (normalized.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return normalized
    }

    private fun nextServer(servers: List<Server>): Server =
        servers[Math.floorMod(serverCursor.getAndIncrement(), servers.size)]

    private fun checkCancelled() {
        if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedException("Download cancelled.")
    }

    fun disconnect() {
        try {
            steamUser.logOff()
        } catch (e: Exception) {
            Log.w(TAG, "Steam logoff failed", e)
        }
        try {
            client.disconnect()
        } catch (e: Exception) {
            Log.w(TAG, "Steam disconnect failed", e)
        }
        try {
            cdn.close()
        } catch (e: Exception) {
            Log.w(TAG, "Steam CDN shutdown failed", e)
        }
        pumping = false
        pumpThread?.join(2000)
        pumpThread = null
    }

    private fun startPump() {
        pumping = true
        pumpThread = Thread {
            while (pumping) manager.runWaitCallbacks(1000)
        }.apply {
            isDaemon = true
            name = "SteamDepotCallbacks"
            start()
        }
    }

    companion object {
        private const val TAG = "ScarletNexusSteam"
        private const val APP_ID = 775500
        private const val BRANCH = "public"
        private const val MAX_RETRIES = 5
        private const val FILE_PASSES = 4
        private const val CONCURRENCY = 6
        private const val STORAGE_RESERVE = 500L shl 20
    }
}
