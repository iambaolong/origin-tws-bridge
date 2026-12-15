# Origin TWS Bridge

面向 vivo / iQOO 的 LSPosed 模块，为第三方蓝牙耳机提供连接弹窗和电量显示。适用于 OriginOS 7，已在 vivo X200 Pro mini 上测试通过。应用包名为 `io.github.lomglong8888.origintwsbridge`。

**[下载最新版 APK](https://github.com/lomglong8888/origin-tws-bridge/releases/latest)**

## 功能

- 蓝牙耳机连接后显示弹窗，支持顶部简洁样式、底部大图样式和自动切换。自动模式在桌面显示底部样式，在其他应用内显示顶部样式。
- 可为不同耳机设置自定义名称和图片，图片在底部样式中显示。
- 普通蓝牙耳机使用 Android 系统上报的电量；兼容的 Samsung Galaxy Buds 可分别显示左耳、右耳和充电盒（Case）电量。

## 如何识别三星耳机

蓝牙音频（A2DP）连接建立后，模块通过 `BluetoothDevice.getName()` 读取设备名称。名称中包含 `Galaxy Buds` 或 `Samsung`（不区分大小写）时，模块会尝试通过蓝牙串口协议（SPP）读取左右耳和充电盒电量。应用内自定义的弹窗名称不参与判断。

例如，`Galaxy Buds3 Pro` 会命中规则。若读取到的名称只有「我的耳机」，模块会按普通设备处理。其他名称包含 `Samsung` 的音频设备也可能命中，因此匹配成功并不保证能读到分耳电量。

- **连接弹窗**在等待本次连接的首个有效读数时显示 `电量 --`。收到读数后，弹窗自动刷新为分项电量，例如 `左 85%  右 90%  盒 --`。顶部小弹窗将左右耳显示在第一行、充电盒显示在第二行，两行均居中。未读到的项目用 `--` 占位，后续读数到达时对应数字淡入。充电盒电量仅在本次连接确认后显示。
- 如果始终没有有效读数，弹窗会保持 `电量 --` 直至关闭。其他设备仍显示系统上报的单电量。
- **设置页预览**使用固定的左耳、右耳和充电盒示例值，不能用于判断耳机是否支持分耳电量。

## 安装与使用

1. 确认手机运行 Android 12 或更高版本，且 LSPosed 已正常工作。
2. 从 [GitHub Releases](https://github.com/lomglong8888/origin-tws-bridge/releases) 下载最新版本 APK。包名变更后的版本会作为独立应用安装。如需继续使用旧包名版本的数据，请先导出备份（如有）或重新配置。
3. 在 LSPosed 中启用 **Origin TWS Bridge**，并勾选 **蓝牙**（`com.android.bluetooth`）作用域。首次启用后建议重启手机，让模块在蓝牙进程中加载。
4. 打开 Origin TWS Bridge 选择弹窗样式，然后断开并重新连接耳机以触发弹窗。

## 从源码构建

需准备 JDK 21、Gradle 9.5.1、Android Gradle Plugin 9.2.1，以及 Android SDK Platform 37 和 Build Tools 37.0.0。本仓库未附带 Gradle Wrapper。可通过 Android Studio 的 SDK Manager 安装 Android 17（API 37）平台和 Build Tools 37.0.0。设置 `ANDROID_HOME`，或在项目根目录的 `local.properties` 中配置 SDK 路径：

```bash
gradle :app:assembleDebug
```

Debug APK 输出于 `app/build/outputs/apk/debug/`。Release APK 输出于 `app/build/outputs/apk/release/`。

```bash
gradle :app:assembleRelease
```

Release 需要签名后才能作为正式安装包分发。将自己的签名密钥放在本地，并在项目根目录创建未纳入版本控制的 `keystore.properties`：

```properties
storeFile=keystore/release.jks
storePassword=你的密钥库密码
keyAlias=你的密钥别名
keyPassword=你的密钥密码
```

确保 `storeFile` 指向实际密钥文件。`keystore/`、`keystore.properties` 和构建输出均已加入 `.gitignore`，请勿提交密钥或密码。Android 更新包必须使用与已安装版本相同的签名密钥。若丢失或更换密钥，使用原签名安装的用户通常需要先卸载旧版本才能安装新包。

## 许可证

本项目采用 [MIT 许可证](LICENSE)。GalaxyBuds-BatteryLevel 的上游版权与许可声明见 [LICENSE-GalaxyBuds-BatteryLevel](LICENSE-GalaxyBuds-BatteryLevel)。
