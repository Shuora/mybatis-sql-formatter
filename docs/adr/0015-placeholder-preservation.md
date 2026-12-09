# 0014 占位符原样保留：SQL 层哨兵遮蔽 + 有序还原，回填作为第二道防线

Issue: #20（parent #1，spec “`#{}` / `${}` 原样保留”）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t20` ｜ 分支：`ticket/20-placeholder-preservation`

## 背景与约束

- ADR-0006（token 锚定回填）：`#{...}` / `${...}` 占位符整体是受保护 span，逐字符比对；被改写即 `PROTECTED_SPAN_MISMATCH` 失败、整条原片段保留。回填成功时 token 文本永远取自原片段，占位符字节天然守恒；但一旦回填失败，整个 island 原样保留——占位符是保住了，占位符外部的 SQL 空白也不再排版。
- ADR-0010（SQL Layer 基线）：SQL island 经 detached 内存 `.sql` 文档交给平台 SQL formatter，再回填。平台 SQL formatter 没有 MyBatis 语法，`#{...}` / `${...}` 在它眼里是错误表达式；它可能把占位符内部当表达式重排（内部空格、逗号参数），或把错误元素拆成多个 token。基线 notes/14 已把“占位符专项保护策略”留给本票。
- `TempSqlDocumentFormatter` 的输入前提本来就写明：入参不得含 `${}`/`#{}` 占位符；但 #14 基线把含占位符的原始 island 直接交给了引擎，靠回填失败安全兜底。本票把这个前提在 SQL 层真正落实。
- 硬约束沿用 ADR-0004 / ADR-0010：生产 seam 保持 IDE-free 纯字符串；不 import `com.intellij.database.*`；不新增设置项；失败默认“原文不变、不写切片”；一次撤销单位不变。

## 决策

### 1. `PlaceholderGuard`：引擎前遮蔽、回填后有序还原

新增 `sql/PlaceholderGuard.kt`（IDE-free 纯字符串，无 Project / PSI / `CodeStyleSettings`）：

```kotlin
public object PlaceholderGuard {
    public data class MaskedIsland(
        val masked: String,
        val placeholders: List<String>,
        val sentinels: List<String>,
    )
    public fun mask(sql: String): MaskedIsland
    public fun restore(maskedText: String, placeholders: List<String>): String?
}
```

- `mask` 用与回填 tokenizer 相同的花括号平衡扫描，按文档顺序捕获每个 `#{...}` / `${...}` 原始切片，并把它替换成稳定的不透明 SQL 标识符哨兵（`_MsfPh0000_`、`_MsfPh0001_`、…）。引擎因此只看到普通标识符 token，永远看不到 MyBatis 占位符语法、内部空格、`jdbcType` / `javaType` / `mode` 参数或 `#` / `$` 类型。
- `restore` 按哨兵槽位把捕获的原始切片原样回填到遮蔽文本里。还原做两道校验：哨兵槽位集合必须恰好等于 `0..n-1` 且无重复；还原文本里再次提取的占位符清单必须与捕获清单逐字节相等。任一不成立返回 `null`，调用方（`PureSqlStatementFormatter.formatBody`）整条退回原 island，不做部分还原。
- 哨兵选择普通 SQL 标识符形态：回填 tokenizer 把它读成单个 WORD；槽位号在哨兵后缀里，还原按槽位号映射，不依赖哨兵文本被格式化后的大小写。
- 还原不引入任何转义：回填进输出的就是捕获到的原始切片字节，不二次编码、不加引号、不改 `#` / `$` 类型。

流水线位置（`PureSqlStatementFormatter.formatBody`）：

```
原 island
  → PlaceholderGuard.mask（捕获占位符，替换哨兵）
  → SqlIslandEngine（detached .sql 文档，只见哨兵标识符）
  → TokenAnchoredBackfill.backfill(masked, formatted, SQL_WORD_CASE)
  → PlaceholderGuard.restore（按槽位原样还原；null → 原 island）
```

回填仍是第二道防线：即便哨兵在引擎侧被意外改写，回填的 PLACEHOLDER 受保护严格比对 + 失败安全仍然保证不会写出被污染的切片；守卫层解决的是“不要因为占位符被引擎误改而丢掉外部 SQL 排版”。

### 2. 测试侧守恒断言设施（后续 #28 复用）

新增 `test/PlaceholderConservation.kt`（test-only，与 #16 `TokenInventoryCollector`、#26 `EntityConservationAssert` 同层）：

```kotlin
object PlaceholderConservation {
    enum class Marker { HASH, DOLLAR }
    data class PlaceholderSlice(val marker: Marker, val raw: String)
    fun extract(text: String): List<PlaceholderSlice>
    fun hasPlaceholderSyntax(text: String): Boolean
    fun assertConserved(label: String, before: String, after: String)
}
```

