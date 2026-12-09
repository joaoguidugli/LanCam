plugins {
    id("com.android.application")
}

android {
    namespace = "br.lancam"
    compileSdk = 37

    defaultConfig {
        applicationId = "br.lancam"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // RootEncoder em código-fonte, com uma alteração (ver vendor/rootencoder/ALTERACOES.md).
    sourceSets["main"].java.directories.add("../vendor/rootencoder/java")
    sourceSets["main"].kotlin.directories.add("../vendor/rootencoder/java")
}

dependencies {
    // MP4 fragmentado da gravação local: o arquivo abre mesmo se o app cair no meio.
    implementation("androidx.media3:media3-muxer:1.11.1")
    implementation("io.ktor:ktor-network:3.5.2")
    implementation("io.ktor:ktor-network-tls:3.5.2")
    implementation("androidx.annotation:annotation:1.10.0")
    // Leitura do QR de pareamento, sem serviços do Google.
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
