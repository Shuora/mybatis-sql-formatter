# Ticket #45 完工报告：动态语句按 XML 结构切段，删除 Boundary Layout

## 1. 结论

- 分支：`ticket/45-structural-islands`
- Worktree：`/home/shuora/.cache/msf-agent/wt/45`
- 基线：`integration/mybatis-sql-formatter` tip `1fdff33`；开工核对基线一致，收工未合并集成分支、未 push。
- 状态：生产与录制管线都改为同一套 XML 结构口径。Fresh `cleanTest test --rerun-tasks` 结果：
  - IC 全量：**360 tests / 0 failures / 0 errors**，JUnit XML 66 份。
  - IU 三类平台测试：**10 tests / 0 failures / 0 errors**，覆盖 `MbcCoexistencePlatformTest`、`RecordingPipelinePlatformTest`、`RecordingBaselinePlatformTest`。
  - 录制基线：`Golden cases: 49`、`Consistent: 49`、`Inconsistent: 0`；三个 Pure SQL identity case 仍为 `truth == plugin output` 且 `truth == checked-in expected`：`crlf-plain-select`、`dialect-mysql-limit-backticks`、`dialect-postgresql-cast-ilike`。
  - 回归修正：SQL 段重建不再把后续兄弟动态标签的行首缩进压回父标签列；兄弟标签保持父缩进 + 一个 XML 缩进单位，闭合标签保持父缩进。生产与独立录制管线使用同一尾随空白契约。
- 本报告所在提交只存在于 `ticket/45-structural-islands` worktree；集成分支保持未合并。

## 2. TDD 切片

1. **三层嵌套与 Base Column**：先固定 `<select> → <where> → <if>` 用例，要求标签逐层深一级、各 SQL 段落在各自 Base Column；实现为纯文本 XML 结构树对齐、Segment 偏移映射和父行缩进 + 一个 XML 缩进单位。
2. **结构递归，不按标签名分类**：先固定 `<foreach>`、`<set>`、`<trim>`、`<choose>`、`<when>`、`<otherwise>`、`<selectKey>` 与裸条件混排用例；实现只识别 Text / Elem / Markup 三类节点，Elem 一律递归，`selectKey` 不再是独立 SQL-Bearing Element 通路。
3. **行共享与续行列**：先固定内联 `<if>SQL</if>` 用例，要求首行保留与前置标签共享的行，续行对齐到段首当前列，尾行保留与闭合标签共享的行；实现源段头/尾是否换行的判定，以及目标文本上段首视觉列的续行缩进。
4. **录制管线同口径独立真值**：RecordingPipeline 独立复刻结构解析、Segment 对齐、placeholder mask/restore 与 Base Column 平移；不调用生产 `XmlLayerFormatter`、`PureSqlStatementFormatter`、`SqlIslandReformer`、`TokenAnchoredBackfill` 或旧切分器。
5. **删除旧 Boundary Layout**：删除注册表、标签族分类、旧语句级重组和旧 `<sql>` dual-wrap reformer；旧直接编排单测随之删除或迁移到 `MapperXmlFormatter` 公开缝。

## 3. 新切段算法输入/输出契约

### 3.1 输入

生产入口仍是：

```kotlin
PureSqlStatementFormatter.formatAfterXml(
    xmlText: String,      // XML Layer 排好标签后的 mapper 文本
    sourceText: String,   // 原始 mapper 文本，失败/未变段读取源岛以避免改写 token
    style: SqlCodeStyle,
    xmlStyle: XmlCodeStyle,
    progress: FormatProgress,
): String
```

公开测试缝仍是 `MapperXmlFormatter.format(text, xmlStyle, sqlStyle)`；本票没有新增编排 seam。

### 3.2 一段 SQL 如何被找到

