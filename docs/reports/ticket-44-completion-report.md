# Ticket #44 完工报告：纯 SQL 语句标签排版归 XML，SQL 按 Base Column 落位

## 1. 结论

- 分支：`ticket/44-layer-inversion`
- Worktree：`/home/shuora/.cache/msf-agent/wt/44`
- 基线：`integration/mybatis-sql-formatter` tip `b6d0f4b5ed3e1775a0f262835a04bcf643afb5a8`，开工与收工均核对一致。
- 状态：本轮全部验证均用 `cleanTest test --rerun-tasks` 强制新鲜执行，避免 Gradle 测试缓存或旧报告掩盖结果。IU 聚焦 `MbcCoexistencePlatformTest` 3 tests / 0 failed；IU `RecordingPipelinePlatformTest` + `RecordingBaselinePlatformTest` 7 tests / 0 failed；三个必需 IU 类同 JVM 合跑 10 tests / 0 failed；再加 `XmlCodeStyleSnapshotPlatformTest` 同 JVM 合跑 12 tests / 0 failed；IU 直接 `.sql` 格式化比对 6 tests / 0 failed；IC 全量 392 tests / 0 failed。录制基线汇总：`Platform SQL support: true`、`Golden cases: 49`、`Consistent: 49`、`Inconsistent: 0`。未合并回集成分支。
- TDD 切片：
  1. `b448b04` — `XmlCodeStyle` / 快照 seam 增加 XML tab、tab size、indent。
  2. `31f6817` — XML Layer 先出标签布局，SQL Layer 在 XML 结果上只替换 SQL 文本段并按 Base Column 平移。
  3. `ad6f872` — 平台测试翻转 XML CodeStyle，证明下一次格式化立即读取 use-tab / tab size / indent。
  4. 本次收尾提交：XML-first `<sql>` 走共享 island reform；旧 Boundary Layout 与旧 dual-wrap 参考断言改为 #45 / 新录制真值契约；受影响 golden 用 #43 RecordingPipeline 真值刷新。

## 2. 反转后的编排调用图

```text
ReformatCodeEntryListener.handle
├─ CodeStyleSnapshotProvider.snapshots(project, file)
│  ├─ XmlCodeStyle(indentSize, useTab, tabSize)
│  └─ SqlCodeStyle(...)
├─ PureSqlStatementFormatter(TempSqlSqlIslandEngine(project), FailureSink)
└─ MapperXmlFormatter.format(original, snapshots.xml, snapshots.sql, sqlFormatter)
   ├─ XmlLayerFormatter(PlatformXmlFragmentHost(project), failureSink, progress)
   │  └─ TempXmlFragmentFormatter.format(project, fragment)   // 标签 / 属性 / 空行布局
   └─ PureSqlStatementFormatter.formatAfterXml(afterXml, sourceText, sqlStyle, xmlStyle, progress)
      ├─ collectRegions(xmlText) + collectRegions(sourceText)  // XML 结果区域对齐源区域
      ├─ DynamicStatementSplitter.split(...) / classify(...)
      ├─ Pure 且非 self-closing:
      │  ├─ SqlIslandReformer.reform(...) 或 reformBatch(...)
      │  │  └─ TempSqlSqlIslandEngine → TempSqlDocumentFormatter.format(project, detachedSql)
      │  └─ shiftToBase(...): Base Column = 父元素所在行缩进 + XmlCodeStyle.indentUnit()
      ├─ Dynamic / Rejected: 保留 XML Layer 的 target.body，不进入旧 Boundary Layout 重建
      └─ EOL 按 sourceText 主导 CRLF / LF 归一化
```

`FormatSession` 仍只包裹一个 plan-phase 进度检查点和一个 deferred `WriteCommandAction`；非 Mapper XML 在 detector gate 直接返回原文。

## 3. 样式快照新字段

### `XmlCodeStyle`

| 字段 | 默认值 | 来源 | 用途 |
| --- | --- | --- | --- |
| `indentSize: Int` | `4` | `CodeStyleSettings.getIndentSize(XmlFileType.INSTANCE)` | 非 tab 模式下一个缩进单位的空格数 |
| `useTab: Boolean` | `false` | `CodeStyleSettings.useTabCharacter(XmlFileType.INSTANCE)` | `indentUnit()` 为 tab 时输出 `"\t"` |
| `tabSize: Int` | `4` | `CodeStyleSettings.getTabSize(XmlFileType.INSTANCE)` | 快照保真；平台 XML formatter 自身仍按项目 CodeStyle 解释 tab 宽度 |

