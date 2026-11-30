# PROJECT —— ClashMetaForAndroid（用户 fork 改造）

> 详细交接见同级文件 `ClashMetaForAndroid-交接.md`；本文件是简版索引。
> 真机验证记录集中在 `verify-shots/`。

最后更新：2026-11-30

---

## 一、这次做了什么

在 CMFA（ClashMeta for Android）的**个人 fork** 上做界面与自动化改造。

**本批（2026-11-30）：连接前 YouTube 验证 + 通知如实化**

1. **统一检测标准**：自动选点与连接成功通知都改用与 Windows 客户端（clash-verge-rev）相同的检测口径——`https://www.youtube.com/generate_204?cvr_connection_check=1`、单节点 3 秒、只接受 HTTP 204。
2. **地区顺序保留**：偏好「日本→美国」时先选日本最快且通过检测的节点；日本全失败才试美国；偏好地区都不可用时取组内通过检测的最快节点；直连模式与 `MATCH,DIRECT` 直接放行。
3. **先验证再报成功**：配置加载 → 恢复保存的选择 → 验证 → 复核实际出站，四步走完才发「连接成功」，通知里带实际配置名与节点名；验证失败按现有失败流程停止 VPN 并通知。
4. **定时更新同一条路**：定时更新后的重连也走验证；失败时通知写「连接未恢复：<原因>」；更新期间用户手动断开则保持断开、跳过重连。
5. **回执**：`verify-shots/第3批-YouTube连接检测验收.md`（检测逻辑 10 项单测通过；真机 4 项因无连接设备标「未验证」）。

**之前已完成的：**

- 首页三行左对齐（提交 `66177e3a`），真机实测左边缘偏差 0 像素
- 订阅链接导入修复（`798af2d9`）、首页模式独立入口（`11c7539e`）
- 内核剔除假节点 + 地区优选组（`68d5c24a`）
- 地区偏好完整 Kotlin 侧（勾选 → session override → 内核造组）
- 启动时更新订阅、地区优选、自动连接与通知整理（`e0f1534a`）
- 应用自动启动开关（`288fa5b2`）

---

## 二、关键文件在哪

```
工程根目录   D:\AI\WorkSpace\ClashMetaForAndroid
交接文档     D:\AI\WorkSpace\ClashMetaForAndroid-交接.md

本批核心（YouTube 连接验证）
  core/src/main/golang/native/connection/check.go        ← 检测标准、地区顺序、旧结果排除、实际出站复核
  core/src/main/golang/native/connection/check_test.go   ← 10 个单测（204/200/302/超时/地区回退/无偏好/全失败/旧结果/直连/MATCH,DIRECT）
  core/src/main/golang/native/config/process.go          ← 地区组统一 YouTube 地址 + timeout/expected-status
  core/src/main/golang/native/config/load.go             ← 移除旧的加载时等待
  core/src/main/golang/native/tunnel.go                  ← //export verifyConnection
  core/src/main/cpp/main.c                               ← JNI nativeVerifyConnection
  core/src/main/java/.../core/model/ConnectionVerification.kt
  service/src/main/java/.../module/ConfigurationModule.kt ← 恢复选择 → 验证 → 失败抛 LoadException
  service/src/main/java/.../module/ConnectionNotifications.kt ← 成功通知取验证结果
  service/src/main/java/.../TunService.kt                ← 验证通过后才 tun.open()
  service/src/main/java/.../ProfileWorker.kt             ← 定时重连失败原因
  service/src/main/java/.../StatusProvider.kt            ← verifiedConnection

首页三行布局（旧）
  design/src/main/res/layout/component_large_action_label.xml
  design/src/main/java/.../design/MainDesign.kt
  app/src/main/java/.../MainActivity.kt

地区偏好（旧）
  app/src/main/java/.../RegionSettingsActivity.kt
  design/src/main/java/.../design/RegionSettingsDesign.kt
  service/src/main/java/.../store/ServiceStore.kt
  core/src/main/java/.../core/model/ConfigurationOverride.kt（@SerialName("region-filter")）

验证记录
  verify-shots/第1批验证.md
  verify-shots/订阅导入修复.md
  verify-shots/第2批-三行左对齐验证.md
  verify-shots/第3批-YouTube连接检测验收.md
  verify-shots/第3批-go-test.log
```

---

## 三、怎么跑起来

**编译（必须 JDK 21，否则 hideapi 模块失败）：**

```powershell
$env:JAVA_HOME = 'D:\AI\path\Java\jdk-21.0.13.1+2'
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
.\gradlew.bat --stop        # 单独跑完再编译，否则会打断编译
.\gradlew.bat app:assembleMetaRelease -x app:downloadGeoFiles
```

- 产出：`app\build\outputs\apk\meta\release\cmfa-2.11.37-meta-arm64-v8a-release.apk`
- Kotlin/UI 增量 30 秒 ~ 2 分钟；改 Go 内核全量重编 4 个 ABI 约 2-6 分钟（8 个任务：alpha/meta × 4 ABI）
- 只编译 Kotlin：`.\gradlew.bat :service:compileMetaReleaseKotlin`

**Go 单测（桌面可跑，不需要安卓设备）：**

```powershell
cd core\src\main\golang
D:\AI\path\Go\go\bin\go.exe test ./native/connection -count=1 -v
```

- `native/config` 包依赖 linux 平台代码，桌面只能编译不能跑；用 `GOOS=android ... go test -c` 验证可编译。

