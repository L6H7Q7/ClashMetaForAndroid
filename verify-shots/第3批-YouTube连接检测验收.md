# CMFA 自动选点 / 连接通知统一 YouTube 检测 · 第 3 批验收回执

- 验收时间：2026-11-30 21:23 – 21:47（北京时间）
- 构建环境：JDK 21（`D:\AI\path\Java\jdk-21.0.13.1+2`）、Go 1.27.4、`app:assembleMetaRelease -x app:downloadGeoFiles`
- 结论：**检测核心逻辑（204/200/302/超时/地区顺序/无偏好/全部失败/旧结果排除）已用 Go 单元测试逐项通过；APK 构建成功，内核符号与 YouTube 地址已确认打进包内。手动启动、应用自动连接、定时更新重连、更新中手动断开这 4 项需要真机，本轮 `adb devices` 为空（无连接设备），标记「未验证」，补验步骤见第五节。**

> 口径说明：本回执把「通过」限定为「本轮实际执行并拿到输出」。单元测试通过 ≠ 真机通过；真机项一律写「未验证」，不拿代码推断冒充实测。

---

## 一、这次改了什么

| 层 | 改动 | 文件 |
| --- | --- | --- |
| 内核 | 新增连接验证包：YouTube `generate_204?cvr_connection_check=1`、单节点 3 秒、只认 HTTP 204、排除旧测速结果；按地区偏好选最快且通过检测的节点；固定后沿组链复核实际出站 | `core/src/main/golang/native/connection/check.go` |
| 内核 | 地区优选组统一用 YouTube 检测地址，并写入 `timeout: 3000`、`expected-status: "204"` | `core/src/main/golang/native/config/process.go` |
| 内核 | 移除旧的「加载时轮询首选地区健康检查」等待（改由连接验证主动测速，避免白等 6 秒和用旧结果误判） | `core/src/main/golang/native/config/load.go`、`region_priority.go` |
| 桥接 | 新增同步 JNI `nativeVerifyConnection()`，返回 JSON（ok/group/node/delay/reason/checked/passed） | `core/src/main/cpp/main.c`、`native/tunnel.go`、`Bridge.kt`、`Clash.kt`、`ConnectionVerification.kt` |
| 服务 | 配置加载 → 恢复保存的选择 → **验证** → 才允许发「连接成功」；验证失败按现有失败流程停止 VPN 并通知 | `ConfigurationModule.kt`、`TunService.kt` |
| 服务 | 成功通知的节点名只认验证结果（实际出站），不再由界面侧猜 | `ConnectionNotifications.kt`、`StatusProvider.kt` |
| 定时 | 重连失败时把 TunService 带出的真实原因写进定时更新通知（「连接未恢复：原因」）；手动断开仍跳过重连 | `ProfileWorker.kt`、`strings.xml` |
| 测试 | 新增 10 个单元测试，覆盖 204/200/302/超时/地区顺序/失败切换/无偏好/全部失败/旧结果排除/直连放行 | `native/connection/check_test.go` |

**没有动的**：订阅分流规则、`mode: direct` 直连模式、机场自带的健康检查配置、假节点剔除逻辑、定时更新的默认间隔。

---

## 二、逐项验收（对应需求第 5 条）

| # | 验收项 | 结果 | 证据 |
| --- | --- | --- | --- |
| 1 | 检测地址返回 **HTTP 204** | ✅ 通过（单元测试） | `TestVerifyAcceptsOnlyHTTP204/204`：`ok=true`，节点 `Test·日本|A`，延迟 2ms |
| 2 | 返回 **HTTP 200** | ✅ 通过（拒绝） | `TestVerifyAcceptsOnlyHTTP204/200`：`ok=false`，原因「1 个候选节点均未在 1s 内返回 HTTP 204」 |
| 3 | 返回 **HTTP 302** | ✅ 通过（拒绝） | `TestVerifyAcceptsOnlyHTTP204/302`：`ok=false`，原因同上（不跟随重定向，直接看状态码） |
| 4 | **超时** | ✅ 通过（拒绝） | `TestVerifyRejectsTimeout`：服务端挂起、单节点 200ms 超时，`ok=false`，原因同上 |
| 5 | **首选地区失败后切下一地区**（日本→美国） | ✅ 通过 | `TestVerifyFallsThroughFailedRegion`：日本节点 `Test·日本|Broken` 连接失败，最终选 `Test·美国|Good`，组名 `🌏 地区优选 - 美国`；日本节点 `LastDelayForTestUrl = 0xffff`（未记为存活） |
| 6 | **无偏好时取组内最快** | ✅ 通过 | `TestVerifyWithoutPreferencesPicksFastest`：慢节点 100ms、快节点 10ms，最终选 `Test·德国|Fast`，组名 `AutoSelect` |
| 7 | **全部失败** | ✅ 通过 | `TestVerifyAllCandidatesFail`：全部返回 200，`ok=false`、`checked>0`、`passed=0`，带失败原因；服务层按现有失败流程停止 VPN |
| 8 | **手动启动**连接成功通知 | ⚠️ 未验证 | 无连接设备（`adb devices` 为空）。代码路径已接：`TunService` → `ConfigurationModule` → `Clash.verifyConnection()` → `ConnectionNotifications.finishIfReady()`；见第三节行号 |
| 9 | **打开应用自动连接** | ⚠️ 未验证 | 同上；`MainActivity.observeStartup` 最终也走 `startClashService()` → 同一条 `TunService` 路径 |
| 10 | **定时更新后重连** | ⚠️ 未验证 | 无设备。代码路径：`ProfileWorker.updateWithVpnRestart` → `EXTRA_PERIODIC_RECONNECT` → `TunService` → 同一条验证路径；失败时通知「连接未恢复：原因」 |
| 11 | **更新期间用户主动断开** | ⚠️ 未验证 | 无设备。逻辑：`ACTION_CLASH_REQUEST_STOP`（非 periodic-pause）→ `manuallyStopped=true` → 更新完成后跳过重连，通知「已跳过 VPN 重连」；VPN 保持断开 |