`XmlCodeStyle.indentUnit()`：`useTab == true` 返回单个 `\t`，否则返回 `indentSize` 个空格。SQL 段 Base Column = 父行缩进 + 这个单位；段内所有非空行共用同一 Base Column，不逐行重算。

### `CodeStyleSnapshotProvider`

- 每次 ReformatCode 都重新读取 `XmlFileType.INSTANCE` 的 indent size、tab size、use-tab character；不跨运行缓存。
- SQL dialect / SQL settings 仍按原每次运行读取。
- `XmlFileType` 使用 `com.intellij.ide.highlighter.XmlFileType`。

## 4. Golden 来源分类（最终核对：45 例 RecordingPipeline 真值对齐，4 例 XML seam 基线参考保留）

录制管线覆盖的 45 个 `expected.xml` 与本轮 fresh IU `build/reports/recording-baseline/<case>/truth.xml` 字节一致；这些 case 的 SQL 排版由平台 detached `.sql` 格式化器决定，XML 标签/空行/注释布局由平台 detached XML fragment 格式化器决定，RecordingPipeline 只做独立的 region carving、placeholder mask/restore 和 Base Column 平移，不调用 production orchestrator 重算输出。

以下 4 个 XML-only seam 参考用例不走 RecordingPipeline 的同一 body 契约，必须保留基线 `b6d0f4b5ed3e1775a0f262835a04bcf643afb5a8` 上的参考真值，不能用 RecordingPipeline truth 覆盖：

| Golden case | 保留基线参考的依据 |
| --- | --- |
| `xml-attributes-wrap` | `XmlLayerFormatterPlatformTest` 走真实 `PlatformXmlFragmentHost` / backfill seam，断言 XML Layer 对属性换行的参考输出 |
| `xml-blank-lines` | 同上：空行布局属于 XML Layer seam 参考，不是录制管线的 mapper body 契约 |
| `xml-comment-placement` | 同上：注释位置属于 XML Layer seam 参考 |
| `xml-sql-island-preserved` | 该用例断言 SQL island 非空白 token 逐字保留；SQL 换行/缩进口径不由本票 SQL Layer 重排 |

最终核对脚本 `wt44-check-final-goldens.sh` 的结果为：`truth-aligned: 45`、`truth-mismatch: -`、`truth-missing: -`、`baseline-seam-aligned: 4`、`baseline-seam-mismatch: -`。

## 5. 验证结果

### 5.1 实际执行命令与结果（fresh uncached）

所有命令都在 worktree `/home/shuora/.cache/msf-agent/wt/44` 内执行，并加 `--rerun-tasks`；否则 Gradle 测试缓存可能复用旧成功结果，旧 `build/reports/recording-baseline/report.txt` 也可能保留上一轮 IC / SQL-absent 运行的汇总。notes 脚本用 `ORG_GRADLE_PROJECT_platformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6` 传入平台路径，等价于命令行 `-PplatformPath=...IU...`，以避开 WSL 实参分裂。

