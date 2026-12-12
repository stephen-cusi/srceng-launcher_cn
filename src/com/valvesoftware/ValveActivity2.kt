package com.valvesoftware

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Resources
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.Locale
import me.nillerusr.ExtractAssets
import me.nillerusr.LauncherActivity
import me.nillerusr.md3.Md3Theme

class ValveActivity2 {
    companion object {
        @JvmField
        var mPref: SharedPreferences? = null

        const val PREF_SKIP_INTRO = "skip_intro_video"
        const val PREF_NO_BACKGROUND_LEVEL = "no_background_level"
        const val PREF_RENDER_BACKEND = "render_backend"
        const val RENDER_BACKEND_TOGLES = "togles"
        const val RENDER_BACKEND_DXVK = "dxvk"

        fun hasDxvkLibraries(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
            val libraryDirectory = File(context.applicationInfo.nativeLibraryDir)
            return File(libraryDirectory, "libshaderapidx9_vk.so").isFile &&
                File(libraryDirectory, "libdxvk_d3d9.so").isFile
        }

        fun getRenderBackend(preferences: SharedPreferences): String =
            if (preferences.getString(PREF_RENDER_BACKEND, null) == RENDER_BACKEND_DXVK) {
                RENDER_BACKEND_DXVK
            } else {
                RENDER_BACKEND_TOGLES
            }

        @JvmStatic
        external fun setArgs(args: String)

        @JvmStatic
        external fun setenv(name: String, value: String, overwrite: Int): Int

        @JvmStatic
        private external fun nativeOnActivityResult(
            activity: Activity,
            requestCode: Int,
            resultCode: Int,
            intent: Intent
        )

        @JvmStatic
        fun findGameinfo(path: String): Int {
            val directory = File(path)
            if (!directory.isDirectory) return 0

            var hasPlatform = false
            var hasGameinfo = false
            directory.listFiles()?.forEach { file ->
                if (file.isDirectory) {
                    hasGameinfo = hasGameinfo || file.listFiles()?.any {
                        it.name.lowercase(Locale.ROOT) == "gameinfo.txt"
                    } == true
                }
                if (file.name.lowercase(Locale.ROOT) == "platform") hasPlatform = true
            }

            if (!hasGameinfo) return 0
            return if (hasPlatform) 1 else -1
        }

        @JvmStatic
        fun isModGameinfoExists(path: String): Boolean {
            val directory = File(path)
            if (!directory.isDirectory) return false
            return directory.listFiles()?.any {
                it.isFile && it.name.lowercase(Locale.ROOT) == "gameinfo.txt"
            } == true
        }

        @JvmStatic
        fun preInit(context: Context, intent: Intent): Int {
            val preferences = context.getSharedPreferences("mod", 0)
            mPref = preferences
            val gamePath = preferences.getString(
                "gamepath",
                LauncherActivity.defaultGameRoot()
            ) ?: LauncherActivity.defaultGameRoot()
            val gameDirectory = intent.getStringExtra("gamedir").orEmpty().ifEmpty { LauncherActivity.DEFAULT_GAME }

            val gameinfo = findGameinfo(gamePath)
            if (gameinfo == 0 || !isModGameinfoExists("$gamePath/$gameDirectory")) return 0
            return if (gameinfo == -1) -1 else 1
        }

        private fun getSystemGameLocale(context: Context): Locale {
            val locales = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.getSystemService(LocaleManager::class.java)?.systemLocales
            } else {
                null
            }
            val systemLocales = locales?.takeUnless { it.isEmpty }
                ?: Resources.getSystem().configuration.locales
            val locale = systemLocales[0]
            return locale?.takeIf { it.language.isNotEmpty() } ?: Locale.ENGLISH
        }

        private fun sourceLanguageForLocale(locale: Locale): String = when (locale.language) {
            "zh" -> when {
                locale.script == "Hant" -> "tchinese"
                locale.script == "Hans" -> "schinese"
                locale.country in setOf("TW", "HK", "MO") -> "tchinese"
                else -> "schinese"
            }
            "bg" -> "bulgarian"
            "cs" -> "czech"
            "da" -> "danish"
            "de" -> "german"
            "el" -> "greek"
            "es" -> if (locale.country in setOf(
                    "419", "AR", "BO", "CL", "CO", "CR", "CU", "DO", "EC", "GT", "HN",
                    "MX", "NI", "PA", "PE", "PR", "PY", "SV", "US", "UY", "VE"
                )) "latam" else "spanish"
            "fi" -> "finnish"
            "fr" -> "french"
            "hu" -> "hungarian"
            "it" -> "italian"
            "ja" -> "japanese"
            "ko" -> "korean"
            "nl" -> "dutch"
            "nb", "nn", "no" -> "norwegian"
            "pl" -> "polish"
            "pt" -> if (locale.country == "BR") "brazilian" else "portuguese"
            "ro" -> "romanian"
            "ru" -> "russian"
            "sv" -> "swedish"
            "th" -> "thai"
            "tr" -> "turkish"
            "uk" -> "ukrainian"
            else -> "english"
        }

