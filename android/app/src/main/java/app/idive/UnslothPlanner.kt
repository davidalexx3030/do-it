package app.idive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import kotlin.coroutines.coroutineContext

/**
 * Links do it to your own local model running through an Unsloth server.
 *
 * It talks the standard OpenAI-compatible `POST {base}/v1/chat/completions` streaming API, so any
 * model Unsloth Studio serves works. Like Chat Buddy's brain link, the phone just points at a base URL
 * (for example `http://192.168.x.x:8000`) and streams the model's reply back token by token — no API key.
 */
class UnslothPlanner(private val base: String, private val model: String) : Planner {
    override val name = "unsloth:$model"

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    override suspend fun stream(turn: Turn, onText: (String) -> Unit) {
        var emitted = false
        try {
            streamOnce(turn, includeImage = turn.image != null, onText = { chunk ->
                if (chunk.isNotEmpty()) emitted = true
                onText(chunk)
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: PlannerError) {
            // A vision model that rejects images should fall back to text, like the other planners do.
            val msg = e.message.orEmpty().lowercase()
            if (!emitted && turn.image != null &&
                (msg.contains("image") || msg.contains("vision") || msg.contains("http 400"))
            ) {
                streamOnce(turn, includeImage = false, onText = onText)
            } else {
                throw e
            }
        }
    }

    private suspend fun streamOnce(turn: Turn, includeImage: Boolean, onText: (String) -> Unit) {
        val userContent: Any = if (includeImage && turn.image != null) {
            JSONArray()
                .put(JSONObject().put("type", "text").put("text", turn.text))
                .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/jpeg;base64,${turn.image}")))
        } else {
            turn.text
        }
        val body = JSONObject()
            .put("model", model)
            .put("stream", true)
            .put("max_tokens", if (turn.thinking) 1800 else 650)
            .put("temperature", 0.1)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", turn.system))
                    .put(JSONObject().put("role", "user").put("content", userContent))
            )
            .toString()

        val req = Request.Builder()
            .url(base.trimEnd('/') + "/v1/chat/completions")
            .header("Accept", "text/event-stream")
            .header("HTTP-Referer", "https://github.com/tamtom/phonedive")
            .header("X-Title", "do it")
            .post(body.toRequestBody(jsonMedia))
            .build()

        withContext(Dispatchers.IO) {
            val call = Http.local.newCall(req)
            val reg = coroutineContext.job.invokeOnCompletion { runCatching { call.cancel() } }
            try {
                call.execute().use { res ->
                    if (!res.isSuccessful) {
                        val err = res.body?.string()?.take(300).orEmpty()
                        throw PlannerError("Unsloth HTTP ${res.code} $err".trim())
                    }
                    val reader = res.body?.charStream()?.buffered() ?: return@use
                    while (true) {
                        coroutineContext.ensureActive()
                        val line = reader.readLine() ?: break
                        if (!line.startsWith("data:")) continue
                        val data = line.substring(5).trim()
                        if (data == "[DONE]") break
                        val obj = runCatching { JSONObject(data) }.getOrNull() ?: continue
                        val errObj = obj.optJSONObject("error")
                        if (errObj != null) {
                            throw PlannerError("Unsloth ${errObj.optStringOrNull("message") ?: "error"}")
                        }
                        val delta = obj.optJSONArray("choices")?.optJSONObject(0)
                            ?.optJSONObject("delta")?.optStringOrNull("content")
                        if (!delta.isNullOrEmpty()) onText(delta)
                    }
                }
            } finally {
                reg.dispose()
            }
        }
    }

    private companion object {
        val textOnlyModels: MutableSet<String> = Collections.synchronizedSet(HashSet())
    }
}
