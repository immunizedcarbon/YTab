plugins { alias(libs.plugins.android.library) }

android {
    namespace = "de.ytab.youtube"
    compileSdk {
        version = release(libs.versions.sdkMajor.get().toInt()) {
            minorApiLevel = libs.versions.sdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.buildTools.get()
    buildFeatures { buildConfig = true }
    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        val webClientKey = providers.gradleProperty("ytabWebClientKey").orNull
        require(webClientKey != null && webClientKey.matches(Regex("[A-Za-z0-9_-]{39}"))) {
            "Set ytabWebClientKey to the public web client identifier described in README.md"
        }
        buildConfigField("String", "WEB_CLIENT_KEY", "\"$webClientKey\"")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core-model"))
    api(libs.okhttp)
    api(libs.okio)
    api(libs.media3.datasource)
    implementation(libs.media3.okhttp)
    implementation(libs.conscrypt)
    implementation(libs.quickjs)
    testImplementation(libs.junit)
    testRuntimeOnly(libs.launcher)
    testImplementation(libs.json)
}

tasks.withType<Test>().configureEach { useJUnitPlatform() }
