plugins {
    alias(libs.plugins.android.library)
}

apply(from = "${rootDir}/gradle/shared/android-config.gradle")

android {
    namespace = "com.nexus.storage.saf"

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(project(":core:models"))
    implementation(project(":core:storage-api"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric.test)
}
