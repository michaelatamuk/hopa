package com.hopa.sidecar.turn

import com.hopa.contracts.model.ModelMessage
import com.hopa.contracts.model.ModelPort
import com.hopa.contracts.model.ModelRequest

/** What one tiny completion proved: the provider answers, not that it plans. */
data class ModelProbe(
    val ok: Boolean,
    val text: String,
    val error: String?,
    val millis: Long,
)

/**
 * One short request against the configured provider.
 *
 * This is the Settings "Test model" button: it answers "does this endpoint, key
 * or file actually reply", not "is the planning good". The reply is capped at a
 * few tokens so a local CPU model is not asked for an essay.
 */
class ModelProber(
    private val model: ModelPort,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun probe(): ModelProbe {
        val started = clock()
        return try {
            val reply = model.complete(
                ModelRequest(
                    messages = listOf(ModelMessage("user", "Reply with the single word OK.")),
                    maxTokens = 8,
                ),
            )
            ModelProbe(
                ok = true,
                text = reply.text.trim().take(120),
                error = null,
                millis = clock() - started,
            )
        } catch (error: Exception) {
            ModelProbe(
                ok = false,
                text = "",
                error = error.message ?: error.javaClass.simpleName,
                millis = clock() - started,
            )
        }
    }
}
