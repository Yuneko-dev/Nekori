import com.android.build.api.variant.ApplicationVariant
import com.android.build.api.variant.BuildConfigField
import com.google.firebase.crashlytics.buildtools.gradle.CrashlyticsExtension
import mihon.gradle.Config
import mihon.gradle.getCurrentTime
import mihon.gradle.getLatestCommitCount
import mihon.gradle.getLatestCommitSha
import mihon.gradle.getLatestCommitTime
import mihon.gradle.tasks.ReplaceShortcutsPlaceholderTask
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.LocalState
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.FileInputStream
import java.util.Properties
import javax.inject.Inject
import kotlin.io.encoding.Base64

abstract class GenerateShippedJsLicenses @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    init {
        doNotTrackState("The generator reads the current JavaScript package trees.")
    }

    @get:InputFile
    abstract val metroSourcemap: RegularFileProperty

    @get:InputFile
    abstract val readerMetafile: RegularFileProperty

    @get:InputFile
    abstract val generatorScript: RegularFileProperty

    @get:InputFile
    abstract val licenseTemplate: RegularFileProperty

    @get:InputDirectory
    abstract val devToolsAssets: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Internal
    abstract val workingDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        execOperations.exec {
            workingDir = workingDirectory.get().asFile
            commandLine(
                "node",
                generatorScript.get().asFile.absolutePath,
                "--metro-sourcemap",
                metroSourcemap.get().asFile.absolutePath,
                "--reader-metafile",
                readerMetafile.get().asFile.absolutePath,
                "--license-template",
                licenseTemplate.get().asFile.absolutePath,
                "--devtools-assets",
                devToolsAssets.get().asFile.absolutePath,
                "--output",
                outputDir.file("raw/aboutlibraries_js.json").get().asFile.absolutePath,
            )
        }
    }
}

abstract class BuildReaderRuntimeAssets @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDirectory: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val packageFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:OutputFile
    abstract val metafile: RegularFileProperty

    @get:Internal
    abstract val workingDirectory: DirectoryProperty

    @get:Internal
    abstract val buildScript: RegularFileProperty

    @TaskAction
    fun build() {
        execOperations.exec {
            workingDir = workingDirectory.get().asFile
            commandLine(
                "node",
                buildScript.get().asFile.absolutePath,
                "--android-assets",
                outputDir.get().asFile.absolutePath,
                "--metafile",
                metafile.get().asFile.absolutePath,
            )
        }
    }
}

abstract class PrepareDevToolsAssets @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:InputFile
    abstract val lockFile: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val scripts: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:LocalState
    abstract val cacheDir: DirectoryProperty

    @get:Internal
    abstract val workingDirectory: DirectoryProperty

    @get:Internal
    abstract val prepareScript: RegularFileProperty

    @TaskAction
    fun prepare() {
        execOperations.exec {
            workingDir = workingDirectory.get().asFile
            commandLine(
                "node",
                prepareScript.get().asFile.absolutePath,
                lockFile.get().asFile.absolutePath,
                outputDir.get().asFile.absolutePath,
                cacheDir.get().asFile.absolutePath,
            )
        }
    }
}

abstract class BuildBrowserAdBlock @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:org.gradle.api.tasks.Input
    abstract val abis: org.gradle.api.provider.Property<String>

    @get:org.gradle.api.tasks.Input
    abstract val ndkVersion: org.gradle.api.provider.Property<String>

    @get:org.gradle.api.tasks.Input
    abstract val offline: org.gradle.api.provider.Property<Boolean>

    @get:Internal
    abstract val ndkDirectory: DirectoryProperty

    @get:Internal
    abstract val workingDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val jniDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val assetsDirectory: DirectoryProperty

    @get:LocalState
    abstract val cargoTargetDirectory: DirectoryProperty

    @TaskAction
    fun build() {
        val root = workingDirectory.get().asFile
        execOperations.exec {
            workingDir(root)
            commandLine(
                "node", root.resolve("build.mjs").absolutePath,
                "--ndk", ndkDirectory.get().asFile.absolutePath,
                "--abis", abis.get(),
                "--jni", jniDirectory.get().asFile.absolutePath,
                "--assets", assetsDirectory.get().asFile.absolutePath,
                "--target", cargoTargetDirectory.get().asFile.absolutePath,
            )
            if (offline.get()) args("--offline")
        }
    }
}

