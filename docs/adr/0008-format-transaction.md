# 格式化事务骨架：两阶段模型、撤销单位、取消语义与失败即原样

Issue: #12（parent #1，spec “事务与撤销骨架”）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t12` ｜ 分支：`ticket/12-transaction-undo`

## 背景与约束

- ADR-0007：#10 落地了 ReformatCode 入口：过滤链后同步算文本，`invokeLater` 里一个 `WriteCommandAction` 整体替换；相同不写；任何 Throwable 只 warn。它还没有进度、取消与事务边界的显式建模。
- spike #8（`docs/research/spike-undo-cancel-perf.md`）实测结论，本票直接照做：
  - **撤销边界是命令**：一个 `WriteCommandAction` 包住全部文档事件 = 1 个撤销步骤（`UndoGranularitySpikeTest.testSingleWriteCommandAction...`，`undoStack=1`）；逐段各开命令 = N 步（`testOneCommandPerReplaceString...`，2 次替换 `undoStack=2`）；命令外裸 `WriteAction` 被平台拒绝（`IncorrectOperationException: Must not change document outside command...`）。
  - **取消是协作式的**：计划阶段只读、逐岛检查点、写命令前再检查；取消发生在计划阶段时文档字节不变、撤销栈不增长（`CancelSemanticsSpikeTest.testCancelBeforeStart...`、`testCancelMidPlan...`：`docUnchanged=true undoStackBefore=1 undoStackAfter=1`）。
  - **禁止在可取消进度段内穿插文档写入**：反例 `testInterleavedWrite...` 取消后留下部分文档并留下 1 个撤销步骤（`partialWrite=true docUnchanged=false undoStack=1`），这是生产必须避免的失败模式。
  - **性能边界**：1999 行 / 285 语句的 XML 层代理路径，计划开销 <1 ms（毫秒精度计 0），动作总计中位 65 ms（81/65/52 ms），相对 spec “2000 行 1 秒内”目标约 15 倍余量；SQL Layer 成本本机未测。
- ADR-0004：纯函数 seam 保持 IDE-free；平台边界层才持有 Project / Document / 进度。
- issue #12 验收：成功路径一个撤销步骤、撤销一次恢复原文；fake formatter 抛异常文档完全不变；取消（`ProcessCanceledException`）文档完全不变；选区与整文件两条路径走同一事务；测试覆盖成功、异常、取消。

## 决策

### 1. 两阶段模型：只读计划 + 单命令写入

生产类 `io.github.shuora.mybatissqlformatter.entry.FormatSession`，把 #10 入口里的“算 + 写”拆成两个阶段，落在可复用的事务类里：

```kotlin
class FormatSession(
    private val project: Project?,
    private val runner: FormatTaskRunner = BackgroundableFormatTaskRunner,
) {
    sealed interface Result {
        /** 格式化无变化：不开命令、不留撤销点。 */
        object Unchanged : Result
        /** [write] 在事务的单个写命令内执行；整文件替换或选区替换都走这里。 */
        data class Changed(val write: () -> Unit) : Result
    }

    /**
     * 阶段一：只读计划，在可取消进度下产出 [Result]，不得触碰 Document。
     * 阶段二：未取消且结果为 [Result.Changed] 时，在一个写命令内执行 [Result.Changed.write]。
     */
    fun run(plan: (ProgressIndicator) -> Result)
}
```

- **阶段一（只读、可取消）**：`plan` 在 runner 提供的线程上运行，输入是捕获于动作时刻的文本与样式快照；它不读活 Document、不写 Document / PSI。检查点位置：计划前、计划后、写入调度前各一次（见 §3）。
- **阶段二（单命令写入）**：`Result.Changed.write` 闭包在**一个** `WriteCommandAction` 内执行；整文件 `documentsetText(formatted)` 是当前实现，选区路径（#13）提供区域替换闭包，二者共用同一事务与同一命令边界。
- **相同则不写**：`formatted == original` 由入口报告为 `Result.Unchanged`；会话不为它调度命令、不产生撤销点。
- 样式快照在进入会话前于入口线程读取（读 `CodeStyleSettings` 的廉价边界动作）；纯格式化在阶段一运行。

