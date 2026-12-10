# 研究：进度细化、取消语义与大文件性能实测

> Issue: #30（parent #1）
> 日期：2026-12-09
> 分支：`ticket/30-progress-cancel-perf`
> worktree：`/home/shuora/.cache/msf-agent/wt/t30`

## 1. 范围与口径

本文件记录 issue #30 的现状基线、优化尝试、取消不变量证据和 2000 行规模性能边界。性能测试只在独立测试类 `FormatPerformanceBenchmarkTest` 中运行，避免把常规 suite 拖慢；取消路径覆盖在 `FormatProgressPureTest`（纯 JUnit）和 `FormatProgressCancelPlatformTest`（headless 平台 fixture）。

测量口径：

- fixture 由 `select` / `insert` / `update` / `delete` / `<sql>` 轮换组成；每 7 条语句一条含 `<if>` / `<foreach>` 的动态语句；另含 `resultMap`、`<cache>`、占位符和字面量。基准标签 `10` / `200` / `2000` 对应实际 16 / 145 / 1986 行，430 个元素、356 个顶层语句。
- 计时对象是计划阶段墙钟：SQL Layer 逐岛 detached `.sql` 排版 + 回填，以及 XML Layer detached `<root>` 排版 + 回填。真实 `Document` 写命令在计划完成后的单独写命令里，不计入这些数字。
- 当前基准为 3 次未计时预热 + 7 次重复；记录重复值、最小值、中位数、P95、最坏值；第二次格式化必须逐字节稳定。早期 #30 探针只做 1 次预热，因此当前数字与早期探针不是同一冷/热口径。
- 取消延迟从 `ProgressIndicator.cancel()` 调用到后台 worker 退出；同时记录文档是否与原始文本逐字节相等。
- 断言只锁 5 秒硬上限；1 秒是产品软目标，记录在本表，不写成脆性测试断言。

合并 #17 后，SQL body 先由 `DynamicStatementSplitter` 分类：`Rejected` 原样保留；无 `BoundaryTagPart` 的纯岛 body 进入 #30 的 8 岛 batch；含 `BoundaryTagPart` 的动态 body 交给 `DynamicStatementFormatter.formatBody`，不参与固定大小岛 batch。动态 body 中任一岛失败，整条语句保持原样。

环境：WSL2 Ubuntu，JDK 25，IntelliJ Platform Gradle 构建；Community 2026.2.6 无 Database Tools and SQL 插件，Ultimate 2026.2.6 位于 `/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6`。`gw` 用 flock 串行化构建；不要把 Gradle daemon OOM 或其他 ticket 并行构建负载误判为插件性能问题。

复现：

```bash
# Community（无 SQL 支持降级路径）
gw test --tests '*FormatPerformanceBenchmarkTest*'

# Ultimate（SQL Layer 真实 detached `.sql` 路径）
gw test -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 \
  --tests '*FormatPerformanceBenchmarkTest*'
```

观测行在 `build/test-results/test/` 中按 `MSF-PERF-BENCH`、`MSF-PERF-CANCEL`、`MSF-PERF-CANCEL-LATENCY` 检索。

## 2. 性能记录

### 2.1 Community（`sqlSupport=false`，SQL 层立即降级）

| 规模 | 实际行数 | 元素 / 顶层语句 | 口径 | 中位 ms | P95 ms | 最坏 ms | 取消延迟 ms | 幂等 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 10 | 16 | 1 / 1 | #30 开工前基线 | 14 | 16 | 16 | 0 | 是 |
| 10 | 16 | 1 / 1 | #30 后、合并 #17 前 | 11 | 16 | 16 | 1 | 是 |
| 10 | 16 | 1 / 1 | 合并 integration（#17/#18/#27）后（当前） | 10 | 16 | 16 | 1 | 是 |
| 200 | 145 | 30 / 24 | #30 开工前基线 | 29 | 33 | 33 | 0 | 是 |
| 200 | 145 | 30 / 24 | #30 后、合并 #17 前 | 25 | 33 | 33 | 0 | 是 |
| 200 | 145 | 30 / 24 | 合并 integration（#17/#18/#27）后（当前） | 26 | 33 | 33 | 0 | 是 |
| 2000 | 1986 | 430 / 356 | #30 开工前基线 | 113 | 124 | 124 | 0 | 是 |
| 2000 | 1986 | 430 / 356 | #30 后、合并 #17 前 | 108 | 122 | 122 | 0 | 是 |
| 2000 | 1986 | 430 / 356 | 合并 integration（#17/#18/#27）后（当前） | 116 | 194 | 194 | 0 | 是 |

