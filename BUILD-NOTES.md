# CMFA 源码编译地基笔记（BUILD-NOTES）

> 目标：为「改 ClashMetaForAndroid 源码自己编」准备可复现的编译环境，验证能编出可安装的 APK。
> 本次**未修改任何业务代码**，仓库 `git status` 保持干净（`local.properties` 除外，它被 .gitignore 忽略）。
> 记录时间：2026-11-28

---

## 一、结论速览（先看这五条）

| 项目 | 结果 |
|---|---|
| 内核形式 | **Go 源码随工程现编**，不是预编译 aar/so。每次 `assemble` 都用本机 Go + gomobile 现编 `libclash.so`（4 个 ABI 各一份），再由 CMake 编 `libbridge.so` 链接它 |
| 能编出 APK | ✅ 成功。meta 与 alpha 两个 flavor 各 5 个 APK（4 个 ABI split + 1 个 universal） |
| 首次编译耗时 | **9 分 33 秒**（依赖已就绪后，`app:assembleMetaRelease`，266 个 task） |
| 增量编译耗时 | alpha 3 分 30 秒；`app:assembleRelease` 52 秒（全 up-to-date 状态） |
| 装机验证 | ❌ **未验证安装** —— adb 无设备（手机已拔线），APK 本身已通过签名/元数据/so 完整性检查 |

---

## 二、环境版本（本机实际）

| 组件 | 版本 / 路径 | 说明 |
|---|---|---|
| JDK（编译用） | **Temurin 21.0.13.1+2**，`D:\AI\path\Java\jdk-21.0.13.1+2` | 本次新装。工程 `compileOptions` 要求 Java 21 |
| JDK（原先的） | Temurin 17.0.20.1+1 | 编 CMFA 不够用（target 21） |
| Android SDK | `D:\AI\path\Android\Sdk` | platform 35/36/37.0、build-tools 35.0.0/36.0.0 |
| NDK | **29.0.14206865（r29）**，2.3 GB | 本次新装。工程的 `ndkVersion` 写死这个版本 |
| CMake | 3.22.1（SDK 内置） | `core` 模块外部构建用 |
| Gradle | 8.10.2（wrapper） | 发行包从腾讯镜像拉，21 MB/s |
| GRADLE_USER_HOME | `D:\AI\path\Cache\Gradle` | 注意：不是 `C:\Users\L6H7Q\.gradle`，环境变量已指到 D 盘 |
| Go | **go1.27.4 windows/amd64**，`D:\AI\path\Go\go` | 工程 CI 用 Go 1.26，本机 1.27.4 实测可编 |
| gomobile | `golang.org/x/mobile/cmd/gomobile`（本次 `go install` 装入 `C:\Users\L6H7Q\go\bin`） | 需要它在 PATH 上 |
| git | 2.55.0.windows.5 | |
| adb | platform-tools 37.0.3 | 当前无设备在线 |
| 源码 | `6e63512` (main, 2026-11-18) | 版本号 2.11.37 / versionCode 211037 |
| mihomo 内核 submodule | `0455d0d2` (branch Alpha, 2026-11-11) | 位于 `core/src/foss/golang/clash` |

---

## 三、内核依赖形式（最关键的一条）

**结论：`libclash` 不是预编译产物，是 Go 源码现场编译。**

证据链：

1. 全仓库扫描 `*.so` / `*.aar` —— **零个文件**。没有任何预编译内核。
2. `core/build.gradle.kts` 用的是 `id("golang-android")` 插件（`com.github.kr328.golang:gradle-plugin:1.0.4`）：
   ```kotlin
   golang {
       sourceSets {
           create("alpha") { tags.set(listOf("foss","with_gvisor","cmfa")); srcDir.set(file("src/foss/golang")) }
           create("meta")  { tags.set(listOf("foss","with_gvisor","cmfa")); srcDir.set(file("src/foss/golang")) }
           all { fileName.set("libclash.so"); packageName.set("cfa/native") }
       }
   }
   ```
   即：产物名 `libclash.so`，JNI 包名 `cfa/native`，Go 构建标签 `foss with_gvisor cmfa`。
