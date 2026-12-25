import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hydrogenclaw.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hydrogenclaw.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 54
        versionName = "0.25.10"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // 打包的 libhclaw_llama.so 支持的 ABI: 真机 arm64 + 模拟器 x86_64
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    signingConfigs {
        create("release") {
            // 自签名测试证书: 从 .tools/hclaw-test.jks 读取, 密码在 local.properties
            val props = Properties()
            val pf = rootProject.file("../.tools/signing.properties")
            if (pf.exists()) {
                pf.inputStream().use { props.load(it) }
                storeFile = rootProject.file("../.tools/" + props.getProperty("keystore.file", "hclaw-test.jks"))
                storePassword = props.getProperty("keystore.password", "")
                keyAlias = props.getProperty("key.alias", "hclaw")
                keyPassword = props.getProperty("key.password", "")
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (rootProject.file("../.tools/hclaw-test.jks").exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    lint {
        // proot 需要 targetSdk 28 才能在应用私有目录 execve（Android 10+ 对 29+ 应用禁止）；
        // 这是自签名 sideload 工具，不上架，因此显式关掉「targetSdk 过低」这条 lint 致命错误。
        disable += "ExpiredTargetSdkVersion"
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    // Shizuku API: 专家模式 (可选提权通道, 无 Shizuku 环境时 pingBinder()=false 不影响使用)
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // v0.14.0 NPU 通用路线: ONNX Runtime (含 NNAPI EP), GGUF 之外的第二种端侧推理后端
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    testImplementation("junit:junit:4.13.2")
}




