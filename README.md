# ChromePhoneExt

[English](README-EN.md) | 简体中文

基于 **LSPosed（libxposed API 102）** 的极简模块：在不修改手机 DPI 或网页缩放的前提下，让手机端安装的 **Android PC 版 Chrome** 正常使用工具栏扩展程序按钮与扩展菜单，彻底解决点击「打开扩展程序菜单」直接闪退的问题。

---

## 问题背景

Android PC 版 Chrome（桌面扩展编译版）在手机上安装后，点击三点菜单中的 **「打开扩展程序菜单」** 会直接抛出 `NullPointerException` 闪退：

1. 点击菜单项后会直接访问 `ToolbarManager` 中的 `ExtensionsToolbarCoordinatorImpl`（未判空）；
2. 该组件仅在加载平板工具栏布局（`ToolbarTablet`，包含 `@+id/extensions_toolbar_container_stub`）时才会初始化，而手机工具栏（`ToolbarPhone`）缺少该 `ViewStub`；
3. Chrome 通过读取整型资源 `min_screen_width_bucket >= 2`（对应 `values-sw600dp`）决定是否加载 `ToolbarTablet`。普通手机默认最小宽度 `< 600dp`，该值为 `1`，因此加载了 `ToolbarPhone`。

常规通过改 DPI 强行凑够 `sw >= 600dp` 的做法会让整个 Chrome 界面和网页等比缩小；本模块采用 **做法 A**：只拦截 Chrome 对 `min_screen_width_bucket` 的读取并返回 `2`，让 Chrome 在 **100% 手机原生 DPI 与字号** 下直接加载自适应的 `ToolbarTablet` 与扩展菜单。

---

## 核心特性

- **100% 手机原生 DPI / 零缩放**：不修改系统或单应用 DPI，工具栏、菜单、弹窗与网页均保持手机原生大小。
- **手机原生风格工具栏（默认开启，可开关）**：在窄屏（`< 600dp`）下自动隐藏平板导航键（返回/前进/刷新）与常驻扩展按钮，并将地址栏保底宽度下调至 `120dp`，同时解除自适应快捷按钮的平板模式抑制，恢复 **`[⌂] [地址栏] [+] [标签页] [⋮]`** 纯手机原生布局（扩展程序照常从三点菜单打开，地址栏最宽）；横屏/大屏（`>= 600dp`）自动还原完整平板布局。
- **扩展弹窗自适应缩放（默认开启，实时生效）**：窄屏（`< 600dp`）下拦截 `ExtensionActionPopupContents`，通过 Chromium 原生 `HostZoomMap`（支持自动降级至隔离世界 CSS `zoom`）自动将 `25% ~ 150%` 范围内的桌面扩展弹窗（如 Bitwarden `480px`、Ctool `800px`、Global Speed `300px`）等比缩放适配手机屏宽，关闭弹窗时自动还原缩放不污染全屏扩展页，并在软键盘收起后自动恢复弹窗高度；支持在控制界面随时切换「满宽 / 仅缩小 / 90% / 85% / 80%」档位。
- **零硬编码、跨版本自动适配**：Chrome 会混淆 `resources.arsc` 资源名，本模块通过 `org.chromium.ui.base.DeviceFormFactor` 动态探测精确的 `min_screen_width_bucket` 资源 ID（并支持未混淆 Chromium 构建的资源名回退），更新 Chrome 版本无需修改模块。
- **最小侵入**：仅注入 Chrome 主进程（自动跳过 `:sandboxed_process*` / `:privileged_process*` 子进程），保留大屏设备的更高 bucket 值（如 `sw1200dp` 的 `3`），且使用 `ExceptionMode.PROTECTIVE` 防护模式。
- **支持最新 LSPosed（libxposed API 102）特性**：
  - 纯现代 `META-INF/xposed/{module.prop,java_init.list,scope.list}` 元数据（`minApiVersion=102`、`targetApiVersion=102`、`staticScope=false`）；
  - 完整支持 **`autoHotReload=true`**，更新模块时自动通过 `oldHookHandles` 原地 `replaceHook` 并清理旧句柄；
  - 集成 `libxposed:service` 配套控制界面，支持查看框架状态、通过 `RemotePreferences` 实时同步开关、一键 `requestScope()` 申请 Chrome 作用域以及 `hotReloadModule()` 手动热重载运行中的 Chrome 进程。

