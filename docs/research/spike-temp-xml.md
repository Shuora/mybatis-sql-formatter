# Spike：临时 XML 文档的样式保真（issue #5）

> 日期：2026-12-09
> 范围：spec #1 的 “Two-Layer Formatting → XML Layer” 假设 2——根标签不是 `<mapper>` 的临时 XML 文档能否拿到与真实 Mapper XML 一致的 `Code Style | XML` 排版，并把结果回填。
> 平台：IntelliJ IDEA Community 2026.2.6（本地 `/home/shuora/.local/ide-ic`）、JDK 25、Kotlin 2.4.21、IntelliJ Platform Gradle Plugin 2.20.1。XML 支持为平台内置。
> 关联：`docs/adr/0002-two-layer-formatting.md`、spec #1 “Two-Layer Formatting / Spike Before Implementation” 第 2、4 条、issue #5 验收标准。

## 1. 结论（TL;DR）

1. **路线可行**：把待排片段包进根标签为 `<root>`（不是 `<mapper>`）的临时内存 XML 文档，用平台 XML formatter 按 `Code Style | XML` 排版，与在真实 Mapper XML 上直接格式化同一片段相比，**4 组对比在内层区域逐字符一致**（标签缩进、注释位置、标签间空行、属性布局、嵌套动态标签缩进均一致）。
2. **推荐 API（一句话）**：`PsiFileFactory.createFileFromText` 创建 detached 内存 PSI 文件，再在 **write command action**（`WriteCommandAction` / `CommandProcessor` 命令，内含 write action）里调用 `CodeStyleManager.getInstance(project).reformat(file)`；不要直接使用 `Formatter` / `FormattingModelBuilder` 这类低层 SPI。
3. **线程/事务要求（实测踩坑）**：仅持有 write action 不够——`CodeStyleManager.reformat` 会打开 POM/PSI 事务，平台在命令（command / undo-transparent action）之外拒绝 PSI 变更，抛 `IncorrectOperationException: Must not change PSI outside command or undo-transparent action`。spike 测试与后续生产调用都必须在命令内执行；工具类自身不获取命令或写动作。
4. **临时 `<root>` 与真实 Mapper 未观察到差异**：默认 XML 样式下，DOCTYPE/DTD 缺失没有造成缩进、空行、注释位置或属性布局退化。
5. **回填锚点**：按“顶层显著元素的序号 + 标签名”（注释按注释序号）映射回原文档；**不按行号、不按字符偏移、不按格式化后的偏移**。工具类 `Result.parts` 已按文档顺序给出这个映射所需的结构化单元。
6. **未验证项**见第 8 节；最需要后续 ticket 跟进的是：detached 文件是否读取项目当前 `CodeStyleSettings`（spike 未做样式翻转验证），以及无 MBC/MybatisX 插件时装机验证识别绕过。

## 2. 方法论

- 两侧使用**同一段原始片段**：
  - **真实侧**：`<!DOCTYPE mapper …>`（可选）+ `<mapper namespace="…">` + 片段 + `</mapper>`，经 `myFixture.configureByText` 挂到测试项目，在 `WriteCommandAction` 内 `CodeStyleManager.reformat`。
  - **临时侧**：`<root>` + 片段 + `</root>`，由 `TempXmlFragmentFormatter.format` 通过 `PsiFileFactory` 创建 detached PSI 文件，同一 `CodeStyleManager.reformat` 排版。
- 比较口径：剥离根标签行后比较**内层区域**（根开标签 `>` 之后到根闭标签 `<` 之前）的完整文本，逐字符 `assertEquals`。真实侧输出是平台 formatter 自己产出的独立基准，测试不重新计算期望值，避免同义反复。
- 每组 fixture 同时把真实侧/临时侧完整文档、内层区域、逐行 diff 写到 `build/reports/spike-temp-xml/<fixture>-<doctype>.txt`（build 输出，gitignored；`gw test --tests '*TempXml*'` 可复现）。
- 测试：`src/test/kotlin/io/github/shuora/mybatissqlformatter/xml/TempXmlFragmentFormatTest.kt`（4 组对比 + 1 组识别观察）、`TempXmlSmokeTest.kt`（工厂/PSM 冒烟）。本次结果：FormatTest 5 个用例、Smoke 1 个用例，`failures=0, errors=0`。

