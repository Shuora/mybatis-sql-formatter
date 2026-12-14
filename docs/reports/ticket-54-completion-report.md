# Ticket #54 完工报告：收口集成分支（性能测量 / 全量重录 / ADR-0024 / 插件验证 / 回归门）

## 1. 结论

- 分支：`ticket/54-closing`
- Worktree：`/home/shuora/.cache/msf-agent/wt/54`
- 开工基线：`integration/mybatis-sql-formatter` @ `86172b8`
- 最终 integration tip：`4c9e4e01c7ddff5cf4dcf1a0f6b8121d32fb70f5`（在 `ad7385d` 之后合入 #50 XML subtree ElementKey re-anchor，commit `6019d6a`；此前依次合入 #53 signature 失败显式化、#50 ElementKey helper、#51 equal-shift 兜底诊断、#52 EntityGuard 失败隔离与文档修正）
- 分支基线 / 最终 integration tip：`4c9e4e01c7ddff5cf4dcf1a0f6b8121d32fb70f5`（从本票上一文档提交 `e3ad35a` fast-forward 到该 tip，未另建合并提交；本报告与最终证据是 tip 之上的最后一个文档提交，最终 commit sha 见向 organizer 的汇报；**未 push 远端、未关 GitHub issue**）
- 状态：八项验收在最终 tip `4c9e4e0` 口径下复测完毕；IC 407 tests / 0 failures，IU 407 tests / 2 个基线既有失败；Plugin Verifier IC/IU 均 Compatible、0 compatibility problems；49 例 golden 录制基线已重跑且 checked-in `expected.xml` 未被本票改写。
- 本票未改生产代码；合并进来的 #50/#51/#52 生产改动属于各自 ticket，不在 #54 改动清单内。

## 2. 合并与冲突

| 步骤 | 结果 |
| --- | --- |
| 从 `86172b8` 先合并本地 integration `b2bd907` | 无冲突；合并提交 `0b39507` |
| 再合并 tip `ad7385d` | 无冲突；合并提交 `36a774b` |
| 收口后追加修复：合并最终 tip `4c9e4e0`（含 `6019d6a`） | 无冲突；fast-forward 到 `4c9e4e0`，未另建合并提交 |
| 冲突文件 | 无；解决口径“保留 integration 生产行为 + 本票文档 / 证据”在本次未触发冲突 |
| 最终 tip 测试口径 | IC/IU 全量、golden 录制、Plugin Verifier、perf 探针均在 `4c9e4e0` 上重跑 |

## 3. 验收对照表（issue #54 八项）

| # | 验收项 | 结果 | 证据 / 位置 |
| --- | --- | --- | --- |
| 1 | 性能测量：WholeFile 冷/热、237 行 Regions 选区冷/热 | 完成，达标 | `docs/research/evidence/perf-54-988-scope-timing.txt`；探针 `src/test/kotlin/io/github/shuora/mybatissqlformatter/perf/ClosingRegressionPerfProbeTest.kt` |
| 2 | #53 ≥50% 复测：XML_HOST / XML_REFORMAT 改前改后 A/B | 完成，IU 达标；收益边界如实记录 | `docs/research/evidence/perf-54-988-mask-comparison.txt`；ADR-0024 §3 / §代价与风险 |
| 3 | 全量 golden 重录核查；不擅自 bless | 完成；49 例分类清单见 §5；checked-in expected 无 git diff | `docs/research/evidence/golden-recording-54.txt`；`build/reports/recording-baseline/`（build 目录 gitignore） |
| 4 | ADR-0024 收口决策；ADR-0023 反向收窄注记；GLOSSARY 词条 | 完成 | `docs/adr/0024-scope-first-entity-decode-sql-text-mask.md`、`docs/adr/0023-xml-authoritative-layout-and-layer-reversal.md`、`GLOSSARY.md` |
| 5 | verifyPlugin IC + IU 双平台；PASS 行原文进文档 | 完成；exit 0，均 Compatible，0 compatibility problems | `docs/research/plugin-verification.md` §11；`docs/research/evidence/plugin-verification-54-*-verdict.txt` |
| 6 | 回归门核查：幂等 / 取消 / 单步 undo / MBC / 非 Mapper XML / dialect / entities | 完成；两个基线失败单列、出处清楚 | `docs/research/evidence/regression-gate-54.txt`；`docs/research/evidence/test-final-ic-summary.txt`、`test-final-iu-summary.txt` |
| 7 | 手动验证文档 | 完成；headless 未执行 GUI 点击，步骤与预期观察点可复现 | `docs/reports/ticket-54-manual-verification.md` |
| 8 | 完成报告 | 本文件 | `docs/reports/ticket-54-completion-report.md` |