### 附加验收（需求里点名要求，但不在 11 项清单内）

| 项目 | 结果 | 证据 |
| --- | --- | --- |
| **旧测速结果不会让 200 通过** | ✅ 通过 | `TestMeasureIgnoresStaleHistory`：同一节点先测出 204，再把服务改成 200，第二次必须判失败（说明历史里的旧 204 不算数） |
| **地区顺序优先于延迟** | ✅ 通过 | `TestVerifyPrefersFirstRegion`：日本 120ms、美国 20ms，偏好「日本,美国」仍选日本 |
| **Mihomo 对 200/302 也返回正延迟** | ✅ 已兜底 | `measure()` 除了看 `err`，还回读 `ExtraDelayHistories()[检测地址]`，要求 `alive=true`、最后一条延迟与本次一致、记录时间不早于本次开始；见 `check.go:436` |
| **MATCH,DIRECT 不被拦** | ✅ 通过 | `TestVerifyDirectDefaultPassesThrough`：`MATCH,DIRECT` 直接放行，VPN 不会被验证卡住 |
| **直连模式原行为** | ✅ 通过 | `TestVerifyDirectModePreservesBehaviour`：`mode=direct` 直接返回 `DIRECT`，不测速、不改选择 |
| **实际出站与验证节点不一致时不报成功** | ✅ 已实现 | `confirmRoute()`（`check.go:522`）沿组链取叶子节点，节点名、alive、延迟三项都要对上；不一致时 `ok=false` 并写明「实际出站节点 X 与已验证节点 Y 不一致」 |
| **默认定时更新间隔仍是 6 小时** | ✅ 通过（代码核对） | `service/.../model/Profile.kt:49`：`DEFAULT_UPDATE_INTERVAL = 6 * 60 * 60 * 1000L`；本轮未改动该常量 |

---

## 三、关键实现位置（复核用）

| 行为 | 位置 |
| --- | --- |
| 检测地址 / 单节点 3 秒 | `native/connection/check.go:31-32` |
| 主流程：模式判断 → 默认组 → 地区顺序 → 实际出站复核 | `native/connection/check.go:92` |
| 地区顺序选点（日本→美国→自动选择） | `native/connection/check.go:206` |
| 无偏好取最快 | `native/connection/check.go:283` |
| 单节点测速 + 状态核对 + 旧结果排除 | `native/connection/check.go:436` |
| 固定选择（URLTest/Fallback 用 ForceSet） | `native/connection/check.go:485` |
| 清除上一次的固定选择 | `native/connection/check.go:512` |
| 实际出站复核 | `native/connection/check.go:522` |
| 地区组生成（url/timeout/expected-status） | `native/config/process.go`（`makeTestGroup`） |
| 加载后恢复选择 → 验证 → 失败抛 LoadException | `service/.../module/ConfigurationModule.kt:95-121` |
| 连接成功通知取验证结果 | `service/.../module/ConnectionNotifications.kt`（`finishIfReady`） |
| 定时重连失败原因 | `service/.../ProfileWorker.kt:240-255`；文案 `notification_vpn_verify_failed` |
| VPN 在验证通过后才建立 | `service/.../TunService.kt`（`config.onFirstProfileReady` 之后才 `tun.open()`） |

---

## 四、为什么 200/302 不会再被当成成功

Mihomo 的 `Proxy.URLTest` 有一个容易踩的坑：**HTTP 状态码不匹配时，它照样返回一个正延迟，`err` 还是 nil**；状态码只记录在该检测地址的 `extra` 历史里（`alive=false`、`delay=0`）。如果只看返回值，就会把 200/302 当成成功。

本实现不看返回值就下结论，而是四个条件全部满足才算通过：

1. `URLTest` 返回 `err == nil`；
2. `extra[检测地址].alive == true`；
3. 历史最后一条的 `delay` 非 0，且与本次返回值完全一致；
4. 历史最后一条的时间 **不早于本次测试开始**（排除上一次留下的旧结果）。

对应代码：`native/connection/check.go:436`（`measure`）。测试 `TestMeasureIgnoresStaleHistory` 专门验证第 4 条。

---

## 五、真机补验步骤（等手机连上后执行）

