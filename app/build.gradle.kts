plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "io.github.yilink1.hyperselect"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.yilink1.hyperselect"
        minSdk = 31
        targetSdk = 35
        versionCode = 12
        versionName = "1.4.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    androidResources {
        localeFilters += listOf("zh", "zh-rCN", "en")
    }

    signingConfigs {
        create("release") {
            val keystoreFile = file("release.jks")
            if (keystoreFile.exists()) {
                storeFile = keystoreFile
                storePassword = providers.environmentVariable("KEYSTORE_PASSWORD").orNull.orEmpty()
                keyAlias = providers.environmentVariable("ALIAS").orNull.orEmpty()
                keyPassword = providers.environmentVariable("KEY_PASSWORD").orNull.orEmpty()
            } else {
                initWith(getByName("debug"))
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly(libs.libxposed.api)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.cardview)
    implementation(libs.androidx.recyclerview)
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation("androidx.test:runner:1.7.0")
}

val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    val keystoreFile = layout.projectDirectory.file("release.jks").asFile
    val requireSigning = providers.environmentVariable("REQUIRE_RELEASE_SIGNING").orNull == "true" ||
        providers.gradleProperty("requireReleaseSigning").orNull == "true"
    val storePwd = providers.environmentVariable("KEYSTORE_PASSWORD").orNull
    val aliasName = providers.environmentVariable("ALIAS").orNull
    val keyPwd = providers.environmentVariable("KEY_PASSWORD").orNull

    doLast {
        if (!requireSigning) return@doLast
        if (!keystoreFile.exists()) {
            throw GradleException("已要求正式签名（requireReleaseSigning），但找不到 app/release.jks，拒绝回退到 debug 签名。")
        }
        if (storePwd.isNullOrBlank() || aliasName.isNullOrBlank() || keyPwd.isNullOrBlank()) {
            throw GradleException("正式签名需要 KEYSTORE_PASSWORD、ALIAS、KEY_PASSWORD 环境变量，且不能为空。")
        }
    }
}

tasks.matching { it.name == "preReleaseBuild" || it.name == "validateSigningRelease" }.configureEach {
    dependsOn(verifyReleaseSigning)
}
