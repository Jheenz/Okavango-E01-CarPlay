import java.util.Properties
import java.security.MessageDigest

plugins { id("com.android.application") }
val wiredEnabled = true
val wirelessTest = providers.gradleProperty("okavangoWireless").orNull == "true"
val productionReleaseRequested = gradle.startParameter.taskNames.any {
    it.contains("release", ignoreCase = true)
}
val wirelessIntegrated = providers.gradleProperty("okavangoWirelessIntegrated").orNull == "true" ||
    productionReleaseRequested
val wirelessEnabled = wirelessTest || wirelessIntegrated
val authentication = providers.environmentVariable("COORLAY_AUTH_ASSETS_DIR").orNull
    ?.let { file(it).canonicalFile }
val authenticationAssetNames = listOf("offline-mfi/identity.pk8", "offline-mfi/certificate.p7b")
val authenticationProvisioned = authentication != null &&
    authenticationAssetNames.all { name ->
        authentication.resolve(name).let { path -> path.isFile && path.length() > 0 }
    }
val stagedAuthentication = layout.buildDirectory.dir("generated/okavango-auth-assets")
val packagedGocRoot = providers.environmentVariable("COORLAY_GOC_RUNTIME_DIR").orNull
    ?.let { file(it).canonicalFile }
val gocCandidate = (packagedGocRoot?.resolve("gocsdk")
    ?: rootProject.file(".private/wireless/candidates/vf12lqj-goc-v1/gocsdk")).canonicalFile
val gocStock = (packagedGocRoot?.resolve("gocsdk.stock")
    ?: rootProject.file(".private/wireless/e01-bluetooth-research/stock-native/gocsdk")).canonicalFile
val gocSupervisor = rootProject.file("tools/vf12lqj-goc/supervise_gocsdk.sh").canonicalFile
val gocRootRuntime = rootProject.file("tools/vf12lqj-goc/runtime-root.sh").canonicalFile
val gocRuntimeAvailable = wirelessEnabled &&
    listOf(gocCandidate, gocStock, gocSupervisor, gocRootRuntime).all { it.isFile }
val stagedGocRuntime = layout.buildDirectory.dir("generated/okavango-goc-runtime")
val signingStore = providers.environmentVariable("COORLAY_SIGNING_STORE_FILE").orNull
    ?.let { file(it).canonicalFile }
    ?: rootProject.file("build-inputs/signing/okavango-dev.keystore").canonicalFile
// The debug variant retains the existing development identity.
val signingProperties = (providers.environmentVariable("COORLAY_SIGNING_PROPERTIES").orNull
    ?.let { file(it).canonicalFile }
    ?: rootProject.file("build-inputs/signing/signing.properties").canonicalFile)
    .takeIf { it.isFile }
    ?.let { Properties().apply { it.inputStream().use { input -> load(input) } } }
val releaseSigningDirectory = file("${System.getProperty("user.home")}/.android/okavango-carplay-release")
val releaseSigningStore = providers.environmentVariable("OKAVANGO_RELEASE_STORE_FILE").orNull
    ?.let { file(it).canonicalFile } ?: releaseSigningDirectory.resolve("release.p12")
val releaseSigningProperties = providers.environmentVariable("OKAVANGO_RELEASE_SIGNING_PROPERTIES").orNull
    ?.let { file(it).canonicalFile } ?: releaseSigningDirectory.resolve("release-signing.properties")
val releaseCredentials = releaseSigningProperties.takeIf { it.isFile }
    ?.let { Properties().apply { it.inputStream().use(::load) } }
