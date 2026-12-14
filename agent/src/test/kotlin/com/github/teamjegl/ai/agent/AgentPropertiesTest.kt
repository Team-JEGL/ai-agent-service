package com.github.teamjegl.ai.agent

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Duration

class AgentPropertiesTest {
    @Test
    fun `task permitTtl defaults to 2s and accepts values up to 5s`() {
        assertThat(AgentProperties.Task().permitTtl).isEqualTo(Duration.ofSeconds(2))
        assertThat(AgentProperties.Task(permitTtl = Duration.ofMillis(1)).permitTtl).isEqualTo(Duration.ofMillis(1))
        assertThat(AgentProperties.Task(permitTtl = Duration.ofSeconds(2)).permitTtl).isEqualTo(Duration.ofSeconds(2))
        assertThat(AgentProperties.Task(permitTtl = Duration.ofSeconds(5)).permitTtl)
            .isEqualTo(AgentProperties.Task.MAX_PERMIT_TTL)
    }

    @Test
    fun `task permitTtl rejects non-positive durations and values above 5s`() {
        listOf(
            Duration.ZERO,
            Duration.ofMillis(-1),
            Duration.ofSeconds(1).negated(),
            AgentProperties.Task.MAX_PERMIT_TTL.plusMillis(1),
            AgentProperties.Task.MAX_PERMIT_TTL.plusSeconds(1),
            Duration.ofSeconds(10),
        ).forEach { invalid ->
            assertThatThrownBy { AgentProperties.Task(permitTtl = invalid) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("permitTtl")
        }
    }
}
