// 顶层构建文件：只声明插件版本，不在这里加依赖
plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlinx.kover") version "0.9.11" apply false
}
