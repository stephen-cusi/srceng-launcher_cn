package com.valvesoftware

import android.content.SharedPreferences
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import java.io.File
import java.io.IOException
import kotlin.math.abs

internal object DxvkSettings {
    private const val PREF_ENVIRONMENT = "dxvk_environment"
    const val PREF_USE_CONFIG = "dxvk_use_config"
    const val HUD = "DXVK_HUD"
    const val LOG_LEVEL = "DXVK_LOG_LEVEL"
    private const val CONFIG_FILE = "DXVK_CONFIG_FILE"
    private const val FRAME_RATE = "DXVK_FRAME_RATE"
    private const val STATE_CACHE = "DXVK_STATE_CACHE"
    private const val FILTER_DEVICE_NAME = "DXVK_FILTER_DEVICE_NAME"
    private const val FORCE_WINDOWED = "DXVK_FORCE_WINDOWED"

    val exampleNames = listOf(HUD, LOG_LEVEL, FRAME_RATE, STATE_CACHE, FILTER_DEVICE_NAME)
    private const val MAX_ENV_LENGTH = 8192
    private const val MAX_VARIABLES = 32
    private val variableName = Regex("DXVK_[A-Z0-9_]{1,59}")
    private val logLevels = setOf("trace", "debug", "info", "warn", "error", "none")
    private val hudTokenName = Regex("[a-z0-9_]+")
    private val decimal = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")

    private val appliedNames = mutableSetOf<String>()

    data class Environment(
        val values: Map<String, String> = emptyMap(),
        val invalidLine: Int? = null,
        val exceedsLimits: Boolean = false,
    )

    fun getEnvironment(preferences: SharedPreferences): String =
        preferences.getString(PREF_ENVIRONMENT, "").orEmpty()

    fun saveEnvironment(preferences: SharedPreferences, values: Map<String, String>) {
        preferences.edit().putString(PREF_ENVIRONMENT, values.entries.joinToString("\n") {
            "${it.key}=${it.value}"
        }).apply()
    }

    fun parseEnvironment(text: String): Environment {
        if (text.length > MAX_ENV_LENGTH) return Environment(exceedsLimits = true)
        val values = linkedMapOf<String, String>()
        for ((index, raw) in text.lineSequence().withIndex()) {
            if (raw.isBlank()) continue

            val separator = raw.indexOf('=')
            if (separator < 0) return Environment(invalidLine = index + 1)
            val name = raw.substring(0, separator).trim()
            val value = raw.substring(separator + 1).trim()
            if (name in values || !isValid(name, value)) return Environment(invalidLine = index + 1)
            if (values.size == MAX_VARIABLES) return Environment(exceedsLimits = true)
            values[name] = if (name == HUD) value.split(',').joinToString(",") { it.trim() } else value
        }
        return Environment(values)
    }

    private fun isValid(name: String, value: String): Boolean {
        if (!variableName.matches(name) || name == CONFIG_FILE || value.isEmpty()) return false
        if (value.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) return false
        return when (name) {
            HUD -> value.split(',').all { isValidHudToken(it.trim()) }
            LOG_LEVEL -> value in logLevels
            FRAME_RATE -> parseDecimal(value)?.let { it <= 0.0 || it >= 1e-11 } == true
            STATE_CACHE, FORCE_WINDOWED -> value == "0" || value == "1"
            else -> true
        }
    }

    private fun isValidHudToken(token: String): Boolean {
        val name = token.substringBefore('=')
        if (!hudTokenName.matches(name)) return false
        if ('=' !in token) return true
        // DXVK 1.9 catches invalid_argument but not out_of_range when reading numeric HUD options.
        return parseDecimal(token.substringAfter('='))?.let {
            it == 0.0 || abs(it) in 1e-37..1e37
        } == true
    }

    private fun parseDecimal(value: String): Double? {
        if (!decimal.matches(value)) return null
        val number = value.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        if (number == 0.0 && value.takeWhile { it != 'e' && it != 'E' }.any { it in '1'..'9' }) return null
        return number
    }

    fun apply(preferences: SharedPreferences, gamePath: String, enabled: Boolean) {
        val values = if (enabled) {
            parseEnvironment(getEnvironment(preferences)).values + (CONFIG_FILE to configPath(preferences, gamePath))
        } else {
            emptyMap()
        }

        for (name in appliedNames - values.keys) {
            if (setVariable(name, null)) appliedNames.remove(name)
        }
        for ((name, value) in values) {
            if (setVariable(name, value)) appliedNames.add(name)
        }
    }

    private fun configPath(preferences: SharedPreferences, gamePath: String): String {
        // The pinned DXVK falls back to CWD for an empty path. /dev/null cannot be a directory.
        if (!preferences.getBoolean(PREF_USE_CONFIG, false)) return "/dev/null/dxvk.conf"

        val root = File(gamePath)
        val config = try {
            File(root.canonicalFile, "dxvk.conf")
        } catch (_: IOException) {
            File(root.absoluteFile, "dxvk.conf")
        }
        if (!config.isFile || !config.canRead()) {
            Log.w("SRCAPK", "DXVK configuration is not readable at ${config.path}")
        }
        return config.path
    }

    private fun setVariable(name: String, value: String?): Boolean =
        try {
            if (value == null) Os.unsetenv(name) else Os.setenv(name, value, true)
            true
        } catch (error: ErrnoException) {
            Log.w("SRCAPK", "Could not update $name", error)
            false
        }
}
