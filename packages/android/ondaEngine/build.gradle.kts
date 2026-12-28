plugins {
    id("aiostreams.android.library")
}

// Use this build's Android plugin and version catalog without editing the private checkout.
val engineRoot = rootProject.file(providers.gradleProperty("ondaRoot").get()).resolve("android/engine")
android {
    namespace = "com.robertschofield.onda.engine"
    defaultConfig {
        minSdk = 28
        consumerProguardFiles(engineRoot.resolve("consumer-rules.pro"))
    }
    sourceSets.getByName("main").kotlin.srcDir(engineRoot.resolve("src/main/java"))
}

dependencies {
    api(libs.androidx.media3.exoplayer)
    api(libs.androidx.media3.exoplayer.hls)
    implementation(libs.kotlinx.coroutines.android)
}
