buildscript {
    dependencies {
        // Mesma versão de Kotlin usada pelo RootEncoder e pelo Ktor.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.10")
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
}