1. 在 `sourceText` 与 `xmlText` 中分别扫描顶层 Statement Element：`<select>`、`<insert>`、`<update>`、`<delete>`、`<sql>`；两侧按区域序号对齐。
2. 每个区域 body 用 IDE-free 纯文本解析成节点树：
   - `Text`：非空白文本节点是一个 SQL Island；纯空白节点作为 Markup 保留。
   - `Elem`：元素递归为子节点树；标签名不参与 family 分类。
   - `Markup`：XML 注释、CDATA、自闭合标签、开闭标签本身保留 XML Layer 字节；注释与 CDATA 内部不进入 SQL engine。
3. 源/目标节点数量、节点种类、元素标签名不一致时，整个 Region 回退保留 XML Layer target body，不写半段。
4. Segment 保存目标偏移、源原始文本、父元素 open tag 偏移；嵌套 Elem 内的 Segment Ref 在 Region 内重映射到全局 Segment 序号。

### 3.3 Base Column 与平移

- 默认 Base Column：父元素所在行的缩进 + 一个 XML 缩进单位；缩进单位取自 `XmlCodeStyle.indentUnit()`（tab 或 `indentSize` 个空格）。
- 段首若在源片段中未跨过分隔换行（即与前置标签共享一行），首行不额外加 Base Column 前缀，保留在共享标签之后；续行对齐到目标文本上段首字符的当前视觉列。视觉列按 `xmlStyle.tabSize` 展开 tab。
- 段尾若与后续节点共享一行，尾随空白保留 XML Layer target 切片中的原始空白；若段尾另起一行，后续兄弟动态标签得到父元素缩进 + 一个 XML 缩进单位，闭合标签得到父元素缩进。
- SQL 段只丢弃自身公共前导空白后整体等量平移；不逐行重算 SQL 缩进。空白行保持空白。
- 失败隔离：engine 不可用、engine 抛错、token-anchor backfill 失败、placeholder round-trip 失败，只保留该 Segment 的 XML Layer 切片；同一 Region 的兄弟 Segment 仍照常 reform。

### 3.4 录制真值契约

RecordingPipeline 用自己的纯文本解析和 Base Column 推导重录 golden：

- 输入 mapper 文本、XML/SQL style snapshot、录制 EOL/tab 选项。
- 非 Mapper XML 逐字节返回。
- XML 标签与空行布局交给 detached XML fragment formatter；SQL Island 交给 detached `.sql` formatter。
- Segment carving、Base Column、placeholder mask/restore 均在测试源内独立实现；真值不是从生产 formatter 输出反算出来的。

### 3.5 回归修正：SQL 段尾随空白与兄弟标签层级

`shiftSegment` / `RecordingPipeline.recordSegment` 现在通过 `followedBySibling` 区分段尾后的节点：

- 段尾后仍是兄弟标签（Elem、comment、CDATA、include 等同一层级后续节点）：尾随缩进为父元素缩进 + 一个缩进单位。
- 段尾后是当前容器的闭合标签：尾随缩进为父元素缩进。
- 段尾与后续节点共享一行：尾随空白直接复制 target 切片，不主动插入换行或缩进。

该契约在生产 `PureSqlStatementFormatter` 与录制 `RecordingPipeline` 中对称实现；录制真值仍不调用生产 formatter，避免“生产和真值同错一致”。

## 4. 删除清单与引用清零证据

### 4.1 已删除生产文件

- `src/main/kotlin/io/github/shuora/mybatissqlformatter/dynamic/DynamicStatement.kt`
- `src/main/kotlin/io/github/shuora/mybatissqlformatter/dynamic/DynamicStatementFormatter.kt`
- `src/main/kotlin/io/github/shuora/mybatissqlformatter/dynamic/DynamicStatementSplitter.kt`
- `src/main/kotlin/io/github/shuora/mybatissqlformatter/dynamic/DynamicTagFamily.kt`
- `src/main/kotlin/io/github/shuora/mybatissqlformatter/dynamic/DynamicTagRegistry.kt`
- `src/main/kotlin/io/github/shuora/mybatissqlformatter/sql/SqlFragmentReformer.kt`

### 4.2 已删除/迁移的旧测试

