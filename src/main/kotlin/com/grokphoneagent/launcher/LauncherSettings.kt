package com.grokphoneagent.launcher

import java.io.File

/**
 * Step 7.1 folder-card opacity setting, saved in shared storage
 * (Download/saarthi-launcher-settings.json) so it survives
 * uninstall/reinstall. App-private storage is never the only copy.
 * Default: Solid (readable over any wallpaper).
 */
enum class CardOpacity(val label: String, val alpha: Int) {
    SOLID("Solid", 235),       // #1C1C1E at 92% opacity
    MEDIUM("Medium", 170),
    TRANSPARENT("Transparent", 90);

    fun next(): CardOpacity = when (this) {
        SOLID -> MEDIUM
        MEDIUM -> TRANSPARENT
        TRANSPARENT -> SOLID
    }

    companion object {
        fun fromName(name: String?): CardOpacity =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: SOLID
    }
}

class LauncherSettingsStore(private val file: File) {

    fun loadOpacity(): CardOpacity {
        val text = try {
            if (file.isFile) file.readText() else return CardOpacity.SOLID
        } catch (e: Exception) {
            return CardOpacity.SOLID
        }
        val match = Regex("\"cardOpacity\"\\s*:\\s*\"([A-Za-z]+)\"")
            .find(text)
        return CardOpacity.fromName(match?.groupValues?.getOrNull(1))
    }

    fun saveOpacity(opacity: CardOpacity): Boolean {
        return try {
            file.parentFile?.mkdirs()
            file.writeText(
                "{\"version\":1,\"cardOpacity\":\"${opacity.name}\"}\n"
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        const val FILE_NAME = "saarthi-launcher-settings.json"
    }
}
