# Cindy Lite

**0.2.0** · 面向 [Cindy 国际版](https://cindy.app/) 的非官方 Android 客户端。手机界面用 Kotlin 和 Jetpack Compose 独立实现，任务在所选电脑上执行。包名为 `dev.armyja.cindylite`，可与官方应用并存。支持 Android 9 及以上的 `arm64-v8a` 设备。

## 连接电脑

1. 在电脑上登录 Cindy 国际版，开启「允许同账号设备控制本机」，保持电脑在线。
2. 手机上使用同一账号登录。可用系统浏览器完成 Google 授权，也可使用邮箱验证码或扫码登录。
3. 如需扫码，在电脑端「设置 → 通用」点击账号卡片右侧的「我的二维码」，选择「远程控制 Cindy」。扫码后在电脑上核对手机名称并点击「允许」。
4. 登录后默认进入「任务 → 全部设备」。点已有任务继续对话，或点右上角的「＋」选择电脑并新建任务。也可以在「我的 → 设置 → 设备」中连接一台电脑。

默认使用 **AgentNet**，通过设备证书和端到端加密中继连接电脑。「我的 → 设置 → 连接方式」可手动切换到仅使用 TLS 的 **Device Link**。切换会断开当前连接，电脑上已启动的任务继续运行。设置页还可切换深色外观、紧凑任务列表和切换动效。

## 四个栏目

- **伙伴** 汇集云端伙伴、电脑上的本地伙伴和群聊。云端伙伴支持文字私聊，从这里打开的本地伙伴会话仅供查看。普通群聊支持文字和图片，话题群只读。
- **任务** 支持搜索任务、设备、项目或模型，也可按项目、状态和日期筛选。打开任务后可分页查看历史、追加消息、接收流式回复或停止执行。
- **待处理** 汇总等待回复和出错的任务。审批、交互卡片及排队消息管理仍需使用官方客户端。
- **我的** 可查看账号、本机和版本，进入设置或退出登录。「设备」按在线状态列出电脑，AgentNet 下的其他移动设备单独展示，不能作为控制目标。

「任务」和「待处理」顶部可切换设备。「全部设备」依次读取在线且已授权的电脑，每台最多请求 80 条活跃会话，另行读取待处理动态和本地伙伴。列表展示各台电脑最近读取的快照，下拉可刷新。打开任务时会连接对应电脑。

## 对话与附件

新建任务可选择 Codex、Claude Code 或 Pi，按需填写电脑上的工作目录。任务使用电脑端配置，创建时请求 `auto` 权限模式。任务空闲且电脑支持时，点输入框下方的模型名，可在当前引擎和服务商范围内切换模型及思考强度。手机有可用的系统语音识别服务时，可用麦克风按钮把语音转成草稿。

常用 Markdown 格式、代码块和表格随回复逐段更新。支持点击消息中的 Cindy 任务链接，按返回键回到原会话。仅在指定电脑在线并允许控制时跳转，目标消息定位限于已加载的记录。表格默认预览前 6 行，展开后可切换到「逐行」阅读。超宽表格展开后直接按行展示。

| 发送位置 | 支持的附件 | 发送方式 |
| --- | --- | --- |
| 已有电脑任务 | 每条最多 4 个附件，可选图片或文件，合计不超过 8 MiB | 通过 AgentNet 传到所选电脑，需电脑端支持附件传输 |
| 普通群聊 | 每条 1 张图片，最多 8 MiB，可配文字 | 通过 `chat.cindy.app` 申请上传地址，上传至指定存储后发送群消息 |

系统文件选择器只授权读取选中的内容。群聊图片可在本机预览，任务附件显示文件名。**点「发送」才会上传**，发送前可以移除，离开对话会清除未发送的附件。群聊历史中的媒体以附件文字显示。若未收到发送回执，请先刷新对话，避免重复提交。

当前版本未接入国内版服务或远程桌面。Device Link 连接下不能向电脑任务发送附件。

## 隐私

应用只在当前登录会话的内存中缓存部分历史。再次打开任务、云端伙伴会话或群聊时，可先显示缓存，再从电脑或云端刷新。退出登录或应用进程结束后，缓存随之清除，冷启动需联网读取历史。云端伙伴和群聊使用国际版聊天服务，独立于电脑连接方式。

应用单独生成安装标识，同一账号登录后会在设备列表中形成独立记录。相机用于扫码，邮箱登录可能在 WebView 中加载安全验证。刷新令牌和 AgentNet 身份密钥使用 Android Keystore 中的密钥加密，存放在应用的非备份目录。退出登录会清除登录会话，保留本机加密的设备身份。请仅连接你信任的电脑。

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
