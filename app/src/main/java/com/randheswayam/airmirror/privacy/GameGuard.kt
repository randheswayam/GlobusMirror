// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.privacy

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/**
 * Games-only privacy.
 *
 * GlobusMirror is made for games. When anything else comes to the front (home screen, chats,
 * a banking app, the notification shade), the stream is paused: no picture and no sound from
 * that app leaves the phone, the PC shows a black "Paused for privacy" screen, and PC input is
 * ignored. The stream resumes as soon as a game is back in front.
 *
 * The foreground app comes from the GlobusMirror accessibility service (the same one that
 * replays PC touches). Games are detected from Android's "game" app category; the user can add
 * or remove any app by hand.
 */
object GameGuard {

    data class State(
        /** Games-only mode switched on by the user (opt-in so normal mirroring never blacks out unexpectedly). */
        val enabled: Boolean = false,
        /** The accessibility service is running, so the foreground app is known. */
        val detecting: Boolean = false,
        val foregroundPackage: String? = null,
        val foregroundLabel: String? = null,
        val foregroundIsGame: Boolean = false,
    ) {
        /** True when the stream must be blacked out. */
        val isPrivate: Boolean get() = enabled && detecting && !foregroundIsGame
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private const val PREFS = "airmirror_games"
    private const val KEY_OVERRIDES = "overrides" // JSON: package -> true (game) / false (not a game)
    private const val KEY_ENABLED = "games_only"

    // System windows that pop up over a game without leaving it: keep the current state.
    private val PASS_THROUGH_CLASSES = listOf("volume", "toast", "brightness")

    // OEM floating game-booster overlays (e.g. Vivo Ultra Game Mode, Samsung Game Booster,
    // OnePlus/OPPO Game Space) that appear on top of an active game without leaving it.
    private val GAME_BOOSTER_OVERLAYS = setOf(
        "com.vivo.gamemode",
        "com.vivo.gamewatch",
        "com.vivo.gamecube",
        "com.samsung.android.game.gametools",
        "com.oplus.games",
        "com.coloros.gamespaceui",
    )

    // Popular games (including BGMI!) that omit Android's optional CATEGORY_GAME manifest tag.
    private val KNOWN_GAME_PREFIXES = listOf(
        "com.pubg.",
        "com.krafton.",
        "com.tencent.ig",
        "com.dts.freefire",
        "com.activision.callofduty",
        "com.garena.game.",
        "com.mobile.legends",
        "com.miHoYo.",
        "com.HoYoverse.",
        "com.supercell.",
        "com.riotgames.",
        "com.roblox.",
        "com.epicgames.",
        "com.ea.game.",
        "com.gameloft.",
    )

    private val GAME_ENGINE_LIBS = listOf(
        "libUE4.so",
        "libUnreal.so",
        "libunity.so",
        "libcocos2dcpp.so",
        "libgodot_android.so",
    )

    fun init(context: Context) {
        val p = prefs(context)
        _state.update { it.copy(enabled = p.getBoolean(KEY_ENABLED, false)) }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        _state.update { it.copy(enabled = enabled) }
    }

    fun setDetecting(detecting: Boolean) {
        // While detection starts up the foreground app is unknown: treat it as "not a game"
        // (GlobusMirror itself is normally in front when streaming starts).
        _state.update {
            if (detecting) it.copy(detecting = true) else it.copy(detecting = false, foregroundPackage = null,
                foregroundLabel = null, foregroundIsGame = false)
        }
    }

    /** Called by the accessibility service for every TYPE_WINDOW_STATE_CHANGED event. */
    fun onWindowChanged(context: Context, packageName: String?, className: String?) {
        val pkg = packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        if (isPassThrough(context, pkg, className)) return
        val game = isGame(context, pkg)
        val cur = _state.value
        if (cur.foregroundPackage == pkg && cur.foregroundIsGame == game && cur.detecting) return
        _state.update {
            it.copy(
                detecting = true,
                foregroundPackage = pkg,
                foregroundLabel = labelOf(context, pkg),
                foregroundIsGame = game,
            )
        }
    }

    private fun isPassThrough(context: Context, pkg: String, className: String?): Boolean {
        // The on-screen keyboard opens inside the game.
        val ime = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        if (ime != null && ime.substringBefore('/') == pkg) return true
        if (_state.value.foregroundIsGame && pkg in GAME_BOOSTER_OVERLAYS) return true
        val cls = className?.lowercase().orEmpty()
        if (pkg == "com.android.systemui" && PASS_THROUGH_CLASSES.any { cls.contains(it) }) return true
        if (pkg == "android" && cls.contains("toast")) return true
        return false
    }

    /** User choice first, then Android's game category. GlobusMirror itself is never a game. */
    fun isGame(context: Context, pkg: String): Boolean {
        if (pkg == context.packageName) return false
        overrides(context)[pkg]?.let { return it }
        return isAutoDetectedGame(context, pkg)
    }

    @Suppress("DEPRECATION")
    fun isAutoDetectedGame(context: Context, pkg: String): Boolean {
        if (KNOWN_GAME_PREFIXES.any { pkg.startsWith(it, ignoreCase = true) }) return true
        val info = try {
            context.packageManager.getApplicationInfo(pkg, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && info.category == ApplicationInfo.CATEGORY_GAME) return true
        if ((info.flags and ApplicationInfo.FLAG_IS_GAME) != 0) return true
        // Detect Unreal Engine / Unity / Cocos / Godot games (like BGMI) even when CATEGORY_GAME is unset
        val libDir = info.nativeLibraryDir
        if (!libDir.isNullOrBlank()) {
            val dir = File(libDir)
            if (GAME_ENGINE_LIBS.any { File(dir, it).exists() }) return true
        }
        return false
    }

    fun setGame(context: Context, pkg: String, isGame: Boolean) {
        val map = overrides(context).toMutableMap()
        if (isGame == isAutoDetectedGame(context, pkg)) map.remove(pkg) else map[pkg] = isGame
        val json = JSONObject()
        map.forEach { (k, v) -> json.put(k, v) }
        prefs(context).edit().putString(KEY_OVERRIDES, json.toString()).apply()
        // Re-evaluate the app that is in front right now.
        val cur = _state.value
        if (cur.foregroundPackage == pkg) _state.update { it.copy(foregroundIsGame = isGame(context, pkg)) }
    }

    private fun overrides(context: Context): Map<String, Boolean> {
        val raw = prefs(context).getString(KEY_OVERRIDES, null) ?: return emptyMap()
        return runCatching {
            val o = JSONObject(raw)
            o.keys().asSequence().associateWith { o.getBoolean(it) }
        }.getOrDefault(emptyMap())
    }

    data class AppEntry(val packageName: String, val label: String, val isGame: Boolean, val autoDetected: Boolean)

    /** Installed apps with a launcher icon, games first. */
    fun listApps(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val pkgs = pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.packageName }
            .filter { it != context.packageName }
            .distinct()
        return pkgs.map { pkg ->
            AppEntry(
                packageName = pkg,
                label = labelOf(context, pkg) ?: pkg,
                isGame = isGame(context, pkg),
                autoDetected = isAutoDetectedGame(context, pkg),
            )
        }.sortedWith(compareByDescending<AppEntry> { it.isGame }.thenBy { it.label.lowercase() })
    }

    private fun labelOf(context: Context, pkg: String): String? = try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) {
        null
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
