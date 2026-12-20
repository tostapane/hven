// Declares plugin versions once for the whole project (modules apply them) and makes every jar reproducible.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
}

// Jars without timestamps, in a fixed order: the same sources always give the same files, so a run's build hash
// (evaluation/scripts/laptop_test.py) survives a rebuild in a fresh session.
subprojects {
    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
}
