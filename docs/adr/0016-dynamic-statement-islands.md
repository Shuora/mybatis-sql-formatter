# 0016 动态语句：SQL Island 与 Boundary Tag 交替切分，注册表驱动的标签族扩展点

Issue: #17（parent #1，spec “Dynamic Statement：`<if>` / `<where>` / `<foreach>`”）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t17` ｜ 分支：`ticket/17-dynamic-if-where-foreach`

## 背景与约束

- ADR-0010（SQL Layer 基线）：statement body 作为一个 SQL island 送 detached `.sql` 文档 reformat，再由 token 锚定回填；引擎不可用、抛异常或锚定失败均返回原 body，不写切片。基线用一条 deferred 正则把含 `<selectKey>`、`<if>/<where>/<set>/<trim>/<foreach>/<choose>/<when>/<otherwise>/<include>/<bind>`、CDATA、XML 注释的 statement **整条跳过**。
- ADR-0012（whole-file combination）：流水线固定 `xmlLayer(sqlLayer(text))`，SQL 步先、XML 步后；XML 回填是严格文本相等锚定。ADR-0015：占位符在进引擎前被 `PlaceholderGuard` 遮蔽为哨兵，回填后有序还原。
- 本票既要落地 `<if>` / `<where>` / `<foreach>`，也要把后续同族 ticket（#21/#23/#24/#25）直接复用的通用核心建好：标签族表驱动、切分与汇编与具体标签名解耦。
- 硬约束沿用 ADR-0004 / ADR-0010：生产 seam 保持 IDE-free 纯字符串；不 import `com.intellij.database.*`；不新增设置项；失败默认“整条 statement 原文不变、不写半个岛”；一次撤销单位不变。格式化器**不模拟 MyBatis 运行时行为**（不判断分支是否命中、不运行 `<where>` 的运行时语义）。

## 决策

### 1. `dynamic/` 包：parts、注册表、纯文本切分器、汇编器

新增 `io.github.shuora.mybatissqlformatter.dynamic`（无 PSI、无 Project、无平台 formatter）：

```kotlin
enum class DynamicTagFamily { CONDITIONAL, CONTAINER, BRANCH, LOOP, OPAQUE, SQL_BEARING }
enum class DynamicSupport { SUPPORTED, DEFERRED }
data class DynamicTagDescriptor(
    val tagName: String,
    val family: DynamicTagFamily,
    val support: DynamicSupport,
    val followUp: String,
)
object DynamicTagRegistry {
    val byTagName: Map<String, DynamicTagDescriptor>
    fun descriptorOf(tagName: String): DynamicTagDescriptor?
}

sealed interface DynamicPart { val source: String }
data class SqlIslandPart(source: String, depth: Int) : DynamicPart
data class BoundaryTagPart(source: String, descriptor: DynamicTagDescriptor, kind: TagKind, depth: Int) : DynamicPart
data class OpaquePart(source: String, kind: OpaqueKind, depth: Int) : DynamicPart

sealed interface SplitResult {
    data class Parts(val parts: List<DynamicPart>) : SplitResult
    data class Rejected(val reason: RejectReason, val detail: String) : SplitResult
}

internal object DynamicStatementSplitter { fun split(body: String): SplitResult }

class DynamicStatementFormatter(
    private val reformIsland: (raw: String, style: SqlCodeStyle) -> String?,
) {
    fun formatBody(body: String, style: SqlCodeStyle, indentSize: Int): String
}
```

- **切分**：`DynamicStatementSplitter.split` 识别 open / close / self-close 标签；属性值引号感知扫描（`test="age > 18"` 里的 `>` 不结束标签）；`<` 后为字母或下划线才算标签起始，否则按 SQL 比较运算符处理；嵌套栈记录深度；标签间空白不产生空 island 行。
- **拒绝即原样**：deferred / 未注册标签、未闭合 CDATA 段、XML 注释、`<…!` 声明、嵌套不平衡 / 不匹配、未闭合标签 → `SplitResult.Rejected`，调用方保留整个 body。切分器从不返回可被汇编器部分落地的残片。
- **汇编**：`DynamicStatementFormatter.formatBody` 把每个非空 island 交给注入的共享岛管线；**任一岛失败即返回原 whole body**——不允许一个被改写的岛和未改动的兄弟岛混在一起。成功后边界标签各占一行、按 XML 嵌套深度 `depth × indentSize` 缩进；标签源码（标签名、每个属性名与值）逐字复制，引擎永远看不到标签字节。