        private fun withGameLanguage(arguments: String, preference: String, locale: Locale): String {
            // Split args like LauncherMainAndroid, preserving quoted text as a single token.
            for (match in Regex("""(?:[^ \t"]|"[^"]*")+""").findAll(arguments)) {
                val token = match.value.replace("\"", "")
                if (token.equals("-language", ignoreCase = true)) return arguments
                if (token.startsWith("-language=", ignoreCase = true)) {
                    val value = token.substringAfter('=')
                    if (value.matches(Regex("[A-Za-z_]+"))) {
                        // Source expects the value in the next command-line token.
                        return arguments.replaceRange(match.range, "-language $value")
                    }
                }
            }
            val language = preference.takeIf { it in Md3Theme.GAME_LANG_VALUES && it.isNotEmpty() }
                ?: sourceLanguageForLocale(locale)
            return "$arguments -language $language"
        }

        private fun configureDxvk(context: Context, gamePath: String) {
            val selectedRoot = File(gamePath)
            val resourceRoot = try {
                selectedRoot.canonicalFile
            } catch (error: IOException) {
                Log.w("SRCAPK", "Could not resolve game root ${selectedRoot.path}", error)
                selectedRoot.absoluteFile
            }
            val config = File(resourceRoot, "dxvk.conf")
            if (!config.exists()) {
                try {
                    val defaults = context.assets.open(config.name).use { it.readBytes() }
                    Files.write(config.toPath(), defaults, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                } catch (_: FileAlreadyExistsException) {
                    // Another launch created the config after the existence check.
                } catch (error: IOException) {
                    Log.w("SRCAPK", "Could not create DXVK settings at ${config.path}", error)
                }
            } else if (!config.isFile || !config.canRead()) {
                Log.w("SRCAPK", "DXVK settings are not readable at ${config.path}")
            }
            setenv("DXVK_CONFIG_FILE", config.path, 1)
        }

        @JvmStatic
        fun initNatives(context: Context, intent: Intent) {
            val preferences = context.getSharedPreferences("mod", 0)
            mPref = preferences
            val applicationInfo = context.applicationInfo
            val gamePath = preferences.getString(
                "gamepath",
                LauncherActivity.defaultGameRoot()
            ) ?: LauncherActivity.defaultGameRoot()
            val gameDirectory = intent.getStringExtra("gamedir").orEmpty().ifEmpty { LauncherActivity.DEFAULT_GAME }
            val gameLibraryDirectory = intent.getStringExtra("gamelibdir")
            val customVpk = intent.getStringExtra("vpk")
            var arguments = intent.getStringExtra("argv").orEmpty()
            Log.v("SRCAPK", "argv=$arguments")

            if (arguments.isEmpty()) {
                arguments = preferences.getString("argv", "") ?: ""
            }
            arguments = "-game $gameDirectory $arguments"

            arguments = arguments.replace(Regex("(?i)(^|\\s)-nobackgroundlevel(?:\\s|$)"), "$1").trim()
            if (preferences.getBoolean(PREF_NO_BACKGROUND_LEVEL, true)) {
                arguments += " -nobackgroundlevel"
            }

            val systemLocale = getSystemGameLocale(context)
            arguments = withGameLanguage(arguments, Md3Theme.getGameLang(context), systemLocale)

            if (preferences.getBoolean(PREF_SKIP_INTRO, true)) {
                arguments = arguments.replace(Regex("(?i)(^|\\s)-novid(?:\\s|$)"), "$1").trim()
                arguments += " -novid"
            }

            val resolution = Md3Theme.getResolvedResolution(context)
            if (resolution.size >= 2) {
                val width = resolution[0]
                val height = resolution[1]
                if (width in 320..8192 && height in 240..8192) {
                    // Default mode preserves explicit launch arguments or lets SDL pick the display size.
                    arguments = arguments
                        .replace(Regex("(?i)(^|\\s)-(?:w|width|h|height)(?:\\s+|=)\\S+"), "$1")
                        .trim()
                    arguments += " -w $width -h $height"
                }
            }

            if (!gameLibraryDirectory.isNullOrEmpty()) setenv("APP_MOD_LIB", gameLibraryDirectory, 1)

            ExtractAssets.extractAssets(context)
            var vpks = context.filesDir.path + "/" + ExtractAssets.VPK_NAME
            if (!customVpk.isNullOrEmpty()) vpks = "$customVpk,$vpks"
            Log.v("SRCAPK", "vpks=$vpks")

            setenv("EXTRAS_VPK_PATH", vpks, 1)
            setenv("LANG", systemLocale.toString(), 1)
            setenv("SRCENG_SYSTEM_LOCALE", systemLocale.toLanguageTag(), 1)
            setenv("APP_DATA_PATH", applicationInfo.dataDir, 1)
            setenv("APP_LIB_PATH", applicationInfo.nativeLibraryDir, 1)
            val renderBackend = if (hasDxvkLibraries(context)) getRenderBackend(preferences) else RENDER_BACKEND_TOGLES
            setenv("SRCENG_RENDER_BACKEND", renderBackend, 1)
            // LauncherMainAndroid chdirs to the same root checked in preInit.
            setenv("VALVE_GAME_PATH", gamePath, 1)
            Log.i("SRCAPK", "Game root=$gamePath, module=$gameDirectory, renderer=$renderBackend")
            if (renderBackend == RENDER_BACKEND_DXVK) configureDxvk(context, gamePath)

            Log.v("SRCAPK", "argv=$arguments")
            setArgs(arguments)
        }
    }
}