| 验证 | 命令 | 新鲜结果数字 |
| --- | --- | --- |
| IU MBC 共存（分开跑） | `gw cleanTest test --rerun-tasks --tests "*MbcCoexistencePlatformTest*" -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6` | `BUILD SUCCESSFUL in 15s`；JUnit XML：1 suite，`tests=3 failures=0 errors=0 skipped=0`；类为 `MbcCoexistencePlatformTest`。日志：`/home/shuora/msf-spec42-notes/wt44-iu-mbc-fresh.log`，计数：`wt44-iu-mbc-fresh.count.txt`。 |
| IU 录制管线 + 基线（分开跑） | `gw cleanTest test --rerun-tasks --tests "*RecordingPipelinePlatformTest*" --tests "*RecordingBaselinePlatformTest*" -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6` | `BUILD SUCCESSFUL`；JUnit XML：2 suites，`tests=7 failures=0 errors=0 skipped=0`（Pipeline 6、Baseline 1）。`report.txt` 汇总：`Platform SQL support: true`、`Golden cases: 49`、`Consistent: 49`、`Inconsistent: 0`。日志：`wt44-iu-pipeline-baseline-final.log`，计数：`wt44-iu-pipeline-baseline-final.count.txt`。 |
| IU 三个必需类同 JVM 合跑 | `gw cleanTest test --rerun-tasks --tests "*MbcCoexistencePlatformTest*" --tests "*RecordingPipelinePlatformTest*" --tests "*RecordingBaselinePlatformTest*" -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6` | `BUILD SUCCESSFUL`；JUnit XML：3 suites，`tests=10 failures=0 errors=0 skipped=0`（Mbc 3、Pipeline 6、Baseline 1）。日志：`wt44-iu-three-fresh.log`，计数：`wt44-iu-three-fresh.count.txt`。 |
| IU 四个类同 JVM 合跑（排除 CodeStyleSettings 污染） | 上一行再加 `--tests "*XmlCodeStyleSnapshotPlatformTest*"` | `BUILD SUCCESSFUL`；JUnit XML：4 suites，`tests=12 failures=0 errors=0 skipped=0`（Mbc 3、XmlCodeStyleSnapshot 2、Pipeline 6、Baseline 1）。`XmlCodeStyleSnapshotPlatformTest` 在 `finally` 中恢复 `USE_TAB_CHARACTER`、`TAB_SIZE`、`INDENT_SIZE`，并在恢复后再次读取快照确认默认值；同 JVM 合跑后续 Mbc / Baseline 仍为 0 failure。日志：`wt44-iu-four-fresh.log`，计数：`wt44-iu-four-fresh.count.txt`。 |
| IU detached SQL 与直接 `.sql` 排版比对 | `gw cleanTest test --rerun-tasks --tests "*SqlSettingsDialectPlatformTest*" -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6` | `BUILD SUCCESSFUL`；JUnit XML：1 suite，`tests=6 failures=0 errors=0 skipped=0`。该测试把显式 `reference.sql` 交给 `CodeStyleManager.reformat`，再与 detached SQL island 内部排版逐字比对。日志：`wt44-iu-sql-settings-fresh.log`，计数：`wt44-iu-sql-settings-fresh.count.txt`。 |
| IC 全量 | `gw cleanTest test --rerun-tasks`（不设置 `platformPath`） | `BUILD SUCCESSFUL in 26s`；JUnit XML：68 suites，`tests=392 failures=0 errors=0 skipped=0`。日志：`wt44-ic-all-fresh.log`，计数：`wt44-ic-all-fresh.count.txt`。 |

Identity 证据：`crlf-plain-select`、`dialect-mysql-limit-backticks`、`dialect-postgresql-cast-ilike` 的 fresh IU `truth == plugin == checked-in expected`；其余 RecordingPipeline 覆盖 case 的 checked-in `expected.xml` 也与 fresh IU truth 字节一致。若 `report.txt` 看起来残留旧 SQL-absent 汇总，以同次成功运行的逐 case `meta.txt` 为准；本轮最终成功运行的汇总行已在上表列出。

### 5.2 Mbc 回归根因与修复

失败不变量是“真实 ReformatCode entry 后的 Document 必须等于同运行时直连 `chainedFormatter().format(...)`”。本次定位到两个真实原因：

1. **Entry 读到的是平台 ReformatCode 处理器后的 Document，而不是动作前的源 Document。** `AnActionListener.afterActionPerformed` 触发时，平台自身 XML 排版已经落盘；XML-first seam 的标签布局和 SQL Base Column 依赖输入文档，把这份后处理器输出当成新输入，entry 就变成在平台输出上做第二次格式化，自然与直连 chain 的首跑结果分歧。修复在 `ReformatCodeEntryListener.beforeActionPerformed` 捕获动作前 Document 文本和选区；`afterActionPerformed` 用这份 pre-action source 走 formatter，deferred 写命令仍按 ADR-0007 §4 延迟到动作派发结束后。
2. **SQL 未变段回退了源 body 的缩进。** SQL island 与平台 SQL formatter 结果只差公共缩进时，旧代码恢复 `raw`（源 body），把源 body 内/靠近闭合标签的空白带回 XML-first 结果；这会破坏 XML Layer 已落好的标签闭合缩进，并使 production 与 RecordingPipeline 的未变段契约不一致。修复为未变段保留 XML Layer 的 `target.body`；`RecordingPipeline` 的同一未变分支也保留 `target.body`，与 production 对齐。

