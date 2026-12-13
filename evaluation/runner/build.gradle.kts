// The laptop runner for evaluation/scripts/laptop_test.py: Hven's agent and native code with the simulated phone, without a screen.
// ./gradlew :evaluation:installDist puts the jars in build/install/evaluation/lib and libhven.so in build/native.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

application {
    mainClass.set("io.github.tostapane.hven.RunnerKt")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":simulation"))
}

// The native library for this computer. CMake itself skips what hasn't changed. Ordinary builds and tests don't need it.
val configureNative = tasks.register<Exec>("configureNative") {
    commandLine("cmake", "-S", file("../../inference"), "-B", file("build/native"), "-DCMAKE_BUILD_TYPE=Release")
}
val buildNative = tasks.register<Exec>("buildNative") {
    dependsOn(configureNative)
    commandLine("cmake", "--build", file("build/native"), "--target", "hven", "--parallel", "4")
}
tasks.installDist { dependsOn(buildNative) }