**装到手机：**

```powershell
D:\AI\path\Android\Sdk\platform-tools\adb.exe install -r `
  "app\build\outputs\apk\meta\release\cmfa-2.11.37-meta-arm64-v8a-release.apk"
```

**看界面状态（不读图）：**

```powershell
adb shell uiautomator dump /sdcard/ui.xml
adb pull /sdcard/ui.xml
# 读 text= 与 bounds=
```

**看连接验证日志：**

```powershell
adb logcat -d -s ClashMetaForAndroid | Select-String 'ConnectionCheck|Connection verified'
```

**推送（走代理）：**

```powershell
pwsh -NoProfile -File C:\Users\L6H7Q\.dsh\profiles\desktop\local\dsh-lqconfig\scripts\proxy-url.ps1
git push origin main
```

---

## 四、踩过的坑和为什么这么设计

**环境类：**
- **读图必挂** —— 这个环境里 agent 读任何图片都会触发 `unsupported stop reason refusal`，整轮失败。所以 UI 验证一律用 `uiautomator dump` 读控件文字与坐标。
- **编译要 JDK 21** —— `hideapi` 模块按 Java 21 编译，默认 JDK 17 报「无效源发行版: 21」。
- **`gradlew --stop` 不能与编译连写** —— 停止信号延迟生效会打断刚启动的编译。
- **vivo 装包返回值不可信** —— `adb install` 会一边报 `INSTALL_FAILED_ABORTED: User rejected permissions` 一边实际装成功。判定只能靠 `lastUpdateTime` 变化 + 设备端 base.apk 的 md5 与本地一致。
- **启动入口是 `com.github.kr328.clash.MainActivityAlias`** —— 必须写「包名/类名」全形式。
- **Go 桌面跑 `native/config` 测试会失败** —— `native/platform` 是 linux-only；给平台包补 Windows 桩又会牵出 `syscall.Setnonblock` 差异，不划算。连接验证因此单独放在 `native/connection` 包（不依赖 app/platform），保证桌面可测。

**数据类：**
- **Mihomo 对 200/302 也返回正延迟** —— `Proxy.URLTest` 只在 dial/请求失败时返回 error；状态码不匹配只体现在 `extra[检测地址]`（`alive=false`、`delay=0`）。所以 `measure()` 必须回读 extra，不能只看返回值。
- **旧测速结果会骗人** —— 历史队列里可能留着上一次的 204；本实现额外要求「最后一条记录时间不早于本次测试开始」。
- **保存的选择会切走已验证节点** —— `SelectionDao` 在 load 后恢复选择；验证必须放在恢复之后执行，并清掉 Fallback/URLTest 上的固定选择（`ForceSet("")`），否则地区顺序会被旧选择绕过。
- **组名会带 `(2)` 后缀** —— 重名时 `reserveName` 会加后缀；地区匹配统一用「以 ` - 地区名` 结尾」，不写死完整组名。
- **假节点** —— 名字含「剩余流量」「套餐到期」等文案的条目不是真节点，选中即断网；Kotlin 侧 5 类关键字过滤 + 内核侧无条件剔除。

**设计取舍：**
- **验证放在 `tun.open()` 之前** —— 内核测速走底层网络直连节点，不需要 VPN 自己；这样 VPN 建立时出口已经是验证过的节点，不会出现「已连接但节点不可用」的中间态。代价是系统 DNS 在 VPN 前不可用时验证会失败（真机待确认）。
- **验证失败就停 VPN** —— 复用现有 `LoadException` 失败流程，避免静默降级成「已连接但打不开」。
- **同步 JNI 而不是回调** —— 验证最长 60 秒，放在 `Dispatchers.IO` 调用即可；比新增一套 JNI 回调桥接简单，也更容易在日志里定位。
- **无偏好时覆盖用户选择** —— 需求明确要求「取组内通过检测的最快节点」，所以验证会 Set 组选择；用户运行中手动改选择不受影响（只在下一次连接时重新验证）。
- **区间检测地址统一到 YouTube** —— 以前地区组抄机场的 url-test 地址（多为 gstatic），UI 延迟与真实可用性两套标准；现在组、验证、通知都只认 YouTube。

---

## 五、下次从哪接着做

**开工先确认状态：**

```powershell
cd D:\AI\WorkSpace\ClashMetaForAndroid
git log --oneline -5
git status --short
```

**待办（按优先级）：**

1. **真机补验第 3 批第 8–11 项**（无设备，详见 `verify-shots/第3批-YouTube连接检测验收.md` 第五节）：手动启动、打开应用自动连接、定时更新重连、更新期间手动断开。
2. 若真机上验证在 `tun.open()` 前不稳定：评估把验证移到 `tun.open()` 之后（调整 `ConfigurationModule` 与 `TunService` 的完成信号）。
3. 把 Go 的失败原因改成 reason code，由 Kotlin 映射多语言文案（目前英文界面会看到中文原因）。
4. 定时更新缩短间隔的真机验证：临时改 `Profile.kt` 的 `DEFAULT_UPDATE_INTERVAL` 为 1 分钟构建测试包，**验证后改回 6 小时并重新构建**。
5. 提交并推送本批改动（若尚未推送）。

**待确认事项：**

- 手机（vivo V2507A）当前未连接，`adb devices` 为空；真机项均未验证。
- 本批未改 `DEFAULT_UPDATE_INTERVAL`，默认仍是 6 小时（`Profile.kt:49`）。
