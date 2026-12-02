import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `maven-publish`
}

group = "veeci.practicing"

// CI publishes 1.0.<run number> to GitHub Packages. Local builds stay a snapshot.
version = providers.gradleProperty("protocolVersion").getOrElse("1.0.0-SNAPSHOT")

kotlin {
    jvmToolchain(21)
    // The Android SDK compiles for Java 17, so the published classes must too.
    compilerOptions { jvmTarget = JvmTarget.JVM_17 }
}

java {
    // Also sets the Gradle attribute that a Java 17 consumer checks when it resolves this library.
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

dependencies {
    // Part of this library's public API (ProtocolJson is a Json), so consumers get it too.
    api(libs.kotlinx.serialization.json)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "rts-protocol"
            from(components["java"])
        }
    }
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/Veeci/RouteTrackingServer")
            credentials {
                username = System.getenv("GITHUB_ACTOR")
                password = System.getenv("GITHUB_TOKEN")
            }
        }
    }
}

testing {
    suites {
        val test by getting(JvmTestSuite::class) {
            useJUnitJupiter(libs.versions.junit)
            dependencies {
                implementation(libs.kotest.assertions)
                implementation(libs.json.schema.validator)
            }
        }
    }
}