### 2. 共享岛管线抽到 `sql/SqlIslandReformer`

`PureSqlStatementFormatter` 抽出单岛管线，纯 SQL 基线与动态格式化器走同一条路径：

```kotlin
internal object SqlIslandReformer {
    fun reform(engine: SqlIslandEngine, raw: String, style: SqlCodeStyle, sink: FailureSink): String?
}
```

顺序与 ADR-0015 一致：`PlaceholderGuard.mask` → `engine.formatIsland(masked)` → `TokenAnchoredBackfill.backfill(masked, formatted, SQL_WORD_CASE)` → `PlaceholderGuard.restore`；引擎不可用、抛异常、回填失配或哨兵往返失败返回 `null`，失败按既有 `FailureCategory` 记到注入的 `FailureSink`，但 sink 记录不改变返回值。

`PureSqlStatementFormatter` 路由：

```kotlin
fun formatMapper(text: String, style: SqlCodeStyle): String          // indentSize 默认 4
fun formatMapper(text: String, style: SqlCodeStyle, indentSize: Int): String
fun formatBody(body: String, style: SqlCodeStyle): String              // #14 基线 seam 不变
internal fun reformIsland(raw: String, style: SqlCodeStyle): String?

private fun formatStatementBodyStrict(body, style, indentSize): String? {
    val split = DynamicStatementSplitter.split(body)
    if (split is Rejected) return null
    if (parts.none { it is BoundaryTagPart || it is OpaquePart || it is NestedStatementPart })
        return SqlIslandReformer.reform(engine, body, style, failureSink)
    return dynamicFormatter.formatBodyOrNull(body, style, indentSize)
}
```

`MapperXmlFormatter` 把 `XmlCodeStyle.indentSize` 传给 SQL 层，仅供边界标签 XML 缩进；岛内部空白仍归 SQL style。

### 3. `<where>` 的 AND / OR 保护：不靠运行时语义，靠锚定 + 逐字标签

格式化器不实现 `<where>` 运行时“吞掉开头 AND/OR”的语义：conjunction token 和其他 SQL token 一样由回填锚定回原文，标签源码逐字不动，没有任何代码路径删除或移位开头的 `AND` / `OR`。测试断言 `<where>` 后首行 trim 后以 `AND` / `OR` 开头、且位于其条件之前；占位符、字面量、标签名计数守恒，二次格式化逐字节稳定。

### 4. `<foreach>` 属性与 separator 不进 SQL 层

岛在送引擎之前已被切出：`collection` / `item` / `index` / `separator` / `open` / `close` 只存在于 open 标签的属性值中，既不进引擎文本，也不进 SQL 回填；汇编器逐字复制标签源码。因此 `separator=","` 不可能被 SQL 层当成逗号重排进别处，`open="("` / `close=")"` 同理。

### 5. 标签族注册表与扩展点（给 #21/#23/#24/#25）

已落地为 `SUPPORTED`：`if` / `where` / `foreach`（#17）、`set` / `trim`（#18）、`include`（#21，OPAQUE 不透明）、`choose` / `when` / `otherwise`（#19，BRANCH）、`selectKey`（#24，SQL_BEARING 嵌套语句）、闭合 CDATA（#23，OPAQUE 不透明 part，见 §10）；`bind`（follow-up）为 `DEFERRED`，带 TODO 与 follow-up 文本；未闭合 CDATA、XML 注释与畸形 markup 由切分器拒绝。

**加一个新标签族要改 3 处**（与 `DynamicTagRegistry` KDoc 一致）：

