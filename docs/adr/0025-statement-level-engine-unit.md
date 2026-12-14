# 0025 引擎单位从「岛」改为「语句」：边界哨兵组装与逐岛回填（issue #55）

Issue: #55（parent #49，0.1.0 真实使用暴露的派生表压平补票）
Status: Accepted
日期：2026-12-14 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/fix55` ｜ 分支：`fix/subquery-indent`（基线 `1663d4b`）
上游：[ADR-0016](0016-dynamic-statement-islands.md)（岛边界与 `<include>` 不展开）、[ADR-0023](0023-xml-authoritative-layout-and-layer-reversal.md)（XML 权威布局、层序反转、不按标签名分类）、[ADR-0006](0006-token-anchored-backfill.md)（token 锚定回填）、[ADR-0015](0015-placeholder-preservation.md)（占位符守恒）、[ADR-0011](0011-sql-settings-dialect.md)（SQL 样式与方言快照）

## 背景与约束

ADR-0016 把「岛」定为 SQL Layer 的**引擎调用单位**：每个非空 text node 是一个岛，逐岛喂平台 SQL formatter。这个决策在「岛本身就是一个完整语句」时正确，但结构性切分会让一条语句变成多个 island：

- `<select id="x">select <include refid="cols"/> from t a left join ( ... ) o on ...</select>`：`select` 与 `from ...` 是两个岛，后者**以 `from` 开头**；
- `<select ...>SELECT a <where><if test="...">AND b = #{b}</if></where></select>`：`and ...` 岛以连接词开头。

平台 SQL formatter 排版的对象是**语句**。对一个语句片段，它返回**逐字节相同的文本**（ADR-0025 证据：`docs/research/issue-55-derived-table-indent.md` §3.2，detached 临时文档与项目内真实 `.sql` 文件**两条路径都 no-op**）。插件的回填契约把「formatter 输出 == 引擎输入」判为保留原文，于是：

- 每个派生表（`left join ( select ... ) ext`）整块保持源码布局 → 被压平、没有相对缩进；
- 单行派生表不被拆行；
- 源码里的 `left  join` 双空格、行尾 `= ` 断行被原样留下。

用户的反证是决定性的：同一段 SQL 粘到独立 `.sql` 文件里 Reformat 是正常的——差别在**输入是完整语句还是片段**，与方言、CodeStyleSettings、detached 文档无关（同一文本两条路径输出逐字符相同）。

约束：一次格式化仍是一个编辑事务、一个撤销单位、后台可取消（ADR-0008 / ADR-0018）；token 来自源码、空白来自 formatter（ADR-0006）；占位符、OGNL 与标签字节守恒（ADR-0015 / ADR-0022）；SQL Layer 不按标签名分类（ADR-0023 §2）。

## 决策

### 1. 引擎单位是语句，不是岛

SQL Layer 先把同一语句元素的岛按**语句边界**分组，每组作为一个引擎输入；格式化结果再切回各岛，每岛仍跑自己的回填与占位符还原。

- 语句边界判定是 **token 形**的：岛（去左侧空白后）以 `select|insert|update|delete|merge|with` 开头即开新语句（`SqlIslandReformer.startsStatement`）。不看标签名——`<selectKey>` 的 text 与外层 `<insert>` 的 text 结构上同属一个语句元素，只看结构会把两条语句拼成一段（实测会把 `INSERT` / `INTO ...` 拆开）。
- 因此“一个语句元素 == 一个语句”不成立：`<selectKey>` 让一个元素里出现两条语句，组划分必须发生在语句层。

### 2. 多岛语句用边界哨兵组装成一段完整语句

- 岛之间插入 `__MSFSTMTBOUND_<i>__`（`i` 从 1 起），`assemble` 用换行包裹哨兵，拼成一段**以语句关键字开头、结构完整**的文本喂引擎一次。
- **哨兵必须是标识符形，不能是注释形**：注释形 `/*__MSFSTMTBOUND_n__*/` 会让 `name =   #{name}` 的双空格不再被收敛（实测），标识符形才让 formatter 把它当成一个普通 token 参与排版。代价是理论上可能与真实 SQL 撞名——因此进入组装前先做 `BOUNDARY_PREFIX` 碰撞检查，撞上就降级（§4）。
- 组装文本仍走完整的前置管线：`normalizeIslandForEngine`（去本岛公共缩进）→ `PlaceholderGuard.mask`（`#{}` / `${}`）→ `EntityGuard.decode`（可解码运算符实体）。遮罩与实体拼写表仍**按岛**持有。

### 3. 回填仍按岛、按 token

- 组装结果按哨兵切回各岛（`splitAssembled`：任一哨兵缺失、重复或乱序即整体失败），每个切片只含该岛自己的 token。
- 每岛仍调用 `TokenAnchoredBackfill.backfill(engineText_i, parsed_i, formattedSlice_i, SQL_WORD_CASE, spellings_i)`，再 `PlaceholderGuard.restore` 还原占位符原文。所以“token 来自源码、空白来自 formatter”和“失败按岛隔离”都没有变。
- 保留历史优化：切片与引擎输入逐字符相同 → 直接返回该岛原文（未被 formatter 改动的岛不重排）。
- 二级转义岛（`EntityGuard.GuardedIsland.preserveVerbatim`）不参与组装：这类文本的平台 token 切分本身不稳定（ADR-0024 §2），组装会把它拖进同一段语句的整体重排。

### 4. 降级与失败

