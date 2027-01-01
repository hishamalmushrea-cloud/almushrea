package com.yugahashimoto.andcode.feature.selfdev

import android.content.Context
import com.almushrea.selfdev.agent.AiProvider
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.json.arr
import com.almushrea.selfdev.json.asObjectOrNull
import com.almushrea.selfdev.json.obj
import com.almushrea.selfdev.json.str
import java.net.HttpURLConnection
import java.net.URL

/**
 * Optional OpenAI-compatible provider, configured by the user in the Self-Dev Studio
 * (endpoint + API key + model stored in private preferences). Returns null whenever
 * it is not configured or the network fails, in which case the agent's offline local
 * planner takes over. Whatever it returns is re-parsed, re-checksummed and validated
 * by the engine before it can be installed — the provider has no privileged path.
 */
class HttpAiProvider(context: Context) : AiProvider {
    private val prefs = context.getSharedPreferences("selfdev_ai_provider", Context.MODE_PRIVATE)

    override fun generateManifestJson(
        request: String,
        contextSummary: String,
    ): String? {
        val endpoint = prefs.getString("endpoint", "")?.trim().orEmpty()
        if (endpoint.isBlank()) return null
        val apiKey = prefs.getString("apiKey", "")?.trim().orEmpty()
        val model = prefs.getString("model", "")?.trim().orEmpty().ifBlank { "gpt-4o-mini" }

        val systemPrompt =
            """
            You generate ONE dynamic feature package for the AndCode Dynamic Feature Engine.
            Reply with a single JSON object only, no markdown, no commentary.
            Fields: id (kebab-case), name, version (MAJOR.MINOR.PATCH), coreApi (">=1.0.0,<2.0.0"),
            description, permissions (subset of: ui.render, files.list:workspace, files.read:workspace,
            files.write:workspace, state.persist, calc.eval, net.openUrl), tools
            ([{name,description,permission,script:[actions]}] where script actions may use
            {"do":"host","name":"files.list|files.read|files.write|files.copy|files.move|files.delete|calc.eval","args":{...},"into":"stateKey"}),
            initialState, ui (tree of column/row/text/button/textField/searchField/list/card/divider/chip/icon;
            buttons use onClick action lists: set/append/clear/increment/toast/navigate/tool/openUrl with
            {"${'$'}state":"key"}, {"${'$'}input":"nodeId"}, {"${'$'}arg":"name"} value references).
            If the request cannot be expressed dynamically, reply {"requiresApk":true,"reason":"..."}.
            Context: $contextSummary
            """.trimIndent()

        val body =
            JsonObject(
                linkedMapOf(
                    "model" to JsonString(model),
                    "temperature" to com.almushrea.selfdev.json.JsonNumber("0.2"),
                    "messages" to
                        JsonArray(
                            listOf(
                                JsonObject(mapOf("role" to JsonString("system"), "content" to JsonString(systemPrompt))),
                                JsonObject(mapOf("role" to JsonString("user"), "content" to JsonString(request))),
                            ),
                        ),
                ),
            )

        return try {
            val conn =
                (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
                }
            conn.outputStream.use { it.write(MiniJson.stringify(body).toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            extractContent(text)
        } catch (e: Exception) {
            null
        }
    }

    private fun extractContent(responseJson: String): String? {
        val content =
            MiniJson.parse(responseJson).asObjectOrNull()
                ?.arr("choices")?.firstOrNull()
                ?.let { (it as? JsonObject)?.entries }
                ?.obj("message")?.str("content") ?: return null
        // Tolerate markdown fences / surrounding prose: keep the outermost JSON object.
        val start = content.indexOf('{')
        val end = content.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return content.substring(start, end + 1)
    }
}
