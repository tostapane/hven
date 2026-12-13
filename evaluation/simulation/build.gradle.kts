// The simulated phone for tests and benchmarks. Only the debug app, the tests and the laptop runner use it.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core"))
}

// The simulated phones, so that tests and the app can start one by name. Scenarios send theirs whole.
sourceSets.main { resources.srcDir("../phones") }
