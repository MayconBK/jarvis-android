package com.jarvis.app

import android.content.Context

/** Ajustes simples em SharedPreferences privado (sem criptografia). */
object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    fun get(c: Context, key: String, default: String = ""): String = p(c).getString(key, default) ?: default

    fun put(c: Context, key: String, value: String) = p(c).edit().putString(key, value).apply()
}