## 4. 最终 tip 测试与性能数字

### 4.1 全量测试（最终 integration tip `4c9e4e0`）

| 平台 | 命令 | suites | tests | failures | errors | skipped | 证据 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| IC（默认 `/home/shuora/.local/ide-ic`，无 Database Tools，SQL Layer 缺席降级） | `gw test` | 76 | **407** | **0** | 0 | 0 | `docs/research/evidence/test-final-ic-summary.txt` |
| IU（`-PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6`，DatabaseTools + 真实 SQL formatter） | `gw test -PplatformPath=...IU-2026.2.6` | 76 | **407** | **2** | 0 | 0 | `docs/research/evidence/test-final-iu-summary.txt` |

407 = 上一 `ad7385d` 口径 406 + #50 收口后追加的 outside-block continuation-indent 平台回归 `SelectionFormattingPlatformTest.testRegions_outsideStatementContinuationIndent_isByteForByteUnchanged`；探针测试方法数未新增，仅在既有 `ClosingRegressionPerfProbeTest` 内补了未选顶层元素逐字节断言。

IU 两个失败均为基线既有、非 #54 回归，出处为 #49 之前基线 `a8a7d8c` 的 IU 对照（`docs/reports/ticket-52-completion-report.md` §3 记录同样两项长期失败）：

1. `UndoGranularitySpikeTest#testPlatformReformatCode_oneUndoStep_restoresOriginal`：期望 1 个撤销步，实际 2；headless undo-manager 恢复 caveat，沿用 ADR-0008 未在本票修。
2. `TempXmlFragmentFormatTest#testNestedDynamicTagsMatchRealMapperWithDoctype`：detached 合成 `<root>` fragment 与真实 Mapper fragment 换行布局差异；早前票 detached XML 范围，本票未改。

### 4.2 选区 / WholeFile 计时（IU，988 行 Oracle fixture，探针口径与 #30/#36/#53 一致：1 次冷 pass、2 次未计时预热、5 次计时热 reps，tracer reps 间 reset，断言第二遍幂等）

| 路径 | 冷首 pass | 热 median | 热 worst | 门槛 | 结论 |
| --- | --- | --- | --- | --- | --- |
| WholeFile | 2798 ms | 395 ms | 484 ms | 冷 / 热 ≤ 6 s | Pass |
| Regions（`selectOrdQueryDao`，24–260 行，237 行） | 487 ms | 252 ms | 527 ms | 冷 < 2 s，热 < 1 s | Pass |
| 第二遍幂等 | — | — | — | byte-for-byte 稳定 | Pass（`idempotent=true` 两路径） |
| 选区外顶层元素 | — | — | — | 未选块逐字节等于输入 | Pass（探针 IU 绿，`6019d6a` 回归） |

Raw 分段记录与 dominant segment 说明：`perf-54-988-scope-timing.txt` §Raw probe record / §Targets and verdict。

### 4.3 SQL 文本遮罩 A/B（IU，同 fixture、同最终 commit；累积毫秒为计时窗内 6 次 XML Layer 调用合计）

| 段 | Before（mask off） | After（mask on） | 降幅 |
| --- | --- | --- | --- |
| XML_HOST | 774 ms（129.0 ms/call） | 125 ms（20.8 ms/call） | **-83.9%** |
| XML_REFORMAT | 751 ms（125.2 ms/call） | 114 ms（19.0 ms/call） | **-84.8%** |
| XML_PSI_CREATE | 19 ms（3.2 ms/call） | 9 ms（1.5 ms/call） | -52.6% |
| XML_BACKFILL | 8 ms（1.3 ms/call） | 6 ms（1.0 ms/call） | -25.0% |
| XML_HOST + XML_BACKFILL | 782 ms | 131 ms | **-83.2%** |
| SQL_REFORMAT（SQL Layer，不受遮罩影响） | 648 ms / 1062 island calls | 476 ms / 1062 island calls | -26.5% |
| Plan wall median | 421 ms | 242 ms | -42.5% |
| Plan wall worst | 522 ms | 266 ms | -49.0% |

