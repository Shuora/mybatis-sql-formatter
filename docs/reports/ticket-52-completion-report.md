# Ticket #52 完工报告：实体解码回写、Oracle 锚定失败与方言保护

## 1. 结论

- 分支：`ticket/52-entity-guard`
- Worktree：`/home/shuora/.cache/msf-agent/wt/52`
- 基线：`integration/mybatis-sql-formatter` 开工 tip `c035ba2`；review 修复后再次 fetch 并合入最新 integration tip `b2bd907`（包含任务指定的 `86172b8` 与后续 `0eb1a49`、`b1ff94e`；本地合并提交 `120341b`、`2c7c4d4`、`e70bd0d`）。
- 代码提交：
  - `8ff74f7` — `feat(#52): decode operator entities before the SQL engine and restore original spelling on backfill`
  - `09717c9` — `fix(#52): preserve second-level escapes verbatim and cover the Oracle 988 fixture on IU`
  - `bcdfef1` — `docs(#52): record Entity Guard completion decisions; defer ADR-0024 to #54`
  - `df30444` — `fix(#52): isolate Guard decode failures and clarify token reuse`
  - `120341b` — merge `integration/mybatis-sql-formatter`（tip `0eb1a49`）into `ticket/52-entity-guard`
  - `2c7c4d4` — merge `integration/mybatis-sql-formatter`（tip `b1ff94e`）into `ticket/52-entity-guard`
  - `e70bd0d` — merge `integration/mybatis-sql-formatter`（tip `b2bd907`）into `ticket/52-entity-guard`
  - 本报告所在提交是本票最后一个提交；未 push。
- 状态：SQL engine 前只把可解码运算符实体 `&lt;` / `&gt;` / 裸 `&amp;` 解码为 `<` / `>` / `&`；Guard 先解析 masked 侧用于解码，再解析重建后的 engine-facing island 以产出 `ParsedIsland` 与 per-token 原拼写表；该 `ParsedIsland` 交给 backfill 复用，backfill 不再二次解析 Guard 侧 engine-facing 文本（formatter 输出仍由 backfill 解析锚定）。方言仍来自 IDEA 配置，Guard 不读、不分支任何方言名。

## 2. 验收结果