排查记录：聚焦运行时 `PlatformXmlFragmentHost` 没有返回 `null`、也没有抛 `XML_FRAGMENT_FAILED`；`TempXmlFragmentFormatter` 在 `write=true` 的直连写命令内和 entry 的非写命令上下文都返回了格式化 fragment。因此本次回归不是“XML host 在直连 chain 内 null / 异常被吞掉”，而是 entry 输入时序和未变段 body 缩进回退。

#### 5.2.1 本轮剩余 golden 分歧的真实原因

fresh IU 运行后，49 个逐 case `meta.txt` 均为 `sqlSupport=true`、`consistent=true`、`firstMismatchOffset=-1`：RecordingPipeline truth 与 production plugin 输出在同一 IU 运行时一致。剩余硬失败不是 entry/seam 分歧，也不是录制管线漏排 SQL island：

1. `mbc-coexistence-basic` 的 `insertUser` 岛和 `crlf-plain-select` 岛在 IU 上由平台 detached `.sql` 格式化器折成多行；旧 checked-in `expected.xml` 保留单行 SQL，是早期 IC / SQL-absent 口径下的残留：SQL support 缺失时 `TempSqlDocumentFormatter` 返回 unavailable，production 与录制管线都按契约保留源岛文本，旧 expected 因此固化了“未格式化”的源文本。
2. 本轮修正的是这些 RecordingPipeline 覆盖 case 的 checked-in golden 来源：把它们对齐到 fresh IU RecordingPipeline truth。没有修改 production SQL 换行策略、没有修改 RecordingPipeline 的 region/SQL 口径，也没有放宽或删除 Mbc 的 entry/chain 相等断言。
3. RecordingPipeline 与 production 的 Pure SQL 岛都经过同一个 `TempSqlDocumentFormatter` / detached `.sql` 平台边界；`SqlSettingsDialectPlatformTest` 已在 IU 上把该边界的 island 内部排版与显式 `reference.sql` 的 `CodeStyleManager.reformat` 结果逐字比对，6 个测试全部通过。placeholder 在进入平台 SQL formatter 前被 mask、退出后 restore，这是 MyBatis `#{}` / `${}` 能被 SQL parser 接受的必要隔离，不改变 SQL 关键字、子句或换行的平台口径。

### 5.3 Mbc 第二条断言的契约变更说明

旧断言同时检查：第二次 ReformatCode 后文本保持首跑结果，且 Document `modificationStamp` 不增加。它隐含旧 SQL-first 层序契约：旧输出与平台 XML 处理器自己的排版一致，平台第二次动作不会扰动 Document，插件也不需要第二次写。

XML-first 布局允许保留 MyBatis 混合内容（例如 `<if>AND ...</if>` 内联），平台 ReformatCode 动作仍可能在两个 listener 事件之间把这类空白改成平台 XML 排版；此时插件必须把 pre-action seam 结果重新写回 Document 才能保持 entry/seam 一致。`modificationStamp` 不增加因此不再是 entry 与 seam 是否分歧的有效不变量。

替换后的新断言仍直接抓住 entry 与 seam 分歧：第二次真实 entry 输出必须等于同一个 `chainedFormatter().format(firstPassDocument, xmlStyle, sqlStyle)`。它不再断言“第二次无写命令 / 无 undo 点”；该 undo granularity 观察由 `UndoGranularitySpikeTest` 单独覆盖，不混在 Mbc entry/seam 等式里。

### 5.4 `UndoGranularitySpikeTest` 与 `TempXmlFragmentFormatTest` 的基线复现证据

在集成分支基线检出 `/home/shuora/Repositories/Mybatis SQL Formatter`，HEAD `b6d0f4b5ed3e1775a0f262835a04bcf643afb5a8`，工作树干净；本轮用 `--rerun-tasks` 重新复现：

