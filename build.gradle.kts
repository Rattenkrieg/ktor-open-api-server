plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.maven.publish)
    alias(libs.plugins.versions)
}

fun isNonStable(version: String): Boolean {
    val stableKeyword = listOf("RELEASE", "FINAL", "GA").any { version.uppercase().contains(it) }
    val regex = "^[0-9,.v-]+(-r)?$".toRegex()
    val isStable = stableKeyword || regex.matches(version)
    return isStable.not()
}

tasks.withType<com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask> {
    rejectVersionIf {
        isNonStable(candidate.version)
    }
}

group = "io.github.rattenkrieg"
version = "0.1.0-SNAPSHOT"

sourceSets {
    create("testOpenApi") {
        compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output
        runtimeClasspath += sourceSets.main.get().output + sourceSets.test.get().output
    }
}

configurations.named("testOpenApiImplementation") {
    extendsFrom(configurations.testImplementation.get())
}
configurations.named("testOpenApiRuntimeOnly") {
    extendsFrom(configurations.testRuntimeOnly.get())
}

dependencies {
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.auth)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.kotlin.reflect)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.server.forwarded.header)
    testImplementation(libs.ktor.server.status.pages)
    testImplementation(libs.kotest.runner.junit5)
    testImplementation(libs.kotest.assertions.core)

    "testOpenApiImplementation"(libs.openapi.generator)
}

tasks.test {
    useJUnitPlatform()
}

val testOpenApi = tasks.register<Test>("testOpenApi") {
    testClassesDirs = sourceSets["testOpenApi"].output.classesDirs
    classpath = sourceSets["testOpenApi"].runtimeClasspath
    useJUnitPlatform()
}

// the generator round trip is the only coverage of the produced spec, so check must run it:
// otherwise a build passes while an openapi-generator bump breaks generation
tasks.check {
    dependsOn(testOpenApi)
}


kotlin {
    jvmToolchain(21)
}

mavenPublishing {
    publishToMavenCentral()
    signAllPublications()

    coordinates(group.toString(), "ktor-open-api-server", version.toString())

    pom {
        name.set("Ktor Open API Server")
        description.set("Type-safe request/response handling for Ktor with automatic OpenAPI 3.1 spec generation")
        url.set("https://github.com/Rattenkrieg/ktor-open-api-server")

        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/licenses/MIT")
            }
        }

        developers {
            developer {
                id.set("rattenkrieg")
                name.set("Sergey")
                url.set("https://github.com/Rattenkrieg")
            }
        }

        scm {
            connection.set("scm:git:https://github.com/Rattenkrieg/ktor-open-api-server.git")
            developerConnection.set("scm:git:ssh://git@github.com:Rattenkrieg/ktor-open-api-server.git")
            url.set("https://github.com/Rattenkrieg/ktor-open-api-server")
        }
    }
}
