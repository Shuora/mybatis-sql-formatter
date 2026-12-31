# 0027 IDE 版本兼容：单产物覆盖 IntelliJ IDEA 181–262+

Status: accepted
日期：2026-12-31 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/compat` ｜ 分支：`feat/ide-compat`

上游：ADR-0007（ReformatCode 入口接线）、ADR-0020（插件验证闸门）；Marketplace 0.6.0 审核报告（IC 2022.1 / 2021.1 / 2020.1.1 / 2018.1.7）

## 背景与约束

Marketplace 对 0.6.0 的兼容性页报告了 IntelliJ IDEA 2022.1、2021.1、2020.1.1、2018.1.7 四个旧 build 的兼容问题。目标是用**同一个插件产物**覆盖 IntelliJ IDEA 2018.1（build 181）到 2026.2+（262+），且不能破坏 2026.2.6 IC/IU 基线与全量测试；Marketplace 的 2026.2 / 2026.3 兼容性必须保持 Compatible。

支持范围只承诺 IntelliJ IDEA Community / Ultimate；旧 Community 没有 Database Tools 时的 SQL 层降级（XML 层正常、SQL 岛原样）是预期行为，不是兼容性缺陷。

## 决策

### 1. Java 8 字节码与 API 下限

- `build.gradle.kts` 全局 Kotlin `jvmTarget = JVM_1_8`，Java `sourceCompatibility/targetCompatibility = 1.8`。
- 只给 `compileKotlin` 任务追加 `-Xjdk-release=1.8`（测试运行在 2026 JDK，需要 JDK 11 API；JDK release 限制只作用于生产编译）。
- 生成的 main class major version 为 52。旧 IDE 自带的 JRE 8 可直接加载；2026.2 的 JDK 25 运行时保持兼容。

### 2. 枚举改为 sealed class + object

Kotlin 2.4.21 为 `enum class` 生成 `$ENTRIES` 与 `kotlin.enums.EnumEntries` 引用；181 运行时的 stdlib 没有这些类。`-language-version 1.8` 或关闭 `EnumEntries` 无法阻止该代码生成，因此把全部 12 个生产枚举改为 `sealed class` + `object`：

- `SqlCodeStyle.kt` 的 KeywordCase / CommaPosition
- `FailureCategory.kt`
- `MapperEnvelope.kt` 的 Miss.Reason
- `PlatformStatementLayout.kt` 的 Origin / Kind
- `PureSqlStatementFormatter.kt` 的 StatementLayoutPath
- `SqlIslandReformer.kt` 的 BoundaryForm / StatementMode
- `TempSqlDocumentFormatter.kt` 的 Reason
- `TokenAnchoredBackfill.kt` 的 FailureReason
- `AnchorTokenizer.kt` 的 Kind

转换后扫描生产编译产物，`EnumEntries` / `EnumEntriesKt` 引用为零；`TempSqlDocumentFormatter.Reason` 保留 `name` 属性维持 `.name` 调用语义。

### 3. 旧 stdlib 缺失的 inline 辅助函数

新增 `compat/` 帮助函数并改写生产调用，避免链接旧 stdlib 不存在的符号：

- `RegexCompat.matchAtCompat`：用 `find(input, index)` 加 `range.first == index` 校验，替换全部 6 处 `Regex.matchAt`。
- `CollectionCompat.mapIndexedCompat`、`flatMapIndexedCompat`、`countCompat`：去掉 Kotlin 2.4 inline 生成的 `CollectionsKt.throwIndexOverflow` / `throwCountOverflow` 引用。
- 手动展开 `forEachIndexed` / `sumOf` / `withIndex` 调用点。
- `SqlIslandReformer` 默认参数中的函数引用改为 lambda，避免旧版本缺少 `FunctionReferenceImpl` 构造器。

最终产物扫描确认不引用 `CollectionsKt.throwIndexOverflow`、`throwCountOverflow`、`EnumEntries`、`EnumEntriesKt` 或 `Regex.matchAt`。

### 4. 入口注册：application component + 反射代理

旧版 `plugin.xml` 的 `<applicationListeners>` 标签 193 才支持，181 的 `PluginBean` 无法解析；181 的 `AnActionListener` 也没有 `AnActionResult` 与 `TOPIC` 静态字段。因此入口注册改为各版本都支持的 `<application-components>`：

```xml
<application-components>
    <component>
        <implementation-class>io.github.shuora.mybatissqlformatter.entry.ApplicationEntryRegistrar</implementation-class>
    </component>
