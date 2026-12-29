plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }
// 只有用户确认发布版本后才传入这两个参数；日常验证仍使用开发版，不隐式发布。
val requestedVersion = providers.gradleProperty("tanukiVersionName").orNull
val requestedCode = providers.gradleProperty("tanukiVersionCode").orNull
require((requestedVersion == null) == (requestedCode == null)) { "发布版本名称与递增版本代码必须同时提供" }
require(requestedVersion == null || requestedVersion.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*)?"))) { "发布版本名称格式无效" }
val configuredCode = requestedCode?.toIntOrNull()?.also { require(it in 1..2_100_000_000) { "发布版本代码超出范围" } }
require(requestedCode == null || configuredCode != null) { "发布版本代码必须是正整数" }
android {
    namespace = "com.tanuki"
    compileSdk = 36
    ndkVersion = "27.2.12479018"
    defaultConfig {
        applicationId = "com.tanuki"
        minSdk = 26
        // 侧载版 Direct 通过私有 Ubuntu 的 glibc 启动。
        targetSdk = 28
        versionCode = configuredCode ?: 64
        versionName = requestedVersion ?: "0.1.59"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    testBuildType = providers.gradleProperty("testBuildType").getOrElse("probe")
    flavorDimensions += "execution"
    productFlavors {
        create("modern") { dimension = "execution"; applicationIdSuffix = ".modern" }
    }
    buildTypes {
        debug { isDebuggable = true }
        release {
            isDebuggable = false
            isMinifyEnabled = false
            // 仅显式请求时使用开发证书；正式发布仍需独立签名。
            if (providers.gradleProperty("developmentReleaseSigning").getOrElse("false") == "true") {
                signingConfig = signingConfigs.getByName("debug")
            }
        }
        create("probe") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            // 运行时工具是独立可执行文件，保留原始字节。引擎和 Dart AOT 库按常规流程剥离调试符号。
            keepDebugSymbols += setOf("**/libproot.so", "**/libproot-loader.so", "**/libsupervisor.so", "**/libtawcroot.so", "**/libdouya-runtime.so", "**/libdouya-magpie.so")
            // Vulkan 校验层只供图形调试使用，不随应用分发。
            excludes += "**/libVkLayer_khronos_validation.so"
        }
    }
    lint {
        abortOnError = true
        // GitHub 侧载版本不提交 Google Play。保留商店目标版本告警，其他 lint 错误仍阻止构建。
        warning += "ExpiredTargetSdkVersion"
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
val noticesDirectory = layout.buildDirectory.dir("generated/notices")
val syncNotices = tasks.register<Sync>("syncNotices") {
    from(rootProject.file("THIRD_PARTY_NOTICES"))
    from(rootProject.file("LICENSE")) { into("licenses"); rename { "Tanuki-GPL-3.0.txt" } }
    from(rootProject.file("licenses/android-runtime-notices")) { into("licenses/android"); exclude("**/*.pom") }
    from(rootProject.file("licenses/direct")) { into("licenses/direct") }
    from(rootProject.file("licenses/Flutter-BSD.txt")) { into("licenses") }
    from(rootProject.file("licenses/ANDROID-DEPENDENCIES.md")) { into("licenses") }
    into(noticesDirectory)
}
android.sourceSets.getByName("main").assets.srcDir(noticesDirectory)
// Direct 的 Android 兼容 glibc 与 Ubuntu 自带库分开保存。私有资源只由已签名 APK 分发。
val directAssets = layout.buildDirectory.dir("generated/direct/assets")
val directRuntime = tasks.register<Exec>("buildDirectRuntime") {
    workingDir(rootProject.projectDir)
    inputs.file(rootProject.file("runtime/build-direct.py"))
    outputs.dir(directAssets)
    commandLine("python3", "-B", "runtime/build-direct.py", directAssets.get().asFile.resolve("direct-arm64"))
}
android.sourceSets.getByName("main").assets.srcDir(directAssets)
// 独立于 PRoot 缓存，确保只重建会话扩展时也会同步到 APK。
val sessionAssets = layout.buildDirectory.dir("generated/session/assets")
val sessionNdk = androidComponents.sdkComponents.ndkDirectory
val sessionRuntime = tasks.register<Exec>("buildSessionRuntime") {
    workingDir(rootProject.projectDir)
    inputs.files(rootProject.file("runtime/build-session-publish.sh"), file("src/main/cpp/session_publish.c"))
    inputs.file(sessionNdk.map { it.file("source.properties") })
    outputs.dir(sessionAssets)
    commandLine("bash", "runtime/build-session-publish.sh", sessionNdk.get().asFile, sessionAssets.get().asFile)
}
android.sourceSets.getByName("main").assets.srcDir(sessionAssets)
// 工作区文件接口只在 Android 宿主内加载，不进入客体，也不依赖运行引擎缓存。
val projectLibraries = layout.buildDirectory.dir("generated/project/jniLibs")
val projectFilesRuntime = tasks.register<Exec>("buildProjectFiles") {
    workingDir(rootProject.projectDir)
    inputs.files(rootProject.file("runtime/build-project-files.sh"), file("src/main/cpp/project_files.c"))
    inputs.file(sessionNdk.map { it.file("source.properties") })
    outputs.dir(projectLibraries)
    commandLine("bash", "runtime/build-project-files.sh", sessionNdk.get().asFile, projectLibraries.get().asFile)
}
android.sourceSets.getByName("main").jniLibs.srcDir(projectLibraries)
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(projectFilesRuntime) }

// 与应用一同安装的单次协议转换进程，账号、网络和凭据始终由 Android 负责。
val magpieOutput = layout.buildDirectory.dir("generated/magpie")
val magpieCore = tasks.register<Exec>("buildMagpieCore") {
    workingDir(rootProject.projectDir)
    inputs.dir(rootProject.file("runtime/magpie"))
    inputs.file(rootProject.file("app/src/main/assets/licenses/Magpie-MIT.txt"))
    outputs.dir(magpieOutput)
    commandLine("python3", "-B", "runtime/magpie/build.py", magpieOutput.get().asFile)
}
android.sourceSets.getByName("main").apply {
    jniLibs.srcDir(magpieOutput.map { it.dir("jniLibs") })
    assets.srcDir(magpieOutput.map { it.dir("assets") })
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(magpieCore) }

val nativeRuntime = tasks.register<Exec>("buildNativeRuntime") {
    workingDir(rootProject.projectDir)
    commandLine("bash", "runtime/build-native-runtime.sh")
    inputs.files(rootProject.file("runtime/build-native-runtime.sh"), rootProject.file("runtime/build-tawcroot.py"),rootProject.file("runtime/patches/proot-exitkill.patch"),file("src/main/cpp/supervisor.c"))
    inputs.dir(file("src/main/cpp/douya-root"))
    outputs.dir(file("src/main/jniLibs/arm64-v8a"))
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(syncNotices, nativeRuntime, directRuntime, sessionRuntime) }
dependencies {
    implementation("androidx.webkit:webkit:1.10.0")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation(platform("androidx.compose:compose-bom:2026.02.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation("io.github.kyant0:backdrop:1.0.6")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.0")
    // APK 每 30 分钟、DSH 每 24 小时的周期检查由 WorkManager 持久化，并要求联网。
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.apache.commons:commons-compress:1.27.1")
    // 直连 SSH 隧道：纯 Java、Revised BSD，避免为最小切片引入大型终端/中继框架。
    implementation("com.github.mwiede:jsch:2.28.8")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    // 扫描电脑端配对二维码；结果只在内存中交给现有严格解析器，不上传图片。
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // 仅 JVM 测试使用真实 XmlPullParser 实现；产品运行时依赖 Android 内置实现，不新增运行时库。
    testImplementation("net.sf.kxml:kxml2:2.3.0")
    androidTestImplementation("androidx.test:runner:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    // 仅合成 Compose 仪器回归使用可控帧时钟及独立 Activity，不启动真实运行时。
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.02.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// 在现有 Android 宿主中嵌入 Flutter，不重建独立 Activity 或第二个应用。
// 与 Flutter 3.50.4 的 engine.version 成对更新。构建前校验两端版本，防止调试内核或 AOT 快照与宿主错配。
val engineRevision = "9cd60c2018612c4602571f959abc20236181c996"
val flutterBin = providers.environmentVariable("FLUTTER_ROOT").orNull
    ?.let { file("$it/bin/flutter") } ?: rootProject.file(".build/rewrite/flutter/bin/flutter")
val chatModule = rootProject.file("flutter_ui")
val pubGet = tasks.register<Exec>("resolveChatPackages") {
    workingDir(chatModule)
    inputs.files(chatModule.resolve("pubspec.yaml"), chatModule.resolve("pubspec.lock"))
    outputs.file(chatModule.resolve(".dart_tool/package_config.json"))
    commandLine(flutterBin, "pub", "get", "--enforce-lockfile")
}
for (mode in listOf("debug", "release")) {
    val dest = layout.buildDirectory.dir("flutter/$mode")
    val buildChat = tasks.register<Exec>("buildChat" + mode.replaceFirstChar { it.uppercase() }) {
        workingDir(chatModule)
        dependsOn(pubGet)
        inputs.files(fileTree(chatModule) { include("lib/**", "pubspec.*", "assets/**") })
        inputs.property("engine", engineRevision)
        outputs.dir(dest)
        doFirst {
            check(flutterBin.parentFile.resolve("cache/engine.stamp").readText().trim() == engineRevision) {
                "请使用 Flutter 3.50.4 构建，Dart 与 Android 引擎必须匹配"
            }
        }
        commandLine(flutterBin, "assemble", "--output=${dest.get().asFile}",
            "-dTargetFile=lib/main.dart", "-dTargetPlatform=android", "-dBuildMode=$mode",
            "-dAndroidArchs=android-arm64", "-dMinSdkVersion=26",
            if (mode == "debug") "debug_android_application" else "android_aot_bundle_release_android-arm64")
    }
    val staged = tasks.register<Sync>("packageChat" + mode.replaceFirstChar { it.uppercase() }) {
        dependsOn(buildChat)
        from(dest) { include("flutter_assets/**"); into("assets") }
        if (mode == "release") from(dest) {
            include("arm64-v8a/app.so")
            rename("app.so", "libapp.so")
            into("jniLibs")
        }
        into(layout.buildDirectory.dir("generated/chat/$mode"))
    }
    val types = if (mode == "debug") listOf("debug") else listOf("release", "probe")
    for (variant in types) {
        dependencies.add("${variant}Implementation", "io.flutter:flutter_embedding_$mode:1.0.0-$engineRevision")
        dependencies.add("${variant}RuntimeOnly", "io.flutter:arm64_v8a_$mode:1.0.0-$engineRevision")
        // AGP 解析 sourceSets 时会把 Provider 展开为 File，必须明确建立构建依赖。
        val suffix = variant.replaceFirstChar { it.uppercase() } + "Build"
        tasks.matching { it.name.startsWith("pre") && it.name.endsWith(suffix) }.configureEach {
            dependsOn(staged)
        }
        android.sourceSets.getByName(variant).apply {
            assets.srcDir(layout.buildDirectory.dir("generated/chat/$mode/assets"))
            if (mode == "release") jniLibs.srcDir(layout.buildDirectory.dir("generated/chat/$mode/jniLibs"))
        }
    }
}
