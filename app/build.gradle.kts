plugins {
    alias(libs.plugins.android.application)
}

val releaseStoreFilePath = providers.gradleProperty("signingStoreFile")
    .orElse(providers.environmentVariable("SIGNING_STORE_FILE"))
    .orNull
val releaseStorePassword = providers.gradleProperty("signingStorePassword")
    .orElse(providers.environmentVariable("SIGNING_STORE_PASSWORD"))
    .orNull
val releaseKeyAlias = providers.gradleProperty("signingKeyAlias")
    .orElse(providers.environmentVariable("SIGNING_KEY_ALIAS"))
    .orNull
val releaseKeyPassword = providers.gradleProperty("signingKeyPassword")
    .orElse(providers.environmentVariable("SIGNING_KEY_PASSWORD"))
    .orNull

val releaseKeystoreFile = releaseStoreFilePath?.takeIf { it.isNotBlank() }?.let(::file)
val hasReleaseSigning = releaseKeystoreFile?.isFile == true &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

val resolvedVersionCode = providers.gradleProperty("versionCode")
    .map { requireNotNull(it.toIntOrNull()) { "Invalid -PversionCode=$it" } }
    .orElse(1)
    .get()
val resolvedVersionName = providers.gradleProperty("versionName")
    .orElse("1.0.0")
    .get()

android {
    namespace = "com.wupan.chromephoneext"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.wupan.chromephoneext"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "**/*.kotlin_*"
            excludes += "META-INF/NOTICE.md"
            excludes += "META-INF/LICENSE.md"
            excludes += "META-INF/INDEX.LIST"
            merges += "META-INF/xposed/*"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    compileOnly(libs.libxposed.api)
    implementation(libs.libxposed.service)
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.junit)
    testImplementation(libs.libxposed.api)
}
