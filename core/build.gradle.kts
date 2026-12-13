// The assistant's logic, shared by the Android app and the laptop. commonMain is portable; jvmMain needs Java.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    jvm {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }
    // Only on request, because it downloads a 1.8 GB compiler: proves that commonMain doesn't need Java.
    // ./gradlew -Pportability :core:linuxX64Test
    if (providers.gradleProperty("portability").isPresent) linuxX64()

    sourceSets {
        commonMain.dependencies { api(libs.kotlinx.serialization.json) }
        commonTest.dependencies { implementation(kotlin("test")) }
        jvmTest.dependencies {
            implementation(libs.junit)
            implementation(project(":simulation"))
        }
    }
}

// So that ./gradlew test runs these tests too.
tasks.register("test") { dependsOn("jvmTest") }
