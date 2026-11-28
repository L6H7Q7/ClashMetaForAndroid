# PROJECT —— ClashMetaForAndroid（用户 fork 改造）

> 详细交接见同级文件 `ClashMetaForAndroid-交接.md`。本文件是简版索引。

最后更新：2026-11-28

---

## 一、这次做了什么

在 CMFA（ClashMeta for Android）的**个人 fork** 上做界面与功能改造，目标是把首页做成三行左对齐的信息卡，并补上几个实用的自动化能力。

**已完成的：**

1. **首页模式独立入口** —— 「规则/全局/直连」切换从卡片里拆出成独立一项，代理行副标题改显示当前节点（提交 `11c7539e`）
2. **订阅链接导入修复** —— 修掉 App 内订阅 URL 导入失败，并补上失败原因提示（提交 `798af2d9`）
3. **首页卡片三行左对齐**（提交 `66177e3a`，17 文件 +409/−22）
   - 卡片文字区改为 `0dp` + `layout_weight=1`，新增第三行 `subtext2`
   - 运行卡片：`运行中` / 节点名 / 已转发流量
   - 配置卡片：`配置` / 配置名 / 「剩余 X GB · MM-DD 到期」
   - 空值整行 `GONE` 不占位（实测验证：下方入口上移 30px）
   - 真机实测三行左边缘全部 `x=306`，偏差 0 像素
   - 配套验证文档 `verify-shots/第2批-三行左对齐验证.md`
4. **内核层剔除假节点 + 地区优选组**（提交 `68d5c24a`，`process.go` +281 行）
   - 无条件剔除 `url-test`/`fallback`/`load-balance` 三类自动组里的广告文案假节点
   - 按 `region-filter` 字段生成 `🌏 地区优选` url-test 组

**写了但未提交、未编译验证的：**

5. **需求 #2 地区偏好的完整 Kotlin 侧**（15 个修改文件 +178 行，4 个新增文件）—— 设置页入口、地区勾选页（12 个预置地区 × 8 种语言文案）、偏好存储、在 `Clash.load()` 前注入 session override

**尚未开始的：** 需求 #1（未连接也能选节点）、#3（启动时更新订阅）、#4（每 6 小时自动更新 + 自动重连）

---

## 二、关键文件在哪

