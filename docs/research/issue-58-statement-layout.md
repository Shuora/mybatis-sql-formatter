# 语句级排版归一化实测（issue #58 / 0.4.0）

本文件是 ADR-0025 §7 的证据附录。所有数字来自真实 mapper 的实测，不是描述性结论。

- fixture：`/home/shuora/.cache/msf-agent/cases/ord55/OrdQueryDao.xml`
  1038 行、62,864 字节、CRLF、md5 `8e7454ef168a89e7427a1fa893214a79`（去敏后的真实形状，语句 `selectOrdQueryDao`）
- 基线（0.3.0，`8dd86b0`）：`wt/fix55/build/reports/probe-subquery/ord568-after.xml`，84,978 字节，md5 `7d6d1f91fee921f1ed76321ca923e686`
- 本轮（0.4.0）：`wt/fix58/build/reports/probe-subquery/after.xml`，80,495 字节
- 列号口径：`N` = 该行第一个非空白字符的 0 基列号；`left join` / `on` / 派生表体分别按行首关键字识别（脚本 `/tmp/report58.py`）。

## 1. 诊断：引擎在语句中途放弃，且放弃点随输入漂移

同一语句、同一份代码，语句被切成 41 个岛，尾段（`group by … ) i` 到 `q on …`）全部落在 **一个岛（slice[9]）** 内，所以 0.3.0 的 23/14/18 不是“逐岛 inline base 漂移”，而是引擎在这一个岛内部输出参差。

两次 dump 的同一语句尾段（`left join` 行首列）：

| dump | 第 1 个 | 第 2 个 | 第 3 个 | 第 4 个 | 第 5 个 | `max (` |
|---|---|---|---|---|---|---|
| 006 号（旧输入） | 6 | 4 | 4 | 4 | 4 | 1 |
| 054 号（补标点后） | 前 3 个折行 | 折行 | 5 | 5 | 5 | 0（但折行全丢） |

结论：`signature` 是语句级的，平台 formatter 会在语句中途放弃，放弃点取决于它前面的文本；“补标点把引擎喂饱”只是换个降级形态。`<foreach open="(" close=")">` 的括号合成（实验 `in-parens`）让 5 个尾 join 全落 31，但折行与 `max(` 全丢。

## 2. before / after 列号清单（同一语句，全部出现位置）

`left join` 行首列：

| 版本 | 出现次数 | 列号序列 | 去重 |
|---|---|---|---|
| 0.3.0 | 6 | 23, 23, 23, 14, 18, 18 | {14, 18, 23} |
| 0.4.0 | 6 | 16, 16, 16, 16, 16, 16 | {16} |

顶层 `on` 行首列：

| 版本 | 出现次数 | 列号序列 | 去重 |
|---|---|---|---|
| 0.3.0 | 4 | 34, 33, 33, 14 | {14, 33, 34} |
| 0.4.0 | 7 | 20, 20, 20, 20, 20, 20, 20 | {20} |

派生表体行首列（`(` 后第一行 `select …`）：

| 版本 | 列号序列 | 去重 |
|---|---|---|
| 0.3.0 | 34, 34, 34, 18, 18, 18 | {18, 34} |
| 0.4.0 | 20, 20, 20, 20 | {20} |

其余计数：

| 指标 | 0.3.0 | 0.4.0 |
|---|---|---|
| 折行的 `left join (` 行数 | 6 | 6 |
| 文件内 `max (` 出现次数 | 1 | 0 |
| 输出字节 | 84,978 | 80,495 |

`on` 的出现次数从 4 变 7，是因为 0.3.0 有 3 处 `on` 内联在 join 行里（没有自己的列号）；归一化把它们拆成独立行后才有可比列号。三处分别是 `) i on …`（其行首是 `group by`）、`) o on …`、`) q on …`。

## 3. 网格关系（0.4.0，语句 Base Column = 12）

> **0.4.1（issue #55）作废本节的关系。** 这张表记的是 0.4.0 的网格：单位取 XML（4）、`from` 与 join 都取 `base + 1 unit`、内联 `on` 被拆行。用户实际的 `Code Style | SQL` 缩进是 2，且 `from` 不该比语句深一级，所以 0.4.1 改为 `level = base + unit × 括号深度`（`from` 与同层 join 同列、`on = level + unit`）、单位读 SQL、不再自造换行。新的口径见 [ADR-0025 §7.9](../adr/0025-statement-level-engine-unit.md) 与 golden `where-tail-join-grid/expected.xml`：Base Column 8 时 `from` / join = 8、派生体 = 12、`on` = 12。

