# 0023 标签排版权威唯一与层序反转：XML Layer 先、SQL Layer 后（取代 ADR-0016 Boundary Layout 与 ADR-0010 §5）

Issue: #43（parent #42，spec “标签排版交回 XML formatter，SQL 层只填文本”）
Status: accepted
日期：2026-12-10 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/43` ｜ 分支：`ticket/43-recording-golden`
上游：[ADR-0010](0010-sql-layer.md)（SQL Layer 编排、引擎注入与 §5 层序）、[ADR-0016](0016-dynamic-statement-islands.md)（Dynamic Statement 岛与 Boundary Layout）、[ADR-0009](0009-xml-layer.md)（XML Layer）、[ADR-0002](0002-two-layer-formatting.md)（两层排版）、[ADR-0004](0004-test-seams.md)（测试 seam）

## 背景与约束

- 现状（spec #42 Problem Statement）：插件在 IDEA 的 XML / SQL 两层排版之上又加了第三套排版——Boundary Tag 一律独占一行、缩进 = 嵌套深度 × XML indent、缩进单位硬编码空格、一条语句任一岛失败就整条放弃。这套规则既不属于 XML 样式也不属于 SQL 样式，因此无论怎么改 IDEA 设置都对不上；同时整段 body 的一次平台 XML reformat（≈1.4–1.8 s，ADR-0018）是性能大头。
- ADR-0010 §5 定的层序是 **SQL 步先、XML 步后**：当时 SQL Layer 自己排标签，需要 XML Layer 在 SQL 产出之上收尾；其理由锚定在“岛抽取与受保护 span 比对锚定源文本”“XML 回填锚定顶层元素”。
- ADR-0016 的 Boundary Layout：`DynamicStatementFormatter` 把每个 Boundary Tag 各占一行、按 `depth × indentSize` 缩进、缩进单位恒为空格，且动态语句任一岛失败整条放弃；`XmlCodeStyle.indentSize` 传给 SQL Layer 仅供这套边界标签布局使用。
- 本票范围只定方向与记录决策：生产 seam 的层序反转、Boundary Layout 删除、失败粒度改到段级，分别落在后续 ticket（#44/#45/#46/#47/#48）；本票生产代码零改动（或仅暴露只读信息），不删除 Boundary Layout，不改 `MapperXmlFormatter` 的层序。

## 决策

### 1. 标签排版权威唯一：标签缩进 / 属性换行 / 标签间空行 / 注释位置只来自 XML formatter

XML 标签的缩进、属性换行、标签之间空几行、XML 注释位置，全部由 `Code Style | XML` 的平台 XML formatter 决定。SQL Layer 不输出任何标签、不决定任何标签所在行、不插入或删除标签之间的空行；SQL 文本在 XML Layer 是不透明文本——不解析、不重排、不改变它所在的行。

口径只有一句：**XML 标签怎么排，完全由 IDEA 的 XML formatter 决定；SQL 文本怎么排，完全由 IDEA 的 SQL formatter 决定；插件不发明任何一行、一列的位置。** 插件从“排版器”降级为“搬运工”：把平台 formatter 的结果按 Base Column 等量平移拼回 Mapper XML。

### 2. 层序反转：XML Layer 先产出标签布局，SQL Layer 后只填文本

标签排版归 XML 唯一作者之后，ADR-0010 §5 的 SQL-first 顺序必须反过来：

1. DETECTOR 内容闸门（非 Mapper → 原样返回，不变）；
2. **XML 步先**：平台 XML formatter 在合成非 `<mapper>` 文档上排出最终标签布局、属性换行与空白；SQL 文本作为不透明文本留在原位；
3. **SQL 步后**：在每个 Statement Element 与 `<sql>` 内部，按 XML 结构边界把文本切成段，每段交同方言的平台 SQL formatter 排版，再按 Base Column 等量平移填回；SQL Layer 不触碰标签节点，因此不会破坏 XML Layer 的成果。

一次运行仍然只有一个编辑事务、一个撤销单位（ADR-0008 不变）；层序反转不改变撤销归属、写命令粒度或后台可取消契约。

### 3. Base Column 与缩进单位

一段 SQL 的基准列 = 其父元素所在行的缩进 + 一个 XML 缩进单位。缩进单位取自 `Code Style | XML` 的 Indent 页：Use tab character、Tab size、Indent——用户用 tab 就产出 tab，不再硬编码空格。SQL formatter 的输出保留自身相对缩进，插件只做等量平移，不逐行重算、不重排；段首若与前置内容同行，取段首字符当前所在列而不是父元素缩进（spec #42 §列规则；该同行规则的生产落地属后续 ticket）。

### 4. 作废边界与保留边界

**作废：**

- ADR-0016 的 Boundary Layout 部分：Boundary Tag 独占一行、`depth × indentSize` 缩进、缩进单位硬编码空格、语句级 all-or-nothing 的边界汇编，以及“`indentSize` 传给 SQL Layer 仅供边界标签布局”的用途，全部作废。标签是否换行、换几行继承源码并按 XML 样式排版；插件不把同一行的标签拆成两行，也不把两行的标签并回一行。
- ADR-0010 §5 的层序：SQL 步先、XML 步后作废，替换为 §2 的 XML 先、SQL 后。

**保留（在新结构落地前继续有效，后续 ticket 逐条复核）：**

- ADR-0010 §1–4、§6：编排纯函数化与引擎 seam 注入、Island 范围与降级范围、token 锚定回填失败即原样、样式快照在边界层拷贝；这些决策不依赖 SQL-first 层序。
- ADR-0016 中与 Boundary Layout 无关的部分：占位符不进岛、标签源码（标签名、属性名与值）逐字复制、OGNL 属性值作为回填保护 span、`<include>` 不展开、CDATA 不透明、失败默认原文落地。
- ADR-0006 受保护 span 与 token 锚定、ADR-0015 占位符哨兵守卫、ADR-0018 取消粒度与撤销单位、ADR-0019 幂等发布门。

## 取舍与代价

### 选择权威唯一 + 反转层图换来什么

- 标签缩进 / 空白 / 注释位置与 IDEA XML 样式一致，SQL token 大小写 / 逗号位置 / 换行与 IDEA SQL 样式一致；改任一 Code Style 设置，下一次 Reformat 立即生效，不再存在第三套无法被配置对齐的规则。
- XML-first 结构下，“整段 body 一次平台 XML reformat”这一性能大头可以按顶层元素 / 固定元素数粒度重测并选择粒度曲线（spec #42 §性能）；SQL-first 时 XML 层只能在 SQL 产出之上整段重排，粒度选择空间被层序锁死。

### 代价与风险

- **放弃的确定性**：SQL Layer 自造标签布局原本不依赖平台 XML formatter 对多行文本节点的缩进行为；权威唯一之后，标签与空白完全继承平台 XML formatter 的行为。该行为在仓库内尚无实测结论（spike `docs/research/spike-temp-xml.md` 未覆盖多行文本节点缩进；spec #42 Further Notes 要求 fixture 钉住，避免第二遍格式化叠加缩进）。录制管线把 SQL 段作为不透明文本交给 XML formatter，这一行为差异会直接进入录制真值。
- **detached 文档样式解析未证实**：临时 PSI 文件不挂项目 VFS，现有 spike 只在默认样式下一致，无法区分“读项目当前 CodeStyleSettings”与“退回全局默认”；Use tab / Tab size / Indent 翻转在临时文档与真实 mapper 之间是否逐字符一致，仍是未验证清单。若 detached 文档只读默认样式，非默认 XML/SQL 样式的等价性需要后续 spike 与专用 fixture。
- **锚定理由需要在新层序下重新成立**：旧 SQL-first 的两条理由（岛抽取锚定源文本、XML 回填锚定顶层元素）在 XML-first 结构下要改由“SQL 段替换保持标签 token 序列守恒、段边界沿用 XML 嵌套”来保证；段级失败隔离替代语句级 all-or-nothing 是后续 ticket 的实现决策，本 ADR 只定方向，不承诺失败粒度的具体形态。
- **录制管线自身是真值源**：其偏差会被后续重录的 golden 继承。因此 #43 用已正确支持的 Pure SQL Statement 用例，把录制结果与当前插件输出逐字符对齐；不一致时修管线而不是改断言。

### 拒绝的备选

- **保留 SQL-first，只把 Boundary Layout 缩进改成 tab / 读样式快照**：标签独占一行、深度 × 缩进等规则仍是第三套排版，改 IDEA 配置无法对齐，spec 要消除的根因还在。
- **保留 Boundary Layout 作为 SQL Layer 内部布局**：与 §1 标签排版权威唯一直接矛盾，两套标签布局会在层间叠加，空白所有权（ADR-0012）无法归一清。

## 不变量影响

- 一次格式化一个撤销单位、后台执行且可取消、非 Mapper XML 零副作用、`#{}` / `${}` 逐字符保留、OGNL 属性值一字不改、`<include>` 不展开、CDATA 原样、实体不双重转义：不变。
- **被 [ADR-0024](0024-scope-first-entity-decode-sql-text-mask.md) 部分取代（实体不变量 / 全文件成本假设）**：本条旧文“实体不解码”中，可解码运算符实体 `&lt;` / `&gt;` / 裸 `&amp;` 已由 #52 取代为“解码进 SQL 引擎 + 按 token 还原原拼写”；其余实体（引号 `&quot;` / `&apos;`、数字实体、自定义实体、第二级转义）仍不解码、不双重转义。取代边界、保护面与代价见 ADR-0024 §2 与 [ticket-52 完工报告](../reports/ticket-52-completion-report.md) §5.1。
- 失败默认“原文落地、不写半个岛”的总契约不变；失败粒度从语句级收窄到段级的调整属后续 ticket，本 ADR 不实现。
- 本票不改动生产 seam 层序：`MapperXmlFormatter.format` 仍是 ADR-0010 §5 的 SQL-first 旧序，待 #44/#45 按 §2 反转。