Community 路径不创建 detached SQL PSI；当前数字与基线在毫秒噪声内，检查点、chunk 分配和进度 no-op 没有造成可测量退化。2000 行当前 P95 / 最坏 194 ms 来自一次平台调度抖动，重复值为 119 / 107 / 111 / 194 / 179 / 116 / 111 ms；中位 116 ms。

### 2.2 Ultimate（`sqlSupport=true`，真实 detached `.sql` + 平台 SQL formatter）

| 规模 | 实际行数 | 元素 / 顶层语句 | 口径 | 中位 ms | P95 ms | 最坏 ms | 取消延迟 ms | 幂等 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 10 | 16 | 1 / 1 | #30 开工前基线 | 43 | 47 | 47 | 0 | 是 |
| 10 | 16 | 1 / 1 | #30 后、合并 #17 前 | 90 | 113 | 113 | 7 | 是 |
| 10 | 16 | 1 / 1 | 合并 integration（#17/#18/#27）后（当前） | 24 | 42 | 42 | 0 | 是 |
| 200 | 145 | 30 / 24 | #30 开工前基线 | 315 | 339 | 339 | 0 | 是 |
| 200 | 145 | 30 / 24 | #30 后、合并 #17 前 | 311 | 468 | 468 | 0 | 是 |
| 200 | 145 | 30 / 24 | 合并 integration（#17/#18/#27）后（当前） | 239 | 279 | 279 | 0 | 是 |
| 2000 | 1986 | 430 / 356 | #30 开工前基线 | 2330 | 2763 | 2763 | 0 | 是 |
| 2000 | 1986 | 430 / 356 | #30 后、合并 #17 前 | 3480 | 4694 | 4694 | 0 | 是 |
| 2000 | 1986 | 430 / 356 | 合并 integration（#17/#18/#27）后（当前） | 3155 | 4177 | 4177 | 0 | 是 |

当前 Ultimate 2000 行重复值为 4177 / 3610 / 4049 / 3012 / 3155 / 3046 / 2923 ms，最小 2923 ms；20 个慢岛取消到退出延迟为 0 ms，文档不变。

口径说明：

- “#30 开工前基线”是本票开工前、基于旧 integration 测得的数字；“#30 后、合并 #17 前”是 #30 第一次实现后的代码；“合并 integration（#17/#18/#27）后（当前）”是第二次合并 `integration/mybatis-sql-formatter` 后的代码。当前代码包含 #17/#18 动态岛与容器标签格式化、#20 占位符守卫、#29 失败通知 sink 和 #27 选区替换，不能把 Ultimate 差值单独归因于 #30 的检查点或 chunk 命令。
- 当前基准把预热从 1 次改为 3 次，以排除大 fixture 上 JIT / detached PSI / 方言反射的冷启动 skew；这也使当前数字与早期 1 次预热记录不能直接作 A/B。
- #17/#18 路径现在会格式化 `<if>` / `<foreach>` / `<set>` / `<trim>` 内的 SQL 岛；旧基线把这些动态 body 当作 deferred 内容保留原样。当前 Ultimate 2000 行最坏 4177 ms，低于 5000 ms 硬上限，但高于 1000 ms 软目标。
- 200 行当前 P95 / 最坏 279 ms；中位 239 ms，最小 208 ms。

## 3. 取消不变量证据

| 路径 | 测试 | 观测 |
| --- | --- | --- |
| SQL 岛之间取消：下一个 chunk 前检查点抛 PCE | `testCancelBetweenSqlIslands_documentAndUndoUntouched` | `pce=true`；`doc.text == original`；撤销栈深度与基线相等 |
| SQL chunk detached 排版期间取消：chunk 返回后下一检查点退出 | `testCancelDuringSqlBatch_documentAndUndoUntouched` | 文档逐字节不变；撤销栈不增长；没有调度真实文档写命令 |
| XML Layer detached 排版期间取消：一次性 detached 文档丢弃 | `testCancelInsideXmlLayer_documentAndUndoUntouched` | 文档逐字节不变；撤销栈不增长 |
| 阶段名与岛比例到达任务指示器 | `testProgressPhaseAndFractionReachIndicator` | `indicator.text`、`fraction=1.0`、`text2="2 / 2"` 与 `FormatProgress` 报告一致 |
| 慢岛路径取消延迟有界 | `testCancelLatency_recordedAndBounded_documentUntouched` | 20 岛记录 `docUnchanged=true`：Community `latencyMs=2`，Ultimate `latencyMs=0`；延迟上限 1000 ms |

这些用例只断言外部行为：文档文本、撤销 / 重做栈深和指示器状态；不断言内部 PSI 或临时文档对象数量。

