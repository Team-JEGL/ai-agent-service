package com.github.teamjegl.ai.gateway.provider

import java.time.Instant

/** Normalized token usage: input, output, cached input and reasoning tokens. */
data class TokenUsage(
    val inputTokens: Int,
    val outputTokens: Int,
    val cachedInputTokens: Int,
    val reasoningTokens: Int,
)

/** A validated inference request with the server-chosen deadline. */
data class ProviderRequest(
    val modelId: String,
    val input: String,
    val maxOutputTokens: Int,
    val deadline: Instant,
    val systemInstruction: String? = null,
    val userContext: String? = null,
)

/** The provider result. Failures are normalized; they never carry provider messages or input text. */
sealed interface ProviderOutcome {
    data class Completed(
        val output: String,
        val usage: TokenUsage,
    ) : ProviderOutcome

    /**
     * The provider was unavailable. [invoked] is false when the gateway knows the model did not run,
     * so the result is not stored and the same key may run again.
     */
    data class Unavailable(
        val invoked: Boolean,
    ) : ProviderOutcome
}

/**
 * Provider port. Implementations must stop work when the calling thread is interrupted
 * (deadline or cancellation). Only the Mock Provider is registered in this phase; paid adapters,
 * SDKs, credentials and external addresses need a separate approval.
 */
interface AiProvider {
    val name: String

    fun supports(modelId: String): Boolean

    fun infer(request: ProviderRequest): ProviderOutcome
}
