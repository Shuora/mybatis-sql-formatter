# 派生表（FROM/JOIN 括号子查询）被整块压平：三段二分与语句级引擎单位（issue #55，#49 补票）

> 日期：2026-12-14
> 触发：0.1.0 在真实 988 行 Oracle Mapper 上使用时，`left join ( select ... ) ext` 这类**派生表**在插件输出里被压平——子查询体没有相对缩进，第一个单行派生表整段停在一行没被拆开；同一段 SQL 粘到独立 `.sql` 文件里用 IDE Reformat 却是换行 + 缩进的。
> 平台：IntelliJ IDEA Ultimate 2026.2.6（`/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6`，build 262，含 `plugins/DatabaseTools`）。IC 无 SQL 引擎，本问题的形态在 IC 上无法观测。
> worktree：`/home/shuora/.cache/msf-agent/wt/fix55` ｜ 分支：`fix/subquery-indent`（基线 `1663d4b`）
> 关联：ADR-0025（本问题的决策）、ADR-0016（岛边界）、ADR-0023（XML 权威布局、层序反转）、ADR-0011（SQL 设置与方言快照）、ADR-0006（token 锚定回填）

## 1. 结论（TL;DR）

| 待验证的判断 | 结论 | 证据 |
|---|---|---|
| 引擎拿到的文本是否已被 `normalizeIslandForEngine` / mask / decode 抹掉派生表内部换行 | **成立（现象的真实来源）**：被抹掉的不是换行，而是**语句上下文**——岛是语句**片段**，平台 SQL formatter 对片段整段 no-op，插件把 no-op 判为“保留原文”，于是按源码布局重建 → 压平 | §3 的 `FROM_FRAGMENT` 对照 |
| 插件 temp 文档没挂上项目方言 / CodeStyleSettings，导致 `join` 子句策略与 Oracle 不同 | **不成立**：同一段文本喂「detached temp 文档引擎」与「项目内真实 `.sql` 文件 + `CodeStyleManager.reformat`」，两者输出**逐字符相同**（两侧 `Generic SQL`）；且片段形态下**两条路径都 no-op**。方言不是本次差异的原因 | §3 的 `FULL_STATEMENT` / `FROM_FRAGMENT` 双栏对照 |
| 用户的反证（粘到 `.sql` 文件里 Reformat 正常） | **成立且是决定性的**：`.sql` 文件里是**完整语句**，插件喂的是**片段**。差别在“输入形状”，不在“设置” | 同上 |
| `left  join` 双空格与末行 `= ` 截断是否 placeholder / 分段边界造成的空白污染 | **不成立**：它们是“整岛未被重排”的同一后果，不是另一处污染源。语句级修复后 `left  join` 收敛为 `left join`，`= ` 后的续行按 formatter 相对缩进落地 | §5 修复前后 diff |
| 修法 | 把引擎单位从**岛**改为**语句**：多岛语句用标识符形边界哨兵组装成一段完整语句喂引擎一次，再按哨兵切回各岛，每岛仍走自己的 token 锚定回填与占位符还原 | ADR-0025 |

## 2. 复现（948 行 → 最小 31 行）

原始文件是 988 行 Oracle Mapper（去敏 fixture `fixtures/oracle-mapper-988`）。最小化时保留触发形状：

```xml
<select id="selectOrderDetail" resultType="map">
    select <include refid="Base_Column_List"/>     <!-- ① 边界标签把语句切成两段 -->
    from t_order a
    left join (select sno, biz_date, max(settle_status) settle_status from t_settle_record group by sno, biz_date) o on a.sno  =  o.sno and a.biz_date  =  o.biz_date   <!-- ② 单行派生表，源码里双空格 -->
    left join (                                            <!-- ③ 多行派生表，源码里子查询体与左括号同列 -->
    select sno, mod_sno, biz_date
    , max(case
    when field_name = 'usedBonddebQty' then field_code
    end) as used_bonddeb_qty
    ...
    ) ext on ext.sno = a.sno
    left  join t_bank_order r on r.ord_id = a.ord_id        <!-- ④ 双空格 -->
    left join t_quote s on r.last_add_quote_id =
    s.quote_id                                             <!-- ⑤ 行尾断在 `=` 后 -->
    where a.ord_status = 'ACTIVE'
</select>
```

- ① 是必要条件：`select` 与 `from` 被 `<include/>`（或任意边界标签）分成两个 text node，`from` 起的那个岛**以 `from`/`left join` 开头**，不是语句开头。
- 入库回归用例：`src/test/testData/golden/dynamic-include-derived-table/`（`input.xml` + `expected.xml` + `platform-only.flag`），由 `DynamicStatementPlatformTest` 的 `CASES` 列表驱动。

## 3. 三段二分（决定性实验）

`DerivedTableProbeTest` 对同一段 SQL 的**完整语句形态**与**片段形态**分别喂两条路径，dump 见 `build/reports/probe-subquery/derived.txt`（本轮探针产物，`build/` 不入库）。