plugins {
    alias(mihonx.plugins.android.application)
    alias(mihonx.plugins.compose)
    alias(mihonx.plugins.spotless)

    alias(libs.plugins.aboutLibraries)
    alias(libs.plugins.androidx.baselineProfile)
    alias(libs.plugins.metro)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.apollo)

    // Only the application module gets JS bundling, autolinking and resource handling — applying
    // this plugin to a library module registers codegen and nothing else (ReactPlugin.kt:63-105).
    id("com.facebook.react")
}

// The npm root is js-runtime/, not the Gradle root, so every path the plugin would normally infer has to be stated.
react {
    val jsRuntime = rootProject.layout.projectDirectory.dir("js-runtime")

    root.set(jsRuntime)
    reactNativeDir.set(jsRuntime.dir("node_modules/react-native"))
    codegenDir.set(jsRuntime.dir("node_modules/@react-native/codegen"))
    cliFile.set(jsRuntime.file("node_modules/react-native/cli.js"))
    entryFile.set(jsRuntime.file("src/index.ts"))

    // Bundle for debug builds too. The default leaves debug variants expecting a Metro dev server;
    // this app has no React UI to hot-reload, so shipping the bundle keeps the device standalone.
    debuggableVariants.set(emptyList<String>())

    autolinkLibrariesWithApp()
}

// React Native excludes node_modules from ordinary inputs; track the pinned API package explicitly.
tasks.matching { it.name.startsWith("createBundle") && it.name.endsWith("JsAndAssets") }.configureEach {
    inputs.dir(rootProject.layout.projectDirectory.dir("js-runtime/node_modules/@nekori/api/src"))
    inputs.file(rootProject.layout.projectDirectory.file("js-runtime/node_modules/@nekori/api/package.json"))
}

if (Config.includeTelemetry) {
    pluginManager.apply {
        apply(libs.plugins.google.services.get().pluginId)
        apply(libs.plugins.firebase.crashlytics.get().pluginId)
    }
}

val supportedAbis = providers.gradleProperty("reactNativeArchitectures").get().split(",")