## 4. 优化尝试与被拒绝方案

### 4.1 共享 detached `.sql` 文档（已拒绝，未进入生产）

早期探针在 Ultimate 上对 30 个干净 SQL 岛分别测量：detached 文档创建约 10.6 ms / 岛，平台 reformat 约 21.1 ms / 岛，方言反射约 0.18 ms / 岛；把 30 条语句用 `;\n` 拼成一个 detached 文件，探针测得总量 127.7 ms（约 4.26 ms / 岛）。探针条件没有包含占位符守卫、MyBatis 片段和回填，因此这个乐观数字没有转移到端到端生产路径。

生产实现把 chunk 内岛拼成一个共享 detached `.sql`、按反射取得的 `com.intellij.sql.psi.SqlStatement` 顶层子节点位置回填后，Ultimate 2000 行实测：

| 方案 | 中位 ms | P95 ms | 最坏 ms | 备注 |
| --- | --- | --- | --- | --- |
| 开工前基线 | 2330 | 2763 | 2763 | 逐岛 detached 文档 |
| 共享 detached 文档（3 次重复） | 3675 | 4110 | 4110 | 子节点数错位时整批退回逐岛路径，共享文档解析成本被白白付出 |
| 逐岛 detached 文档 + chunk 命令（#30 最终） | 3480 | 4694 | 4694 | 保留逐岛锚定；chunk 内一个写命令，支持/方言按 chunk 解析一次（合并 #17 前记录） |

共享文档被拒绝的原因：

1. **锚定脆弱**：平台 SQL parser 对 MyBatis 占位符掩码后的 `<sql>` 片段、不完整片段和解析恢复可能合并或拆分语句；顶层子节点数与岛数不一致时，不能把第 N 个子节点文本回填给第 N 个岛。
2. **失败路径成本翻倍**：错位时只能整批退回逐岛 `format`，先付出共享文档创建 / reformat，再付出逐岛文档创建 / reformat。
3. **回填语义依赖 PSI 布局**：子节点类型和顺序属于平台插件内部布局，反射锚定比 token-anchored backfill 更脆。

### 4.2 保留的小优化

- SQL 语言支持探测和 detached 项目默认方言按 chunk 解析一次，不再逐岛反射。
- 8 个 eligible pure island 共用一个 `WriteCommandAction`，减少命令次数；真实文档写命令仍由 `FormatSession` 单独拥有，一次格式化仍是一个撤销单位。
- 闭合标签正则按固定五种标签预建，避免每次格式化动态创建正则。
- 动态 body 不进入纯岛 batch：其失败边界是整条语句，岛集合由 splitter / assembler 控制；批量命令分组不跨越这个失败边界。

### 4.3 未尝试的方向

- 跨岛复用 detached PSI、解析结果或平台 formatter 缓存：违反纯函数 seam 和无跨运行状态约束；本票不引入。
- 把平台 SQL formatter 调用拆成可中断的细粒度检查点：平台 reformat 不暴露协作式取消钩子；当前取消粒度是 chunk / 层边界。
- 进一步压缩 2000 行 Ultimate 耗时：需要先在真实 Ultimate 上隔离 detached PSI 创建、平台 reformat、占位符掩码 / 恢复和回填各自占比；当前探针只覆盖前两阶段的粗略量级。

## 5. 风险与未验证项

- 1 秒软目标在本机 Ultimate 未达到；5 秒硬上限达到，但当前最坏 4177 ms 距上限 823 ms，仍受 WSL2 调度、JIT 和平台 SQL formatter 负载影响；真实 GUI 机器、更大 fixture 或平台负载下可能越界。
- 当前 Ultimate 数字包含 #17/#18 动态岛、#20 占位符守卫、#29 sink 和 #27 选区路径；本票未把这些并行票的开销单独 A/B 出来。
- 未在装有 MyBatisCodeHelperPro 3.7.3 的真实 IDEA 2026.2 上验证取消按钮、撤销 / 重做归属和动作派发顺序。
- 未验证 CRLF 行尾、翻转 SQL 方言 / 代码样式、超大文件 PSI/VFS 内存行为，以及长稳 JIT 后的平台 SQL formatter 稳态耗时。
- 基准 fixture 是接近已排版的混合 Mapper；重度重排、超长单行 SQL、复杂嵌套动态标签不在本基准规模内。

## 6. 证据文件