- 命中资格岛：119 个多行岛（141 个语句元素；其余为 `<if>` / `<foreach>` / `<where>` / `<trim>` 内动态子节点文本）。
- 结论：IU 参考平台上 XML Layer 降幅满足 spec #49 §9 ≥50% 目标。端到端 wall 降约 43%，因为 SQL Layer `SQL_REFORMAT` 仍占主导且遮罩不触及它；`SQL_REFORMAT` 两次 A/B 间的摆动是 JIT / island-call 噪声，不是遮罩效果。
- 边界：遮罩收益只在 SQL 可用、且 XML host 成本由密集 SQL 叶子文本驱动的平台成立；IC 缺席降级腿上 XML Layer 以标签 / 属性排版为主，遮罩去掉的时间很少。未为达标放宽遮罩资格。

### 4.4 N3：#53 基线 `lines=989` 与当前 988 行 fixture 差异

`docs/research/evidence/perf-53-988-baseline.txt` 记录 `lines=989`，而当前 fixture 与 #53 after 记录为 988 行。基线探针跑的是脱敏重建前一版 fixture（或尾空行 / CRLF 计数口径不同）；原始 Oracle Mapper 不在本环境，fixture 只重建结构、嵌套深度、岛数量与文本密度，不复现原始 token 库存。因此 **#53 基线毫秒数仅方向性参考**，不与 #54 after 毫秒逐毫秒对比；#54 遮罩 A/B 两侧都跑当前 988 行 fixture 与当前 commit，降幅内部可比。说明原文：`perf-54-988-scope-timing.txt` §Baseline cross-reference caveat。

### 4.5 Plugin Verifier（最终 tip）

命令：`/home/shuora/.cache/msf-agent/bin/gw verifyPlugin`；IPGP 2.20.1，Plugin Verifier 1.411，JDK 25.0.5.1+2；目标 IDE 为 build.gradle.kts `pluginVerification.ides` 固定本地 IC + IU 2026.2.6（build 262.13037.15）。

| IDE | Verdict 原文 | Compatibility problems | Deprecated | Structure warning | Verifier 耗时 |
| --- | --- | --- | --- | --- | --- |
| IC 262.13037.15 | `Compatible. 2 usages of deprecated API. 1 plugin configuration defect` | 0 | 2（沿用 §4.2 既有两条 `CodeStyleSettingsManager.getCurrentSettings()`） | 1（沿用 §4.3 optional-depends config-file 接受偏差） | 6 m 37 s 314 ms |
| IU 262.13037.15 | `Compatible. 2 usages of deprecated API. 1 plugin configuration defect` | 0 | 2（同上） | 1（同上） | 4 m 7 s 785 ms |

报告目录无 `compatibility-problems`、`internal-api-usages`、`override-only-api-usages`、`non-extendable-api-usages`、`experimental-api-usages`、`scheduled-for-removal-api-usages` 条目。PASS 行原文：`docs/research/plugin-verification.md` §11。

## 5. Golden 重录清单（49 例，IU 录制基线）

录制命令：`gw test --tests "*RecordingBaselinePlatformTest" -PplatformPath=...IU-2026.2.6`；BUILD SUCCESSFUL；`src/test/testData/golden/**/expected.xml` git diff 为空。

### 5.1 truth != plugin：早前票 pipeline / 结构缺口，#54 不 bless、不改写 expected

| Case | 归属 / 说明 |
| --- | --- |
| `xml-double-escaped-entity` | 实体 / 第二级转义保护链的早前 pipeline 缺口；#52 隔离 Guard 失败但未重写该 golden truth |
| `xml-entities-preserved` | 同上，实体 preservation 参考片段与当前真实链路存在结构差异 |
| `xml-sql-island-preserved` | SQL 岛 preservation 参考片段与当前真实链路存在结构差异 |

### 5.2 expected != truth：checked-in expected 滞后于录制 truth，属早前排版漂移，#54 不重录

| Case | 说明 |
| --- | --- |
| `placeholders-preserved` | 占位符守恒；expected 与 truth 的 SQL 续行缩进 / 标签布局差异，早前 #45/#51 触碰范围 |
| `xml-attributes-wrap` | XML 属性换行布局漂移 |
| `xml-blank-lines` | XML 空行 / 标签布局漂移 |
| `xml-comment-placement` | XML 注释位置布局漂移 |
| `xml-nested-dynamic-tags` | 嵌套动态标签布局漂移；与基线失败 `TempXmlFragmentFormatTest` 同属 detached fragment 范围 |

其余 41 例 truth == plugin 且 expected == truth；`truth==plugin` 合计 46 例。分类原始表：`docs/research/evidence/golden-recording-54.txt`。