val buildBrowserAdBlock = tasks.register<BuildBrowserAdBlock>("buildBrowserAdBlock") {
    val nativeDirectory = layout.projectDirectory.dir("tools/browser-adblock")
    sources.from(
        fileTree(nativeDirectory) {
            include(
                "Cargo.toml",
                "Cargo.lock",
                "rust-toolchain.toml",
                "*.mjs",
                "lists.lock.json",
                "src/**",
                "license-notices/**",
            )
        },
    )
    sources.from(fileTree(layout.projectDirectory.dir("src/main/assets/browser-adblock")))
    abis.set(supportedAbis.joinToString(","))
    ndkVersion.set(mihonx.versions.android.ndk)
    offline.set(gradle.startParameter.isOffline)
    ndkDirectory.set(androidComponents.sdkComponents.ndkDirectory)
    workingDirectory.set(nativeDirectory)
    jniDirectory.set(layout.buildDirectory.dir("generated/browser-adblock/jniLibs"))
    assetsDirectory.set(layout.buildDirectory.dir("generated/browser-adblock/assets"))
    cargoTargetDirectory.set(layout.buildDirectory.dir("browser-adblock/target"))
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val localPropertiesFile = rootProject.file("local.properties")
val localProperties = Properties().apply {
    if (localPropertiesFile.exists()) {
        FileInputStream(localPropertiesFile).use(::load)
    }
}

fun escapeBuildConfigString(value: String): String =
    value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

fun googleDriveSecret(propertyKey: String, envKey: String): String {
    val fromLocal = localProperties.getProperty(propertyKey).orEmpty().trim()
    if (fromLocal.isNotEmpty()) return fromLocal
    return System.getenv(envKey).orEmpty().trim()
}

val googleDriveClientId = googleDriveSecret("google.drive.client.id", "GOOGLE_DRIVE_CLIENT_ID")
val googleDriveClientSecret = googleDriveSecret("google.drive.client.secret", "GOOGLE_DRIVE_CLIENT_SECRET")
// Google Android OAuth custom-scheme redirect: com.googleusercontent.apps.<clientId>:/oauth2redirect
val googleDriveClientIdPrefix = googleDriveClientId.removeSuffix(".apps.googleusercontent.com")
val googleDriveRedirectScheme = if (googleDriveClientIdPrefix.isNotEmpty()) {
    "com.googleusercontent.apps.$googleDriveClientIdPrefix"
} else {
    "app.yuneko.nekori.google.oauth"
}
val googleDriveRedirectUri = "$googleDriveRedirectScheme:/oauth2redirect"

android {
    namespace = "eu.kanade.tachiyomi"

    defaultConfig {
        applicationId = "app.yuneko.nekori"

        versionCode = 14
        versionName = "0.1.3"

        buildConfigField("boolean", "TELEMETRY_INCLUDED", "${Config.includeTelemetry}")
        buildConfigField("boolean", "UPDATER_ENABLED", "${Config.enableUpdater}")
        // Supplied via local.properties (gitignored) or GOOGLE_DRIVE_CLIENT_* env vars.
        buildConfigField("String", "GOOGLE_DRIVE_CLIENT_ID", "\"${escapeBuildConfigString(googleDriveClientId)}\"")
        buildConfigField(
            "String",
            "GOOGLE_DRIVE_CLIENT_SECRET",
            "\"${escapeBuildConfigString(googleDriveClientSecret)}\"",
        )
        buildConfigField(
            "String",
            "GOOGLE_DRIVE_REDIRECT_URI",
            "\"${escapeBuildConfigString(googleDriveRedirectUri)}\"",
        )
        manifestPlaceholders["GOOGLE_DRIVE_REDIRECT_SCHEME"] = googleDriveRedirectScheme

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    if (System.getenv("NEKORI_GITHUB_RELEASE").toBoolean() &&
        System.getenv("GITHUB_REPOSITORY_OWNER") == "Yuneko-dev"
    ) {
        val tempStoreFile = file(System.getenv("RUNNER_TEMP")).resolve("nekori.keystore")

        val storeFileBytes = System.getenv("storeFileBase64").filter {
            !it.isWhitespace() && it != '"'
        }.let(Base64::decode)
        tempStoreFile.outputStream().use { it.write(storeFileBytes) }

        signingConfigs {
            named("debug") {
                storeFile = tempStoreFile
                storePassword = System.getenv("storePassword")
                keyAlias = System.getenv("keyAlias")
                keyPassword = System.getenv("keyPassword")
            }
        }
    } else if (keystorePropertiesFile.exists()) {
        val keystoreProperties = FileInputStream(keystorePropertiesFile).use { Properties().apply { load(it) } }

        signingConfigs {
            named("debug") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        val debug = getByName("debug") {
            // Destructive reader fixtures must never share storage with a developer's library.
            applicationIdSuffix = if (providers.gradleProperty("upstreamQa").orNull == "true") {
                ".dev.upstreamqa"
            } else {
                ".dev"
            }
            isPseudoLocalesEnabled = true
        }
        val release = getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true

            signingConfig = debug.signingConfig

            isProfileable = true

            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }

        val commonMatchingFallbacks = listOf(release.name)

        create("nightly") {
            initWith(release)

            applicationIdSuffix = ".nightly"

            signingConfig = debug.signingConfig

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }
        create("benchmark") {
            initWith(release)

            versionNameSuffix = "-benchmark"
            applicationIdSuffix = ".benchmark"

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }

        if (Config.includeTelemetry) {
            configureEach {
                configure<CrashlyticsExtension> {
                    mappingFileUploadEnabled = Config.uploadCrashlyticsMapping
                }
            }
        }
    }

    sourceSets {
        getByName("benchmark").res.directories.add("src/debug/res")
    }

    splits {
        abi {
            isEnable = true
            isUniversalApk = true
            reset()
            include(*supportedAbis.toTypedArray())
        }
    }

    packaging {
        jniLibs {
            // ABI splits do not filter transitive native libraries out of the universal APK.
            excludes += "**/x86/**"

            // Fresco's native image codecs. They arrive transitively through react-android because
            // `CoreReactPackage` registers `ImageLoaderModule` for rendering `<Image>`, and this
            // process renders no React UI at all — no ReactRootView, no Fabric surface. Dropping
            // the libraries rather than excluding the Gradle dependency keeps `fbcore` on the
            // classpath, which React Native itself needs for `FLog`.
            excludes += listOf(
                "libimagepipeline",
                "libnative-filters",
                "libnative-imagetranscoder",
            )
                .map { "**/$it.so" }

            keepDebugSymbols += listOf(
                "libandroidx.graphics.path",
                "libarchive-jni",
                "libconscrypt_jni",
                "libsqlite3x",
            )
                .map { "**/$it.so" }
        }
        resources {
            excludes += setOf(
                "kotlin-tooling-metadata.json",
                "LICENSE.txt",
                "META-INF/**/*.properties",
                "META-INF/**/LICENSE.txt",
                "META-INF/*.properties",
                "META-INF/DEPENDENCIES",
                "META-INF/INDEX.LIST",
                "META-INF/LICENSE",
                "META-INF/NOTICE",
                "META-INF/README.md",
            )
        }
    }

    dependenciesInfo {
        includeInApk = Config.includeDependencyInfo
        includeInBundle = Config.includeDependencyInfo
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.animation.ExperimentalAnimationApi",
            "-opt-in=androidx.compose.animation.graphics.ExperimentalAnimationGraphicsApi",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
            "-opt-in=androidx.compose.foundation.layout.ExperimentalLayoutApi",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "-opt-in=androidx.compose.ui.ExperimentalComposeUiApi",
            "-opt-in=coil3.annotation.ExperimentalCoilApi",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=kotlinx.coroutines.FlowPreview",
            "-opt-in=kotlinx.coroutines.InternalCoroutinesApi",
            "-opt-in=kotlinx.serialization.ExperimentalSerializationApi",
        )
    }
}

baselineProfile {
    baselineProfileOutputDir = "baselineProfiles"
    mergeIntoMain = true
}

dependencies {
    baselineProfile(projects.baselineProfile)

    implementation(projects.i18n)
    implementation(projects.i18nNovel)
    implementation(projects.icons.customMaterialSymbols)
    implementation(projects.icons.materialSymbols)
    implementation(projects.icons.simpleIcons)
    implementation(projects.core.archive)
    implementation(projects.core.common)
    implementation(projects.core.metro)
    implementation(projects.coreMetadata)
    implementation(projects.sourceApi)
    implementation(projects.sourceLocal)
    implementation(projects.data)
    implementation(projects.domain)
    implementation(projects.jsRuntime)
    implementation(projects.presentationCore)
    implementation(projects.presentationWidget)
    implementation(projects.telemetry)
    implementation(projects.tts.tiktok)

    // Compose
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.materialIcons)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.animationGraphics)
    debugImplementation(libs.androidx.compose.uiTooling)
    implementation(libs.androidx.compose.uiToolingPreview)
    implementation(libs.androidx.compose.uiUtil)
    implementation(libs.androidx.navigationEvent)

    implementation(libs.androidx.interpolator)

    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    implementation(libs.androidx.sqlite.bundled)

    implementation(libs.kotlin.reflect)

    implementation(libs.bundles.kotlinx.coroutines)

    implementation(libs.sqldelight.async)

    implementation(libs.kotlinx.datetime)

    // AndroidX libraries
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appCompat)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.core)
    implementation(libs.androidx.coreSplashScreen)
    implementation(libs.androidx.profileInstaller)

    implementation(libs.bundles.androidx.lifecycle)

    // Job scheduling
    implementation(libs.androidx.work)

    // Networking
    implementation(libs.bundles.okhttp)
    implementation(libs.nanohttpd)
    implementation(libs.okio)
    implementation(libs.conscrypt) // TLS 1.3 support for Android < 10

    // Data serialization (JSON, protobuf, xml)
    implementation(libs.bundles.serialization)

    // HTML parser
    implementation(libs.jsoup)
    implementation(libs.re2j) // Bounded-time chapter search, including cancellation on Android.

    // Disk
    implementation(libs.diskLruCache)
    implementation(libs.unifile)

    // Dependency injection
    implementation(libs.metro.runtime)
    implementation(libs.metrox.viewmodel)
    implementation(libs.metrox.viewmodel.compose)

    // Image loading
    implementation(libs.bundles.coil)

    // UI libraries
    implementation(libs.material)
    implementation(libs.composeRichEditor)
    implementation(libs.aboutLibraries.compose)
    implementation(libs.bundles.voyager)
    implementation(libs.composeMaterialMotion)
    implementation(libs.swipe)
    implementation(libs.composeGrid)
    implementation(libs.reorderable)
    implementation(libs.bundles.markdown)
    implementation(libs.materialKolor)

    // Google Drive sync
    implementation(libs.google.api.services.drive)

    // Logging
    implementation(libs.logcat)

    // String similarity
    implementation(libs.stringSimilarity)

    // GraphQL generation
    implementation(libs.apollo)
    implementation(libs.apollo.adapters)

    // Tests
    testImplementation(libs.bundles.test)
    testImplementation(libs.sqldelight.sqliteDriver)
    testRuntimeOnly(libs.junit.platform.launcher)

    // Android instrumentation tests
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)

    // For detecting memory leaks; see https://square.github.io/leakcanary/
    debugImplementation(libs.leakCanary.core)
    implementation(libs.leakCanary.plumber)

    testImplementation(libs.kotlinx.coroutines.test)

    // media for tts notification
    implementation(libs.androidx.media)
}

