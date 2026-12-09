# 失败提示与「同文件同类原因只提示一次」：failure seam 与去重生命周期

Issue: #29（parent #1，spec #1 "失败处理与每文件一次通知"）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t29` ｜ 分支：`ticket/29-failure-notice-once`
上游：ADR-0006（失败默认原样保留）、ADR-0008（格式化事务：失败/取消原文不变）、ADR-0010（SQL Layer）、ADR-0009（XML Layer）、ADR-0004（测试 seam）；notes 12 / 14 / 16

## 背景与约束

既有失败语义已经就位，但没有面向用户的提示，也没有「同文件、同原因只提示一次」的去重：

- `SqlIslandOutcome.Unavailable(reason, detail)`、`TokenAnchoredBackfill` 的 `PROTECTED_SPAN_MISMATCH` / `TOKEN_TEXT_MISMATCH`、`TempXmlFragmentFormatter` 的 prolog 守卫、`PlatformXmlFragmentHost` 的 `Throwable → null`、`FormatSession` 吞异常只 warn —— 所有路径都已经保证「原文不变、不部分写入、异常不冒泡」。
- 缺口只有两点：(a) 失败对用户不可见；(b) 同一个文件反复遇到同一类失败时，每次 Reformat Code 都会再走一遍降级，没有任何抑制。

本票不改这些错误语义：失败点仍然返回原始文本，seam 只在「已经保持原字节」之后附带一条记录。新增约束：

- 不新增任何设置项、配置页或配置文件（沿用 ADR-0003 / #32 边界）；
- 生产代码不链接 `com.intellij.database.*`；
- 取消（`ProcessCanceledException`）不是失败：不 warn、不提示；
- 提示只给一句人话 + 一行 detail（异常类名 + message），不携带堆栈；堆栈留在 warn 日志。

## 决策

### 1. 两层 seam：IDE-free 的 `FailureSink` + 带文件键的 `FormatFailureReporter`

```
io.github.shuora.mybatissqlformatter.failure

fun interface FailureSink {
    fun onFailure(category: FailureCategory, detail: String?)
}

interface FormatFailureReporter {
    fun report(fileKey: String, category: FailureCategory, detail: String?): Boolean
}
```

为什么拆两层，而不是把 reporter 直接塞进纯层：

- 纯层（SQL Layer、XML Layer）按 ADR-0004 是 IDE-free 纯函数 seam：没有 `Project`、`VirtualFile`、PSI。文件键只在边界层（ReformatCode entry）才存在；纯层只记录「发生了哪一类失败、一行 detail」，不认识文件。
- 边界层为一次格式运行绑定一个 sink：`{ category, detail -> reporter.report(file.url, category, detail) }`。去重判定和平台通知都在 reporter 一侧；sink 是原始记录，自身不去重、不碰通知、绝不抛异常。
- `FormatFailureReporter.report` 返回 `true` 表示这是 `(fileKey, category)` 的首次提示，`false` 表示重复被抑制。去重判定属于 reporter 契约，不属于调用方。

### 2. 原因类别：有限闭枚举

```
enum class FailureCategory {
    SQL_UNAVAILABLE,      // SQL 语言 / Database Tools 插件缺失、缺少打开的 Project：环境级降级
    SQL_PARSE_FAILED,     // SQL PSI 创建、reformat、detached 写命令失败；畸形 island 无法被平台解析
    BACKFILL_MISMATCH,    // token 锚定回填拒绝（SQL Layer 或 XML Layer 共用）
    XML_FRAGMENT_FAILED,  // detached XML fragment 抛异常或返回空
    MALFORMED_DOCUMENT,   // Mapper 文档切不出可锚定的 <mapper> ... </mapper> 区域
    INTERNAL_ERROR,       // FormatSession 安全网捕获的意外 Throwable；已知层降级绝不使用本类
}
```

类别映射（Unavailable reason → `FailureCategory` 的单一映射点在 `SqlIslandReformer.categoryFor`，并由 `SqlFragmentReformer` 复用，避免规则分散在适配器里；本节原记录的 `PureSqlStatementFormatter.sqlCategory` 与当前代码类名不符，按 issue #39 交付前评审修正）：

