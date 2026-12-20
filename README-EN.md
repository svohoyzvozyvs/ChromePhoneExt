# ChromePhoneExt

English | [简体中文](README.md)

A lightweight **LSPosed (libxposed API 102)** module that enables the extensions toolbar button and extensions menu on **Android PC builds of Chrome** running on phones—at **100% native phone DPI** with zero scaling and no crashes.

---

## Background

When an Android PC build of Chrome (compiled with desktop extensions enabled) runs on a phone (`sw < 600dp`), tapping **Open extensions menu** from the overflow menu crashes immediately with a `NullPointerException`:

1. The menu click handler accesses `ExtensionsToolbarCoordinatorImpl` on `ToolbarManager` without a null check.
2. That coordinator is only initialized when `ToolbarTablet` (which contains `@+id/extensions_toolbar_container_stub`) is inflated; `ToolbarPhone` omits the stub.
3. Chrome decides whether to inflate `ToolbarTablet` by checking `min_screen_width_bucket >= 2` (set to `2` in `values-sw600dp`, `1` on phones).

Forcing `sw >= 600dp` via per-app DPI overrides shrinks the entire Chrome UI and web pages. **ChromePhoneExt** uses **Approach A**: it intercepts only Chrome's `Resources.getInteger()` lookup for `min_screen_width_bucket` and returns `2`, letting Chrome inflate its adaptive `ToolbarTablet` and extensions menu at native phone DPI.

---

## Features

- **100% Native Phone DPI**: No system or per-app DPI overrides; toolbars, extension popups, menus, and web pages stay at native phone scale.
- **Phone-Native Toolbar Layout (enabled by default, toggleable)**: On narrow screens (`< 600dp`), suppresses tablet-only nav/pinned-extension buttons, lowers the tablet omnibox minimum width floor to `120dp`, and restores phone adaptive button selection so the toolbar keeps the clean **`[Home] [URL] [+] [Tabs] [Menu]`** layout with maximum URL bar width (while opening extensions cleanly from the 3-dot menu and restoring the full tablet toolbar on `>= 600dp` screens).
- **Auto-Scale Extension Popups (enabled by default, live toggle & presets)**: On narrow screens (`< 600dp`), hooks `ExtensionActionPopupContents` and automatically scales desktop extension popups (`0.25x–1.50x`, covering wide popups up to `800px` like Ctool/Bitwarden as well as narrower popups) to fit phone screen width via Chromium's native `HostZoomMap` (with an unobfuscated `RenderFrameHost#executeJavaScriptInIsolatedWorld` CSS `zoom` fallback), restores default zoom on close, and refreshes popup layout after soft-keyboard dismissal. Supports live switching between `Fit / ≤100% / 90% / 85% / 80%`.
- **Version-Agnostic Resource Discovery**: Chrome obfuscates `resources.arsc` entry names, so the module dynamically probes `org.chromium.ui.base.DeviceFormFactor` at runtime to discover the exact `min_screen_width_bucket` integer resource ID (with a resource-name fallback for unobfuscated Chromium builds).
- **Minimal Footprint**: Hooks only Chrome's main browser process (skipping `:sandboxed_process*` / `:privileged_process*` child processes), preserves larger buckets (`3` on `sw1200dp`), and runs hooks under `ExceptionMode.PROTECTIVE`.
- **Modern LSPosed (libxposed API 102) Support**:
  - Pure `META-INF/xposed/{module.prop,java_init.list,scope.list}` metadata (`minApiVersion=102`, `targetApiVersion=102`, `staticScope=false`);
  - Full **`autoHotReload=true`** support with `HotReloadHookManager` replacing hooks in-place via `HookHandle.replaceHook()` and unhooking stale handles;
  - Built-in `libxposed:service` companion UI showing framework status, live `RemotePreferences` toggle, one-tap `requestScope()`, and `hotReloadModule()` for running Chrome processes.

---

## Requirements

- Android 9+ (`minSdk = 28`)
- **LSPosed 2.x** with **libxposed API 102** support (e.g. LSPosed v2.2.2+)
- An Android PC build of Chrome with desktop extensions support (`com.android.chrome`, `com.chrome.beta`, `com.chrome.dev`, or `com.chrome.canary`)

---

## Usage

1. Install the `ChromePhoneExt` APK.
2. Open **LSPosed Manager → Modules** and enable **ChromePhoneExt**.
3. Ensure your Chrome package is selected in scope (or open `ChromePhoneExt` and tap **Request Chrome Scope**).
4. Disable any per-app DPI override previously set for Chrome.
5. Force-stop and relaunch Chrome. The extensions toolbar button and menu now work at native phone scale.

---

## Building & Testing

Requires **JDK 21** and **Android SDK Platform 37** (required by `io.github.libxposed:service:102.0.0`).

```bash
# Run JVM unit tests
./gradlew testDebugUnitTest

# Build Debug APK
./gradlew assembleDebug

# Build R8-minified Release APK
./gradlew assembleRelease
```

---

## License

Licensed under the [MIT License](LICENSE).