## 3. Fixture 对比表

| # | Fixture | 真实 Mapper 侧 DOCTYPE | 临时 `<root>` 侧 DOCTYPE | 内层结果 | 证据报告 |
|---|---------|----------------------|--------------------------|----------|---------|
| 1 | `resultMap` ×2 + 元素间注释 + 元素间空行 | 有（MyBatis mapper DTD） | 无 | **逐字符一致** | `result-map-doctype.txt` |
| 2 | `cache`（含 `<property>`）+ 注释 + `cache-ref` | 有 | 无 | **逐字符一致** | `cache-doctype.txt` |
| 3 | 嵌套动态标签：`<select>` → `<where>` → `<if>` / `<foreach>` → `<if>`；含 SQL 文本与 `#{}` | 有 | 无 | **逐字符一致** | `nested-dynamic-tags-doctype.txt` |
| 4 | `resultMap` ×2 + 注释 + 空行 | 无 | 无 | **逐字符一致** | `result-map-no-doctype.txt` |

> 报告路径前缀：`build/reports/spike-temp-xml/`；测试结果：`build/test-results/test/TEST-io.github.shuora.mybatissqlformatter.xml.TempXmlFragmentFormatTest.xml`。

### 3.1 逐元素观察（两侧一致的部分）

- **标签缩进**：4 空格；`resultMap/cache/select` 一层、其子标签二层、嵌套 `<if>` 三层，两侧层级与空格数相同。
- **注释**：顶层元素之间的注释被保留，位置（上一行缩进、与下一元素的相对位置）未移动；注释没有被挪到标签内部或根标签附近。
- **标签间空行**：源码中顶层元素之间的一个空行被保留；两侧没有多出或丢掉空行。
- **属性布局**：默认 XML 样式下，开标签属性保留在同一行；两侧都没有属性强制换行。长属性列表 / 右边距触发的换行未在本 spike 构造（见第 8 节）。
- **嵌套动态标签**：`<where>`、`<if>`、`<foreach>` 各自占一行，嵌套缩进两侧一致；XML formatter 未改写 SQL 岛文本（`SELECT id, username`、`FROM users`、`#{name}`、`#{id}` 原样保留）。
- **DOCTYPE / DTD**：临时文档没有 DOCTYPE；在默认 XML 样式下，缩进、空行、注释、属性布局与带 DOCTYPE 的真实 Mapper 输出一致。离线 headless 运行未等待或下载 MyBatis DTD；PSI 构建与排版不依赖该 DTD 解析结果。

### 3.2 差异清单

**本次 4 组对比未观察到排版差异。** 没有需要记录为“可接受差异”的缩进 / 属性 / 空行分歧。

保留为风险、尚未造成可见差异的点：

- DTD / schema 驱动的行为（例如按 schema 排序或重排属性、校验驱动的缩进）未被本 fixture 覆盖；平台 XML formatter 的纯排版结果不依赖 DTD，但 schema 感知行为无法在无 DTD 临时文档上观察。
- 非默认 XML 样式（属性强制换行、标签间空行上限、右边距换行）未做翻转对比；两侧若受同一设置影响大概率一致，但未经实测。

## 4. API 选择与理由

实测栈帧（来自失败/成功用例的测试日志）：`CodeStyleManagerImpl.reformat` → `CoreFormattingService.formatElement` → `FormattingServiceUtil.formatElement` → `CodeFormatterFacade.processRange`。

