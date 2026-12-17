plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
    id("org.jetbrains.kotlinx.kover")
    id("org.jlleitschuh.gradle.ktlint")
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        javaParameters.set(true)
    }
}

dependencies {
    api(platform("com.github.teamjegl:common-bom:0.1.0-SNAPSHOT"))
    api("com.github.teamjegl:common-core")
    api("org.springframework.boot:spring-boot-starter-webmvc")
    api("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server")
    api("org.jetbrains.kotlin:kotlin-reflect")
    api("tools.jackson.module:jackson-module-kotlin")

    testFixturesImplementation(platform("com.github.teamjegl:common-bom:0.1.0-SNAPSHOT"))
    testFixturesImplementation("com.nimbusds:nimbus-jose-jwt")
    testFixturesImplementation("org.testcontainers:testcontainers-postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

ktlint {
    version.set("1.8.0")
}

kover {
    useJacoco("0.8.14")
}

apply(from = rootProject.file("gradle/service.gradle.kts"))
