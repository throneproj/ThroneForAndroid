@file:Suppress("UnstableApiUsage")

plugins {
    id("com.android.application")
    id("kotlin-android")
    id("com.google.devtools.ksp")
    id("kotlin-parcelize")
}

setupApp()

val generatedLicenseAssets = layout.buildDirectory.dir("generated/assets/rootLicense")
val generateRootLicenseAsset by tasks.registering(Copy::class) {
    from(rootProject.layout.projectDirectory.file("LICENSE"))
    into(generatedLicenseAssets)
}

// Only the small TUN helper runs through su. Keep the Go core in the normal app process.
val rootTunNdk = androidComponents.sdkComponents.ndkDirectory
val rootTunDir = layout.buildDirectory.dir("rootTun")
val buildRootTun by tasks.registering(Exec::class) {
    inputs.dir("src/main/jni")
    outputs.dir(rootTunDir.map { it.dir("libs") })
    val makefile = file("src/main/jni/Android.mk")
    doFirst {
        val script = if (System.getProperty("os.name").startsWith("Windows")) "ndk-build.cmd" else "ndk-build"
        val out = rootTunDir.get().asFile
        commandLine(rootTunNdk.get().file(script).asFile, "NDK_PROJECT_PATH=null",
            "APP_BUILD_SCRIPT=$makefile", "NDK_OUT=$out/obj", "NDK_LIBS_OUT=$out/libs",
            "APP_ABI=arm64-v8a armeabi-v7a x86_64", "APP_PLATFORM=android-24")
    }
}
val packageRootTun by tasks.registering(Sync::class) {
    from(buildRootTun)
    rename("thronetun", "libthronetun.so")
    into(rootTunDir.map { it.dir("jniLibs") })
}

android {
    ndkVersion = "28.2.13676358"
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
    }
    ksp {
        arg("room.incremental", "true")
        arg("room.schemaLocation", "$projectDir/schemas")
        arg("room.generateKotlin", "false")
    }
    bundle {
        language {
            enableSplit = false
        }
    }
    buildFeatures {
        buildConfig = true
        viewBinding = true
        aidl = true
    }
    namespace = "io.nekohasekai.sagernet"
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
    androidResources {
        generateLocaleConfig = true
    }
    sourceSets.named("main") {
        assets.srcDir(generatedLicenseAssets)
        jniLibs.srcDir(packageRootTun)
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(generateRootLicenseAsset, packageRootTun)
}

dependencies {

    implementation(fileTree("libs"))

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.fragment:fragment-ktx:1.9.1")
    implementation("androidx.browser:browser:1.10.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.work:work-multiprocess:2.12.0")

    implementation("com.google.android.material:material:1.8.0")
    implementation("com.google.code.gson:gson:2.15.0")

    implementation("com.github.jenly1314:zxing-lite:2.1.1")
    // 0.24.x reworks the editor's rendering
    implementation("io.github.rosemoe:editor:0.23.7")

    // 5.5.0+ needs compileSdk 37
    implementation("com.squareup.okhttp3:okhttp:5.4.0")
    implementation("org.yaml:snakeyaml:2.7")
    implementation("com.github.daniel-stoneuk:material-about-library:3.2.0-rc01")
    implementation("com.jakewharton:process-phoenix:3.0.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")

    implementation("com.simplecityapps:recyclerview-fastscroll:2.0.1") {
        exclude(group = "androidx.recyclerview")
        exclude(group = "androidx.appcompat")
    }

    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
