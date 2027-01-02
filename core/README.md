# 任务筛选核心

[架构演进 #39](https://github.com/armyja/cindy-android/issues/39) 从任务列表开始。Android 继续用 Kotlin 和 Compose。按[单一数据源与单向数据流](https://developer.android.com/topic/architecture/recommendations)划分职责，每项业务规则只保留一份生产实现。

## 依赖与职责

基于 [72735fd](https://github.com/armyja/cindy-android/tree/72735fd) 的审查发现，`tasks` 下 98 个 Kotlin 文件中有 72 个直接导入 `org.json`，4 个直接导入 Compose。原来的 `ui/TaskFilter.kt` 虽然只导入 Java 标准库，却依赖带资源 ID 的枚举、界面行和持久化编解码器的常量。先分离这些依赖。现有 `tasks` 与 `im`、`net` 间的双向引用留在 Android 工程，不能带进核心。

| 层 | 负责的内容 |
| --- | --- |
| Cindy Host | 任务、运行与审批、权限、已读、执行回执、历史游标。列表分组不会修改这些事实。 |
| Android 适配 | `LiteModel` 持有连接、设备快照与归档订阅。`Conversations` 校验账号和房间。`SavedTaskViews` 加密保存视图。`BoardEntry` 将时间转为本地日并直接实现 `BoardItem`。 |
| JVM 核心 | 接收有序行、筛选条件和显式的当天日期。输出唯一任务数和有序分组，复用输入行。无缓存、网络、系统时钟或当前账号。 |
| Compose | `BoardFilterState` 保留按账号、设备范围隔离的选择和写入冲突处理。界面管理草稿、折叠、滚动和本地化。 |

默认列表保留输入顺序。搜索结果先合并同键的活动副本，筛选则在符合条件的记录中取首个键。一个任务可以同时待处理、置顶和运行，但总数只计一次。保留枚举名称、顺序和保存视图格式。

## 独立验证

从仓库根目录用 JDK 17 运行，首次构建需要下载 Gradle 和 JVM 依赖。

```sh
python3 -B scripts/core_gate.py &&
env -u ANDROID_HOME -u ANDROID_SDK_ROOT ./gradlew -p core clean check &&
python3 -B scripts/core_gate.py --reports
```

根工程也可运行 `./gradlew :core:test`。独立构建与根工程共用源码和构建脚本。升级 Kotlin 时同步检查独立工程的插件版本。

- 预检检查 Gradle 中显式声明的模块依赖环、平台引用、隐式时钟和已迁移的筛选声明。模块方向为 `:app → :core`。解析到的主代码和测试编译、运行依赖另由 Gradle 白名单校验。
- 独立 JVM 作业按方法核对 JUnit XML。缺失、跳过、重复或失败会阻断必需的 `build`。主干沿用基准分支的审批规则，保护构建配置、门禁和既有测试。
- 静态检查无法识别任意改名后的等价算法。审查时还要追踪实际调用点、状态写入者和 Host 回执，特别注意旧入口与新入口是否共用规则。

## 每次只迁移一项行为

| 阶段 | 回归重点 |
| --- | --- |
| 1. 筛选、分组和排序 | `BoardFilterTest` 对照旧行为，覆盖同键冲突、跨设备、置顶、同时间稳定排序、夏令时、旧版入口。真机另跑 `--ez filters true`，检查默认 25 条，选择运行中、已归档、最早更新优先后 8 条。 |
| 2. 消息合并 | 用脱敏样本对照 `OpeningHistory.fold` 和 `HistoryView.applyWorkPatch`，验证重复、乱序、清空、重启。 |
| 3. 历史分页 | 在 `TaskHistoryReader` 对照游标、无进展停止条件、旧 Host 回退和详情增量。 |
| 4. 跨设备状态 | 验证 `TaskReadState` 与 Worker 活动覆盖的迟到事件、断线和账号切换。 |

每批独立提交，可整体回退。先固定旧版输出和模拟 RPC 序列，再切换调用方，要求结果、组内顺序、回执与请求数零差异。涉及消息处理时，用相同批次交替测新旧实现的中位耗时、P95 和分配量。出现可复现退化先定位原因。暂不迁移语言或替换 Host 协议。

保留[双设备门禁](../scripts/device_gate.py)。手机、平板五种模式各三轮，首屏时间、帧 P95、卡顿率、峰值 PSS 和每轮请求数按已审基线判定。独立 JVM 用时不能代替真机成绩。
