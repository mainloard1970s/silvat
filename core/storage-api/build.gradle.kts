plugins {
    alias(libs.plugins.android.library)
}

apply(from = "${rootDir}/gradle/shared/android-config.gradle")

android {
    namespace = "com.nexus.core.storageapi"
}

dependencies {
    implementation(project(":core:models"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
}
