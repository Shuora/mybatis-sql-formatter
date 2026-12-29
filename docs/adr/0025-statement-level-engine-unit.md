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
- **哨兵默认是标识符形，但标识符形会毒化 formatter 的解析**（issue #57 修订）：注释形 `/*__MSFSTMTBOUND_n__*/` 会让 `name =   #{name}` 的双空格不再被收敛（实测），所以默认仍是标识符形。但标识符落在“需要表达式”的位置（`and h.scr_code in` + `<foreach/>` 提供的 `(`、`… =` + 占位符）本身就是**硬语法错误**，一条长语句因此会被平台 formatter 判为不可解析，**只排一半、剩下一大段原样返回**——真实 1038 行 mapper 的 `<where>` 之后整段（`group by … ) i`、`on …`、5 个 `left join`）就是这样保持源码布局的。修订后的策略（§6）是：默认标识符形；只有当“带结构的岛（>1 行且含 `(`）回来时一点排版都没变”才判定该语句丢失解析，改用注释形重排同一组岛。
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
| 语句被判为“丢失解析”（§6） | 用注释形哨兵对同一组岛重排一次；仍切不开则退回标识符形结果 |

### 5. 分块与取消

- 引擎输入按 `ENGINE_BATCH_SIZE = 8`（语句数）分块；`BatchedSqlIslandEngine` 走 `formatBatch`，其余引擎逐条 `formatIsland`。
- `checkpoint()` 在每块前触发一次，并在每条语句合并回填前再触发一次——语句级单位让 checkpoint 变粗，取消语义靠这两处保住（ADR-0018 的可取消契约不变）。

## 6. 修订（issue #57，0.3.0）

三个洞都在“语句级组装”这件事的边界上，一起补：

**6.1 开口标签扫描不认引号，尾段从未真正进入引擎**

切分岛、找语句开口、深度匹配闭合都用了 `[^>]*>`。属性值里的裸 `>`（`<if test="bsflagList != null and bsflagList.length > 0">`，真实文件 143/212/218/224/268/398/437/443 行）会让标签提前结束，剩余 ` 0">` 被当成 SQL 文本切进岛，装配出的语句不再可解析 —— 平台 formatter 从该点起整段放弃排版。新增 `xml/XmlTagScan.kt`（引号感知扫描：`"`/`'` 都定界，只有引号外的 `>` 结束标签），三处调用改用它，两个正则删除。这是本票的**主因**。

**6.2 标识符哨兵毒化解析 → 退化为注释形哨兵**

即使标签扫描修好，尾段仍平：岛边界落在“需要表达式”的位置时，标识符哨兵本身是硬语法错误。同一段文本用不同哨兵实测（`ext` 派生表体的相对缩进）：

| 哨兵 | 相对缩进 |
|---|---|
| 标识符 `__MSFSTMTBOUND_n__` | **0（平）** |
| 块注释 `/*__MSFB_n__*/` | **+11** |
| 行注释 `-- __MSFB_n__` | +11 |
| 空注释 `/**/` | +11 |
| 无哨兵 | +11 |

因此：默认标识符形（对短片段收敛空白更好，`dynamic-foreach-open-close` 锁定）；当且仅当该语句“整体有变化、但某个带结构的岛（>1 行且含 `(`）回来时一点排版都没变”时，判定 formatter 丢了这条语句，用注释形对同一组岛**再排一次**并采用其结果。已排好的文件（引擎输出 == 组装输入）第一步就返回，不会触发重排；短岛（单行或无括号）不触发。
重排**只做一轮**：真实文件 160–181 那段里有 5 个 join，逃逸轮把排版机会花在前 4 个上，第 5 个
（`left join (select oomc…` / `) q on …`）仍然平 —— 已在 `issue-57-tag-scan.md` §5 记为残留。
多轮重排（每轮以上一轮的回填结果重新组装）会再翻一倍引擎调用，本票未做。

**6.3 平台 formatter 的排版不是不动点 → 交付入口收敛**

本票在真实文件上测到：select 列表撞 margin 时，`as` 的对齐列第二遍移动 6 个字符、第三遍才稳定（`ord568-p1.xml` vs `p2`）。契约要求“已排好文本幂等”，所以 `MapperXmlFormatter.convergeToFixedPoint`（由 `ReformatCodeEntryListener` 打开）在“还在动就再排一遍”上循环，上限 3 遍；干净文件仍只跑一遍。默认关闭，语言层 seam 与记录型 fake 保持单遍语义（它们观察的是“一岛一次引擎调用”，收敛会把计数翻倍）——收敛是**交付入口**的属性。

