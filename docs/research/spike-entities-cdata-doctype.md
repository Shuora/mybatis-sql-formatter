# Spike：实体、CDATA、DOCTYPE 往返安全（issue #7）

> 日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t7` ｜ 分支：`ticket/7-entities-cdata-roundtrip`
> 范围：spec #1（issue #1）“Boundary Rules”、“Spike Before Implementation” 第 4 条、“Known Risks” 第 3 条；issue #7 验收标准。
> 平台：IntelliJ IDEA Community 2026.2.6 headless、JDK 25、Kotlin 2.4.21、IntelliJ Platform Gradle Plugin 2.20.1。XML 支持为平台内置；本机未装 Database/SQL 插件。
> 关联：`docs/research/spike-temp-xml.md`（#5，§8 未验证项第 4 条正是本票）、`docs/adr/0006-token-anchored-backfill.md`（#11 受保护 span 清单）、`notes/07-entities.md`（给 #16/#23/#26 的不变量交接）。
> 别名：issue #7 验收标准里写的文件名 `docs/research/spike-round-trip.md` 是本文件的指针副本，结论以本文件为准。

## 1. 结论表（问题 → 是否安全 → 证据用例 → 失败保护动作）

| # | 问题 | 结论（IC 2026.2.6 headless 实测） | headless 证据用例 | 失败 / 降级时的保护动作 |
|---|------|-----------------------------------|-------------------|--------------------------|
| 1 | **XML 实体引用**：`&lt;` `&gt;` `&amp;` `&quot;` `&apos;` 与数字实体 `&#10;` `&#x41;` 在「原文 → 临时 `<root>` 片段格式化 → 回填」链路是否原样保留？会不会被解码成字符、或被双重转义（`&amp;lt;`）？ | **安全**。实体在临时 PSI 文档文本与回填结果里都是**原始字面量**：未观察到解码（`&lt;` 没有变成 `<`），也未观察到双重转义（`&lt;` 没有变成 `&amp;lt;`）。SQL 文本与 OGNL 属性值两种位置结论相同。未解析的自定义实体引用（`&customEntity;`）保持不透明字面量。 | 平台：`EntitiesCdataDoctypeRoundtripTest.testEntitiesInTextSurviveTempPsiAndBackfill`、`testEntitiesInAttributeValueSurviveTempPsiAndBackfill`；纯 JUnit：`EntitiesCdataDoctypeBackfillTest.predefinedAndNumericEntitiesInTextSurviveWhitespaceOnlyBackfill`、`entitiesInsideAnOgnlAttributeValueArePreservedVerbatim`、`doubleEscapedEntityIsPreservedWithoutCollapsingOrDecoding`、`unresolvedCustomEntityReferenceIsKeptOpaque`。报告：`build/reports/spike-entities-cdata-doctype/entities-in-text.txt`、`entities-in-attr.txt` | 若平台侧把实体解码进受保护 span（实体出现在属性值 / 实体 token 位置），`TokenAnchoredBackfill` 判 `PROTECTED_SPAN_MISMATCH`，返回未改动的原文，**不做部分写入**；反例用例：`EntitiesCdataDoctypeBackfillTest.entityDecodedOnTheFormattedSideFailsSafe` |
| 2 | **CDATA**：`<![CDATA[ ... ]]>` 边界与内部内容在格式化与回填后是否逐字符不变（含内部 `<`、`&`、换行、`]]` 附近边界）？CDATA 与相邻文本混排呢？ | **安全**。CDATA 段整体逐字符保留：内部 `<` `>` `&`、引号、`]]` 紧贴 `]]>` 边界的写法、与相邻 `#{}` 占位符紧贴都未被改写；CDATA 内的实体形状文本（`&lt;` `&amp;` `&#10;`）按**字面文本**保留，不被当实体解释。 | 平台：`testCdataSectionSurvivesWithSpecialCharsAndAdjacentPlaceholder`、`testEntityShapedTextInsideCdataIsKeptLiteral`；纯 JUnit：`cdataBodyWithAngleBracketsAmpersandAndAdjacentBracketSurvivesBackfill`、`entityShapedTextInsideCdataIsNotInterpretedAsAnEntity`、`cdataAdjacentWithoutWhitespaceToPlaceholdersIsPreserved`。报告：`cdata-mixed.txt`、`cdata-entity-shaped.txt` | CDATA 正文被改写（如 `<` 变 `>`）时判 `PROTECTED_SPAN_MISMATCH`，原文原样保留；反例用例：`rewrittenCdataBodyFailsSafeAndKeepsTheOriginalCdataSection` |
| 3 | **DOCTYPE / DTD 子集**：MyBatis `<!DOCTYPE mapper PUBLIC ...>` 在格式化后是否逐字符保留？内部子集（`[ ... ]`）呢？ | **本插件链路：安全（字节级）**。DOCTYPE、XML 声明、内部子集属于文档 prolog，**不进入临时 `<root>` 文档，也不进入回填锚定区域**；回填只替换被锚定的片段区域，重组后 prolog 与源文件逐字符一致。**平台整文件 reformat 基线（仅供对照，本链路不采用）**：public/system 标识与子集声明保留，但内部子集内的缩进会被平台 XML formatter 重排，子集不是字节级不变。 | 平台：`testPrologAndInternalSubsetRemainOutsideAnchoredRegion`（重组后 prolog 字节相等、重组文档可解析、根标签为 `mapper`）、`testWholeFilePlatformReformatPreservesDoctypeIdsButMayReindentInternalSubset`（基线对照）；生产守卫：`testFormatRejectsFragmentCarryingDoctype`、`testFormatRejectsFragmentCarryingXmlDeclaration`。报告：`doctype-prolog-isolation.txt`、`doctype-whole-file-baseline.txt` | 提取层若把 DOCTYPE / XML 声明漏进片段，`TempXmlFragmentFormatter.format` 直接抛 `IllegalArgumentException`（fail-loud，不包裹、不让 PSI 恢复去改写 prolog）；回填层从不接收 prolog 区域 |
| 4 | **组合风险**：CDATA 里含实体形状文本、实体在属性值里（OGNL `test="a &lt; b"`）、CDATA 紧贴 `#{${}}` 占位符——这些组合有没有丢失 / 改写？ | **已验证组合均安全**，见 #1/#2 用例：CDATA 内实体形状文本按字面保留；属性值内实体整段 `ATTR_VALUE` 受保护；CDATA 与 `#{}` / `${}` 之间无空白也按顺序锚定；双重转义写法 `&amp;lt;` 不被折叠成 `&lt;`、也不被解码成 `<`。 | 同 #1/#2 用例；组合覆盖：`cdata-mixed`（CDATA + 相邻 `#{other}`）、`entities-in-text`（裸实体 + `&amp;lt;` + 未解析自定义实体同片段）、`entities-in-attr`（OGNL 值内五类实体 + 数字实体） | 同 #1/#2：任一受保护 span 被改写即 `PROTECTED_SPAN_MISMATCH`，整段保持原样，不切片回填 |

