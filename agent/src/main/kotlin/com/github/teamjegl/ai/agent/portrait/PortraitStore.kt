package com.github.teamjegl.ai.agent.portrait

import com.github.teamjegl.ai.agent.provisioning.AiProfileSpec
import java.util.UUID

internal enum class PortraitState { QUEUED, PROCESSING, PRIVATE_REVIEW, APPROVED, DEFAULT, SUPERSEDED }

internal class PrivatePreview(
    val profile: AiProfileSpec,
    val portrait: PortraitResult.Prepared,
)

internal interface PersonaStore {
    fun saveAndEnqueue(
        key: AppearanceKey,
        profile: AiProfileSpec,
        appearance: Appearance,
        beforeCommit: () -> Unit,
    )

    fun inputRef(key: AppearanceKey): UUID?

    fun savedProfile(personaId: UUID): AiProfileSpec?
}

internal interface PortraitStore {
    fun pending(): List<AppearanceKey>

    fun nextAttempt(key: AppearanceKey): Int?

    fun claim(
        key: AppearanceKey,
        attempt: Int,
        permission: Permission,
    ): PortraitRequest?

    fun complete(
        request: PortraitRequest,
        result: PortraitResult,
    )

    fun recoverUnknown(
        key: AppearanceKey,
        attempt: Int,
    )

    fun state(key: AppearanceKey): PortraitState

    fun notification(key: AppearanceKey): PortraitResult.Failure?

    fun resolve(ref: UUID): PrivateInput

    fun preview(key: AppearanceKey): PrivatePreview?

    fun decidePortrait(
        key: AppearanceKey,
        approve: Boolean,
    )
}

internal class InMemoryPortraitStore :
    PersonaStore,
    PortraitStore {
    private class Job(
        val profile: AiProfileSpec,
        val appearance: Appearance,
    ) {
        val inputRef = UUID.randomUUID()
        var state = PortraitState.QUEUED
        var request: PortraitRequest? = null
        var attempt = 1
        var correction: Defect? = null
        var preview: PrivatePreview? = null
        var notification: PortraitResult.Failure? = null

        fun fallback(reason: PortraitResult.Failure) {
            notification = reason
            state = PortraitState.DEFAULT
        }
    }

    private val jobs = mutableMapOf<AppearanceKey, Job>()
    private val latest = mutableMapOf<UUID, AppearanceKey>()
    private val inputs = mutableMapOf<UUID, PrivateInput>()

    @Synchronized
    override fun saveAndEnqueue(
        key: AppearanceKey,
        profile: AiProfileSpec,
        appearance: Appearance,
        beforeCommit: () -> Unit,
    ) {
        val staged = Job(profile, appearance)
        beforeCommit()
        val existing = jobs[key]
        if (existing != null) {
            require(existing.profile == profile && existing.appearance.matches(appearance))
            return
        }
        require(key.appearanceVersion > (latest[key.personaId]?.appearanceVersion ?: 0))
        latest[key.personaId]?.let { old ->
            val previous = jobs.getValue(old)
            previous.state = PortraitState.SUPERSEDED
            previous.preview = null
            previous.request?.let { inputs.remove(it.inputRef) }
            previous.request = null
        }
        jobs[key] = staged
        latest[key.personaId] = key
    }

    @Synchronized
    override fun inputRef(key: AppearanceKey): UUID? = jobs[key]?.inputRef.takeIf { latest[key.personaId] == key }

    @Synchronized
    override fun savedProfile(personaId: UUID): AiProfileSpec? = jobs[latest[personaId]]?.profile

    @Synchronized
    override fun pending(): List<AppearanceKey> = latest.values.filter { nextAttempt(it) != null }

    @Synchronized
    override fun nextAttempt(key: AppearanceKey): Int? =
        jobs[key]?.takeIf { it.state == PortraitState.QUEUED && latest[key.personaId] == key }?.attempt

    @Synchronized
    override fun state(key: AppearanceKey): PortraitState = jobs.getValue(key).state

    @Synchronized
    override fun notification(key: AppearanceKey): PortraitResult.Failure? = jobs.getValue(key).notification

    @Synchronized
    override fun resolve(ref: UUID): PrivateInput = requireNotNull(inputs[ref])

    @Synchronized
    override fun preview(key: AppearanceKey): PrivatePreview? = jobs.getValue(key).preview.takeIf { latest[key.personaId] == key }

    @Synchronized
    override fun decidePortrait(
        key: AppearanceKey,
        approve: Boolean,
    ) {
        val job = jobs.getValue(key)
        check(job.state == PortraitState.PRIVATE_REVIEW && latest[key.personaId] == key)
        job.state = if (approve) PortraitState.APPROVED else PortraitState.DEFAULT
    }

    @Synchronized
    override fun claim(
        key: AppearanceKey,
        attempt: Int,
        permission: Permission,
    ): PortraitRequest? {
        if (nextAttempt(key) != attempt || !permission.enabled) return null
        val job = jobs.getValue(key)
        val approval = permission.approvalId
        if (approval == null) {
            if (attempt == 2) job.fallback(PortraitResult.Failure.REJECTED)
            return null
        }
        val request = PortraitRequest(key, attempt, approval, job.inputRef)
        job.request = request
        job.state = PortraitState.PROCESSING
        inputs[request.inputRef] = PrivateInput(job.appearance, job.correction)
        return request
    }

    @Synchronized
    override fun recoverUnknown(
        key: AppearanceKey,
        attempt: Int,
    ) {
        val request = jobs[key]?.request ?: return
        if (request.attempt == attempt) complete(request, PortraitResult.Failure.UNKNOWN)
    }

    @Synchronized
    override fun complete(
        request: PortraitRequest,
        result: PortraitResult,
    ) {
        val job = jobs.getValue(request.key)
        if (latest[request.key.personaId] != request.key) return
        if (job.attempt != request.attempt || job.request?.claimId != request.claimId) return
        inputs.remove(request.inputRef)
        job.request = null
        when (result) {
            is PortraitResult.Prepared -> {
                job.preview = PrivatePreview(job.profile, result)
                job.state = PortraitState.PRIVATE_REVIEW
            }

            is PortraitResult.NeedsCorrection -> {
                correct(job, result.defect)
            }

            is PortraitResult.Failure -> {
                job.fallback(result)
            }
        }
    }

    private fun correct(
        job: Job,
        defect: Defect,
    ) {
        if (job.attempt == 2) {
            job.fallback(PortraitResult.Failure.REJECTED)
        } else {
            job.correction = defect
            job.attempt++
            job.state = PortraitState.QUEUED
        }
    }
}