1. **注册表**：`dynamic/DynamicTagRegistry.kt` —— 新增 `DynamicTagFamily` 常量，为每个标签名注册 `DynamicTagDescriptor`（family / `DynamicSupport` / follow-up）。deferred 入口让携带该标签的 statement 整条跳过；翻成 `SUPPORTED` 才会被切分器认领。
2. **切分语义**：`dynamic/DynamicStatementSplitter.kt` 的 `split` / `readOpenTag` / `readCloseTag` —— 仅当新家族拥有当前 open/close/self-close 模型 captures 不了的子结构（如 `<include>` 的 `<property>` 子标签、`<selectKey>` 内嵌独立 statement、`<trim>` 的 prefix/suffix 计算）时，才新增 part 种类与扫描规则；纯容器类标签不需要改这里。
3. **汇编 / 岛归属**：`dynamic/DynamicStatementFormatter.kt` 的 `formatBody` 与 `sql/PureSqlStatementFormatter.formatStatementBody` —— 仅当家族改变 island 的提取、缩进或回填归属（如嵌套 statement 作为独立 SQL island）时加规则；然后把该标签 fixture 从 `WholeFileCombinationTest` / `WholeFileCombinationPlatformTest` 的 deferred ids 移出，补纯 JUnit 用例与 golden 用例。

### 6. #18 落地 `<set>` / `<trim>`：容器复用，逗号与属性字节锚定

#18 只做 §5 扩展点的最小落地，不引入新 `DynamicPart` 或岛归属规则：

- **注册表翻态**：`set` / `trim` 在 `DynamicTagRegistry` 从 `DEFERRED` 翻为 `SUPPORTED`，家族仍为 `CONTAINER`。两者与 `<where>` 同构（open / close / self-close 容器，内部条件片段各自成岛），因此 `DynamicStatementSplitter` 与 `DynamicStatementFormatter` 零改动。
- **逗号规则镜像 `<where>` 的 AND/OR 锚定**：逗号是 `TokenAnchoredBackfill` 锚定的 PUNCT token，与 conjunction 同口径。格式化器**不实现** MyBatis 运行时的 `<set>` 去尾逗号 / `suffixOverrides` 裁剪：不删除尾逗号、不把逗号搬到别处、也不新增源里没有的逗号；前导逗号同样留在原赋值之前。任一逗号被引擎改写或丢失会造成锚定失配，按失败安全契约整条 statement 原文落地，不写半个岛。
- **`<trim>` 属性字节逐字保留**：`prefix` / `suffix` / `prefixOverrides` / `suffixOverrides` 的属性值（含值内尾空格与 `|` 管道符，如 `prefixOverrides="AND |OR "`）随标签源码由汇编器逐字复制，不进 SQL 引擎、不进回填；格式化器不计算 `<trim>` 运行时应拼上的 prefix / suffix。
- **空 `<set/>` / `<set></set>` 不删除**：空容器没有非空 SQL island，open / close / self-close 标签作为 `BoundaryTagPart` 原样保留在自己的行上。
- 组合 fixture 的 `updateWithSet` / `selectWithTrim` 归入 `DYNAMIC_IDS`；golden 四例：`dynamic-set-trailing-comma`、`dynamic-set-empty`、`dynamic-trim-basic`、`dynamic-trim-prefix-overrides`，期望输出来自 IU 真实链路（同 §已验证流程，不手写）。

### 7. #21 落地 `<include>`：OPAQUE_TAG 不透明单元，不解析 refid

> **状态（0.6.0 起，见 [ADR-0026](0026-include-expansion-and-collapse.md)）：** 「不展开」只保留给不满足展开准入的 `<include>`；独占行、同一 Mapper 字面量 id、纯 SQL 片段的 `<include>` 在整句平台排版主路径先展开再收回，兜底路径仍不展开。

`<include>` 家族翻为 `SUPPORTED`，但不产生 SQL island：