## 2. 链路与保护机制（实测依据）

1. **XML Layer 片段链路**：抽取层把 Mapper 内部片段交给 `TempXmlFragmentFormatter.format(project, fragment)` → 包进 `<root>\n<fragment>\n</root>`  detached PSI → `CodeStyleManager.reformat` → 取根标签之间的 `innerText`；再由 `TokenAnchoredBackfill.backfill(originalFragment, innerText)` 对齐 token 序列。
2. **实体为什么不会被解码**：detached PSI 的 `file.text` 重建自 AST 节点原始词法文本；本 spike 的 4 个实体 fixture 实测临时文档文本里实体仍是原始字面量（见报告 “TEMP DOCUMENT AFTER REFORMAT” 段）。回填重建时 **token 文本永远取自原片段**，格式化片段只贡献 token 间空白（ADR-0006 §4），因此回填路径上不存在第二次转义或反转义。
3. **双重转义为什么不会发生**：本工具链不调用任何 XML 转义 API；成功输出 = 原片段首尾空白 + 原片段 token 原文 + 格式化片段的 token 间空白。`&amp;lt;` 这种已经双重转义的源码按原始 token 序列原样重建（`EntitiesCdataDoctypeBackfillTest.doubleEscapedEntity...`）。
4. **CDATA 为什么逐字符**：`TokenAnchoredBackfill` 把整个 `<![CDATA[ ... ]]>` 作为一个 `CDATA` 受保护 token 整体比对；成功时该 token 文本取自原文。平台 XML formatter 不重排 CDATA 正文（实测报告内 CDATA 段与源片段逐字符一致）。
5. **失败默认是“什么都不写”**：对齐失败只返回 `Failure(reason, tokenIndex, expected, actual, message, originalText)`；`originalText` 是未改动的原文，调用方没有可写的格式化切片（ADR-0006 §5）。
6. **prolog 为什么必须留在片段外**：实测对真实 Mapper 跑整文件 `CodeStyleManager.reformat` 时，平台会重排内部 DTD 子集声明的缩进（`doctype-whole-file-baseline.txt`：子集声明前导空白由 0 变成 8 空格，闭 `]>` 同样被缩进）。本插件不注册 XML formatter、不在真实整文件上跑平台 reformat；XML Layer 只在无 DOCTYPE 的临时 `<root>` 片段文档上排版，prolog 由提取层作为不透明前缀保留，所以这条重排路径不会被触发。

## 3. 最终转义 / 保留策略