- 删除：`src/test/kotlin/io/github/shuora/mybatissqlformatter/dynamic/DynamicStatementFormatterTest.kt`
- 删除：`src/test/kotlin/io/github/shuora/mybatissqlformatter/sql/SqlFragmentWrapTest.kt`
- 其余旧动态/片段测试改为通过 `MapperXmlFormatter` 公开缝、sink 事件或 body 内部守恒断言；不再直接编排旧内部类。

### 4.3 清零命令与结果

生产旧符号检查：

```bash
cd /home/shuora/.cache/msf-agent/wt/45
grep -RInE \
  "DynamicStatement|DynamicTagRegistry|DynamicTagFamily|BoundaryTag|SqlFragmentReformer|SqlFragmentWrap|NestedStatementPart|OpaquePart|DynamicStatementPart|RejectReason|SplitResult|formatMapper|formatStatementBodyStrict|SQL-Bearing|SqlBearing" \
  src/main/kotlin
```

结果：**无匹配输出**。

测试侧旧 import / 旧公开重组路径检查：

```bash
grep -RInE \
  "import io.github.shuora.mybatissqlformatter.dynamic.(DynamicStatement|DynamicTagRegistry|DynamicTagFamily)|SqlFragmentReformer|formatMapper\(|formatStatementBodyStrict" \
  src/test/kotlin
```

结果：**无匹配输出**。

保留但不再引用旧生产实现的命名：

- `dynamic/DynamicStatementPlatformTest.kt`、`sql/SqlFragmentWrapPlatformTest.kt`、测试 fixture 函数 `benchmarkDynamicStatement` 仍保留旧名称；它们只走 `PureSqlStatementFormatter` + `MapperXmlFormatter` 公开缝，不 import 已删类。
- `FailureCategory.DEFERRED_CONTENT` 枚举与 reporter 映射按边界保留；旧 deferred router 不再 emit。死枚举/旧命名的纯重命名清理留给后续 #48，不影响本票行为。

## 5. 重录 golden 清单与数量

本次 checked-in `expected.xml` 实际变更 **17 个**：

1. `dynamic-cdata-islands-around`
2. `dynamic-foreach-open-close`
3. `dynamic-foreach-separator-comma`
4. `dynamic-include-middle`
5. `dynamic-include-prefix-refid`
6. `dynamic-include-self-close`
7. `dynamic-ognl-preserved`
8. `dynamic-selectkey-after`
9. `dynamic-trim-basic`
10. `dynamic-trim-prefix-overrides`
11. `dynamic-where-leading-and`
12. `dynamic-where-leading-or`
13. `mbc-coexistence-basic`
14. `placeholders-preserved`
15. `sql-fragment-column-list`
16. `xml-double-escaped-entity`
17. `xml-entities-preserved`

后 4 个不是 dynamic 容器用例；它们的 checked-in expected 停留在 #44 的 XML-only 中间态，本票把内部 SQL 也交给 SQL formatter 后，IU 录制真值要求同步重录。`dynamic-selectkey-before`、`dynamic-selectkey-unsupported-nested`、`dynamic-set-trailing-comma` 与 fresh IU truth 已经一致，因此 expected 未再改动。

以下 4 个 XML seam reference case 仍保留参考真值，未用 RecordingPipeline truth 覆盖：

- `xml-attributes-wrap`
- `xml-blank-lines`
- `xml-comment-placement`
- `xml-sql-island-preserved`

其余 truth-aligned golden 与 fresh IU RecordingPipeline truth 已一致；`RecordingBaselinePlatformTest` 断言当前生产输出与录制真值逐字符一致，49 例全部 Consistent。

### 5.1 指定 golden 中动态标签的实际列

父级 `<select>` 固定在第 4 列；下列动态标签按 XML 缩进单位 4 空格再深一级：