| 候选 | 结论 | 理由 |
|------|------|------|
| **`PsiFileFactory.createFileFromText` + `CodeStyleManager.reformat`** | **采用** | 公开稳定 API；作用于内存 PSI，不需要 VFS / Document / 落盘；走标准格式化服务（与 ReformatCode 同一格式化管线、同一设置解析与通知流程）。整文件用 `reformat(PsiElement)`；只排片段区间可用 `reformatText(PsiFile, Collection<TextRange>)`。 |
| `com.intellij.formatting.Formatter` / `FormattingModelBuilder` | 不采用 | 这是语言格式化器的低层 SPI（`Formatter` 是 Indent/Wrap/Alignment/Spacing/FormattingModel 工厂接口；`FormattingModelBuilder` 是 `lang.formatter` 扩展点实现接口），不是“重新格式化一个文件”的入口。手写 FormattingModel 会绕开 `CodeStyleManager` 的设置、锁与通知流程，且与本项目“不注册 formatter、不与 MBC/MybatisX 竞争”的共存约定冲突。 |
| `ReformatCodeProcessor` | 备选，留给动作层 | 动作级处理器：自带命令、选区/区间扩展、进度、撤销组与 post-processor 回调。片段级内存排版用 `CodeStyleManager` 更轻；后续 ticket 若需要处理器语义（撤销组、可取消、postFormatProcessor 串接），可改用 `ReformatCodeProcessor(project, file, range, keepLineBreaks)` 构造器。 |
| `ReformatTextRunnable` | 不存在 | IC 2026.2.6 平台 jar 中没有该公共类；格式化文本的公共入口是上面的 `CodeStyleManager.reformat*` 与 `ReformatCodeProcessor`。 |

### 4.1 线程与事务要求（实测依据）

- **必须在命令内**：`CodeStyleManager.reformat` 打开 POM 事务（`PomModelImpl.runTransaction` → `ChangeUtil.prepareAndRunChangeAction`）。仅 `WriteAction` 不够；测试日志原始异常：
  `com.intellij.util.IncorrectOperationException: Must not change PSI outside command or undo-transparent action. See com.intellij.openapi.command.WriteCommandAction or com.intellij.openapi.command.CommandProcessor`。
- **必须在 write action 内**：命令内含 write action；工具类与后续调用方不要再在只读线程调用。
- **调用线程**：spike 测试由 `BasePlatformTestCase` 经 `EdtTestUtil.runInEdtAndWait` 在 EDT 上执行；生产侧 `postFormatProcessor` / `ReformatCodeProcessor` 本就运行在格式化命令内，直接调用工具类即可。工具类自身**不获取**命令或写动作，避免嵌套命令与重复撤销组。
- **detached 文件**：`createFileFromText` 产出的 PSI 文件没有虚拟文件、没有 Document、不落盘；`reformat` 可在其上工作（已由测试证明）。工具类返回的偏移是**格式化后内层文本的字符串偏移**，不是原文档偏移，也不是 PSI 文档偏移（detached PSI 不提供稳定文档偏移）。
- **后台执行**：本 spike 同步执行；大文件进度、可取消、撤销组数量属于处理器层（`ReformatCodeProcessor` / 后续 Reformat 入口 ticket）的职责，工具类不负责。

## 5. 回填锚点建议

1. **锚点粒度**：原 Mapper 片段抽出时，先按顶层显著元素切分（`<resultMap>`、`<cache>`、`<select>`、顶层注释、顶层 CDATA/文本）；回填时按**序号 + 标签名**配对临时侧 `Result.parts` 与原文档顶层元素。注释按“顶层注释序号”配对。
2. **禁止锚点**：不使用行号、格式化前/后的字符偏移、列号；临时文档的缩进与换行是临时排版产物，偏移在回填后必然漂移。
3. **配对校验**：配对时校验标签名一致；名称/序号对不上即放弃该片段回填、保持原样（失败路径，交给 spec 的“解析失败保持原样”处理）。
4. **层间边界**：XML Layer 只回填标签、属性、标签间空白；SQL 岛、CDATA 体、OGNL 属性值、XML 实体由其他层/其他 ticket 处理，回填不得改写其内容。
5. **偏移使用范围**：`FormattedPart.rangeInInner` 只在 `Result.innerText` 坐标系内有效；把格式化片段写回原文档时，以元素 PSI 节点（或其后置空白）为替换目标，不要把 `rangeInInner` 直接换算成原文档偏移。

## 6. 工具类

生产代码：`src/main/kotlin/io/github/shuora/mybatissqlformatter/xml/TempXmlFragmentFormatter.kt`。

