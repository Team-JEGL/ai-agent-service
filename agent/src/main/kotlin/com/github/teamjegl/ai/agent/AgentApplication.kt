package com.github.teamjegl.ai.agent

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.scheduling.annotation.EnableScheduling
import java.time.Clock

/** AI Agent entry point (D-V41-26). Runs separately from the Gateway entry point. */
@SpringBootApplication(
    proxyBeanMethods = false,
    scanBasePackages = ["com.github.teamjegl.ai.agent", "com.github.teamjegl.ai.shared"],
)
@ConfigurationPropertiesScan
@EnableScheduling
class AgentApplication {
    @Bean
    fun clock(): Clock = Clock.systemUTC()
}

@Suppress("SpreadOperator")
fun main(args: Array<String>) {
    runApplication<AgentApplication>(*args)
}
