import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

plugins {
    id("com.android.application")
}

/*
 * versionName 的单一真值源：构建时间戳。
 *
 * CI（build-release.yml / ci.yml）在打包前算出时间戳，用 `-PversionName=<stamp>` 注入，
 * 随后 APK 落盘的文件名后缀**从产物的 versionName 读回**，而不是再算一次时间。
 * 这样版本名与文件名不可能漂移——同一份 APK 里显示的版本，就是它文件名里的那串数字。
 *
 * 时间戳格式 `yyyyMMdd-HHmmss`（Asia/Shanghai）与既有的 `app_Releases-<stamp>.apk`
 * 命名完全一致，所以换成"取 versionName"后文件名形态不变。
 *
 * 未注入时（本地手动 `./gradlew`）在配置阶段现场生成一个，保证本地包也带上时间。
 * 注意：项目开了 configuration cache，同一份配置被复用会沿用首次生成的戳；
 * 本地构建本就被 AGENTS.md 禁止，真正的构建都在 CI，那里每次都用 `-P` 显式注入，
 * 不受这个回退路径影响。
 *
 * 为什么必须用 import 而不是写全限定名：Kotlin DSL 脚本里 `java` 会被解析成
 * JavaPluginExtension（应用了 Java 生态插件后的隐式接收者），从而遮蔽 `java` 包，
 * `java.time.*` 会报 "Unresolved reference 'time' on receiver of type
 * 'JavaPluginExtension'"。这条曾在 CI 上真实踩过（lint 步骤因脚本编译失败而中断）。
 */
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
        // 兼容 Android 5.0（API 21）：兼容层与 API 判断见 README / AGENTS.md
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
        // debug 变体走 baseline 门禁：只拦截"新增"问题，存量告警由 lint-baseline.xml 记账。
        // baseline 由 CI 首次运行 `./gradlew :app:updateLintBaseline` 生成并回传入库。
        // 不存在时 AGP 会当作空基线处理，lint 仍能跑通（只是不豁免任何存量问题）。
        baseline = file("lint-baseline.xml")

        // 打开默认关闭的检查项。之前这些规则一条都没跑过，开启了才发现真实告警量。
        checkAllWarnings = true

        // 关闭 SyntheticAccessor：Kotlin 的 lambda / 内部类访问 private 方法必然产生
        // access$ 合成桥接，release 已开启 R8（完整模式）会内联并消除这些桥接，
        // 且本应用非库、方法数远未接近 64K，留着只会让 baseline 虚胖（75 条噪声）。
        // AndroidX 自身也基于同样理由禁用了这条规则。
        disable.add("SyntheticAccessor")

        // 门禁语义：
        // - abortOnError 只对 **Error** 级别生效，而本项目绝大多数问题是 Warning，
        //   仅靠它无法拦住新增警告（曾用探针实测：新增 SetTextI18n 后 CI 仍通过）。
        // - 因此必须开 warningsAsErrors，把"未被 baseline 豁免"的 Warning 也升级为失败。
        // - baseline 已入库（app/lint-baseline.xml，105 条存量），所以存量不会触发失败，
        //   只有新增问题会让 :app:lintDebug 返回非零退出码。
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

    /*
     * 单元测试**只跑纯 JVM**，不启动 Android 运行时。
     *
     * `isReturnDefaultValues = true` 让没被 mock 的 `android.jar` 方法返回默认值而不是
     * 抛 "Method ... not mocked"。本项目的被测对象（BiliCdnRouter / BiliAudioQuality /
     * BiliUrls / AppPaths …）只通过 AppLog 间接用到 android.util.Log，有了它就能在
     * 普通 JVM 上直接断言，不必引入 Robolectric——本地与 CI 都只需要 `testDebugUnitTest`，
     * 跑一次是秒级，不会像 instrumented 测试那样依赖真机。
     */
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    /*
     * 测试依赖。刻意保持最小集：
     * - JUnit4：Android 生态的事实标准，`testDebugUnitTest` 开箱即用；
     * 不引入 mockito/robolectric：被测逻辑都是纯函数，加了反而是负担。
     */
    testImplementation("junit:junit:4.13.2")
    /*
     * org.json 的**真实实现**。
     *
     * `android.jar` 里的 `org.json` 是 `Stub!` 空壳（方法体统一抛 RuntimeException），
     * 只在设备上由系统替换成真实现。单元测试跑在纯 JVM 上，没有设备来做这个替换，
     * 于是任何 `JSONObject` 调用都会抛异常——`PlaybackDetails` 这类"解析/序列化"
     * 逻辑因此完全测不了。加上这个依赖后，测试类路径上排在前面的真实现会盖掉 stub。
     *
     * 版本需要跟住上游：lint 的 `NewerVersionAvailable` 开着（全局 `checkAllWarnings`
     * + `warningsAsErrors`），一旦 org.json 发了新版就会变成**新增 Error** 而阻断发布。
     * 这条规则与代码质量无关，纯粹随上游发版波动——20260814→20261213 就因此在
     * test 分支构建上失败过一次。遇到时把版本升到 lint 报的那个即可。
     */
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