---

## 环境要求

- Android 9+（`minSdk = 28`）
- **LSPosed 2.x**（需支持 `libxposed API 102`，例如 LSPosed v2.2.2+）
- 已安装支持桌面扩展的 Android PC 版 Chrome（默认推荐作用域包含 `com.android.chrome`、`com.chrome.beta`、`com.chrome.dev`、`com.chrome.canary`）

---

## 使用方法

1. 安装 `ChromePhoneExt` APK；
2. 打开 **LSPosed 管理器 → 模块**，启用 **ChromePhoneExt**；
3. 确认作用域已勾选目标 Chrome（也可打开 `ChromePhoneExt` 应用点击 **「请求添加 Chrome 作用域」**）；
4. 如果此前使用过单应用 DPI 修改工具（如 `dpis`）针对 Chrome 改过 DPI，请先关闭或还原；
5. 强行停止并重新打开 Chrome，即可在原生尺寸下使用顶部扩展图标及三点菜单中的扩展程序菜单。

---

## 本地构建与测试

需要 **JDK 21** 与 **Android SDK Platform 37**（`io.github.libxposed:service:102.0.0` 编译要求）。

```bash
# 运行 JVM 单元测试
./gradlew testDebugUnitTest

# 构建 Debug APK
./gradlew assembleDebug

# 构建 Release APK（已启用 R8 压缩与资源缩减）
./gradlew assembleRelease
```

产物输出路径：
- `app/build/outputs/apk/debug/app-debug.apk`
- `app/build/outputs/apk/release/app-release-unsigned.apk`（配置签名环境变量后会输出已签名的 `app-release.apk`）

### 自动发布 Release（GitHub Actions）

仓库已配置 [.github/workflows/release.yml](.github/workflows/release.yml)。在 GitHub 仓库的 **Settings → Secrets and variables → Actions → Repository secrets** 中配置以下 4 个密钥后，推送 `v*` 标签（如 `git tag v1.0.0 && git push origin v1.0.0`）即可自动跑单元测试、编译签名并发布带 APK 与 `SHA256SUMS.txt` 的 Release：

- `KEYSTORE_BASE64`：`.jks` 签名文件的 Base64 编码
- `KEYSTORE_PASSWORD`：Keystore 密码
- `KEY_ALIAS`：签名密钥别名
- `KEY_PASSWORD`：密钥密码

---

## 项目结构

```text
app/src/main/
├── resources/META-INF/xposed/
│   ├── module.prop                        # libxposed API 102 & autoHotReload 声明
│   ├── java_init.list                     # 模块入口类声明
│   └── scope.list                         # 默认推荐 Chrome 作用域列表
└── java/com/wupan/chromephoneext/
    ├── xposed/
    │   ├── ChromePhoneExtModule.kt        # XposedModule 主入口与生命周期/热重载实现
    │   ├── BucketResourceResolver.kt      # 基于 DeviceFormFactor 的混淆资源 ID 动态探测
    │   ├── PhoneToolbarController.kt      # 窄屏 ToolbarTablet 手机原生风格布局与 + 按钮恢复
    │   ├── ExtensionPopupScaleController.kt # 窄屏扩展弹窗自动适配屏宽缩放与键盘高度恢复
    │   ├── HotReloadHookManager.kt        # API 102 热重载 HookHandle 原地替换管理
    │   └── ModuleConfig.kt                # 配置常量与纯策略判定
    ├── service/
    │   └── XposedServiceBridge.kt         # libxposed:service 桥接（状态/作用域/RemotePrefs/热重载）
    └── ui/
        └── MainActivity.kt                # 极简状态与控制界面
```

---

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
