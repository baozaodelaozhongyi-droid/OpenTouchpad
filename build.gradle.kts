// 顶层构建文件：只声明插件版本，不在这里加依赖
plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
    id("org.jetbrains.kotlinx.kover") version "0.9.11" apply false
}
