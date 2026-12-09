# 选区扩展到 Minimal Complete Element：纯文本选区解析、区域替换与撤销口径

Issue: #27（parent #1，spec “选区格式化 Minimal Complete Element”）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t27` ｜ 分支：`ticket/27-minimal-complete-element-selection`
上游：ADR-0008（格式化事务）、ADR-0009（XML Layer）、ADR-0010（SQL Layer）、ADR-0012（整文件组合）、ADR-0013（作用域守卫）；notes 10 / 12 / 13 / 16 / 32

## 背景与约束

- 验收口径（issue #27）：有选区时只格式化与选区相交的 Minimal Complete Element——一个 Statement Element，或 `resultMap`/`cache` 这类顶层元素；选区落在 SQL Island 内部时扩展到包含它的 Statement Element；选区跨多个元素时逐个格式化、其余不变；无选区时整文件格式化；一次撤销恢复选区格式化前的内容。
- 协调约束：#17（Dynamic Statement 核心）、#20（占位符）、#26（实体）并行；#29（失败通知）、#30（进度/取消/性能）同时起跑并都可能碰 `entry/`。本票改动集中在新 `selection/` 包；`ReformatCodeEntryListener` 只插入选区读取、区域分支和一个薄写入闭包，`FormatSession` 本身不变。
- 既有不变量：失败或取消不得写 Document、不得部分写入；不新增设置项或 extension point；不注册 `lang.formatter`；生产代码不链接 `com.intellij.database.*`；真实 Document 写入仍归 `FormatSession` 的单个写命令。

## 决策

### 1. 选区模型：纯文本 + 偏移区间，不使用 PSI

`selection/` 包保持 IDE-free：输入是当前 Document 快照文本和一个可选 `IntRange`；唯一平台适配在入口层读取 `editor.selectionModel`。解析规则：

| 选区形态 | 解析结果 |
|---|---|
| 无选区、光标落点（`start == end`）、找不到 `<mapper>` 锚点、选区不与任何已识别顶层元素相交、选区只在 prolog 或元素间隙空白中 | `SelectionScope.WholeFile` |
| 与一个顶层元素相交 | 该元素单独成为区域；SQL Island 位于其 Statement Element 内部，因此选区在 Island 内会扩展到整个 Statement Element |
| 与多个元素相交 | 全部命中元素，按文档顺序成为区域列表 |
| 选区在未知顶层标签内部 | 保守回退整文件；本票不把未知标签当作格式化单元 |

相交判定使用半开区间：`openStart < hi && end > lo`。元素块范围包含前导缩进空白（上一个换行之后、标签之前的空格/制表符），但不吞掉前一个兄弟元素末尾的换行；这样区域替换拥有自己的缩进，不重排前一行换行。

已识别顶层元素：`select`、`insert`、`update`、`delete`、`sql`，以及 `resultMap`、`cache`、`cache-ref`、`parameterMap`、`include`。`if`、`where`、`foreach`、`set`、`trim`、`choose` 等动态边界标签属于 Statement Element 体内部，不是本票的顶层格式化单元。

### 2. 元素匹配：`id` 优先，否则同名未命名元素序号

整条 SQL + XML 链路仍先产出整文件格式化文本（ADR-0012 的组合形状不变）。区域替换只把命中元素的格式化切片拼回原 Document。

原始选区元素与格式化文本中同名元素按以下顺序匹配：

1. 有 `id` 属性：按标签名 + `id` 匹配；
2. 无 `id`：按标签名分组，取该标签内第 N 个未命名元素；
3. 任一选中元素无法匹配：`RegionReplacement.plan` 返回 `null`，入口 fail-safe 回退整文件 `setText`，绝不把错误切片拼进 Document。

替换规划同时做幂等短路：若某选中元素的格式化切片与原切片逐字节相等，跳过该编辑；全部跳过时报告 `FormatSession.Result.Unchanged`，不开写命令、不产生撤销点。多个编辑按原始偏移倒序应用，避免先写改变后续偏移。

### 3. 入口位置：复用 #12 预留的同一命令边界

格式化编排和快照获取保持原样：

1. 检测器闸门之后，`FormatSession` 计划阶段仍调用完整 `MapperXmlFormatter.format`；
2. 计划结果按选区分支：
   - `WholeFile`：与 #12/#16 相同，相等为 `Unchanged`，否则 `Changed { document.setText(formatted) }`；
   - `Regions`：匹配成功且存在非空编辑时，`Changed { applyRegionEdits(document, edits) }`；编辑在 `FormatSession` 已经预留的单个 `WriteCommandAction` 内按倒序 `Document.replaceString`；
   - 匹配失败回退整文件替换；空编辑报告 `Unchanged`。

`FormatSession`、`FormatTaskRunner`、后台/立即 runner 的形状不变。区域路径不逐元素开命令，也不在计划阶段写 Document。

### 4. 撤销单位与 headless 证据口径

**生产口径**：一次 Changed Reformat 只允许 `FormatSession` 阶段二的一个真实 Document 写命令产生一个撤销单位；区域路径的多个切片替换都在这个闭包内完成。

headless 新 fixture 校准沿用 ADR-0008 §2：文件创建撤销项会与第一次编辑命令合并，所以第一次 Changed 命令后绝对撤销栈深度为 1；`Unchanged` 路径栈保持平坦。本票平台测试断言：

