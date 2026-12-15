import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Базовая модель Фото/CPU — ml/model_manifest.json (путь в assets и ожидаемый SHA-256 ONNX).
@Suppress("UNCHECKED_CAST")
val droneModel = (JsonSlurper().parse(rootProject.file("ml/model_manifest.json")) as Map<String, Any>)["android"]
    as Map<String, String>
val droneModelAsset: String = droneModel.getValue("asset_path")
val droneModelSha256: String = droneModel.getValue("onnx_sha256")

// Captured at configuration time and packaged in this APK; never inspect a repository on device.
val buildGitSha = runCatching {
    providers.exec {
        commandLine("git", "rev-parse", "HEAD")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().ifEmpty { "unknown" }
}.getOrDefault("unknown")
val buildGitStatusInfo = runCatching {
    val result = providers.exec {
        commandLine("git", "status", "--porcelain", "--untracked-files=normal")
        isIgnoreExitValue = true
    }
    result.standardOutput.asText.get() to (result.result.get().exitValue == 0)
}.getOrDefault("" to false)
val (buildGitStatus, buildGitStatusKnown) = buildGitStatusInfo


val localOneTurnToken = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}.getProperty("oneTurn.token", "")
require(localOneTurnToken.matches(Regex("[A-Za-z0-9_-]{0,128}")))

val qnnPilot = providers.gradleProperty("snapdragonQnn").orNull == "true"
val djiCameraVariant = "qnnDjiCamera"
val qnnCameraVariants = listOf("qnnCamera", "qnnCameraLk", djiCameraVariant)
val djiModel = JsonSlurper().parse(rootProject.file("ml/dji_camera_model.json")) as Map<*, *>
val djiModelAsset = checkNotNull(djiModel["asset_path"]).toString()
val djiModelSha256 = checkNotNull(djiModel["onnx_sha256"]).toString()
val djiModelFile = rootProject.file("ml/weights/${djiModelAsset.substringAfterLast('/')}")