- **表示**：`<include>` open / close、自闭合标签以及其 `<property>` 子标签各自成为 `OpaquePart(source, OpaqueKind.OPAQUE_TAG, depth)`；`OpaquePart` 增加 `depth` 供 XML 缩进。`<include>` 不入嵌套栈，`<property>` 不是注册表标签，只在不透明元素内部被保守识别为自闭合子标签；除此之外的子节点（裸文本、非 `property` 标签、未自闭合 `property`、缺失 / 错配 close 标签）一律 `MALFORMED` 拒绝，整条 statement 原文落地。
- **不展开 / 不解析**：切分器与汇编器是纯文本、无 PSI / 无 Project；`refid` 只作为属性值逐字复制，插件没有按 refid 查找 `<sql>` 片段、读取其它 mapper 文件或资源的代码路径。`<sql>` 片段始终留在它自己的 statement 位置，include 处不注入任何片段内容。
- **岛归属**：`PureSqlStatementFormatter.formatStatementBody` 的认领标记从 `BoundaryTagPart` 扩到 `BoundaryTagPart || OpaquePart`；其余路径不变：include 周围的 SQL island 照常进共享岛管线，任一岛失败整条 statement 原文不变。`refid` / `name` / `value`（含 `${prefix}` 形式）字节不进引擎、不进回填。
- **`<bind>` 仍 deferred**：与 `<include>` 同属 OPAQUE 家族，将来复用同一 `OPAQUE_TAG` part 模型；本票不落地。
- 组合 fixture 的 `selectWithInclude` 归入 `DYNAMIC_IDS`；golden 四例：`dynamic-include-property`、`dynamic-include-self-close`、`dynamic-include-middle`、`dynamic-include-prefix-refid`，期望输出来自 IU 真实链路（同 §已验证流程，不手写）。

### 8. BRANCH 家族 `<choose>` / `<when>` / `<otherwise>`（GitHub issue #18，2026-12-09，worktree t19）

registry 把 `choose` / `when` / `otherwise` 从 `DEFERRED` 翻成 `SUPPORTED`；未新增 `DynamicPart` 子类，切分主循环、栈式嵌套与汇编岛归属规则保持 #17 不变：

- **`<choose>` 不是 SQL 岛容器**：它只分组 `<when>` / `<otherwise>`。`<choose>` 与其后第一个分支标签之间的空白间隙沿用 #17 规则——不产生 `SqlIslandPart`，汇编器也不会在两个相邻边界标签之间插入空岛行或空行。
- **分支 body 各成一岛**：`<when>` / `<otherwise>` 的 body 是一个普通 SQL island，深度缩进复用现有栈式 `depth`；分支标签各占一行，分支顺序逐字保留。
- **`test` 属性字节不变**：标签源码逐字复制，`&amp;&amp;` / `&lt;` / `&gt;`、引号、括号嵌套、`#{}` 占位符都不进 SQL 引擎；实体不归本票处理，属性值不被重排。
- **空 `<otherwise/>` 与空 `<otherwise></otherwise>` 两种形态各自保留**：自闭合切片不被展开成开闭对，空开闭对也不被折叠成自闭合；标签标记来自切分器保留的精确切片，汇编器从不重建标签标记。
- 失败安全、幂等、token 守恒沿用 #17 同一套不变量：任一岛失败整条 statement 原文；二次格式化逐字节稳定；占位符 / 字面量 / 属性值 / 标签名 / 实体计数守恒。

测试：纯 JUnit `DynamicStatementFormatterTest` 覆盖分支布局与顺序、空 otherwise 两种形态、when 嵌 if、幂等、引擎只见雕刻岛；golden 4 例 `dynamic-choose-when-otherwise`、`dynamic-choose-empty-otherwise`、`dynamic-choose-when-nested-if`、`dynamic-choose-surrounding-islands`，expected 由 IU 真实链路生成（`platform-only.flag`，生成流程同 §1 与 `notes/18-choose-when.md`）。

### 9. #24 落地 `<selectKey>`：SQL-Bearing Element，独立嵌套语句岛

`<selectKey>` 从 `DEFERRED` 翻为 `SUPPORTED`，家族 `SQL_BEARING`（#17 枚举预留）。与 Boundary Tag 不同，它内部是一条**独立嵌套 SQL 语句**（有自己的开头 / 结尾），不是把周围 SQL 片段切开的容器：

