import mihon.gradle.extensions.configureOfflineRobolectricSdk

plugins {
    alias(mihonx.plugins.android.library)
    alias(mihonx.plugins.compose)

    alias(mihonx.plugins.spotless)
    alias(libs.plugins.metro)
}

android {
    testOptions.unitTests.isIncludeAndroidResources = true
    namespace = "tachiyomi.presentation.widget"
}

configureOfflineRobolectricSdk()

dependencies {
    implementation(projects.core.common)
    implementation(projects.core.metro)
    implementation(projects.domain)
    implementation(projects.presentationCore)
    api(projects.i18n)
    api(projects.i18nNovel)

    implementation(libs.androidx.glance.appWidget)
    implementation(libs.material)

    implementation(libs.kotlinx.datetime)

    implementation(libs.coil.core)

    implementation(libs.metro.runtime)

    testImplementation(libs.bundles.test)
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.glance:glance-appwidget-testing:1.2.0")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
    testRuntimeOnly(libs.junit.platform.launcher)
}