- `docs/research/evidence/progress-cancel-perf-ic-before.txt`：Community #30 开工前 `MSF-PERF-*` 记录。
- `docs/research/evidence/progress-cancel-perf-ic-after.txt`：Community #30 后、合并 #17 前记录。
- `docs/research/evidence/progress-cancel-perf-iu-before.txt`：Ultimate #30 开工前记录。
- `docs/research/evidence/progress-cancel-perf-iu-after.txt`：Ultimate #30 后、合并 #17 前记录。
- `docs/research/evidence/progress-cancel-perf-iu-shared-document-rejected.txt`：共享 detached 文档方案的 Ultimate 回归记录。
- `docs/research/evidence/progress-cancel-perf-ic-post17.txt`：合并 integration（#17/#18/#27）后的 Community 当前记录。
- `docs/research/evidence/progress-cancel-perf-iu-post17.txt`：合并 integration（#17/#18/#27）后的 Ultimate 当前记录与 20 慢岛取消延迟。

## 7. #36 后测：IU 2000 行性能分解与优化候选（2026-12-10）

> 分支 `ticket/36-perf-iu-2000`，worktree `/home/shuora/.cache/msf-agent/wt/t36`，基于 integration HEAD 2631043。机器：16 核 / 9 GB，WSL2 Ubuntu，JDK 25，headless IC/IU 2026.2.6（IU build 262.13037.15）。fixture 口径同 §1：430 元素 / 356 顶层语句 / 1986 行。原始计时、分项表与探针记录见 `docs/research/evidence/perf-iu-2000-baseline-decomposition.txt`、`perf-iu-2000-isolation-probe.txt`、`perf-iu-2000-after.txt`。

### 7.1 优化前分项分解

口径：gate 测试 1 冷样本 + 2 次未计时预热 + 5 次热重复；下表分项是 6 次格式化累计值，单次 = 累计 / 6。分解在 integration HEAD 2631043 上、任何 #36 改动之前取得。

| 分项 | 职责 | 累计（6 次） | 调用次数 | 单次格式化分摊 |
| --- | --- | --- | --- | --- |
| DETECT | Mapper 识别门 | 2 ms | 6 | 0.3 ms |
| SQL_SCAN | SQL 区域收集与分类 | 6 ms | 6 | 1.0 ms |
| SQL_PSI_CREATE | 逐岛创建 detached `.sql` PsiFile | 657 ms | 3312 | 109.5 ms |
| SQL_REFORMAT | detached `.sql` 上的平台 reformat | 3571 ms | 3312 | 595.2 ms |
| SQL_DIALECT | detached 文件方言名反射 | 44 ms | 3312 | 7.3 ms |
| SQL_MASK | 占位符守卫掩码 | 3 ms | 1764 | 0.5 ms |
| SQL_BACKFILL | SQL 岛 token 锚定回填 | 21 ms | 2136 | 3.5 ms |
| SQL_REASSEMBLY | SQL 层动态 body / chunk 重组循环（外层） | 630 ms | 6 | 105.0 ms |
| DYNAMIC_BODY | `DynamicStatementFormatter.formatBody`（外层，嵌套 SQL reformat） | 626 ms | 366 | 104.3 ms |
| XML_PSI_CREATE | detached XML PsiFile 创建 | 33 ms | 6 | 5.5 ms |
| XML_REFORMAT | detached XML 片段上的平台 reformat | 10706 ms | 6 | 1784.3 ms |
| XML_HOST | XML 层 host 整体调用（XML_PSI_CREATE + XML_REFORMAT） | 10745 ms | 6 | 1790.8 ms |
| XML_BACKFILL | XML 片段 token 锚定回填 | 8 ms | 6 | 1.3 ms |

结论：

- 工单假设「每岛新建临时 `.sql` PSI 的固定开销占大头」**未被证实**：SQL_PSI_CREATE ≈ 0.20 ms/岛；SQL 平台 reformat ≈ 1.08 ms/岛。
- 最大归因段是 **SQL 层输出片段上的 XML 平台 reformat**（XML_REFORMAT ≈ 1.78 s/次格式化）；XML PSI 文件创建本身只有 ≈ 5.5 ms/次。
- 纯 Kotlin 侧的占位符掩码、SQL 回填、SQL 扫描六次累计 < 10 ms，不是热点。
- 分项之间有嵌套重叠（SQL_REASSEMBLY / DYNAMIC_BODY 内含嵌套 SQL_REFORMAT），分项之和不等于计划阶段墙钟。

### 7.2 采纳的优化

