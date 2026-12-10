# Spike 研究：撤销粒度、取消语义、性能边界

> Issue: #8（parent #1）
> 日期：2026-12-09
> 分支：`ticket/8-spike-undo-cancel-perf`
> 环境：本地 headless IntelliJ Community 2026.2.6（`/home/shuora/.local/ide-ic`），JDK 25，IntelliJ Platform Gradle Plugin 2.20.1，Kotlin 2.4.21，test-framework 262.13037.15。本机未安装 MBC 3.7.3，也没有 Ultimate 的 Database Tools and SQL 插件；没有 GUI。
> 备注：issue #8 正文把研究文件名写成 `docs/research/spike-transaction-perf.md`，本票按任务约定落到本文件 `docs/research/spike-undo-cancel-perf.md`。

## 1. 问题与范围

回答 spec #1 “Spike Before Implementation” 第 5、6 条与 issue #8 验收标准中的四个问题：

1. **单次撤销**：一次显式 Reformat 产生几个可撤销命令？`WriteCommandAction` / `CommandProcessor` / `Document.replaceString` 各自的撤销粒度是什么？怎样保证“一次格式化 = 一次撤销”？
2. **取消**：后台任务格式化时，`ProgressIndicator.cancel()` 后文档是否完全未变？取消路径要用什么检查点？
3. **性能边界**：2000 行左右 Mapper XML 的格式化耗时（毫秒）；什么规模开始需要分段；实测数字记录在案。
4. **幂等前置**：连续两次格式化是否逐字符相同（完整幂等测试归 #28，本 spike 只记录 2000 行样本的实测观察）。

所有结论都有 headless 测试作为证据；探针与测试只在 `src/test/kotlin/io/github/shuora/mybatissqlformatter/spike/`，`src/main` 不引用它们。测试类：

- `UndoGranularitySpikeTest`（问题 1）
- `CancelSemanticsSpikeTest`（问题 2）
- `PerformanceIdempotencySpikeTest`（问题 3、4）

证据：`docs/research/evidence/undo-cancel-perf-spike-test-output.txt`（汇编观测）与 `docs/research/evidence/undo-cancel-perf-spike-raw-console.txt`（完整 `gw test` 控制台原始输出）。

## 2. 结论表

