plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlinx.kover")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

android {
    namespace = "io.github.opentouchpad"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.opentouchpad"
        minSdk = 26
        targetSdk = 35
        versionCode = 147
        versionName = "0.6.34"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // 仓库里绝不存密钥。CI 通过 GitHub Secrets 注入以下环境变量即可产出正式签名包：
    //   RELEASE_KEYSTORE_PATH / RELEASE_KEYSTORE_PASSWORD / RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD
    signingConfigs {
        // 只在 CI 提供了密钥路径、且文件真实存在时才创建 release 签名配置；
        // 本地没有密钥时也能 assembleRelease（产出未签名包）。
        val ksPath = System.getenv("RELEASE_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
        if (ksPath != null && file(ksPath).exists()) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // 没配签名时就是"未签名 APK"，先保证能编译能装（debug 包）
            signingConfig = signingConfigs.findByName("release")
        }
    }

    testOptions {
        animationsDisabled = !providers.gradleProperty("enableMotionTests").orNull.toBoolean()
        unitTests.all {
            it.maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(2)
        }
        managedDevices {
            localDevices {
                create("pixel6Api35") {
                    device = "Pixel 6"
                    apiLevel = 35
                    systemImageSource = "aosp-atd"
                }
            }
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
        warningsAsErrors = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

kover {
    reports {
        filters {
            includes {
                classes(
                    "io.github.opentouchpad.*Math*",
                    "io.github.opentouchpad.ConfigBackup*",
                    "io.github.opentouchpad.CustomButtonLayout*",
                    "io.github.opentouchpad.ButtonSlots*",
                    "io.github.opentouchpad.ButtonPages*",
                    "io.github.opentouchpad.AccessibilityKeepAlive*",
                    "io.github.opentouchpad.AsyncBroadcastFinishGuard*",
                    "io.github.opentouchpad.PrefsTypeSanitizer*",
                    "io.github.opentouchpad.PadAction*",
                    "io.github.opentouchpad.ThemeMode*",
                    "io.github.opentouchpad.ThemePalette*",
                    "io.github.opentouchpad.service.GestureQueueEngine*",
                    "io.github.opentouchpad.service.FloatingBallGestureEngine*",
                    "io.github.opentouchpad.service.RadialMenuStateEngine*",
                    "io.github.opentouchpad.service.TouchpadGestureEngine*",
                    "io.github.opentouchpad.service.HotPrefsCache*",
                    "io.github.opentouchpad.service.OverlayLayoutBatcher*",
                    "io.github.opentouchpad.service.CursorLayoutCommitTracker*",
                    "io.github.opentouchpad.service.TouchpadBgMemoryController*",
                    "io.github.opentouchpad.service.TouchpadBgMemoryState*",
                    "io.github.opentouchpad.service.PinholeRegionController*",
                    "io.github.opentouchpad.service.PinholeRegionState*",
                    "io.github.opentouchpad.service.OverlayWindowRecoveryEngine*",
                    "io.github.opentouchpad.service.ActionButtonInteractionEngine*",
                    "io.github.opentouchpad.service.DisplayStateSyncEngine*",
                )
            }
        }
        verify {
            rule {
                minBound(82)
            }
        }
    }
}
