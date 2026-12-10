# 0019 幂等性发布门槛：两遍格式化逐字符稳定、第二次无文档修改事件的证据口径

Issue: #28（parent #1，spec 用户故事 #16「连续按两次 Reformat Code 结果不变」）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t28` ｜ 分支：`ticket/28-idempotency`
上游：ADR-0008（格式化事务与 `Unchanged` 语义）、ADR-0012（整文件组合稳定）、ADR-0015（占位符守恒测试设施）、ADR-0016（动态岛与 `<sql>` 片段）、ADR-0017（选区 Minimal Complete Element 与 headless 撤销校准）；notes 27

## 背景与约束

- 验收口径（issue #28）：全部 golden / 集成 fixture 满足 `format(format(input)) == format(input)`；覆盖 XML-only、Pure SQL 岛、Dynamic（if / where / foreach / trim / set / choose / selectKey）、CDATA、实体 / DOCTYPE、`<sql>` 片段成功路径与回退路径、选区（Minimal Complete Element）、CRLF 换行输入；第二次格式化不产生文档修改事件；失败时打印第二次 diff 定位不稳定点；测试在 `./gradlew test` 内运行。
- 本票是测试 / 锁定类：除非真实发现生产代码在二次格式化时不稳，否则生产代码零改动（前例 #22 OGNL、#26 实体两票均为零生产改动，只加断言设施与 golden）。
- 既有第二遍断言散落在 `GoldenFormatTest`、`WholeFileCombination(Platform)Test`、`DynamicStatementPlatformTest`、`SqlFragmentWrapTest`、`SelectionFormattingPlatformTest` 等处，触发腿与口径不统一；本票把它抽成一套统一、可扩展的设施。
- headless 限制沿用 ADR-0017 §5：detached XML / SQL 层命令可能在 headless 撤销栈留下额外可撤销项，5 种隔离法在不破坏同进程测试隔离的前提下均不可取；因此不能把「第二次无 `WriteCommandAction`」或「撤销栈绝对平坦」当作可观察断言。

## 决策

### 1. 统一发现与分类设施（IDE-free 纯字符串 seam）

`idempotency/IdempotencyCases` 遍历 `src/test/testData/golden/<case>/` 与 `src/test/testData/fixtures/*.xml`，读取 `input.xml`、`expected.xml` 与 `platform-only.flag`，输出 `IdempotencyCase(name, categories, input, expected, source, platformOnly)`；另加两个合成用例：CRLF 代表 mapper、选区 Minimal Complete Element（`platformOnly = true`）。分类标签只服务覆盖矩阵，不路由格式化；一个用例可携带多个类别。

`IdempotencyAssert.assertSecondPassStable` 做逐字符相等比较；失败信息报告首处偏移、1-based 行 / 列、两边长度和行级 unified diff（复用 `golden/UnifiedDiff`），不稳定点一眼可见。比较本身永远是字符串相等，diff 只是诊断（ADR-0004：测试只观察外部行为，不碰 PSI 或回填内部）。

### 2. 两条测试腿，`platform-only.flag` 约定不变

- **纯 JUnit** `IdempotencyPureSeamTest`（Parameterized）：只跑非 `platformOnly` 用例。golden 用例注入与 `GoldenFormatTest` 相同的 reference-fragment host；fixture 与合成用例用 recording engine + passthrough host（与 `WholeFileCombinationTest` 同形 fake；fake 自身幂等，锁定目标是格式化编排与 XML 层回填，不是 fake 漂移）。
- **平台** `IdempotencyPlatformTest : MybatisPlatformTestBase`：全部用例（含 platform-only）经生产 SQL 适配器与生产 XML fragment host 两遍格式化。IC 无 Database Tools 走降级链，IU 走真实 SQL 链；失败按用例收集，一次跑出所有不稳定点并附 diff，而不是第一个失败就停。

覆盖矩阵写到 `build/reports/idempotency/matrix.txt`；`IdempotencyCoverageTest` 是 IDE-free 元数据锁：必备类别缺任一、platform-only 用例泄漏进纯 seam、或发现列表异常缩小时直接失败。

### 3. 第二次「无文档修改事件」的等价证据口径

