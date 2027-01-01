package com.github.teamjegl.ai.agent.portrait

import com.github.teamjegl.ai.agent.provisioning.AiProfileSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PortraitWorkflowTest {
    private val store = InMemoryPortraitStore()
    private val writer = MockPersonaWriter(store)
    private val key = AppearanceKey(UUID.randomUUID(), 1)
    private val profile = AiProfileSpec(7, "fixture", null)
    private val appearance = Appearance("synthetic", "pose", "expression", "background")
    private val grant = Permission(true, UUID.randomUUID())
    private val prepared = PortraitResult.Prepared(UUID.randomUUID(), UUID.randomUUID())
    private val calls = mutableListOf<PortraitRequest>()
    private val port =
        PortraitPort {
            calls.add(it)
            prepared
        }

    @Test
    fun saveQueuesWithoutSendingWhenDisabledOrMissingApproval() {
        val off = PortraitWorkflow(store, port)
        writer.saveAiUser(key, profile, appearance)
        off.processPending()
        assertEquals(PortraitState.QUEUED, store.state(key))
        for (permission in listOf(Permission(true), Permission(false, grant.approvalId))) {
            val workflow = PortraitWorkflow(store, port) { _, _ -> permission }
            writer.saveAiUser(key, profile, appearance)
            workflow.processPending()
            assertSame(profile, store.savedProfile(key.personaId))
        }
        assertEquals(0, calls.size)
    }

    @Test
    fun concurrentSaveAndDeliveryPrepareOnePrivatePair() {
        val workflow = PortraitWorkflow(store, port) { _, _ -> grant }
        Executors.newFixedThreadPool(3).use { pool ->
            List(20) {
                pool.submit {
                    writer.saveAiUser(key, profile, appearance)
                    workflow.processPending()
                }
            }.forEach { it.get() }
        }
        assertEquals(key, calls.single().key)
        assertEquals(grant.approvalId, calls.single().approvalId)
        assertEquals(PortraitState.PRIVATE_REVIEW, store.state(key))
        val preview = requireNotNull(store.preview(key))
        assertSame(profile, preview.profile)
        assertSame(prepared, preview.portrait)
        store.decidePortrait(key, true)
        assertEquals(PortraitState.APPROVED, store.state(key))
        assertThrows<IllegalStateException> { store.decidePortrait(key, true) }
    }

    @Test
    fun redrawRechecksPermissionAndUsesPrivateCorrectionOnce() {
        var enabled = true
        lateinit var workflow: PortraitWorkflow
        val corrections = mutableListOf<Defect?>()
        val review =
            PortraitPort {
                calls.add(it)
                val input = store.resolve(it.inputRef)
                assertSame(appearance, input.appearance)
                corrections.add(input.correction)
                enabled = false
                PortraitResult.NeedsCorrection(Defect.CROPPED_EARS_OR_HAT)
            }
        workflow = PortraitWorkflow(store, review) { _, _ -> if (enabled) grant else Permission() }
        writer.saveAiUser(key, profile, appearance)
        repeat(2) { workflow.processPending() }
        assertEquals(1, calls.single().attempt)
        enabled = true
        workflow.processPending()
        enabled = true
        workflow.processPending()
        assertEquals(listOf(1, 2), calls.map { it.attempt })
        assertEquals(listOf(null, Defect.CROPPED_EARS_OR_HAT), corrections)
        assertEquals(PortraitState.DEFAULT, store.state(key))
        assertEquals(PortraitResult.Failure.REJECTED, store.notification(key))
        assertNull(store.preview(key))
        calls.forEach { request -> assertThrows<IllegalArgumentException> { store.resolve(request.inputRef) } }
    }

    @Test
    fun failureKeepsUserAndNotifiesOnceWithoutReplay() {
        for (failure in PortraitResult.Failure.entries) {
            val store = InMemoryPortraitStore()
            val writer = MockPersonaWriter(store)
            val failing =
                PortraitPort {
                    calls.add(it)
                    if (failure == PortraitResult.Failure.UNKNOWN) error("synthetic")
                    failure
                }
            val workflow = PortraitWorkflow(store, failing) { _, _ -> grant }
            repeat(3) {
                writer.saveAiUser(key, profile, appearance)
                workflow.processPending()
            }
            assertEquals(1, calls.size)
            calls.clear()
            assertSame(profile, store.savedProfile(key.personaId))
            assertEquals(failure, store.notification(key))
            assertEquals(PortraitState.DEFAULT, store.state(key))
            assertThrows<IllegalStateException> { store.decidePortrait(key, true) }
        }
    }

    @Test
    fun immutableVersionsPreventStaleApprovalAndAllowPrivateRejection() {
        val workflow = PortraitWorkflow(store, port) { _, _ -> grant }
        writer.saveAiUser(key, profile, appearance)
        workflow.processPending()
        val changed = Appearance("other", "pose", "expression", "background")
        assertThrows<IllegalArgumentException> { writer.saveAiUser(key, profile, changed) }
        val next = key.copy(appearanceVersion = 2)
        writer.saveAiUser(next, profile, changed)
        workflow.processPending()
        assertNull(store.preview(key))
        assertThrows<IllegalStateException> { store.decidePortrait(key, true) }
        store.decidePortrait(next, false)
        assertEquals(PortraitState.DEFAULT, store.state(next))
        assertEquals(listOf(key, next), calls.map { it.key })
        assertFalse(appearance.toString().contains("synthetic"))
        assertFalse(calls.first().toString().contains(grant.approvalId.toString()))
    }

    @Test
    fun rollbackLeavesNeitherProfileNorWorkAndRetryCommitsBoth() {
        assertThrows<IllegalStateException> {
            writer.saveAiUser(key, profile, appearance) { error("rollback") }
        }
        assertNull(store.savedProfile(key.personaId))
        assertEquals(emptyList<AppearanceKey>(), store.pending())
        writer.saveAiUser(key, profile, appearance)
        assertSame(profile, store.savedProfile(key.personaId))
        assertEquals(listOf(key), store.pending())
        val next = key.copy(appearanceVersion = 2)
        assertThrows<IllegalStateException> {
            writer.saveAiUser(next, profile.copy(nickname = "changed"), appearance) { error("rollback") }
        }
        assertSame(profile, store.savedProfile(key.personaId))
        assertEquals(listOf(key), store.pending())
    }

    @Test
    fun blockedPreparationAllowsOtherWorkerAndVersionChangeButNoStalePreview() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocked =
            PortraitPort {
                calls.add(it)
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                prepared
            }
        writer.saveAiUser(key, profile, appearance)
        val next = key.copy(appearanceVersion = 2)
        Executors.newFixedThreadPool(2).use { pool ->
            val first = pool.submit { PortraitWorkflow(store, blocked) { _, _ -> grant }.processPending() }
            try {
                check(entered.await(5, TimeUnit.SECONDS))
                pool
                    .submit {
                        PortraitWorkflow(store, port) { _, _ -> grant }.process(key)
                        writer.saveAiUser(next, profile, appearance)
                        PortraitWorkflow(store, port) { _, _ -> grant }.processPending()
                    }.get(5, TimeUnit.SECONDS)
            } finally {
                release.countDown()
            }
            first.get(5, TimeUnit.SECONDS)
        }
        PortraitWorkflow(store, port) { _, _ -> grant }.processPending()
        assertEquals(listOf(key, next), calls.map { it.key })
        assertEquals(PortraitState.SUPERSEDED, store.state(key))
        assertNull(store.preview(key))
        assertThrows<IllegalStateException> { store.decidePortrait(key, true) }
        assertSame(prepared, store.preview(next)?.portrait)
    }

    @Test
    fun abandonedClaimNeverReplaysOrAcceptsLateCompletion() {
        writer.saveAiUser(key, profile, appearance)
        val abandoned = requireNotNull(store.claim(key, 1, grant))
        port.prepare(abandoned)
        repeat(2) {
            store.recoverUnknown(key, 1)
            PortraitWorkflow(store, port) { _, _ -> grant }.process(key)
            store.complete(abandoned, prepared)
        }
        assertEquals(1, calls.size)
        assertNull(store.preview(key))
        assertEquals(PortraitState.DEFAULT, store.state(key))
        assertEquals(PortraitResult.Failure.UNKNOWN, store.notification(key))
        assertThrows<IllegalArgumentException> { store.resolve(abandoned.inputRef) }
    }

    @Test
    fun eachInfrastructureLimitStopsBeforeProviderAndNotifies() {
        val denials = listOf(ReservationV1.COUNT_LIMIT, ReservationV1.AMOUNT_LIMIT, ReservationV1.PERSON_LIMIT, ReservationV1.MONTH_LIMIT)
        for (denial in denials) {
            val id = key.copy(personaId = UUID.randomUUID())
            writer.saveAiUser(id, profile, appearance)
            val requests = mutableListOf<PortraitEnvelopeV1>()
            val api =
                MockImageApiV1({
                    requests.add(it)
                    denial
                }, port)
            repeat(2) { PortraitWorkflow(store, api) { _, _ -> grant }.process(id) }
            val request = requests.single()
            assertEquals(id.personaId.toString(), request.fields["persona_id"])
            assertEquals(id.appearanceVersion, request.fields["appearance_version"])
            assertEquals(1, request.fields["attempt"])
            assertEquals(grant.approvalId.toString(), request.fields["approval_id"])
            assertEquals(PortraitState.DEFAULT, store.state(id))
            assertEquals(PortraitResult.Failure.LIMIT, store.notification(id))
            assertSame(profile, store.savedProfile(id.personaId))
        }
        assertEquals(0, calls.size)
    }

    @Test
    fun missingOrInsufficientRedrawGrantNeverReachesProvider() {
        for (missing in listOf(true, false)) {
            val id = key.copy(personaId = UUID.randomUUID())
            writer.saveAiUser(id, profile, appearance)
            val first = requireNotNull(store.claim(id, 1, grant))
            store.complete(first, PortraitResult.NeedsCorrection(Defect.TEXT))
            val attempts = mutableListOf<Int>()
            val api =
                MockImageApiV1({
                    attempts.add(it.fields.getValue("attempt") as Int)
                    ReservationV1.REDRAW_DENIED
                }, port)
            repeat(2) {
                PortraitWorkflow(store, api) { _, _ -> if (missing) Permission(true) else grant }.process(id)
            }
            assertEquals(if (missing) emptyList() else listOf(2), attempts)
            assertEquals(PortraitState.DEFAULT, store.state(id))
            assertEquals(PortraitResult.Failure.REJECTED, store.notification(id))
            assertNull(store.preview(id))
        }
        assertEquals(0, calls.size)
    }

    @Test
    fun acceptedReservationPreservesAllFiveFieldsAndSubmitsOnce() {
        writer.saveAiUser(key, profile, appearance)
        val envelopes = mutableListOf<PortraitEnvelopeV1>()
        val api =
            MockImageApiV1({
                envelopes.add(it)
                ReservationV1.ACCEPTED
            }, port)
        repeat(2) { PortraitWorkflow(store, api) { _, _ -> grant }.processPending() }
        val envelope = envelopes.single()
        val request = calls.single()
        assertEquals(request.key.personaId.toString(), envelope.fields["persona_id"])
        assertEquals(request.key.appearanceVersion, envelope.fields["appearance_version"])
        assertEquals(request.attempt, envelope.fields["attempt"])
        assertEquals(request.approvalId.toString(), envelope.fields["approval_id"])
        assertEquals(request.inputRef.toString(), envelope.fields["input_ref"])
        assertSame(prepared, store.preview(key)?.portrait)
    }
}