### 2. 撤销单位：一次格式化 = 一个写命令 = 一个撤销步骤

- 撤销边界由 `CommandProcessor` 命令界定（spike #8 §3）。会话把全部文档事件收进**同一个** `WriteCommandAction`（命令名 `Format Mapper XML`），不开嵌套命令、不逐段开命令。
- `Result.Changed.write` 闭包只描述“改哪里、改成什么”，不自己开命令；未来选区 / 顶层元素 / SQL Island 级替换都合并进这同一命令组，不退化成 N 个撤销步骤（spike #8 1c 实测风险）。
- headless 校准：新 fixture 的文件创建撤销组会与首个编辑命令合并，因此一个命令在 fresh fixture 上留下 1 个撤销可撤销项；两个命令留下 2 个（与 spike `UndoGranularitySpikeTest` 1b / 1c 计数口径一致）。测试以此校准断言“每命令一个撤销单位”，不断言 PSI 结构或命令内部分组。

### 3. 进度与取消：`Task.Backgroundable` + 协作式检查点

- 生产 runner 是 `BackgroundableFormatTaskRunner`：`Task.Backgroundable(project, title, canBeCanceled = true).apply { setCancelText("Cancel formatting") }.queue()`。进度条取消按钮取消任务的 `ProgressIndicator`；重活不在 EDT 上做。
- 检查点同时调 `ProgressManager.checkCanceled()` 与 `indicator.checkCanceled()`（spike #8 §4 备注：平台任务下当前指示器即任务指示器，`ProgressManager.checkCanceled()` 检查它；显式双调与探针一致）：
  1. `plan` 执行前；
  2. `plan` 返回后、写入调度前；
  3. 逐岛 / 逐段检查点留给未来岛级格式化循环：`plan` 收到的 `ProgressIndicator` 即检查点句柄，岛边界处自行检查（本票格式化器仍是整文本透传，尚无岛循环）。
- 取消路径抛 `ProcessCanceledException`，会话在会话内捕获：文档字节不变、撤销栈不增长，**不记 warn 日志**（取消是预期用户动作，不是失败）。
- 进度标题 `Formatting MyBatis Mapper XML`；取消文案 `Cancel formatting`。

### 4. 失败即原样：要么完整应用，要么原样保留

- `plan` 抛出的任何非取消 `Throwable`：会话记 `warn` 日志并吞掉；Document 不动，异常不冒泡到平台 ReformatCode 流程。
- 延迟写失败：同样记 `warn`、Document 不动。
- 形状上杜绝部分写入（spike #8 2d 反例）：**可取消进度段内不穿插任何文档写入**。写闭包只在计划后检查点通过之后、于独立 EDT 写命令内执行；计划未完成或未确认未取消时不写文档。
- 入口 `afterActionPerformed` 外层仍保留 #10 的兜底 try/catch：过滤链上的意外 Throwable 只 warn，文档不动。

### 5. 测试 seam：runner 可替换，断言只测外部行为

- `FormatTaskRunner` 是边界 seam（ADR-0004 §2 同类思路）：生产走后台可取消任务；headless 测试注入 `ImmediateFormatTaskRunner`（调用线程同步、显式指示器）或 `WorkerThreadFormatTaskRunner`（工作线程 + 可在检查点后取消），使检查点与取消在无 GUI fixture 里确定可复现。runner 实现只在 `src/test`，生产代码不引用测试 runner。
- 断言只读 Document 文本与撤销栈深（`SpikeUndoAccess`，test-only 探针，生产不使用）；不断言 PSI、命令内部分组或平台 formatter 输出。

### 6. 线程模型

| 阶段 | 线程 | 动作 | 文档访问 |
|---|---|---|---|
| 过滤链 / 快照读取 | 入口回调线程（EDT） | 动作身份、上下文、XML 快筛、Mapper 内容判定、样式快照 | 只读捕获 `document.text` |
| 阶段一 计划 | runner 线程（生产：平台后台线程池） | 纯格式化、取消检查点 | 不读活 Document |
| 阶段二 写入 | `invokeLater` 回到 EDT | 单个 `WriteCommandAction` 执行写闭包 | 命令内写 Document |

