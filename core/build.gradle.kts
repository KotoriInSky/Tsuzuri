plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(21)
}

// 契约层：前后端共享，必须能脱离 Android 跑单元测试。
// 所以这里**不允许**出现 android.* / androidx.* / Compose 的任何类型。
dependencies {
    testImplementation(kotlin("test"))
}

tasks.test {
    // ExpressBadgeTest 核对浏览器预览里嵌的几何规格：只改预览时也要重跑
    inputs.file(rootProject.file("docs/artwork/express-badges/preview.html"))
    // RideTrackerTest / RideDemoTest 直接读真实停站序列：数据重新生成后要重跑
    inputs.file(rootProject.file("app/src/main/assets/transit/metro_sequences.json"))
    useJUnitPlatform()
}

// 回放乘车录制：./gradlew :core:rideReplay -Pride=<录制文件> [-Pcity=nanjing] [-Pout=<输出>] [-Pgated=true]
tasks.register<JavaExec>("rideReplay") {
    group = "verification"
    description = "用乘车引擎回放一份乘车录制（docs/109）"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("io.github.kotoriinsky.tsuzuri.core.RideReplay")
    workingDir = rootProject.projectDir
    args = listOfNotNull(
        project.findProperty("ride")?.let { "ride=$it" },
        project.findProperty("city")?.let { "city=$it" },
        project.findProperty("out")?.let { "out=$it" },
        project.findProperty("gated")?.let { "gated=$it" },
    )
}