| 验收项 | 结果 | 证据 |
| --- | --- | --- |
| Engine 不收到可解码 raw entity；回填按 token 还原拼写 | 完成 | `EntityGuardPureTest` 用例 `engine receives decoded operators and backfill restores the original entity spellings`：engine 输入只含解码后的 `<>` / `>=` / `<=` / `&`，输出仍含 `&lt;&gt;`、`&gt;=`、`&lt;=`、`&amp; 2`。 |
| Oracle / Oracle NetSuite 锚定成功，无 `TOKEN_COUNT_MISMATCH` / `Backfill anchor failed` | 完成 | IU `EntityGuardPlatformTest` 矩阵 leg `Oracle`、`Oracle NetSuite` 均 `OK`，snapshot 方言名分别为 `Oracle`、`Oracle NetSuite`；`ProbeEngine` 记录的 outcome 为 `Available`，`reports` 中无 `BACKFILL_MISMATCH`。 |
| MariaDB / SQL Server / Sybase 修好；Generic / MySQL / PostgreSQL 不回归 | 完成 | IU 矩阵 `MariaDB`、`SQL Server`、`Sybase`、`Generic`、`MySQL`、`PostgreSQL` 均 `OK`；纯 JUnit 八方言 fake-engine 矩阵也无 failure、第二遍稳定。 |
| 字符串字面量 / CDATA / XML 注释内实体不误解码、不双重转义；`&quot;` / `&apos;` / 数字实体兜底 | 完成 | 纯测试：`entity inside a SQL string literal is not decoded` 保持 `'a &lt; b and c &gt; d'` 原样；`fallback entities are preserved raw without failing the island` 覆盖 `&quot;`、`&apos;`、`&#10;`、`&#x41;`、`&customEntity;`，`reports` 为空且第二遍稳定。CDATA 仍是 AnchorTokenizer 的整段 `CDATA` token，不会被单独拆分。 |
| 方言来自项目默认 / per-file 映射 / 全局回退，插件不硬编码 Oracle | 完成 | `EntityGuard` 只做实体保护与解码，不持有 `Project`、不读取方言名；方言解析沿用既有 `SqlDialectResolver` / `DefaultCodeStyleSnapshotProvider`，既有 `SqlSettingsDialectPlatformTest` 覆盖项目默认、文件映射与全局回退。本票矩阵通过反射 `SqlDialectMappings.setDefaultSqlDialect` 设定项目默认，仅为测试缝。 |
| 顺序：normalize → PlaceholderGuard mask → Entity Guard decode → engine → backfill（per-token 拼写表）→ PlaceholderGuard restore | 完成 | `SqlIslandReformer.reform` / `reformBatch` 按该顺序调用；`EntityGuard.decode` 先解析 masked 侧完成解码，再解析重建后的 engine-facing island 产出 `GuardedIsland(engineText, parsed, spellings)`；backfill 复用这份 `parsed`，不二次解析 Guard 侧 engine-facing 文本，拼写表与 Guard 侧 token 索引对齐。 |
| 单岛失败不连坐 | 完成 | 纯测试 `one island backfill failure keeps that island without collateral on its sibling`：回填失败岛保留原文与原始 Ragged 空格，兄弟岛照常 reform，只记录一个 `BACKFILL_MISMATCH`；另测 `guard tokenizer failure keeps that island without collateral on its sibling`：Guard/tokenizer 抛异常时失败岛返回 `null` 并记录 `ENTITY_GUARD_FAILED`，兄弟岛照常进入 engine，不产生 `INTERNAL_ERROR`。 |
| 第二遍 Reformat 幂等 | 完成 | 纯测试八方言矩阵、fallback 实体、双转义实体、字符串内实体均断言第二遍 byte-for-byte 稳定；IU 矩阵每个 leg 和 Oracle 988 fixture 都断言 `first == second`。 |
| Fake Oracle splitter + 真实 IU 链路；先复现 639→641 | 完成 | `SplittingEngine` 把未解码的 `&gt;` 拆成 `&` + `gt` + `;`，把 `&lt;&gt;` 拆成 4 个 token，复现 spec #49 §2 描述的 639→641 token 膨胀；改造前该口径会得到 `TOKEN_COUNT_MISMATCH` 并保留岛，改造后同一 fake 下锚定成功且拼写还原。IU 真实链路见下条。 |
| 真实 Oracle 岛在 IU 无警告、SQL 被真实重排 | 完成 | IU 小岛 leg：`Available.formattedText` 含解码后的 `<>`、`>=`、`<=`；另跑 #53 合入的 988 行 Oracle fixture（唯一 `&lt;&gt;` 岛，spec 639 岛形态）：Oracle 项目默认下整文件格式化两遍，无 `BACKFILL_MISMATCH`，输出保留 `&lt;&gt;` / `&gt;=`，第二遍 byte 稳定。 |

## 3. 测试与平台结果

Fresh 命令均使用：

```bash
./gradlew cleanTest test --no-build-cache --rerun-tasks
```

- IC（无 Database Tools，SQL engine 走不可用降级缝）：**405 tests / 0 failures / 0 errors / 75 suites**。
- IU（`-PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6`，Database Tools 与真实 SQL formatter 可用）：**405 tests / 2 failures / 0 errors / 75 suites**。
- IU 本轮残留 2 个失败，与第一次交付基线记录中的 Undo / detached XML fragment 布局问题一致，不是 #52 review 修复引入的回归：
  1. `UndoGranularitySpikeTest.testPlatformReformatCode_oneUndoStep_restoresOriginal` — 撤销步数期望 1、实际 2。
  2. `TempXmlFragmentFormatTest.testNestedDynamicTagsMatchRealMapperWithDoctype` — detached XML fragment 与真实 Mapper fragment 的标签换行布局差异。