| # | 问题 | 结论 | 证据用例（测试方法） | 实测数字 / 观测 |
|---|---|---|---|---|
| 1a | 一次平台 ReformatCode 产生几个撤销步骤 | **1 个撤销步骤**；撤销一次回到格式化前原文 | `UndoGranularitySpikeTest.testPlatformReformatCode_oneUndoStep_restoresOriginal` | `undoStack=1 redoStack=0`；`afterOneUndo textRestored=true` |
| 1b | 一个 `WriteCommandAction` 包住全部 `replaceString` | **1 个撤销步骤**（命令内多次文档事件合并为一个可撤销命令） | `UndoGranularitySpikeTest.testSingleWriteCommandAction_oneUndoStep_restoresOriginal` | `edited=true undoStack=1 redoStack=0` |
| 1c | 每个 `replaceString` 单独一个命令（朴素写法） | **每个命令一个撤销步骤**：2 次替换 = 2 个撤销步骤 | `UndoGranularitySpikeTest.testOneCommandPerReplaceString_yieldsOneUndoStepPerCommand` | `edited=true undoStack=2 redoStack=0` |
| 1d | 直接用 `CommandProcessor.executeCommand` | 与 `WriteCommandAction` 同一命令边界：**1 个撤销步骤** | `UndoGranularitySpikeTest.testCommandProcessorDirect_oneUndoStep_restoresOriginal` | `edited=true undoStack=1 redoStack=0` |
| 1e | `Document.replaceString` 不包命令（裸 `WriteAction`） | 平台直接拒绝：`IncorrectOperationException: Must not change document outside command or undo-transparent action`；没有可撤销动作被记录 | `UndoGranularitySpikeTest.testRawWriteActionOutsideCommand_observationOnly` | `writeThrew=com.intellij.util.IncorrectOperationException: Must not change document outside command or undo-transparent action…`；`edited=false` |
| 2a | 计划开始前取消：文档与撤销栈是否不变 | **是**：`ProcessCanceledException`，计划未构建，文档字节不变，撤销栈相对新 fixture 基线不增长 | `CancelSemanticsSpikeTest.testCancelBeforeStart_documentUntouchedAndUndoStackEmpty` | `pce=true planBuilt=false docUnchanged=true undoStackBefore=1 undoStackAfter=1` |
| 2b | 计划进行中取消：文档与撤销栈是否不变 | **是**：在下一个检查点抛 PCE，文档不变，撤销栈不增长 | `CancelSemanticsSpikeTest.testCancelMidPlan_documentUntouchedAndUndoStackEmpty` | `pce=true reached=2 docUnchanged=true undoStackBefore=1 undoStackAfter=1` |
| 2c | 循环里没有检查点：取消是否生效 | **不生效（协作式取消）**：`cancel()` 后任务照样跑完，计划照常生成 | `CancelSemanticsSpikeTest.testNoCheckpoint_cancelIsCooperative_taskCompletesAnyway` | `indicatorCanceled=true completed=true planSize=32 docUnchanged=true` |
| 2d | 危险反例：取消可写段内穿插写文档 | 取消后文档**部分写入**，并留下 1 个撤销步骤；这是生产必须避免的失败模式 | `CancelSemanticsSpikeTest.testInterleavedWrite_afterCancel_leavesPartialDocument` | `pce=true partialWrite=true docUnchanged=false undoStack=1 redoStack=0` |
| 3a | 约 10 行 fixture 的 ReformatCode 耗时 | 中位 **11 ms**（3 次重复 11/12/11 ms，最小 11 ms）；动作在 EDT 上执行 | `PerformanceIdempotencySpikeTest.testTenLines_reformatTimeAndIdempotency` | `statements=1 lines=11 actionMs=11/12/11 actionMin=11 actionMedian=11 planMs=0/0/0 edt=true` |
| 3b | 约 200 行 fixture 的 ReformatCode 耗时 | 中位 **14 ms**（14/14/13 ms，最小 13 ms） | `PerformanceIdempotencySpikeTest.testTwoHundredLines_reformatTimeAndIdempotency` | `statements=28 lines=200 actionMs=14/14/13 actionMin=13 actionMedian=14 planMs=0/0/0 edt=true` |
| 3c | 约 2000 行 fixture 的 ReformatCode 耗时 | 中位 **65 ms**（81/65/52 ms，最小 52 ms）；远低于 spec “2000 行 1 秒内”的目标；计划构建开销实测 <1 ms（计为 0 ms） | `PerformanceIdempotencySpikeTest.testTwoThousandLines_reformatTimeAndIdempotency` | `statements=285 lines=1999 actionMs=81/65/52 actionMin=52 actionMedian=65 planMs=0/0/0 edt=true` |
| 4 | 2000 行样本连续两次格式化是否逐字符相同 | **相同**：第二次格式化后长度与内容逐字符一致，首个不一致位置 `-1`；10 / 200 行样本同样一致 | `PerformanceIdempotencySpikeTest.testTwoThousandLines_reformatTimeAndIdempotency`（另两个规模同记录） | 2000 行：`idempotent=true lengths=59788/59788 firstMismatch=-1`；200 行 `5849/5849`；10 行 `296/296` |

补充观测：

- 新 fixture 本身在撤销栈上留 1 个文件创建类可撤销组（`undoStack=1`）；取消场景的基线对比是 `undoStackBefore == undoStackAfter`，不是绝对 0。
- 探针里的“计划构建开销”是纯内存扫描 + 替换描述符构建的合成下界，不访问文档；在本样本规模下三次重复都被毫秒精度四舍五入为 0 ms。
- 测试动作在 light fixture 的 EDT 线程上派发（`thread=AWT-EventQueue-0 edt=true`）；2000 行样本中位 65 ms 是这条 XML 层代理路径上的 EDT 占用观测，不是真实 IDE 后台任务测量。