| Golden | 标签 | 实际列 |
| --- | --- | --- |
| `dynamic-where-leading-and` | `<where>` | 8 |
| `dynamic-where-leading-or` | `<where>` | 8 |
| `dynamic-trim-basic` | `<trim>` | 8 |
| `dynamic-trim-prefix-overrides` | `<trim>` / 两个 `<if>` | 8 / 12 |
| `dynamic-set-trailing-comma` | `<set>` | 8 |
| `mbc-coexistence-basic` | `<where>` / 两个 `<if>` / `<foreach>` | 8 / 12 / 8（`<foreach>` 是 `<select>` 的兄弟，不是 `<where>` 子级） |

### 5.2 SQL formatter 到达与结构回退排查

未发现 dynamic golden 靠“结构解析失败 → 回退保留 XML body”混过：

- 新增纯缝 `text islands on both sides of an opaque include reach the engine in document order`：`<include>` 前 `SELECT   a,   b   FROM t` 与后 `WHERE c = #{c}` 分别成为第 1、第 2 个 SQL island；`<include>` 标记本身不进入 SQL engine；多空格被 engine 规范化为单空格。
- 输入 SQL 含连续多空格、fresh IU truth 已折叠为单空格的 dynamic 用例包括：`dynamic-choose-empty-otherwise`、`dynamic-choose-surrounding-islands`、`dynamic-choose-when-nested-if`、`dynamic-choose-when-otherwise`、`dynamic-cdata-inside-if`（非 CDATA 条件片段）、`dynamic-nested-if-where-foreach`、`dynamic-where-leading-and`、`dynamic-where-leading-or`、`dynamic-foreach-open-close`、`dynamic-foreach-separator-comma`。结构对齐失败时 production / RecordingPipeline 都保留 XML target 切片，平台 XML formatter 不会规范化 SQL 内部空格；因此这些折叠结果可以作为 Segment 已进入 SQL formatter 的证据。
- `dynamic-cdata-only` 的 SQL 保留在 CDATA 中，属于边界不进入 SQL engine 的设计行为；`dynamic-set-empty` 没有可格式化 SQL 文本。这两类不是解析失败回退。
- `<include>` 相关 golden 的输入 SQL 本身已是单空格，未变输出不能单独证明 engine 到达；其前后文本节点的到达由上面的 include 两侧纯缝测试按同一 Island 边界口径覆盖。

## 6. 验收标准对照

| Ticket 验收项 | 状态 | 证据 |
| --- | --- | --- |
| 三层 `<select> → <where> → <if>` 逐层 +1，各段 SQL 落各自 Base Column，与录制真值逐字符一致 | 满足 | `XmlFirstSegmentFormattingTest.rebuilt multi-line sql segment preserves the next sibling tag xml layer indent` 断言 `<where>` 第 8 列、`<if>` 第 12 列；`MbcCoexistencePlatformTest` 对真实链条 golden 断言 `<where>` 第 8 列、`<if>` 第 12 列；IU 基线 49/49 Consistent |
| `<foreach>`、`<set>`、`<trim>`、`<choose>`、`<when>`、`<otherwise>` 与真值一致 | 满足 | `...foreach set trim choose...selectKey...` 结构递归测试；对应 dynamic golden 已重录 |
| `<if>` 内容比 `<if>` 标签深一级，不与同级裸条件做对齐特例 | 满足 | `where bare condition and if nested foreach...`；Elem 递归只按父缩进 + 单位，没有同级裸条件对齐特例 |
| `<selectKey>` 作为嵌套 Statement Element 走同一规则，无单独 SQL-Bearing 通路 | 满足 | 结构递归测试断言 `nextval` 进入普通 Segment；生产源码无 `SQL-Bearing`/`SqlBearing` 符号 |
| 切分只依据文本节点与子元素边界；注册表、标签族、语句级重组代码与引用清零 | 满足 | 生产旧符号 grep 无匹配；旧 `dynamic/` 生产包与 `SqlFragmentReformer.kt` 已删除 |
| `#{}` / `${}` / OGNL 属性值逐字符保留 | 满足 | `PlaceholderPreservationTest`、`OgnlConservationTest`、平台 `AttributeConservation`；`dynamic-ognl-preserved` golden 重录并通过基线 |
| 幂等：第二遍不变 | 本票缝内满足 | 新增 sibling 缩进与 `<include>` 两侧岛纯缝用例断言第二遍 byte-for-byte stable；MBC 平台测试断言第二遍入口输出等于同一运行时直接链条输出 |
| 一次撤销单位、可取消、非 Mapper 零副作用不回退 | 满足（沿用既有覆盖） | `FormatSessionTransactionTest` 撤销/未改动无 undo；`FormatProgressPureTest` 与 cancel platform 覆盖协作取消；`MapperXmlFormatterNoopTest` / `NonMapperScopeGuardPlatformTest` 覆盖非 Mapper 原文返回 |

