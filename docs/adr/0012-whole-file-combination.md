# 整文件组合：SQL 步与 XML 步的整文件链路、撤销归属与互不污染证据

Issue: #16（parent #1，spec “XML + SQL 整文件组合”）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t16` ｜ 分支：`ticket/16-whole-file-combination`
上游：ADR-0009（XML Layer）、ADR-0010（SQL Layer）、ADR-0008（格式化事务）、ADR-0006（token 锚定回填）、ADR-0004（测试 seam）；notes 13 / 14 / 12

## 背景与约束

- #13 XML Layer、#14 SQL Layer、#15 SQL 设置与方言跟随各自在单层测试中验证；本票在一个完整 Mapper fixture 上验证两层串成一条整文件链路后的最终形态。
- 验收口径（issue #16）：一个含 `select`/`insert`/`update`/`delete`、`resultMap`、`cache`、注释、动态标签、`#{}`/`${}`、CDATA 的完整 Mapper XML，一次 Reformat Code 同时完成 XML 排版与每条 statement 的 SQL 排版；statement 之间互不污染；非 SQL 区域保持 XML 结果；第一次格式化结果稳定；无 SQL 支持时整文件仍得到正确 XML 排版且不抛异常。
- 协调约束：不重写 SQL / XML 层内部；对 `MapperXmlFormatter` 的改动保持最小；#15 已合并进 `integration/mybatis-sql-formatter`（`TokenAnchoredBackfill` WORD 比较器、SQL 设置与方言快照跟随），本票只接组合、fixture 与证据口径。

## 决策

### 1. 组合形状：`xmlLayer(sqlLayer(text))`，单一插入点

检测器闸门之后固定顺序（沿用 ADR-0010 §5，本票不翻案）：

1. **SQL 步**：`PureSqlStatementFormatter.formatMapper(text, sqlStyle)` 在源文本上重排每条 eligible Pure SQL island；
2. **XML 步**：`XmlLayerFormatter` 在 SQL 步输出上落整文件 XML 骨架。

seam 内组合等价于 `xmlLayer(sqlLayer(text))`；两层编排器本身不变，顺序若需调换只动 `MapperXmlFormatter.format` 内这一个插入点的包裹顺序。两个 collaborator 为 `null` 时保持 #13/#14 之前的透传行为。

这是一条真正的整文件链路，不是两段各跑一次、后写覆盖先写：纯 JUnit 组合测试用 recording host 断言 XML 步收到的是 **SQL 步输出**——宿主 fragment 含 SQL 步归一化后的 island，不含源文本里的 ragged 空白；XML 步只调用一次，作用于整个 SQL 步 body。

### 2. 链路步数：回填与写入计数

| 阶段 | detached 平台格式化 | token 锚定回填 | 作用域 |
|---|---|---|---|
| SQL 步 | 每条 eligible statement 一次 detached `.sql` 文档 reformat | 每条 eligible island 一次 SQL `TokenAnchoredBackfill` | 单 island |
| XML 步 | 整 body 一次 detached `<root>` 文档 reformat | 整 body 一次 XML `TokenAnchoredBackfill` | 整文件骨架 |

- Deferred statement（动态 Boundary Tag、`<selectKey>`、CDATA 体、XML 注释体；清单见 `PureSqlStatementFormatter.containsDeferredContent`）整条原样，不送引擎、不进 SQL 回填。
- 失败隔离：单 island 引擎不可用 / 引擎异常 / SQL 回填锚定失败，只留该 island 原文；XML 锚定失败整份原文档返回；不存在格式化片段的部分切片写入（ADR-0006 §5）。
- 真实 Document 写入只有一次：FormatSession 阶段二单个 `WriteCommandAction` 内的整文档 `setText`。

### 3. 命令与撤销归属（reconcile notes 14 遗留）

**背景**：`TempSqlDocumentFormatter` / `TempXmlFragmentFormatter` 的 `CodeStyleManager.reformat` 打开 PSI 事务，要求在命令上下文内调用。#13 的 `PlatformXmlFragmentHost` 已在适配器内部自包 `WriteCommandAction`；#14 的 `TempSqlSqlIslandEngine` 保持被动、依赖调用方命令，而生产入口的 FormatSession 计划阶段没有命令上下文（ADR-0008 §6：计划只读、重活在后台 runner 线程）。

**决策**：#16 把同样的命令归属放进 `TempSqlSqlIslandEngine`——detached `.sql` reformat 在适配器自有的 `WriteCommandAction` 内执行，与 XML host 对称。适配器：

- 持有 `Project?`，不 import `com.intellij.database`；任何 `Throwable`（缺 Project、命令失败、适配器内部错误）降级为 `SqlIslandOutcome.Unavailable`，不抛过 seam；
- 不碰真实 Document，不开第二个文档命令；detached 临时文件无 VirtualFile / Document，该命令不产生真实文档撤销项。

**撤销单位**：一次格式化 = 计划阶段产出最终文本 → 阶段二一个写命令 → 一个撤销单位。组合链路不新增第二条 Document 写入，不逐岛开命令（spike #8 1c 反例：逐命令 = N 个撤销步骤）。#12 事务测试已证明“一个写命令 = 一个撤销单位”；本票入口组合测试断言一次 Reformat 只到达 formatter 一次、真实 Document 撤销栈至多增长一个单位。

