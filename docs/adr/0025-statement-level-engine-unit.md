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

- 一次格式化一个撤销单位、后台可取消、非 Mapper XML 零副作用、`#{}` / `${}` 与 OGNL 属性值逐字符保留、`<include>` 不展开、CDATA 原样：不变。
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