apollo {
    val schemaBasePath = "src/main/graphql/mihon/graphql"
    service("anilist") {
        packageName.set("mihon.graphql.anilist")
        val srcDir = "$schemaBasePath/anilist"
        srcDir(file(srcDir))

        introspection {
            endpointUrl.set("https://graphql.anilist.co")
            schemaFile.set(file("$srcDir/anilist.graphqls"))
        }

        // ISO 3166-1 alpha-2 country code
        mapScalarToKotlinString("CountryCode")
    }

    service("kitsu") {
        packageName.set("mihon.graphql.kitsu")
        val srcDir = "$schemaBasePath/kitsu"
        srcDir(file(srcDir))

        introspection {
            // Kitsu doesn't like requests without a UA
            headers.put(
                "User-Agent",
                "Nekori v${android.defaultConfig.versionName} (${android.defaultConfig.applicationId})",
            )
            endpointUrl.set("https://kitsu.app/api/graphql")
            schemaFile.set(file("$srcDir/kitsu.graphqls"))
        }

        // A date, expressed as an ISO8601 string
        mapScalarToKotlinString("Date")
        // An ISO 8601-encoded datetime
        mapScalar("ISO8601DateTime", "kotlin.time.Instant", "com.apollographql.adapter.core.KotlinInstantAdapter")
        // A loose key-value map in GraphQL
        mapScalar(
            "Map",
            "kotlin.collections.Map<String, Any?>",
            "mihon.graphql.kitsu.adapter.KitsuMapAdapter",
        )
    }

    service("shikimori") {
        packageName.set("mihon.graphql.shikimori")
        val srcDir = "$schemaBasePath/shikimori"
        srcDir(file(srcDir))

        introspection {
            endpointUrl.set("https://shikimori.io/api/graphql")
            schemaFile.set(file("$srcDir/shikimori.graphqls"))
        }

        // An ISO 8601-encoded date
        mapScalarToKotlinString("ISO8601Date")
    }
}

