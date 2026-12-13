// Shared quality settings for every module. Applied after each module's plugins block.
val detektCli by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    detektCli("io.gitlab.arturbosch.detekt:detekt-cli:1.23.8:all")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

val detekt by tasks.registering(JavaExec::class) {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    classpath = detektCli
    mainClass.set("io.gitlab.arturbosch.detekt.cli.Main")
    args(
        "--input",
        "src",
        "--config",
        rootProject.file("config/detekt.yml").path,
        "--build-upon-default-config",
    )
}

tasks.named("check") {
    dependsOn(detekt, "koverVerify")
}