- SQL Island 选区：只替换 owning statement，`insertUser`、`userResultMap`、`cache` 等未选中块保留源字节，token 清单守恒；
- 跨两个 statement：两个命中块都被格式化，未选中块逐字存活；
- 无选区：整文件替换；
- 第二次选区路径：Document 字节不变，规划器对已格式化的选中元素不产生替换；headless 撤销深度按 ADR-0012 的保守上界（`afterSecond.undo <= afterFirst.undo + 1`）校验；
- detached XML/SQL 层在 fresh fixture、不写真实 Document 的条件下，真实 Document 撤销栈保持平坦；
- 平台 undo 管理器允许时，一次 `undo` 恢复格式化前文本；直接对 Document 的 undo 恢复在 headless fixture 下可能抛 “files affected ... already changed”，此时记录诊断并以栈深证据为准（ADR-0008 既有夹具限制）。

### 5. detached 命令撤销隔离：实测结果与保留边界的理由

#32 观察到 #13/#16 的 XML/SQL detached PSI `WriteCommandAction` 可能在 headless 撤销栈中留下额外可撤销项。本票在同一 headless JVM 上做了以下对照：

| 尝试 | detached 链路单独排在一次真实写入之后，真实 Document 栈深 | 同 JVM 后续真实 Document 撤销记录 |
|---|---:|---|
| 保留 #13/#16 原适配器命令（基线） | 1 → 2 | 正常记录 |
| 原适配器命令外再包 `CommandProcessor.runUndoTransparentAction` | 1 → 2 | 未单独验证，但未解决 detached 增量 |
| `WriteCommandAction.Builder.shouldRecordActionForActiveDocument(false)` | 1 → 2 | 未解决 detached 增量 |
| detached PSI 文件关闭 PSI 事件，同时保留原 `WriteCommandAction` | 1 → 2 | 正常记录 |
| 透明动作 + `Application.runWriteAction` + `executeCommand(..., UndoConfirmationPolicy.DEFAULT, false)` + 关闭 PSI 事件 | 1 → 1 | 后续真实 Document 写入不再被记录：`UndoGranularitySpikeTest` 四个用例与 `CancelSemanticsSpikeTest` 一个用例期望栈深 1/2，实际为 0 |

最后一种组合在 headless 指标上压平了 detached 增量，但把命令/撤销处理器状态留在了抑制真实 Document 撤销记录的状态，破坏同进程测试隔离；现有证据不能证明它在真实 IDE 中安全，也不能证明没有破坏 #13/#16 的 PSI 事务上下文或 `null`/`Unavailable` 降级语义。因此本票保留 #13/#16 适配器原有命令生命周期：XML host 任何 `Throwable` 降级 `null`，SQL engine 任何 `Throwable` 降级 `SqlIslandOutcome.Unavailable`，不把撤销隔离实验引入生产适配器。

真实 IDE（Ultimate + MyBatis Mapper Builder 插件）中 detached 命令是否产生用户可见的额外撤销项，以及正确的平台级隔离方式，留给后续在真实 IDE 复核。

## 拒绝的替代

- **用 PSI 树解析选区元素**：把入口耦合到平台 PSI，破坏检测器/纯格式化层的 IDE-free seam；本票只需要顶层标签、`id` 和偏移，纯文本扫描足够。
- **每个选中元素单独跑一次 XML/SQL 格式化**：重复链路、重复 detached 命令，且元素间空白所有权会被拆散；现状仍走一次整文件链路，只回拼切片。
- **匹配失败时按偏移猜测切片并部分替换**：可能把错误片段写入 Document；已改为匹配失败即整文件回退。
- **区域路径在阶段二写命令内再开第二个命令**：会破坏 #12 一个撤销单位的边界；所有切片替换复用同一闭包。
- **为选区格式化新增 Code Style 设置或 action 注册**：违反 ADR-0003/0007 与本票协调约束。

## 已验证（headless IC 2026.2.6 / IU 2026.2.6，JDK 25）

- IC 默认平台（合并 integration/mybatis-sql-formatter 后）：`gw test` 280 个用例，0 failure / 0 error / 0 skipped；`gw build` 结果见 notes 27 §“本机测试命令与结果”。
- IU：`gw test -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 --tests '*Selection*' --tests '*Combination*'`，28 个用例全绿（合并后复跑）。
- 纯 JUnit：`SelectionResolverTest` 覆盖无选区、光标、Island→Statement、跨两元素、`resultMap`、自闭合 `cache`、prolog/间隙回退、偏移钳制、非 mapper 锚点；`RegionReplacementTest` 覆盖单编辑、未选中块逐字存活、两编辑有序不重叠、相等切片空编辑、匹配失败返回 `null`、倒序应用。

## 未验证 / 留给后续

- 真实 IDE Ultimate + MBC 3.7.3 中 detached XML/SQL 命令的用户可见撤销/重做行为；headless 栈深指标可能高估或低估真实撤销项。
- 后台 `Task.Backgroundable` 线程上 detached 命令的写锁、命令归属与撤销行为；本票测试使用 `ImmediateFormatTaskRunner` 接缝。
- #17/#20/#26 已合并进本票基线；嵌套动态标签内部的选区扩展未单独构造用例，目前仅由合并后的全量 IC/IU 回归覆盖，Statement Element 边界是否需要跟随动态嵌套标签调整仍待真实 IDE 复核。
- 选区落在 CDATA、XML 注释、未知顶层标签、`<include>` 展开结果内部时的更细粒度行为；当前保守回退整文件。
- 取消按钮、进度/取消状态与选区路径的交互由 #30 覆盖；本票不改变取消语义。

## 相关位置

- 生产：`selection/SelectionResolver.kt`、`selection/MapperTopLevelElements.kt`、`selection/ElementKey.kt`、`selection/RegionReplacement.kt`；`entry/ReformatCodeEntryListener.kt`（选区读取、区域分支、倒序切片写入）。
- 测试：`selection/SelectionResolverTest.kt`、`selection/RegionReplacementTest.kt`、`selection/SelectionFormattingPlatformTest.kt`。
- 交接要点、复现命令与未验证项：`/home/shuora/.cache/msf-agent/notes/27-selection.md`。
