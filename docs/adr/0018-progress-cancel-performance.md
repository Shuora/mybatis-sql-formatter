# 0018 进度细化、协作式取消检查点与大文件性能边界

Issue: #30（parent #1，spec “Progress, Cancel and Large-File Performance”）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t30` ｜ 分支：`ticket/30-progress-cancel-perf`

## 背景与约束

- ADR-0008 已把一次格式化拆成“只读计划阶段 + 延迟单写命令”两阶段事务：计划在后台可取消进度里构建替换描述；只有计划完整且未取消，才在一个写命令里应用整文档替换。取消（`ProcessCanceledException`）在会话内被当作正常协作式取消，文档字节与撤销栈不增长。
- Spike #8（`docs/research/spike-undo-cancel-perf.md` §4）已实测：取消是协作式的，只在检查点调 `checkCanceled()` 才会中断；循环内没有检查点时取消被忽略；可取消段内穿插写文档会留下部分写入。
- 本票验收：格式化在后台进度中执行、EDT 不阻塞且进度可取消；取消时文档完全不变、无部分写入（包括层内 detached 排版进行到一半被取消）；2000 行左右 Mapper 的中位数、P95、最坏值和取消延迟记录在仓库；超过阈值仍可取消。
- 边界沿用既有约束：纯 seam 不持有 Project / PSI / 进度指示器；生产代码不链接 `com.intellij.database.*`；跨运行不缓存临时文档或格式状态；一次格式化仍是一个撤销单位。
- 本 ADR 合并 #17 动态岛路由后仍然成立：`DynamicStatementSplitter` 负责把语句 body 分类为 rejected、纯岛或含 boundary tag 的动态 body；本票只给纯岛 chunk 增加进度检查点和命令分组，不改变 #17 的动态失败语义。

## 决策

### 1. 进度 seam 留在 IDE-free 层，平台适配器只放在入口边界

新增 `progress/FormatProgress` 纯接口：`checkCancelled()`、`setPhase(name)`、`update(done, total)`，以及 no-op 的 `FormatProgress.NONE`。SQL Layer、XML Layer 和 `MapperXmlFormatter` 只依赖这个 plain interface，不引用 `ProgressIndicator` 或 `ProgressManager`；入口 `entry/IndicatorFormatProgress` 把接口映射到后台任务指示器：

- 取消检查同时走 `ProgressManager.checkCanceled()` 与任务 `ProgressIndicator.checkCanceled()`，与 `FormatSession` 既有检查点口径一致；
- 阶段名写到 `indicator.text`，完成比例写到 `indicator.fraction`，`done / total` 写到 `indicator.text2`。
- 首次比例上报时后台任务指示器仍是 indeterminate：进入 determinate 之后才允许写 `indicator.fraction`（issue #41，`IndicatorFormatProgress.update`）；检查点、取消与阶段上报语义不变，进度条可见行为与平台旧路径（平台自行转换）等价。

这样 ADR-0004 的纯 seam 测试 seam 不被平台类型污染；纯 JUnit 测试可用 recording fake 观察阶段、比例和取消传播。

### 2. 阶段划分、检查点位置与动态/纯岛分派

进度阶段名固定为：

| 阶段 | 位置 | 报告内容 |
| --- | --- | --- |
| `Formatting SQL islands` | `PureSqlStatementFormatter.formatMapper` 开始 | 进入 SQL Layer；检查点在任何岛排版之前 |
| `Formatting XML layout` | `XmlLayerFormatter.format` 解析出 Mapper 区域后、detached XML 排版前 | 进入 XML Layer；检查点在平台 host 调用之前 |

检查点分布：

1. `FormatSession`：计划前、计划后、延迟写命令调度前（ADR-0008 既有，本票不改）。
2. SQL Layer：阶段开始一次；之后每个纯岛 chunk 之前一次；chunk 完成后报告 `done / eligible` 岛数。chunk 大小固定为 8，用于在“取消响应粒度”和“写命令次数”之间取平衡。
3. XML Layer：detached `<root>` 重新排版之前一次；token-anchored backfill 之前一次。
4. 引擎 seam 不做取消检查：取消沿 `FormatProgress` 传到纯层；平台 detached 文档内部不响应取消，因此取消粒度是 chunk / 层边界，不是单个 PSI 节点。

合并 #17/#18 后的 SQL body 分派规则是：

1. `DynamicStatementSplitter.split(body) is SplitResult.Rejected`：整条 body 保持原样，不进引擎、不进 batch。
2. `SplitResult.Parts` 中没有 `BoundaryTagPart`：纯岛 body，先占位符掩码，再进入 8 岛一批的 `BatchedSqlIslandEngine` 路径；批处理集合只收集这类 body。
3. `SplitResult.Parts` 中存在 `BoundaryTagPart`：交给 `DynamicStatementFormatter.formatBody(body, style, indentSize)`。动态 body 会被拆成多个岛，任一岛失败即整条语句保持原样；它不参与纯岛 fixed-size batch，避免把动态失败/回填语义和批量命令对齐耦合在一起。