| 关系 | 实测 | 判定 |
|---|---|---|
| join 列 = base + 1 unit | 16 = 12 + 4 | ✔（0.4.0） |
| `on` 列 = join 列 + 1 unit | 20 = 16 + 4 | ✔（0.4.0） |
| 派生表体 = 其 join 列 + 1 unit | 20 = 16 + 4 | ✔（0.4.0） |
| 所有 join 同列 | {16} | ✔ |
| 所有顶层 `on` 同列 | {20} | ✔ |
| `max (` | 0 处 | ✔ |

## 4. 幂等

真实 mapper 连跑 4 遍（生产链路 `MapperXmlFormatter(... convergeToFixedPoint = true)`）：

| 遍 | 字节 | md5 |
|---|---|---|
| 1 | 80,495 | `364a3fbcdd1d329de6792784d67af311` |
| 2 | 80,495 | `364a3fbcdd1d329de6792784d67af311` |
| 3 | 80,495 | `364a3fbcdd1d329de6792784d67af311` |
| 4 | 80,495 | `364a3fbcdd1d329de6792784d67af311` |

## 5. 归一化规则（最终实现，按落码顺序）

作用范围：**只有含 join 的语句**进入网格。要求“单表语句也把 `from` 下移一层”会与 XML 层两遍互搏：XML 层下一遍会把语句首行并到开标签上，网格原点随之改变，两遍不再相等（`MapperCoexistencePlatformTest` / `IdempotencyPlatformTest` 的实测）。单表语句因此只跑函数空格这一条与列无关的规则。

| # | 规则 | 判定 |
|---|---|---|
| 1 | `from` 行 → 所在括号层级的 body 列（语句自身层 = base + 1 unit） | 16 |
| 2 | join 关键字行（`join` / `left` / `right` / `inner` / `outer` / `cross` / `full`） → 同层 body 列 | 16 |
| 3 | 顶层 `on` 行 → 该 join 列表列 + 1 unit；`on` 内联在 join 行 → 先拆行 | 20 |
| 4 | 派生表体 → 其 join 行 + 1 unit；`)` 打头的行回到开括号那一行的列 | 20 / 16 |
| 5 | 超过 margin 的 join 行 → 在 `(select` 的 `(` 后断行；续行 + 1 unit | 折 6 处 |
| 6 | 函数名与 `(` 之间去空格；字符串字面量内、关键字后、表引用（`insert into t (` / `from t (`）不动 | `max (` 0 处 |
| 7 | 首个 `from` 之前的行不动；谓词岛（`and` / `or` / `where` 开头且是该岛首行）钉在 base（相对 0） | — |

## 6. 网格原点（为什么不是“语句 Base Column”）

`shiftSegment` 的原点改为“XML 层把该岛首行放在哪一列”，即：

- 岛首行与开标签同行（inline）→ `inlineBasePrefix(...)`（#51 契约，续行对齐到该行列）；
- 岛在独立行 → `max(XML 槽位, parentIndent + 单位)`，`Use tab character` 打开时把量到的空格列按 tabSize 折成 tab（让 XML snapshot 的 tab 单位真正落到 SQL 段）。

原因：首遍/次遍的 inline / own-line 形态会互转，用固定原点时两遍给出不同列（`EntityPreservationPlatformTest` 的 `AND x = #{x}` 差 8 空格就是这么来的）。0.3.0 的等位移契约（`sql/SqlEqualShiftTest`）据此更新：语句含 join 时，列由网格决定，续行不再是“引擎给的原样缩进”。

## 7. 测试指向

- `sql/StatementLayoutNormalizerTest`：纯单元 7 例（join 列、`on` 列、派生体 +1 与 `)` 回落、按 margin 折行、`max (` 收敛、幂等、无 `from` 不动）。
- `dynamic/WhereTailJoinGridTest`：真实链路列号清单断言 + 4 遍字节稳定。
- golden `where-tail-join-grid`：`<where>` 之后 `group by … ) i on …` + 6 个 join（普通 / 单行派生 / 多行派生 / 末尾派生）+ `<foreach open="(">`。
- `dynamic/TailDerivedTableRegressionTest`：口径改为“`on` = join 列 + 1 unit”（原“`on` 深于 `group by`”在新网格下两者同列，是网格的定义而非回归）。
- `sql/SqlEqualShiftTest`、`combination/XmlFirstSegmentFormattingTest`、`selection/ScopedFormattingSeamTest`、`entities/EntityPreservationPlatformTest`、`idempotency/IdempotencyPlatformTest`、`combination/WholeFileCombinationPlatformTest`：形状随网格更新或保持原契约（等位移 / 原点）。
- 全量（探针目录已删除后的口径，80 suites）：IC 425/425 全绿；IU 423/425，两红为 #54 既有基线（`progress/UndoGranularitySpikeTest::testPlatformReformatCode_oneUndoStep_restoresOriginal`、`xml/TempXmlFragmentFormatTest::testNestedDynamicTagsMatchRealMapperWithDoctype`），在 `8dd86b0` 上同样红。