## 3. 撤销粒度（问题 1）的平台事实

- **撤销边界是 `CommandProcessor` 命令**：一次 `executeCommand` 开始/结束对应一个可撤销命令；命令内的多个文档事件合并进同一个可撤销动作。
- **`WriteCommandAction`** 是“写动作 + 命名命令 + `CommandProcessor.executeCommand`”的包装，撤销边界与直接调 `CommandProcessor` 一致（1b 与 1d 实测都是 `undoStack=1`）。
- **`Document.replaceString` 本身不产生撤销边界**：它发出文档事件，事件挂到当前命令上；没有命令在进行时，平台在文档修改点直接抛 `IncorrectOperationException`（1e 实测），而不是静默记成不可撤销编辑。
- 实测步数通过 `UndoManagerImpl.getStackSize(documentReference, undoStack=true)` 读取（公开 `UndoManager` 接口不暴露栈深；该访问是 test-only 探针，生产代码不使用）。

### 已验证与未验证

已在本机 headless 验证：

- 平台 `ReformatCode` 动作：1 个撤销步骤，撤销一次恢复原文。
- 单命令多事件 = 1 步；每事件一命令 = 步数等于事件数；裸 `WriteAction` 无命令被平台拒绝。

未在本机验证（标为未验证）：

- 探针用“直接 `Document.replaceString`”模拟格式化写。在 headless fixture 里，这类直接文档写在执行平台撤销时会报 `RuntimeException: The following files affected by this action have been already changed`（撤销冲突报告）；撤销**步数与分组**由撤销栈计数证实，撤销**恢复原文**由平台 ReformatCode 动作路径证实。探针直接写与生产经平台命令管线写之间的差异，属于测试夹具限制；生产格式化应走平台命令/格式化管线，不应对裸文档做脱离 PSI 提交的替换。
- 嵌套 `executeCommand` 是否并入外层命令（命令组合并、`setCurrentCommandGroupId` 行为）：本 spike 未单独测试。
- 真实 IDE（Ultimate、装 MBC 3.7.3）里插件自己命令的撤销/重做：未验证，留人工清单。

## 4. 取消语义（问题 2）的结论与检查点

- **取消是协作式的**：`ProgressIndicator.cancel()` 只置取消标记；任务必须自己在检查点调 `checkCanceled()` 才会在该处抛 `ProcessCanceledException`。循环内不设检查点时，取消被忽略（2c 实测任务照常跑完）。
- **正确形状**：计划阶段只读、逐岛检查点；计划在未取消的前提下完整构建后，才在**一个写命令**里应用全部替换；取消发生在计划阶段时，文档没有任何写入，撤销栈不增长（2a、2b 实测）。
- **错误形状**：在可取消的进度段内穿插文档写入，取消后会留下部分写入（2d 实测：第一个替换已落文档，第二个未写，撤销栈 1 步）。
- 检查点 API：平台 `Task` / `runProcessWithProgressSynchronously` 运行时，当前任务指示器就是当前进度指示器，用 `ProgressManager.checkCanceled()` 检查即可；本 spike 直接驱动 `ProgressManager.runProcess`，探针里同时调 `ProgressManager.checkCanceled()` 与显式 `indicator.checkCanceled()`。生产建议在**每个 SQL Island 边界**检查一次，并在**写命令之前再检查一次**。

## 5. 性能边界（问题 3）

### 实测环境与口径