### 3. 取消不变量由事务形状保证，不靠事后回滚

SQL / XML 层的重排都在临时内存 PSI 上完成；计划阶段不触碰真实 `Document`。取消无论落在 SQL chunk 边界、动态 body  reassembly 之前、XML detached 排版进行中、还是 backfill 之前，都不会调度真实文档写命令：`FormatSession` 捕获 PCE 后直接结束，文档文本和撤销栈与新 fixture 基线相等。XML detached 文档是一次性对象；取消时丢弃它即可，不存在需要回滚的真实文档片段。

### 4. 性能策略：记录基线、分块命令、一次性解析支持/方言；拒绝共享 detached SQL 文档

- 基准测试独立成 `FormatPerformanceBenchmarkTest`，不和常规 suite 混跑；3 次未计时预热 + 7 次重复，记录中位数、P95、最坏值、第二次格式化稳定性和取消到退出延迟。断言只锁 5 秒硬上限；1 秒是软目标，记录在研究文档而不写成脆性断言。
- 生产引擎把同一 chunk 的纯岛放进一个 `WriteCommandAction`，而不是每岛一个命令；SQL 语言支持和 detached 项目默认方言按 chunk 解析一次，不再逐岛反射。
- 曾尝试把 chunk 内多个 SQL island 拼成一个共享 detached `.sql` 文档、按顶层语句子节点回填位置。Ultimate 实测该路径比基线更慢（2000 行中位 3675 ms、最坏 4110 ms；旧基线中位 2330 ms、最坏 2763 ms），且 MyBatis 占位符/`<sql>` 片段经占位符守卫掩码后仍可能让平台解析恢复把多条语句合并或拆分；子节点数与岛数不一致时只能整批退化为逐岛路径，共享文档的解析成本被白白付出。最终保留逐岛 detached 文档，共享文档方案不进入生产。
- 不跨运行复用或缓存临时 PSI、解析结果或方言对象：幂等性和纯函数 seam 由 golden / 回填测试保证；缓存会引入跨运行状态，违反 spec Testing Decisions。

### 5. 验收与测试映射

| 验收点 | 覆盖测试 |
| --- | --- |
| 后台进度中执行、EDT 不阻塞 | `FormatSession` 后台 `Task.Backgroundable` 既有形状；本票进度通过会话计划闭包进入，测试经 `WorkerThreadFormatTaskRunner` 在工作线程执行计划 |
| 进度阶段名和岛比例到达指示器 | `FormatProgressPureTest`（recording progress）、`FormatProgressCancelPlatformTest.testProgressPhaseAndFractionReachIndicator` |
| 岛之间取消、SQL chunk 内取消、XML Layer 内取消后文档与撤销栈不变 | `FormatProgressCancelPlatformTest.testCancelBetweenSqlIslands_documentAndUndoUntouched`、`testCancelDuringSqlBatch_documentAndUndoUntouched`、`testCancelInsideXmlLayer_documentAndUndoUntouched` |
| 取消延迟可记录、有界 | `testCancelLatency_recordedAndBounded_documentUntouched`；基准 `MSF-PERF-CANCEL` 记录 `cancelLatencyMs` 与 `docUnchanged` |
| 2000 行规模基线、稳定性、硬上限 | `FormatPerformanceBenchmarkTest` 三档 fixture；第二次格式化逐字节稳定；最坏值 `< 5000 ms` |
| 进度 seam 纯层行为、batch 对齐、PCE 传播 | `FormatProgressPureTest` |
| 动态岛路由和失败语义不被 batch 破坏 | `DynamicStatementFormatterTest`、`DynamicStatementPlatformTest`、`PlaceholderPreservationTest` |

实测数字、共享文档回归数据和机器口径见 `docs/research/progress-cancel-perf.md` 与 `docs/research/evidence/progress-cancel-perf-*.txt`。

## 拒绝的替代