```kotlin
package io.github.shuora.mybatissqlformatter.xml

object TempXmlFragmentFormatter {
    const val TEMP_ROOT_TAG: String = "root"

    sealed interface FormattedPart {
        val formattedText: String          // 前导缩进 + 元素/注释，取自格式化后的 innerText
        val rangeInInner: TextRange        // 在 innerText 内的字符串偏移
    }

    data class TagPart(val tagName: String, override val formattedText: String, override val rangeInInner: TextRange) : FormattedPart
    data class CommentPart(override val formattedText: String, override val rangeInInner: TextRange) : FormattedPart
    data class OtherPart(override val formattedText: String, override val rangeInInner: TextRange) : FormattedPart

    data class Result(
        val documentText: String,          // 完整格式化临时文档（诊断用）
        val innerText: String,             // 根开/闭标签之间的格式化内层文本
        val innerRangeInDocument: TextRange,
        val parts: List<FormattedPart>,    // 文档顺序的顶层格式化单元；回填按序号 + 标签名映射
        val rootTagName: String,
        val rootHasNamespace: Boolean,
        val languageId: String,
    )

    // 在 write command action 内调用；fragment 必须是平衡、良构的 XML 片段。
    fun format(
        project: Project,
        fragment: String,
        rootTag: String = TEMP_ROOT_TAG,
    ): Result
}
```

线程要求、前置条件与偏移限制已写在该文件头注释中（与第 4.1、5 节一致）。

## 7. 风险

- **detached 文件的设置解析未证实**：临时文件由 `PsiFileFactory` 创建、不挂项目虚拟文件；spike 在默认样式下对比一致，无法据此区分“读取项目当前 `CodeStyleSettings`”与“退回全局默认设置”。若后续实测发现 detached 文件用默认设置，非默认 XML 样式将不生效；缓解方向（后续 ticket 验证）：用项目关联的轻量虚拟文件承载临时 PSI，或把 `CodeStyleSettings` 显式传入格式化上下文。
- **MBC / MybatisX 识别未在真机时装机**：headless 测试未安装 MBC/MybatisX；spike 只验证了结构性前提（根标签 `root`、无 `namespace` 属性、语言为 XML）。MBC `isEngagedToFormat` / `LanguageFormattingRestriction` 是否真的绕过，需要在装 MBC 的 Ultimate 环境手动或集成测试复核。
- **实体 / CDATA 往返未覆盖**：临时文档包裹与回填过程是否产生双重转义或内容丢失（spec “Boundary Rules”），本 spike 没有 fixture；留给 XML Layer 落地 ticket 用专门 fixture 验证。
- **片段合法性**：工具类要求片段平衡良构；畸形 XML 的解析失败与保持原样路径未在本 spike 测试。
- **幂等性**：连续两次 Reformat 结果不变是 spec 验收项，但属于处理器/整文件层行为；XML Layer 片段级幂等未在本 spike 单独断言。

## 8. 未验证清单（明确标注）

1. MBC / MybatisX 插件存在时，临时 `<root>` 文档是否确实不被识别为 Mapper XML（识别绕过的真机行为）。
2. detached 临时文件是否动态读取项目当前 `CodeStyleSettings`（样式翻转测试：改缩进尺寸 / 空行上限 / 属性换行后，临时侧输出是否跟随）。
3. 非默认 `Code Style | XML`：属性强制换行、标签间空行 0/1/2、右边距换行、注释格式设置对两侧结果的影响。
4. CDATA 段、XML 实体（`&lt;` / `&amp;` 等）、内部 DOCTYPE 子集在临时文档与回填中的原样保留；双重转义排查。
5. 回填往返的实现与幂等性：本 spike 只产出结构化 `parts`，没有把格式化片段写回真实 Mapper 文档做端到端断言。
6. 2000 行量级文件的性能、格式化取消、单次格式化的撤销命令数量。
7. 长属性列表触发的属性换行在临时文档与真实 Mapper 上是否一致。

## 9. 复现

```bash
cd /home/shuora/.cache/msf-agent/wt/t5      # worktree t5, branch ticket/5-spike-temp-xml
/home/shuora/.cache/msf-agent/bin/gw test --tests '*TempXml*'
```

报告：`build/reports/spike-temp-xml/`；测试结果：`build/test-results/test/`。
