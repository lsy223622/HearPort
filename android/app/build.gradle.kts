import com.google.protobuf.gradle.id
import com.google.protobuf.gradle.proto

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.protobuf")
}

val nativeProject = rootProject.file("native")
val cachePath = providers.environmentVariable("HEARPORT_ANDROID_CACHE").orElse(
    if (System.getProperty("os.name").startsWith("Windows")) "T:/temp/HearPort/android" else
        System.getProperty("java.io.tmpdir") + "/hearport/android"
)
val hearportNdk = providers.gradleProperty("hearportNdkVersion").orElse("28.2.13676358")
val minimumSdk = 26
val supportedAbis = setOf("arm64-v8a", "x86_64")
val buildAbis = providers.gradleProperty("hearportAbi").orNull?.let { abi ->
    require(abi in supportedAbis) { "Unsupported HearPort ABI: $abi" }
    setOf(abi)
} ?: supportedAbis
layout.buildDirectory.set(layout.dir(cachePath.map { file("$it/app") }))
val nativeOutput = layout.buildDirectory.dir("generated/hearport/jniLibs")
val stageNative = tasks.register<Exec>("buildHearPortNative") {
    val sdk = androidComponents.sdkComponents.sdkDirectory
    inputs.files(fileTree(nativeProject) { exclude("target/**") })
    inputs.files(fileTree(rootProject.file("../security/spake2-provider")) { exclude("target/**") })
    inputs.property("cachePath", cachePath)
    inputs.property("ndkVersion", hearportNdk)
    inputs.property("abis", buildAbis)
    outputs.dir(nativeOutput)
    workingDir(nativeProject)
    environment("CARGO_TARGET_DIR", file("${cachePath.get()}/cargo-android"))
    environment("CMAKE_GENERATOR", "Ninja")
    environment("RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384")
    val destination = nativeOutput.get().asFile
    commandLine(listOf("cargo", "ndk") +
        buildAbis.flatMap { listOf("-t", it) } +
        listOf("--platform", minimumSdk.toString(), "--link-libcxx-shared", "-o", destination.absolutePath,
            "build", "--release", "--locked"))
    doFirst {
        val ndk = sdk.get().asFile.resolve("ndk/${hearportNdk.get()}")
        environment("ANDROID_NDK_HOME", ndk)
        val prebuilt = requireNotNull(ndk.resolve("toolchains/llvm/prebuilt").listFiles()
            ?.singleOrNull { it.resolve("sysroot").isDirectory }) { "Android NDK LLVM toolchain is missing" }
        val sysroot = prebuilt.resolve("sysroot").invariantSeparatorsPath
        buildAbis.forEach { abi ->
            // Recent NDK headers require an API level in bindgen's target triple.
            val triple = if (abi == "arm64-v8a") "aarch64-linux-android" else "x86_64-linux-android"
            environment("BINDGEN_EXTRA_CLANG_ARGS_$triple",
                "--target=$triple$minimumSdk \"--sysroot=$sysroot\" \"-I$sysroot/usr/include/$triple\"")
        }
        if (System.getProperty("os.name").startsWith("Windows")) {
            // cargo-ndk uses the supplied key when exporting compiler paths. Let
            // BoringSSL's CMake toolchain resolve the Windows executable suffix.
            val bin = prebuilt.resolve("bin")
            environment("CC", bin.resolve("clang.exe"))
            environment("CXX", bin.resolve("clang++.exe"))
            environment("LIBCLANG_PATH", bin)
            val pathKey = environment.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
            environment(pathKey, "${bin.absolutePath};${environment[pathKey]?.toString().orEmpty()}")
        }
    }
}

android {
    namespace = "com.hearport.android"
    compileSdk = 36
    ndkVersion = hearportNdk.get()

    defaultConfig {
        applicationId = "com.hearport.android"
        minSdk = minimumSdk
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
        ndk { abiFilters += buildAbis }
    }
    sourceSets.getByName("main") {
        proto { srcDir(rootProject.file("../protocol")) }
        jniLibs.srcDir(nativeOutput)
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

tasks.named("preBuild") { dependsOn(stageNative) }

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:4.31.1" }
    generateProtoTasks {
        all().configureEach { builtins { id("java") { option("lite") } } }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material3.adaptive:adaptive:1.1.0")
    implementation("androidx.compose.material3.adaptive:adaptive-layout:1.1.0")
    implementation("androidx.compose.material3.adaptive:adaptive-navigation:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.media3:media3-session:1.8.0")
    implementation("com.google.protobuf:protobuf-javalite:4.31.1")
    testImplementation("junit:junit:4.13.2")
}
