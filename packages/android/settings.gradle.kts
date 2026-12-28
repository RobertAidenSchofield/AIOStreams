pluginManagement {
    includeBuild("build-logic")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "aiostreams-android"

include(":app")
include(":bridge")
include(":logs")
include(":playback")
include(":libs")
include(":mpv")
include(":exoplayer")
include(":downloads")
include(":natives")
include(":renderer")

// Reference a separate Onda checkout. No private sources in this tree.
providers.gradleProperty("ondaRoot").orNull?.let { path ->
    val engine = file(path).resolve("android/engine")
    require(engine.resolve("build.gradle.kts").isFile()) { "ondaRoot must point to Onda-Player" }
    include(":ondaEngine")
    project(":ondaEngine").projectDir = engine
}
