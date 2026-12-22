// Fixed build IDs keep all AndroidX snapshots on the same source revision.
pluginManagement {
    repositories {
        maven("https://androidx.dev/studio/builds/17312348/artifacts/artifacts/repository") {
            content { includeVersionByRegex("com\\.android(\\..*)?|androidx\\.databinding", ".*", ".*-dev.*") }
        }
        maven("https://packages.jetbrains.team/maven/p/kt/dev") {
            content { includeVersionByRegex("org\\.jetbrains\\.kotlin(\\..*)?", ".*", ".*-dev-.*") }
        }
        maven("https://central.sonatype.com/repository/maven-snapshots") {
            content { includeGroup("com.google.devtools.ksp") }
            mavenContent { snapshotsOnly() }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://androidx.dev/snapshots/builds/17312323/artifacts/repository") {
            mavenContent { snapshotsOnly() }
            content { includeGroupByRegex("androidx\\..*") }
        }
        maven("https://androidx.dev/studio/builds/17312348/artifacts/artifacts/repository") {
            content { includeVersionByRegex("com\\.android(\\..*)?|androidx\\.databinding", ".*", ".*-dev.*") }
        }
        maven("https://packages.jetbrains.team/maven/p/kt/dev") {
            content { includeVersionByRegex("org\\.jetbrains\\.kotlin(\\..*)?", ".*", ".*-dev-.*") }
        }
        maven("https://central.sonatype.com/repository/maven-snapshots") {
            content {
                includeGroup("com.google.devtools.ksp")
                includeGroup("com.squareup.okhttp3")
                includeGroup("com.squareup.okio")
                includeGroup("io.coil-kt.coil3")
                includeGroupByRegex("org\\.junit(\\..*)?")
            }
            mavenContent { snapshotsOnly() }
        }
        google()
        mavenCentral()
    }
}
rootProject.name = "YTab"
include(":app", ":core-model", ":engine-youtube", ":engine-playback", ":engine-cast")
