# agent1209 —— 本机环境确认（ClashMetaForAndroid）

> 本文件由 DSH 于 **2026-12-09 18:0x（Asia/Shanghai）** 实测生成，用于接手下一批改动前的环境对账。
> 环境已在本轮补齐并**实测出包成功**（见第 5 节）；仍缺安卓设备，真机行为未验证。
> 项目级常驻说明 `AGENTS.md` 在本仓库根目录**尚不存在**，需要时另建。
>
> **修订 1（2026-12-09 18:2x）**：更正 NDK 结论。原文说"项目没有显式指定 `ndkVersion`、需补装 NDK 27"，是**读文件只读了前 2.5 KB 就下结论**造成的误判。实际 [build.gradle.kts:84](<D:/project/ClashMetaForAndroid/build.gradle.kts:84>) 明确写着 `ndkVersion = "29.0.14206865"`，本机装的正是这一版，**NDK 无需任何动作**。硬阻塞因此只剩 mihomo 子模块一项。

---

## 0. 一句话结论

**JDK 21 / Gradle / SDK（含项目指定的 NDK 29）/ Go / Git / 代理全部就绪，Gradle 与 Go 缓存已被预热过；mihomo 子模块已初始化并补全历史，`:service:compileMetaReleaseKotlin` 与 `app:assembleMetaRelease` 实测均 BUILD SUCCESSFUL。** 唯一缺口是没有连接安卓设备，真机裁决（通知节点是否随地区切换刷新）这轮做不了。

---

## 1. 机器与系统

| 项 | 实测值 |
| --- | --- |
| 主机名 / 用户 | `LQ-WINDOWS` / `LQ` |
| 系统 | Windows 11 `10.0.26300`，x64 |
| CPU | Intel64 Family 6 Model 198 Stepping 2（Ultra 9 275HX），24 逻辑核 |
| 内存 | 63.7 GiB（空闲 49.8 GiB） |
| 磁盘 | C: 空闲 497 GiB；D: 空闲 613 GiB |
| 代理 | `127.0.0.1:7897` 端口 **OPEN** |
| 执行通道 | **仅 DSH 会话内**：`pwsh` 工具被 LQ配置 关闭，Shell 走 `python` + `subprocess`。Codex 一侧可直接用 PowerShell，不受此限 |

---

## 2. 工具链核对（全部实测）

真实路径均为软链解析后的目标目录；入口统一在 `C:/Users/LQ/AppData/Local/Programs/Path/`。

| 组件 | 真实路径 | 版本 | 判定 |
| --- | --- | --- | --- |
| JDK | `C:/Users/LQ/AppData/Local/Programs/Path/Java/jdk-21.0.13.1+2` | Temurin `21.0.13.1+2-LTS` | ✅ 满足 `hideapi` 的 JDK 21 要求 |
| Gradle | 项目 wrapper（dist 已在 `GRADLE_USER_HOME`） | `8.10.2`，Launcher/Daemon JVM `21.0.13.1` | ✅ `gradlew.bat --version` 实跑通过 |
| AGP | Gradle 缓存 `com.android.tools.build:gradle` | `8.8.0` | ✅ 已在本地缓存，无需现下 |
| Kotlin / KSP | Gradle 缓存 | `2.1.0` / `2.1.0-1.0.29` | ✅ 已缓存 |
| golang gradle 插件 | Gradle 缓存 `com.github.kr328.golang` | `1.0.4` | ✅ 已缓存 |
| Android SDK | `C:/Users/LQ/AppData/Local/Programs/Path/Android/sdk` | platforms `android-35`/`android-36`；build-tools `35.0.0`/`36.0.0`；platform-tools `37.0.3` | ✅ `targetSdk 35` 可编 |
| NDK | `C:/Users/LQ/AppData/Local/Programs/Path/Android/sdk/ndk/29.0.14206865` | `29.0.14206865` | ✅ 项目 [build.gradle.kts:84](<D:/project/ClashMetaForAndroid/build.gradle.kts:84>) 显式钉的就是这一版，本机已装同版本 |
| CMake（SDK） | `…/Android/sdk/cmake/3.22.1` | `3.22.1` | ✅ 项目 `CMakeLists.txt` 只要求 3.0 |
| sdkmanager | `…/Android/sdk/cmdline-tools/latest/bin/sdkmanager.bat` | `1.1.16919734`（CLI 已标 deprecation） | ✅ 可用（本轮无需补装任何组件） |
| Go | `C:/Users/LQ/AppData/Local/Programs/Path/Go/go1.27.4`（`GOROOT` 指向 `Go/current`） | `go1.27.4 windows/amd64` | ✅ `go.mod` 要求 1.20 |
| GOPATH / GOMODCACHE | `…/Path/Go/gopath` | 已缓存 46 个 `github.com` 组，含 `metacubex/*` 48 个包 | ✅ mihomo 间接依赖已下载过 |
| Git | `C:/Users/LQ/AppData/Local/Programs/Path/Git/current` | `2.56.1.windows.2` | ✅ `user.name=l6h7q7`、`user.email=2206067241@qq.com` |
| adb | `…/Android/sdk/platform-tools/adb.exe` | `1.0.41 / 37.0.3-16887417` | ✅ 可用；**`adb devices` 为空，无设备** |
| Node / pnpm | `…/Path/Nodejs/current` | `v26.14.0` | 备用，本项目不需要 |
| Python | `…/Path/Python/current` | 由 DSH runtime 驱动 | ✅ 本机执行通道 |

