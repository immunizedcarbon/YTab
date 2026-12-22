plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
}

android {
    namespace = "de.ytab.core"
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
ksp { arg("room.schemaLocation", file("schemas").absolutePath) }
dependencies {
    api(libs.coroutines)
    api(libs.room.runtime)
    constraints {
        api(libs.sqlite)
        api(libs.atomicfu)
    }
    ksp(libs.room.compiler)
    implementation(libs.datastore)
    testImplementation(libs.junit)
    testRuntimeOnly(libs.launcher)
    testImplementation(libs.json)
}

tasks.withType<Test>().configureEach { useJUnitPlatform() }
