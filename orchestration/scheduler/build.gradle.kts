plugins {
    alias(libs.plugins.android.library)
}

apply(from = "${rootDir}/gradle/shared/android-config.gradle")

android {
    namespace = "com.nexus.orchestration.scheduler"
}