前置：手机开启 USB 调试并连接，`adb devices` 至少有一个 `device`。

```powershell
$adb = 'D:\AI\path\Android\Sdk\platform-tools\adb.exe'
& $adb devices
& $adb install -r 'D:\AI\WorkSpace\ClashMetaForAndroid\app\build\outputs\apk\meta\release\cmfa-2.11.37-meta-arm64-v8a-release.apk'
```

### 5.1 手动启动（第 8 项）

1. 打开 App，点首页「启动」，授予 VPN 权限。
2. 预期：VPN 建立前会先测 YouTube（几秒），随后弹出「连接成功 · 配置 X · 节点 Y」。
3. 证据：
   ```powershell
   & $adb logcat -d -s ClashMetaForAndroid | Select-String 'ConnectionCheck|Connection verified'
   ```
   应出现 `[ConnectionCheck] verified route <组> -> <节点> (<延迟>ms, https://www.youtube.com/generate_204?cvr_connection_check=1)`。
4. 反证：把节点换成 YouTube 打不开的线路（或断开网络），应弹「连接失败」并带原因，VPN 不应停留在「已连接」。

### 5.2 打开应用自动连接（第 9 项）

1. 设置里打开「自动启动」；杀掉 App 后重新打开。
2. 预期：自动连接也先验证，再弹成功通知；节点名与 5.1 的实际出站一致。

### 5.3 定时更新重连（第 10 项）

- 默认间隔是 6 小时，不方便现场等。做法：临时把 `Profile.kt:49` 改为 `1 * 60 * 1000L`，单独构建一个测试包验证；**验证完必须改回 6 小时并重新构建**（本轮未改该常量）。
- 预期成功：定时更新通知「更新 X 成功 / VPN 已重新连接」。
- 预期失败：断开网络或让节点不可用，通知应显示「更新 X 成功 / 连接未恢复：<原因>」，而不是只写「未确认」。

### 5.4 更新期间手动断开（第 11 项）

1. 让定时更新开始（可用上面的 1 分钟测试包）。
2. 在更新窗口内手动点「停止」。
3. 预期：VPN 保持断开，不自动重连；通知为「已断开连接」+「更新 X 成功 / 已跳过 VPN 重连」，不应再出现「连接成功」。

### 5.5 真机日志关键字

```text
[ConnectionCheck] verified route ...
[ConnectionCheck] region 日本 failed YouTube check (N candidates)
Connection verified: <组> -> <节点> (<延迟>ms, <通过数>/<检查数> passed)
```

---

## 六、风险与已知限制

1. **验证在 `tun.open()` 之前执行**：此时内核用底层网络直连节点测 YouTube，不依赖 VPN 自身。若某台机器的系统 DNS 在 VPN 建立前不可用，验证会失败并阻止连接。真机跑通前，这一条属于待确认风险。
2. **全部候选失败会停止 VPN**：这是按「现有失败流程」处理的（`LoadException` → 服务停止 → 失败通知），不是静默降级。
3. **地区组的周期健康检查仍由机场的 provider 配置执行**；YouTube 结果由连接验证主动写入，验证后组的存活判定与 UI 延迟都以 YouTube 为准。长时间运行后若机场健康检查把结果刷成别的地址，下一次连接验证会重新测并覆盖。
4. **总超时 60 秒**：节点特别多且网络很差时，验证可能跑到上限后判失败。单节点仍是 3 秒上限。
5. **通知文案**：失败原因来自 Go 侧，目前是中文；英文界面会看到中文原因，功能不受影响。

---

## 七、产物与证据文件

| 文件 | 内容 |
| --- | --- |
| `app/build/outputs/apk/meta/release/cmfa-2.11.37-meta-arm64-v8a-release.apk` | 47,906,645 字节，MD5 `E73F9FBC352B96E5728CDF568717C4E4`，构建时间 2026-11-30 21:47:49 |
| `build-youtube-check.log` | 构建现场：`BUILD SUCCESSFUL in 1m 45s`，266 tasks（31 executed）；8 个 `externalGolangBuild*` 内核任务全部执行 |
| `verify-shots/第3批-go-test.txt` | 10 个 Go 单元测试完整输出（含每个用例的 PASS 行） |
| `verify-shots/第3批-YouTube连接检测验收.md` | 本回执 |

内核符号核对（从 APK 解出 `lib/arm64-v8a/libclash.so`）：

```text
0000000002e2c364 T verifyConnection
YouTube URL in libclash: True
```

---

## 八、回退方式

- 代码：`git revert <本次提交>`（保留历史），或按文件恢复。
- 安装包：重新安装上一版 APK 即可；本次没有改数据库结构、没有改订阅格式。

---

## 九、下一批从哪接着做

1. 手机连上后，按第五节跑完 8–11 项，把实际节点名、通知文案、logcat 片段补进本文件。
2. 若验证在 `tun.open()` 前不稳定，评估把验证移到 `tun.open()` 之后（需要调整 `ConfigurationModule` 与 `TunService` 的完成信号）。
3. 补英文通知原因（把 Go 的失败原因改成 reason code，由 Kotlin 映射多语言文案）。
