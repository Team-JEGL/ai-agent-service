package com.github.teamjegl.ai.agent.portrait

import com.github.teamjegl.ai.agent.provisioning.AiProfileSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import java.util.concurrent.Executors

class PortraitWorkflowTest {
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
        val off = PortraitWorkflow(port)
        off.saveAiUser(key, profile, appearance)
        off.processPending()
        assertEquals(PortraitState.QUEUED, off.state(key))
        for (permission in listOf(Permission(true), Permission(false, grant.approvalId))) {
            val workflow = PortraitWorkflow(port) { _, _ -> permission }
            workflow.saveAiUser(key, profile, appearance)
            workflow.processPending()
            assertSame(profile, workflow.savedProfile(key.personaId))
        }
        assertEquals(0, calls.size)
    }

    @Test
    fun concurrentSaveAndDeliveryPrepareOnePrivatePair() {
        val workflow = PortraitWorkflow(port) { _, _ -> grant }
        Executors.newFixedThreadPool(3).use { pool ->
            List(20) {
                pool.submit {
                    workflow.saveAiUser(key, profile, appearance)
                    workflow.processPending()
                }
            }.forEach { it.get() }
        }
        assertEquals(key, calls.single().key)
        assertEquals(grant.approvalId, calls.single().approvalId)
        assertEquals(PortraitState.PRIVATE_REVIEW, workflow.state(key))
        val preview = requireNotNull(workflow.preview(key))
        assertSame(profile, preview.profile)
        assertSame(prepared, preview.portrait)
        workflow.decidePortrait(key, true)
        assertEquals(PortraitState.APPROVED, workflow.state(key))
        assertThrows<IllegalStateException> { workflow.decidePortrait(key, true) }
    }

    @Test
    fun redrawRechecksPermissionAndUsesPrivateCorrectionOnce() {
        var enabled = true
        lateinit var workflow: PortraitWorkflow
        val corrections = mutableListOf<Defect?>()
        val review =
            PortraitPort {
                calls.add(it)
                val input = workflow.resolve(it.inputRef)
                assertSame(appearance, input.appearance)
                corrections.add(input.correction)
                enabled = false
                PortraitResult.NeedsCorrection(Defect.CROPPED_EARS_OR_HAT)
            }
        workflow = PortraitWorkflow(review) { _, _ -> if (enabled) grant else Permission() }
        workflow.saveAiUser(key, profile, appearance)
        repeat(2) { workflow.processPending() }
        assertEquals(1, calls.single().attempt)
        enabled = true
        workflow.processPending()
        enabled = true
        workflow.processPending()
        assertEquals(listOf(1, 2), calls.map { it.attempt })
        assertEquals(listOf(null, Defect.CROPPED_EARS_OR_HAT), corrections)
        assertEquals(PortraitState.DEFAULT, workflow.state(key))
        assertEquals(PortraitResult.Failure.REJECTED, workflow.notification(key))
        assertNull(workflow.preview(key))
        calls.forEach { request -> assertThrows<IllegalArgumentException> { workflow.resolve(request.inputRef) } }
    }

    @Test
    fun failureKeepsUserAndNotifiesOnceWithoutReplay() {
        for (failure in PortraitResult.Failure.entries) {
            val failing =
                PortraitPort {
                    calls.add(it)
                    if (failure == PortraitResult.Failure.UNKNOWN) error("synthetic")
                    failure
                }
            val workflow = PortraitWorkflow(failing) { _, _ -> grant }
            repeat(3) {
                workflow.saveAiUser(key, profile, appearance)
                workflow.processPending()
            }
            assertEquals(1, calls.size)
            calls.clear()
            assertSame(profile, workflow.savedProfile(key.personaId))
            assertEquals(failure, workflow.notification(key))
            assertEquals(PortraitState.DEFAULT, workflow.state(key))
            assertThrows<IllegalStateException> { workflow.decidePortrait(key, true) }
        }
    }

    @Test
    fun immutableVersionsPreventStaleApprovalAndAllowPrivateRejection() {
        val workflow = PortraitWorkflow(port) { _, _ -> grant }
        workflow.saveAiUser(key, profile, appearance)
        workflow.processPending()
        val changed = Appearance("other", "pose", "expression", "background")
        assertThrows<IllegalArgumentException> { workflow.saveAiUser(key, profile, changed) }
        val next = key.copy(appearanceVersion = 2)
        workflow.saveAiUser(next, profile, changed)
        workflow.processPending()
        assertNull(workflow.preview(key))
        assertThrows<IllegalStateException> { workflow.decidePortrait(key, true) }
        workflow.decidePortrait(next, false)
        assertEquals(PortraitState.DEFAULT, workflow.state(next))
        assertEquals(listOf(key, next), calls.map { it.key })
        assertFalse(appearance.toString().contains("synthetic"))
        assertFalse(calls.first().toString().contains(grant.approvalId.toString()))
    }
}
