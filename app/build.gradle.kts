import kotlinx.kover.gradle.plugin.dsl.CoverageUnit
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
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
    buildFeatures { buildConfig = true }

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
            enableUnitTestCoverage = providers.gradleProperty("enableUnitTestCoverage").orNull.toBoolean()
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
            it.extensions.findByType(JacocoTaskExtension::class.java)?.apply {
                isIncludeNoLocationClasses = true
                excludes = listOf("jdk.internal.*")
            }
        }
        managedDevices {
            localDevices {
                // Register only the selected GMD per invocation so AGP 8.7's single-provider
                // managed_device_code_coverage output directory never collides across devices.
                when (providers.gradleProperty("gmdDevice").orNull ?: "pixel6Api35") {
                    "pixel6Api31" -> create("pixel6Api31") {
                        device = "Pixel 6"
                        apiLevel = 31
                        systemImageSource = "aosp-atd"
                    }
                    "pixelTabletApi35" -> create("pixelTabletApi35") {
                        device = "Pixel Tablet"
                        apiLevel = 35
                        systemImageSource = "aosp-atd"
                    }
                    else -> create("pixel6Api35") {
                        device = "Pixel 6"
                        apiLevel = 35
                        systemImageSource = "aosp-atd"
                    }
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
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

kover {
    reports {
        filters {
            includes {
                classes(
                    "io.github.opentouchpad.*Math*",
                    "io.github.opentouchpad.AssistSnapConfig*",
                    "io.github.opentouchpad.SnapRect*",
                    "io.github.opentouchpad.SnapTarget*",
                    "io.github.opentouchpad.SnapAimResult*",
                    "io.github.opentouchpad.SnapAimMetrics*",
                    "io.github.opentouchpad.ClickSnapOutcome*",
                    "io.github.opentouchpad.SnapWindowLayer*",
                    "io.github.opentouchpad.AssistSnapOcclusion*",
                    "io.github.opentouchpad.AssistSnapCandidateFilter*",
                    "io.github.opentouchpad.SnapWindowEventReaction*",
                    "io.github.opentouchpad.MutableSnapAssistState*",
                    "io.github.opentouchpad.ConfigBackup*",
                    "io.github.opentouchpad.ConfigImportResult*",
                    "io.github.opentouchpad.ConfigImportConfirmation*",
                    "io.github.opentouchpad.CustomButtonLayout*",
                    "io.github.opentouchpad.CustomLayoutConfig*",
                    "io.github.opentouchpad.CustomCorner*",
                    "io.github.opentouchpad.CornerOwnership*",
                    "io.github.opentouchpad.CustomEdge*",
                    "io.github.opentouchpad.ButtonSlots*",
                    "io.github.opentouchpad.ButtonLayoutMode*",
                    "io.github.opentouchpad.ButtonPages*",
                    "io.github.opentouchpad.ButtonSlotEditSession*",
                    "io.github.opentouchpad.ButtonSlotCommitStatus*",
                    "io.github.opentouchpad.ButtonSlotCommitResult*",
                    "io.github.opentouchpad.ButtonSlotEditTarget*",
                    "io.github.opentouchpad.PageReturnPolicy*",
                    "io.github.opentouchpad.ButtonPageLayoutSnapshot*",
                    "io.github.opentouchpad.ButtonPageStore*",
                    "io.github.opentouchpad.ButtonPageSettings*",
                    "io.github.opentouchpad.Prefs",
                    "io.github.opentouchpad.PrefsKt",
                    "io.github.opentouchpad.Prefs\$Companion",
                    "io.github.opentouchpad.PrefsMigration*",
                    "io.github.opentouchpad.LiveIntPreviewStore*",
                    "io.github.opentouchpad.PrefsSnapshotStore*",
                    "io.github.opentouchpad.AssistSettings*",
                    "io.github.opentouchpad.AssistPrefsStore*",
                    "io.github.opentouchpad.OverlayPositionSettings*",
                    "io.github.opentouchpad.OverlayPositionStore*",
                    "io.github.opentouchpad.FloatingBallSettings*",
                    "io.github.opentouchpad.FloatingBallPrefsStore*",
                    "io.github.opentouchpad.PrefsTypeSanitizer*",
                    "io.github.opentouchpad.PrefValueKind*",
                    "io.github.opentouchpad.AccessibilityKeepAlive*",
                    "io.github.opentouchpad.SelfHealCircuitBreaker*",
                    "io.github.opentouchpad.AccessibilityRunState*",
                    "io.github.opentouchpad.KeepAliveSettingsStore*",
                    "io.github.opentouchpad.SecureSettingsReadResult*",
                    "io.github.opentouchpad.AsyncBroadcastFinishGuard*",
                    "io.github.opentouchpad.KeepAliveWatchdogRegistrar*",
                    "io.github.opentouchpad.KeepAliveServiceKt",
                    "io.github.opentouchpad.TouchpadTileServiceKt",
                    "io.github.opentouchpad.TouchpadTilePresentation*",
                    "io.github.opentouchpad.BackgroundSlotEpoch*",
                    "io.github.opentouchpad.PadAction*",
                    "io.github.opentouchpad.PadTouchOutcome*",
                    "io.github.opentouchpad.DragLockPadUpOutcome*",
                    "io.github.opentouchpad.ThemeMode*",
                    "io.github.opentouchpad.ThemePalette*",
                    "io.github.opentouchpad.SettingsTheme*",
                    "io.github.opentouchpad.MutablePointerBallisticsState*",
                    "io.github.opentouchpad.MutablePointerFilter*",
                    "io.github.opentouchpad.CursorEdgeHapticTracker*",
                    "io.github.opentouchpad.MutableCursorDynamicsState*",
                    "io.github.opentouchpad.MutablePressSpringState*",
                    "io.github.opentouchpad.CursorTuning*",
                    "io.github.opentouchpad.BallSwipeTracker*",
                    "io.github.opentouchpad.SwipeDirection*",
                    "io.github.opentouchpad.BallSwipeTransition*",
                    "io.github.opentouchpad.ScreenRotationLockMode*",
                    "io.github.opentouchpad.DragMotionState*",
                    "io.github.opentouchpad.BallDeformation*",
                    "io.github.opentouchpad.CancelledTapTracker*",
                    "io.github.opentouchpad.ClampedSwipeSegment*",
                    "io.github.opentouchpad.CropDecodePlan*",
                    "io.github.opentouchpad.KeyboardMinimizeDecision*",
                    "io.github.opentouchpad.KeyboardMinimizeAction*",
                    "io.github.opentouchpad.TorchMonitoringMode*",
                    "io.github.opentouchpad.PanelDragVelocityTracker*",
                    "io.github.opentouchpad.MutablePanelSpringState*",
                    "io.github.opentouchpad.PanelSpringState*",
                    "io.github.opentouchpad.PanelDragTarget*",
                    "io.github.opentouchpad.TwoFinger*",
                    "io.github.opentouchpad.service.TwoFingerSession*",
                    "io.github.opentouchpad.PinchTiming*",
                    "io.github.opentouchpad.PinchPlan*",
                    "io.github.opentouchpad.RadialMenuPalette*",
                    "io.github.opentouchpad.RadialSlotPreviewLayout*",
                    "io.github.opentouchpad.RadialSlotPreviewItem*",
                    "io.github.opentouchpad.RadialValidArc*",
                    "io.github.opentouchpad.RadialMenuItemLayout*",
                    "io.github.opentouchpad.RadialMenuLayout*",
                    "io.github.opentouchpad.TouchpadPalette*",
                    "io.github.opentouchpad.CapsuleLayerRadii*",
                    "io.github.opentouchpad.TouchRingMotionBlur*",
                    "io.github.opentouchpad.SparkArcSpan*",
                    "io.github.opentouchpad.SpecularShift*",
                    "io.github.opentouchpad.SwipeVelocityTracker*",
                    "io.github.opentouchpad.CustomSwipePlan*",
                    "io.github.opentouchpad.DragLockGesturePlan*",
                    "io.github.opentouchpad.ControlLayout*",
                    "io.github.opentouchpad.CursorWindowSpec*",
                    "io.github.opentouchpad.ThemeTransitionAction*",
                    "io.github.opentouchpad.service.GestureQueueEngine*",
                    "io.github.opentouchpad.service.QueuedGesture*",
                    "io.github.opentouchpad.service.GestureQueueHost*",
                    "io.github.opentouchpad.service.FloatingBallGestureEngine*",
                    "io.github.opentouchpad.service.FloatingBallControllerKt",
                    "io.github.opentouchpad.service.RadialMenuStateEngine*",
                    "io.github.opentouchpad.service.RadialActionExecutionPlan*",
                    "io.github.opentouchpad.service.RadialDragReleaseOutcome*",
                    "io.github.opentouchpad.service.RadialMenuKind*",
                    "io.github.opentouchpad.service.RadialToggleDecision*",
                    "io.github.opentouchpad.service.TouchpadGestureEngine*",
                    "io.github.opentouchpad.service.HotPrefsCache*",
                    "io.github.opentouchpad.service.PrefRefreshCoalescer*",
                    "io.github.opentouchpad.service.HotPrefKeyGroup*",
                    "io.github.opentouchpad.service.OverlayLayoutBatcher*",
                    "io.github.opentouchpad.service.WindowFlushOutcome*",
                    "io.github.opentouchpad.service.CursorLayoutCommitTracker*",
                    "io.github.opentouchpad.service.OverlayTouchableFlagController*",
                    "io.github.opentouchpad.service.DragLockTimeoutTracker*",
                    "io.github.opentouchpad.service.TouchRingIdleController*",
                    "io.github.opentouchpad.service.TouchpadBgMemoryController*",
                    "io.github.opentouchpad.service.TouchpadBgMemoryState*",
                    "io.github.opentouchpad.service.DecodedBgHandle*",
                    "io.github.opentouchpad.service.PinholeRegionController*",
                    "io.github.opentouchpad.service.PinholeRegionState*",
                    "io.github.opentouchpad.service.OverlayWindowRecoveryEngine*",
                    "io.github.opentouchpad.service.OverlayRecoveryEnvironment*",
                    "io.github.opentouchpad.service.OverlayRecoveryTarget*",
                    "io.github.opentouchpad.service.ActionButtonInteractionEngine*",
                    "io.github.opentouchpad.service.ActiveButtonPresses*",
                    "io.github.opentouchpad.service.DisplayStateSyncEngine*",
                    "io.github.opentouchpad.service.DisplaySyncSnapshot*",
                    "io.github.opentouchpad.service.ShortcutDrawingEngine*",
                    "io.github.opentouchpad.service.ShortcutTouchAction*",
                    "io.github.opentouchpad.service.ShortcutFeedback*",
                    "io.github.opentouchpad.service.ButtonPageController*",
                    "io.github.opentouchpad.service.ActionPickerFeedback*",
                    "io.github.opentouchpad.service.KeyboardMinimizeController*",
                    "io.github.opentouchpad.service.AccessibilityEventRoutingInput*",
                    "io.github.opentouchpad.OfflineVoiceController*",
                    "io.github.opentouchpad.VoiceEngineMessage*",
                    "io.github.opentouchpad.TargetScanCoordinator*",
                    "io.github.opentouchpad.TargetScanResult*",
                    "io.github.opentouchpad.FocusNextBuildInput*",
                    "io.github.opentouchpad.TargetScanTiming*",
                    "io.github.opentouchpad.DwellEdgeController*",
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
                    "io.github.opentouchpad.settings.CornerHandleGeometry*",
                    "io.github.opentouchpad.settings.CustomPageMutationResult*",
                    "io.github.opentouchpad.settings.EdgeCountMutationResult*",
                    "io.github.opentouchpad.settings.CustomSlotSelectionState*",
                    "io.github.opentouchpad.settings.ButtonSlotEditorState*",
                    "io.github.opentouchpad.settings.ButtonSlotMapState*",
                    "io.github.opentouchpad.settings.KeepAliveSummary*",
                    "io.github.opentouchpad.settings.KeepAliveSettingsControllerKt",
                )
            }
        }
        verify {
            rule("Line coverage") {
                minBound(92)
            }
            rule("Branch coverage") {
                bound {
                    coverageUnits = CoverageUnit.BRANCH
                    minValue = 76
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
            fileTree(layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")) { exclude(excludes) },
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

tasks.register<JacocoReport>("mergedJacocoReport") {
    dependsOn("compileDebugKotlin", "compileDebugJavaWithJavac")
    group = "verification"
    description = "Generates unified XML & HTML JaCoCo coverage across JVM unit tests and all instrumentation shards."
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
    val excludes = listOf("**/R.class", "**/R\$*.class", "**/BuildConfig.*", "**/Manifest*.*")
    classDirectories.setFrom(
        files(
            fileTree(layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")) { exclude(excludes) },
            fileTree(layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes")) { exclude(excludes) },
        ),
    )
    sourceDirectories.setFrom(files("src/main/java"))
    val extraExecDir = providers.gradleProperty("jacocoExecDir").orNull
    val execFiles = mutableListOf<Any>(
        fileTree(layout.buildDirectory.dir("outputs")) { include("**/*.ec", "**/*.exec") },
        fileTree(layout.buildDirectory.dir("jacoco")) { include("**/*.exec") },
    )
    if (!extraExecDir.isNullOrBlank()) {
        execFiles.add(fileTree(file(extraExecDir)) { include("**/*.ec", "**/*.exec") })
    }
    executionData.setFrom(execFiles)
}