## 拒绝的替代

- **计划与写入同在一个写命令内**：写命令持有写锁期间做可取消重活，取消检查点与写锁交错，且重活阻塞 EDT；与 spike #8 §4 “计划只读、写命令单独应用”的正确形状相悖。
- **逐岛 / 逐语句各开一个写命令**：spike #8 1c 实测一次格式化留下 N 个撤销步骤，违反 issue #12 “一次撤销可回退”。
- **裸 `WriteAction` 不开命令**：spike #8 1e 实测平台直接拒绝；无可撤销动作记录。
- **计划阶段穿插写文档以提前落盘**：spike #8 2d 实测取消后部分写入 + 残留撤销步骤；本票在形状上禁止。
- **同步阻塞可取消进度（`runProcessWithProgressSynchronously`）**：在 EDT 上阻塞并模态化，与 spec “大文件不冻结 UI、可取消”的方向冲突；骨架把计划放到后台 runner，同步可取消进度留给后续按 UI 阻塞预算选型。
- **把 `ProgressIndicator` / Project 传进纯 `MapperXmlFormatter` seam**：破坏 ADR-0004 的 IDE-free 纯函数；检查点句柄只存在于边界会话层。

## 后果与未验证

已在本机 headless IC 2026.2.6、JDK 25 验证（合并 `integration/mybatis-sql-formatter` 后 `gw build`，BUILD SUCCESSFUL，104 用例 0 失败 / 0 错误 / 0 跳过）：

- 成功路径：文档被改写；fresh fixture 单命令留 1 个撤销可撤销项；两个格式化命令留 2 个（spike 1b / 1c 校准口径）。
- 原样路径：`Result.Unchanged`（及入口侧 formatter 返回原文）不产生命令、撤销栈深不变、文档不变。
- 取消路径：计划前取消计划不运行；计划中取消在下一检查点抛 PCE；计划后写入前取消被后置检查点拒绝；三种情形文档逐字符不变、撤销栈不增长。
- 异常路径：`plan` / formatter 抛异常不逃出会话与入口；文档不变、撤销栈不增长。
- 大文件冒烟：>1000 行 fixture 经事务完成并应用，宽松上限 10 秒内；不设紧性能断言。
- 既有 #10 行为保持：非 ReformatCode 动作、非编辑器上下文、非 XML、非 Mapper 内容零调用；相同不写；失败无副作用。

未验证（明确不写成已验证）：

- **真实后台任务路径**：测试注入同步 / 工作线程 runner；`Task.Backgroundable.queue()` 在后台线程池上的读写锁、指示器生命周期与进度条交互未在 headless 复核（spike #8 §9 同类未验证项）。
- **原始 Document 替换的撤销恢复**：headless `UndoManagerImpl` 对未走平台 formatter / PSI 管线的直接文档写，撤销时可能抛 “files affected by this action have been already changed”（spike #8 §3 同一夹具限制；探针 1b/1c/1d 同现）。撤销**步数与分组**由栈深断言证实；撤销**恢复原文**在 headless 只在平台 ReformatCode 动作路径上被 spike 1a 证实。生产写路径最终应走平台命令 / 格式化管线（两层排版 ticket），真机撤销 / 重做待人工清单复验。
- **逐岛检查点**：会话暴露指示器与检查点位置；岛边界检查点随岛级格式化循环落地，本票未接岛循环。
- **选区路径**：会话已接受区域替换闭包，但选区 TextRange 解析与区域写闭包归 #13；本票只验证闭包形状可共用同一命令。
- SQL Layer（临时 `.sql` 文档、SQL formatter、方言）行为与成本：本机无 Database 插件，未测量；分段阈值待 SQL spike。
- 真实 IDE（Ultimate、装 MBC 3.7.3）下命令撤销 / 重做、取消按钮、动作派发顺序：未验证。