</application-components>
```

`ApplicationEntryRegistrar`（实现 `Disposable`）在应用启动时：

1. 创建 `ActionListenerProxy.wrap(ReformatCodeEntryListener())`。
2. 反射检测 `AnActionListener` 的 `TOPIC` 字段：存在则通过 `ApplicationManager.getApplication().messageBus.connect().subscribe(topic, listener)` 订阅（适用于存在 TOPIC 的新旧版本，含 201/211/221/262）；不存在则反射调用 `ActionManager.addAnActionListener(listener)`（181）。
3. `dispose` 时断开连接或反射调用 `removeAnActionListener`。

`ActionListenerProxy` 通过 `java.lang.reflect.Proxy` 实现运行时 `AnActionListener`：

- 不引用 `AnActionResult` 类型，避免 181 的 missing class。
- 不 override 2022+ 的 deprecated 方法，避免 verifier 报告 deprecated / scheduled-for-removal usages。
- `beforeActionPerformed` 支持 2 参数与旧 3 参数签名；`afterActionPerformed` 支持旧 3 参数（第三参数为 `AnActionEvent`）与新 3 参数（第二参数为 `AnActionEvent`，第三参数为 `AnActionResult`；反射调用 `isPerformed`，未 performed 则跳过）。
- 保留 `equals` / `hashCode` / `toString` 的代理语义。

`ReformatCodeEntryListener` 不再实现 `AnActionListener`，改为普通回调方法；测试统一通过 `ActionListenerProxy.wrap(entry)` 订阅，或直接调用旧 3 参数签名。`PluginDescriptorScopeAuditTest` 与 `NoPluginSettingsPageTest` 同步更新为审计 `application-components`，并保留“仅 `ApplicationEntryRegistrar.kt` 可 `.subscribe(`”的不变量。

### 5. 描述符与兼容性声明

- `pluginConfiguration.ideaVersion.sinceBuild = "181"`，不设置 `untilBuild`。
- 描述符新增 `<depends>com.intellij.modules.java</depends>`，将支持产品限定为 IntelliJ IDEA Community / Ultimate（181 与 2026.2.6 IC 均提供该模块）。
- `com.intellij.database` 仍为 optional，缺失时 SQL 层安全降级；旧 Community 无 Database Tools 的提示不改变 XML 层排版。
- Requirement 文案同步为 IntelliJ IDEA 2018.1 or newer (Community and Ultimate)。

### 6. 验证矩阵：2026.2 内置 Verifier + 旧 build 自定义任务

IntelliJ Platform Gradle Plugin 2.20.1 明确拒绝本地 IDE < 2023.3（233），因此 `pluginVerification.ides` 只保留 2026.2.6 IC/IU；旧 build 由自定义 Gradle 任务 `verifyPluginLegacy` 验证：

- 依赖 `buildPlugin` 生成同一份 zip。
- 复用 `intellijPluginVerifier` 配置中的 Plugin Verifier CLI（1.411），调用 `PluginVerifierMain check-plugin -offline <zip> <ide...>`。
- 校验 4 个旧 build：IC-181.5540.23、IC-201.7223.91、IC-211.6693.111、IC-221.5080.210。
- 限制 verifier CLI 抓取 GitHub documented changes 页面的连接/读取超时（`-Dsun.net.client.defaultConnectTimeout=2000` / `-Dsun.net.client.defaultReadTimeout=2000`）。
- 解析输出，要求每个 verdict 以 `: Compatible` 结尾且不存在 `Compatibility problems (`；否则抛 `GradleException`。
- `verifyPlugin` 依赖 `verifyPluginLegacy`，默认门禁同时覆盖 181/201/211/221 + 2026.2.6 IC/IU。

### 7. 运行时冒烟证据（2026-12-31）

在 4 个旧 IC 上以隔离 config/system/plugins 目录真实启动 IDE，装载生产 zip 与临时 smoke runner；打开 mapper XML 编辑器，触发真实 `ReformatCode` 动作，执行两遍并检查代理注册、文档变化、幂等与 IDE log：

| IDE build | 代理注册 | Reformat 动作 | 文档变化 | 二遍幂等 | 插件错误日志 | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| IC-181.5540.23 | ✅（ActionManager 反射注册路径） | ✅ enabled | ✅ | ✅ | 无 | SQL 层缺失，XML 层排版 |
| IC-201.7223.91 | ✅（MessageBus 订阅路径） | ✅ enabled | ✅ | ✅ | 无 | SQL 层缺失，XML 层排版 |
| IC-211.6693.111 | ✅（MessageBus 订阅路径） | ✅ enabled | ✅ | ✅ | 无 | SQL 层缺失，XML 层排版 |
| IC-221.5080.210 | ✅（MessageBus 订阅路径） | ✅ enabled | ✅ | ✅ | 无 | 界面提示 “SQL formatting is unavailable in this IDE; the SQL island was left unchanged” |

2026.2.6 IC/IU 边界由全量测试（487 项通过）与内置 `verifyPlugin` 基线覆盖；最终 `gw verifyPlugin --offline` 为 `BUILD SUCCESSFUL in 33s`（配置缓存命中时），181/201/211/221 + 2026.2.6 IC/IU 六条 verifier verdict 全部 `Compatible`，2026.2.6 IC/IU 无 deprecated/structure 告警。

## 不变量影响

- 单产物、单描述符（及既有可选 database 空二级描述符）不变；新增的 compat 类是纯 Kotlin 工具，不引入平台类型。
- 2026.2 行为不变：新版本通过 `AnActionListener.TOPIC` 订阅同一 proxy，现代签名回调通过反射 guard 后委托给同一个 `ReformatCodeEntryListener`；全量测试与 2026.2.6 IC/IU verifier 保持通过。
- 旧版无 Database Tools 时安全降级：不抛异常、XML 层正常、SQL 岛原样、重复格式化幂等。
- 动态插件资格：verifier 在旧 build 上给出 “negative due to 1 restrictions: declares application components” 提示，不属于兼容性问题，不在默认 failureLevel 内；若未来需要支持动态插件装载，可再评估替代注册机制。

## 未验证项

- 旧版 Ultimate（IU）未单独安装冒烟；旧版 IC 的 SQL 层降级已覆盖，IU 的 Database Tools SQL 路径仅由 2026.2.6 IU 全量测试与 verifier 覆盖。
- Marketplace 0.6.0/后续版本实际重新上传后的兼容性页未检查；待发布后确认 2026.2 / 2026.3 仍为 Compatible。
- 非 Linux 桌面（Windows/macOS）旧版运行未单独启动冒烟；字节码与 API 兼容由 verifier 与 JVM 规范保证。
