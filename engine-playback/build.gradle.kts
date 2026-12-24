plugins { alias(libs.plugins.android.library) }
android {
    namespace = "de.ytab.playback"
    compileSdk {
        version = release(libs.versions.sdkMajor.get().toInt()) {
            minorApiLevel = libs.versions.sdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.buildTools.get()
    defaultConfig { minSdk = libs.versions.minSdk.get().toInt() }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    api(project(":engine-youtube"))
    api(project(":engine-cast"))
    api(libs.media3.player)
    api(libs.media3.session)
    implementation(libs.lifecycle.process)
    implementation(libs.media3.dash)
    implementation(libs.media3.hls)
    implementation(libs.media3.muxer)
    testImplementation(libs.junit)
    testRuntimeOnly(libs.launcher)
}

tasks.withType<Test>().configureEach { useJUnitPlatform() }