- **不主动转义、不主动解码**：插件不把任何字符转成实体，也不把实体解码成字符；输出里的实体形式由源文件决定。
- **受保护 span 清单**（沿用 ADR-0006 / #11，本 spike 复核）：`#{...}` / `${...}` 占位符整体、CDATA 整体、XML 注释整体、引号包裹的属性值（OGNL 表达式与 SQL 字符串字面量）、XML 实体引用。这些内容被改写即锚定失败、整段保持原样。
- **prolog 隔离**：XML 声明、`<!DOCTYPE ...>`（含内部子集 `[ ... ]`）不属于任何格式片段；`TempXmlFragmentFormatter` 对片段内出现 DOCTYPE / XML 声明抛 `IllegalArgumentException`；回填区域锚定在片段内顶层元素，prolog 不在其列。
- **空白是唯一允许自由变化的 gap**：缩进、换行、token 间距来自格式化片段；片段首尾空白与受保护 span 内部内容保留原文；被采用的空白按原片段主流行尾归一化（LF / CRLF）。

## 4. 风险与残留（未验证项，明确标注）

1. **IU + Database Tools 插件环境未测**：本 spike 只在 IC 2026.2.6 headless 跑通；IU 上平台 XML formatter 与 Database 插件介入后，实体 / CDATA 文本保留是否与 IC 一致未复核（#6 notes 已记录 IU XML fixture 标签换行存在未定位差异）。平台测试基类已继承 `MybatisPlatformTestBase`，IU 复现命令见 `notes/06-sql.md`。
2. **DTD 内部子集声明的实体被 SQL 文本引用**：例如子集里 `<!ENTITY x "...">`、片段文本里写 `&x;`。临时 `<root>` 文档没有该 DTD，未实测 PSI 对这种未声明引用的文本保留；回填层把未识别的 `&x;` 按普通词法片段处理，两侧原始串一致即可对齐，但未做专门 fixture。
3. **长 OGNL 属性触发平台换行的阈值未实测**：若平台把长属性值折行（在引号值内插入空白 / 换行），`ATTR_VALUE` 逐字符比对会判 `PROTECTED_SPAN_MISMATCH` → 该区域安全降级为原样；触发阈值与真实 OGNL 长度分布未测量。
4. **SQL Layer 临时 `.sql` 文档不在本 spike 范围**：实体 / CDATA 应在 island 抽取阶段剥离或保留在 XML 层，不进入临时 SQL 文档；SQL island 内部出现实体形状文本时 SQL formatter 的行为留给 #16（SQL island 抽取 + SQL Layer 回填）验证。
5. **CDATA 内部 CRLF**：回填按构造保留 CDATA token 原文（内部行尾随原文），但未构造 CDATA 内含 CRLF 的专门 fixture；纯空白 gap 的行尾归一化已由 #11 覆盖。
6. **平台升级后的 PSI 文本保留行为**：实体 / CDATA 原始文本保留是平台 PSI 行为，平台版本升级后应先复核本票用例；与 #6 notes 关于 SQL 设置字段名的复核提醒同类。
7. **非良构输入**：未闭合 CDATA / 引号 / 占位符、非法实体名不属于良构 Mapper XML 支持范围（沿用 #11 结论：按读到的结尾截断，不保证语义）。

## 5. 复现

```bash
cd /home/shuora/.cache/msf-agent/wt/t7
/home/shuora/.cache/msf-agent/bin/gw test --tests '*EntitiesCdataDoctypeBackfillTest'
/home/shuora/.cache/msf-agent/bin/gw test --tests '*EntitiesCdataDoctypeRoundtripTest'
# 全量回归
/home/shuora/.cache/msf-agent/bin/gw test
```

- 测试：纯 JUnit `src/test/kotlin/.../backfill/EntitiesCdataDoctypeBackfillTest.kt`（10 用例）；平台 `src/test/kotlin/.../xml/EntitiesCdataDoctypeRoundtripTest.kt`（8 用例，继承 `MybatisPlatformTestBase`）。
- 报告：`build/reports/spike-entities-cdata-doctype/*.txt`（原始片段、临时文档、内层区域、回填分支与回填文本、prolog 切片对照）；JUnit XML：`build/test-results/test/TEST-io.github.shuora.mybatissqlformatter.*.EntitiesCdataDoctype*.xml`。
- 本机结果（IC 2026.2.6，JDK 25）：18 用例，0 失败、0 跳过；全量 `gw test` BUILD SUCCESSFUL。

## 6. 改动的既有工具与向后兼容性

- **`TempXmlFragmentFormatter`（#5 生产工具）**：新增 prolog 守卫——片段内含 `<!DOCTYPE`（大小写不敏感）或 XML 声明 `<?xml ...?>` 时抛 `IllegalArgumentException`；类注释与 `format` KDoc 写清 prolog 隔离契约与本 spike 验证的实体 / CDATA 不变量。**公开签名未变**（`format(project, fragment, rootTag)` 不变）；守卫只拦截此前已属于非法前置条件的输入，既有调用方与测试不受影响。
- **`TokenAnchoredBackfill`（#11 生产工具）**：本票**未改动**；受保护 span 清单与失败语义已覆盖实体 / CDATA，纯 JUnit 反例复核了“解码 / 改写即失败原样”。
- 未新造平行实现：实体 / CDATA 的保留与失败安全都复用 #5 的临时片段工具与 #11 的 token 锚定回填。