## 6. 收口决策与失败类别

### 6.1 ADR-0024 记录的决策

- **Scope 先行**：选区在任何 formatter 运行前解析为一等 `FormattingScope`；WholeFile 排全文，Regions 只排选中 Minimal Complete Element 子树；ElementKey 在两处于当前文本 / 当前 Document 重新锚定——XML Layer subtree 块定位按 Key 重查当前元素，替换计划落到当前块区间；XML Layer 锚不上时保留原块并报 `BACKFILL_MISMATCH`，不把替换片段拼到相邻未选元素，也不回退整文件替换（修复 `6019d6a`）。
- **实体解码回写（部分取代 ADR-0023，非全部作废）**：进 SQL engine 前只解码白名单运算符实体 `&lt;` / `&gt;` / 裸 `&amp;`；backfill 按同一次 token 扫描的 per-token 原拼写表还原实体拼写，XML 文本层仍看到源实体。引号实体、数字 / 自定义实体、第二级转义、字符串 / CDATA / 注释内实体仍不解码、不双重转义。ADR-0023 对应行已加收窄注记并反向链接 ADR-0024 与 `docs/reports/ticket-52-completion-report.md` §5.1。
- **WholeFile SQL 文本遮罩**：只遮罩多行岛内部，保留边界空白；Regions 路径不遮罩；哨兵库存不往返时返回 null，按整岛 fail-safe 不写半个还原岛。
- **N1（显式产品决策，不是遗漏）**：`<include>` 不展开的既有不变量延伸到 scope 判定——scope 只按被选中语句的 ElementKey 判定；选中语句通过 `<include>` 引用的未选 `<sql>` 共享片段保持原文，选区不连带补排共享片段。插件不做 MyBatis 运行时片段解析，也不在选区边界外读取或内联被引用片段。
  - **待确认**：若 issue #49 或 #54 验收实际上要求选区连带共享片段，需要先决定 `<include>` 展开与片段作用域规则；ADR-0024 当前记录的是“不连带”，请在 integration 前反馈是否需要反转该决策。

### 6.2 失败类别（闭合枚举，最终 tip `4c9e4e0`）

`src/main/kotlin/io/github/shuora/mybatissqlformatter/failure/FailureCategory.kt`：

`SQL_UNAVAILABLE`、`SQL_PARSE_FAILED`、`BACKFILL_MISMATCH`、`ENTITY_GUARD_FAILED`、`XML_FRAGMENT_FAILED`、`MALFORMED_DOCUMENT`、`DEFERRED_CONTENT`、`INTERNAL_ERROR`。

其中 `ENTITY_GUARD_FAILED` 由 #52 落地：Guard 在平台 SQL formatter 前无法 tokenize 掩码岛或准备锚拼写表时，该岛整段保留并上报该类别；失败不波及兄弟岛，兄弟岛仍可独立 reform。ADR-0024 §2 已带上该类别与完整枚举指针。

## 7. 已知缺口与未决观察项

1. **两个基线 IU 失败**（§4.1）：未在 #54 修；不是本轮回归。
2. **三个 truth != plugin golden 缺口**（§5.1）：属早前票 pipeline / 结构范围；#54 不顺手 bless 或改写 expected。
3. **选区外续行缩进观察项：已由 #50 收口后修复，不再是开放观察项**。根因是 `XmlLayerFormatter.formatRegions` 复用了 selection pre-action 的 `blockStart/blockEnd` 过期偏移；选中块替换片段可能被拼到相邻未选元素上，压平其 SQL 续行缩进。修复 commit `6019d6a`（已合入 integration tip `4c9e4e0`）：XML Layer 也按 `ElementKey` 在当前文本重新锚定，找不到元素或区间越界 / 反转时保留原块并报 `BACKFILL_MISMATCH`。回归覆盖：
   - `SelectionFormattingPlatformTest.testRegions_outsideStatementContinuationIndent_isByteForByteUnchanged`（真实 IU host，未选兄弟语句续行缩进逐字节守恒）；
   - `ClosingRegressionPerfProbeTest` 内“所有未选顶层元素 block 逐字节等于输入”断言（988 fixture，IU 绿）。
