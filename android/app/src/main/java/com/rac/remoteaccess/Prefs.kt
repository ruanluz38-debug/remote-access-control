package com.rac.remoteaccess

import android.content.Context
import android.os.Build

const val DEFAULT_SERVER = "wss://rac-sinalizacao.onrender.com"

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("rac", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp.getString("url", null) ?: DEFAULT_SERVER
        set(v) = sp.edit().putString("url", v.trim()).apply()

    var name: String
        get() = sp.getString("name", null) ?: "${Build.MANUFACTURER} ${Build.MODEL}"
        set(v) = sp.edit().putString("name", v.trim()).apply()

    var deviceId: String?
        get() = sp.getString("id", null)
        set(v) = sp.edit().putString("id", v).apply()

    var token: String?
        get() = sp.getString("token", null)
        set(v) = sp.edit().putString("token", v).apply()

    fun clearCreds() = sp.edit().remove("id").remove("token").apply()
}