### 4. 互不污染的证据口径

- **按 statement 拆分逐条断言**：输出按 `select`/`insert`/`update`/`delete` 拆分后，statement id 与标签集合守恒；每条 body 的 token 清单与输入对应 body 一致。
- **TokenInventory（test-only，`test/MapperFixtureSupport.kt`）**：`#{...}`/`${...}` 占位符、SQL 字符串字面量、XML 双引号属性值、标签名、CDATA 段、XML 注释、实体引用七类 span 的计数与有序文本，输入 vs 输出必须一致。空白是唯一自由变化的 gap；token 文本不可变、不可迁移、不可丢失。
- **非 SQL 区域**：`resultMap`/`cache` 不在 SQL 层 statement 标签扫描范围内；测试断言其区域 token 清单守恒、顶层 XML 注释逐字存活、prolog（XML 声明 + DOCTYPE）字节保留。
- Deferred statement 的 body 内部原样：纯 JUnit 断言逐字子串；平台测试按 token 清单守恒（其内部空白受 XML 文本节点归一约束，见 §5）。

### 5. SQL 保真口径（组合后）

eligible island 内部与独立 `.sql` 文件 Reformat Code 结果的对比口径：

- 非空行 **trim 后逐行相等**，加 token 清单守恒；不做整 body 逐字节相等。
- 行首缩进归 XML 层文本节点布局（ADR-0009 §3）：XML 宿主把 statement 体当文本节点，平台 XML formatter 把续行缩进到标准子元素缩进；SQL 步产物里的行首 SQL 缩进在 XML 回填时被 XML 布局覆盖。token 文本、token 间隙、换行归 SQL 步；整 body 逐字节相等会把两层的空白所有权混在一起。
- Deferred island 不做 `.sql` 对比；其 SQL 归属 #17–#25 的动态语句 island 拆分。

### 6. 降级与稳定

- **IC 降级**：无 SQL 支持时 SQL 步 `Unavailable` 透传；链式输出与仅 XML 组合逐字节相等；XML 排版照常落地；不抛异常。SQL island 在此承诺 token 文本与受保护 span 原样；island 内部空白受 XML 文本节点归一约束，与仅 XML 路径一致（不是 SQL 空白原样）。
- **稳定性**：本 fixture 第二次格式化逐字节等于第一次；完整幂等断言归 #27 / #28。

## 拒绝的替代

- **入口对 SQL 与 XML 各跑一次、后写覆盖先写**：丢失 SQL 产物；recording host 断言已把“XML 步输入即 SQL 步输出”固定成测试。
- **SQL 步锚定失败后重跑第二次 XML 步修补锚定**：违反失败安全，绕过 #11 锚定约束（notes 13 §4）；不允许在同一 pass 里重跑第二次 XML Layer。
- **把 detached reformat 挪进阶段二写命令**：写锁期间做可取消重活、阻塞 EDT，ADR-0008 §“拒绝的替代”已否决；计划阶段只读 Document 的边界不变。
- **逐 island 各开文档命令**：N 个撤销步骤（spike #8 1c）。
- **整 body 逐字节比对 SQL 保真**：混淆两层空白所有权（§5）。

## 已验证（headless IC 2026.2.6 / IU 2026.2.6，JDK 25）

见 `/home/shuora/.cache/msf-agent/notes/16-combination.md` §“本机测试命令与结果”：IC 默认平台 `gw build` / `gw test` 全绿；IU `-PplatformPath=…/IU-2026.2.6 --tests '*Combination*'` 组合用例全绿。

## 未验证 / 留给后续

- 后台 runner 线程上 detached 命令的写锁与撤销行为、真实 IDE（Ultimate + MBC 3.7.3）撤销 / 重做、取消按钮交互：headless 未复核，沿用 #12 / #13 未验证口径。
- 动态语句 island 拆分（`<if>`/`<where>`/`<set>`/`<trim>`/`<foreach>`/`<choose>` 等）、`<selectKey>`、CDATA 体、`<include>` 不展开、OGNL 不改写、占位符专项保护、实体专项保留：#17–#26。
- #15 样式翻转（关键字大小写、逗号位置、每列一行）下的 WORD 比较器边界；detached 临时文档是否读取项目当前 `CodeStyleSettings`：沿用 #15 / #13 遗留。
- 完整幂等断言、选区格式化、失败提示“每文件每类原因一次”的去重状态：#27 / #28。

## 相关位置

- 生产：`MapperXmlFormatter.format`（编排未改，组合顺序沿用 ADR-0010 §5）；`sql/TempSqlSqlIslandEngine`（detached 命令归属，§3）。
- 测试：`combination/WholeFileCombinationTest`（纯 JUnit，fake engine / fake host）；`combination/WholeFileCombinationPlatformTest`（平台，继承 `MybatisPlatformTestBase`）；`test/MapperFixtureSupport.kt`（statement 拆分 + TokenInventory）；`testData/fixtures/full-mapper.xml`。
- 接入要点与命令：`/home/shuora/.cache/msf-agent/notes/16-combination.md`。