4. **GUI 手动验证未执行**：headless 无 GUI；步骤、预期观察点与记录表见 `ticket-54-manual-verification.md`。
5. **Verifier 既有告警沿用**：2 条 deprecated `getCurrentSettings()` 与 1 条 optional-depends config-file structure warning，处置沿用 §4.2 / §4.3；本票未为消告警新增二级描述符或切换公开 API。
6. **性能边界**：遮罩降幅只在 SQL 可用 + 密集 SQL 叶子文本驱动 XML host 成本时成立；fixture 是脱敏重建，不复现原始 token 库存；#53 基线毫秒仅方向性参考（§4.4）。
7. **未做发布期动作**：未签名插件、未上传 Marketplace、未验证 2026.2 之外的平台版本、未跑 macOS / Windows 运行时。

### 7.1 收口后追加修复记录（#54 报告跟踪，修复归属 #50）

| 项 | 记录 |
| --- | --- |
| 修复归属 | ticket #50，commit `6019d6a396a7342df9e436b5ac07a14f5a7b7350`，合入 integration tip `4c9e4e01c7ddff5cf4dcf1a0f6b8121d32fb70f5` |
| 触发原因 | #54 探针曾观察到选区外后缀岛续行缩进变化；定位为 XML Layer Regions 块定位使用过期 pre-action 偏移，而非 SQL out-of-scope 分支问题 |
| 修复内容 | `XmlLayerFormatter.formatRegions` 解析当前文本的顶层元素并按 `ElementKey` 重查；当前匹配缺失 / 越界 / 反转时保留原块并上报 `BACKFILL_MISMATCH`，不再复用过期 `blockStart/blockEnd` 拼接替换片段 |
| 证据 | 回归测试与探针断言见 §7 第 3 条；最终 tip IC 407/0、IU 407/2（两个基线失败与本修复无关）；性能与遮罩 A/B 已在 `4c9e4e0` 重跑，见 §4.2 / §4.3 |
| 本票约束 | #54 未直接改生产代码；该修复由 #50 分支合入 integration，#54 仅跟踪文档、证据与最终 tip 复测口径 |

## 8. 本票文件清单

### 8.1 新增

```
src/test/kotlin/io/github/shuora/mybatissqlformatter/perf/ClosingRegressionPerfProbeTest.kt
docs/adr/0024-scope-first-entity-decode-sql-text-mask.md
docs/reports/ticket-54-manual-verification.md
docs/reports/ticket-54-completion-report.md
docs/research/evidence/perf-54-988-scope-timing.txt
docs/research/evidence/perf-54-988-mask-comparison.txt
docs/research/evidence/golden-recording-54.txt
docs/research/evidence/regression-gate-54.txt
docs/research/evidence/test-final-ic-summary.txt
docs/research/evidence/test-final-iu-summary.txt
docs/research/evidence/plugin-verification-54-IC-verdict.txt
docs/research/evidence/plugin-verification-54-IC-dependencies-excerpt.txt
docs/research/evidence/plugin-verification-54-IC-telemetry.txt
docs/research/evidence/plugin-verification-54-IU-verdict.txt
docs/research/evidence/plugin-verification-54-IU-dependencies-excerpt.txt
docs/research/evidence/plugin-verification-54-IU-telemetry.txt
docs/research/evidence/plugin-verification-54-deprecated-usages.txt
docs/research/evidence/plugin-verification-54-structure-warnings.txt
```

### 8.2 修改

```
docs/adr/0023-xml-authoritative-layout-and-layer-reversal.md   # 实体不变量收窄注记 + 0024 / ticket-52 反向链接
docs/research/plugin-verification.md                            # §11 #54 最终 tip 复验记录与 PASS 行原文
GLOSSARY.md                                                     # SQL 文本遮罩词条；Scope 措辞与代码核对
```

### 8.3 未交付 / gitignore

- `build/`（Verifier HTML 报告、JUnit XML、录制 truth/plugin 副本、探测 dump）不入库。
- `/home/shuora/.cache/msf-agent/scripts/t54/` 为本票运行脚本，在仓库外，不进 git。
- 未提交任何 Main 仓库 scratch、debug dump 或临时日志。

## 9. 约束遵守

- 未 push 远端；未关闭 issue #54（以及父 issue #49）。
- 原则上未改生产代码；早先探针暴露的选区外缩进问题由 #50 commit `6019d6a` 在 integration `4c9e4e0` 修复并加回归，#54 未直接改生产代码。
- 未重录或 bless 任何 checked-in golden `expected.xml`。
- 本报告数字、verdict 与证据均来自最终 integration tip `4c9e4e0` 后的本地运行；build 目录内原始报告路径见 `docs/research/plugin-verification.md` §10 与 §11。