打开它的地方只有两处：生产入口 `ReformatCodeEntryListener`，以及两个“描述用户实际所见”的平台
测试（`DynamicStatementPlatformTest`、`IdempotencyPlatformTest` 的 `chainedFormatter()`）。后者原本
走单遍链路，会让 golden 录到“单遍输出”（`h.mkt_code  =`）而交付给用户的是收敛输出
（`h.mkt_code =`），二者不一致；改成与生产同参后，golden 与三遍幂等断言描述的是同一个配置。

## 替代方案

- **继续逐岛喂引擎，靠“片段补全”伪造语句头**（在片段前拼 `select 1 from ...` 之类）：会把不属于源码的 token 带进 token 锚定回填，锚定失败后只能整岛保留，收益不确定；且伪造语句头会改变 formatter 的子句识别。否决。
- **用注释形哨兵**（`/*...*/`）作为唯一形态：不改变 token 流、更“透明”，但实测会让 `name =   #{name}` 的双空格不被收敛，等于把一处压平换成另一处脏输出。改为 #57 的**逃逸形态**（§6），不进默认路径。否决它作默认。
- **按“一个语句元素 = 一个语句”组装**：`<selectKey>` 场景把两条语句拼成一段，`INSERT` / `INTO ...` 被拆行。否决。
- **整文件拼成一条语句喂引擎**：跨 `</select>` / `<if>` 边界的多语句会互相影响，且与选区（Regions）路径的“只排 scope 内岛”冲突。否决。
- **不做（接受压平）**：用户已在真实 988 行 Oracle Mapper 上判定不可接受。否决。

## 代价与风险

- **一次引擎调用的文本变长**：从“一个岛”变成“整条语句”，`SQL_REFORMAT` 成本上升；未做性能基线对比（本票只修正确性）。分块粒度仍是 8 条语句，取消粒度相应变粗。
- **组装依赖 formatter 不动哨兵**：哨兵是普通标识符，可能被折行或与相邻 token 合并。切分按 `indexOf` 找哨兵、找不到即整语句保留，因此失败是 fail-safe 而非写坏；但理论上“哨兵被折到行尾再拼接”会产出略奇怪的空白——已由 `dynamic-*` 全量 golden（24 例）与新增派生表用例覆盖。
- **`INDEPENDENT` 降级仍是片段 no-op**：含二级转义岛的长语句仍可能被压平。这是有意的保守：那一类文本的平台切分本身不稳定（ADR-0024 §2），宁可保留源码布局。
- **平台换行策略不等于用户直觉**：formatter 保留源码已有换行，只按 margin 折行；源码里一行的 `left join (select ...` 不会被改成 `left join (` + 换行。因此“`(` 后必须换行”不应当作验收标准，相对缩进才是。

## 不变量影响

- 一次格式化一个撤销单位、后台可取消、非 Mapper XML 零副作用、`#{}` / `${}` 与 OGNL 属性值逐字符保留、`<include>` 不展开（0.6.0 起仅对通过展开准入的独占行 `<include>` 放开，见 [ADR-0026](0026-include-expansion-and-collapse.md)）、CDATA 原样：不变。
- token 锚定回填的单位仍是岛；`formatted == engineText` 仍返回原文；失败仍按岛隔离（`ASSEMBLED` 下切分失败按整语句隔离）。
- 岛边界仍由 XML 结构决定（ADR-0016 / ADR-0023 不变）；本 ADR 只改“多少个岛合成一次引擎调用”。

## 测试指向

- `dynamic/DynamicStatementPlatformTest`：`CASES` 新增 `dynamic-include-derived-table`（`<include/>` 之后的派生表）与 `dynamic-where-tail-derived-table`（#57：`<where>` 之后的 `group by … ) i` + `on …` + 5 个 `left join`，含属性带裸 `>` 的 `<if>` 与 `<foreach open="(">`），断言真实链路 golden、三遍幂等、token/属性守恒、边界标签字节守恒。
- `dynamic/TailDerivedTableRegressionTest`（#57）：同一 fixture 的结构断言——派生表体相对缩进、`left join (` 各自成行且不粘在上一行 `) ext` 之后、`) i` 后的 `on` 续行深于 `group by`、二三遍字节稳定。
- `xml/XmlTagScanTest`（#57）：引号感知扫描的单元锁（裸 `>`、` 0">` 残片不成标签、自闭合、语句标签过滤、深度匹配）。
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

