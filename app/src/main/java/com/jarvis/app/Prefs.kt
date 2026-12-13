package com.jarvis.app

import android.content.Context

/** Ajustes simples em SharedPreferences privado (sem criptografia). Chave e modelo ficam separados por provedor. */
object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    fun get(c: Context, key: String, default: String = ""): String = p(c).getString(key, default) ?: default

    fun put(c: Context, key: String, value: String) = p(c).edit().putString(key, value).apply()

    fun provider(c: Context): Provider = Provider.fromId(get(c, "provider", Provider.ANTHROPIC.id))

    fun setProvider(c: Context, provider: Provider) = put(c, "provider", provider.id)

    fun keyFor(c: Context, provider: Provider): String =
        get(c, "key_${provider.id}").ifEmpty { if (provider.isAnthropic) get(c, "key") else "" } // "key": versões antigas

    fun setKeyFor(c: Context, provider: Provider, key: String) = put(c, "key_${provider.id}", key)

    fun modelFor(c: Context, provider: Provider): String =
        get(c, "model_${provider.id}")
            .ifEmpty { if (provider.isAnthropic) get(c, "model") else "" }
            .ifEmpty { provider.fallbackModels.first() }

    fun setModelFor(c: Context, provider: Provider, model: String) = put(c, "model_${provider.id}", model)

    fun cachedModels(c: Context, provider: Provider): List<String> =
        get(c, "models_${provider.id}").split("\n").filter { it.isNotBlank() }.ifEmpty { provider.fallbackModels }

    fun setCachedModels(c: Context, provider: Provider, models: List<String>) =
        put(c, "models_${provider.id}", models.joinToString("\n"))
}