val ensureReaderRuntime = tasks.register<Exec>("ensureReaderRuntime") {
    workingDir(layout.projectDirectory.dir("tools/reader-runtime"))
    commandLine("node", rootProject.file("scripts/ensure-nekori.mjs"), "reader")
    if (gradle.startParameter.isOffline) args("--offline")
}

val prepareDevToolsAssets = tasks.register<PrepareDevToolsAssets>("prepareDevToolsAssets") {
    val toolsDir = rootProject.layout.projectDirectory.dir("app/tools/devtools-lite")
    lockFile.set(
        rootProject.layout.projectDirectory.file(
            providers.gradleProperty("devToolsLockFile").getOrElse("app/tools/devtools-lite/dist.lock.json"),
        ),
    )
    scripts.from(toolsDir.file("prepare-assets.mjs"), toolsDir.file("import-assets.mjs"))
    prepareScript.set(toolsDir.file("prepare-assets.mjs"))
    outputDir.set(layout.buildDirectory.dir("generated/assets/devtools"))
    cacheDir.set(rootProject.layout.projectDirectory.dir(".gradle/devtools-dist"))
    workingDirectory.set(rootProject.layout.projectDirectory)
}

val latestCommitCount = getLatestCommitCount()
val latestCommitSha = getLatestCommitSha()
val latestCommitTime = getLatestCommitTime()
val currentTime = getCurrentTime()

fun ApplicationVariant.buildConfigField(type: String, name: String, value: Provider<String>) {
    buildConfigFields?.put(name, value.map { BuildConfigField(type, it, null) })
}