`GRADLE_USER_HOME` = `C:/Users/LQ/AppData/Local/Programs/Path/Gradle/current`，其中：
- `wrapper/dists/gradle-8.10.2-bin` 已存在
- `caches/modules-2/files-2.1` 共 124 个 group，AGP 8.8.0 / Kotlin 2.1.0 / kaidl / golang-plugin 均在

---

## 3. 仓库状态

| 项 | 值 |
| --- | --- |
| 本地路径 | [ClashMetaForAndroid](<D:/project/ClashMetaForAndroid>) |
| 远端 | `git@github.com:L6H7Q7/ClashMetaForAndroid.git`（SSH，clone 实测可用） |
| HEAD | `f4ccc39` `feat: 偏好地区测速排名与首选失败后自动恢复`（2026-12-08 12:38 +0800） |
| 克隆方式 | 浅克隆 `--depth 50`（要查更早历史需 `git fetch --unshallow`） |
| 子模块 | `core/src/foss/golang/clash` → mihomo，**已初始化**，检出 `0455d0d`，并已 `fetch --unshallow --tags` 补全历史（浅克隆会让 CMake 取分支名失败，见 4.1） |
| `app/src/main/assets` | 由 `downloadGeoFiles` 生成、不在 git 里；本轮已手工下载 4 个地理库文件（约 30 MiB），`-x app:downloadGeoFiles` 可继续跳过 |
| `local.properties` | 不存在（`ANDROID_HOME` / `ANDROID_SDK_ROOT` 已设，AGP 可回退读取，非阻塞） |
| `signing.properties` + `release.keystore` | 均不存在（`3214616` 提交已把 keystore 移出仓库）→ release 构建会静默退回 **debug 签名** |
| `gradle/ca-certificates.crt` | 存在，200,116 字节 ✅（`core/build.gradle.kts` 编译前注入 embed 位置） |

项目关键参数（[build.gradle.kts](<D:/project/ClashMetaForAndroid/build.gradle.kts>)、[libs.versions.toml](<D:/project/ClashMetaForAndroid/gradle/libs.versions.toml>)）：
`minSdk 21` / `targetSdk 35`（`compileSdkVersion` 取同一值，:84-86 行）/ `ndkVersion "29.0.14206865"`（:84 行）/ `versionName 2.11.37` / 4 个 ABI（`arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64`）/ 构建要求 JDK 21。

---

## 4. 环境事项与处理

### 4.1 mihomo 子模块：**已初始化（2026-12-09 18:2x）**，但有两个坑

已跑通：`git submodule update --init --depth 1` 走 7897 代理 14 秒，检出 `0455d0d28c4526937380505153e65a843d8612e8`。