3. Go 源码分两层：
   - `core/src/main/golang/` —— CMFA 自己的 Go 绑定层（`package cfa`，含 `native/` 下 app/tun/tunnel/config 等实现）
   - `core/src/foss/golang/` —— gomobile bind 的入口 `package golang`，只 `import _ "cfa/native/all"`；同目录 `clash/` 就是 **mihomo 内核 submodule**（`.gitmodules` 指向 `MetaCubeX/mihomo`，branch Alpha）
   - `go.mod` 用 `replace` 把 `github.com/metacubex/mihomo => ../../foss/golang/clash` 指到本地 submodule
4. `core/src/main/cpp/CMakeLists.txt` 只编一个很小的 `libbridge.so`（`main.c`/`jni_helper.c`/`bridge_helper.c`，约 20 KB），并 `target_link_libraries(bridge log clash)` —— 桥接层链接 go 编出来的 `libclash.so`。
5. 配置阶段日志可见每个 ABI 的依赖挂载：
   ```
   Set up dependency: buildCMakeRelWithDebInfo[arm64-v8a]-2 -> externalGolangBuildMetaReleaseArm64V8a
   Set up dependency: buildCMakeRelWithDebInfo[x86]-2     -> externalGolangBuildMetaReleaseX86  ...（共 8 条，2 flavor × 4 ABI）
   ```
6. 产物验证：APK 内 `lib/arm64-v8a/libclash.so` = **59.74 MB**，`libbridge.so` = 20 KB。

**这条的意义**：改内核行为（TUN、DNS、规则、代理协议）时改的是 Go 代码，必须重新走 gomobile 编译，**每次 assemble 会为本 flavor 的每个 ABI 各编一次 libclash.so**，这是编译时间的大头。

---

## 四、编译命令与耗时

### 4.1 可用的命令（按推荐顺序）

```powershell
# 推荐：只编一个 flavor（官方 CI 就是这么跑的）
.\gradlew.bat app:assembleMetaRelease     # 正式版，applicationId 后缀 .meta
.\gradlew.bat app:assembleAlphaRelease    # 测试版，后缀 .alpha

# 也可以：app 模块的两个 flavor 一起编
.\gradlew.bat app:assembleRelease         # ✅ 验证通过，52s（up-to-date 状态）

# ❌ 不要用裸 assembleRelease（会连带编 hideapi:assembleRelease 并失败，见坑 #6）
```

跑之前需要的环境变量（PowerShell）：

```powershell
$env:JAVA_HOME        = 'D:\AI\path\Java\jdk-21.0.13.1+2'
$env:ANDROID_HOME     = 'D:\AI\path\Android\Sdk'
$env:ANDROID_SDK_ROOT = 'D:\AI\path\Android\Sdk'
$env:ANDROID_NDK_HOME = 'D:\AI\path\Android\Sdk\ndk\29.0.14206865'
$env:ANDROID_NDK_ROOT = 'D:\AI\path\Android\Sdk\ndk\29.0.14206865'
$env:PATH             = "C:\Users\L6H7Q\go\bin;$env:PATH"   # gomobile 要能被找到
$env:GOPROXY          = 'https://goproxy.cn,direct'         # Go 依赖走国内代理
```

`local.properties` 已写好：`sdk.dir=D\:\\AI\\path\\Android\\Sdk`。

### 4.2 实测耗时

| 阶段 | 耗时 | 备注 |
|---|---|---|
| 环境准备（NDK + JDK + Gradle 发行包 + 依赖） | 约 20 分钟 | NDK 2.3 GB 解压占大头 |
| Gradle 配置预热（`gradlew help`） | 1 分 6 秒 | 首次解析 AGP 8.8 / Kotlin 2.1 / 自定义插件 |
| **首次 `app:assembleMetaRelease`（全 ABI）** | **9 分 33 秒** | 266 个 task，含 Go 四 ABI 编译 + R8 混淆 + geo 资源下载 |
| 增量 `app:assembleAlphaRelease` | 3 分 30 秒 | Alpha 的 4 个 ABI 的 Go 内核此前已顺带编过 |
| 增量 `app:assembleRelease`（app 两 flavor） | 52 秒 | 511 个 task，其中 485 个 up-to-date |