- **part 模型**：新增 `NestedStatementPart(openSource, interior, closeSource, descriptor, depth)`，`source = openSource + interior + closeSource`。open / close 标签字节（标签名与每个属性名、值）逐字复制；`order` / `keyProperty` / `keyColumn` / `resultType` / `resultMap` / `statementType` / `databaseId` 等属性不进 SQL 引擎、不进回填。
- **切分**：`DynamicStatementSplitter` 对 `SQL_BEARING` 走独立分支——自闭合发空 interior 的 `NestedStatementPart`；否则 `readBearingClose` 定位匹配 close tag，截取 interior，**不在父层内联扫描内部 markup**；缺 close tag → `MALFORMED` 拒绝，整条 statement 原样。
- **两段 SQL 互不污染**：嵌套语句通过注入的 `formatNestedBody` 闭包走自己的严格 statement-body 管线（`formatStatementBodyStrict` 递归：自己的 split、岛、`PlaceholderGuard` 遮蔽 / 还原、token 锚定回填与失败 abort）。嵌套岛与父 statement 岛不共享 engine 调用、占位符遮蔽或回填；父 statement 其余 SQL 仍是父层自己的岛，两段各自排版。
- **失败安全**：嵌套语句被拒绝（deferred / 未注册标签、CDATA、XML 注释、畸形）或任一嵌套岛失败 → `formatBodyOrNull` 返回 `null` → 父整条 statement 原样落地，不写半个岛、不混排父与嵌套输出。
- **BEFORE / AFTER 位置**：`order="BEFORE"` / `order="AFTER"` 的运行时执行语义不由格式化器模拟；标签在源码中的位置（父 SQL 岛之前或之后）由父层岛顺序自然表达，`order` 属性字节原样保留。
- **保守边界**：嵌套内部出现本票未支持的标签（`bind`、#23 CDATA、注释、未注册标签）时，嵌套 strict 管线返回 `null`，父整条 statement 原样；golden `dynamic-selectkey-unsupported-nested` 覆盖该路径。嵌套内部复用受支持标签（`if` / `where` / `set` / `trim` / `foreach` / `include` / `choose` 分支）理论上走同一条嵌套 strict 路径，但本票无专用 JUnit / golden 覆盖。
- 组合 fixture 的 `insertWithSelectKeyBefore` / `updateWithSelectKeyAfter` 归入 `DYNAMIC_IDS`，`insertWithSelectKeyDeferred` 留在 `DEFERRED_IDS`；golden 三例：`dynamic-selectkey-before`、`dynamic-selectkey-after`、`dynamic-selectkey-unsupported-nested`，期望输出来自 IU 真实链路（同 §已验证流程，不手写）。

### 10. #22 OGNL 表达式与属性值字节守恒：锁定既有保护边界，不新增 part 模型

本票（GitHub issue #22）核查后**未发现**某条生产路径会把属性值送进 SQL 引擎，或让 `BackfillPolicy.SQL_WORD_CASE` 的大小写放宽改写 OGNL：既有保护边界已由 #17 / #18 / #21 / #24 建立，本票只补测试锁定、一个可复用的属性值守恒断言设施与一个 IU 真实链路 golden，**生产代码零改动**，也不引入新 `DynamicPart` 类型、新岛归属规则、新失败类别或新设置项。