androidComponents {
    onVariants { variant ->
        val isUnstableBuild = variant.buildType in setOf("debug", "nightly")
        val buildTime = if (isUnstableBuild) currentTime else latestCommitTime

        variant.buildConfigField("String", "COMMIT_COUNT", latestCommitCount.map { "\"$it\"" })
        variant.buildConfigField("String", "COMMIT_SHA", latestCommitSha.map { "\"$it\"" })
        variant.buildConfigField("String", "BUILD_TIME", buildTime.map { "\"$it\"" })

        if (isUnstableBuild) {
            variant.outputs.forEach { output ->
                val versionName = output.versionName.get()
                output.versionName.set(latestCommitCount.map { "$versionName-$it" })
            }
        }
    }

    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(prepareDevToolsAssets) { it.outputDir }
        variant.sources.assets?.addGeneratedSourceDirectory(buildBrowserAdBlock) { it.assetsDirectory }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(buildBrowserAdBlock) { it.jniDirectory }
        // Override RN's global pickFirsts so they cannot re-include x86 in universal APKs.
        variant.packaging.jniLibs.pickFirsts.set(
            supportedAbis.flatMap { abi ->
                listOf("c++_shared", "fbjni", "reactnative", "jsi", "hermesvm", "hermestooling")
                    .map { "**/$abi/lib$it.so" }
            },
        )

        val resSource = variant.sources.res ?: return@onVariants

        val variantName = variant.name.replaceFirstChar { it.uppercase() }
        val readerPackageDir = rootProject.layout.projectDirectory.dir("app/tools/reader-runtime")
        val readerMetafileFile = layout.buildDirectory.file(
            "generated/reader-runtime/${variant.name}/reader-metafile.json",
        )
        val buildReaderRuntimeTask = tasks.register<BuildReaderRuntimeAssets>(
            "build${variantName}ReaderRuntime",
        ) {
            dependsOn(ensureReaderRuntime)
            sourceDirectory.set(readerPackageDir.dir("node_modules/@nekori/reader/dist"))
            packageFiles.from(
                readerPackageDir.file("package.json"),
                readerPackageDir.file("package-lock.json"),
                readerPackageDir.file("node_modules/@nekori/reader/package.json"),
                readerPackageDir.file("build.mjs"),
                layout.projectDirectory.file("src/main/assets/novel-reader/hls.min.js"),
                layout.projectDirectory.file("src/main/assets/novel-reader/videojs.min.js"),
                layout.projectDirectory.file("tools/videojs-bundle/shipped-libraries.json"),
            )
            outputDir.set(layout.buildDirectory.dir("generated/assets/reader-runtime/${variant.name}"))
            metafile.set(readerMetafileFile)
            workingDirectory.set(readerPackageDir)
            buildScript.set(readerPackageDir.file("build.mjs"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(buildReaderRuntimeTask) { it.outputDir }

        val generatedLicensesDir = layout.buildDirectory.dir("generated/shipped-js-licenses/${variant.name}")
        val generateShippedJsLicensesTask = tasks.register<GenerateShippedJsLicenses>(
            "generate${variantName}ShippedJsLicenses",
        ) {
            dependsOn(
                "createBundle${variantName}JsAndAssets",
                "prepareLibraryDefinitions$variantName",
                buildReaderRuntimeTask,
                prepareDevToolsAssets,
            )
            metroSourcemap.set(
                layout.buildDirectory.file("generated/sourcemaps/react/${variant.name}/index.android.bundle.map"),
            )
            readerMetafile.set(readerMetafileFile)
            devToolsAssets.set(prepareDevToolsAssets.flatMap { it.outputDir.dir("devtools-lite") })
            generatorScript.set(rootProject.layout.projectDirectory.file("app/tools/generate-shipped-js-licenses.mjs"))
            licenseTemplate.set(
                layout.buildDirectory.file("generated/aboutLibraries/${variant.name}/res/raw/aboutlibraries.json"),
            )
            outputDir.set(generatedLicensesDir)
            workingDirectory.set(rootProject.layout.projectDirectory)
        }
        resSource.addGeneratedSourceDirectory(generateShippedJsLicensesTask) { it.outputDir }

        val replaceShortcutsPlaceholderTask = tasks.register<ReplaceShortcutsPlaceholderTask>(
            "replace${variantName}ShortcutPlaceholder",
        ) {
            applicationId.set(variant.applicationId)
            shortcutsFile.set(projectDir.resolve("src/main/shortcuts.xml"))
        }
        resSource.addGeneratedSourceDirectory(replaceShortcutsPlaceholderTask) { it.outputDir }
    }

    for (buildType in listOf("release", "nightly", "benchmark")) {
        onVariants(selector().withBuildType(buildType)) {
            // Only excluding in non-debug builds because this breaks
            // Layout Inspector's Compose tree.
            it.packaging.resources.excludes.add("META-INF/*.version")
        }
    }
}