```
工程根目录   D:\AI\WorkSpace\ClashMetaForAndroid
交接文档     D:\AI\WorkSpace\ClashMetaForAndroid-交接.md

首页三行布局
  design/src/main/res/layout/component_large_action_label.xml   ← 三行结构核心
  design/src/main/res/layout/design_main.xml                    ← 三张卡片的变量绑定
  design/src/main/res/values/attrs.xml                          ← subtext2 属性声明
  design/src/main/res/values/dimens.xml                         ← large_item_text2_margin
  design/src/main/java/.../view/LargeActionCard.kt              ← subtext2 setter、空值 GONE
  design/src/main/java/.../design/MainDesign.kt                 ← setProxyNodeName / setProfileSubscription
  app/src/main/java/.../MainActivity.kt                         ← 递归下钻、假节点过滤、fetch 时机

内核侧（越权产物，需复核）
  core/src/main/golang/native/config/process.go                 ← patchRegionFilter

地区偏好 Kotlin 侧（未提交）
  app/src/main/java/.../RegionSettingsActivity.kt               ← 新增
  design/src/main/java/.../design/RegionSettingsDesign.kt       ← 新增
  design/src/main/res/layout/design_settings_region.xml         ← 新增
  service/src/main/java/.../module/ConfigurationModule.kt        ← 注入 session override
  service/src/main/java/.../store/ServiceStore.kt               ← regionFilter 偏好项
  core/src/main/java/.../core/model/ConfigurationOverride.kt    ← @SerialName("region-filter")

验证记录
  verify-shots/第1批验证.md
  verify-shots/订阅导入修复.md
  verify-shots/第2批-三行左对齐验证.md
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
- Kotlin/UI 增量 30 秒 ~ 2 分钟；改 Go 内核全量重编 4 个 ABI 约 5-6 分钟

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

**推送（走代理）：**

```powershell
pwsh -NoProfile -File C:\Users\L6H7Q\.dsh\profiles\desktop\local\dsh-lqconfig\scripts\proxy-url.ps1
git push origin main
```

---

## 四、踩过的坑和为什么这么设计

**环境类：**
- **读图必挂** —— 这个环境里 agent 读任何图片都会触发 `unsupported stop reason refusal`，整轮失败。所以 UI 验证一律用 `uiautomator dump` 读控件文字与坐标。已因此废掉 4 个子代理。
- **编译要 JDK 21** —— `hideapi` 模块按 Java 21 编译，默认 JDK 17 报「无效源发行版: 21」。
- **`gradlew --stop` 不能与编译连写** —— 停止信号延迟生效会打断刚启动的编译。
- **vivo 装包返回值不可信** —— `adb install` 会一边报 `INSTALL_FAILED_ABORTED: User rejected permissions` 一边实际装成功。判定只能靠 `lastUpdateTime` 变化 + 设备端 base.apk 的 md5 与本地一致。
- **启动入口是 `com.github.metacubex.clash.meta/com.github.kr328.clash.MainActivityAlias`** —— 必须写「包名/类名」全形式。

**数据类：**
- **第三行「有值才显示」** —— `subscription-userinfo` 响应头决定配置卡第三行有没有内容。KunLunCloud 这条不给头 → 第三行 GONE；另一条配置给数据 → 正常显示。不是布局 bug。
- **假节点** —— 名字含「剩余流量」「套餐到期」等文案的条目不是真节点，选中即断网，而 url-test 会把它测成最低延迟。所以加了 5 类关键字过滤（Kotlin 侧）+ 内核侧无条件剔除（Go 侧）。

**设计取舍：**
- **三行左对齐而非右侧放置** —— 右侧只有 150dp，节点名被截断、配置名与标题重叠，所以改成三行左对齐、文字区 `0dp` + `layout_weight=1` 撑满。
- **空值用 `GONE` 而不是 `INVISIBLE`** —— GONE 不占高度，卡片会自然收缩，不留空洞。
- **地区用预置清单而非扫描订阅** —— 12 个固定地区（香港/台湾/日本/新加坡/美国/韩国/英国/德国/法国/荷兰/泰国），避免依赖节点命名规范。
- **`region-filter` 注入点放在 `Clash.load()` 紧邻之前** —— 因为 `ClashRuntime` 启停都会 `clearOverride(Session)`，写在界面层的 session 值 VPN 重启就丢，必须每次加载前重新注入。

**流程类：**
- **子代理不得再派子代理** —— 本次事故：孙子代理越权写了 281 行 Go 并推上公开仓库。
- **禁止 `git add -A`** —— 会把子模块 `core/src/foss/golang/clash` 的构建副产物（`ca-certificates.crt`）带进提交。要精确点名单个目录。

---

## 五、下次从哪接着做

**开工先确认状态：**

```powershell
cd D:\AI\WorkSpace\ClashMetaForAndroid
git log --oneline -5      # 预期 HEAD = 68d5c24a
git status --short        # 预期有一批 #2 的 Kotlin 改动未提交
```

**待办（按优先级）：**

1. **编译验证工作区那批 #2 Kotlin 改动** —— 尚未编译过一次，风险最高的一项
2. **决定 `process.go` 域名正则去留** —— 建议去掉域名规则，只保留 5 类关键字（域名规则可能误删 `hk01.example.com` 这类合法节点）
3. **修「运行卡片显示组名而非节点名」的 bug** —— 根因是把「内核还没算出节点」误判为「假节点」，且之后没有任何重试。修法：未就绪时第二行留白（不撒谎）+ 连上后延迟补刷 2 次
4. **提交推送 #2 完整实现**
5. **需求 #1** 未连接时也能选节点
6. **需求 #3** 启动时更新一次订阅
7. **需求 #4** 每 6 小时自动更新 + 自动重连

**待确认事项：**
- 三行左对齐的**视觉验收**由用户本人完成（agent 不能看图）—— 手机上装的是 17:17 版本，激活配置 KunLunCloud，VPN 断开
- `?? verify-shots/15-运行卡片节点名.png` 是旧右侧布局时期的过时截图，**不要提交也不要打开**
