package com.github.teamjegl.ai.agent.web

import com.github.teamjegl.ai.agent.provisioning.AiProfileSpec
import com.github.teamjegl.ai.agent.provisioning.AiUserProvisioner
import com.github.teamjegl.ai.agent.provisioning.AiUserProvisioning
import com.github.teamjegl.ai.agent.provisioning.ProvisioningProblem
import com.github.teamjegl.ai.agent.provisioning.ProvisioningRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode

/**
 * AMC-U1 admin API (`ai.agent:admin`, ADMIN + MFA). Repeating a request with the same provisioningKey and
 * profile resumes an interrupted provisioning; a READY key returns the same AI user.
 */
@RestController
class ProvisioningController(
    private val provisioner: AiUserProvisioner,
) {
    @PostMapping("/api/v1/admin/ai/user-provisionings")
    fun provision(
        @RequestBody body: JsonNode,
    ): Map<String, Any?> {
        val fields = RequestFields(body, setOf("provisioningKey", "approvedConfigVersion", "nickname", "bio"))
        val request =
            ProvisioningRequest(
                fields.matching("provisioningKey", KEY),
                AiProfileSpec(
                    fields.positiveLong("approvedConfigVersion"),
                    fields.matching("nickname", NICKNAME),
                    fields.optionalText("bio", MAX_BIO),
                ),
            )
        fields.check()
        return view(provisioner.provision(request))
    }

    @GetMapping("/api/v1/admin/ai/user-provisionings")
    fun get(
        @RequestParam provisioningKey: String,
    ): Map<String, Any?> {
        if (!KEY.matches(provisioningKey)) throw ProvisioningProblem.notFound()
        return view(provisioner.get(provisioningKey))
    }

    private fun view(row: AiUserProvisioning): Map<String, Any?> =
        linkedMapOf(
            "provisioningKey" to row.key,
            "status" to row.status.name,
            "userId" to row.accountId?.toString(),
            "approvedConfigVersion" to row.profile.approvedConfigVersion,
            "nickname" to row.profile.nickname,
            "attempts" to row.attempts,
            "lastErrorCode" to row.lastErrorCode,
            "suspended" to provisioner.suspended(row),
            "failedStep" to row.failedStep?.name,
            "nextAttemptAt" to row.nextAttemptAt.toString(),
            "readyAt" to row.readyAt?.toString(),
        )

    private companion object {
        /** auth-service `ProvisionAiAccount.provisioningKey`. */
        val KEY = Regex("^[A-Za-z0-9._:@/-]{1,128}$")

        /** user-service `AiProfileUpsertRequest.nickname` (Q-05). */
        val NICKNAME = Regex("^[가-힣A-Za-z0-9_]{2,20}$")
        const val MAX_BIO = 1000
    }
}