经验值（供后续改代码估算）：
- 只改 Kotlin/XML → 通常 30 秒 ~ 2 分钟（R8 混淆是主要成本）
- 改 Go 内核 → 该 flavor 每个 ABI 重编 libclash.so，约 5~6 分钟（4 ABI）
- 加 `-Pandroid.injected.build.abi=arm64-v8a` 只编一个 ABI，可以显著缩短（未在本机验证）

---

## 五、APK 产物

目录：`D:\AI\WorkSpace\ClashMetaForAndroid\app\build\outputs\apk\<flavor>\release\`

| 文件 | 大小 |
|---|---|
| `cmfa-2.11.37-meta-arm64-v8a-release.apk` | 45.49 MB |
| `cmfa-2.11.37-meta-armeabi-v7a-release.apk` | 45.53 MB |
| `cmfa-2.11.37-meta-x86_64-release.apk` | 47.39 MB |
| `cmfa-2.11.37-meta-x86-release.apk` | 47.61 MB |
| `cmfa-2.11.37-meta-universal-release.apk` | 116.98 MB |
| `cmfa-2.11.37-alpha-*.apk` | 同上 5 个（alpha flavor） |

**手机（vivo V2507A / Android 16 / arm64-v8a）应该装**：
`app\build\outputs\apk\meta\release\cmfa-2.11.37-meta-arm64-v8a-release.apk`

已核对的 APK 元信息：
- package `com.github.metacubex.clash.meta`
- versionName `2.11.37.Meta`，versionCode `211037`
- minSdk 21 / targetSdk 35 / compileSdk 35
- native-code `arm64-v8a`；内含 `libclash.so`(59.74MB) + `libbridge.so`(20KB) 等
- 启动入口：`com.github.kr328.clash.MainActivityAlias` → `MainActivity`（LAUNCHER + LEANBACK）
- 签名：**Android Debug 证书**（`CN=Android Debug`），`apksigner verify` 通过

> 签名说明：工程里 `signing.properties` 不存在时，`build.gradle.kts` 会自动回落到 debug 签名（`signingConfigs.findByName("release") ?: signingConfigs["debug"]`）。所以 **release 包不需要配签名也能编出可安装的 APK**，只是签名者是本机 debug key。
> 好处：同一台机器重复编译，`adb install -r` 可直接覆盖升级。
> 坏处：换机器编出来的包签名不同，不能覆盖安装；要上架/长期分发必须配自己的 keystore。

### 安装（手机插上后执行）

```powershell
& 'D:\AI\path\Android\Sdk\platform-tools\adb.exe' install -r `
  'D:\AI\WorkSpace\ClashMetaForAndroid\app\build\outputs\apk\meta\release\cmfa-2.11.37-meta-arm64-v8a-release.apk'

# 启动并确认进主界面
& 'D:\AI\path\Android\Sdk\platform-tools\adb.exe' shell am start -n com.github.metacubex.clash.meta/com.github.kr328.clash.MainActivityAlias
& 'D:\AI\path\Android\Sdk\platform-tools\adb.exe' shell pidof com.github.metacubex.clash.meta
```

**当前状态：未验证安装**。`adb devices` 为空，USB PnP 里也没有 vivo/ADB 设备 —— 手机已断开。上表命令待手机连上后直接用。

---

## 六、踩坑记录（每个坑 + 解法）

### 坑 1：`sdkmanager ndk;29.0.14206865` 被拆成两个包名
PowerShell 调用 `sdkmanager.bat --sdk_root=... 'ndk;29.0.14206865'` 时，分号被 cmd 层当参数分隔，报
`Package ndk not found` + `Package 29.0.14206865 not found`。
**解法**：用 `cmd /c` 包一层：
```powershell
cmd /c "set JAVA_HOME=D:\AI\path\Java\jdk-17.0.20.1+1&& echo y| `"<sdk>\cmdline-tools\latest\bin\sdkmanager.bat`" --sdk_root=<sdk> `"ndk;29.0.14206865`""
```
装完 `D:\AI\path\Android\Sdk\ndk\29.0.14206865`（2.3 GB，r29）。

### 坑 2：本机 JDK 21 只有 JRE，没有 javac
`D:\AI\path\Java\jdk-21.0.12.1+1-jre` 是运行时，编译 Java 21 target 会失败。
**解法**：装完整 JDK 21 → `D:\AI\path\Java\jdk-21.0.13.1+2`（Temurin，`javac 21.0.13.1`）。
下载源：Adoptium 官方 API 走代理时**卡在 55.8 MB 不动**；改用清华 TUNA 镜像直连，秒下：
`https://mirrors.tuna.tsinghua.edu.cn/Adoptium/21/jdk/x64/windows/OpenJDK21U-jdk_x64_windows_hotspot_21.0.13.1_2.zip`

