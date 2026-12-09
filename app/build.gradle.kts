plugins {
    id("com.android.application")
}

android {
    namespace = "com.tilixibiesi"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.tilixibiesi"
        minSdk = 30
        targetSdk = 37
        versionCode = 13
        versionName = "33550336"
    }

    kotlin {
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_26
        }
    }

    lint {
        // debug 变体走 baseline 门禁：只拦截"新增"问题，存量告警由 lint-baseline.xml 记账。
        // baseline 由 CI 首次运行 `./gradlew :app:updateLintBaseline` 生成并回传入库。
        // 不存在时 AGP 会当作空基线处理，lint 仍能跑通（只是不豁免任何存量问题）。
        baseline = file("lint-baseline.xml")

        // 打开默认关闭的检查项。之前这些规则一条都没跑过，开启了才发现真实告警量。
        checkAllWarnings = true

        // 门禁语义：`abortOnError = true` 让 `:app:lintDebug` 在存在"未被 baseline 豁免"
        // 的问题时返回非零退出码，CI 的 "Run lint gate" 步骤据此拦截。
        // 因为有了 baseline，存量 118 条告警不会触发失败，只有新增问题会。
        abortOnError = true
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
            useLegacyPackaging = true
        }
    }

    signingConfigs {
        create("release") {
            // 用 orNull 惰性读取，避免在配置阶段因缺少签名属性让所有任务（含 debug）直接失败。
            // 属性缺失时 release 打包会在签名环节报错，debug 构建不受影响。
            val signingPassword = providers.gradleProperty("signing.password")
            val signingAlias = providers.gradleProperty("signing.alias")

            storeFile = file("${rootDir}/yuanshen.keystore")
            storePassword = signingPassword.orNull
            keyAlias = signingAlias.orNull
            // 未单独提供 signing.keyPassword 时沿用 signing.password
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
}

dependencies {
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
