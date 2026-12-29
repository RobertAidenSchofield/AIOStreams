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

// Reference a separate Onda checkout via -PondaRoot or ONDA_ROOT env var. No private sources in this tree.
val ondaRootPath = providers.gradleProperty("ondaRoot")
    .orElse(providers.environmentVariable("ONDA_ROOT"))
    .orNull
    ?.trim()
    ?.takeIf { it.isNotEmpty() }

ondaRootPath?.let { path ->
    val engine = file(path).resolve("android/engine")
    require(engine.resolve("build.gradle.kts").isFile()) { "ondaRoot/ONDA_ROOT must point to Onda-Player ($path)" }
    include(":ondaEngine")
}
