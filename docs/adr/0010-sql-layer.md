# SQL Layer 基线：Pure SQL Statement 编排、引擎注入与失败降级

Issue: #14（parent #1，spec “SQL Layer：Pure SQL Statement 基线”）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t14` ｜ 分支：`ticket/14-sql-layer-baseline`

## 背景与约束

- ADR-0002（两层排版）：SQL island 包进临时 `.sql` 文档，借平台 SQL formatter 排版，再按 token 序列回填；XML 规则读 `Code Style | XML`，SQL 规则读 `Code Style | SQL`。
- ADR-0004（测试 seam）：纯函数 seam 保持 IDE-free——不碰 Project、PSI、`CodeStyleSettings`；样式在边界层拷贝成不可变快照；平台 formatter 基于 PSI/Project，只能在边界层调用。
- ADR-0006（token 锚定回填）：对齐失败即原样，不写切片；受保护 span（`#{}`/`${}`、CDATA、XML 注释、引号内 OGNL 与 SQL 字面量、实体引用）逐字符比对，改写即失败。
- #6 `TempSqlDocumentFormatter`：detached 内存 `.sql` 文档走 `CodeStyleManager.reformat`；永不抛异常，失败落到 `Result.Unavailable` 的可判定 `Reason`；生产代码不 import `com.intellij.database`。
- #11 `TokenAnchoredBackfill`：纯函数、IDE-free；token 文本永远取自原片段，token 间空白取自格式化片段；首尾空白保留原片段；幂等已验证。
- 本票范围：只做 **Pure SQL Statement** 基线——`<select>`/`<insert>`/`<update>`/`<delete>`/`<sql>` 元素正文作为 SQL island，经临时 `.sql` 文档排版后回填；输出与 IDEA 直接格式化同一 `.sql` 文本逐字符一致（IU 断言）。`<selectKey>`（#24）与 Dynamic Statement 的逐岛处理（#17-#25）不在本票。

## 决策

### 1. 编排纯函数化，平台交互经引擎接口注入

`PureSqlStatementFormatter` 是 IDE-free 编排器：输入 mapper 文本（或单条 statement 正文）+ `SqlCodeStyle` 快照，输出排版后文本；它不持有 Project、不创建 PSI、不读 `CodeStyleSettings`。平台 SQL formatter 通过唯一的函数式 seam `SqlIslandEngine` 注入：

```kotlin
fun interface SqlIslandEngine {
    fun formatIsland(sql: String): SqlIslandOutcome
}

sealed interface SqlIslandOutcome {
    data class Available(val formattedText: String, val dialectName: String) : SqlIslandOutcome
    data class Unavailable(val reason: String, val detail: String) : SqlIslandOutcome
}
```

生产适配器 `TempSqlSqlIslandEngine(project)` 把 `TempSqlDocumentFormatter.format(project, sql)` 的结果映射成上述 IDE-free 结果；`reason` 用纯字符串而不是平台枚举，保持 seam 不反向依赖平台类型。纯 JUnit 用 recording / canned fake 驱动抽取、降级、回填委派等全部编排逻辑；真实平台格式化与逐字符一致断言由继承 `MybatisPlatformTestBase` 的平台测试在 IU 上完成。

拒绝的替代：把 Project 或 `TempSqlDocumentFormatter` 直接塞进 `PureSqlStatementFormatter` 或纯 seam——破坏 ADR-0004 的 IDE-free 边界，迫使编排测试依赖平台生命周期。

### 2. Island 范围与降级范围

基线只处理正文为 Pure SQL 的 statement 元素。正文含有以下任一内容时，整条 statement **原样保留**，不送引擎：

- Dynamic Boundary Tag：`<if>` `<where>` `<set>` `<trim>` `<foreach>` `<choose>` `<when>` `<otherwise>` `<include>` `<bind>`；
- `<selectKey>`（#24）；
- `<![CDATA[ … ]]>` 体（#23）；
- XML 注释 `<!-- … -->`（#21/#22 相关保留清单的一部分）。

切分这些结构的 SQL island 是 #17-#25 的职责；在此之前让引擎看到无法锚定回填的内容，只会触发失败安全的原样保留，没有收益。`<selectKey>` 本身也不属于基线识别的 statement 标签集合。

### 3. 回填复用 #11，失败即原样

`formatBody` 的流水线固定为：引擎排版 → `TokenAnchoredBackfill.backfill(body, formatted)` → 成功采用 `Success.text`，失败返回原 body。受保护 span 的文本由回填工具逐字符保留；SQL 普通 token 的文本同样取自原片段。以下路径全部返回原 body，不抛异常、不写半成品切片：

- 引擎返回 `Unavailable`（SQL 语言缺失、Project 缺失、PSI 创建失败、格式化失败）；
- 引擎实现抛出任何 `Throwable`；
- 回填锚定失败（token 数量/种类/受保护 span/普通文本失配）；
- 引擎产出与原文逐字符相等（短路，避免无意义回填）。

失败提示的“每文件每类原因只提示一次”聚合到入口层（#16/#28）；本层只决定“保持原样”。

### 4. 方言与样式快照：签名预留，基线不消费

`SqlCodeStyle.dialect` 在签名上传入，但基线不读取：detached PSI 没有 VirtualFile，不能挂 per-file `SQL Dialects` 映射，只能继承项目缺省方言（#6 §“方言注意”）。方言在真实 Mapper 上下文解析、快照传入引擎的接入属于 #15（SQL 设置与方言跟随）。基线只保证：无 SQL 支持时 `Unavailable` → 透传原文，生产代码仍不链接 `com.intellij.database`。