**坑 1：`--depth 1` 会让 CMake 配置失败。** [CMakeLists.txt:18-26](<D:/project/ClashMetaForAndroid/core/src/main/cpp/CMakeLists.txt>#L18-L26) 用 `git submodule foreach git branch -r --contains <hash>` 取分支名，再 `list(GET CURRENT_BRANCH 1 …)` + `string(REGEX REPLACE … ${CURRENT_BRANCH})`。浅克隆里 `--contains` 判不出祖先关系 → 输出为空 → 变量展开成 0 个参数 → 报错：

```
CMake Error at CMakeLists.txt:25 (string):
  string sub-command REGEX, mode REPLACE needs at least 6 arguments total to command.
```

**解法**（已执行，10 秒）：把子模块历史补全，让 `origin/Alpha` 可被判定为包含该提交。

```python
subprocess.run(["git","-C",r"D:\project\ClashMetaForAndroid\core\src\foss\golang\clash","fetch","--unshallow","--tags","origin"],
               env={**os.environ,"ALL_PROXY":"socks5://127.0.0.1:7897"})
# 校验：应输出 "  origin/Alpha"
git -C core/src/foss/golang/clash branch -r --contains 0455d0d28c4526937380505153e65a843d8612e8
```

**坑 2：`app/src/main/assets` 由 `downloadGeoFiles` 生成，不在 git 里。** 跳过该任务（`-x app:downloadGeoFiles`）时 asset 目录为空，打出的 APK 缺 `geoip.metadb` / `geosite.dat` / `ASN.mmdb` / `BundleMRS.7z`，真机上 GEOIP/GEOSITE 规则会失效。已按同样 URL 手工下载到 `app/src/main/assets`（合计约 30 MiB）。注意 Gradle 里那段 `URL.openStream()` 不吃 `HTTP_PROXY` 环境变量，直连大概率超时，所以是手工带代理下的。

### 4.2 NDK 版本：已匹配，无需任何动作

项目在 [build.gradle.kts:84](<D:/project/ClashMetaForAndroid/build.gradle.kts:84>) 显式写了 `ndkVersion = "29.0.14206865"`，本机 `…/Android/sdk/ndk/29.0.14206865` 就是这一版，**AGP 8.8.0 内置的默认值 `27.0.12077973` 被项目覆盖，与本机无关**。

`compileSdkVersion(defaultConfig.targetSdk!!)` → `35`（[build.gradle.kts:86](<D:/project/ClashMetaForAndroid/build.gradle.kts:86>)），本机 `platforms/android-35` 已装。

> 教训（写给下次的自己）：本次误判源于**只读了 `build.gradle.kts` 的前 2500 字符**就断言"没有显式指定 ndkVersion"，而 `ndkVersion` 在第 84 行、被截断在视野之外。凡是下"配置缺失"这类结论，必须先 `grep ndkVersion|compileSdk|buildToolsVersion` 全文检索再落笔，不能靠节选片段推断。

### 4.3 无安卓设备（阻塞真机验收，不阻塞编译）

`adb devices` 为空。上批遗留的“真机补验 4 项”与本次改动要验的“先设偏好再连接 / 已连接时改地区”都得等设备到位。

### 4.4 签名：**已接入 lqkey，正式签名包已产出（2026-12-09 18:15）**

`D:\project\lqkey` 已存在且是最新 clone（`1acea5c`，`git pull` 显示 Already up to date），无需另建。已把 `android/release.keystore` + `android/signing.properties` 复制到工程根目录；`git check-ignore` 实测两项都命中 `.gitignore`（第 34、35 行），**不会误提交**。

打包与校验流程已固化成新项目 [lq-pack](<D:/project/lq-pack>)：

```
D:\project\lq-pack\
├─ pack-cmfa.ps1     一键：放密钥 → assemble → 校验指纹 → 收进 dist\
├─ README.md
└─ dist\             5 个正式签名 APK + SHA256SUMS.txt + apk-certs.txt
```

证书三处对齐、校验通过：

| 校验对象 | SHA-256 |
| --- | --- |
| lqkey `keystore-info.txt` 登记值 | `63:E4:04:83:2C:58:9B:C4:CA:A8:8D:F1:FD:3F:27:3A:0C:6A:FC:E5:E7:40:9F:A5:B9:68:00:BC:F5:F1:51:F4` |
| `keytool -list -v` 读 keystore | 同上 ✅ |
| `apksigner verify --print-certs` 5 个 APK | 同上 ✅（DN = `CN=L6H7Q7, OU=Personal, O=L6H7Q7, L=Beijing, ST=Beijing, C=CN`） |

装包提示：之前若装过 debug 签名的测试包，必须先卸载（签名不同不能覆盖）。

---

## 5. 实测构建结果（2026-12-09 18:3x）

环境补齐后**整条链路已实测通过**：

| 命令 | 结果 | 耗时 |
| --- | --- | --- |
| `gradlew.bat :service:compileMetaReleaseKotlin` | ✅ BUILD SUCCESSFUL（只有既有 deprecation 警告） | 34 s |
| `gradlew.bat app:assembleMetaRelease -x app:downloadGeoFiles` | ✅ BUILD SUCCESSFUL，4 个 ABI 的 CMake + Go + R8 + 打包全过 | 55 s（含首次 CMake 配置） |
| 补 assets 后重打 | ✅ BUILD SUCCESSFUL | 10 s（增量） |
| 接入 lqkey 正式签名后重打 | ✅ BUILD SUCCESSFUL，签名 `CN=L6H7Q7, OU=Personal` | 8 s（增量） |
| `D:\project\lq-pack\pack-cmfa.ps1` 端到端 | ✅ 5 个包指纹全 OK 并收进 `dist\` | 7.3 s（增量复用） |

产物（正式签名）：`D:\project\lq-pack\dist\`，见 4.4 与 [lq-pack/README](<D:/project/lq-pack/README.md>)；工程内副本在 `app/build/outputs/apk/meta/release/`。

产物（`app/build/outputs/apk/meta/release/`）：

| 文件 | 大小 |
| --- | --- |
| `cmfa-2.11.37-meta-arm64-v8a-release.apk` | 45.8 MiB（含 geo assets） |
| `cmfa-2.11.37-meta-armeabi-v7a-release.apk` | 26.6 MiB（补 assets 前） |
| `cmfa-2.11.37-meta-x86-release.apk` | 28.7 MiB（补 assets 前） |
| `cmfa-2.11.37-meta-x86_64-release.apk` | 28.4 MiB（补 assets 前） |
| `cmfa-2.11.37-meta-universal-release.apk` | 98.7 MiB（补 assets 前） |

签名：**已改为正式签名**。最早那轮（`signing.properties` 还没放进工程根）产出的是 `CN=Android Debug` 包，那批已被覆盖；现在 `dist/` 与 `app/build/outputs` 里都是 `CN=L6H7Q7, OU=Personal` 的正式签名包（指纹见 4.4）。注意 debug 签名的包与正式签名包**不能互相覆盖安装**，手机上若有旧测试包需先卸载。

未做：真机安装与行为验证（无设备）、Go 单测（`go test ./native/connection`）。

---

## 6. 补齐后的一次性验证命令

```powershell
# 1) 只编 Kotlin（最快，30 秒~2 分钟，先确认代码改动能过）
.\gradlew.bat :service:compileMetaReleaseKotlin
# 2) 出 APK（4 ABI + Go 全量，约 2~6 分钟）
.\gradlew.bat app:assembleMetaRelease -x app:downloadGeoFiles
#    产物：app\build\outputs\apk\meta\release\cmfa-2.11.37-meta-arm64-v8a-release.apk
# 3) Go 侧单测（桌面可跑，不需要设备）
cd core\src\main\golang; go test ./native/connection -count=1 -v
# 4) 装包 + 看验证日志
adb install -r app\build\outputs\apk\meta\release\cmfa-2.11.37-meta-arm64-v8a-release.apk
adb logcat -d -s ClashMetaForAndroid | Select-String 'Connection verified|ConnectionCheck|ChatGPT rank'
```

注意：上面是 PowerShell 写法，Codex / 手工终端可直接照抄。**在 DSH 会话内**执行时，因 `pwsh` 通道被关，统一由 `python` 的 `subprocess.run([...])` 调起，形如
`subprocess.run(["cmd","/c","gradlew.bat",":service:compileMetaReleaseKotlin"], cwd=r"D:\project\ClashMetaForAndroid")`。

---

## 7. 进度（2026-12-09 18:3x 更新）

已完成：

1. ✅ mihomo 子模块初始化 + unshallow（4.1 两个坑都绕过）
2. ✅ 通知节点修复，改动两个文件：
   - `service/.../module/ConnectionNotifications.kt`：节点改为 `Clash.queryTunnelState().activeNode`（内核沿 MATCH 链解析，穿过 hidden 地区组），`verifiedConnection` 只作兜底；`successSent` 单次发送改为「内容变了就用同一 ID 静默覆盖」，切换地区 / 定时重连 / 自动恢复都会更新；断开时 `cancel` 成功通知，清掉残留
   - `service/.../module/StaticNotificationModule.kt`：地区文本同样改读 `activeNode`，删掉 `resolveActiveProxyNode` 那条会落到「自动选择」的路径
3. ✅ 编译验证：`:service:compileMetaReleaseKotlin` 与 `app:assembleMetaRelease` 均通过，APK 已产出

剩余：

4. 真机两场景验证（无设备）：先设偏好再连接 / 已连接时改偏好地区，配合
   `adb shell dumpsys notification --noredact | Select-String -Context 2,12 'com.github.kr328.clash'`
   看 `postTime` 是否随节点变化刷新，`adb logcat -d -s ClashMetaForAndroid | Select-String 'Connection notification|Notification node drift'` 看新加的日志。
5. ✅ 正式签名已接入：lqkey → 工程根，`D:\project\lq-pack` 一键打包 + 指纹校验通过，产物在 `dist\`（见 4.4）。
6. 未跑 Go 单测：`cd core/src/main/golang; go test ./native/connection -count=1 -v`。
