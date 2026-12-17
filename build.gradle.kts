plugins {
    kotlin("jvm") version "2.4.21" apply false
    kotlin("plugin.spring") version "2.4.21" apply false
    id("org.springframework.boot") version "4.2.0" apply false
    id("org.jetbrains.kotlinx.kover") version "0.9.11" apply false
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0" apply false
}

allprojects {
    group = "com.github.teamjegl"
    version = "0.1.0-SNAPSHOT"

    repositories {
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeGroup("com.github.teamjegl") }
        }
        mavenCentral()
    }
}