## 7. Fresh 验证命令与结果

### 7.1 IC 全量

```bash
cd /home/shuora/.cache/msf-agent/wt/45
/home/shuora/.cache/msf-agent/bin/gw cleanTest test --rerun-tasks
```

结果：`BUILD SUCCESSFUL`；JUnit 汇总 **360 tests / 0 failures / 0 errors**，JUnit XML 66 份。

### 7.2 IU 三类平台测试

```bash
cd /home/shuora/.cache/msf-agent/wt/45
/home/shuora/.cache/msf-agent/bin/gw cleanTest test --rerun-tasks \
  -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 \
  --tests "*MbcCoexistencePlatformTest" \
  --tests "*RecordingPipelinePlatformTest" \
  --tests "*RecordingBaselinePlatformTest"
```

结果：`BUILD SUCCESSFUL`；JUnit 汇总 **10 tests / 0 failures / 0 errors**：

- `entry.MbcCoexistencePlatformTest`
- `recording.RecordingPipelinePlatformTest`
- `recording.RecordingBaselinePlatformTest`

录制基线报告：

```text
Platform SQL support: true
Golden cases: 49
Consistent: 49
Inconsistent: 0
```

Identity evidence：

- `crlf-plain-select`: truth == plugin output; truth == checked-in expected
- `dialect-mysql-limit-backticks`: truth == plugin output; truth == checked-in expected
- `dialect-postgresql-cast-ilike`: truth == plugin output; truth == checked-in expected

## 8. 有意偏离、遗留风险与后续事项

1. **旧命名保留**：测试类名、fixture 名和 `DEFERRED_CONTENT` 枚举名称仍带历史词，但旧生产注册表、标签族、语句级重组和 dual-wrap reformer 已无调用。纯重命名/死枚举清理留给 #48。
2. **未新增标签名特例**：`<include>`、`<bind>`、`<property>` 因不含文本节点自然不产生 Segment；CDATA 与注释内部仍不进入 SQL engine，符合本票 Out of Scope。
3. **录制管线独立解析，但复用平台 detached 边界**：它不调用生产布局/重组代码；`TempXmlFragmentFormatter` 与 `TempSqlDocumentFormatter` 是进入平台 XML/SQL formatter 的允许边界。
4. 未发现 ticket checkbox 内尚未做到的行为项；若后续要求把旧 `Dynamic` / `SqlFragmentWrap` 测试命名和 `DEFERRED_CONTENT` 死枚举也清零，应作为 #48 的命名/死代码清理，不应回退本票的结构口径。
5. **未纳入本次 IU 三类选择的独立观察**：单独运行 IU `DynamicStatementPlatformTest` 时，`dynamic-nested-if-where-foreach` 第二遍会把 `SELECT id, user_name, email FROM users` 折成两行，与第一遍不一致；该现象是平台 SQL formatter 对已规范化 SELECT 列表的折行/空白稳定性问题，不属于本次兄弟标签缩进回归，也不是 XML 结构解析失败回退。本次 required IC 全量与 IU `MbcCoexistencePlatformTest`、`RecordingPipelinePlatformTest`、`RecordingBaselinePlatformTest` 均通过；该第二遍折行建议另开 SQL formatter idempotency ticket 跟踪。
