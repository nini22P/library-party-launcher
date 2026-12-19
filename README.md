# 大图书馆的牧羊人 -Library Party- Android 启动器

基于 [ScarletNX](https://github.com/scarletnx/ScarletNX) 的《大图书馆的牧羊人 -Library Party-》专用 Android 启动器。

> 本项目仅用于个人学习与技术交流，不包含任何游戏本体、游戏更新文件或 Nintendo Switch 系统密钥（prod.keys）。请使用您合法持有的正版游戏与主机自行导出的文件，原游戏版权归 AUGUST / ARIA / ENTERGRAM 及相关版权方所有。

## 使用说明

1. 安装 APK 并授予「所有文件访问权限」。
2. 导入完整的 `prod.keys`（需包含卡带密钥 `xci_header_key`）。
3. 选择游戏本体与更新文件；按需导入并勾选汉化 Mod。
4. 若设备系统驱动低于 Vulkan 1.3，请导入并选择一个自定义 Vulkan 驱动包。
5. 点击「开始游戏」，首次启动会自动完成重编译。

## 构建说明

```bash
git clone --recursive https://github.com/nini22P/library-party-launcher.git
cd library-party-launcher

# 1. 编译 ScarletNX 原生库 (arm64-v8a)
./scripts/build-native.sh "$PWD/build/native" arm64-v8a

# 2. 打包 APK
./gradlew assembleDebug assembleRelease -Pscarletnx.stage="$PWD/build/native/stage"
```

本地开发若已有编译好的 `stage` 目录，可在 `local.properties` 中配置：

```properties
scarletnx.stage=/path/to/ScarletNX/build/android/stage
```

## 开源许可与致谢

本项目遵循 [GPL-3.0-or-later](LICENSE) 协议开源。

- 启动器仓库：[https://github.com/nini22P/library-party-launcher](https://github.com/nini22P/library-party-launcher)
- ScarletNX 修改分支：[https://github.com/nini22P/ScarletNX](https://github.com/nini22P/ScarletNX)
- ScarletNX 原仓库：[https://github.com/scarletnx/ScarletNX](https://github.com/scarletnx/ScarletNX)