- 平台：headless IC 2026.2.6，无 MBC，无 Database Tools and SQL 插件；测试框架 light fixture，动作在 EDT 线程派发。
- 测量口径：`performEditorAction(ReformatCode)` 墙钟（动作派发 + 平台 XML formatter + 文档提交），1 次预热 + 3 次重复，记录重复值、最小值、中位数；计划构建开销单独计时。
- **未覆盖**：SQL Layer（临时 `.sql` 文档 + 平台 SQL formatter）。Community 没有 SQL 语言与 `Code Style | SQL`；SQL 层耗时、方言相关开销在本机**未验证**。
- 样本 XML 已基本排版，平台格式化接近 no-op；实测是平台管线 + XML formatter 代理成本，不代表“重度重排”最坏成本。断言只设宽松上限（2000 行中位数 < 10 000 ms），不依赖机器负载。

### 数字与外推

| 规模（标签） | 语句数 | 实际行数 | 动作重复 ms | 最小 ms | 中位 ms | 计划开销 |
|---|---|---|---|---|---|---|
| 10 | 1 | 11 | 11 / 12 / 11 | 11 | 11 | <1 ms（计 0） |
| 200 | 28 | 200 | 14 / 14 / 13 | 13 | 14 | <1 ms（计 0） |
| 2000 | 285 | 1999 | 81 / 65 / 52 | 52 | 65 | <1 ms（计 0） |

按 28 与 285 两点粗估边际成本约 **0.20 ms/语句**（285 语句 vs 28 语句：(65−14) ms / 257 ≈ 0.20 ms）。按此线性外推，1 秒预算对应约 **数千语句（数万行）**量级——这是**线性外推，不是实测**；本机实测只到 1999 行 / 285 语句。真正决定分段阈值的是 SQL Layer 逐岛临时文档开销，而它在本机未测量。spec 目标“2000 行 1 秒内”在 XML 层代理路径上有 ~15 倍余量（65 ms vs 1000 ms），余量是否成立取决于 Ultimate SQL 层实测。

分段建议（供后续 ticket 参考，本 spike 未实现、未测量）：

- 先按整文件单命令、逐岛检查点实现；进度指示器给出岛进度。
- 若 Ultimate 实测 SQL 层使大文件逼近 1 秒阈值，再按语句/岛分段：每段一个命令或一个进度子段，段间检查取消；分段不得破坏“一次格式化 = 一次撤销”（合并到同一命令组，或在研究笔记里重新定义撤销粒度）。
- 不缓存临时 XML / SQL 文档之外的跨次状态；幂等性由纯函数 seam 与 golden 测试保证（spec Testing Decisions）。

## 6. 幂等前置（问题 4）

- 2000 行样本：第一次格式化后文本 `length=59788`，第二次格式化后 `length=59788`，首个不一致位置 `-1`（逐字符相同）；200 行（5849）、10 行（296）同样一致。
- 这只是 spike 观察：完整幂等性（含动态语句、CDATA、实体、方言/样式组合、CRLF）由 #28 的独立幂等断言与 golden 测试覆盖；本票不把“幂等已保证”写成结论。

## 7. 推荐写法（供后续 #12 直接照做，伪代码级别）

```kotlin
// 入口：AnActionListener 观察 ReformatCode（spike #4 结论）；
// 只在编辑器上下文 + Mapper XML（root <mapper> 且有 namespace）时动作，其余 no-op。

ProgressManager.getInstance().runProcessWithProgressSynchronously(
    {
        // 1. 只读计划阶段：不碰文档；每个 Island 边界一个检查点。
        val plan = ReadAction.compute<List<Replacement>, Throwable> {
            val p = mutableListOf<Replacement>()
            for (island in islands) {
                ProgressManager.checkCanceled()          // 检查点 1：逐岛
                p += describeReplacement(island)         // 只读解析 + 替换描述
            }
            p
        }

        // 2. 写之前再检查一次取消；取消则直接抛 PCE，文档未被触碰。
        ProgressManager.checkCanceled()

        // 3. 一次格式化 = 一个写命令；全部替换在同一命令内完成。
        WriteCommandAction.runWriteCommandAction(project, "Format Mapper XML") {
            plan.sortedByDescending { it.start }
                .forEach { document.replaceString(it.start, it.end, it.replacement) }
        }
    },
    "Formatting Mapper XML",
    true,   // canBeCanceled
    project,
)
// ProcessCanceledException 向上抛出；失败路径保持原文件，不做部分写入。
```