- **标签源码不进岛**：切分器把 open / close / self-close 标签（标签名 + 每个属性名 + 属性值）作为 `BoundaryTagPart` / `OpaquePart` / `NestedStatementPart` 的精确源码切片；汇编器逐字复制切片，`reformIsland` 只收到标签之间雕刻出来的岛文本。`test` 表达式、`collection` / `item` / `index` / `separator` / `open` / `close`、`refid`、`prefixOverrides` / `suffixOverrides`、`<property>` 的 `name` / `value` 都不会被 SQL formatter 看见。
- **属性值是回填保护 span**：`TokenAnchoredBackfill` 把引号属性值归类为 `ATTR_VALUE`，与 `PLACEHOLDER` / `CDATA` / `COMMENT` / `ENTITY` 同属 `PROTECTED_KINDS`，在 `STRICT` 与 `SQL_WORD_CASE` 两种策略下都逐字节严格锚定；SQL 层允许的“普通 WORD 仅大小写不同”放宽不跨进保护 span。因此 OGNL 里长得像 SQL 关键字的 token（`and`、`in`、`like`、`order`、`group`）不会被当关键字改大小写，属性引号类型（单 / 双）也不会被切换。
- **属性值内的 `${...}` 随标签源码复制**：`PlaceholderGuard` 只遮蔽岛文本里的占位符；属性值中的 `${prefix}List`、`${prefix}columns` 等替换切片不经过哨兵、不经过引擎，随标签切片逐字保留。
- **失败安全而非静默改写**：若平台 XML host 切换了属性引号、解码了属性值内实体或重排了属性，回填在 `ATTR_VALUE` 锚点失配（`PROTECTED_SPAN_MISMATCH`），按 ADR-0006 整条 statement / 文档原文落地；格式化器不会写出半个被改写的属性。
- **覆盖形态**（纯 JUnit `dynamic/OgnlConservationTest.kt` + golden `dynamic-ognl-preserved`）：`and` / `or` / `!=` / `==` / `''` / 括号嵌套 / `.length()` / `.size()` / `@Class@method()` / 三元 `?:` / 单双引号混用 / `&amp;&amp;` / `&lt;` / `&gt;` / `&quot;` / `&apos;` 实体形式；属性值 `${...}`；关键字形状 OGNL token 的小写原貌；单 / 双引号属性；trim override 字符串（含尾空格与 `|`）。
- **可复用断言设施**：`test/AttributeConservation.kt` 按文档顺序提取 `name="value"` / `name='value'` 切片（属性名、引号字符、内层原始字节），`assertConserved` 逐位比对计数、名称、引号与值字节；CDATA 与 XML 注释内部不计入库存。口径与 `test/PlaceholderConservation.kt`、`test/EntityConservationAssert.kt` 对齐，供 #28 幂等 / 失败去重复用，不重复造库存解析。
- **为什么不需要新 ADR**：本票不改变岛归属、part 模型、失败语义或用户可见行为；OGNL 守恒只是 ADR-0006 受保护 span 契约、ADR-0012 空白所有权（只让空白在锚点之间变化）与 ADR-0015 占位符守卫在动态标签属性上的显式锁定。新决策缺失，故在 0016 追加本节，而不是另立 ADR。

### 11. #23 落地 CDATA：CDATA 不透明 part，内部字节不进引擎

闭合的 `<![CDATA[ ... ]]>` 不再触发整条 statement 跳过，而是与 #21 的 `OPAQUE_TAG` 复用同一 `OpaquePart` 模型：

- **表示**：切分器在 `<![CDATA[` 起点先 `flushIsland(i)`（前面的 SQL 片段各自成岛），把整段源码切片（含 `<![CDATA[` 与 `]]>` 边界）刻成 `OpaquePart(source, OpaqueKind.CDATA, depth)`，游标跳到 `]]>` 之后；CDATA 后面的 SQL 片段同样各自成岛。`depth` 取当前 XML 嵌套深度，汇编器按 `depth × indentSize` 缩进行、逐字复制 `source`。
- **内部不解析**：CDATA 切片内部的 `<`、`>`、`&`、SQL 关键字、换行、`#{}`/`${}`、`]]` 紧贴 `]]>` 的形状都不被解析、不送 SQL 引擎、不经 `PlaceholderGuard` 遮蔽或还原；引擎收到的岛文本里不得出现 `<`、`CDATA` 或内部 SQL 片段。
- **未闭合仍拒绝**：找不到 `]]>`（含 `]] >` 这类非闭合形状）按 `MALFORMED` 整条 statement 原样落地，保守失败口径与 deferred 标签、XML 注释、不平衡嵌套一致；`RejectReason.CDATA_SECTION` 移除，未闭合归入 `MALFORMED`。
- **路由与失败安全**：`classify` 把 `OpaquePart`（`CDATA` 与 `OPAQUE_TAG` 同口径）连同 `NestedStatementPart` 一起归为 `Dynamic`，不走纯岛批量；CDATA 与岛混排的 statement 任一岛 reform / 回填失败，整条 statement 原文落地，不写半个岛。XML 注释行为不变：仍整条拒绝，不产生 `OpaquePart`。
- 组合 fixture 的 `selectArchivedInCdata` 移出 `DEFERRED_IDS`；golden 三例：`dynamic-cdata-islands-around`（CDATA 前后各一岛，内部含 `<`、`&`、SQL 关键字与占位符）、`dynamic-cdata-inside-if`（CDATA 嵌在 `<if>` 内，按深度缩进）、`dynamic-cdata-only`（整段 CDATA，内部换行与占位符原样），期望输出来自 IU 真实链路（同 §已验证流程，不手写）。

