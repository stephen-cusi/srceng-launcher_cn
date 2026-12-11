package me.nillerusr

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest

internal object SteamProfileMirror {
    private const val PROFILE_NAME = "hl2sb_steam_profile.vdf"
    private const val MAX_MIRROR_BYTES = 2 * 1024 * 1024
    private val avatarName = Regex("hl2sb_steam_avatar_[0-9]{17}\\.jpg")
    private val accountId = Regex("[0-9]{17}")

    @Synchronized
    fun export(context: Context, mod: File, profile: SteamBrowserSignIn.Profile) {
        if (!accountId.matches(profile.steamId)) return
        try {
            val cfg = File(mod.canonicalFile, "cfg")
            if (cfg.canonicalFile != cfg) return
            if ((!cfg.isDirectory && !cfg.mkdir()) || !cfg.isDirectory) return
            val records = records(context) ?: return
            val identity = File(cfg, PROFILE_NAME)
            if (!canWrite(records, identity)) return

            val avatar = File(cfg, "hl2sb_steam_avatar_${profile.steamId}.jpg")
            val bytes = profile.avatarJpeg
            val hasAvatar = bytes != null && bytes.size <= MAX_MIRROR_BYTES &&
                writeOwned(records, avatar, bytes)
            val name = profile.displayName
            val vdf = buildString {
                append("\"SteamBrowserProfile\"\n{\n")
                append("\"steamid64\" \"${profile.steamId}\"\n")
                if (name.isNotEmpty() && name.toByteArray().size <= 512 &&
                    name.none { it.code < 32 || it.code == 127 }) {
                    val escaped = name.replace("\\", "\\\\").replace("\"", "\\\"")
                    append("\"personaname\" \"$escaped\"\n")
                }
                if (hasAvatar) append("\"avatar\" \"${avatar.name}\"\n")
                append("}\n")
            }.toByteArray()
            if (writeOwned(records, identity, vdf)) {
                for (path in records.all.keys) {
                    val old = File(path)
                    if (old.parentFile == cfg && avatarName.matches(old.name) && (!hasAvatar || old != avatar)) {
                        removeOwned(records, old)
                    }
                }
            }
        } catch (error: IOException) {
            Log.w("SRCAPK", "Could not export the Steam display profile", error)
        } catch (error: SecurityException) {
            Log.w("SRCAPK", "Could not access the Steam display profile", error)
        }
    }

    @Synchronized
    fun clear(context: Context) {
        val records = records(context) ?: return
        for (path in records.all.keys.sortedBy { File(it).name != PROFILE_NAME }) {
            try {
                removeOwned(records, File(path))
            } catch (error: IOException) {
                Log.w("SRCAPK", "Could not remove a managed Steam display file", error)
            } catch (error: SecurityException) {
                Log.w("SRCAPK", "Could not access a managed Steam display file", error)
            }
        }
    }

    private fun records(context: Context): SharedPreferences? {
        val preferences = context.getSharedPreferences("steam_profile_mirrors", Context.MODE_PRIVATE)
        val marker = File(context.noBackupFilesDir, "steam-profile-mirrors")
        try {
            // A restored ledger must not claim files on a different installation.
            if (!marker.exists()) {
                if (!preferences.edit().clear().commit()) return null
                if (!marker.createNewFile()) return null
            }
            return preferences
        } catch (error: IOException) {
            Log.w("SRCAPK", "Could not open Steam profile ownership records", error)
            return null
        }
    }

    private fun canWrite(records: SharedPreferences, file: File): Boolean {
        if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) return true
        val owned = records.getStringSet(file.path, emptySet()).orEmpty()
        return owned.isNotEmpty() && digest(file) in owned
    }

    private fun writeOwned(records: SharedPreferences, file: File, bytes: ByteArray): Boolean {
        if (!canWrite(records, file)) return false
        val hash = digest(bytes)
        if (digest(file) == hash) return true
        val directory = requireNotNull(file.parentFile)
        val temp = File.createTempFile(".steam-profile-", ".tmp", directory)
        try {
            FileOutputStream(temp).use {
                it.write(bytes)
                it.fd.sync()
            }
            if (!canWrite(records, file)) return false
            // Record both complete versions before replacing the file so either is
            // recognized as ours after an interruption.
            val currentHash = digest(file)
            if (currentHash != null && currentHash !in records.getStringSet(file.path, emptySet()).orEmpty()) return false
            if (!records.edit().putStringSet(file.path, setOfNotNull(currentHash, hash)).commit()) return false
            Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            records.edit().putStringSet(file.path, setOf(hash)).commit()
            return true
        } finally {
            temp.delete()
        }
    }

    private fun removeOwned(records: SharedPreferences, file: File) {
        val parent = file.parentFile ?: return
        if (!parent.isDirectory || parent.canonicalFile != parent) return
        if (file.name != PROFILE_NAME && !avatarName.matches(file.name)) return
        if (Files.exists(file.toPath(), NOFOLLOW_LINKS)) {
            val hashes = records.getStringSet(file.path, emptySet()).orEmpty()
            if (digest(file) in hashes) Files.deleteIfExists(file.toPath())
        }
        records.edit().remove(file.path).commit()
    }

    private fun digest(file: File): String? =
        if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() <= MAX_MIRROR_BYTES) {
            file.inputStream().use { stream ->
                val buffer = ByteArray(8192)
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_MIRROR_BYTES) return null
                    digest.update(buffer, 0, count)
                }
                digest.digest().toHex()
            }
        } else {
            null
        }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
