import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")

    kotlin("plugin.compose")
    kotlin("plugin.serialization") version "2.2.21"
    id("com.google.dagger.hilt.android")
    id("com.google.devtools.ksp")
    // 声明本模块是 baseline profile 的被测方：插件会把 benchmark 模块产出的 profile
    // 合入 release 构建（手写基线仍在 app/src/main/baseline-prof.txt，两者取并集）。
    id("androidx.baselineprofile")
}

// 从本地 keystore.properties 读取 release 签名密钥（已 gitignore，不入库）。
// 若文件不存在（如 CI 环境）则跳过，release 产出 unsigned 包。
val keystorePropertiesFile = file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}

// gitVersionName 从 git tag 动态解析，彻底解决“发版时手改 build.gradle.kts 与 tag 双向不同步”问题。
// 规则：
//   1. 若当前 commit 刚好有 tag（如 v1.7.0 或 v1.7.0-rc1），直接提取为 "1.7.0" 或 "1.7.0-rc1"；
//   2. 若当前 commit 比上个 tag 多了 N 个提交（如 v1.7.0-2-g04bc2fa），提取为 "1.7.0-dev.2+g04bc2fa"；
//   3. 若无 git 环境或报错，fallback 到默认版本号 "1.7.0-dev"。
// providers.exec 而非 Runtime.exec：配置缓存要求配置阶段的外部进程调用登记为 provider 输入，
// 直接 fork 会让缓存条目被丢弃（external process started）。
// --match "v*"：仓里还有 beta-latest 这类非版本 tag，不限制匹配的话 describe 会把它当成
// 版本名返回，拼出 "1.7.0-dev+beta-latest" 这种垃圾版本号。
val gitDescribeOutput = providers.exec {
    workingDir = rootProject.projectDir
    commandLine("git", "describe", "--tags", "--match", "v*", "--always", "--dirty")
    isIgnoreExitValue = true
}.standardOutput.asText

fun gitVersionName(): String = try {
    val raw = gitDescribeOutput.get().trim()
    if (raw.startsWith("v")) {
        val version = raw.substring(1) // 去掉开头的 'v'
        // 如 "1.7.0"、"1.7.0-rc1" 或 "1.7.0-2-g04bc2fa"
        // 将 git describe 格式 "1.7.0-2-g04bc2fa" 转为规范语义化版本 "1.7.0-dev.2+g04bc2fa"
        val devRegex = Regex("""^(\d+\.\d+\.\d+(?:-[a-zA-Z0-9]+)?)-(\d+)-g([0-9a-f]+)(.*)$""")
        val match = devRegex.matchEntire(version)
        if (match != null) {
            val (base, count, hash, dirty) = match.destructured
            "$base-dev.$count+$hash$dirty"
        } else {
            version
        }
    } else if (raw.isNotEmpty()) {
        "1.7.0-dev+$raw"
    } else {
        "1.7.0-dev"
    }
} catch (e: Exception) {
    "1.7.0-dev"
}

