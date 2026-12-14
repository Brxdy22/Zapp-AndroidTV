package com.brxdy22.zapp

import android.content.Context
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Device token in EncryptedSharedPreferences. If the Android keystore is broken (some TV firmwares), it falls
 * back to plain app-private prefs (still sandboxed, allowBackup=false) and logs an error, so the TV keeps working.
 */
class Store(ctx: Context) {
    private val p = try {
        val k = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            ctx, "zapp_secure", k,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    } catch (e: Exception) {
        Log.e("ZappStore", "encrypted prefs unavailable (${e.javaClass.simpleName}): token kept in plain app prefs", e)
        ctx.getSharedPreferences("zapp_secure_fallback", Context.MODE_PRIVATE)
    }

    var token: String?
        get() = try { p.getString("token", null) } catch (e: Exception) {
            Log.e("ZappStore", "token read failed: ${e.javaClass.simpleName}"); null
        }
        set(v) { p.edit().apply { if (v == null) remove("token") else putString("token", v) }.apply() }
}
