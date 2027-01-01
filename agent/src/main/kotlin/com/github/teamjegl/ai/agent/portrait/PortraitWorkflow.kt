package com.github.teamjegl.ai.agent.portrait

import com.github.teamjegl.ai.agent.provisioning.AiProfileSpec
import java.util.UUID

internal enum class PortraitState { QUEUED, PROCESSING, PRIVATE_REVIEW, APPROVED, DEFAULT }

internal class PrivatePreview(
    val profile: AiProfileSpec,
    val portrait: PortraitResult.Prepared,
)

/** In-memory R-19 adapter. One save registers one job, with no Spring, database or public profile binding. */
internal class PortraitWorkflow(
    private val images: PortraitPort,
    private val permission: (AppearanceKey, Int) -> Permission = { _, _ -> Permission() },
) {
    private class Job(
        val profile: AiProfileSpec,
        val appearance: Appearance,
    ) {
        var state = PortraitState.QUEUED
        var attempt = 1
        var correction: Defect? = null
        var preview: PrivatePreview? = null
        var notification: PortraitResult.Failure? = null
    }

    private val jobs = mutableMapOf<AppearanceKey, Job>()
    private val latest = mutableMapOf<UUID, AppearanceKey>()
    private val inputs = mutableMapOf<UUID, PrivateInput>()

    @Synchronized
    fun saveAiUser(
        key: AppearanceKey,
        profile: AiProfileSpec,
        appearance: Appearance,
    ) {
        val existing = jobs[key]
        if (existing != null) {
            require(existing.profile == profile && existing.appearance.matches(appearance))
            return
        }
        require(key.appearanceVersion > (latest[key.personaId]?.appearanceVersion ?: 0))
        jobs[key] = Job(profile, appearance)
        latest[key.personaId] = key
    }

    @Synchronized
    fun savedProfile(personaId: UUID): AiProfileSpec = jobs.getValue(latest.getValue(personaId)).profile

    @Synchronized
    fun processPending() {
        latest.values.toList().forEach(::process)
    }

    @Synchronized
    fun state(key: AppearanceKey): PortraitState = jobs.getValue(key).state

    @Synchronized
    fun notification(key: AppearanceKey): PortraitResult.Failure? = jobs.getValue(key).notification

    @Synchronized
    fun resolve(ref: UUID): PrivateInput = requireNotNull(inputs[ref])

    @Synchronized
    fun preview(key: AppearanceKey): PrivatePreview? = jobs.getValue(key).preview.takeIf { latest[key.personaId] == key }

    @Synchronized
    fun decidePortrait(
        key: AppearanceKey,
        approve: Boolean,
    ) {
        val job = jobs.getValue(key)
        check(job.state == PortraitState.PRIVATE_REVIEW && latest[key.personaId] == key)
        job.state = if (approve) PortraitState.APPROVED else PortraitState.DEFAULT
    }

    // One synchronous mock worker. A paused redraw keeps its attempt and correction across deliveries.
    @Synchronized
    fun process(key: AppearanceKey) {
        val job = jobs.getValue(key)
        while (job.state == PortraitState.QUEUED && latest[key.personaId] == key) {
            val grant = permission(key, job.attempt)
            if (!grant.enabled || grant.approvalId == null) return
            job.state = PortraitState.PROCESSING
            val ref = UUID.randomUUID()
            inputs[ref] = PrivateInput(job.appearance, job.correction)
            val request = PortraitRequest(key, job.attempt, grant.approvalId, ref)
            when (val result = submit(request)) {
                is PortraitResult.Prepared -> {
                    job.preview = PrivatePreview(job.profile, result)
                    job.state = PortraitState.PRIVATE_REVIEW
                }

                is PortraitResult.NeedsCorrection -> {
                    correct(job, result.defect)
                }

                is PortraitResult.Failure -> {
                    fallback(job, result)
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun submit(request: PortraitRequest): PortraitResult =
        try {
            images.prepare(request)
        } catch (_: Exception) {
            // An ambiguous submission may already have been charged. Never log the exception or replay it.
            PortraitResult.Failure.UNKNOWN
        } finally {
            inputs.remove(request.inputRef)
        }

    private fun correct(
        job: Job,
        defect: Defect,
    ) {
        if (job.attempt == 2) {
            fallback(job, PortraitResult.Failure.REJECTED)
        } else {
            job.correction = defect
            job.attempt++
            job.state = PortraitState.QUEUED
        }
    }

    private fun fallback(
        job: Job,
        reason: PortraitResult.Failure,
    ) {
        job.notification = reason
        job.state = PortraitState.DEFAULT
    }
}
