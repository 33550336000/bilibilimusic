import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

plugins {
    id("com.android.application")
}

val buildVersionName: String =
    providers.gradleProperty("versionName").orNull
        ?: DateTimeFormatter
            .ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneId.of("Asia/Shanghai"))
            .format(Instant.now())

android {
    namespace = "com.tilixibiesi"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.tilixibiesi"
        minSdk = 21
        targetSdk = 37
        versionCode = 13
        versionName = buildVersionName
    }

    kotlin {
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_26
        }
    }

    lint {
        baseline = file("lint-baseline.xml")
        checkAllWarnings = true
        disable.add("SyntheticAccessor")
        abortOnError = true
        warningsAsErrors = true
        checkReleaseBuilds = false
    }

    bundle {
        language {
            enableSplit = false
        }
    }

    buildFeatures {
        buildConfig = false
        resValues = false
        shaders = false
    }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/*.SF",
                "META-INF/*.DSA",
                "META-INF/*.RSA",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*"
            )
        }
        dex {
            useLegacyPackaging = false
        }
    }

    signingConfigs {
        create("release") {
            val signingPassword = providers.gradleProperty("signing.password")
            val signingAlias = providers.gradleProperty("signing.alias")

            storeFile = file("${rootDir}/yuanshen.keystore")
            storePassword = signingPassword.orNull
            keyAlias = signingAlias.orNull
            keyPassword = providers.gradleProperty("signing.keyPassword")
                .orElse(signingPassword)
                .orNull
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_26
        targetCompatibility = JavaVersion.VERSION_26
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
}

val copyReleaseApk = tasks.register("copyReleaseApk") {
    group = "build"
    description = "将 release APK 复制为 tibao.apk 输出到模块目录"
    dependsOn(tasks.named("assembleRelease"))

    val sourceFile: File = layout.buildDirectory.file("outputs/apk/release/app-release.apk").get().asFile
    val destFile: File = layout.projectDirectory.file("tibao.apk").asFile

    doLast {
        if (sourceFile.exists()) {
            sourceFile.copyTo(destFile, overwrite = true)
            println("\u001B[32mAPK 已复制到: ${destFile.absolutePath}\u001B[0m")
        } else {
            println("\u001B[31m未找到 APK 文件: ${sourceFile.absolutePath}\u001B[0m")
        }
    }
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    finalizedBy(copyReleaseApk)
}