- **会话级复用 detached `.sql` PSI 文件**：`TempSqlDocumentSession` 在引擎实例生命周期内持有同一个 detached PSI 文件、缓存一次方言名。文本经该文件自己的 view document 交换（`doPostponedOperationsAndUnblockDocument` → `document.setText` → `commitDocument`）；文件失效、文本交换失败或 reformat 失败时退回新建 detached 文件，逐岛失败安全契约不变。会话对象随引擎实例消亡，**没有静态或跨运行状态**；公开静态 seam `TempSqlDocumentFormatter.format(project, sql)` 仍委托一次短会话，既有保真测试保持一文件一调用。
- 新增默认关闭的 `FormatPerfTracer` 分项计时；关闭时每次调用只多一次 volatile 读，格式化行为与可观察输出不变。

### 7.3 被否决的候选与实测

| 候选 | 实测结果 | 结论 |
| --- | --- | --- |
| 跨岛共享同一个 detached `.sql` 文档 | 上游已否决：3675 / 4110 ms，且解析语句切分锚定错位 | 不重走（ADR-0018 已记录） |
| 送入 detached XML 格式化前，把 SQL 文本叶逐 token 替换为中性占位符 | 原型未接线：XML_REFORMAT 仍 ≈1591 ms / 6 次（未掩码基线 ≈1389 ms），恢复 pass 另加 ≈139 ms / 6 次；reformat 无可见收益 | 否决；未接入 `XmlLayerFormatter`，原型仅留作代码级记录 |
| 守卫掩码 / 回填 / 扫描合并成单遍 | 跟踪器：SQL_MASK 4 ms、SQL_BACKFILL 25-26 ms、SQL_SCAN 6-8 ms（六次累计） | 非热点，否决 |
| 降低 `FormatProgress` 检查点频率 | 检查点在 chunk / 层边界；跟踪器看不到逐岛检查点成本 | 否决 |
| 复用 `CodeStyleSettings` 快照 | 按运行 / chunk 解析，不是逐岛热点；无实测收益 | 否决 |
| 逐岛 vs 逐 chunk 写命令 | MBC 关闭下 noCmd 2375-2684 ms、chunkCmd 2301-2679 ms，无差异 | 否决；保留 chunk 分组 |
| MBC 插件共存是交互成本来源 | `-PattachMbc=false` 全链路墙钟不变 | 否决为原因 |

### 7.4 前后对比（同机、同 fixture）

| 口径 | 基线（post17，#36 之前） | #36 之后 | 来源 |
| --- | --- | --- | --- |
| Benchmark 中位（3 预热 + 7 重复） | 3155 ms | 2831 ms | `progress-cancel-perf-iu-post17.txt`；`perf-iu-2000-after.txt` §3 |
| Benchmark 最坏 | 4177 ms | 3133 ms | 同上 |
| Gate 中位（2 预热 + 5 热重复，三次 after 运行） | 2992 ms（本机基线 gate 口径） | 2815 / 2938 / 2839 ms | `perf-iu-2000-after.txt` §2 |
| Gate 最坏（同上） | 3174 ms | 3039 / 3213 / 3105 ms；另有一次噪声运行 3643 ms | 同上 |
| IC 2000 行 | 中位 116 ms / 最坏 194 ms | 未回归；IC 全量构建 357 用例 0 失败 | §9.5 表；IC SQL 路径不启用会话复用 |
| 冷样本 | 8396 ms | 7618-8603 ms（冷启动不参与断言） | gate 记录 |

### 7.5 达成条件、未决项与边界

- **1 秒软目标在本机仍未达到**；5 秒硬上限在干净热运行保持（benchmark 最坏 3133 ms）。
- 未解释的平台侧成本：SQL 层输出片段上的 detached XML reformat 约 1.3-1.5 s。探针证明它与**内容**相关：同一个 detached XML 文件在原始 body 上 36-49 ms，在 after-SQL body 上 1250-1481 ms；与分块写命令、MBC 插件、XML PSI 解析无关。剩余假设：完整 SQL 语句被注入到 XML 文本叶；格式化模型的换行 / 缩进计算随 SQL token 数退化；detached SQL PSI 跨 pass 保留带来 GC 压力。
- 若后续要把 IU 2000 行压进 1 秒，需要先在真实 Ultimate 上用 JFR 或线程转储定位该 XML 平台格式化段的具体平台方法；优化不能以牺牲占位符锚定、幂等或失败安全为代价。
- 本票未验证：真实 GUI IDEA Ultimate + MBC 3.7.3 交互；CRLF、极端方言 / SQL 样式组合；超大文件 PSI/VFS 内存；长稳 JIT 后平台 SQL formatter 的稳态耗时。

相关设计决策见 `docs/adr/0018-progress-cancel-performance.md`；既有取消与撤销形状见 `docs/research/spike-undo-cancel-perf.md` 和 ADR-0008。
