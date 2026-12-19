[English](README.md) | [繁體中文](README.zh-TW.md) | **简体中文**

# MT6991-Airdrop

搭载联发科 MT6991（天玑 9400+）的一加或 OPPO 设备，可通过原厂 Wi-Fi 芯片与 Apple 设备互传文件，并在控制中心开启或关闭 AirDrop。

| 设备 | 型号 | 状态 |
| --- | --- | --- |
| 一加平板 2 | OPD2508 | 已测试 |
| 一加 Ace 5 至尊版 | PLC110 | 无线电服务已测试，尚未用 iPhone 实测 |
| OPPO Find X8s | PKT110 | 尚未在真机测试 |
| OPPO Find X8s+ | PLB110 | 尚未在真机测试 |

需要 Root（支持 `/data/adb/service.d` 开机脚本）和 LSPosed。目前只用 iPhone 测试过。预编译的内核模块只适用于内核 `6.6.118-android15-8`。

## 工作方式

- 位于 `/data/adb/o13` 的 Root 服务会加载 `wonder` 和 `mtk_wonder_dev` 内核模块、建立 AWDL 接口并运行 `owly` 守护进程。看门狗负责让它保持正常，另一个脚本会在传输时调整发送速率。
- 应用同时也是 LSPosed 模块，作用范围是系统分享应用（`com.coloros.oshare`）。它会在分享面板加入 AirDrop 选项、显示收发的实时活动卡片，并回报真实进度。
- 不会移动 Wi-Fi。AirDrop 跟随 Wi-Fi：Wi-Fi 在 36–48 时用信道 44，在 149–161 时用 149（同一个 80 MHz 区块，无线电不必在两个信道间来回切换），Wi-Fi 关闭或在 2.4/6 GHz 时用 149，Wi-Fi 在无法共用的 5 GHz 信道（DFS 52–144）时改用 2.4 GHz 信道 6。区块允许时发送使用 80 MHz。空闲而 Wi-Fi 在 5 GHz 时，AirDrop 在信道 6 等待，Wi-Fi 保持全速；一开始搜索、发送或接收就切到 44/149（设置 > Wi-Fi >“空闲时保持快速接收”可让它一直留在 5 GHz）。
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

## AirDrop 仅限联系人（实验性功能）

1. 在“设置”的 Apple ID 身份卡片中，选择从自己的 Mac 导出的 `certificate.pem`、`key.pem` 和 `validation_record.cms`。如果私钥已加密，只需输入私钥密码，无需输入 Apple 账户密码。请勿将证书、私钥或密码上传到 GitHub 或聊天室。
2. 开启 AirDrop，在 Android 分享菜单中选择本应用的 AirDrop 选项。如果对方启用了“仅限联系人”，对方的通讯录中需要有你的 Apple 账户邮箱或电话号码。
3. 如需筛选接收请求，请导入 `.vcf` 文件并开启“只接收联系人”。同一 Apple 账户的设备也可以匹配。重新导入会替换本地联系人哈希列表。建议使用带国家或地区代码的电话号码。
4. 确认筛选功能正在运行。该功能会比对发送方提供的数据，但不会验证 Apple 签名。如果系统不支持筛选或筛选进程停止，仍可能收到陌生人的请求。接受前请核实发送方身份。
5. 移除身份和联系人后，应用会清除本地身份和联系人哈希。请自行保管原始导出文件。解密后的私钥存放在应用私有目录中，拥有 Root 权限的进程仍可能读取。

如需在本地编译支持联系人功能的 APK，请先在 Linux 上安装 Rust 稳定版和 `gcc-aarch64-linux-gnu`，再从项目根目录执行以下命令。

    rustup target add aarch64-unknown-linux-musl
    cargo test --locked --manifest-path sender/Cargo.toml
    bash sender/build.sh
    ./gradlew testDebugUnitTest assembleDebug

GitHub Actions 会编译 arm64 辅助程序，并确认 APK 中的可执行文件与编译结果完全一致。