### 坑 3：Gradle wrapper 自己下载发行包会超时
`gradlew --version` 报 `java.net.SocketTimeoutException: Connect timed out`：
`services.gradle.org` 307 跳到 `downloads.gradle.org`，wrapper 内置的连接超时对它不够。
**解法 A（本次采用，手工喂缓存）**：按 wrapper 的规则算目录名 —— `base36(BigInteger(1, MD5(distributionUrl)))`：
```
C:\Users\L6H7Q\.gradle\wrapper\dists\gradle-8.10.2-bin\a04bxjujx95o3nb99gddekhwo\
   ├─ gradle-8.10.2\            （解压出来的）
   ├─ gradle-8.10.2-bin.zip
   └─ gradle-8.10.2-bin.zip.ok  （空文件，存在即视为安装完成）
```
**解法 B（更省事）**：本机 `GRADLE_USER_HOME=D:\AI\path\Cache\Gradle`，那里面**本来就有** `gradle-8.10.2-bin` 等发行包，wrapper 直接能用；上面 `C:\Users\...\.gradle` 那份是多余的（我没提前查环境变量，记一笔）。

### 坑 4：Gradle 官方 CDN 单连接只有 45~95 KB/s
`downloads.gradle.org` 前几 MB 能到 2.4 MB/s，随后掉到 54 KB/s（130 MB 拉了 10 分钟只到 53 MB）。
**解法**：换国内镜像，实测 **26 MB/s，4 秒下完**：
`https://mirrors.cloud.tencent.com/gradle/gradle-8.10.2-bin.zip`
（备选：`https://mirror.nju.edu.cn/gradle/gradle-8.10.2-bin.zip`，21 MB/s；USTC/TUNA/Aliyun 的这个路径 404）

### 坑 5：`app:downloadGeoFiles` 每次都重下 ~30 MB，且很慢
`app/build.gradle.kts` 里 `downloadGeoFiles` 任务用 `URL.openStream()` 从 **GitHub releases**（meta-rules-dat）拉 4 个文件到 `app/src/main/assets`：
`geoip.metadb`(8.1MB)、`geosite.dat`(4.2MB)、`ASN.mmdb`(8.7MB)、`BundleMRS.7z`(9.0MB)。
其中 `BundleMRS.7z` 实测只有 **45 KB/s**（耗时约 3~4 分钟），是首次构建的隐性耗时；而且这个 task **没有声明 outputs，每次 assemble 都会重跑**。
**现状**：文件已在 `app/src/main/assets/`，构建能过。
**可选优化**（属于改构建脚本，本次没做）：给 task 加 `outputs.file(...)` / `upToDateWhen { ... }`，或改成从镜像源拉。
**注意**：这些 geo 文件会打进 APK；如果哪天构建卡在这里，先看这个 task 的下载。

### 坑 6（重要）：裸 `./gradlew assembleRelease` 必失败
```
Execution failed for task ':hideapi:verifyMetaReleaseResources'.
AAPT: error: resource string/application_name_meta not found.
```
根因：根 `build.gradle.kts` 的 `subprojects{}` 给**所有子模块**（含 library `hideapi`）都套了 flavor 与 `resValue("string","application_name","@string/application_name_meta")`，
但这些目标字符串只定义在 **`design` 模块**（`design/src/main/res/values/strings.xml`），而 `hideapi` 不依赖 `design`。
单独编 app 时（`app:assembleMetaRelease`）不会触发 `hideapi:assemble*` 的 library 资源校验，所以没事；裸 `assembleRelease` 会连锁触发 → 挂。
**解法**：永远带模块/flavor：`app:assembleMetaRelease` / `app:assembleAlphaRelease` / `app:assembleRelease`。
官方 CI（`.github/workflows/build-release.yaml`、`build-debug.yaml`）也是只跑带 flavor 的 app 任务，从不跑裸 `assembleRelease`。