`FormatSession.Result` 不对外暴露，headless 撤销栈又可能被 detached 命令污染（ADR-0017 §5），因此第二次无修改事件按以下可观察信号断言，而不是数写命令个数：

1. 第二次 ReformatCode 后 Document 文本与第一次输出逐字符相同（`IdempotencyAssert` 出 diff）；
2. `Document.getModificationStamp()` 与第一次提交后持平：第二次计划得到 `Unchanged` 时入口不调度写闭包，真实 Document 不被触碰；任何写闭包落地都会抬升 stamp；
3. 选区路径：`RegionReplacement.plan` 对已格式化的选中元素不产生非空编辑（空列表；匹配失败回退整文件时，整文件比较同样得到 `Unchanged`），作为「未调度替换」的计划层信号；
4. 撤销栈深度只按 ADR-0012 / ADR-0017 既有保守上界校验（第二次 ≤ 第一次 + 1），不要求绝对平坦；明细记到 `SpikeMetrics`。

**取舍**：stamp 是真实 Document 级别的修改计数，不受 detached 临时文档命令影响；它不证明入口内部没有构造写闭包，只证明闭包没有对真实 Document 生效。这与 ADR-0017 §5 保留的 headless 边界一致：真实 IDE Ultimate 下的用户可见撤销 / 重做行为留给后续在真实 IDE 复核。

### 4. 不新增生产不变量、不新增设置项或扩展点

本票不改 `MapperXmlFormatter`、SQL / XML 层、入口或 `FormatSession`；幂等性是对既有不变量的回归锁定。CRLF 合成用例只要求 `f(f(x)) == f(x)`，不要求输出保留 CRLF——输出行尾归第一遍结果所有，第二遍必须复现它。

## 拒绝的替代

- **第二遍断言留在各既有测试里、不抽设施**：新类别（如未来动态标签族）会漏锁，且两条腿口径不一致。
- **断言「第二次无 WriteCommandAction」或撤销栈绝对平坦**：与 ADR-0017 §5 实测冲突，headless 下会误报。
- **第二次输出对齐 checked-in `expected.xml`**：golden 保真由既有 golden / 动态平台测试负责；幂等设施只比较第二遍对第一遍，避免把保真回归和稳定性回归混进同一个断言。
- **为幂等性新增 Code Style 设置、临时文件协议或 PSI 断言**：违反 ADR-0003 / ADR-0004 / ADR-0007。

## 已验证（headless IC 2026.2.6 / IU 2026.2.6，JDK 25）

- IC 全量 `gw cleanTest build --no-build-cache`：55 suites / 352 tests / 0 failures / 0 errors / 0 skipped。
- IU 目标集 `gw cleanTest test --no-build-cache -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 --tests '*Idempot*' --tests '*Golden*' --tests '*Combination*' --tests '*DynamicStatement*' --tests '*SqlFragment*' --tests '*Selection*'`：19 suites / 122 tests / 0 failures / 0 errors / 0 skipped。
- 幂等设施共 50 个用例（golden 45、fixture 3、合成 2）；纯 seam 23 例；平台腿覆盖其余 27 例（26 个 platform-only golden + 选区合成用例）。
- 零不稳定点：两遍输出在 IC 降级链与 IU 真实链上均逐字符相同；未修改任何生产代码。

## 未验证 / 留给后续

- 真实 IDE Ultimate + MyBatis Mapper Builder 插件下第二次 ReformatCode 的用户可见撤销 / 重做行为；headless stamp 与栈深口径不替代真实 IDE 复核（沿用 ADR-0017 §5 边界）。
- 2000 行 Mapper 的二次格式化耗时未单独计量；性能门槛属 #30，本票只锁稳定性。
- spec Test Matrix 中的方言 × 样式 × 规模 × 行尾组合未在本票穷举；CRLF 只以一个合成代表用例锁定。

## 相关位置

- 测试：`src/test/kotlin/io/github/shuora/mybatissqlformatter/idempotency/IdempotencyCase.kt`、`IdempotencyAssert.kt`、`IdempotencyPureSeamTest.kt`、`IdempotencyPlatformTest.kt`、`IdempotencyCoverageTest.kt`；覆盖矩阵 `build/reports/idempotency/matrix.txt`。
- 交接 notes：`/home/shuora/.cache/msf-agent/notes/28-idempotency.md`。
