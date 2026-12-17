import kotlinx.kover.gradle.plugin.dsl.CoverageUnit
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlinx.kover")
    id("jacoco")
}

jacoco {
    toolVersion = "0.8.12"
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
        debug {
            enableAndroidTestCoverage = providers.gradleProperty("enableAndroidTestCoverage").orNull.toBoolean()
        }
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
                    "io.github.opentouchpad.ButtonPageStore*",
                    "io.github.opentouchpad.Prefs",
                    "io.github.opentouchpad.PrefsKt",
                    "io.github.opentouchpad.Prefs\$Companion",
                    "io.github.opentouchpad.PrefsTypeSanitizer*",
                    "io.github.opentouchpad.PrefValueKind*",
                    "io.github.opentouchpad.AccessibilityKeepAlive*",
                    "io.github.opentouchpad.AsyncBroadcastFinishGuard*",
                    "io.github.opentouchpad.KeepAliveWatchdogRegistrar*",
                    "io.github.opentouchpad.KeepAliveServiceKt",
                    "io.github.opentouchpad.BackgroundSlotEpoch*",
                    "io.github.opentouchpad.PadAction*",
                    "io.github.opentouchpad.PadTouchOutcome*",
                    "io.github.opentouchpad.DragLockPadUpOutcome*",
                    "io.github.opentouchpad.ThemeMode*",
                    "io.github.opentouchpad.ThemePalette*",
                    "io.github.opentouchpad.service.GestureQueueEngine*",
                    "io.github.opentouchpad.service.FloatingBallGestureEngine*",
                    "io.github.opentouchpad.service.FloatingBallControllerKt",
                    "io.github.opentouchpad.service.RadialMenuStateEngine*",
                    "io.github.opentouchpad.service.TouchpadGestureEngine*",
                    "io.github.opentouchpad.service.HotPrefsCache*",
                    "io.github.opentouchpad.service.OverlayLayoutBatcher*",
                    "io.github.opentouchpad.service.CursorLayoutCommitTracker*",
                    "io.github.opentouchpad.service.OverlayTouchableFlagController*",
                    "io.github.opentouchpad.service.DragLockTimeoutTracker*",
                    "io.github.opentouchpad.service.TouchRingIdleController*",
                    "io.github.opentouchpad.service.TouchpadBgMemoryController*",
                    "io.github.opentouchpad.service.TouchpadBgMemoryState*",
                    "io.github.opentouchpad.service.PinholeRegionController*",
                    "io.github.opentouchpad.service.PinholeRegionState*",
                    "io.github.opentouchpad.service.OverlayWindowRecoveryEngine*",
                    "io.github.opentouchpad.service.ActionButtonInteractionEngine*",
                    "io.github.opentouchpad.service.DisplayStateSyncEngine*",
                    "io.github.opentouchpad.service.ServiceActionDispatcher",
                    "io.github.opentouchpad.service.ServiceActionDispatcherKt",
                    "io.github.opentouchpad.service.TorchStateController",
                    "io.github.opentouchpad.service.TorchCameraInfo",
                    "io.github.opentouchpad.service.RotationGuardController",
                    "io.github.opentouchpad.service.PanelDragDeformControllerKt",
                    "io.github.opentouchpad.service.PanelTransitionControllerKt",
                    "io.github.opentouchpad.service.BallHintPillControllerKt",
                    "io.github.opentouchpad.service.BallSwipeHintPlan*",
                    "io.github.opentouchpad.settings.DividerDrag*",
                    "io.github.opentouchpad.settings.ButtonMapGeometry*",
                    "io.github.opentouchpad.settings.KeepAliveSummary*",
                    "io.github.opentouchpad.settings.KeepAliveSettingsControllerKt",
                )
            }
        }
        verify {
            rule("Line coverage") {
                minBound(82)
            }
            rule("Branch coverage") {
                bound {
                    coverageUnits = CoverageUnit.BRANCH
                    minValue = 65
                }
            }
        }
    }
}

tasks.register<JacocoReport>("androidTestJacocoReport") {
    group = "verification"
    description = "Generates XML & HTML JaCoCo reports from emulator instrumentation .ec execution files."
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
    val excludes = listOf("**/R.class", "**/R\$*.class", "**/BuildConfig.*", "**/Manifest*.*")
    classDirectories.setFrom(
        files(
            fileTree(layout.buildDirectory.dir("tmp/kotlin-classes/debug")) { exclude(excludes) },
            fileTree(layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes")) { exclude(excludes) },
        ),
    )
    sourceDirectories.setFrom(files("src/main/java"))
    executionData.setFrom(
        fileTree(layout.buildDirectory.dir("outputs")) {
            include("**/*.ec", "**/*.exec")
        },
    )
}