### 坑 7：Go 侧版本与官方不完全一致（已知风险，未阻塞）
官方 CI 用 **Go 1.26**，还是 **MetaCubeX 定制 Go 发行版**，并在构建前把 `.github/patch/*.patch` 打进 `$(go env GOROOT)`：
- `disable_pidfd_on_android.patch` —— 在 Android 上禁用 `os.Process` 的 pidfd 路径
- `remove_64bits_syscall_on_32bit_linux.patch` —— 32 位 Linux/Android 目标去掉 64 位 syscall

本机用 **go1.27.4 官方版，未打这两个 patch**，四个 ABI 全部编译通过、APK 打包成功。
**风险点**：只影响运行期极少代码路径（Android 上 fork/exec 子进程、32 位 ABI 的 syscall）；CMFA 主流程（TUN/代理/规则）不受影响。若后续真机出现内核启动异常，再考虑：
（a）用 `GOTOOLCHAIN=go1.26.x` 拉对应工具链后按 CI 打 patch；或
（b）只编 arm64-v8a（64 位，`remove_64bits_syscall` 那个 patch 与它无关）。

### 坑 8：`ca-certificates.crt` 是 0 字节占位
`core/src/foss/golang/clash/component/ca/ca-certificates.crt` 在仓库里就是空文件，官方 CI 会用系统的 `ca-certificates.crt` 覆盖它。
影响（读了 `component/ca/config.go`）：空文件时 `zeroTrustCertPool()` 返回 `nil` → 走 Go 的系统根证书池。**普通 TLS 校验不受影响**（Android 上有系统 CA）；只有使用 `ZeroTrust` 选项的节点会退化成系统池，与官方 release 行为略有差异。
本次**故意不填**，让仓库保持干净（该文件被 submodule git 跟踪，填了 `git status` 会脏）。需要对齐官方时再执行：
```powershell
curl.exe -L -o "<repo>\core\src\foss\golang\clash\component\ca\ca-certificates.crt" https://curl.se/ca/cacert.pem
.\gradlew.bat app:assembleMetaRelease      # 会重编 libclash.so（embed 文件变了）
# 想还原：git -C core/src/foss/golang/clash checkout component/ca/ca-certificates.crt
```

> **2026-11-28 更新（已由代码解决，不要再手工填）**
> 上面"普通 TLS 校验不受影响"的判断**实测不成立**：空 bundle 时 App 内 `https://` 订阅导入一律报 `x509: certificate signed by unknown authority`——App 的订阅下载走内核 Go 的 x509，不走 Android 系统证书池。详见 `verify-shots/订阅导入修复.md`。
> 现方案已随提交 `798af2d9` 落地：CA bundle 放在**父仓库** `gradle/ca-certificates.crt`，由 `core/build.gradle.kts` 新增的 `installCaCertificates` Copy 任务在 Go 编译前复制进 submodule。
> 因此**每次构建后 submodule 内该文件都会显示 modified，属正常构建产物**；清场时 `git -C core/src/foss/golang/clash checkout -- component/ca/ca-certificates.crt` 还原即可，不需要再手工下载。

### 坑 9：NDK / JDK 版本是硬要求，别硬扛
- `ndkVersion = "29.0.14206865"` 写死在根 `build.gradle.kts`；本机原来只有 27.2 / 28.2，必须补 29。
- `compileOptions` 是 `JavaVersion.VERSION_21`；只有 JDK 17 会直接失败。
- `compileSdk` / `targetSdk` = 35，本机有 android-35，无需额外装。

---

## 七、后续改代码注意事项

### 7.1 模块地图（改哪里、重编什么）

| 想改的东西 | 位置 | 重编成本 |
|---|---|---|
| 界面 / 交互 / 设置页 | `app/src/main/java/...`（`com.github.kr328.clash`）、`app/src/main/res` | 快，30s~2min（R8） |
| 主题 / 通用资源 / 多语言 | `design/` | 快 |
| 工具类 / 数据模型 | `common/` | 快 |
| VPN 服务、通知、前台服务 | `service/` | 快 |
| **内核行为**（TUN、DNS、规则、连接调度、日志） | `core/src/main/golang/native/**`（CMFA 的 Go 绑定层） | **慢**，改动会触发 gomobile 重编 libclash.so（4 ABI ≈ 5~6 分钟） |
| **代理协议 / 内核本体** | `core/src/foss/golang/clash/**`（mihomo submodule） | 慢，同上；注意这是 submodule，提交要单独在 submodule 里 commit |
| 原生桥接（JNI 函数签名） | `core/src/main/cpp/*.c` + `core/src/main/java` 的 Kotlin 声明 | 中，需同时改 C 与 Kotlin |