val releaseCredentialNames = listOf("storePassword", "keyAlias", "keyPassword")
android {
    namespace = "com.coorlay.coolray"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "23.2.8568313"
    buildFeatures { buildConfig = true }
    useLibrary("android.test.runner")
    useLibrary("android.test.base")
    defaultConfig {
        applicationId = "com.okavango.carplay"
        minSdk = 22
        targetSdk = 22
        versionCode = 19
        versionName = "1.1.0"
        multiDexEnabled = true
        // ClusterMediaTest's relay runs in the test package's own process, which loads only the main DEX.
        multiDexKeepProguard = file("multidex-test-keep.pro")
        buildConfigField("boolean", "DETAILED_LOGS_DEFAULT", "false")
        buildConfigField("boolean", "WIRED_ENABLED", wiredEnabled.toString())
        buildConfigField("boolean", "WIRED_AUTHENTICATION_PROVISIONED", authenticationProvisioned.toString())
        buildConfigField("boolean", "OMIT_POWER_SOURCE_UPDATE", "true")
        buildConfigField("boolean", "COOLRAY_INTEGRATION_ENABLED", "false")
        buildConfigField("boolean", "AUTOMATIC_CONNECTION_ENABLED", "true")
        buildConfigField("boolean", "WIRELESS_ENABLED", wirelessEnabled.toString())
        buildConfigField("boolean", "GOC_RUNTIME_PACKAGED", gocRuntimeAvailable.toString())
        manifestPlaceholders["launcherActivity"] = ".CoolrayActivity"
        manifestPlaceholders["wiredEnabled"] = wiredEnabled.toString()
        testInstrumentationRunner = "com.coorlay.coolray.CoolrayTestRunner"
        ndk { abiFilters += "armeabi-v7a" }
    }
    if (wiredEnabled && authentication != null) {
        sourceSets.getByName("main").assets.directories += stagedAuthentication.get().asFile.absolutePath
    }
    if (gocRuntimeAvailable) {
        sourceSets.getByName("main").assets.directories += stagedGocRuntime.get().asFile.absolutePath
    }
    sourceSets.getByName("main").assets.directories += rootProject.file(".private/carplay-assets").absolutePath
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        isCoreLibraryDesugaringEnabled = true
    }
    signingConfigs.getByName("debug") {
        storeFile = signingStore
        signingProperties?.let {
            storePassword = it.getProperty("storePassword")
            keyAlias = it.getProperty("keyAlias")
            keyPassword = it.getProperty("keyPassword")
        }
        enableV1Signing = true
        enableV2Signing = true
    }
    signingConfigs.create("release") {
        storeFile = releaseSigningStore
        storeType = "PKCS12"
        storePassword = releaseCredentials?.getProperty("storePassword")
        keyAlias = releaseCredentials?.getProperty("keyAlias")
        keyPassword = releaseCredentials?.getProperty("keyPassword")
        enableV1Signing = true
        enableV2Signing = true
    }
    buildTypes.getByName("debug") {
        applicationIdSuffix = if (wirelessTest) ".wireless" else ".dev"
        versionNameSuffix = if (wirelessTest) "-wireless" else "-dev"
        buildConfigField("boolean", "WIRELESS_ENABLED", wirelessEnabled.toString())
        buildConfigField("boolean", "GOC_RUNTIME_PACKAGED", gocRuntimeAvailable.toString())
        buildConfigField("boolean", "DETAILED_LOGS_DEFAULT", "true")
    }
    buildTypes.getByName("release") {
        isDebuggable = false
        isMinifyEnabled = false
        isShrinkResources = false
        signingConfig = signingConfigs.getByName("release")
    }
    // Factory API-18 installation, not a Play Store publication.
    lint { abortOnError = true; disable += "ExpiredTargetSdkVersion" }
}
dependencies {
    implementation(project(":legacy-core"))
    implementation("androidx.multidex:multidex:2.0.1")
    // 2.5.2 supports API 9+. Later releases require newer Android than the Coolray's API 18.
    implementation("org.conscrypt:conscrypt-android:2.5.2")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
    testImplementation(libs.junit)
    testImplementation("org.robolectric:robolectric:4.17")
}
val verifyReleaseSigning by tasks.registering {
    doLast {
        check(releaseSigningStore.isFile &&
            releaseCredentialNames.all { !releaseCredentials?.getProperty(it).isNullOrBlank() }) {
            "Configure the permanent APK signing key as described in build-inputs/README.md."
        }
        check(authenticationProvisioned) {
            "Production release requires approved MFi accessory inputs."
        }
        check(gocRuntimeAvailable) {
            "Production release requires the validated VF12LQJ GOC runtime."
        }
    }
}
tasks.matching { it.name == "packageRelease" || it.name == "validateSigningRelease" }
    .configureEach { dependsOn(verifyReleaseSigning) }
if (authentication != null) {
    val verifyAuthentication by tasks.registering {
        doLast { check(authenticationProvisioned) { "Approved MFi accessory inputs are missing." } }
    }
    val stageAuthentication by tasks.registering(Sync::class) {
        dependsOn(verifyAuthentication)
        from(authentication) { include(authenticationAssetNames) }
        into(stagedAuthentication)
    }
    tasks.named("preBuild") { dependsOn(stageAuthentication) }
}
if (gocRuntimeAvailable) {
    fun sha256(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        .joinToString("") { "%02x".format(it) }
    val verifyGocRuntime by tasks.registering {
        doLast {
            check(sha256(gocCandidate) == "0d74f38fae3b7de919707ffc94da7fe7effcc9faec25e8bebb56ebf0a1852788") {
                "VF12LQJ GOC candidate hash mismatch."
            }
            check(sha256(gocStock) == "5edf2271550e7b1ee862ecc06528d94325d18c2040994cf53476db85bee0a58f") {
                "VF12LQJ stock gocsdk hash mismatch."
            }
        }
    }
    val stageGocRuntimeTask by tasks.registering(Sync::class) {
        dependsOn(verifyGocRuntime)
        into(stagedGocRuntime.map { it.dir("e01-goc-runtime") })
        from(gocCandidate)
        from(gocStock) { rename { "gocsdk.stock" } }
        from(gocSupervisor) { rename { "supervise_gocsdk.sh" } }
        from(gocRootRuntime) { rename { "runtime-root.sh" } }
    }
    tasks.named("preBuild") { dependsOn(stageGocRuntimeTask) }
}