| 来源 | 原因 / 条件 | 类别 |
|---|---|---|
| `SqlIslandOutcome.Unavailable` reason `SQL_LANGUAGE_MISSING` / `PROJECT_REQUIRED` | 环境级不可用 | `SQL_UNAVAILABLE` |
| `SqlIslandOutcome.Unavailable` reason `PSI_CREATION_FAILED` / `FORMAT_FAILED` / `COMMAND_FAILED` | 平台格式化故障 | `SQL_PARSE_FAILED` |
| 引擎 `formatIsland` 抛 `Throwable` | 平台格式化故障 | `SQL_PARSE_FAILED` |
| `BackfillResult.Failure`（任一层） | 锚定失败，detail 取 `Failure.message` | `BACKFILL_MISMATCH` |
| XML host 抛异常 / 已注入 host 却返回空 fragment | fragment 格式化失败 | `XML_FRAGMENT_FAILED` |
| `MapperDocument.parse` 返回 `null` | 无可锚定区域 | `MALFORMED_DOCUMENT` |
| `FormatSession` 计划阶段 / 延迟写阶段捕获的其他 `Throwable` | 安全网意外错误 | `INTERNAL_ERROR` |

未识别的前向兼容 Unavailable reason 归到 `SQL_PARSE_FAILED`；reason 原文仍经 detail 到达提示，映射不会丢信息。

### 3. 去重键与生命周期

- **去重键**：`(fileKey, category)`。生产 `fileKey` 取 `VirtualFile.getUrl()`（跨运行稳定、能区分文件；detached synthetic 文件没有 URL，根本不会到达 reporter）。同一文件、不同类别可以各提示一次；同一类别、不同文件也各提示一次。
- **状态位置**：`DedupingFailureReporter` 内部一个进程内 `ConcurrentHashMap.newKeySet<Key>`；生产绑定是应用级单例 `DefaultFormatFailureReporter = DedupingFailureReporter(PlatformNotificationFailureReporter)`。
- **生命周期**：状态只在内存，不写盘、不进插件配置，IDE 重启或插件重载后清空。生产实例与应用同寿命：同一文件同一类失败，一次 IDE 会话内只提示一次；再次 Reformat Code、关闭重开文件都不重复。没有按 Project 的淘汰：文件键是真实 VirtualFile URL，合成 / detached 文档不经过这里。
- `DedupingFailureReporter.clear()` 只用于测试之间重置；生产代码不调用。
- 线程安全：计划阶段跑在后台线程，一次运行可能有多个 island 同时降级；键集合用并发集合。

### 4. 平台通知与防御契约

- `PlatformNotificationFailureReporter` 是 failure seam 里唯一链接平台通知类型的类；其余部分保持 IDE-free，纯 JUnit 可用 recording fake 驱动。
- 通知类型 `WARNING`：标题固定，正文 = 类别对应一句人话 + 一行 detail（detail 做 HTML 转义，不带堆栈）。
- reporter 任何失败（查不到通知组、通知抛异常）都被 catch、warn 后返回 `false`，绝不冒泡进 ReformatCode 流程；降级本身在到达 reporter 之前就已经保持原字节。
- 不注册新的通知组配置、不新增设置页；通知组 id 复用插件 id 字符串。

### 5. 取消与失败的区分

`FormatSession.run` 的 catch 顺序固定：

```
catch (pce: ProcessCanceledException) { /* 不 warn、不 report */ }
catch (t: Throwable) { logger.warn(...); reportInternalFailure(t) }
```

`ProcessCanceledException` 是协作式取消：Document 字节和撤销栈不动，也不产生任何提示。这是显式分支，不靠类型 instanceof 猜测；`FailureReportingSessionTest.testCanceledBeforePlan_reporterIsNotCalled` 钉死「取消路径 reporter 零调用」。

### 6. 接线清单与刻意未接的点

**已接（最小接线，不改错误语义）**：

| 类 | 接线 |
|---|---|
| `PureSqlStatementFormatter` | 构造器加 `FailureSink`；Unavailable 映射类别、引擎异常、SQL 回填失败三处记录；返回值语义不变 |
| `XmlLayerFormatter` | 构造器加 `FailureSink`；文档切分失败、host 异常 / 空结果、XML 回填失败三处记录；host 为 `null`（层被禁用）不是失败，不记录 |
| `PlatformXmlFragmentHost` | 构造器加 `FailureSink`；catch 里把 `Throwable` 一行 detail 记成 `XML_FRAGMENT_FAILED`（原来 `null` 会丢掉原因），返回值仍是 `null` |
| `MapperXmlFormatter` | 构造器加 `FailureSink` 透传给 `XmlLayerFormatter` |
| `FormatSession` | 构造器加 `fileKey` 与 `FormatFailureReporter?`；计划异常与延迟写异常记 `INTERNAL_ERROR`；取消分支不记 |
| `ReformatCodeEntryListener` | 构造器加 `FormatFailureReporter`（默认生产单例）；按 `file.url` 绑定 sink，把文件键和 reporter 交给 `FormatSession` |

