package com.zyrox.vortexvpn.data

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class ProfileStore(context: Context) {
    private val appCtx = context.applicationContext
    private val dataDir = File(appCtx.filesDir, "vortex_data").apply { mkdirs() }
    private val profilesFile = File(dataDir, "profiles.json")
    private val settingsFile = File(dataDir, "settings.json")
    private val speedTestsFile = File(dataDir, "speedtests.json")

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    @Synchronized
    fun loadProfiles(): List<VpnProfile> {
        if (!profilesFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<VpnProfile>>(profilesFile.readText())
        }.getOrElse { emptyList() }
    }

    @Synchronized
    fun saveProfiles(list: List<VpnProfile>) {
        writeAtomic(profilesFile, json.encodeToString(list))
    }

    @Synchronized
    fun loadSettings(): AppSettings {
        if (!settingsFile.exists()) return AppSettings()
        return runCatching {
            val loaded = json.decodeFromString<AppSettings>(settingsFile.readText())
            if (loaded.mtu == 1400 || loaded.mtu == 1500 || loaded.mtu == 8500) {
                val upgraded = loaded.copy(mtu = 4096)
                saveSettings(upgraded)
                upgraded
            } else {
                loaded
            }
        }.getOrElse { AppSettings() }
    }

    @Synchronized
    fun saveSettings(settings: AppSettings) {
        writeAtomic(settingsFile, json.encodeToString(settings))
    }

    @Synchronized
    fun loadSpeedTests(): List<SpeedTestResult> {
        if (!speedTestsFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<SpeedTestResult>>(speedTestsFile.readText())
        }.getOrElse { emptyList() }
    }

    @Synchronized
    fun saveSpeedTests(list: List<SpeedTestResult>) {
        writeAtomic(speedTestsFile, json.encodeToString(list.take(25)))
    }

    private fun writeAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