| 情形 | 行为 |
|---|---|
| 单岛语句 | `SINGLE`：历史逐岛路径，字节不变 |
| 多岛语句，全部可组装 | `ASSEMBLED`：一次引擎调用，按哨兵切回 |
| 语句内含二级转义岛，或文本里已出现哨兵形 | `INDEPENDENT`：退回逐岛历史路径（可能仍是片段 no-op，但不引入新风险） |
| 任一岛 normalize 为空、Entity Guard 抛异常 | `FAILED`：该语句所有岛返回 `null`，报 `ENTITY_GUARD_FAILED` / 对应类别 |
| 引擎 `Unavailable` | 该语句所有岛返回 `null`，按 `categoryFor(reason)` 上报 |
| 哨兵未在格式化结果中存活 | `SQL_PARSE_FAILED` + 整语句保留原文（不做部分切分） |

### 5. 分块与取消

- 引擎输入按 `ENGINE_BATCH_SIZE = 8`（语句数）分块；`BatchedSqlIslandEngine` 走 `formatBatch`，其余引擎逐条 `formatIsland`。
- `checkpoint()` 在每块前触发一次，并在每条语句合并回填前再触发一次——语句级单位让 checkpoint 变粗，取消语义靠这两处保住（ADR-0018 的可取消契约不变）。

## 替代方案

- **继续逐岛喂引擎，靠“片段补全”伪造语句头**（在片段前拼 `select 1 from ...` 之类）：会把不属于源码的 token 带进 token 锚定回填，锚定失败后只能整岛保留，收益不确定；且伪造语句头会改变 formatter 的子句识别。否决。
- **用注释形哨兵**（`/*...*/`）：不改变 token 流、更“透明”，但实测会让 `name =   #{name}` 的双空格不被收敛，等于把一处压平换成另一处脏输出。否决。
- **按“一个语句元素 = 一个语句”组装**：`<selectKey>` 场景把两条语句拼成一段，`INSERT` / `INTO ...` 被拆行。否决。
- **整文件拼成一条语句喂引擎**：跨 `</select>` / `<if>` 边界的多语句会互相影响，且与选区（Regions）路径的“只排 scope 内岛”冲突。否决。
- **不做（接受压平）**：用户已在真实 988 行 Oracle Mapper 上判定不可接受。否决。

## 代价与风险

- **一次引擎调用的文本变长**：从“一个岛”变成“整条语句”，`SQL_REFORMAT` 成本上升；未做性能基线对比（本票只修正确性）。分块粒度仍是 8 条语句，取消粒度相应变粗。
- **组装依赖 formatter 不动哨兵**：哨兵是普通标识符，可能被折行或与相邻 token 合并。切分按 `indexOf` 找哨兵、找不到即整语句保留，因此失败是 fail-safe 而非写坏；但理论上“哨兵被折到行尾再拼接”会产出略奇怪的空白——已由 `dynamic-*` 全量 golden（24 例）与新增派生表用例覆盖。
- **`INDEPENDENT` 降级仍是片段 no-op**：含二级转义岛的长语句仍可能被压平。这是有意的保守：那一类文本的平台切分本身不稳定（ADR-0024 §2），宁可保留源码布局。
- **平台换行策略不等于用户直觉**：formatter 保留源码已有换行，只按 margin 折行；源码里一行的 `left join (select ...` 不会被改成 `left join (` + 换行。因此“`(` 后必须换行”不应当作验收标准，相对缩进才是。

## 不变量影响

- 一次格式化一个撤销单位、后台可取消、非 Mapper XML 零副作用、`#{}` / `${}` 与 OGNL 属性值逐字符保留、`<include>` 不展开、CDATA 原样：不变。
- token 锚定回填的单位仍是岛；`formatted == engineText` 仍返回原文；失败仍按岛隔离（`ASSEMBLED` 下切分失败按整语句隔离）。
- 岛边界仍由 XML 结构决定（ADR-0016 / ADR-0023 不变）；本 ADR 只改“多少个岛合成一次引擎调用”。

## 测试指向

- `dynamic/DynamicStatementPlatformTest`：`CASES` 新增 `dynamic-include-derived-table`（`<include/>` 之后的派生表），断言真实链路 golden、三遍幂等、token/属性守恒、边界标签字节守恒。
- `combination/XmlFirstSegmentFormattingTest`、`sql/PlaceholderPreservationTest`、`progress/FormatProgressPureTest`：记录型测试改用 `SqlIslandReformer.splitStatementInput` 观察岛，保留“按文档序、无标签/OGNL 泄漏、岛首行不落基列”的原意。
- `progress/FormatProgressCancelPlatformTest`：语句级 checkpoint 后仍可取消。
- 证据与三段 dump：`docs/research/issue-55-derived-table-indent.md`。

## 未验证 / 留给后续

- 语句级组装的性能影响（`SQL_REFORMAT` wall time）未测；如需，按 `docs/research/progress-cancel-perf.md` 的口径补 A/B。
- 带方言映射（Oracle）的 fixture 工程里 `CONNECT BY` 等 Oracle 专属续行策略的回归：本问题的判定与方言无关，但方言专属排版未覆盖。
- `INDEPENDENT` 降级路径（二级转义岛 + 多岛语句）没有专门的 golden，只有既有 `entities` 套件覆盖单岛情形。

## 相关位置

- 实现：`sql/SqlIslandReformer.kt`（`reformStatements` / `planStatement` / `assemble` / `splitAssembled` / `backfillInto` / `startsStatement` / `splitStatementInput`）、`sql/PureSqlStatementFormatter.kt`（`statementGroups` / `reformSegments`）。
- 研究：`docs/research/issue-55-derived-table-indent.md`。
- 回归：`src/test/testData/golden/dynamic-include-derived-table/`。