**刻意未接及原因**：

- `TempSqlSqlIslandEngine`：它的 `Unavailable` 已经带 typed reason + detail，经 `PureSqlStatementFormatter` 统一映射类别；再给适配器加 sink 会造成同一失败两处记录、并把映射规则拆到两处。引擎异常被 `TempSqlDocumentFormatter` 转成 Unavailable reason 的路径同样不需要第二条记录通道。
- `TempXmlFragmentFormatter` 的 prolog / XML 声明 `require` 守卫：抛出后由 `PlatformXmlFragmentHost` 的 catch 收走并记 `XML_FRAGMENT_FAILED`；守卫本身保持纯工具对象、不持有 sink。
- `ReformatCodeEntryListener` 最外层 `catch (Throwable)`：这是保护 IDE 的最后安全网，走到这里时往往还没有稳定文件键；会话级意外失败已由 `FormatSession` 用 `INTERNAL_ERROR` 记录。外层 catch 保持只 warn。
- 非 Mapper XML / 非 XML 文件：`MapperXmlDetector` 负路径是严格 no-op，不是失败，不提示（沿用 ADR-0005 / #32 边界）。

### 7. 不变量（沿用既有，本票不翻案）

- 任何被报告的失败路径，Document 仍是整份原文：没有格式化片段的部分切片写入（ADR-0006 §5）。
- 一次 Reformat Code 仍是一个撤销步骤；失败 / 取消不动撤销栈（ADR-0008）。
- 纯层输入输出仍是纯字符串 + 不可变样式快照；seam 不引入 `Project` / PSI / `CodeStyleSettings`。
- 不新增设置项；`plugin.xml` 不出现 `applicationConfigurable` / `projectConfigurable`。

## 验收用例映射

| 验收（issue #29） | 用例 |
|---|---|
| 畸形 SQL Island / `<sql>` 包裹失败 / token 回填失败：原文件不变 | `SqlLayerFailureSinkTest`（Unavailable、引擎异常、回填失败三例输出 == 输入，占位符 / 字面量存活）；`XmlLayerFailureSinkTest`（host 异常、host 空结果、回填错配三例输出 == 输入）；既有 `PureSqlStatementFormatterTest` / `XmlLayerFormatterTest` 保持绿 |
| 同一文件、同一类原因只提示一次；第二次运行不重复 | `DedupingFailureReporterTest.same file and same category…`；`FailureReportingSessionTest.testSecondPlanThrows_sameFileAndCategory_reportSuppressed` |
| 不同失败原因可以再次提示 | `DedupingFailureReporterTest.same file but a different failure category…`；`same category but a different file…` |
| 取消不算失败，不弹错误通知 | `FailureReportingSessionTest.testCanceledBeforePlan_reporterIsNotCalled`；既有 `FormatSessionTransactionTest` 取消用例保持绿 |
| 异常不冒泡到 IDE | `FailureReportingSessionTest.testPlanThrows…doesNotEscape`、`testEntryThrowsFormatter_reportsInternalError_withEntryFileKey`；既有 `ReformatCodeEntryListenerTest.testFormatterThrows…` 保持绿 |
| 去重键 / 生命周期可解释 | 本 ADR §3；`DedupingFailureReporterTest.clear…` 钉清测试重置语义 |
| IU / IC 都能跑 | 纯 JUnit：`DedupingFailureReporterTest`、`SqlLayerFailureSinkTest`、`XmlLayerFailureSinkTest`；平台：`FailureReportingSessionTest`（继承 `MybatisPlatformTestBase`）；IC 全量与 IU 子集均绿 |

## 未验证项

- 平台气球通知的视觉呈现未在 headless fixture 中断言：生产 `PlatformNotificationFailureReporter` 只被编译和「不抛异常」契约覆盖，通知内容 / 分组行为以平台默认为准。
- `INTERNAL_ERROR` 提示路径用 recording reporter 验证；真实 IDE 中通知组未注册时的降级只按防御契约保证，未截图核对。
- 多 island 并发降级下的去重竞态用并发集合兜底，未写并发压测用例。
