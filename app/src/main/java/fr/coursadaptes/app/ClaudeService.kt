package fr.coursadaptes.app

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.BadRequestException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.messages.Base64ImageSource
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.ImageBlockParam
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.TextBlockParam

/** Un message de la conversation envoyée à Claude. */
data class Turn(val role: String, val text: String)

/** Une photo jointe (JPEG ou PNG en base64). */
data class Photo(val mediaType: String, val base64: String)

/** Résultat d'une génération, avec les jetons consommés (pour estimer le coût). */
data class GenResult(val text: String, val truncated: Boolean, val inputTokens: Long, val outputTokens: Long)

/** Erreur lisible par la page : code + message. */
class ClaudeError(val code: String, message: String) : Exception(message)

/**
 * Appelle Claude avec le SDK Java officiel d'Anthropic.
 * La clé API vient du stockage chiffré de l'appareil ; elle n'est jamais dans le code.
 */
class ClaudeService(apiKey: String) {

    private val client: AnthropicClient = AnthropicOkHttpClient.builder()
        .apiKey(apiKey)
        .build()

    /**
     * Génère une réponse en streaming (les cours avec dessins sont longs).
     * [onProgress] reçoit le nombre de caractères déjà écrits.
     * Les photos sont jointes au premier message de l'utilisateur.
     */
    fun generate(turns: List<Turn>, photos: List<Photo>, maxTokens: Long, onProgress: (Int) -> Unit): GenResult {
        val builder = MessageCreateParams.builder()
            .model(MODEL)
            .maxTokens(maxTokens.coerceIn(2000L, 64000L))
            .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.MEDIUM).build())

        turns.forEachIndexed { index, turn ->
            if (turn.role == "assistant") {
                builder.addAssistantMessage(turn.text)
            } else if (index == 0 && photos.isNotEmpty()) {
                val blocks = photos.map { photo ->
                    ContentBlockParam.ofImage(
                        ImageBlockParam.builder()
                            .source(
                                Base64ImageSource.builder()
                                    .data(photo.base64)
                                    .mediaType(
                                        if (photo.mediaType == "image/png") Base64ImageSource.MediaType.IMAGE_PNG
                                        else Base64ImageSource.MediaType.IMAGE_JPEG
                                    )
                                    .build()
                            )
                            .build()
                    )
                } + ContentBlockParam.ofText(TextBlockParam.builder().text(turn.text).build())
                builder.addUserMessageOfContentBlockParams(blocks)
            } else {
                builder.addUserMessage(turn.text)
            }
        }

        val text = StringBuilder()
        var stopReason = ""
        var inputTokens = 0L
        var outputTokens = 0L
        try {
            client.messages().createStreaming(builder.build()).use { response ->
                response.stream().forEach { event ->
                    event.contentBlockDelta().ifPresent { delta ->
                        delta.delta().text().ifPresent { t ->
                            text.append(t.text())
                            onProgress(text.length)
                        }
                    }
                    event.messageStart().ifPresent { ms ->
                        inputTokens = ms.message().usage().inputTokens()
                    }
                    event.messageDelta().ifPresent { md ->
                        md.delta().stopReason().ifPresent { stopReason = it.toString() }
                        outputTokens = md.usage().outputTokens()
                    }
                }
            }
        } catch (e: UnauthorizedException) {
            throw ClaudeError("auth", "Clé API refusée")
        } catch (e: PermissionDeniedException) {
            throw ClaudeError("auth", "Clé API sans autorisation")
        } catch (e: RateLimitException) {
            throw ClaudeError("rate_limited", "Trop de demandes")
        } catch (e: BadRequestException) {
            val m = e.message ?: "Requête refusée"
            throw ClaudeError(if (m.contains("credit balance", ignoreCase = true)) "billing" else "error", m)
        } catch (e: AnthropicServiceException) {
            throw ClaudeError("error", e.message ?: "Erreur du service Claude")
        } catch (e: AnthropicIoException) {
            throw ClaudeError("network", "Pas de connexion")
        }

        if (stopReason.contains("refusal")) throw ClaudeError("refusal", "Claude a refusé")
        return GenResult(text.toString(), stopReason.contains("max_tokens"), inputTokens, outputTokens)
    }

    companion object {
        const val MODEL = "claude-opus-5-5"
        // Tarifs Claude Opus 5.5 en dollars par million de jetons, et conversion approximative en euros.
        const val INPUT_USD_PER_M = 4.0
        const val OUTPUT_USD_PER_M = 20.0
        const val EUR_PER_USD = 0.92

        fun costEuros(inputTokens: Long, outputTokens: Long): Double =
            (inputTokens * INPUT_USD_PER_M + outputTokens * OUTPUT_USD_PER_M) / 1_000_000.0 * EUR_PER_USD

        /** Nombre maximum de jetons de sortie pour rester sous [euros], en gardant la part de l'entrée. */
        fun maxTokensFor(euros: Double, inputTokensEstimate: Long): Long {
            val budgetUsd = euros / EUR_PER_USD - inputTokensEstimate * INPUT_USD_PER_M / 1_000_000.0
            return (budgetUsd / OUTPUT_USD_PER_M * 1_000_000.0).toLong()
        }
    }
}
