[English](README.md) | [繁體中文](README.zh-TW.md) | **简体中文**

# MT6991-Airdrop

为搭载联发科 MT6991（天玑 9400+）的一加 / OPPO 设备带来 AirDrop。通过原厂 Wi-Fi 芯片与 Apple 设备互传文件，附带控制中心开关、系统分享应用里的实时活动卡片、真实的传输进度，以及让普通 Wi-Fi 在 AirDrop 运行时仍能正常使用的协调策略。

| 设备 | 型号 | 状态 |
| --- | --- | --- |
| 一加平板 2 | OPD2508 | 已测试 |
| OPPO Find X8s | PKT110 | 尚未在真机测试 |
| OPPO Find X8s+ | PLB110 | 尚未在真机测试 |

需要 Root（支持 `/data/adb/service.d` 开机脚本）和 LSPosed。目前只用 iPhone 测试过。预编译的内核模块只适用于内核 `6.6.118-android15-8`。

## 工作方式

- 位于 `/data/adb/o13` 的 Root 服务会加载 `wonder` 和 `mtk_wonder_dev` 内核模块、建立 AWDL 接口并运行 `owly` 守护进程。看门狗负责让它保持正常，另一个脚本会在传输时调整发送速率。
- 应用同时也是 LSPosed 模块，作用范围是系统分享应用（`com.coloros.oshare`）。它会在分享面板加入 AirDrop 选项、显示收发的实时活动卡片，并回报真实进度。
- 不会移动 Wi-Fi。AirDrop 跟随 Wi-Fi：Wi-Fi 在 36–48 时用信道 44，在 149–161 时用 149（同一个 80 MHz 区块，无线电不必在两个信道间来回切换），Wi-Fi 关闭或在 2.4/6 GHz 时用 149，Wi-Fi 在无法共用的 5 GHz 信道（DFS 52–144）时改用 2.4 GHz 信道 6。区块允许时发送使用 80 MHz。空闲而 Wi-Fi 在 5 GHz 时，AirDrop 在信道 6 等待，Wi-Fi 保持全速；一开始搜索、发送或接收就切到 44/149（设置 > Wi-Fi >“空闲时保持快速接收”可让它一直留在 5 GHz）。接收模式与 OnePlus Share 自己的“可被以下设备发现”设置互相同步（服务 1.0.37 起）；仅限联系人模式下，联系人的请求会自动接收。
- 接收方式与 iPhone 相同：关闭、仅限联系人（需要可选的 Apple ID 身份）、所有人 10 分钟（之后改回仅限联系人）。接收关闭时，只有发送期间才会启动无线电。
- 接收的文件保存到 `Download/AirDrop`；设置中可以把照片视频和其他文件分别保存到自选文件夹。AirDrop 名称可以和设备名称不同。
- 卸载应用就会移除服务：看门狗发现包名消失后，会在 90 秒后自动清理。应用内的“移除服务”按钮则会立即清理。

## 安装

1. 安装 APK，并在 LSPosed 中启用模块，作用范围选系统分享应用。
2. 打开应用，在设置页点“安装”。应用会解开内置的无线电包并启动服务。
3. 从应用或控制中心开关打开 AirDrop。

## 编译

```
./gradlew assembleDebug
```

需要 Android SDK 36、JDK 17、Gradle 8.13。`app/src/main/radio/package-mt6991.py` 会用 `app/src/main/radio` 里的脚本重新生成 `app/src/main/assets/radio-mt6991.zip`。

## 目录结构

- `app/src/main/java` – 应用、守护进程客户端和 LSPosed 模块
- `app/src/main/radio` – Root 服务脚本、速率调整工具源码、打包脚本
- `app/src/main/assets/radio-mt6991.zip` – 预编译的无线电包
- `kernel/mtk_wonder_dev` – 平台设备垫片模块的源码

## 反馈问题

在“设置”打开服务日志，点“分享诊断报告”，或点“保存”存到 Download。报告包含应用日志、服务与模块日志、每次传输的耗时与速度，以及设备状态。设备名称、MAC、AWDL 地址、电子邮件、电话与文件名会换成 `iPhone#1a2b3c` 这类代号，同一台设备代号相同。证书、私钥与联系人哈希不会放进报告。

## 许可证

GPL-3.0，详见 `LICENSE`。无线电包内含第三方组件，各自适用其许可证，列于 `NOTICE`。

本软件会以 Root 身份加载内核模块并修改系统设置，使用风险自负。
