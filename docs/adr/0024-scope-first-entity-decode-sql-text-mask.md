# 0024 Formatting Scope 先行、实体解码回写、WholeFile SQL 文本遮罩（spec #49 三个收口决策；部分取代 ADR-0023）

Issue: #54（parent #49，spec “收口：性能 + 全量重录 + 插件验证（A+B+C 集成）”）
Status: Accepted
日期：2026-12-14 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/54` ｜ 分支：`ticket/54-closing`
上游：[ADR-0023](0023-xml-authoritative-layout-and-layer-reversal.md)（XML 标签排版权威唯一、层序反转）、[ADR-0017](0017-selection-minimal-complete-element.md)（Minimal Complete Element）、[ADR-0015](0015-placeholder-preservation.md)（占位符哨兵守卫）、[ADR-0016](0016-dynamic-statement-islands.md)（岛边界与 `<include>` 不展开）、[ADR-0019](0019-idempotency-release-gate.md)（第二遍幂等）

## 背景与约束

spec #49 把三件实现决策挂在 XML-first 结构（ADR-0023）之上，分别落在 #50 / #52 / #53，收口票 #54 定稿为一篇 ADR：

- **A — Formatting Scope 先行（#50）**：选区必须在任何 formatter 运行之前解析为一等排版范围；XML Layer、SQL Layer 与替换计划共用同一个 scope，不能“先排全文、再挑选区”。
- **B — 实体解码回写（#52）**：ADR-0023 保留的“实体不解码也不双重转义”不变量在可解码运算符实体上与 Oracle / NetSuite 真实链路冲突：未解码的 `&lt;` / `&gt;` / `&amp;` 被 SQL parser 拆成 `&` + 名称 + `;` 多个 token，token 锚定回填失败、整岛保留原文。
- **C — WholeFile SQL 文本遮罩（#53）**：密集 Mapper 的 XML Layer 成本被长 SQL 文本叶子主导；在 XML host 看到 body 之前把符合条件的岛内部换成短哨兵、host 排好标签布局后逐字还原，以压低 XML_HOST / XML_REFORMAT 成本。

约束：本票原则上不改生产代码；只记录决策、证据与边界。一次格式化仍是一个编辑事务、一个撤销单位、后台可取消（ADR-0008 / ADR-0018 不变）；非 Mapper XML 零副作用（ADR-0005）；占位符、OGNL 属性值、标签名与属性值字节守恒（ADR-0006 / ADR-0015）。

## 决策

### 1. Formatting Scope 先行：scope 是 seam 的一等输入，Regions 只排选中子树

- 无选区、caret、零长度选区，或选区只落在元素间空白 / prolog / 尾部等无法锚定的区域 → `WholeFile`；选区相交一个或多个顶层元素 → `Regions`（一组相交 Minimal Complete Element 的稳定 `ElementKey` 与原始 block 范围）。
- `Regions` 走 XML subtree path：选中元素先按自身 leading 缩进去缩进成 column-zero fragment 交给 host，回填后加回原前缀；SQL Layer 按 owning `ElementKey` 只 reform scope 内岛，scope 外语句保留 XML Layer body 与原始岛文本。
- ElementKey 在**两处**于当前文本 / 当前 Document 重新锚定：(a) XML Layer subtree 块定位——不再复用 selection 解析时的 pre-action `blockStart/blockEnd` 过期偏移，而是在当前 XML Layer 输入上按 `ElementKey` 重新查找顶层元素；(b) 替换计划——锚定结果落到当前 Document 的当前块区间。XML Layer 按 Key 找不到元素、或重锚区间越界 / 反转时，**保留原块原文 + 报 `BACKFILL_MISMATCH`**，不把替换片段拼到相邻未选元素上，也不回退整文件替换（spec #49 §8；实现修复 `6019d6a`，回归 `SelectionFormattingPlatformTest.testRegions_outsideStatementContinuationIndent_isByteForByteUnchanged` 与探针外块逐字节断言）。
- 续行缩进 = Base Column + formatter 相对缩进的等量平移，不逐行重算（沿用 ADR-0023 §3 与 #51 equal-shift）。

**显式边界（N1，产品决策而非遗漏）**：`<include>` 不展开的既有不变量（ADR-0016 保留部分）延伸到 scope 判定——scope 只按被选中语句的 `ElementKey` 判定；选中语句通过 `<include>` 引用的未选 `<sql>` 共享片段保持原文，选区不连带补排共享片段。插件不做 MyBatis 运行时片段解析，也不在选区边界外读取或内联被引用片段。

### 2. 实体解码回写取代 ADR-0023 的“实体不解码”不变量（部分取代，不是全部作废）

- 进入 SQL engine 之前，只把白名单运算符实体 `&lt;` / `&gt;` / 裸 `&amp;` 解码为 `<` / `>` / `&`；backfill 按 Guard 同一次 token 扫描得到的 per-token 原拼写表还原实体拼写，XML 文本层看到的仍是源实体，不会把解码后的 `<` / `>` / `&` 写回 Mapper。
- **取代边界**：`&quot;` / `&apos;`、数字实体、自定义实体、第二级转义（`&amp;lt;` 这类 `amp` 紧随第二个实体形态）以及字符串字面量 / CDATA / XML 注释内的实体，仍不解码、不双重转义；第二级转义岛整段 `preserveVerbatim`，不参与 formatter 空白锚定，以保住第二遍幂等（ADR-0019）。
- **失败隔离（#52 落地，最终 tip `4c9e4e0` 保留）**：Entity Guard 在平台 SQL formatter 之前无法 tokenize 掩码岛、或无法准备锚拼写表时，该岛整段保留并上报 `FailureCategory.ENTITY_GUARD_FAILED`；失败不波及兄弟岛，兄弟岛仍可独立 reform。其余用户可见失败类别沿用闭合枚举：`SQL_UNAVAILABLE`、`SQL_PARSE_FAILED`、`BACKFILL_MISMATCH`、`XML_FRAGMENT_FAILED`、`MALFORMED_DOCUMENT`、`DEFERRED_CONTENT`、`INTERNAL_ERROR`。
- 与 ADR-0023 的关系：ADR-0023 第 71 行“实体不解码也不双重转义：不变”中，**可解码运算符实体**这一部分被本 ADR §2 取代；“不双重转义”与其余实体的原始拼写守恒仍然成立。ADR-0023 已加反向链接注记。

### 3. WholeFile SQL 文本遮罩：只遮罩内部、保留边界空白、资格收窄到多行岛

- WholeFile XML host 解析 body 前，每个符合条件的多行 SQL Island **内部**替换为短哨兵；host 按标签排好布局后，捕获的岛内部逐字还原。岛的 leading / trailing 边界空白原地保留，同一处空白在遮罩前后继续决定 inline vs own-line 布局。
- 遮罩只作用于 WholeFile 路径；Regions 选区路径不遮罩（spec #49 §7：选区路径保留原始 SQL 文本，子树 host 直接在其上运行）。
- **资格收窄**：只有岛内部已含换行的多行岛进入遮罩；inline 岛与 own-line 单行岛保持原文。理由见 §代价与风险：真实 XML host 会顺带折叠 SQL 文本叶子的空白，单行岛若已被 SQL engine 判为规范，按哨兵目标切片重建会保留源多空格间距、复现不出未遮罩 WholeFile 产出的 host 折叠间距；单行叶子逐字守恒才能同时复现两个 host 决策。
- 恢复契约：哨兵库存不往返（缺失、重复、重号或替换后残留哨兵）时返回 `null`，XML Layer 让 token 锚定回填安全失败，不写半个还原岛。

## 替代方案

- **Scope 维持旧的“整文件先排、再挑选区切片”**：选中元素之外的字节会被整文件 host 重写，偏移在 XML Layer 后失效；与“选区外不动”和 ElementKey 重新锚定的目标直接冲突。否决。
- **实体继续不解码（保留 ADR-0023 原样）**：Oracle / NetSuite 上实体被拆成多 token，锚定失败只能整岛保留，SQL 重排无法落地；与 spec #49 §2 的真实链路目标冲突。否决。
- **用标识符哨兵伪装 `<>`，不解码**：哨兵会把真实运算符伪装成别名或普通标识符，可能引入 SQL 语法错误或改变格式化语义；解码后 engine 看到真实运算符，锚定失败仍按旧 fail-safe 保留整岛。否决。
- **遮罩全部岛（含单行）**：单行叶子的 host 边距换行与空白折叠无法被哨兵复现，放宽资格会带来布局漂移；该漂移由 `SqlTextMaskLayoutNeutralityPlatformTest`（49 个 golden 布局中性校验）守门。否决。
- **WholeFile 不遮罩**：密集 Mapper 的 XML_HOST / XML_REFORMAT 成本压不下来，spec #49 §9 的 XML Layer 降幅目标无法达成。否决。

## 代价与风险

- **遮罩收益有平台与密度边界**：遮罩只在 XML host 成本由密集 SQL 叶子文本驱动、且 SQL 引擎可用的平台上换回 wall time。SQL 缺席的降级平台上 XML Layer 以标签 / 属性排版为主，遮罩去掉的时间很少；脱敏 fixture 重建了结构、嵌套深度、岛数量与文本密度，但不复现原始 1139 / 639 / 329 / 8 token 库存。#54 在 IU 参考平台复测（最终 tip `4c9e4e0` 口径）：XML_HOST -83.9%、XML_REFORMAT -84.8%、XML_HOST+BACKFILL -83.2%，端到端 plan wall 中位 -42.5% / 最差 -49.0%（SQL Layer 的 `SQL_REFORMAT` 占主导且不受遮罩影响）；证据：`docs/research/evidence/perf-54-988-mask-comparison.txt`。未为达标放宽遮罩资格。
- **实体解码的保护面收窄**：白名单只有 `lt` / `gt` / `amp`；其余实体仍是回填保护锚点。第二级转义岛保留源布局而非强行重排，是因为真实 SQL parser 会把 `&amp;lt;` 这类 malformed 片段拆成不稳定 token 序列，两遍之间续行缩进不一致会破坏幂等；保留源布局比重排非法 SQL 片段更安全。
- **Recording truth 与插件输出的既有结构差异不在本 ADR 收口**：`xml-attributes-wrap`、`xml-comment-placement`、`xml-blank-lines`、`xml-nested-dynamic-tags` 等参考片段与当前真实链路的续行缩进 / 标签布局差异，以及实体 / SQL 岛 preservation 相关 pipeline 偏差，属早前票（#44–#48 / #51）已知缺口；#54 不顺手 bless，清单与归属见 `docs/reports/ticket-54-completion-report.md` §golden。
- **scope 不连带共享片段是有意边界**：被选中语句引用的未选 `<sql>` 保持原文；若后续验收要求选区连带共享片段，需要先决定 `<include>` 展开与片段作用域规则，本 ADR 不隐含该方向。

## 不变量影响

- 一次格式化一个撤销单位、后台执行且可取消、非 Mapper XML 零副作用、`#{}` / `${}` 逐字符保留、OGNL 属性值一字不改、`<include>` 不展开、CDATA 原样：不变。
- 实体不变量按 §2 收窄：可解码运算符实体“解码进引擎 + 按 token 还原原拼写”；其余实体 raw、不双重转义。
- 遮罩不改变 token 守恒、占位符守恒与第二遍幂等；遮罩 / 还原失败按整岛 fail-safe，不写半个岛。
- Regions 路径不遮罩 SQL 文本；scope 外语句的标签布局与岛文本保持 XML Layer / 原始字节。