## 测试指向

- 录制管线（测试源码，不调用生产排版编排器）：`src/test/kotlin/io/github/shuora/mybatissqlformatter/recording/RecordingPipeline.kt`；Base Column 推导与占位符往返：同包 `RecordingBaseColumn.kt`、`RecordingPlaceholderMask.kt`。
- 基线报告：`build/reports/recording-baseline/report.txt`（每用例 `truth.xml` / `plugin.xml` / `diff.txt` / `meta.txt`），一条命令复现：
  `/home/shuora/.cache/msf-agent/bin/gw cleanTest test --tests '*RecordingBaselinePlatformTest' -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6`
- Pure SQL 无偏差证据：`crlf-plain-select`、`dialect-mysql-limit-backticks`、`dialect-postgresql-cast-ilike` 在 SQL 支持的平台上，录制真值 == 插件当前输出 == 已捕获的真实链路 `expected.xml`，逐字符一致。
- 后续 ticket：#44/#45 反转生产层序并移除 Boundary Layout；#46/#47 落地注释 / `<bind>` / 段级失败隔离与结构用例；#48 按本管线重录全部 golden（含 `dynamic-*`，不直接改断言迁就旧输出）。

## 未验证 / 留给后续

- 平台 XML formatter 对多行 SQL 文本节点的缩进行为：待 fixture 钉住（spec #42 Further Notes 点名事实）。
- detached 临时文档对项目当前 CodeStyleSettings（含 tab / 缩进宽度翻转）的读取路径：待 spike 复核。
- XML-first 结构下段替换的标签 token 守恒、段级失败隔离语义与性能粒度曲线：#44–#48。

## 相关位置

- 规格：`/home/shuora/msf-spec42-notes/spec-42.md` §Implementation Decisions、§Testing Decisions、§Further Notes；ticket：`tickets/43.md`。
- 研究：`docs/research/spike-temp-xml.md`（临时 XML 文档行为与未验证清单）、`docs/research/evidence/perf-iu-2000-*.txt`（XML reformat 成本归因，ADR-0018）。
- 上游 ADR：ADR-0010 §5（作废层序）、ADR-0016（作废 Boundary Layout）、ADR-0006 / ADR-0012 / ADR-0015 / ADR-0018 / ADR-0019（保留契约）。
