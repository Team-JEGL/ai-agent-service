package com.github.teamjegl.ai.agent.portrait

import com.github.teamjegl.ai.agent.provisioning.AiProfileSpec

/** The staged R-19 save becomes visible together with its job only on successful return. */
internal class MockPersonaWriter(
    private val store: PersonaStore,
) {
    fun saveAiUser(
        key: AppearanceKey,
        profile: AiProfileSpec,
        appearance: Appearance,
        beforeCommit: () -> Unit = {},
    ) {
        store.saveAndEnqueue(key, profile, appearance, beforeCommit)
    }
}

internal class PortraitWorkflow(
    private val store: PortraitStore,
    private val images: PortraitPort,
    private val permission: (AppearanceKey, Int) -> Permission = { _, _ -> Permission() },
) {
    fun processPending() = store.pending().forEach(::process)

    fun process(key: AppearanceKey) {
        var attempt = store.nextAttempt(key)
        while (attempt != null) {
            val request = store.claim(key, attempt, permission(key, attempt)) ?: break
            store.complete(request, submit(request))
            attempt = store.nextAttempt(key)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun submit(request: PortraitRequest): PortraitResult =
        try {
            images.prepare(request)
        } catch (_: Exception) {
            // An ambiguous submission may already have been charged. Never log the exception or replay it.
            PortraitResult.Failure.UNKNOWN
        }
}