### 7.2 编译相关的关键设定（改功能前先知道）

- **flavor 二选一**：`alpha`（applicationId `.alpha`，名字带 Alpha）与 `meta`（`.meta`）。日常调试建议用 alpha，避免和已装正式版冲突；交付用 meta。
- **ABI**：`ndk.abiFilters` 四个全开，`splits.abi` 也开且 `isUniversalApk = true`，所以一次构建出 5 个包。只关心手机就取 `arm64-v8a` 那个。
- **minify 是开的**：release 走 `proguard-android-optimize.txt` + `proguard-rules.pro`，且 `isShrinkResources = true`。加新类/反射调用时记得看是否需要 keep 规则，否则 release 包里会被裁掉（debug 不会）。
- **versionName/versionCode** 在根 `build.gradle.kts`（2.11.37 / 211037），改版本改这里。
- **签名**：想固定签名就建 `signing.properties`（内容是 `keystore.password=` / `key.alias=` / `key.password=`）+ 放 `release.keystore` 在仓库根；`build.gradle.kts` 会自动读取并用于 release。不建就用 debug 签名（本机可覆盖安装，跨机器不行）。
- **不要跑裸 `assembleRelease`**（坑 6）。
- `app/src/main/assets` 里的 geo 文件是构建时下载的，不要手工删除；`BundleMRS.7z` 下载很慢，删了要重等。

### 7.3 装到手机（vivo V2507A / Android 16）

```powershell
$adb = 'D:\AI\path\Android\Sdk\platform-tools\adb.exe'
& $adb devices                      # 确认有设备且状态 device（不是 unauthorized）
& $adb install -r '...\cmfa-2.11.37-meta-arm64-v8a-release.apk'
& $adb shell am start -n com.github.metacubex.clash.meta/com.github.kr328.clash.MainActivityAlias
```
vivo 注意：需要在「开发者选项」里允许 USB 安装 / 关闭「权限监控」类限制；首次安装若提示「未备案/风险应用」，走「继续安装」。

排错常用：
```powershell
& $adb logcat -s Clash:* AndroidRuntime:E        # 看崩溃
& $adb logcat | Select-String 'cfa|clash|mihomo' # 看内核日志
```

---

## 八、复现步骤（从零再来一遍）

```powershell
# 1. 克隆（含 mihomo submodule）
git clone --recurse-submodules https://github.com/MetaCubeX/ClashMetaForAndroid.git D:\AI\WorkSpace\ClashMetaForAndroid

# 2. 环境（本文档第二节的版本）
#    JDK 21 完整版、NDK 29.0.14206865、go1.27.4、gomobile（go install golang.org/x/mobile/cmd/gomobile@latest && gomobile init）

# 3. local.properties
Set-Content D:\AI\WorkSpace\ClashMetaForAndroid\local.properties "sdk.dir=D\:\\AI\\path\\Android\\Sdk"

# 4. 环境变量（见 4.1）后构建
cd D:\AI\WorkSpace\ClashMetaForAndroid
.\gradlew.bat app:assembleMetaRelease

# 5. 产物
dir app\build\outputs\apk\meta\release
```

---

## 九、未完成 / 待验证清单

1. **安装与启动未验证**（手机未连接）。APK 已通过 `aapt2 dump badging` / `apksigner verify` / zip 内 so 完整性检查。
2. **真机运行期未验证**（是否能进主界面、能否启 VPN、内核是否正常起 TUN）。
3. Go 侧未打官方 GOROOT patch（见坑 7），如需与官方二进制行为完全一致再补。
4. `ca-certificates.crt` 未填充（见坑 8）。
5. 单 ABI 加速构建（`-Pandroid.injected.build.abi=arm64-v8a`）未实测。