- 第一次交付基线记录过的 `DynamicStatementPlatformTest.testDynamicGoldenMatchesRealChain_isIdempotent_inventoryConserved` 在最新 integration 与本票合并后的 fresh IU 全量中已通过，未再失败。
- `EntityGuardPureTest` 本轮 **9 tests / 0 failures / 0 errors**；`EntityGuardPlatformTest` 本轮 **2 tests / 0 failures / 0 errors**。`EntityPreservationPlatformTest`、`IdempotencyPlatformTest`、`SelectionFormattingPlatformTest` 在最终 IU 全量中也通过。
- 方言矩阵落盘：`build/reports/entity-guard-platform/matrix.tsv`，八行均为 `OK`：

```text
Generic          OK  snapshot=Generic
MySQL            OK  snapshot=MySQL
PostgreSQL       OK  snapshot=PostgreSQL
MariaDB          OK  snapshot=MariaDB
SQL Server       OK  snapshot=SQL Server
Sybase           OK  snapshot=Sybase
Oracle           OK  snapshot=Oracle
Oracle NetSuite  OK  snapshot=Oracle NetSuite
```

## 4. 实现落点

生产文件：

- `src/main/kotlin/io/github/shuora/mybatissqlformatter/backfill/AnchorTokenizer.kt`（新增）
  - 从旧 `TokenAnchoredBackfill` 抽出共享 tokenizer：`Kind`、`AnchorToken`、`ParsedIsland`、`TokenSpelling`、实体识别与运算符表。
  - Guard 对 masked 侧解析一次用于解码，再对重建后的 engine-facing island 解析一次以建立 `ParsedIsland` / `spellings`；该 `ParsedIsland` 交给 backfill 复用，backfill 不再二次解析 Guard 侧 engine-facing 文本，避免两侧 token 索引漂移。
  - 修复旧 `ENTITY.find(input, i)` 可能跳过当前 `&` 匹配后续实体、吞掉中间 token 的问题；裸 `<` 只有在 `</` 或下一个字符是 tag name 起始字符时才进入 `parseTag`，解码后的比较运算符保持普通 PUNCT anchor。
- `src/main/kotlin/io/github/shuora/mybatissqlformatter/backfill/TokenAnchoredBackfill.kt`
  - 公开 `backfill(original, formatted[, policy])` 行为保持不变，旧直接调用公开重载的测试继续通过。
  - 新增 internal 重载：接收 Guard 产出的 `ParsedIsland` 与 per-token `spellings`；backfill 不重新解析 Guard 侧 engine-facing island，重建 token 文本后按 offset 从右往左还原实体拼写，空白仍来自 formatter。
- `src/main/kotlin/io/github/shuora/mybatissqlformatter/sql/EntityGuard.kt`（新增）
  - 只解码 `lt` / `gt` / 裸 `amp`；`amp` 后紧跟第二个实体形态时视为第二级转义，保留 raw。
  - `&quot;`、`&apos;`、数字实体、自定义实体不识别为可解码运算符，保留 raw 作为保护锚点。
  - 不读取方言、Project 或 PSI。
- `src/main/kotlin/io/github/shuora/mybatissqlformatter/sql/SqlIslandReformer.kt`
  - `reform` 与 `reformBatch` 接入 Guard；phase 名 `SQL_ENTITY_GUARD`。
  - Guard decode / AnchorTokenizer 准备拼写表与 engine 侧 parse 同属单岛失败保护：抛异常时该岛返回 `null`、记录 `ENTITY_GUARD_FAILED`，batch 中兄弟岛照常进入 engine，不升级为会话级 `INTERNAL_ERROR`。
  - no-op 判定从 `formatted == masked.masked` 改为 `formatted == guarded.engineText`。
  - 第二级转义岛标记 `preserveVerbatim`：backfill 不锚定该岛的 formatter 重排，保留源拼写与源布局；同语句其他岛不受影响。