### 3.1 完整语句形态

```
--- input（首行 select，语句完整）---
select a.ord_id, a.ins_sno, b.ord_status
from t_ord_main a
left join (select ins_sno, ins_date, max(sett_status) sett_status from oms_out_sett_record group by ins_sno, ins_date) o on ...
left join (
select ins_sno, ins_mod_sno, ins_date
...
```

两侧输出逐字符相同：

```
|0|  select a.ord_id, a.ins_sno, b.ord_status
|0|  from t_ord_main a
|9|  left join (select ins_sno, ins_date, max(sett_status) sett_status
|20| from oms_out_sett_record
|20| group by ins_sno, ins_date) o on a.ins_sno = o.ins_sno and a.ins_date = o.ins_date
|9|  left join (select ins_sno
|25| , ins_mod_sno
...
```

`+9` 的 `left join` 续行、`+20` 的子查询体、`+25` 的逗号列表——formatter 对完整语句给出了**换行 + 相对缩进**，且 detached temp 文档与项目内真实 `.sql` 文件**一模一样**（真实文件侧报告的方言是 `Language: GenericSQL`，因为在测试工程里没有方言映射；detached 侧方言读取路径在本探针里报 `UNAVAILABLE FORMAT_FAILED`，但**输出文本一致**，所以方言不构成差异来源）。

### 3.2 片段形态（插件实际喂的形状）

把同一段文本截成从 `left join (` 开始的中段：

```
--- detached temp-doc engine ---
|0| <<NO-OP: engine output == input>>
--- real in-project .sql file ---
|0| <dialect=Language: GenericSQL>
|0| （输出与输入逐字节相同）
```

**两条路径都整段 no-op。** 结论：平台 SQL formatter 只格式化“语句”，对语句**片段**不做任何排版——它与方言、CodeStyleSettings 无关，也与“是不是 detached 文档”无关。

### 3.3 两个岛的实际三段 dump

`dump.txt`（988 fixture，37 个 text node）逐节点给出 `RAW` / `ENGINE INPUT` / `ENGINE OUTPUT` / 最终输出。以 `innser join ( ... )` 那个节点为例：

- `RAW`：`inner join (` 在 +8，子查询体也在 +12（源码布局）。
- `ENGINE INPUT`：`normalizeIslandForEngine` 去掉本岛公共缩进后 `inner join (` 在 0、子查询体在 +4 —— **换行与相对缩进都还在**，说明 normalize 没有抹掉结构。
- `ENGINE OUTPUT`：`inner join (` 在 0、`SELECT r.ORD_ID,` 在 +4 —— 但这是**该岛单独成语句时**的形态；在插件链路里它前面还有 `where ...` 的岛，整段是片段。

因此“引擎拿到的文本已被抹掉换行/缩进”这一假设被否证：**文本没被抹掉，是引擎对片段不排版**。

## 4. 根因链

```
XML 结构切分 → select 岛 / from…岛 / where…岛
    ↓ SqlIslandReformer.reform（逐岛）
from…岛 是语句片段
    ↓ 平台 formatter 对片段 no-op
formatted == guarded.engineText
    ↓ reformOutcome / backfillInto：`if (formatted == guarded.engineText) return raw`
保留原文
    ↓ preserveXmlBoundariesWithRelativeContinuation 按源码布局重建
派生表压平、`left  join` 双空格保留、`= ` 行尾保留
```

三个“附带现象”都是同一条链的下游：不是三处 bug，是一处“整岛未重排”。

## 5. 修复与前后对照

### 5.1 设计（详见 ADR-0025）

- 引擎单位 = **语句**：`PureSqlStatementFormatter.statementGroups(...)` 把同一语句元素的岛按 `startsStatement`（`select|insert|update|delete|merge|with` 开头，token 形判断、不按标签名，符合 ADR-0023 §2）切成语句组。
- 多岛语句 **ASSEMBLED**：各岛之间插入标识符形哨兵 `__MSFSTMTBOUND_<i>__` 组装成一段完整语句，一次引擎调用；格式化后按哨兵切回各岛，每岛仍各自走 `TokenAnchoredBackfill` + `PlaceholderGuard.restore`（token 来自源码、空白来自 formatter、失败按岛隔离）。
- 单岛语句 **SINGLE**：走历史逐岛路径，字节不变。
- 二级转义岛（`preserveVerbatim`）或哨兵碰撞 → **INDEPENDENT**（逐岛历史路径）；哨兵切分失败 → `SQL_PARSE_FAILED` 且整语句保留。
- 哨兵必须是标识符形而非注释形：注释形 `/*__MSFSTMTBOUND_n__*/` 会让 `name =   #{name}` 的双空格不再被收敛（实测），改用标识符形后恢复正常。
- `<selectKey>` 的 text 与外层 `<insert>` 的岛结构上同属一个语句元素，靠 `startsStatement` 在组层切分，避免 `INSERT` / `INTO ...` 被拼成一段。

