import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.airdrop.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.owly.android"
        minSdk = 31
        targetSdk = 35
        versionCode = 151
        versionName = "1.1-mt6991"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }

    packaging {
        jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/libairid.so" }
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    androidResources { noCompress += "zip" }

    lint { checkReleaseBuilds = true; abortOnError = true }

    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/radioAssets"))
    testOptions { unitTests.isReturnDefaultValues = true }
}

// The installer scripts live once, in src/main/radio; the APK assets are generated from them.
val syncRadioScripts by tasks.registering {
    val source = layout.projectDirectory.dir("src/main/radio")
    val output = layout.buildDirectory.dir("generated/radioAssets")
    inputs.dir(source)
    outputs.dir(output)
    doLast {
        val dir = output.get().asFile
        dir.mkdirs()
        for (name in listOf("install.sh", "remove.sh")) {
            val text = source.file(name).asFile.readText().replace("\r\n", "\n")
            File(dir, "radio-$name").writeText(text)
        }
    }
}
tasks.named("preBuild") { dependsOn(syncRadioScripts) }

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303") // real JSON on the JVM; android.jar only has stubs
    val composeBom = platform("androidx.compose:compose-bom:2025.06.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("androidx.navigation:navigation-compose:2.9.0")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("org.luckypray:dexkit:2.0.7")
}

// Verify the same payload used by the APK, including builds outside GitHub Actions.
val verifyRadioAssets by tasks.registering {
    val radio = layout.projectDirectory.dir("src/main/radio")
    val archive = layout.projectDirectory.file("src/main/assets/radio-mt6991.zip")
    inputs.dir(radio)
    inputs.file(archive)
    doLast {
        ZipFile(archive.asFile).use { zip ->
            val sources = mapOf(
                "service.sh" to "service.sh",
                "bin/channel.sh" to "channel.sh",
                "bin/stack.sh" to "stack.sh",
                "bin/remove.sh" to "remove.sh",
                "bin/owly-watch.sh" to "owly-watch.sh",
                "bin/speed-watch.sh" to "speed-watch.sh",
                "bin/speed-vcmd" to "speed-vcmd.bin",
            )
            for ((name, source) in sources) {
                val entry = checkNotNull(zip.getEntry(name)) { "Missing radio asset: $name" }
                val contents = zip.getInputStream(entry).use { it.readBytes() }
                val expected = radio.file(source).asFile.readBytes()
                val normalized = if (source.endsWith(".sh")) {
                    expected.toString(Charsets.UTF_8).replace("\r\n", "\n").toByteArray(Charsets.UTF_8)
                } else expected
                check(contents.contentEquals(normalized)) {
                    "Stale $name. Run python3 app/src/main/radio/package-mt6991.py"
                }
            }
        }
    }
}
tasks.named("preBuild") { dependsOn(verifyRadioAssets) }