- `src/main/kotlin/io/github/shuora/mybatissqlformatter/failure/FailureCategory.kt` 与 `PlatformNotificationFailureReporter.kt`
  - 新增 `ENTITY_GUARD_FAILED`：语义限定为 Guard/tokenizer 在平台 SQL formatter 前未能准备锚点拼写表；不替代 `INTERNAL_ERROR`，也不并入平台 PSI / command 故障。

测试文件：

- `src/test/kotlin/io/github/shuora/mybatissqlformatter/entities/EntityGuardPureTest.kt`（9 个纯 JUnit 用例）
- `src/test/kotlin/io/github/shuora/mybatissqlformatter/entities/EntityGuardPlatformTest.kt`（IU 八方言矩阵 + Oracle 988 fixture 真实链路）

## 5. 决策要点（供收口票 #54 定稿 ADR-0024）

### 5.1 取代 ADR-0023 的哪一条不变量

ADR-0023 第 71 行记录的旧不变量是“实体不解码也不双重转义”。#52 对其中**可解码运算符实体**作出收窄和取代：

- `&lt;`、`&gt;`、SQL 裸 `&amp;` 在进入 SQL engine 前解码为 `<`、`>`、`&`，使 Oracle / NetSuite 不再把实体拆成 `&` + 名称 + `;` 三个或更多 token。
- 输出重建时按 token offset 还原原始实体拼写，因此 XML 文本层看到的仍是源实体，不会把解码后的 `<` / `>` / `&` 写回 Mapper。
- “不双重转义”仍然成立：Guard 不会把源 `&lt;` 变成 `&amp;lt;`，backfill 也不会二次转义；被保护实体保持 raw。

### 5.2 保护边界与取舍

- 解码白名单只有 `lt`、`gt`、`amp`；`amp` 若紧随第二个实体形态（`lt;`、`gt;`、`amp;`、`quot;`、`apos;`、数字实体或自定义实体），判定为第二级转义，整岛 `preserveVerbatim`。
- 字符串字面量、CDATA、XML 注释是整段保护 token；其中的实体不进入实体分支。
- 选择“解码 + 原拼写回填”，没有采用“标识符哨兵”方案：哨兵会把 `<>` 伪装成别名或普通标识符，可能引入 SQL 语法错误或改变格式化语义；解码后 engine 看到的是真实运算符，锚定失败仍按旧 fail-safe 保留整岛。
- 第二级转义岛不参与 formatter 空白锚定，是因为真实 SQL parser 会把 `&amp;lt;` 这类 malformed 片段拆成不稳定 token 序列；第一遍和第二遍对该碎片的续行缩进不一致，会破坏 ADR-0019 的第二遍幂等。保留源布局比强行重排这个非法 SQL 片段更安全。
- 方言保护边界：实体保护规则在所有方言上一致；方言只决定 detached `.sql` document 如何排版解码后的 SQL。Guard 不缓存、不推断方言名，也不为 Oracle 写特例。

### 5.3 未在本票写入 ADR-0024

按 ticket 指示，本票不在 `docs/adr/` 新增 0024；上述取代关系、取舍和保护边界留给收口票 #54 定稿。

## 6. 偏离与未解决项

- 原始 988 行 Oracle Mapper 样本不在本环境；`oracle-mapper-988` fixture 是按 spec 结构重建的脱敏样本，README 已说明它不复现原始 1139 / 639 / 329 / 8 精确 token 数。因此本票没有断言字面“639→641 变成 639→639”，而是用 fake splitter 固定 token 膨胀与锚定成功，用 IU 真实 Oracle / NetSuite 链路断言无 `BACKFILL_MISMATCH`、拼写保留、第二遍稳定。
- Amazon DynamoDB 不在 issue #52 矩阵清单内，未纳入本票方言矩阵。
- IU 残留 2 个基线既有失败见 §3；本票未修改选区 / scope（#50 / #51）与全文件 SQL 文本遮罩（#53）行为。
- 未 push 分支；集成分支保持未合并，等待收口流程。
