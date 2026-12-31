# Cindy Lite

面向 [Cindy 国际版](https://cindy.app/) 的非官方 Android 客户端。用 Kotlin 和 Jetpack Compose 独立实现手机界面，任务仍在所选电脑上执行。包名为 `dev.armyja.cindylite`，可与官方应用并存。当前支持 Android 9 及以上的 `arm64-v8a` 设备。

## 连接电脑

1. 在电脑上登录 Cindy 国际版，开启「允许同账号设备控制本机」，保持电脑在线。
2. 手机上使用同一账号登录。可用系统浏览器完成 Google 授权，也可使用邮箱验证码或扫码登录。
3. 如需扫码，在电脑端「设置 → 通用」点击账号卡片右侧的「我的二维码」，选择「远程控制 Cindy」。扫码后在电脑上核对手机名称并点击「允许」。
4. 在手机「设备」页选择在线电脑。进入「任务」继续对话，或点右下角的铅笔图标新建任务。

默认使用 **AgentNet**，通过设备证书和端到端加密中继连接电脑。「我的 → 设置 → 连接方式」可手动切换到仅使用 TLS 的 **Device Link**。切换会断开当前连接，电脑上已启动的任务继续运行。设置页还可切换深色外观、紧凑任务列表和切换动效。

## 功能与边界

- 任务列表向当前电脑请求最多 80 条活跃会话，支持本地搜索和按项目、状态或时间筛选。「待处理」还会读取电脑端的任务动态。
- 可分页查看历史、发送文字、接收流式回复和停止执行。新建任务使用电脑端的模型配置，当前请求的权限模式为 `auto`。遇到审批、交互卡片或需要确认的操作，请使用官方客户端处理。
- 「伙伴」仅显示当前电脑提供的伙伴，可只读查看其关联会话。AgentNet 下的其他手机单独分组展示，不能作为远程控制目标。
- 当前仅接入国际版服务，未实现国内版登录、远程桌面和附件传输。断线后如未收到发送回执，请先刷新对话，避免重复发送。

## 隐私

应用使用国际版认证、设备目录和中继服务。本应用单独生成安装标识，同一账号登录后会在设备列表中形成独立记录。相机用于扫码，邮箱登录可能在 WebView 中加载安全验证。刷新令牌和 AgentNet 身份密钥使用 Android Keystore 中的密钥加密，存放在应用的非备份目录。退出登录会清除登录会话，保留本机加密的设备身份。请仅连接你信任的电脑。

## 从源码构建

使用 macOS 或 Linux，准备 JDK 17、Android SDK 命令行工具、Rustup、Python 3 和 curl。设置 `JAVA_HOME` 与 `ANDROID_HOME`，将 `sdkmanager`、`adb` 和 Rustup 加入 PATH。首次构建需要联网下载依赖。

```sh
sdkmanager 'platform-tools' 'platforms;android-35' 'build-tools;35.0.0' 'ndk;28.2.13676358'
rustup toolchain install 1.96.0 --profile minimal --target aarch64-linux-android
./gradlew :app:testDebugUnitTest :app:assembleDebug
./gradlew :app:assembleRelease
```

调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。发布包生成在 `app/build/outputs/apk/release/`，默认未签名。要构建可安装的签名发布包，请在本地设置环境变量 `LITE_KEYSTORE` 为密钥库绝对路径，`LITE_STORE_PASSWORD` 为密钥库和私钥共用的密码，密钥别名须为 `lite`。再次运行 `./gradlew :app:assembleRelease`。请勿提交签名文件或密码。覆盖升级需要沿用原签名。

Gradle 会调用 [构建脚本](scripts/build-agentnet.sh)，按 [SHA-256 清单](scripts/agentnet-sources.sha256) 下载并校验 [上游固定版本](https://github.com/makecindy/cindy/tree/993ca27bf86323327936e778c090e55b3abcb43b/packages) 的两个 Rust 通信库，使用锁定依赖和本项目的 [JNI 接口](app/src/main/cpp/agentnet_jni.c) 编译。无需安装 Node.js 或下载官方应用工程。

原生隧道回环测试还需主机版 JNI 库。可参考 [Linux CI](.github/workflows/android.yml) 编译，将 `LITE_NATIVE_TEST_DIR` 指向库所在目录后运行单元测试。缺少主机库时，该项测试会跳过。

## 本地性能测试

独立测试包使用真实聊天界面和 1,000 条模拟消息，无需登录，不申请联网权限。连接一台测试设备后运行以下命令。

```sh
./gradlew :app:assembleBenchmark
adb install -r app/build/outputs/apk/benchmark/app-benchmark.apk
adb shell am start -S -W -n dev.armyja.cindylite.benchmark/.ChatBenchmarkActivity
adb shell dumpsys gfxinfo dev.armyja.cindylite.benchmark reset
```

模拟回复默认每 50 毫秒追加 8 个字符。上下滑动长对话、回到底部并输入文字，再用 `adb shell dumpsys gfxinfo dev.armyja.cindylite.benchmark` 查看帧耗时和卡顿统计。在启动命令末尾加上 `--ez streaming false` 可对照静态列表。结果仅反映当前设备的界面负载，不包含实际网络延迟。

## 许可

本项目采用 [Apache License 2.0](LICENSE)。上游署名见 [NOTICE](NOTICE)，随包组件及许可文本见 [第三方声明](THIRD_PARTY_NOTICES.md)。