### 5.2 回归用例前后对照（`dynamic-include-derived-table`）

修复前（`build/reports/probe-subquery/old-behavior.txt`，0.1.0 代码）：

```
|8|  from t_order a
|8|  left join (select sno, biz_date, max(settle_status) settle_status from t_settle_record group by sno, biz_date) o on a.sno  =  o.sno and a.biz_date  =  o.biz_date
|8|  left join (
|8|  select sno, mod_sno, biz_date
|8|  , max(case
|8|  when field_name = 'usedBonddebQty' then field_code
|8|  end) as used_bonddeb_qty
...
|8|  left  join t_bank_order r on r.ord_id = a.ord_id
|8|  left join t_quote s on r.last_add_quote_id =
|8|  s.quote_id
```

修复后（`expected.xml`，IU 真实链路）：

```
|8 |  from t_order a
|17|  left join (select sno, biz_date, max(settle_status) settle_status
|28|  from t_settle_record
|28|  group by sno, biz_date) o on a.sno = o.sno and a.biz_date = o.biz_date
|17|  left join (select sno
|33|  , mod_sno
|33|  , biz_date
|33|  , max(case
|43|  when field_name = 'usedBonddebQty' then field_code
|16|  end) as used_bonddeb_qty
|33|  , max(CASE
...
|17|  left join t_bank_order r on r.ord_id = a.ord_id
|17|  left join t_quote s on r.last_add_quote_id =
|48|  s.quote_id
```

变化点：

1. 单行派生表被拆成 3 行，子查询体相对 `left join` 缩进（+11 / +11）。
2. 多行派生表内部恢复相对缩进（+16 / +26），不再是整块贴基列。
3. `left  join` → `left join`（双空格被 formatter 收敛）。
4. `r.last_add_quote_id =` 的续行对齐到 `=` 之后（+48），不再是基列。

`+16` 的 `end) as used_bonddeb_qty` 是**平台自己**给的相对缩进（引擎对该行输出 `|8| end) ...`，见 `assembly.txt`），不是插件算错；它在 `.sql` 文件里同样如此。

### 5.3 平台行为要点（写下来避免再次误判）

- 平台 formatter **保留源码已有的换行**：源码里 `left join (\nselect ...` 会保持换行；源码里一行的 `left join (select ...` 会被**按 margin 折行**，不会主动把 `(` 后改成换行。所以“`(` 后没换行”本身不是缺陷判定标准，相对缩进才是。
- 片段 no-op 与方言无关；IC 上 SQL 引擎缺席时整条链路本来就 pass-through（ADR-0011），无法用来验证本问题。

## 6. 回归与证据落点

| 项 | 位置 |
|---|---|
| 去敏回归 golden（输入 + 期望 + `platform-only.flag`） | `src/test/testData/golden/dynamic-include-derived-table/` |
| 平台回归 | `dynamic/DynamicStatementPlatformTest`（`CASES` 中的 `dynamic-include-derived-table`，含逐遍幂等、token/属性守恒、边界标签字节守恒） |
| 纯层契约（语句级单位的旧断言迁移） | `combination/XmlFirstSegmentFormattingTest`、`sql/PlaceholderPreservationTest`、`progress/FormatProgressPureTest`（改用 `SqlIslandReformer.splitStatementInput` 观察岛） |
| 取消粒度 | `progress/FormatProgressCancelPlatformTest`（语句级 checkpoint 恢复） |
| 探针产物 | `build/reports/probe-subquery/{dump,derived,assembly,include,old-behavior}.txt`（`build/` 不入库） |
| 决策 | `docs/adr/0025-statement-level-engine-unit.md` |

全量套件（IU，清理 `.intellijPlatform/sandbox/.../system-test` 后）：**407 tests / 2 failed**，两个红均为既有基线（`spike.UndoGranularitySpikeTest#testPlatformReformatCode_oneUndoStep_restoresOriginal`、`xml.TempXmlFragmentFormatTest#testNestedDynamicTagsMatchRealMapperWithDoctype`），用例总数与修复前一致——新增的派生表用例挂在 `DynamicStatementPlatformTest` 既有的 golden 循环里，不新增测试方法。

## 7. 未覆盖 / 已知残余

- `dynamic-set-trailing-comma` 的新 golden 里 `name = #{name},` 正确，`age = #{age},` 比它多 4 空格：IDEA 对无 `SET` 关键字的逗号列表给的续行缩进，属平台行为，仍明显优于旧的 `name` / `= #{name},` 断裂。
- 语句级组装让一次引擎调用的文本变长（整条语句），`SQL_REFORMAT` 成本随之上升；未做性能基线对比（本票只修排版正确性）。
- 项目方言为 Oracle 的真实工程未在测试工程里复现（测试工程方言是 Generic）；本问题的判定与方言无关（§3.2），但如需 Oracle 专属排版（例如 `CONNECT BY` 的续行策略）回归，需要在带方言映射的 fixture 工程里另立用例。