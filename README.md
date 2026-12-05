# Origin TWS Bridge

面向 vivo / iQOO 的 LSPosed 模块，为第三方蓝牙耳机提供连接弹窗和电量显示。

**[下载最新版 APK](https://github.com/iambaolong/origin-tws-bridge/releases/latest)**

## 功能

- 蓝牙耳机连接后显示弹窗，支持顶部简洁样式、底部大图样式和自动切换。自动模式在桌面显示底部样式，在其他应用内显示顶部样式。
- 可为不同耳机设置自定义名称和图片，图片在底部样式中显示。
- 普通蓝牙耳机使用 Android 系统上报的电量；兼容的 Samsung Galaxy Buds 可分别显示左耳、右耳和充电盒（Case）电量。

## 安装与使用

1. 确认手机运行 Android 12 或更高版本，且 LSPosed 已正常工作。
2. 从 [GitHub Releases](https://github.com/iambaolong/origin-tws-bridge/releases) 下载并安装 `app-release.apk`。
3. 在 LSPosed 中启用 **Origin TWS Bridge**，并勾选 **蓝牙**（`com.android.bluetooth`）作用域。首次启用后建议重启手机，让模块在蓝牙进程中加载。
4. 打开 Origin TWS Bridge 选择弹窗样式，然后断开并重新连接耳机以触发弹窗。

耳机电量取决于设备实际提供的数据。Galaxy Buds 的充电盒电量只在本次弹窗收到有效的在盒数据后显示，不会沿用上次的读数。如果没有弹窗，请先检查模块和作用域是否已启用，再查看应用内日志。

## 从源码构建

需准备 JDK 21、Gradle 9.5.1 和 Android SDK Platform 36。本仓库未附带 Gradle Wrapper；设置 `ANDROID_HOME` 或在项目根目录的 `local.properties` 中配置 SDK 路径后运行：

```bash
gradle :app:assembleDebug
```

输出位于 `app/build/outputs/apk/debug/`。使用 `gradle :app:assembleRelease` 可构建 Release；未配置本地 `keystore.properties` 时，Release APK 不签名，不能直接安装。

## 许可证

本项目采用 [MIT 许可证](LICENSE)。GalaxyBuds-BatteryLevel 的上游版权与许可声明见 [LICENSE-GalaxyBuds-BatteryLevel](LICENSE-GalaxyBuds-BatteryLevel)。
