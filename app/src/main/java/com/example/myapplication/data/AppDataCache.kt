package com.example.myapplication.data

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Last good /app-data response, kept on disk so the home screen can show
 * categories and ads at once (and offline) while the fresh copy loads.
 */
class AppDataCache(context: Context) {
    private val file = File(context.filesDir, "app_data_cache.json")

    fun read(): JSONObject? = try {
        if (file.exists()) JSONObject(file.readText()) else null
    } catch (_: Exception) {
        null
    }

    fun write(data: JSONObject) {
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(data.toString())
            tmp.renameTo(file)
        } catch (_: Exception) {
            // A failed cache write only means the next start waits for the network.
        }
    }
}
