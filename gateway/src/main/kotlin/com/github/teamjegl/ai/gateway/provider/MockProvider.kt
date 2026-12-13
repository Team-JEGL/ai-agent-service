package com.github.teamjegl.ai.gateway.provider

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * `mock:fixture-v1`: a deterministic local fixture. Every request returns the same text and usage;
 * there is no artificial delay or failure and no network access. Request content cannot control it.
 */
class MockProvider : AiProvider {
    override val name = "mock"

    override fun supports(modelId: String) = modelId == MODEL_ID

    override fun infer(request: ProviderRequest): ProviderOutcome {
        require(supports(request.modelId)) { "Unsupported model" }
        return ProviderOutcome.Completed(OUTPUT, USAGE)
    }

    companion object {
        const val MODEL_ID = "mock:fixture-v1"
        const val OUTPUT = "Mock inference completed."
        val USAGE = TokenUsage(inputTokens = 5, outputTokens = 4, cachedInputTokens = 0, reasoningTokens = 0)
    }
}

@Configuration(proxyBeanMethods = false)
class ProviderConfiguration {
    /** The only registered provider. Tests may replace it with an injected fixture. */
    @Bean
    fun mockProvider(): AiProvider = MockProvider()
}
