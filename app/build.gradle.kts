import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val appVersion = Properties().apply {
    rootProject.file("version.properties").inputStream().use { load(it) }
}

android {
    namespace = "dev.jev.wechatmood"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.jev.wechatmood"
        minSdk = 28          // 与 WeKit 一致；Android 9+
        targetSdk = 35
        testInstrumentationRunner = "dev.jev.wechatmood.hook.AppDialogRenderTest"
        versionCode = appVersion.getProperty("versionCode").toInt()
        versionName = appVersion.getProperty("versionName")

        // 依赖（androidx + DexKit）把方法数撑出了十几个 dex，入口类一度落在
        // classes11.dex 里。框架加载入口类走模块自己的 ClassLoader，理论上
        // 能找到任意 dex 里的类，但显式开 multidex 更稳妥。
        multiDexEnabled = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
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

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        aidl = true
        viewBinding = true
        buildConfig = true
    }

    lint {
        // 未签名的 debug 包不需要跑 release lint，避免拖慢迭代
        checkReleaseBuilds = false
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/*.kotlin_module",
            "META-INF/DEPENDENCIES",
            "META-INF/LICENSE*",
        )
    }
}

dependencies {
    // 编译期需要 Xposed API，运行期由框架注入
    compileOnly(libs.xposed.api)

    // 钉住 androidx 的传递依赖版本。
    // 较新的 androidx 要求 compileSdk 36+ 与 AGP 8.9.1+。
    // 用 constraints 固定到与 compileSdk 35 兼容的版本，避免构建被传递依赖顶掉。
    constraints {
        implementation("androidx.core:core-ktx") {
            version { strictly(libs.versions.coreKtx.get()) }
            because("核心库升到 1.17 会要求 compileSdk 36+")
        }
        implementation("androidx.core:core") {
            version { strictly(libs.versions.coreKtx.get()) }
            because("同上，core 与 core-ktx 必须同版本")
        }
        implementation("androidx.appcompat:appcompat") {
            version { strictly(libs.versions.appcompat.get()) }
            because("appcompat 1.7.1 要求 AGP 8.9.1+")
        }
        implementation("androidx.activity:activity") {
            version { strictly("1.9.3") }
            because("1.11.0 要求 compileSdk 36+")
        }
        implementation("androidx.activity:activity-ktx") {
            version { strictly("1.9.3") }
            because("同上")
        }
    }

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.androidx.work.runtime.ktx)

    // DexKit 要在微信进程里运行时读 dex，所以是 implementation
    implementation(libs.dexkit)

    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    // Exercise the same cache SQL against a real on-disk database on the JVM.
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.0") {
        exclude(group = "org.slf4j", module = "slf4j-api")
    }
    // Reuse Gradle's bundled ASM and SQLite logging API for fully offline JVM tests.
    // These files are test-only and never enter the module APK.
    testImplementation(fileTree(requireNotNull(gradle.gradleHomeDir).resolve("lib")) {
        include("asm-*.jar")
        include("slf4j-api-*.jar")
    })
}

// Live tests are opt-in, never part of a normal build and never store credentials in BuildConfig.
tasks.withType<Test>().configureEach {
    if (providers.gradleProperty("analysisLiveTest").orNull == "true") {
        include("**/LiveAnalysisSmokeTest*")
        outputs.upToDateWhen { false }
        testLogging.showStandardStreams = true
    } else if (providers.gradleProperty("jevQualityTest").orNull == "true") {
        include("**/LiveJevQualityTest*")
        outputs.upToDateWhen { false }
        testLogging.showStandardStreams = true
    } else if (providers.gradleProperty("jevLiveTest").orNull == "true") {
        include("**/LiveJevVerificationTest*")
        outputs.upToDateWhen { false }
        testLogging.showStandardStreams = true
    } else {
        exclude("**/LiveAnalysisSmokeTest*")
        exclude("**/LiveJevVerificationTest*")
        exclude("**/LiveJevQualityTest*")
    }
}