## 7. 修订（issue #58，0.4.0）：语句级排版归一化

Issue: #58（parent #49，0.3.0 被真实 mapper 第二次否定的补票）
Status: Accepted
日期：2026-12-15 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/fix58` ｜ 分支：`fix/subquery-columns`（基线 `8dd86b0` = 0.3.0 合并点）
本节只增补，不改写 §1–§6 的既有结论。

### 7.1 前提被证伪：把语句喂饱并不能让它排好

§2 / §6 的前提是“语句完整 → 平台 formatter 就会排”。真实 `selectOrdQueryDao` 上这个前提不成立：`signature` 是**语句**级别的，平台 formatter 会在**语句中途**放弃，且放弃点随输入文本漂移（证据见 `docs/research/issue-58-statement-layout.md` §2：同一语句同一代码，两遍 dump 的 `left join` 列分别是 6/4/4/4/4 与 14/14/14/6/10）。

因此“补标点把引擎喂饱”是无限追尾：`<foreach open="(" close=")">` 的括号合成进去（实验 `in-parens`）确实让 5 个尾段 join 落到同列 31，但**折行与 `max(` 全丢**——只是换成另一种降级形态。

### 7.2 决策：空白由 SQL 层在语句层归一化

> **状态（0.5.0 起，见 §8）：** 从本节到 §7.10 把 FROM/JOIN 网格与 Boundary Tag 网格对齐当作**主路径**的条款已作废；它们只在整句平台排版不可用或被拒绝时作为**兜底路径**保留（`OWN_RULE_FALLBACK`），主路径改由平台 SQL formatter 对整句排版、插件只做标签焊接（spec #64）。

新增 `sql/StatementLayoutNormalizer`。输入是**一条语句**的各岛文本（引擎已给出换行）+ 该语句唯一的 Base Column + 缩进单位 + margin；输出是同一批 token、重新排布的**前导空白**。它不碰 token、不碰标签、不做 XML 决策（ADR-0023 §2 不变）。

- **为什么是空白**：token 来自源码（ADR-0006）、换行已由引擎给出，唯一还在“参差”的自由度就是每行前导空格。把它做成纯函数即可断言、可幂等。
- **为什么在语句层**：网格是语句范围的（`from` 的层级、`on` 的归属都要跨岛看），逐岛做必然漂移——这正是 0.3.0 的 23/14/18。
- **锚点**：`from` 行取它所在括号层级的 body 列（语句自身层级 = `base + 1 unit`）；join 行取**同层 `from` 的列**；`on` 行 = 该列 + 1 unit；派生表体 = 其 `left join (` 行 + 1 unit；`)` 行回到开括号那一行的列。
- **折行**：超过 `margin` 的 join 行，在 `(select …` 的 `(` 后断开；join 行内联的 `on …` 先拆成独立行（否则“所有顶层 `on` 同列”不成立）。
- **函数空格**：`max (` → `max(`（字符串字面量内不动，关键字后跟 `(` 不动）。
- **不动的地方**：第一条 `from` 之前的行（select 列表的既有布局）、谓词岛的首行（`and …` / `or …` 的缩进属于 `<where>` / `<if>` 标签，ADR-0023 §3）。

### 7.3 margin 成为 snapshot 字段

`SqlCodeStyle` 增 `margin: Int = DEFAULT_MARGIN (120)`，由 `DefaultCodeStyleSnapshotProvider` 在边界读 `CodeStyleSettings.getRightMargin(null)`（读不到即回落到 120），经 `SqlSettingsSnapshotMapper.map(..., marginRaw)` 映射。纯 formatter 仍然不读 `CodeStyleSettings`（ADR-0011 的边界约定不变）。缩进单位沿用 XML snapshot 的 `indentSize` / `useTab`：网格是文档的缩进，不引入第二套。

### 7.4 与 §6（A）和 §6 的 C 的关系

- **A（按岛多轮逃逸）保留**：它负责让引擎**产出换行**（语句被压扁时重排剩余岛）；归一化只负责列。两者职责不重叠，A 不冗余。
- **C（合成容器标点）保留为可选增强**：归一化不依赖它出效果（`where-tail-join-grid` 的 golden 在 C 打开时生成，列号断言与 C 无关）。
- **B（统一原点）是归一化的前置**：`statementBases` 仍在 `reformSegments` 之前算好，Base Column 既给 shift 又给归一化。
- 一处必须成对修改：`rebuildBody` 不再对已归一化的岛再跑 `normalizeIslandForEngine`。归一化输出是**相对 Base Column** 的，二次去缩进会把整块网格左移一个“岛内最小列”（实测 16 → 8）。

### 7.5 代价与风险

- **归一化会改写用户手写的空白**：join 内联的 `on` 会被拆行（每行 +1 行），单行派生表按 margin 折行。这是本票要的效果，但它确实越过“只重排 formatter 已排的部分”。
- **深度来自括号计数**，标签提供的括号（`<foreach open="(">`）参与计数；一旦某处括号在 XML 边界上不配平，整块会整体偏移一个 unit。当前 golden 与真实 mapper 都未出现，属可观测但未封堵的边界。
- **`margin` 从通用 Code Style 读取**，不同工程可能给出很小的值，导致大量折行；折行只作用于 join 行，不会扩散到 select 列表。

### 7.6 不变量影响

- token、占位符、OGNL 属性值、标签字节、`<include>` 不展开：不变（归一化只产出空白）。
- 一次格式化一个撤销单位、后台可取消、非 Mapper XML 零副作用：不变。
- 幂等：归一化按构造幂等，实测真实 mapper 连续 4 遍 byte-identical（`docs/research/issue-58-statement-layout.md` §5）。
- 新增一条：**同一语句的 FROM/JOIN 区必须落在同一列网格**，由 `dynamic/WhereTailJoinGridTest` 断言。

### 7.7 测试指向

- `sql/StatementLayoutNormalizerTest`：纯单元，7 例（join 列、`on` 列、派生体 +1 与 `)` 回落、按 margin 折行、`max (` 收敛、幂等、无 `from` 不动）。
- `dynamic/WhereTailJoinGridTest`：真实链路，列号清单断言（join 同列、`on` 同列且 = join + unit、三个派生体 = join + unit、`max (` 计数 0）+ 4 遍字节稳定。
- golden `where-tail-join-grid`（platform-only）：`<where>` 之后 `group by … ) i on …` + 6 个 join（普通 / 单行派生 / 多行派生 / 末尾派生）+ `<foreach open="(">`；`DynamicStatementPlatformTest.CASES` 已登记。
- `dynamic-where-tail-derived-table` 的 `expected.xml` 按新网格重新生成。
### 7.8 收口（实现细节与全量结果，实测补记）

以下三点是 §7.2 的规则在收口时被迫补充的边界条件，都是实测逼出来的，不是设计偏好：

1. **作用范围只到含 join 的语句。** 把单表语句的 `from` / `where` 也下移一层不会带来任何网格（没有 join 就没有需要对齐的列），却会与 XML 层两遍互搏：XML 层下一遍把语句首行并到开标签上，网格原点随之改变，`f(f(x)) == f(x)` 立即失效（`entry/MapperCoexistencePlatformTest`、`idempotency/IdempotencyPlatformTest` 的实测）。单表语句因此只跑“函数名与 `(` 去空格”这一条与列无关的规则。
2. **表引用不吃函数空格这条规则。** `INSERT INTO users (a, b)`、`from t (…)` 的空格是语句语法，不是函数调用；`tighten` 对“前文以 `from|join|into|update|table|merge|using` 结尾”的 `名字 (` 不做收敛（`combination/WholeFileCombinationPlatformTest` 的实测）。
3. **`on` 列取“该 `on` 所属 join 列表”的列 + 1 unit，而不是该行所在层级的 body 列。** 一行可能先关掉一个派生表再写 `on`（`) i on …`、`group by …) i on …`），此时该行仍处内层深度，用内层 body 列会把这些 `on` 排得比同列表的普通 `on` 深一个 unit。`) alias on …` 与 `group by …) alias on …` 都要拆成两行，否则“所有顶层 `on` 同列”不成立。

另外：`shiftSegment` 的网格原点改为“XML 层把该岛首行放在哪一列”（inline 岛用 `inlineBasePrefix`，独立行岛用 `max(XML 槽位, parentIndent + 单位)`，`Use tab character` 时把量到的空格列折成 tab）。§6 的 B（统一原点）仍是归一化的前置（Base Column 决定相对列），但**落列**改用 XML 槽位：首遍与次遍会互转 inline / own-line，固定原点会让两遍给出不同列。

实测（`docs/research/issue-58-statement-layout.md` §2–§4）：真实 `selectOrdQueryDao` 上 `left join` 全 16、顶层 `on` 全 20（7 处）、派生表体全 20、折行 6 处、`max (` 0 处；连跑 4 遍 md5 全等 `364a3fbcdd1d329de6792784d67af311`（80,495 字节）。全量（80 suites）：IC 425/425 绿；IU 423/425，两红为 #54 既有基线（`UndoGranularitySpikeTest::testPlatformReformatCode_oneUndoStep_restoresOriginal`、`TempXmlFragmentFormatTest::testNestedDynamicTagsMatchRealMapperWithDoctype`），在 `8dd86b0` 上同样红。

### 7.9 修订：0.4.1（issue #55）——网格改读 `Code Style | SQL`，`from` 不再下推

0.4.0 的网格有三处与用户实际配置不符。以下三条**取代** §7.2 / §7.3 的对应条款，其余（空白归一化、语句层、只对含 join 的语句生效、函数空格、不动 select 列表与谓词首行）不变。

1. **缩进单位改读 SQL，取代 §7.3 末句。** 单位取 `Code Style | SQL` 的 `IndentOptions.INDENT_SIZE`：边界在 `DefaultCodeStyleSnapshotProvider` 用 `Language.findLanguageByID("SQL")` + `getCommonSettings(language).indentOptions` 读，经 `SqlSettingsSnapshotMapper.map(..., indentSizeRaw)` 落进 `SqlCodeStyle.indentSize`；`0` 是「边界没读到」的哨兵，此时才回落 XML 单位。0.4.0 只用 XML 单位：用户在 SQL 上配 2、XML 上配 4 时，整块网格被放大一倍，这正是「没读 IDE 配置」的实际后果。
2. **列关系改为 `level = base + unit × 括号深度`，取代 §7.2「锚点」第一条。** `from` 与同层 join 同列（0.4.0 的 `body = base + unit × (depth + 1)` 把 `from` 和所有 join 一起右移一级）、`on = level + unit`、`)` 回到开它的那一层。语句层因此与 `select` 同列，内层每深一级才 +1 unit。
3. **不自造换行，取代 §7.2「折行」与 §7.5 第一条风险。** 内联 `on` 不再拆成独立行、超 margin 的 join 行不再在 `(` 后折断；`margin` 字段与 `getRightMargin` 读取一并删除。理由是 0.4.0 的拆行/折行把用户「一行一个 join」的语句改成多行，且第二遍再折一次会破坏幂等；引擎排成什么样，网格只负责把它们挪到该在的列。

配套：`sql/StatementLayoutNormalizerTest` 重写为 9 例（join 与 `from` 同列、`on` = +1 unit、派生体 +1 与 `)` 回落、二级派生表逐级 +1、内联 `on` 保留、长 join 行不折、函数空格、幂等、无 join 不动）；新增 `entry/SqlIndentUnitPlatformTest`（把 SQL 单位设成 2，断言 `on` / 派生体 = `from` + 2，且快照里带得动这个值）；三份 SQL-layer golden（`dynamic-include-derived-table`、`dynamic-where-tail-derived-table`、`where-tail-join-grid`）按新列关系重新生成，`sql/SqlEqualShiftTest` 的列断言同步。

全量：IC 全绿；IU 431 例中只剩 #54 既有两红（同 §7.8 末段）。

> 7.9 末尾记的「派生表里的 `<where>` / `<if>` 标签列不随 SQL 括号深度移动」这一处观感差异，已由 §7.10（0.4.2）解决。

### 7.10 修订：0.4.2（issue #61 / #62）——Boundary Tag 的列跟随 SQL 网格

Issue: #61、#62（parent #49；spec #60「SQL 里的 XML 标签跟随 SQL 网格」）
Status: Accepted
日期：2026-12-16 ｜ 分支：`integration/mybatis-sql-formatter`
本节只增补，不改写 §1–§7.9 的既有结论（仅取代 §7.9 末段那句口径）。

§7.9 的网格把 SQL 行摆齐了，但包着 SQL 的标签仍由 XML 层按标签嵌套落列：派生表里的 `<where>` / `<if>` / `<foreach>` 停在派生表外层的 XML 深度，而它内部的 `from` / `on` / 正文已按 SQL 括号深度下沉了 1–2 级，整棵子树比它自己的 SQL 浅一级。0.4.2 把这条口径反过来：**含 join 且走了网格的语句，第一条 `from` 之后的顶层 Boundary Tag 当成 SQL 流里的一行来取列，整棵子树随它平移。**

规则（实现：`sql/BoundaryTagAligner`，纯函数，在 SQL 层对每条语句重建完 body 之后调用；grill Q1–Q8 定稿）：

1. **容器类 Boundary Tag（`where` / `set` / `trim` / `choose` / `if` / `foreach` / `when` / `otherwise`）落层列**：目标列 = 语句 Base Column + SQL 缩进单位 × 当前括号深度——和同层的 `from` / `join` 同列（issue #61）。
2. **叶子类 Boundary Tag（`include` / `bind`）落续行列**：目标列 = 上一行 SQL 文本的列；前面没有 SQL 行就不动（issue #62）。
3. **整棵子树整体平移**：差值 = 目标列 − 标签原列；标签、内部 Boundary Tag、内部注释、SQL 正文、闭合标签一起平移，子树内部的相对列不变，闭合标签自然回到开标签列。每级宽度即 `Code Style | XML` 的缩进宽度（标签之间的嵌套仍由 XML 层决定）。
4. **只作用于有网格的语句**：含 join（`StatementLayoutNormalizer.hasGrid`：出现 `\bjoin\b` 且存在以 `from` 开头的行）且标签在第一条 `from` 之后；`select` 列表里的 `<include/>` 等标签、单表语句（无 join）一律不动——否则与 XML 层两遍互搏（§7.8 第 1 条）。
5. **与 SQL 同处一行的标签不拆行**：标签行首有非空白（与 SQL 共行、或 `and x = 1` 之类续写）时不做列平移；标签独占一行而正文内联时整行随标签平移，不拆成多行。
6. **注释**：顶层 `<!-- -->`（不在 Boundary Tag 子树里的）不动；子树里的注释随子树平移。
7. **幂等**：`align` 对已对齐的 body 返回原文（delta = 0）；收敛循环里 XML 层下一遍即使把列拉回 XML 嵌套列，SQL 层再次对齐回同一列。

配套：新增纯测 `sql/BoundaryTagAlignerTest`（容器落层、叶子跟续行、子树整体平移、内联不拆、首 `from` 前不动、顶层注释不动 / 子树内注释平移、单表不动、幂等）；`StatementLayoutNormalizer` 增 `hasGrid`；`PureSqlStatementFormatter` 的 `StatementLayout` 带出 `GridAxis(baseColumn, unit)`，`reformSegments` 对每条走了网格的语句 body 调 `align`。`entry/SqlIndentUnitPlatformTest` 新增两例（SQL 单位 2 / XML 单位 4：派生 `from` = 10，`<where>` = 10、`<if>` = 14、正文 18、`</if>` = 14、`</where>` = 10；`<include>` 跟 `on` / `and` 列 = `from` + 2，后续 join 回层列）；`dynamic/WhereTailJoinGridTest` 增内层 `<where>` / `<if>` / 正文 / `<foreach>` / `</where>` 的列断言；golden `where-tail-join-grid`、`dynamic-where-tail-derived-table` 按新列重新生成（派生表内 `<where>` 8→12、`<if>` 12→16、正文 16→20，顶层 `<where>` 8 不动）。

全量：IC 全绿；IU 445 例中只剩 #54 既有两红（`UndoGranularitySpikeTest::testPlatformReformatCode_oneUndoStep_restoresOriginal`、`TempXmlFragmentFormatTest::testNestedDynamicTagsMatchRealMapperWithDoctype`）。性能门 `FormatPerformancePlatformTest` 在本机 load ≈ 18（另有多个 node 进程吃满 CPU）的那轮全量里超了 4000 ms 回归上限（同一次全量在负载正常时通过；段耗时 `SQL_REASSEMBLY` 288 ms / 6 calls，本次新增的 `BoundaryTagAligner` 随重建一起跑，不在关键路径上）。

## 8. 修订（spec #64，0.5.0）：整句交给平台 SQL formatter，插件只做标签焊接

Issue: #64（tickets #65 / #66 / #67 / #68）
Status: Accepted
日期：2026-12-21 ｜ 分支：`integration/mybatis-sql-formatter` ｜ 基线 `df0bf22`
本节取代 §7.2–§7.10 中把 FROM/JOIN 网格与 Boundary Tag 对齐当作主路径的条款；网格与对齐代码保留，仅在兜底分支运行。

### 8.1 背景：自造网格在真实语句上被再次否决

0.4.x 的 `StatementLayoutNormalizer` + `BoundaryTagAligner` 仍不是 IntelliJ 的 SQL Code Style：`selectOrdQueryDaoExt` 上派生表 `<where>` / `<if>` 列与正文不一致，`inner join` 后的子查询没按平台输出换行，`<trim>` / `<foreach>` 的括号与 `or` / `and` 覆盖词没进入排版。用户的三条原话（「换行也不对」「inner join 之后的子查询无论是 () 还是子查询语句，都要换行」「没有复刻 idea 的 code style」）在 grill 两轮（q1–q4 均确认，q3 兜底用自有规则）后收敛为：**整句送给平台 SQL formatter，插件不再决定 SQL 列。**

### 8.2 决策：整句送平台 + 标记哨兵 + 幽灵片段

新增 `sql/PlatformStatementLayout`（IDE-free 纯文本）与 `PureSqlStatementFormatter.formatWholeStatement` 主路径：

1. **整句输入**：一条 Statement Element 的 body 整句作为一个文本送进 `WholeStatementSqlEngine.formatIsland`（`TempSqlSqlIslandEngine` 实现该接口）；`<select>` / `<insert>` / `<update>` / `<delete>` / `<sql>` 以及无 join 的单表语句全部生效，不再有「含 join」门槛。平台输出决定换行与列，XML Layer 给的标签列不再参与。
2. **Boundary Tag 哨兵**：每个 Boundary Tag 替换为唯一块注释 `/*__MSFTAG_n__*/`；若原文已含同形注释，命名空间退避到 `/*__MSFTAG1_n__*/`、`/*__MSFTAG2_n__*/`……，避免与手写注释冲突。输出中哨兵必须恰好一次且顺序一致，否则整句拒绝并兜底。
3. **幽灵片段（ticket #66）**：`<where>` → `where`，`<set>` → `set`，`<trim prefix suffix>` → `prefix` / `suffix` 属性值，`<foreach open close>` → `open` / `close` 属性值；平台按真实子句排版后、焊回标签前删掉 ghost；分支标签（`if` / `choose` / `when` / `otherwise`）与叶子标签（`include` / `bind` / `selectKey`）不贡献 ghost；缺少属性不补 token。
4. **前缀覆盖回插**：`<where>` 剥离开头 `AND` / `OR`，`<trim prefixOverrides>` 剥离配置列表，平台看到合法 SQL 后把原始关键字插回第一条内容前（同列同行）；`Reinsert` 记录锚点哨兵与原始 token。
5. **标签焊接**：`weld` 校验哨兵清单后删 ghost、还原 XML 实体（`&lt;` / `&gt;` / `&amp;` 按字符来源）、还原 `#{}` / `${}` 占位符与链式实体（`&amp;&lt;`），再按平台给哨兵的列焊回标签：独立行标签落该列，嵌套容器按 `root 列 + depth × XML 缩进单位` 对齐，闭合标签对齐开标签；与 SQL 同行的哨兵保持 inline 不拆行。CDATA / XML 注释续行按源字节原样保留（sentinel 防 `applyBaseIndent` 挪动）；`<selectKey>` 作为不透明叶子随外层整句移动，焊回后再用同一整句平台路径排版其内层 SQL（避免无分号双语句送进平台）。
6. **XML Layer 布局与 SQL 源文本分离**：`composeLayoutBody` 递归对齐 source / target `SideNode` 树，取 XML Layer 标签布局与源 SQL 文本，避免 XML Layer 对单行长 SQL 的 margin 回绕污染整句排版；多行标签换行后的续行由 XML Layer 统一按目标标签布局对齐，保证首遍与后续遍收敛（fixture #68 实测）。
7. **兜底（ticket #67，`OWN_RULE_FALLBACK`）**：整句不可用或被拒绝时，仅触发语句退回 0.4.2 自有规则（§7.2–§7.10 的语句网格 + Boundary Tag 对齐，仍只处理含 join 语句）。触发条件：SQL 支持 / formatter 不可用（`Unavailable` / `ENGINE_NOT_WHOLE_STATEMENT` / `ENGINE_THREW`）、哨兵丢失 / 重复 / 乱序（`MARKER_INVENTORY`）、ghost 丢失（`GHOST_TOKEN_LOST`）、输出与送入文本逐字节相同（`OUTPUT_UNCHANGED`）、不支持的 body（`UNSUPPORTED_BODY`）。兜底只作用于该语句，同文件其他语句仍走主路径。
8. **还原失败（`RestoreFailed` → `ISLAND_PRESERVED`）**：占位符 / 实体 / 链式实体 / 前缀覆盖回插失败时保留该语句 XML slice 原样，记 `BACKFILL_MISMATCH`，**不进入**旧规则兜底。
9. **可观测**：`PureSqlStatementFormatter` 增 `statementOutcomeSink`，每条语句报告 `PLATFORM_WHOLE_STATEMENT` / `OWN_RULE_FALLBACK(reason)` / `ISLAND_PRESERVED(reason)`。
10. **兜底边界**：§7.2–§7.10 中「网格是主路径」「Boundary Tag 跟随网格」的所有条款仅作为兜底规则保留；主路径不再读 XML Layer 给出的标签列，也不再调用 `StatementLayoutNormalizer` / `BoundaryTagAligner` 决定主路径结果。

### 8.3 测试与收口

- 纯测 `sql/PlatformStatementLayoutTest`（15 例）：哨兵编码 / 唯一 / 命名空间退避、哨兵丢失重复乱序与输出未变拒绝、ghost 覆盖、缺属性、ghost 丢失、前缀覆盖剥离 / 回插 / 回插失败、嵌套列与 inline 标记、CDATA / 注释续行、占位符 / 实体 / 链式实体往返及失败、`selectKey` 叶子与未知标签拒绝、canonical base。
- 纯测 `sql/WholeStatementLayoutPathTest`（6 例）：unavailable / marker 破坏 / 输出未变三触发兜底并与旧路径逐字节比较、兄弟语句隔离、占位符还原失败保留 XML slice 不进兜底、主路径 sink。
- 平台测 `dynamic/WholeStatementPlatformTest`（8 例）：无 join 单表、派生表 `<where>/<if>/<foreach>` 列、ghost `<set>/<trim>/<foreach>`、全部 Statement Element（含 `<selectKey>`）、不可用 formatter / 哨兵破坏 / 输出未变三种兜底与旧路径比较、占位符还原失败。
- 平台测 `dynamic/SelectOrdQueryDaoExtFixturePlatformTest`：`fixtures/select-ord-query-dao-ext/input.xml` 为改动前完整 mapper XML；期望值由 XML-only 层 + 平台 SQL 直排 + 标签焊接在运行时逐轮生成至固定点，不手写金标；逐字节相等、token / 属性守恒、多遍幂等。
- 受新主路径影响的 0.4.x 网格相关 SQL-layer golden 重新生成（`where-tail-join-grid`、`dynamic-where-tail-derived-table`、`dynamic-include-derived-table`、`mbc-coexistence-basic`、`sql-fragment-column-list`、`sql-fragment-where-fallback` 等动态 / MBC / SQL fragment 共 25 份），多遍稳定断言保留；`SqlIndentUnitPlatformTest` / `WhereTailJoinGridTest` / `TailDerivedTableRegressionTest` 按平台实际列与新路径更新，旧规则列断言只保留在兜底场景。
- 文档：`GLOSSARY.md` 新增整句平台排版 / Boundary Tag 哨兵 / 幽灵片段 / 前缀覆盖回插 / 整句兜底词条，并把语句网格 / Boundary Tag 对齐标注为兜底；`docs/usage.md` 同步说明；版本 `gradle.properties` 0.5.0，`plugin.xml` 与 `build.gradle.kts` 的 change-notes 同步 0.5.0。
- 全量（0.5.0）：IC 全绿；IU 475 例中只剩 #54 既有两红（`UndoGranularitySpikeTest::testPlatformReformatCode_oneUndoStep_restoresOriginal`、`TempXmlFragmentFormatTest::testNestedDynamicTagsMatchRealMapperWithDoctype`）。