```bash
cd '/home/shuora/Repositories/Mybatis SQL Formatter'
ORG_GRADLE_PROJECT_platformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 \
/home/shuora/.cache/msf-agent/bin/gw cleanTest test --rerun-tasks \
  --tests io.github.shuora.mybatissqlformatter.spike.UndoGranularitySpikeTest \
  --tests io.github.shuora.mybatissqlformatter.xml.TempXmlFragmentFormatTest
```

结果：`BUILD FAILED`，Gradle exit 1；测试汇总 `10 tests completed, 10 failed`。JUnit XML 为 `UndoGranularitySpikeTest` 5 failures、`TempXmlFragmentFormatTest` 5 failures。失败断言首行为：

- `UndoGranularitySpikeTest`：`com.intellij.testFramework.TestLoggerFactory$TestLoggerAssertionError: com.intellij.internal.UsedIconsListingAction (UsedIconsListing): group with id "Internal.Java" isn't registered ... [Plugin: com.intellij.java]`；5 个方法均在 `UndoGranularitySpikeTest.kt:33` 由同一 action-manager 注册问题触发。
- `TempXmlFragmentFormatTest`：同一 `TestLoggerFactory$TestLoggerAssertionError` / `PluginException`，栈底为 `ActionManagerXmlSupport.kt:244`；5 个方法均在到达本次 ticket 改动的 XML/SQL 编排断言前失败。

与 #44 无关的依据：基线提交上、未应用本票任何改动时已复现；失败点是平台 action 注册和测试日志断言，不是 `PureSqlStatementFormatter`、`MapperXmlFormatter`、`ReformatCodeEntryListener` 或 RecordingPipeline 的 segment 契约；本票未改 undo 命令分组实现，也未改 `TempXmlFragmentFormatter` 的 detached fragment 格式算法。本轮 wt/44 IC 全量中这两个 spike 各 5 个测试通过；差异来自 IC / IU 测试平台的插件与 action 装载上下文，不是 #44 在 wt/44 引入的回退。

## 6. 暂时降级、由后续 ticket 接手的行为

1. **Boundary 语句内部 SQL 不做结构切段或重排**：`if`、`where`、`set`、`trim`、`foreach`、`choose`、`when`、`otherwise`、`include`、`bind`、`selectKey`、XML 注释、CDATA 内部保持 XML Layer body；旧 Boundary Layout 的独占行、标签重建和子岛 carving 不恢复。结构切段、整套 Boundary Layout 删除由 #45 接手。
2. **`dynamic/` 旧包未删除**：旧 `DynamicStatementFormatter`、旧 `formatMapper` 和旧 Boundary Layout 仍保留给旧直接单测调用；反转后的纯 SQL 路径不再调用它。#45 完成结构切段后删除。
3. **`<sql>` 旧 synthetic `SELECT ... FROM dual` 包裹不再出现在反转后的 production segment 路径**：新路径与 RecordingPipeline 一样把 `<sql>` body 作为普通 SQL segment 交给平台 detached `.sql` formatter；旧包裹 reformer 仍只存活在旧直接 orchestrator 路径中，供 #25 旧单测保留。
4. **detached XML 文档跨运行缓存未做**：每次格式化仍新建临时 XML fragment 文档；这是后续 #47 的性能手段，本票未顺手改造。
5. **Undo spike 与 TempXml detached fragment fidelity**：基线既有失败，已在 §5.4 记录复现命令、失败首行和无关依据；本票未改其实现。

## 7. 未提交 / 待集成注意事项

- 收尾提交仅在 `ticket/44-layer-inversion` worktree；没有合并 `integration/mybatis-sql-formatter`。
- RecordingPipeline 覆盖的 45 个 `expected.xml` 与 fresh IU `build/reports/recording-baseline/<case>/truth.xml` 字节一致；4 个 XML-only seam reference case 保留基线 `b6d0f4b` 的 `expected.xml`。最终核对脚本未发现 truth mismatch、missing truth 或 seam baseline mismatch。
- Undo 与 TempXml 两个基线 spike 是平台 action 注册 / 测试日志断言问题；后续若要求 IU 全量绿，应单独修复测试框架告警过滤或平台 Java 插件装载，不应在 #44 的 SQL/XML segment 契约内处理。