### 5. 在 pipeline 中的位置：SQL 步在 XML 步之前，单一插入点

`MapperXmlFormatter.format` 的固定顺序为：

1. `MapperXmlDetector` 内容判定（非 Mapper → 原样返回，既有行为不变）；
2. **SQL 步**（本票）：`PureSqlStatementFormatter.formatMapper(text, sqlStyle)`；
3. **XML 步**（#13，未来）：对 SQL 步产出的文本做整文件 XML 排版。

插入点是 `format` 内检测器闸门之后的**单一**调用；SQL collaborator 以构造/参数注入，`null` 时 seam 保持原透传行为，既有纯 JUnit golden 宿主与 `MapperXmlFormatter()` 默认构造不受影响。

选择 SQL 先于 XML 的理由：

- island 抽取与受保护 span 比对锚定在源文本上；先排 SQL 能保证 body 的原始引用在 XML 层重排标签间空白之前保持完整。
- XML 临时文档 formatter 把 statement body 当作文本内容；SQL 内部稳定后，XML 回填的顶层元素锚定（标签名 + 序号，#5/#11）不受 body 空白变化影响。
- 失败隔离：SQL 失败只留下原始 island；XML 步随后在未改动的文本周围排标签。

#16（XML + SQL 整文件组合）负责验证两层顺序在整文件 fixture 上的最终形态；若组合测试要求调换，调整的是这一个插入点的包裹顺序，编排器本身不变。

### 6. 关键字大小写：基线严格相等，样式翻转留给 #15

默认 Generic 样式下，实测平台 SQL formatter 不改变 token 文本（关键字保持原大小写，逗号/换行按样式重排），因此 #11 的严格文本相等在基线成立。翻转关键字大小写、逗号前置/后置等样式会改变普通 WORD token 文本；届时需要按 #11 预留的方向给普通 WORD token 引入显式比较器/规范化器（受保护 span 仍严格相等），基线不在此预先放宽。该行为属 #15 验收范围。

## 已验证（IU 2026.2.6 / IC 2026.2.6，JDK 25）

- IU：3 个 Pure SQL 样本（纯 SQL；`#{id}` + 字符串字面量；`${columns}` + 字符串字面量）的 island 内部与 Reformat Code 直接格式化同一 `.sql` 逐字符一致；`#{…}`/`${…}`/字面量逐字符保留；`<select>` 开/闭标签与属性不变；二次格式化逐字符稳定。
- IC：无 Database Tools 插件时，生产适配器路径返回与输入逐字符相同的 mapper 文本，不抛异常。
- 纯 JUnit（不启动 IDE）：Unavailable 降级、引擎抛异常降级、回填锚定失败原样、回填空白委派、五类 statement 标签识别、延迟内容 statement 不送引擎、自闭合元素忽略、二次运行稳定、body 首尾空白保留。

## 未验证 / 留给后续

- 翻转 SQL 样式（关键字大小写、逗号位置）后的输出变化与 WORD 规范化器：#15。
- 动态语句 island、`<selectKey>`、CDATA 体、`<include>` 不展开、占位符专项保护、OGNL 不改写、实体保留：#17-#26。
-  detached 文档 PSI reformat 的命令/事务归属：`TempSqlDocumentFormatter` 要求在写命令动作内调用；当前 `FormatSession` 计划阶段只读，入口事务内的 PSI 工作放置由 #16  reconciled；基线平台测试在 `WriteCommandAction` 内调用引擎，入口侧目前靠 `Unavailable`/`FORMAT_FAILED` 捕获安全降级。
- 整文件字节级 XML+SQL 组合、选区格式化、失败提示去重：#16/#27/#28。
- SQL 行注释（`--`）不在 #11 受保护清单内，本票样本未覆盖。

## 相关位置

- 生产：`src/main/kotlin/.../sql/SqlIslandEngine.kt`、`sql/TempSqlSqlIslandEngine.kt`、`sql/PureSqlStatementFormatter.kt`；seam 接线：`MapperXmlFormatter.kt`、`entry/ReformatCodeEntryListener.kt`。
- 测试：`src/test/kotlin/.../sql/PureSqlStatementFormatterTest.kt`（纯 JUnit）、`sql/PureSqlStatementFormatterPlatformTest.kt`（平台，继承 `MybatisPlatformTestBase`）。
- 接入要点与命令：`/home/shuora/.cache/msf-agent/notes/14-sql-layer.md`。

## 追加（issue #36，2026-12-10）

岛 detached 文档的生命周期：生产引擎 `TempSqlSqlIslandEngine` 持有一个 `TempSqlDocumentSession`，在一次格式化运行内复用同一个 detached `.sql` PSI 文件；这是引擎实例内状态，不是跨运行缓存，也没有静态持有。复用只发生在文本交换层面（`viewProvider.document` → `doPostponedOperationsAndUnblockDocument` → `document.setText` → `commitDocument`）；平台 reformat 每次仍在该文件上重新执行。缓存文件失效、文本交换失败或 reformat 失败时立即退回新建 detached 文件。岛结果的失败边界、占位符锚定和幂等契约与 #11 / #15 / #17 保持不变：一次撤销单位、真实文档单写命令归 `FormatSession` 所有、失败保持原始字节、逐岛失败不扩散到兄弟岛。
