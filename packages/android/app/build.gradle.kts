plugins {
    id("aiostreams.android.application")
}

/** Copies the standalone web build under `web/`, beside the assets libraries bring. */
abstract class BundleWebApp : DefaultTask() {
    @get:InputDirectory
    abstract val source: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @get:Inject
    abstract val files: FileSystemOperations

    init {
        // The web build replaces the folder, which Gradle's file-system watching can miss.
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun bundle() {
        files.sync {
            from(source)
            into(output.dir("web"))
        }
    }
}

val bundleWebApp = tasks.register<BundleWebApp>("bundleWebApp") {
    source.set(rootDir.resolve("../web/dist-standalone"))
    output.set(layout.buildDirectory.dir("generated/webApp"))
}

val inspectable = providers.gradleProperty("aiostreams.inspectable").map(String::toBoolean).getOrElse(false)

val ondaRootPath = providers.gradleProperty("ondaRoot")
    .orElse(providers.environmentVariable("ONDA_ROOT"))
    .orNull
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
val withOnda = ondaRootPath != null
val ondaAbis = listOf("armeabi-v7a", "arm64-v8a")

android {
    sourceSets.getByName("main").assets.srcDir("../../core/src/builtins/m3u/sports-data")
    if (withOnda) {
        val root = rootProject.file(ondaRootPath!!)
        val jni = root.resolve("android/app/src/main/jniLibs")
        for (abi in ondaAbis) {
            for (library in listOf("libAetherNative.so", "libc++_shared.so")) {
                require(jni.resolve("$abi/$library").length() > 0L) {
                    "Missing $abi/$library under $jni. Run the Onda native build for both ARM targets."
                }
            }
        }
        defaultConfig.minSdk = 28
    }
    namespace = "io.github.viren070.aiostreams"

    defaultConfig {
        applicationId = "io.github.viren070.aiostreams"
        // CI names nightlies and counts builds; release-please keeps version.txt.
        versionName = providers.gradleProperty("aiostreams.version")
            .orElse(providers.fileContents(rootProject.layout.projectDirectory.file("version.txt")).asText.map(String::trim))
            .get()
        versionCode = providers.gradleProperty("aiostreams.versionCode").map(String::toInt).getOrElse(1)
        buildConfigField("String", "WEB_URL", "\"\"")
        val feed = providers.gradleProperty("aiostreams.updateFeed")
            .orElse(providers.environmentVariable("AIOSTREAMS_UPDATE_FEED"))
            .getOrElse("https://github.com/RobertAidenSchofield/AIOStreams/releases/download")
        val updateChannelPrefix = providers.gradleProperty("aiostreams.updateChannelPrefix")
            .orElse(providers.environmentVariable("AIOSTREAMS_UPDATE_CHANNEL_PREFIX"))
            .getOrElse(if (withOnda) "android-onda" else "android")
        val allowDebugUpdates = providers.gradleProperty("aiostreams.allowUpdates")
            .map(String::toBoolean)
            .getOrElse(false)
        buildConfigField("String", "UPDATE_FEED", "\"$feed\"")
        buildConfigField("String", "UPDATE_CHANNEL_PREFIX", "\"$updateChannelPrefix\"")
        buildConfigField("boolean", "WITH_ONDA", "$withOnda")
        buildConfigField("boolean", "ALLOW_UPDATES", "$allowDebugUpdates")
        resValue("string", "app_name", "AIOStreams")
        buildConfigField("boolean", "INSPECTABLE", "$inspectable")
    }

    // One APK per processor: libmpv for all of them would quadruple the download.
    splits {
        abi {
            isEnable = true
            reset()
            if (withOnda) include(*ondaAbis.toTypedArray()) else include(*shippedAbis.toTypedArray())
            isUniversalApk = false
        }
    }

    packaging {
        // Onda and the mpv AAR both ship the C++ runtime. Keep the app copy from NDK r30.
        if (withOnda) jniLibs.pickFirsts.add("**/libc++_shared.so")
        // Android unpacks compressed ones beside the APK, so they take more room once installed.
        jniLibs.useLegacyPackaging =
            providers.gradleProperty("aiostreams.compressLibs").map(String::toBoolean).getOrElse(false)
    }

    signingConfigs {
        create("release") {
            providers.environmentVariable("ANDROID_KEYSTORE").orNull?.let { keystore ->
                storeFile = file(keystore)
                storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        debug {
            // Beside a released copy, which a differently signed build can't replace.
            applicationIdSuffix = if (withOnda) ".onda.debug" else ".debug"
            resValue("string", "app_name", if (withOnda) "AIOStreams Onda" else "AIOStreams Debug")
            val webUrl = providers.gradleProperty("aiostreams.webUrl").getOrElse("")
            buildConfigField("String", "WEB_URL", "\"$webUrl\"")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release").takeIf { it.storeFile != null }
            isProfileable = inspectable
            buildConfigField("boolean", "ALLOW_UPDATES", "true")
        }
    }

    buildFeatures {
        buildConfig = true
        resValues = true
    }
}

androidComponents {
    onVariants { variant ->
        variant.sources.kotlin?.addStaticSourceDirectory(
            if (withOnda) "src/withOnda/kotlin" else "src/withoutOnda/kotlin"
        )
        if (withOnda) {
            val root = rootProject.file(ondaRootPath!!)
            variant.sources.jniLibs?.addStaticSourceDirectory(root.resolve("android/app/src/main/jniLibs").absolutePath)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(bundleWebApp, BundleWebApp::output)
    }
}

dependencies {
    implementation(project(":bridge"))
    implementation(project(":logs"))
    implementation(project(":playback"))
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.kotlinx.coroutines.android)
    if (withOnda) {
        implementation(project(":ondaEngine"))
    }
    implementation(project(":mpv"))
    implementation(project(":exoplayer"))
    implementation(project(":downloads"))
    implementation(project(":natives"))
    implementation(project(":renderer"))
    implementation(libs.androidx.activity)
    implementation(libs.androidx.core)
    implementation(libs.androidx.media3.datasource)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.tvprovider)
    implementation(libs.androidx.webkit)
    implementation(libs.okhttp)
    implementation(libs.xz)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
