package com.jarvis.app

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Ações que o Jarvis pode executar no celular. O modelo escolhe qual chamar. */
class Tools(private val ctx: Context) {

    private fun tool(name: String, desc: String, props: JSONObject = JSONObject(), required: List<String> = emptyList()) =
        JSONObject()
            .put("name", name)
            .put("description", desc)
            .put(
                "input_schema",
                JSONObject()
                    .put("type", "object")
                    .put("properties", props)
                    .put("required", JSONArray(required))
            )

    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)
    private fun int(desc: String) = JSONObject().put("type", "integer").put("description", desc)
    private fun bool(desc: String) = JSONObject().put("type", "boolean").put("description", desc)

    fun definitions(): JSONArray = JSONArray()
        .put(tool("open_app", "Abre um aplicativo instalado pelo nome.", JSONObject().put("name", str("Nome do app, ex: WhatsApp")), listOf("name")))
        .put(tool("open_url", "Abre um endereço web no navegador.", JSONObject().put("url", str("URL completa")), listOf("url")))
        .put(tool("web_search", "Pesquisa na web pelo navegador.", JSONObject().put("query", str("Termo de busca")), listOf("query")))
        .put(tool("set_timer", "Cria um temporizador.", JSONObject().put("seconds", int("Duração em segundos")).put("label", str("Rótulo opcional")), listOf("seconds")))
        .put(tool("set_alarm", "Cria um alarme.", JSONObject().put("hour", int("Hora 0-23")).put("minute", int("Minuto 0-59")).put("label", str("Rótulo opcional")), listOf("hour", "minute")))
        .put(tool("dial_number", "Abre o discador com um número (não liga sozinho).", JSONObject().put("number", str("Número de telefone")), listOf("number")))
        .put(tool("navigate", "Abre o mapa/navegação para um destino.", JSONObject().put("destination", str("Endereço ou lugar")), listOf("destination")))
        .put(tool("flashlight", "Liga ou desliga a lanterna.", JSONObject().put("on", bool("true para ligar")), listOf("on")))
        .put(tool("get_battery", "Retorna o nível de bateria em porcentagem."))
        .put(tool("get_datetime", "Retorna data e hora atuais do aparelho."))

    fun run(name: String, input: JSONObject): String = try {
        when (name) {
            "open_app" -> openApp(input.getString("name"))
            "open_url" -> launch(Intent(Intent.ACTION_VIEW, Uri.parse(input.getString("url")))).let { "ok" }
            "web_search" -> launch(Intent(Intent.ACTION_WEB_SEARCH).putExtra("query", input.getString("query"))).let { "ok" }
            "set_timer" -> {
                launch(
                    Intent(AlarmClock.ACTION_SET_TIMER)
                        .putExtra(AlarmClock.EXTRA_LENGTH, input.getInt("seconds"))
                        .putExtra(AlarmClock.EXTRA_MESSAGE, input.optString("label"))
                        .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                ); "ok"
            }
            "set_alarm" -> {
                launch(
                    Intent(AlarmClock.ACTION_SET_ALARM)
                        .putExtra(AlarmClock.EXTRA_HOUR, input.getInt("hour"))
                        .putExtra(AlarmClock.EXTRA_MINUTES, input.getInt("minute"))
                        .putExtra(AlarmClock.EXTRA_MESSAGE, input.optString("label"))
                        .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                ); "ok"
            }
            "dial_number" -> launch(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + input.getString("number")))).let { "ok" }
            "navigate" -> launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(input.getString("destination"))))).let { "ok" }
            "flashlight" -> flashlight(input.getBoolean("on"))
            "get_battery" -> {
                val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                "${bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%"
            }
            "get_datetime" -> SimpleDateFormat("EEEE, dd/MM/yyyy HH:mm", Locale("pt", "BR")).format(Date())
            else -> "ferramenta desconhecida: $name"
        }
    } catch (e: Exception) {
        "erro: ${e.message}"
    }

    private fun launch(i: Intent) = ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    private fun openApp(query: String): String {
        val pm = ctx.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val match = pm.queryIntentActivities(main, 0)
            .firstOrNull { it.loadLabel(pm).toString().contains(query, ignoreCase = true) }
            ?: return "app não encontrado: $query"
        val intent = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            ?: return "não foi possível abrir: $query"
        launch(intent)
        return "aberto: ${match.loadLabel(pm)}"
    }

    private fun flashlight(on: Boolean): String {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it)
            .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            ?: return "sem lanterna"
        cm.setTorchMode(id, on)
        return if (on) "lanterna ligada" else "lanterna desligada"
    }
}