- **在纯 formatter 里直接持有 `ProgressIndicator`**：会把平台类型带进 IDE-free seam，破坏 ADR-0004 和纯 JUnit 测试；取消改为经 `FormatProgress` 接口注入。
- **把动态 body 也塞进固定大小岛 batch**：动态 body 的失败边界是整条语句，且其岛在 reassembly 时才确定；预先批量格式化会把一个岛的失败扩散到无关语句的命令/结果对齐。动态路由保留 #17 的“任一岛失败即整条原样”契约。
- **共享 detached `.sql` 文档减少文档创建次数**：实测回归且锚定依赖平台 PSI 子节点布局；占位符掩码、`<sql>` 片段和解析恢复都会让子节点数与岛数错位。保留逐岛 detached 文档。
- **每个岛单独开写命令**：撤销粒度会退化到 N 步（Spike #8 §1c），也增加命令开销；chunk 内一个命令、真实文档写命令仍由 `FormatSession` 单独拥有。
- **把 1 秒软目标写成测试断言**：WSL2 headless 机器负载、JIT 和平台 SQL formatter 抖动会让测试脆性；研究文档记录实测与目标差距，测试只锁 5 秒硬上限。
- **缓存 detached PSI / 解析结果跨次复用**：违反纯函数与无跨运行状态约束，也会让第二次 no-op 和撤销语义变得难以推理。

## 后果与未验证

- 改动范围：新增 `progress/` seam 与入口适配器；SQL Layer 增加 chunk 检查点、占位符掩码后的批量输入和一次性支持/方言解析；XML Layer 增加阶段与两个检查点；`MapperXmlFormatter` 与入口把进度贯穿到纯层。#17 的动态 splitter / formatter / `indentSize` 路由保持在纯岛 batch 之外。
- 实测结论只限本机 headless 环境：IntelliJ Community 2026.2.6 无 SQL 支持；Ultimate 2026.2.6（Database Tools and SQL 插件）跑 SQL Layer 基准与保真测试。合并 integration（#17/#18/#27）后的当前代码：IC 2000 行中位 116 ms、P95 / 最坏 194 ms；IU 2000 行中位 3155 ms、P95 / 最坏 4177 ms，达到 5 秒硬上限但未达到 1 秒软目标；20 慢岛取消到退出 Community 2 ms、Ultimate 0 ms，文档不变。
- 当前后测代码包含 #17/#18 动态岛与容器标签格式化、#20 占位符守卫、#29 失败通知 sink 和 #27 选区替换；前测基线尚未包含这些路径，因此 Ultimate 前后差值不能单独归因于本票检查点或 chunk 命令。
- 未验证：真实 GUI IDEA Ultimate + MyBatisCodeHelperPro 3.7.3 下的取消按钮交互、撤销/重做归属；CRLF、极端方言 / SQL 样式组合；超大文件 PSI/VFS 内存行为；长稳 JIT 后平台 SQL formatter 的真实稳态耗时。
- 若后续要把 IU 2000 行压进 1 秒，主要成本仍是逐岛 detached `.sql` PSI 创建与平台 SQL reformat；需要先测量这两部分在真实 Ultimate 的占比，再评估解析复用或平台 formatter 缓存，不能以牺牲占位符锚定和幂等为代价。

## 追加（issue #36，2026-12-10）

- **成本归因修正**：#30 §5 与本 ADR 早期结论把主要成本归于逐岛 detached `.sql` PSI 创建与平台 SQL reformat；#36 分项分解显示 PSI 创建 ≈ 0.20 ms/岛，SQL 平台 reformat ≈ 1.08 ms/岛。真正的大头是 SQL 层输出片段上的 XML 平台 reformat（≈1.4-1.8 s/次格式化），探针证明它与 after-SQL 内容相关，与写命令分组、MBC 插件、XML PSI 解析无关。详见 `docs/research/progress-cancel-perf.md` §7 与 `docs/research/evidence/perf-iu-2000-*.txt`。
- **会话级 detached `.sql` 文件复用是实例内优化，不改变岛的时空契约**：`TempSqlDocumentSession` 在一次 ReformatCode 运行内复用一个 detached PSI 文件、缓存一次方言名；文本经 view document 交换，失效 / 交换失败 / reformat 失败即退回新建文件。状态不跨运行、不静态持有；公开静态 seam `TempSqlDocumentFormatter.format` 仍每次短会话委托。不变量不变：一次撤销单位、真实文档单写命令归 `FormatSession` 所有、失败保持原始字节、逐岛失败安全不扩散。
- **占位符掩码 XML 叶方案否决**：逐 token 中性占位符原型没有降低 XML reformat 成本（XML_REFORMAT ≈1591 ms / 6 次，未掩码基线 ≈1389 ms），恢复 pass 另加 ≈139 ms / 6 次；未接入 `XmlLayerFormatter`，可观察输出契约不变。
- **断言策略**：新 `FormatPerformancePlatformTest` 在 IC 跳过、IU 运行；记录 5 次热重复的中位 / 最坏与分项耗时，但只锁 4000 ms 回归上限（低于 #36 前最坏 4177 ms）。1 秒软目标仍是产品目标，不写成脆性断言；5 秒硬上限仍由 `FormatPerformanceBenchmarkTest` 锁定。