### 12. #25 落地 `<sql>` 片段：合成 `SELECT ... FROM dual` 包裹与边缘锚点抽取

`<sql>` body 不是独立 SQL statement，而是可复用片段（列清单、WHERE 切片等）；基线 ADR-0010 把它当 Pure island 直送引擎，而裸片段没有 SQL 语法可锚定。本票给纯文本 Pure `<sql>` body 单独一条包裹管线（`sql/SqlFragmentReformer`），**不新增** `DynamicPart` 子类、**不新增** `FailureCategory`、**不新增**设置项：

- **合成包裹只存在于 detached 临时文档**：片段经 `PlaceholderGuard` 遮蔽后包成 `SELECT <fragment> FROM dual` 送引擎；包裹前缀 `SELECT ` 与后缀 ` FROM dual` 只在该临时文档里出现。抽取走整文档边缘锚点（开头 `SELECT`、结尾 `FROM dual`），不用全局字符串替换——片段自身合法的 `dual`（列名、别名、字面量）留在锚定原文里逐字保留。
- **列清单判定是保守纯文本规则**（seam 无 PSI / SQL parser，ADR-0004）：① 引擎回包整文档必须是单一锚定形状 `SELECT <select-list> FROM dual`（可选结尾 `;`）；② 抽取的 select-list 在括号深度 0、引号 / 注释之外不含顶层子句关键字（`FROM` / `WHERE` / `GROUP` / `ORDER` / `HAVING` / `LIMIT` / `UNION` / `JOIN` / `INSERT` / `UPDATE` / `DELETE` / `VALUES` / `INTO` / `SET` …）；③ 原始遮蔽片段与抽取列表经 `TokenAnchoredBackfill` 一对一锚定（数量、种类、文本一致；普通 WORD 仅大小写放宽，沿用 `SQL_WORD_CASE`）。任一检查失败 → 整个 `<sql>` body 原文落地，不写半个片段。
- **失败语义复用共享岛管线**：引擎 Unavailable 的 reason 到失败类别的映射收敛到 `SqlIslandReformer.categoryFor`（`SQL_UNAVAILABLE` / `SQL_PARSE_FAILED`）；引擎异常、回填失配记 `BACKFILL_MISMATCH`；包裹形状 / 子句守卫拒绝记 `SQL_PARSE_FAILED`。失败记录伴随原文返回、不改返回值；一次格式化仍是一个撤销步骤、不部分写入（ADR-0006 / ADR-0008 / ADR-0014）。
- **路由边界**：body 含受支持动态标签、OpaquePart 或 NestedStatementPart 的 `<sql>` 仍按 `classify` 走既有动态岛管线，不包裹；`<include>` 及其 `<property>` 仍是 #21 锁定的 OpaquePart，不解析 refid、不内联其它 `<sql>`。被拒切分（XML 注释、未注册标签、畸形 markup）原样保留，与基线一致。
- **不进 #30 批量**：包裹片段按片段单独 reform，不与 statement island 合并进同一 batch chunk；取消检查点与进度 fraction 仍沿纯岛管线上报。
- **保守已知边界**：完整 statement、WHERE / ORDER BY 切片这类包裹后无法作为 select-list 锚定的 body 保持源码字节不变（其空白不被 SQL 样式采纳）；能解析为 select-list 兼容布尔表达式的片段可能被采纳，纯文本扫描不模拟方言级歧义。`AND` / `OR` 不在子句关键字表：select list 中的布尔表达式在部分方言合法，误判由 token 锚定兜底。
- golden：`sql-fragment-column-list`（列清单成功路径，输出与同一列清单在 `SELECT ... FROM dual` 临时文档内的直接 reformat 行布局一致）、`sql-fragment-where-fallback`（WHERE 切片回退原文），均 `platform-only.flag`，期望输出来自 IU 真实链路（同 §已验证流程，不手写）。

## 已验证（IU 2026.2.6 / IC 2026.2.6，JDK 25）

