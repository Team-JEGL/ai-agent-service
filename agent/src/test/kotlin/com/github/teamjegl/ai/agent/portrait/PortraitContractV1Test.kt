package com.github.teamjegl.ai.agent.portrait

import com.github.teamjegl.ai.agent.provisioning.AiProfileSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

class PortraitContractV1Test {
    private val mapper = JsonMapper.builder().build()
    private val fixture = javaClass.getResourceAsStream("/portrait-v1.json")!!.use { mapper.readTree(it) }
    private val expected = fixture["request"]
    private val key = AppearanceKey(UUID.fromString(expected["persona_id"].asString()), 7)
    private val approval = UUID.fromString(expected["approval_id"].asString())
    private val request = PortraitRequest(key, 1, approval, UUID.fromString(expected["input_ref"].asString()))
    private val store = InMemoryPortraitStore()
    private val writer = MockPersonaWriter(store)
    private val profile = AiProfileSpec(1, "fixture", null)
    private val appearance = Appearance("subject", "pose", "expression", "background")

    @Test
    fun commonFixtureUsesExactWireNamesAndOpaqueIds() {
        val api =
            PortraitContractV1 {
                assertEquals(expected, mapper.readTree(it))
                fixture["preview"].toString()
            }
        val result = api.prepare(request) as PortraitResult.Prepared
        assertEquals(fixture["preview"]["original_ref"].asString(), result.originalRef.toString())
        assertEquals(fixture["preview"]["profile_ref"].asString(), result.profileRef.toString())
        assertEquals(PortraitResult.Failure.LIMIT, PortraitContractV1 { fixture["fallback"].toString() }.prepare(request))
    }

    @Test
    fun savedReferenceBindsApprovalAndBothAttemptsWithoutChangingAppearance() {
        assertNull(store.inputRef(key))
        writer.saveAiUser(key, profile, appearance)
        val ref = requireNotNull(store.inputRef(key))
        writer.saveAiUser(key, profile, appearance)
        val attempts = mutableListOf<Int>()
        val api =
            PortraitContractV1 {
                val wire = mapper.readTree(it)
                assertEquals(ref.toString(), wire["input_ref"].asString())
                assertEquals(approval.toString(), wire["approval_id"].asString())
                val attempt = wire["attempt"].asInt()
                attempts.add(attempt)
                val input = store.resolve(ref)
                assertSame(appearance, input.appearance)
                assertEquals(if (attempt == 1) null else Defect.CROPPED_EARS_OR_HAT, input.correction)
                fixture[if (attempt == 1) "redraw" else "preview"].toString()
            }
        PortraitWorkflow(store, api) { id, _ -> Permission(store.inputRef(id) == ref, approval) }.processPending()
        assertEquals(listOf(1, 2), attempts)
        assertEquals(PortraitState.PRIVATE_REVIEW, store.state(key))
        val next = key.copy(appearanceVersion = 8)
        writer.saveAiUser(next, profile, appearance)
        assertNull(store.inputRef(key))
        assertNotEquals(ref, store.inputRef(next))
    }

    @Test
    fun lateFirstAndUnrelatedSecondClaimCannotCompleteRedraw() {
        writer.saveAiUser(key, profile, appearance)
        val grant = Permission(true, approval)
        val first = requireNotNull(store.claim(key, 1, grant))
        store.complete(first, PortraitResult.NeedsCorrection(Defect.TEXT))
        val second = requireNotNull(store.claim(key, 2, grant))
        assertEquals(first.inputRef, second.inputRef)
        assertNotEquals(first.claimId, second.claimId)
        val result = PortraitContractV1 { fixture["preview"].toString() }.prepare(second)
        store.complete(first, result)
        store.complete(PortraitRequest(key, 2, approval, second.inputRef), result)
        assertEquals(PortraitState.PROCESSING, store.state(key))
        assertNull(store.preview(key))
        assertEquals(Defect.TEXT, store.resolve(second.inputRef).correction)
        store.complete(second, result)
        assertSame(result, store.preview(key)?.portrait)
    }

    @Test
    fun knownFailuresAndDefectsRoundTripByName() {
        for (reason in PortraitResult.Failure.entries) {
            val api = PortraitContractV1 { """{"status":"default_notify","reason":"${reason.name}"}""" }
            assertEquals(reason, api.prepare(request))
        }
        for (defect in Defect.entries) {
            val api = PortraitContractV1 { """{"status":"redraw","defect":"${defect.name}"}""" }
            assertEquals(defect, (api.prepare(request) as PortraitResult.NeedsCorrection).defect)
        }
    }

    @Test
    fun ambiguousOrQuarantinedResponsesNeverBecomePreviews() {
        val preview = fixture["preview"].toString()
        val invalid =
            listOf(
                "null",
                "{",
                "$preview {}",
                preview.replace("private_preview", "quarantined"),
                preview.replace("private_preview", "unverified"),
                preview.replaceFirst("{", """{"quarantined":true,"""),
                preview.replaceFirst("{", """{"status":"unknown","""),
                preview.replace(fixture["preview"]["profile_ref"].asString(), "1-2-3-4-5"),
                """{"status":"private_preview"}""",
                """{"status":"redraw","defect":"OTHER"}""",
                """{"status":"default_notify","reason":"OTHER"}""",
            )
        for (body in invalid) {
            assertEquals(PortraitResult.Failure.UNKNOWN, PortraitContractV1 { body }.prepare(request))
        }
    }
}
