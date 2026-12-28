package org.koitharu.kotatsu.reader.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.core.network.BaseHttpClient
import org.koitharu.kotatsu.core.prefs.AppSettings
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AiTranslationRepository @Inject constructor(
	@BaseHttpClient private val httpClient: OkHttpClient,
	private val settings: AppSettings,
) {

	suspend fun translate(text: String): String = withContext(Dispatchers.IO) {
		val endpoint = settings.aiTranslationEndpoint
		require(endpoint.isNotBlank()) { "AI translation endpoint is not configured" }
		val model = settings.aiTranslationModel.ifBlank { "gpt-4o-mini" }
		val targetLanguage = settings.aiTranslationTargetLanguage.ifBlank { "Spanish" }
		val payload = JSONObject()
			.put("model", model)
			.put(
				"messages",
				JSONArray()
					.put(
						JSONObject()
							.put("role", "system")
							.put(
								"content",
								"Translate the following text accurately to $targetLanguage. Return only the translation.",
							),
					)
					.put(JSONObject().put("role", "user").put("content", text)),
			)
		val requestBuilder = Request.Builder()
			.url(endpoint)
			.post(payload.toString().toRequestBody("application/json".toMediaType()))
		settings.aiTranslationApiKey.takeIf { it.isNotBlank() }?.let {
			requestBuilder.header("Authorization", "Bearer $it")
		}
		httpClient.newCall(requestBuilder.build()).execute().use { response ->
			val body = response.body?.string().orEmpty()
			if (!response.isSuccessful) {
				throw IllegalStateException(
					"Translation API error ${response.code}: ${body.take(500)}",
				)
			}
			JSONObject(body)
				.optJSONArray("choices")
				?.optJSONObject(0)
				?.optJSONObject("message")
				?.optString("content")
				?.trim()
				?.takeIf { it.isNotBlank() }
				?: throw IllegalStateException("Translation API returned no result")
		}
	}
}
