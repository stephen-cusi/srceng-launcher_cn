package me.nillerusr

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import android.util.Xml
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.HttpsURLConnection
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import kotlin.math.abs

object SteamBrowserSignIn {
    data class Profile(val steamId: String, val displayName: String, val avatarJpeg: ByteArray?)

    enum class Failure { BUSY, BROWSER, EXPIRED, CANCELLED, INVALID_RESPONSE, NETWORK, NO_PROFILE, STORAGE }

    class SignInException(val failure: Failure) : IOException(failure.name)

    private const val endpoint = "https://steamcommunity.com/openid/login"
    private const val namespace = "http://specs.openid.net/auth/2.0"
    private const val identifierSelect = "$namespace/identifier_select"
    private const val steamIdBase = 76561197960265728L
    private const val signInLifetimeMs = 300_000L
    private const val networkLifetimeMs = 25_000L
    private const val maxClaimBytes = 4096
    private const val maxProfileBytes = 64 * 1024
    private const val maxAvatarBytes = 128 * 1024
    private const val cacheVersion = 1
    private val steamIdPattern = Regex("[0-9]{17}")
    private val identityPattern = Regex("https?://steamcommunity\\.com/openid/id/([0-9]{17})")
    private val signedFieldPattern = Regex("[A-Za-z0-9_.-]{1,64}")
    private val nonceTimePattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")
    private val requiredSignedFields = setOf("op_endpoint", "return_to", "response_nonce", "assoc_handle", "claimed_id", "identity")
    private val avatarOrigins = listOf(
        "https://avatars.steamstatic.com",
        "https://avatars.akamai.steamstatic.com",
        "https://avatars.cloudflare.steamstatic.com",
        "https://avatars.fastly.steamstatic.com",
        "https://steamcdn-a.akamaihd.net",
    )
    private val avatarPath = Regex("/(?:steamcommunity/public/images/avatars/[0-9a-f]{2}/)?[0-9a-f]{40}(?:_medium|_full)?\\.jpg")
    private val headerName = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]+")
    private val random = SecureRandom()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(2)
    private val lock = Any()
    private var active: Operation? = null
    private var enrichment: Operation? = null
    private var generation = 0L

    private class Operation(val generation: Long, lifetimeMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + lifetimeMs
        private var listener: ServerSocket? = null
        private var callbackSocket: Socket? = null
        private var cancelled = false

        @Synchronized
        fun attach(server: ServerSocket) {
            checkActive()
            listener = server
        }

        @Synchronized
        fun attach(socket: Socket) {
            checkActive()
            callbackSocket = socket
        }

        @Synchronized
        fun detachSocket() {
            callbackSocket = null
        }

        @Synchronized
        fun checkActive() {
            if (cancelled) throw SignInException(Failure.CANCELLED)
            if (SystemClock.elapsedRealtime() >= deadline) throw SignInException(Failure.EXPIRED)
        }

        @Synchronized
        fun close() {
            cancelled = true
            try { callbackSocket?.close() } catch (_: IOException) { }
            try { listener?.close() } catch (_: IOException) { }
            callbackSocket = null
            listener = null
        }
    }

    fun isBusy(): Boolean = synchronized(lock) { active != null }

    fun getProfile(context: Context): Profile? = synchronized(lock) { readProfile(context) }

    fun beginLogin(activity: Activity, done: (Result<Profile>) -> Unit, onProfileUpdated: (() -> Unit)? = null) {
        val parent = WeakReference(activity)
        val context = activity.applicationContext
        start(context, signInLifetimeMs, done, afterSave = { operation, profile ->
            enrichProfile(context, operation.generation, profile, onProfileUpdated)
        }) { operation -> signIn(parent, operation) }
    }

    fun refresh(context: Context, done: (Result<Profile>) -> Unit) {
        val appContext = context.applicationContext
        start(appContext, networkLifetimeMs, done) { operation ->
            val profile = getProfile(appContext) ?: throw SignInException(Failure.NO_PROFILE)
            publicProfile(profile.steamId, operation, profile) ?: throw SignInException(Failure.NETWORK)
        }
    }

    fun cancel() {
        synchronized(lock) { invalidateOperations() }
    }

    fun signOut(context: Context) {
        synchronized(lock) {
            invalidateOperations()
            cache(context).delete()
        }
    }

    private fun invalidateOperations() {
        generation++
        active?.close()
        active = null
        enrichment?.close()
        enrichment = null
    }

    private fun start(context: Context, lifetimeMs: Long, done: (Result<Profile>) -> Unit,
                      afterSave: ((Operation, Profile) -> Unit)? = null, request: (Operation) -> Profile) {
        val operation = synchronized(lock) {
            if (active != null) null else {
                enrichment?.close()
                enrichment = null
                Operation(++generation, lifetimeMs).also { active = it }
            }
        }
        if (operation == null) {
            main.post { done(Result.failure(SignInException(Failure.BUSY))) }
            return
        }
        worker.execute {
            val result = try {
                Result.success(request(operation))
            } catch (e: SignInException) {
                Result.failure(e)
            } catch (_: Exception) {
                Result.failure(SignInException(Failure.NETWORK))
            }
            val completed = synchronized(lock) {
                if (active !== operation) return@execute
                val saved = result.mapCatching { profile ->
                    operation.checkActive()
                    try {
                        writeProfile(context, profile)
                    } catch (_: IOException) {
                        throw SignInException(Failure.STORAGE)
                    }
                    profile
                }
                active = null
                saved
            }
            main.post {
                if (synchronized(lock) { generation == operation.generation }) done(completed)
            }
            completed.getOrNull()?.let { afterSave?.invoke(operation, it) }
        }
    }

    private fun enrichProfile(context: Context, loginGeneration: Long, profile: Profile, onUpdated: (() -> Unit)?) {
        val operation = synchronized(lock) {
            if (generation != loginGeneration) return
            Operation(loginGeneration, networkLifetimeMs).also { enrichment = it }
        }
        val details = try {
            publicProfile(profile.steamId, operation, profile)
        } catch (_: Exception) {
            null
        }
        val saved = synchronized(lock) {
            if (enrichment !== operation) return
            enrichment = null
            if (details == null || (details.displayName.isEmpty() && details.avatarJpeg == null)) return
            try {
                writeProfile(context, details)
                true
            } catch (_: IOException) {
                false
            }
        }
        if (saved && onUpdated != null) {
            main.post {
                if (synchronized(lock) { generation == loginGeneration }) onUpdated()
            }
        }
    }

    private fun signIn(parent: WeakReference<Activity>, operation: Operation): Profile {
        ServerSocket().use { server ->
            operation.attach(server)
            try {
                server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 4)
            } catch (_: IOException) {
                Log.w("SteamBrowserSignIn", "Could not open the local Steam callback listener.")
                throw SignInException(Failure.NETWORK)
            }
            val host = "127.0.0.1:${server.localPort}"
            val state = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
            val path = "/steam/callback/$state"
            val returnTo = "http://$host$path"
            val login = "$endpoint?" + encodeForm(mapOf(
                "openid.ns" to namespace,
                "openid.mode" to "checkid_setup",
                "openid.return_to" to returnTo,
                "openid.realm" to "http://$host/",
                "openid.identity" to identifierSelect,
                "openid.claimed_id" to identifierSelect,
            ))
            launchBrowser(parent, operation, login)
            while (true) {
                operation.checkActive()
                server.soTimeout = (operation.deadline - SystemClock.elapsedRealtime()).coerceIn(1, 1000).toInt()
                val socket = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                socket.use {
                    operation.attach(it)
                    try {
                        val profile = handleCallback(it, host, path, returnTo, server, operation)
                        if (profile != null) return profile
                    } finally {
                        operation.detachSocket()
                    }
                }
            }
        }
    }

    private fun launchBrowser(parent: WeakReference<Activity>, operation: Operation, url: String) {
        val opened = CompletableFuture<Boolean>()
        main.post {
            val activity = parent.get()
            if (opened.isDone || activity == null || activity.isDestroyed || activity.isFinishing ||
                synchronized(lock) { active !== operation }) {
                opened.complete(false)
                return@post
            }
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
                opened.complete(true)
            } catch (_: RuntimeException) {
                opened.complete(false)
            }
        }
        try {
            if (!opened.get(8, TimeUnit.SECONDS)) throw SignInException(Failure.BROWSER)
        } catch (_: TimeoutException) {
            opened.complete(false)
            throw SignInException(Failure.BROWSER)
        }
    }

    private fun handleCallback(socket: Socket, host: String, path: String, returnTo: String,
                               listener: ServerSocket, operation: Operation): Profile? {
        val query = try { readCallback(socket, host, path, operation) } catch (_: IOException) { null }
        if (query == null) {
            reply(socket, 404, "Not Found", "No matching Steam sign-in.")
            return null
        }
        operation.checkActive()
        val fields = parseForm(query)
        if (fields?.get("openid.mode") == "cancel" &&
            fields.keys.all { it == "openid.ns" || it == "openid.mode" } &&
            fields["openid.ns"].let { it == null || it == namespace }) {
            reply(socket, 200, "OK", "Steam sign-in cancelled. You can close this tab.")
            throw SignInException(Failure.CANCELLED)
        }
        val id = fields?.let { validatedClaim(it, returnTo, System.currentTimeMillis()) }
        if (id == null) {
            reply(socket, 400, "Bad Request", "Invalid Steam response. Return to the launcher and retry.")
            throw SignInException(Failure.INVALID_RESPONSE)
        }
        // The random return path and this one-shot listener bind a signed assertion to one attempt.
        listener.close()
        try {
            verifyWithSteam(fields, operation)
        } catch (e: IOException) {
            reply(socket, 403, "Forbidden", "Steam could not verify this sign-in. Return to the launcher and retry.")
            throw e
        }
        operation.checkActive()
        reply(socket, 200, "OK", "Steam sign-in verified. Return to the launcher to continue.")
        return Profile(id, "", null)
    }

    private fun readCallback(socket: Socket, host: String, path: String, operation: Operation): String? {
        if (!socket.inetAddress.isLoopbackAddress) return null
        val deadline = minOf(SystemClock.elapsedRealtime() + 3000, operation.deadline)
        socket.soTimeout = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1).toInt()
        val input = socket.getInputStream().buffered()
        val request = httpLine(input, maxClaimBytes + 128, deadline)?.split(' ') ?: return null
        if (request.size != 3 || request[0] != "GET" || request[2] !in setOf("HTTP/1.0", "HTTP/1.1")) return null
        val target = request[1]
        val receivedPath = target.substringBefore('?')
        if (!MessageDigest.isEqual(receivedPath.toByteArray(Charsets.US_ASCII), path.toByteArray(Charsets.US_ASCII))) return null
        val query = target.substringAfter('?', "")
        if (query.isEmpty() || query.length > maxClaimBytes || '#' in query) return null
        var totalHeaderBytes = 0
        var hostHeader: String? = null
        repeat(40) {
            val line = httpLine(input, 4096, deadline) ?: return null
            totalHeaderBytes += line.length + 2
            if (totalHeaderBytes > 8192) return null
            if (line.isEmpty()) return query.takeIf { hostHeader == host }
            val colon = line.indexOf(':')
            if (colon <= 0 || !headerName.matches(line.substring(0, colon))) return null
            if (line.substring(0, colon).equals("Host", ignoreCase = true)) {
                if (hostHeader != null) return null
                hostHeader = line.substring(colon + 1).trim()
            }
        }
        return null
    }

    private fun httpLine(input: InputStream, limit: Int, deadline: Long): String? {
        val line = StringBuilder()
        while (line.length <= limit && SystemClock.elapsedRealtime() < deadline) {
            when (val c = input.read()) {
                '\r'.code -> return if (input.read() == '\n'.code) line.toString() else null
                '\t'.code, in 32..126 -> line.append(c.toChar())
                else -> return null
            }
        }
        return null
    }

    private fun reply(socket: Socket, status: Int, reason: String, message: String) {
        val body = "<!doctype html><html lang=\"en\"><meta charset=\"utf-8\"><title>Steam sign-in</title><p>$message</p></html>"
        val response = "HTTP/1.1 $status $reason\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.length}\r\nConnection: close\r\nCache-Control: no-store\r\n" +
            "Referrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n" +
            "Content-Security-Policy: default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'\r\n\r\n$body"
        try { socket.getOutputStream().write(response.toByteArray(Charsets.US_ASCII)) } catch (_: IOException) { }
    }

    private fun parseForm(query: String): Map<String, String>? {
        if (query.isEmpty() || query.length > maxClaimBytes) return null
        val fields = mutableMapOf<String, String>()
        for (pair in query.split('&', limit = 25)) {
            val split = pair.indexOf('=')
            if (split <= 0 || fields.size == 24) return null
            val key = decodeForm(pair.substring(0, split)) ?: return null
            val value = decodeForm(pair.substring(split + 1)) ?: return null
            if (!key.startsWith("openid.") || !signedFieldPattern.matches(key.removePrefix("openid.")) ||
                fields.put(key, value) != null) return null
        }
        return fields
    }

    private fun decodeForm(value: String): String? = try {
        URLDecoder.decode(value, "UTF-8").takeIf { text -> text.all { it in ' '..'~' } }
    } catch (_: IllegalArgumentException) { null }

    private fun encodeForm(fields: Map<String, String>): String = fields.entries.joinToString("&") {
        "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
    }

    private fun validatedClaim(fields: Map<String, String>, returnTo: String, nowMs: Long): String? {
        if (fields["openid.ns"] != namespace || fields["openid.mode"] != "id_res" ||
            fields["openid.op_endpoint"] != endpoint || fields["openid.return_to"] != returnTo ||
            fields["openid.sig"].isNullOrEmpty() || fields["openid.assoc_handle"].isNullOrEmpty()) return null
        val signed = fields["openid.signed"]?.split(',') ?: return null
        if (signed.size != signed.toSet().size || !signed.containsAll(requiredSignedFields) ||
            signed.any { !signedFieldPattern.matches(it) || "openid.$it" !in fields }) return null
        val identity = fields["openid.claimed_id"] ?: return null
        if (fields["openid.identity"] != identity) return null
        val id = identityPattern.matchEntire(identity)?.groupValues?.get(1) ?: return null
        if (!validSteamId(id)) return null
        val nonce = fields["openid.response_nonce"] ?: return null
        if (nonce.length !in 20..255 || !nonceTimePattern.matches(nonce.substring(0, 20))) return null
        val nonceTime = try { Instant.parse(nonce.substring(0, 20)).toEpochMilli() } catch (_: DateTimeParseException) { return null }
        return id.takeIf { abs(nowMs - nonceTime) < signInLifetimeMs }
    }

    private fun validSteamId(id: String): Boolean = steamIdPattern.matches(id) &&
        (id.toLong() - steamIdBase) in 1..0xFFFF_FFFFL

    private fun verifyWithSteam(fields: Map<String, String>, operation: Operation) {
        val body = encodeForm(fields + ("openid.mode" to "check_authentication")).toByteArray(Charsets.US_ASCII)
        val response = httpsRequest(endpoint, "text/plain", maxClaimBytes, 8000, operation, body)
        if (!validVerificationResponse(response)) throw SignInException(Failure.INVALID_RESPONSE)
    }

    private fun validVerificationResponse(response: ByteArray): Boolean {
        val values = mutableMapOf<String, String>()
        for (line in response.toString(Charsets.UTF_8).removePrefix("\uFEFF").trimEnd('\r', '\n').lineSequence()) {
            val colon = line.indexOf(':')
            if (colon <= 0 || values.put(line.substring(0, colon), line.substring(colon + 1)) != null) return false
        }
        return values["ns"] == namespace && values["is_valid"] == "true"
    }

    private fun httpsRequest(url: String, accept: String, limit: Int, timeout: Int,
                             operation: Operation, form: ByteArray? = null): ByteArray {
        operation.checkActive()
        val deadline = minOf(operation.deadline, SystemClock.elapsedRealtime() + timeout)
        val connection = URL(url).openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1).toInt()
            connection.readTimeout = connection.connectTimeout
            connection.useCaches = false
            connection.setRequestProperty("Accept", accept)
            if (form != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                connection.setFixedLengthStreamingMode(form.size)
                connection.outputStream.use { it.write(form) }
            }
            if (connection.responseCode != 200 || connection.contentLengthLong > limit ||
                (accept == "image/jpeg" && !connection.contentType.orEmpty().substringBefore(';').equals(accept, true))) {
                throw SignInException(Failure.NETWORK)
            }
            val output = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            connection.inputStream.use { input ->
                while (SystemClock.elapsedRealtime() < deadline) {
                    operation.checkActive()
                    val count = input.read(chunk, 0, minOf(chunk.size, limit - output.size() + 1))
                    if (count < 0) return output.toByteArray()
                    if (count + output.size() > limit) break
                    output.write(chunk, 0, count)
                }
            }
            throw SignInException(Failure.NETWORK)
        } finally {
            connection.disconnect()
        }
    }

    private fun publicProfile(id: String, operation: Operation, previous: Profile? = null): Profile? {
        val details = try {
            val xml = httpsRequest("https://steamcommunity.com/profiles/$id/?xml=1", "text/xml, application/xml",
                maxProfileBytes, 4000, operation).toString(Charsets.UTF_8).removePrefix("\uFEFF")
            parsePublicProfile(xml, id) ?: return null
        } catch (_: IOException) {
            return null
        } catch (_: XmlPullParserException) {
            return null
        }
        val url = details["avatarFull"]?.takeIf { avatar ->
            avatar.length <= 200 && avatarOrigins.any { origin -> avatar.startsWith(origin) && avatarPath.matches(avatar.removePrefix(origin)) }
        }
        val avatar = if (url == null) null else try {
            httpsRequest(url, "image/jpeg", maxAvatarBytes, 5000, operation).takeIf(::validJpeg)
        } catch (_: IOException) { null }
        return Profile(id, normalizeName(details["steamID"].orEmpty()).ifEmpty { previous?.displayName.orEmpty() },
            avatar ?: previous?.avatarJpeg)
    }

    private fun parsePublicProfile(xml: String, id: String): Map<String, String>? {
        if ("<!DOCTYPE" in xml || "<!ENTITY" in xml) return null
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))
        if (parser.nextTag() != XmlPullParser.START_TAG || parser.name != "profile") return null
        val fields = mutableMapOf<String, String>()
        val permitted = setOf("steamID64", "steamID", "avatarFull")
        var tag = parser.next()
        while (tag != XmlPullParser.END_DOCUMENT) {
            if (tag == XmlPullParser.END_TAG && parser.depth == 1) {
                return fields.takeIf { it["steamID64"] == id }
            }
            if (tag == XmlPullParser.START_TAG && parser.depth == 2 && parser.name in permitted) {
                val name = parser.name
                if (fields.put(name, parser.nextText()) != null) return null
            }
            tag = parser.next()
        }
        return null
    }

    private fun normalizeName(name: String): String = buildString {
        name.codePoints().filter { !Character.isISOControl(it) && it != 0x2028 && it != 0x2029 }
            .limit(128).forEach { appendCodePoint(it) }
    }.trim()

    private fun validJpeg(bytes: ByteArray): Boolean {
        if (bytes.size !in 5..maxAvatarBytes || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte() ||
            bytes[2] != 0xFF.toByte() || bytes[bytes.lastIndex - 1] != 0xFF.toByte() || bytes.last() != 0xD9.toByte()) return false
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
        return info.outWidth in 1..256 && info.outHeight in 1..256 && info.outMimeType == "image/jpeg"
    }

    private fun cache(context: Context) = AtomicFile(File(context.noBackupFilesDir, "steam_browser_profile.bin"))

    private fun readProfile(context: Context): Profile? {
        try {
            return DataInputStream(cache(context).openRead().buffered()).use { input ->
                if (input.readInt() != cacheVersion) return null
                val id = input.readUTF()
                if (!validSteamId(id)) return null
                val name = input.readUTF()
                if (name != normalizeName(name)) return null
                val size = input.readInt()
                if (size !in 0..maxAvatarBytes) return null
                val avatar = if (size == 0) null else ByteArray(size).also(input::readFully)
                if (input.read() != -1) return null
                Profile(id, name, avatar?.takeIf(::validJpeg))
            }
        } catch (_: IOException) {
            return null
        }
    }

    private fun writeProfile(context: Context, profile: Profile) {
        val file = cache(context)
        val stream = file.startWrite()
        try {
            val output = DataOutputStream(stream)
            output.writeInt(cacheVersion)
            output.writeUTF(profile.steamId)
            output.writeUTF(profile.displayName)
            val avatar = profile.avatarJpeg
            output.writeInt(avatar?.size ?: 0)
            if (avatar != null) output.write(avatar)
            output.flush()
            file.finishWrite(stream)
        } catch (e: IOException) {
            file.failWrite(stream)
            throw e
        }
    }
}