- `extract` 做花括号平衡扫描，按文档顺序返回原始切片 + 起始标记（`#` / `$`）；`assertConserved` 断言数量、标记、原始字节在每个位置逐位相等，并检查输出没有引入反斜杠转义的占位符标记。
- 设施被纯 JUnit 编排测试、IU 平台测试与 golden 钩子共用；#28 幂等性复用同一提取/比对口径。

### 3. 保真参照同样先遮蔽占位符

IU 平台测试里，“与独立 `.sql` 直出一致”的参照 island 也先 `PlaceholderGuard.mask`、直出格式化后再 `restore`：引擎和参照看到的都是等价的纯 SQL 标识符，比较的是 SQL 排版保真度，而不是平台 formatter 对 MyBatis 错误 token 的 PSI 处理差异。哨兵比占位符长带来的换行差异，以及 detached 与独立文件在 SET 列表等对齐空白上的差异，都不属于本票占位符契约；平台比较按行严格、行内对齐空白折叠（与 ADR-0012 的空白所有权口径一致）。

### 4. `<foreach>` 占位符：当前由 deferred 整条跳过保证，#17 合并后复核

`<foreach>` 承载的 `#{item.id}` 走 #14 基线的 deferred 路径：含动态边界标签的 statement 整条不进引擎、正文原样重组。这个路径天然保留占位符；本票把它写成显式断言（纯 JUnit + IU 平台各一条），并注明：该保证来自 deferred 整条跳过，不是占位符遮蔽机制。#17 把动态语句拆成 per-island SQL 后，这条必须在新的动态岛路径上重新验证。

## 已验证（IU 2026.2.6 / IC 2026.2.6，JDK 25）

- IC 默认平台 `gw build` BUILD SUCCESSFUL，`build/test-results/test` 合计 229 用例 / 0 失败 / 0 错误。
- IU `-PplatformPath=…/IU-2026.2.6 --tests '*Sql*' --tests '*Placeholder*' --tests '*Combination*'` BUILD SUCCESSFUL；占位符样本报告在 `build/reports/placeholder-preservation/`：`#{ user.name }` 内部空格、`#{id,jdbcType=BIGINT,mode=IN}`、`#{name,javaType=String,mode=OUT}`、`${tableName}` / `${schemaName}` 逐字节保留，外部 SQL 由平台 SQL formatter 排版，第二次格式化逐字节稳定。
- 守卫往返无损：`PlaceholderGuardTest` 覆盖有序捕获、往返字节相等、哨兵缺失 / 槽位重复 / 清单数量失配时 `restore` 返回 `null`、无占位符 island 恒等映射、外部普通空白保留。
- 引擎输入不含占位符语法由编排测试断言（`!hasPlaceholderSyntax(island)` 且含哨兵）；golden `placeholders-preserved` 用例覆盖 `#{id}`、`#{ user.name }`、`${orderByColumn}`、参数占位符与 `<foreach>` 内 `#{item.id}`。
- 开销：`PlaceholderPreservationTest` 20 000 次 `formatBody` 热身后实测平均约 15.6 µs/island（含回填；守卫扫描只是其中子集），松上限 500 µs；守卫是纯字符串扫描，不新增 PSI、不新增写命令、不改变撤销单位。

## 未验证 / 留给后续

- `<foreach>` / `<if>` / `<where>` 等动态语句拆岛后的占位符保留：#17-#19；本票 deferred 断言只覆盖基线跳过路径。
- 占位符出现在 statement 开放标签属性 / OGNL 表达式里的归属：XML 层 / #22；CDATA 体内占位符：#23；`<selectKey>`：#24。
- 超出“一层花括号平衡”的占位符拼写（嵌套大括号的 OGNL 表达式）：扫描口径与回填 tokenizer 一致，未做专项方言 / 框架样本验证。
- 方言特定的标识符引用（MySQL 反引号、PG 双引号）对哨兵标识符的处理：Generic 默认样式下未暴露问题；专属方言排版差异随 #15 / 后续方言票复核。
- 哨兵文本 `_MsfPh####_` 与用户真实 SQL 标识符撞名时：还原哨兵计数校验会失败并退回原 island（失败安全），未做更友好的哨兵方案。

## 相关位置

- 生产：`sql/PlaceholderGuard.kt`、`sql/PureSqlStatementFormatter.formatBody`。
- 测试：`sql/PlaceholderGuardTest.kt`、`sql/PlaceholderPreservationTest.kt`、`sql/PlaceholderPreservationPlatformTest.kt`、`test/PlaceholderConservation.kt`、`golden/GoldenFormatTest.kt` 钩子、`testData/golden/placeholders-preserved/`。
- 上游：ADR-0006 受保护 span 与失败安全、ADR-0010 SQL Layer 编排与引擎 seam、ADR-0012 空白所有权与保真口径。