线程模型建议：

- **计划阶段**：读动作 + 只读 PSI；放在可取消进度里（后台可取消任务，或同步可取消进度，按 UI 阻塞预算选择；spec 用户故事 28 要求大文件不冻结 UI、可取消）。
- **应用阶段**：一个 `WriteCommandAction` 内完成全部 `replaceString`；命令名固定；替换偏移按倒序应用，避免前序替换移位。
- **不要**：每个岛单独开命令；在进度段内穿插文档写入；在没有命令的情况下改文档；计划未完成/未确认未取消时写文档。
- 失败与取消都必须做到“要么完整应用，要么原样保留”；部分写入由探针 2d 反例提示风险。

## 8. 风险清单

1. **SQL Layer 成本未测量**：Community 无 Database 插件；临时 `.sql` 文档、SQL formatter、方言解析的耗时与大文件行为未验证，性能余量可能被 SQL 层吃掉。
2. **撤销冲突的夹具限制**：探针直接 `Document.replaceString` 在 headless 撤销时报冲突；生产必须经平台命令/格式化管线写文档，并在真实 IDE 复验撤销/重做。
3. **撤销粒度退化**：若实现退化为逐岛命令，一次格式化会留下 N 个撤销步骤（1c 实测），违反 spec 用户故事 27。
4. **取消被忽略**：缺检查点时取消不中断任务（2c 实测）；大文件上会表现为“取消按钮无效”。
5. **部分写入**：写操作与取消检查交错会留下部分文档（2d 实测）。
6. **测量机器相关**：数字来自 WSL2 headless CI 级环境；未计真实 Ultimate SQL 层、未计 JIT 长稳；测试断言只用宽松上限。
7. **动作线程**：light fixture 里动作跑在 EDT；真实后台任务的读写锁、进度指示、EDT 调度未在本 spike 实测。

## 9. 未验证项（明确未写成已验证）

- SQL Layer（临时 XML / SQL 文档、SQL formatter、方言、回填）的行为与性能：属后续格式化 ticket；本票只覆盖事务、取消、性能边界。
- Ultimate Database 插件缺失时的安全降级路径。
- 真实 IDE（IDEA Ultimate 2026.2 + MBC 3.7.3）下插件命令的撤销/重做、取消按钮交互、动作派发顺序。
- 分段策略的实现与实测阈值；0.20 ms/语句与数千语句阈值为线性外推。
- CRLF 行尾、大文件 PSI/VFS 内存行为、临时文档 DTD/DOCTYPE 影响（见 spec Known Risks 与 ADR-0002）。
- `Task.Backgroundable` 后台任务下的读写锁与文档写权限细节；探针用 `runProcess` + 工作线程模拟。

## 10. 证据与代码位置

- 探针与测试：`src/test/kotlin/io/github/shuora/mybatissqlformatter/spike/`
  - `SpikeMetrics.kt`：观测记录 store。
  - `SpikeUndoAccess.kt`：test-only 撤销栈深访问。
  - `UndoGranularitySpikeTest.kt`、`CancelSemanticsSpikeTest.kt`、`PerformanceIdempotencySpikeTest.kt`
- 汇编观测证据：`docs/research/evidence/undo-cancel-perf-spike-test-output.txt`
- 完整控制台原始输出：`docs/research/evidence/undo-cancel-perf-spike-raw-console.txt`
- 平台机制参考：`docs/adr/0001-coexist-with-mybatiscodehelper.md`、`docs/adr/0002-two-layer-formatting.md`、`docs/adr/0003-scope-and-boundaries.md`；#4 研究 `docs/research/spike-reformat-entry.md`。