// versionCode 从 git 提交数自动生成：随每次提交单调递增，无需手动维护，
// 杜绝"升 versionName 忘升 versionCode"导致升级判定失效。
// 工作目录用 rootProject.projectDir（仓库根），无 git 环境（如下载 zip 构建）时 fallback 到 1。
// CI 额外校验 versionCode 单调（见 .github/workflows/android-release.yml），防 rebase/squash 改写历史导致回退。
val gitCommitCountOutput = providers.exec {
    workingDir = rootProject.projectDir
    commandLine("git", "rev-list", "--count", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText

fun gitCommitCount(): Int = try {
    gitCommitCountOutput.get().trim().toIntOrNull() ?: 1
} catch (e: Exception) {
    1
}

// AI 内置文档（~/.aicode/docs）的源在仓库根的 docs-site/docs：同一份 Markdown 既构建 VitePress
// 文档站，也在这里复制进 assets/docs 打进 APK，保证「站上看到的」与「AI 读到的」永远一致。
// 用纯 Gradle Copy 实现，APK 构建不依赖 Node —— CI 与 F-Droid 只装 JDK+Gradle 即可。
val aiDocsGeneratedDir = layout.buildDirectory.dir("generated/aiDocs")
val syncAiDocs = tasks.register<Sync>("syncAiDocs") {
    description = "把 docs-site/docs 下的用户文档复制进 assets/docs，供 AI 在容器内查阅"
    from(rootProject.layout.projectDirectory.dir("docs-site/docs")) {
        include("**/*.md")
        // index.md 是文档站首页（hero 布局的 frontmatter），对 AI 没有意义
        exclude("index.md")
    }
    into(layout.buildDirectory.dir("generated/aiDocs/docs"))
}

val mihomoScript = rootProject.file("scripts/build-mihomo.sh")
val mihomoAssets = layout.buildDirectory.dir("generated/mihomo/assets")
val stageMihomoGeo = tasks.register<Exec>("stageMihomoGeo") {
    inputs.file(mihomoScript)
    outputs.file(mihomoAssets.map { it.file("mihomo/geoip.metadb") })
    commandLine("bash", mihomoScript, "assets", mihomoAssets.get().asFile)
}
val mihomoLibraries = listOf("arm64-v8a", "x86_64").associateWith { abi ->
    val out = layout.buildDirectory.dir("generated/mihomo/native-$abi")
    val suffix = if (abi == "arm64-v8a") "Arm64" else "X86_64"
    val compile = tasks.register<Exec>("buildMihomo$suffix") {
        inputs.file(mihomoScript)
        inputs.dir(rootProject.file("native/mihomo"))
        inputs.property("abi", abi)
        outputs.file(out.map { it.file("lib/$abi/libaharou_mihomo.so") })
        commandLine("bash", mihomoScript, abi, out.get().asFile)
    }
    // jniLibs 的根目录下必须直接是 ABI 目录，APK 内的 lib/ 层由 AGP 添加。
    files(out.map { it.dir("lib") }).builtBy(compile)
}

android {
    namespace = "com.aharou"
    compileSdk = 36
    buildToolsVersion = "35.0.0"

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.exists()) {
                storeFile = file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
            }
        }
    }

    defaultConfig {
        applicationId = "com.aharou.agent"
        minSdk = 26
        // targetSdk 从 28 升到 35：28 是当年为了绕开 proot 的 W^X / SELinux 限制而锁的，后来 proot 全套
        // 改由 jniLibs 装进 nativeLibraryDir（apk_data_file，允许 execve），就不再需要锁这么低。
        //   · 34 的门槛：前台服务必须声明类型并申请对应权限（否则 startForeground 抛异常）、
        //     共享存储读写改走 MANAGE_EXTERNAL_STORAGE；
        //   · 35 的门槛：Android 15 对 dataSync 前台服务施加上限（24 小时内累计 6 小时），
        //     故终端保活与悬浮窗统一改用 specialUse，并覆写 Service.onTimeout 兜底。
        // 代价：不上 Google Play（MANAGE_EXTERNAL_STORAGE / QUERY_ALL_PACKAGES 均为受限权限）。
        targetSdk = 35
        versionCode = gitCommitCount()
        versionName = gitVersionName()

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    // 按容器镜像拆包：universal 同时含 arm + x86 两套 Alpine rootfs/proot（兼容所有设备但体积大），
    // armsolo 仅含 arm（对应 arm64-v8a），x86solo 仅含 x86（对应 x86_64）
    // ——单架构包体积约为通用包的一半。assets/container/... 由各 flavor 的 sourceSet 提供，
    // ContainerInstaller.ASSET_DIR 在 universal 下按设备 ABI 选其一，在 solo 包里只剩一套故一定命中。
    //
    // 注意：defaultConfig 不再固定 abiFilters，改由各 flavor 维度决定；universal 默认含全部
    // 依赖的 ABI（arm64-v8a + x86_64），单架构包各自收敛到单一 ABI，避免错架构设备加载错误的镜像。
    flavorDimensions += "container"
    productFlavors {
        create("universal") {
            dimension = "container"
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
        create("armsolo") {
            dimension = "container"
            ndk { abiFilters += "arm64-v8a" }
        }
        create("x86solo") {
            dimension = "container"
            ndk { abiFilters += "x86_64" }
        }
    }

    // SIGPIPE 的 JNI 走预编译 .so（src/_armJniLibs、src/_x86JniLibs），不用 AGP 的 externalNativeBuild：
    // 官方 NDK 只带 linux-x86_64 的主机工具链，本机是 aarch64，NDK 里的 CMake/clang 根本跑不起来。
    // 源码在 src/main/cpp，重建用 scripts/build-sigpipe-so.sh；加载失败时 Kotlin 侧自动降级。

    // 容器镜像按 flavor 共享 sourceSet：
    //   _armAssets 仅物理一份 arm 镜像，由 universal + armsolo 共享
    //   _x86Assets 仅物理一份 x86 镜像，由 universal + x86solo 共享
    // 这样单架构包天然只含一套镜像（AGP 资源并集合并：未被引用的目录不参与），
    // universal 含两套；镜像二进制在仓库里也只各一份，无重复。
    // 放弃 ignoreAssetsPattern=dir:x86：实测对 container/x86 整树无效（rc1 已证实）。
    // proot 全套（proot 本体 + 两个 loader + libtalloc/libandroid-shmem）走 jniLibs 而非 assets：
    // 安装器只把 APK 内 lib/<abi>/lib*.so 解压到 nativeLibraryDir，而那是 App 目录里唯一
    // 允许 execve 的位置（SELinux 标签 apk_data_file）。rootfs 仍在 assets→filesDir——
    // 客户机二进制不由内核 execve，而是 proot 的 loader 用 mmap(PROT_EXEC) 映射进内存，
    // 不受 W^X 约束。故命名必须是 lib*.so（libproot-loader32.so 实为 32 位 ELF，同样有效）。
    val preinstalledAssets = providers.environmentVariable("AHAROU_PREINSTALLED_ASSETS").orNull
        ?.takeIf { it.isNotBlank() }?.let { rootProject.file(it) }
    if (preinstalledAssets != null) {
        require(listOf("arm", "x86").all {
            preinstalledAssets.resolve("$it/container/$it/alpine-rootfs.bin").isFile
        }) { "Preinstalled rootfs assets are incomplete; run scripts/stage_preinstalled_assets.py --apply" }
    }
    val armAssets = preinstalledAssets?.resolve("arm") ?: file("src/_armAssets")
    val x86Assets = preinstalledAssets?.resolve("x86") ?: file("src/_x86Assets")
    sourceSets {
        getByName("universal") { assets.srcDir(armAssets) }
        getByName("universal") { assets.srcDir(x86Assets) }
        getByName("armsolo") { assets.srcDir(armAssets) }
        getByName("x86solo") { assets.srcDir(x86Assets) }
        getByName("main").assets.srcDir(mihomoAssets)
        getByName("universal").jniLibs.srcDirs(mihomoLibraries.values.map { it.singleFile })
        getByName("armsolo").jniLibs.srcDir(mihomoLibraries.getValue("arm64-v8a").singleFile)
        getByName("x86solo").jniLibs.srcDir(mihomoLibraries.getValue("x86_64").singleFile)
        getByName("universal") { jniLibs.srcDirs("src/_armJniLibs", "src/_x86JniLibs") }
        getByName("armsolo") { jniLibs.srcDir("src/_armJniLibs") }
        getByName("x86solo") { jniLibs.srcDir("src/_x86JniLibs") }
        // 文档不放在 app/src/main/assets 下，改由 syncAiDocs 从 docs-site/docs 生成后并入
        getByName("main") { assets.srcDir(aiDocsGeneratedDir) }
    }

    buildTypes {
        // debug 加包名后缀 .debug → applicationId 变 com.aharou.agent.debug，与 release（com.aharou.agent）
        // 可同机共存、互不覆盖。IDE 跑 debug 不再因签名不同卸载已装的正式版。
        // 注意：因 applicationId 不同，debug 变体私有目录为 /data/data/com.aharou.agent.debug/，
        // release 已解压的容器 rootfs 与工作区项目在 debug 下不可见（需重新解压/clone），属预期隔离行为。
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 可复现构建：AGP 8.3+ 默认往 APK 写 version-control-info.textproto，
            // 其中 local_root_path 是构建机绝对路径，GitHub CI 与 F-Droid 构建服务器必然不同，
            // 会让两边 APK 字节不一致导致可复现对比失败。关闭之（版本溯源由 git tag/CI 保证）。
            vcsInfo {
                include = false
            }
        }
        // beta 测试版：继承 release 的全部配置（签名/R8/资源压缩/proguard），仅包名后缀 .beta
        // → applicationId 变 com.aharou.agent.beta，可与正式版同机共存、互不覆盖。
        // 由 .github/workflows/beta.yml 在 push main 时构建并上传 Artifacts，供测机验证。
        create("beta") {
            initWith(getByName("release"))
            applicationIdSuffix = ".beta"
            // :terminal-emulator / :terminal-view 无 beta 变体，依赖解析回退到它们的 release 变体。
            matchingFallbacks += "release"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // sora-editor 的 language-textmate 在 API 33 以下设备必须依赖核心库脱糖（minSdk 26）。
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        // UserService 走 AIDL 跨进程接口（app/src/main/aidl），显式开启以免依赖 AGP 默认值。
        aidl = true
    }



    packaging {
        jniLibs {
            // 必须 true：默认（false）下 .so 不解压、直接从 APK 映射，nativeLibraryDir 会是空目录，
            // execve libproot.so 得到 ENOENT。代价是安装后多占一份解压副本（proot 全套约 300KB）。
            useLegacyPackaging = true
            // proot 全套是外部预编译产物，不得被构建流程后处理：当前 NDK 的 strip 认不出它们而
            // 自行跳过，显式声明避开 AGP/NDK 升版后 strip 真的生效而改动字节。
            keepDebugSymbols += setOf(
                "**/libproot.so",
                "**/libproot-loader.so",
                "**/libproot-loader32.so",
                "**/libtalloc.so",
                "**/libandroid-shmem.so",
                // 自编的 SIGPIPE 库：本机没有可用的 NDK strip 工具（aarch64 容器），
                // 让它原样打包，不要交给构建流程后处理。
                "**/libaharou-sigpipe.so",
                "**/libaharou_mihomo.so"
            )
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/LICENSE"
            excludes += "META-INF/LICENSE.txt"
            // bcprov / bcpkix / bcutil 三个 jar 各自带一份同名许可证文件，路径重复。
            excludes += "META-INF/LICENSE.md"
            excludes += "META-INF/license.txt"
            excludes += "META-INF/NOTICE"
            excludes += "META-INF/NOTICE.txt"
            excludes += "META-INF/notice.txt"
            excludes += "META-INF/INDEX.LIST"
            excludes += "/sshj.properties"
            excludes += "/kotlin-tooling-metadata.json"
            excludes += "/DebugProbesKt.bin"
            // bcprov-jdk18on 与 jspecify 都带该 multi-release OSGi 元数据文件，打包路径冲突；
            // 仅是 OSGi MANIFEST，排除即可。
            excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }

    // mp4 必须保持不压缩：PetVideoView 用 `assets.openFd()` 取文件描述符交给 MediaPlayer，
    // 压缩过的 asset 拿不到 fd（会直接抛 FileNotFoundException）。
    // 语言包（traineddata）也不再内置：语言包已改为首次用 OCR 时运行时下载到私有目录
    // （见 TessdataManager），assets 里不再有这类文件，与 noCompress 无关了。
    androidResources {
        noCompress += listOf("mvn", "mp4")
    }

    // 关闭 release 构建的 lint 检查：本仓库只出 GitHub Release 不上 Play，
    // lintVital 在 R8/打包阶段额外吃 CPU 与内存（2 核 7GB runner 易 OOM），且其发现不阻塞发布。
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    // 单测环境不 mock android.jar：让 Log 等调用返回默认值而非抛 "not mocked"，
    // 否则被测代码里偶发的 FileLogger 日志调用会让纯 JVM 单测崩溃。
    testOptions {
        unitTests.isReturnDefaultValues = true
        // Robolectric（迁移测试）需要真实 Android resources
        unitTests.isIncludeAndroidResources = true
        // 失败用例打印完整堆栈：CI 日志默认只留首行，定位迁移校验差异时看不到 Room 的期望/实际结构
        unitTests.all {
            // Robolectric 自带的 Conscrypt 没有 Linux ARM64 JNI，测试启动时改用 JVM 默认提供者。
            if (System.getProperty("os.name").equals("Linux", ignoreCase = true) &&
                System.getProperty("os.arch").lowercase() in setOf("aarch64", "arm64")
            ) {
                it.systemProperty("robolectric.conscryptMode", "OFF")
            }
            it.testLogging {
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }

    // 迁移测试（MigrationTestHelper）在 Robolectric 下从合并后的 assets 读 Room 导出的 schema，
    // 路径为 <databaseClass 全限定名>/<version>.json；AGP 不会把 unit test sourceSet 的 assets
    // 合并进 Robolectric 的 assets（test_config.properties 指向 mergeUniversalDebugAssets），
    // 故挂在 debug 变体上：迁移测试只跑 universalDebug，release 包不会带上 schema。
    sourceSets {
        getByName("debug").assets.srcDir("$projectDir/schemas")
    }
}

// sourceSets 会把文件集合转换成普通目录，不能仅靠 builtBy 传递任务依赖。
androidComponents.onVariants { variant ->
    val prefix = variant.name.replaceFirstChar { it.uppercase() }
    val libraries = when (variant.flavorName) {
        "armsolo" -> listOf(mihomoLibraries.getValue("arm64-v8a"))
        "x86solo" -> listOf(mihomoLibraries.getValue("x86_64"))
        else -> mihomoLibraries.values
    }
    tasks.matching { it.name == "merge${prefix}JniLibFolders" }.configureEach { dependsOn(libraries) }
    tasks.matching { it.name == "merge${prefix}Assets" }.configureEach { dependsOn(stageMihomoGeo) }
}

// 彻底禁用 lintVital<Flavor>Release 任务（三 flavor 各一个），
// 使其不进入 assembleRelease 的任务图——比 lint.checkReleaseBuilds=false 更省构建开销与内存。
// 仅在 release 任务图执行前禁用，避免影响开发期 debug lint。
gradle.projectsEvaluated {
    tasks.matching { it.name.startsWith("lintVital") }.configureEach { enabled = false }
}

dependencies {
    // Compose BOM
    val composeBom = platform("androidx.compose:compose-bom:2026.01.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.compose.animation:animation")

    // Vico 图表（Token 统计趋势图）
    implementation("com.patrykandpatrick.vico:compose-m3:2.4.4")

    // 插件音乐能力（Tools.music.*）需要真正的播放器：Operit 用 ExoPlayer，
    // 系统 MediaPlayer 不支持 HLS 也无法做播放队列的可靠切换。
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")

    // 二维码生成：微信扫码绑定要把 iLink 返回的链接编成可扫的位图（纯 Java，无 native）
    implementation("com.google.zxing:core:3.5.3")

    // Lifecycle + ViewModel
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-process:2.9.0")
    implementation("androidx.activity:activity-compose:1.10.1")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.9.0")

    // Hilt 依赖注入
    implementation("com.google.dagger:hilt-android:2.56.1")
    ksp("com.google.dagger:hilt-compiler:2.56.1")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    // Room 数据库
    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    ksp("androidx.room:room-compiler:2.7.1")

    // DataStore
    implementation("androidx.datastore:datastore-preferences:1.1.4")

    // 网络请求
    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    implementation("com.squareup.retrofit2:converter-gson:2.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // HTML 解析与清洗 (用于 WebFetchTool)
    implementation("org.jsoup:jsoup:1.24.1")

    // 本地 OCR（Tesseract4Android，JitPack）。给不支持视觉的模型补上「读图」能力：
    // 影子屏截图与图片附件会先在本机转成文字再进上下文。
    // JitPack 上 4.9.0 / 4.7.0 的构建产物缺失（其 CI 在 armeabi-v7a 的 CMake configure 阶段失败，POM/AAR 均 404），故锁在 4.8.0。
    implementation("com.github.adaptech-cz.Tesseract4Android:tesseract4android:4.8.0")

    // 协程
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")

    // Kotlin 序列化
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")

    // YAML 解析 (用于 Skill Frontmatter)
    implementation("org.yaml:snakeyaml:2.2")

    // 远程同步 (SFTP/FTP) 与内置 FTP 服务端
    implementation("com.hierynomus:sshj:0.38.0")
    // BouncyCastle：sshj 0.38.0 用 X25519 密钥交换，Android 自带裁剪版 BC 不含该算法，
    // 需显式引入完整版并注册替换（见 AIEditorApp.registerBouncyCastle）。
    // 1.78.1 命中 6 条 OSV 公告（GOST CTR keystream 复用、Name Constraints 绕过、RSA 验签、ASN.1 深度保护等），1.85 起全部修复；
    // 1.87 无误报，同时显式引入 bcpkix 对齐 sshj 0.38.0 传来的 1.75 版 bcpkix/bcutil。
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.87")
    implementation("commons-net:commons-net:3.10.0")
    implementation("org.apache.ftpserver:ftpserver-core:1.2.0")
    implementation("org.slf4j:slf4j-simple:2.0.9")

    // 容器：解压 Alpine rootfs tar.gz（正确处理 symlink/hardlink/权限位）
    implementation("org.apache.commons:commons-compress:1.26.2")
    // xz 解压支持：commons-compress 的 XZCompressorInputStream 依赖此库（解压用户导入的 .tar.xz 镜像）
    implementation("org.tukaani:xz:1.10")

    // Termux 开源终端组件：terminal-emulator 负责 VT100/ANSI 解析与 PTY（自带 native .so），
    // terminal-view 是渲染用的 Android View。经 JitPack 分发（com.github.<user>.<repo> 坐标形式），
    // 避免自行实现终端模拟器。
    implementation(project(":core-pure"))
    implementation(project(":terminal-emulator"))
    implementation(project(":terminal-view"))

    // Material Icons
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material:material-icons-extended")
    // Google 登录页走 Chrome Custom Tabs（WebView 被 Google 封禁）——浏览器移植件依赖
    implementation("androidx.browser:browser:1.8.0")

    // Lucide Icons
    implementation("br.com.devsrsouza.compose.icons:feather:1.1.1")
    // 图片加载（沙箱图库/全屏查看器移植件依赖）
    implementation("io.coil-kt:coil-compose:2.7.0")

    // 可拖拽排序列表（长按拖拽手势，提供商排序用）
    implementation("sh.calvin.reorderable:reorderable:3.1.0")

    // Markdown Renderer
    implementation("com.mikepenz:multiplatform-markdown-renderer-m3:0.41.0")
    // Markdown Renderer — Code Syntax Highlighting
    implementation("com.mikepenz:multiplatform-markdown-renderer-code:0.41.0")
    // 语法高亮引擎（markdown-renderer-code 传递引入，显式声明以供 diff 视图直接使用）
    implementation("dev.snipme:highlights-jvm:1.1.0")
    // LaTeX 数学公式渲染（纯 JVM，无 .so；jlatexmath-android 内置字体资源）
    implementation("ru.noties:jlatexmath-android:0.2.0")

    // 代码编辑器（独立编辑器页）。只取纯 JVM 模块：language-treesitter 与 oniguruma-native 含 .so，
    // 会与 ABI flavor 拆分和 F-Droid 可复现构建冲突，故不引入。
    implementation(platform("io.github.rosemoe:editor-bom:0.24.6"))
    implementation("io.github.rosemoe:editor")
    implementation("io.github.rosemoe:language-textmate")
    // LSP 客户端（官方模块，lsp4j 纯 JVM）：语言服务器跑在容器里，诊断/悬停等交给它。
    implementation("io.github.rosemoe:editor-lsp")
    // editor-lsp 的公开签名直接暴露 lsp4j 类型（DefinitionParams / Location 等），
    // app 侧实现跳转定义要能解析它们；版本与 editor-lsp 传递依赖的那个保持一致。
    implementation("org.eclipse.lsp4j:org.eclipse.lsp4j:1.0.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    // WorkManager — 保活兜底：周期检查 TerminalKeepaliveService 存活并拉起（KeepaliveWorker）
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.hilt:hilt-work:1.2.0")

    // Android WebKit 扩展（提供现代深色模式 WebSettingsCompat / ForceDark 支持）
    implementation("androidx.webkit:webkit:1.12.1")

    // Shizuku：以 adb shell（uid 2000）身份执行命令。api 提供 Shizuku 类与 UserService 绑定，
    // provider 注册 ShizukuProvider（见 AndroidManifest）以跨进程获取 binder。
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // Core Android
    implementation("androidx.core:core:1.16.0")
    // Baseline Profile 安装器：把 baseline-prof.txt 编译出的热路径预编译包在安装时装上，
    // 冷启动与首次交互的快路径直接走 AOT，不用等运行一段时间才被 JIT 暖起来。
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.room:room-testing:2.7.1")
    // room-testing 只把 room-migration 作为 runtime 依赖传递，编译期看不到其 bundle 包；
    // 迁移测试直接读取 SchemaBundle/DatabaseBundle 对账，需要显式声明为编译期依赖。
    testImplementation("androidx.room:room-migration:2.7.1")
    // 单测跑在 JVM 上，android 变体的 .so 不会进 java.library.path；jvm 变体自带
    // linux_x64/arm64 等原生库，BundledSQLiteDriver 才能加载。
    testImplementation("androidx.sqlite:sqlite-bundled-jvm:2.5.0")
    testImplementation("org.robolectric:robolectric:4.15.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("androidx.test.ext:junit:1.1.5")
    // 协程测试：runTest 虚拟时间（替代 runBlocking）+ Dispatchers.setMain（ViewModel 测试基建）
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    // MockK：Kotlin 原生 mock（coEvery/coVerify 协程支持），用于 ViewModel/Repository 依赖打桩
    testImplementation("io.mockk:mockk:1.14.11")
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// 迁移版本号对账：本地手动跑 `./gradlew checkMigrations`（CI 在 workflow 里直接跑脚本）。
// 校验迁移编号连续、SCHEMA_VERSION 一致、已发布迁移未被篡改/复用（详见 scripts/check_migrations.py）。
tasks.register<Exec>("checkMigrations") {
    commandLine("python3", "scripts/check_migrations.py")
    workingDir(rootProject.projectDir)
}

// 架构门禁：禁用组件 import、单文件行数棘轮、双语 strings 一致性（详见 scripts/check_architecture.py）。
// 挂在 preBuild 上，破线直接编不过；本地临时绕开用 `-x checkArchitecture`。
val checkArchitecture = tasks.register<Exec>("checkArchitecture") {
    commandLine("python3", "scripts/check_architecture.py")
    workingDir(rootProject.projectDir)
}

// proot 资产校验：换了 .so 却没同步 assets/proot-runtime.json 时拦下（详见 scripts/check_proot_assets.py）。
val checkProotAssets = tasks.register<Exec>("checkProotAssets") {
    commandLine("python3", "scripts/check_proot_assets.py")
    workingDir(rootProject.projectDir)
}

// assets 合并前必须先生成文档，否则首次构建（或 clean 后）APK 里会没有 docs/。
tasks.named("preBuild") { dependsOn(syncAiDocs, checkArchitecture, checkProotAssets) }