## 测试指向

- Scope：`selection/ScopedFormattingSeamTest`（纯 seam，只断言外部行为）、`selection/SelectionFormattingPlatformTest`（选区扩展、单撤销、外部块守恒）、`entry/PlatformRewrittenDocumentReanchorPlatformTest`（ElementKey 当前 Document 重新锚定）。
- 实体：`entities/EntityGuardPureTest`（解码 / 拼写还原 / 第二级转义 / 字符串与 CDATA 保护）、`entities/EntityGuardPlatformTest`（IU 八方言矩阵 + Oracle 988 fixture 真实链路）、`backfill/EntitiesCdataDoctypeBackfillTest`。
- 遮罩：`xml/SqlTextMaskerTest`、`xml/SqlTextMaskLayoutNeutralityPlatformTest`（49 golden 布局中性）、`perf/WholeFileSqlMaskPerfProbeTest`、`perf/ClosingRegressionPerfProbeTest`（#54 冷 / 热、选区与遮罩 A/B 证据）。
- 性能口径与原始记录：`docs/research/evidence/perf-54-988-scope-timing.txt`、`docs/research/evidence/perf-54-988-mask-comparison.txt`。
- 实体决策实现落点与未决项：`docs/reports/ticket-52-completion-report.md` §5。

## 未验证 / 留给后续

- detached 临时文档对项目当前 CodeStyleSettings（tab / 缩进宽度翻转）的读取路径：沿用 ADR-0023 未验证清单，未在本 ADR 覆盖。
- 遮罩在 SQL 缺席平台上的小幅开销与收益曲线：仅在 IU 参考平台测过 XML Layer 降幅；IC 降级 leg 的数字方向性参考见 `perf-53-988-*.txt` 与本 ADR §代价与风险。
- Recording truth 与插件输出的剩余结构差异：早前票范围，#54 不重录、不 bless。

## 相关位置

- 规格：spec #49（issue #49）；收口验收：issue #54。
- 上游 ADR：ADR-0023（部分取代：可解码运算符实体不变量 / 全文件成本假设）、ADR-0017、ADR-0015、ADR-0016、ADR-0019。
- 研究与证据：`docs/research/evidence/perf-54-988-*.txt`、`docs/research/evidence/perf-53-988-baseline.txt` / `perf-53-988-after.txt`、`docs/reports/ticket-52-completion-report.md`。
