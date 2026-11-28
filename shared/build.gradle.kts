plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.applemusic.shared"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

val syncRustAnythingJni = tasks.register<Sync>("syncRustAnythingJni") {
    from(rootProject.file("rust/song-decrypt-rs/java/rustanything"))
    into(layout.buildDirectory.dir("generated/rust-anything-jni/rustanything"))
}

android.sourceSets.named("main") {
    java.srcDir(syncRustAnythingJni.map { it.destinationDir.parentFile })
}

tasks.named("preBuild") {
    dependsOn(syncRustAnythingJni)
}

dependencies {
    implementation(project(":lyrics-core"))
    implementation(project(":decrypt-core"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.0")
    implementation("androidx.media3:media3-session:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("io.coil-kt:coil:2.5.0")
    testImplementation("junit:junit:4.13.2")
}