- IC 默认平台 `gw build` BUILD SUCCESSFUL；IU `-PplatformPath=…/IU-2026.2.6 --tests '*DynamicStatement*' --tests '*Combination*' --tests '*Placeholder*' --tests '*PureSql*' --tests '*EntityPreservation*' --tests '*SqlLayer*' --tests '*XmlLayerFailure*'` BUILD SUCCESSFUL。
- 5 个 golden fixture（`src/test/testData/golden/`）：嵌套 if/where/foreach 大例、`<where>` 开头 AND、`<where>` 开头 OR、`<foreach separator=","`、`<foreach open="(" close=")"`。期望输出来自真实平台链路：IU 生产 `MapperXmlFormatter.format` 一次格式化 → 报告写 `build/reports/dynamic-golden/<case>.xml` → 抽取 Output 段为 `expected.xml`；SQL 岛来自 detached `.sql` reformat，标签布局来自 `PlatformXmlFragmentHost`，非手写好看格式。
- 断言：边界标签各占一行且缩进正确；foreach open tag 与每个属性值字节不变；开头 AND / OR 在原位；`#{}` / `${}` / 字面量 / 标签名计数守恒；整条 statement 二次幂等；构造一个岛回填必失配的输入，断言整条 statement 原样（纯 JUnit 失败安全用例）。

## 未验证 / 留给后续

- deferred 家族落地：`<bind>` 不透明（复用 #21 `OPAQUE_TAG` 模型）及其余注释 / 保留类扩展；set/trim（§6）、include（#21）、choose/when/otherwise（§8）、selectKey（§9）、CDATA（§10）与 `<sql>` 片段包裹（§12）已落地（具体语义以对应 issue 为准，接入方式同上 3 步）。`<selectKey>` 内部嵌套受支持动态标签的组合路径本票未加专用用例覆盖。
- CDATA 残留：内部 CRLF 无专门 fixture（按构造保留原文，未实测）；出现在 #21 include/property 内部或 #24 `<selectKey>` 嵌套语句内的 CDATA 随对应 ticket 收口；切分器不做 SQL 字符串字面量引号感知（与 #17 / #21 / #24 同口径），SQL 词法解析超出本范围。
- 占位符只由哨兵 + 回填保护；动态岛内部 SQL 片段（如纯条件片段 `AND x = #{x}`）在平台 SQL formatter 下的换行 / 对齐差异，按 ADR-0012 空白所有权口径未做逐行对齐承诺。
- 切分器是保守文本扫描，不解析 DOCTYPE / 命名空间；未覆盖非标准 MyBatis 方言标签、标签名大小写以外的畸形拼写。
- 动态标签出现在 statement 开放标签属性 / resultMap 等非 SQL 区域：归 XML 层与后续结构 ticket。

## 相关位置

- 生产：`dynamic/DynamicTagFamily.kt`、`dynamic/DynamicTagRegistry.kt`、`dynamic/DynamicStatement.kt`、`dynamic/DynamicStatementSplitter.kt`、`dynamic/DynamicStatementFormatter.kt`、`sql/SqlIslandReformer.kt`、`sql/SqlFragmentReformer.kt`（#25）、`sql/PureSqlStatementFormatter.formatStatementBody`、`MapperXmlFormatter.format`。
- 测试：`dynamic/DynamicStatementFormatterTest.kt`、`dynamic/DynamicStatementPlatformTest.kt`、`dynamic/OgnlConservationTest.kt`（#22）、`test/AttributeConservation.kt`（#22 属性值守恒设施，#28 复用）、`sql/PureSqlStatementFormatterTest.kt`、`sql/SqlFragmentWrapTest.kt`、`sql/SqlFragmentWrapPlatformTest.kt`（#25）、`combination/WholeFileCombinationTest.kt`、`combination/WholeFileCombinationPlatformTest.kt`、`testData/golden/dynamic-*/`、`testData/golden/sql-fragment-*/`。
- 交接：`notes/17-dynamic-core.md`（扩展点复现命令、未验证项、给后续 ticket 的一句话指引）、`notes/22-ognl.md`（#22 OGNL 守恒边界、测试设施与复现命令）、`notes/25-sql-fragment.md`（#25 包裹管线、golden 抽取流程、未验证项）。
- 上游：ADR-0006 受保护 span 与失败安全、ADR-0010 SQL Layer 编排、ADR-0012 空白所有权、ADR-0015 占位符哨兵守卫。