android {
    namespace = "ru.university.dronecv"
    compileSdk = 35

    defaultConfig {
        applicationId = "ru.university.dronecv"
        minSdk = if (qnnPilot) 27 else 26
        targetSdk = 35
        versionCode = 7
        versionName = "0.5.2"

        buildConfigField("boolean", "DEMO_MODE", "false")
        buildConfigField("boolean", "QNN_PILOT", "false")
        buildConfigField("boolean", "QNN_CAMERA", "false")
        buildConfigField("boolean", "QNN_CAMERA_LK", "false")
        buildConfigField("boolean", "QNN_DJI_CAMERA", "false")
        buildConfigField("String", "DRONE_DJI_MODEL_ASSET", "\"$djiModelAsset\"")
        buildConfigField("String", "DRONE_DJI_MODEL_SHA256", "\"$djiModelSha256\"")
        buildConfigField("String", "QNN_PLUGIN_VERSION", "\"${libs.versions.qnnPlugin.get()}\"")
        buildConfigField("String", "QNN_RUNTIME_VERSION", "\"${libs.versions.qnnRuntime.get()}\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "ONE_TURN_TOKEN", "\"\"")
        buildConfigField("String", "BUILD_GIT_SHA", "\"$buildGitSha\"")
        buildConfigField("boolean", "BUILD_GIT_DIRTY", buildGitStatus.isNotBlank().toString())
        buildConfigField("boolean", "BUILD_GIT_STATUS_KNOWN", buildGitStatusKnown.toString())
        buildConfigField("String", "DRONE_MODEL_ASSET", "\"$droneModelAsset\"")
        buildConfigField("String", "DRONE_MODEL_SHA256", "\"$droneModelSha256\"")

        ndk {
            // Целевое устройство — arm64; x86_64 — для эмулятора. armeabi-v7a/x86 исключены ради размера APK.
            abiFilters += if (qnnPilot) listOf("arm64-v8a") else listOf("arm64-v8a", "x86_64")
        }
    }

    if (qnnPilot) {
        // The official QNN Android example extracts the EP, HTP and DSP libraries on installation.
        packaging.jniLibs.useLegacyPackaging = true
        testBuildType = "qnn"
    }

    buildTypes {
        debug {
            buildConfigField("String", "ONE_TURN_TOKEN", "\"$localOneTurnToken\"")
            buildConfigField("boolean", "DEMO_MODE", (providers.gradleProperty("demoMode").orNull == "true").toString())
        }
        if (qnnPilot) create("qnn") {
            initWith(getByName("debug"))
            matchingFallbacks += "debug"
            buildConfigField("boolean", "DEMO_MODE", "false")
            applicationIdSuffix = ".qnn"
            versionNameSuffix = "-qnn-r5"
            buildConfigField("boolean", "QNN_PILOT", "true")
        }
        if (qnnPilot) qnnCameraVariants.forEach { variant ->
            create(variant) {
                initWith(getByName("debug"))
                matchingFallbacks += "debug"
                buildConfigField("boolean", "DEMO_MODE", "false")
                val dji = variant == djiCameraVariant
                val trackingPilot = variant != "qnnCamera"
                val suffix = when {
                    dji -> "qnn.camera.dji"
                    trackingPilot -> "qnn.camera.lk"
                    else -> "qnn.camera"
                }
                applicationIdSuffix = ".$suffix"
                versionNameSuffix = "-" + suffix.replace('.', '-')
                buildConfigField("boolean", "QNN_DJI_CAMERA", dji.toString())
                buildConfigField("boolean", "QNN_PILOT", "true")
                buildConfigField("boolean", "QNN_CAMERA", "true")
                buildConfigField("boolean", "QNN_CAMERA_LK", trackingPilot.toString())
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    if (qnnPilot) qnnCameraVariants.forEach { variant ->
        sourceSets.getByName(variant).manifest.srcFile("src/qnn/AndroidManifest.xml")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    androidResources {
        // Модель не сжимается в APK: быстрее копируется при первом запуске.
        noCompress += "onnx"
    }
    testOptions {
        unitTests.all {
            it.systemProperty("drone.model.path", rootProject.file("ml/weights/yolo11s-drone-640.onnx").absolutePath)
            it.systemProperty("drone.model.sha256", droneModelSha256)
            if (it.name == "testQnnDjiCameraUnitTest") {
                it.systemProperty("drone.1152.model.path", djiModelFile.absolutePath)
                providers.gradleProperty("djiCameraFixtures").orNull?.let { path ->
                    it.systemProperty("drone.1152.fixture.path", path)
                }
            }
            it.systemProperty("drone.parity.dir", rootProject.file("ml/data/android_parity").absolutePath)
            it.maxHeapSize = "2g"
            it.testLogging { events("passed", "skipped", "failed"); showStandardStreams = true }
        }
    }
}

kotlin {
    sourceSets.named("main") {
        kotlin.srcDir(rootProject.file("lab/dji_rs_probe/src/shared/kotlin/ru/university/dronecv/gimbal"))
    }
    sourceSets.named("debug") {
        kotlin.srcDir(rootProject.file("lab/dji_rs_probe/src/shared/kotlin/ru/university/dronecv/weact"))
    }
    if (qnnPilot) (listOf("qnn") + qnnCameraVariants).forEach { variant ->
        sourceSets.named(variant) {
            if (variant == djiCameraVariant) {
                kotlin.srcDir("src/release/java")
            } else {
                kotlin.srcDir("src/debug/java")
                kotlin.srcDir(rootProject.file("lab/dji_rs_probe/src/shared/kotlin/ru/university/dronecv/weact"))
            }
        }
    }
}


// JVM-тесты выполняют тот же Kotlin-код через onnxruntime (desktop); Android-артефакт с JNI для Android
// в JVM загрузить нельзя, поэтому он исключается из classpath unit-тестов.
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "com.microsoft.onnxruntime", module = "onnxruntime-android")
}

/** Не допускает APK без модели или с неверным SHA-256. */
val verifyDroneModel by tasks.registering {
    val modelFile = file("src/main/assets/$droneModelAsset")
    val expected = droneModelSha256
    inputs.property("expectedSha256", expected)
    doLast {
        if (!modelFile.isFile) {
            throw GradleException(
                "Model missing: $modelFile. Run: python ml/scripts/fetch_and_export.py && " +
                    "python ml/scripts/install_android_model.py"
            )
        } else {
            val md = MessageDigest.getInstance("SHA-256")
            modelFile.inputStream().use { input ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            val actual = md.digest().joinToString("") { "%02x".format(it) }
            if (actual != expected) {
                throw GradleException("Model SHA-256 mismatch for $modelFile: expected $expected, got $actual")
            }
            logger.lifecycle("Drone model OK: $modelFile (sha256 $actual)")
        }
    }
}
tasks.named("preBuild") { dependsOn(verifyDroneModel) }

abstract class StageDjiModel : DefaultTask() {
    @get:InputFile
    abstract val modelFile: RegularFileProperty

    @get:Input
    abstract val assetPath: Property<String>

    @get:Input
    abstract val sha256: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        val source = modelFile.get().asFile
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        check(actual == sha256.get()) {
            "Unexpected SHA-256 for $source: expected ${sha256.get()}, got $actual"
        }
        source.copyTo(outputDirectory.file(assetPath).get().asFile, overwrite = true)
    }
}

if (qnnPilot) {
    val stageDjiModel = tasks.register<StageDjiModel>("stageDjiModel") {
        modelFile.fileValue(djiModelFile)
        assetPath.set(djiModelAsset)
        sha256.set(djiModelSha256)
        outputDirectory.set(layout.buildDirectory.dir("generated/dji-model-assets"))
    }
    androidComponents.onVariants(androidComponents.selector().withBuildType(djiCameraVariant)) { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(stageDjiModel, StageDjiModel::outputDirectory)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.exifinterface)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    implementation(libs.onnxruntime.android)
    if (qnnPilot) {
        (listOf("qnn") + qnnCameraVariants).forEach { variant ->
            add("${variant}Implementation", libs.onnxruntime.qnn.get())
            add("${variant}Implementation", libs.qualcomm.qnn.runtime.get())
        }
    }
    implementation(libs.opencv)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testRuntimeOnly(libs.json.jvm)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.onnxruntime.jvm)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
