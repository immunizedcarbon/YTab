plugins { alias(libs.plugins.android.library) }
android {
    namespace = "de.ytab.cast"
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
    implementation(project(":engine-youtube"))
    implementation(libs.castwire)
    implementation(libs.serialization)
    testImplementation(libs.junit)
    testRuntimeOnly(libs.launcher)
}

tasks.withType<Test>().configureEach { useJUnitPlatform() }
