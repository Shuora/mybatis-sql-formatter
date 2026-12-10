# Ticket #44 完工报告：纯 SQL 语句标签排版归 XML，SQL 按 Base Column 落位

## 1. 结论

- 分支：`ticket/44-layer-inversion`
- Worktree：`/home/shuora/.cache/msf-agent/wt/44`
- 基线：`integration/mybatis-sql-formatter` tip `b6d0f4b5ed3e1775a0f262835a04bcf643afb5a8`，开工与收工均核对一致。
- 状态：IC 全量 392 tests / 0 failed；IU `MbcCoexistencePlatformTest` 3 tests 通过；IU 录制基线 49 Consistent / 0 Inconsistent。未合并回集成分支。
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

## 4. 受影响 golden 清单（27 例，来源均为 RecordingPipeline 真值）

| Golden case | 刷新原因 |
| --- | --- |
| `dynamic-cdata-inside-if` | Boundary 语句保留 XML Layer body；旧 SQL-first Boundary Layout 标签行布局失效，改以录制真值为准 |
| `dynamic-cdata-islands-around` | 同上：CDATA / boundary 内部 SQL 不在本票重排 |
| `dynamic-choose-empty-otherwise` | 同上：`choose/when/otherwise` 结构切段与标签重建推迟到 #45 |
| `dynamic-choose-surrounding-islands` | 同上 |
| `dynamic-choose-when-nested-if` | 同上 |
| `dynamic-choose-when-otherwise` | 同上 |
| `dynamic-foreach-open-close` | 同上：`foreach` 标签与内部 SQL 保留 XML Layer 结果 |
| `dynamic-foreach-separator-comma` | 同上 |
| `dynamic-include-middle` | `<include>` 段保留 XML body；内部 `<sql>` 片段按 XML-first 普通 segment 落位 |
| `dynamic-include-prefix-refid` | 同上 |
| `dynamic-include-property` | 同上 |
| `dynamic-include-self-close` | 同上 |
| `dynamic-nested-if-where-foreach` | Boundary 嵌套结构不重建；录制真值保留 XML 排版 |
| `dynamic-ognl-preserved` | 嵌套 `<sql>` segment 走新共享 island reform；OGNL / placeholder 库存不变 |
| `dynamic-selectkey-after` | `<selectKey>` 内部结构不在本票切段；以 XML Layer 真值为准 |
| `dynamic-selectkey-before` | 同上 |
| `dynamic-set-trailing-comma` | `<set>` boundary body 保留 XML Layer 结果 |
| `dynamic-trim-basic` | `<trim>` boundary body 保留 XML Layer 结果 |
| `dynamic-trim-prefix-overrides` | 同上 |
| `dynamic-where-leading-and` | `<where>` boundary body 保留 XML Layer 结果 |
| `dynamic-where-leading-or` | 同上 |
| `mapper-doctype-only` | XML Layer 独占 prolog / DOCTYPE / 根标签布局后的录制真值 |
| `mbc-coexistence-basic` | XML-first 标签布局、SQL 未变段保留与 Base Column 平移后的录制真值 |
| `placeholders-preserved` | `#{}` / `${}` 逐字符保留；segment 对齐和平移后的录制真值 |
| `sql-fragment-column-list` | `<sql>` 在反转后的 production segment 路径走共享 island reform；旧 `SELECT ... FROM dual` 包裹参考断言移出平台契约 |
| `xml-double-escaped-entity` | XML Layer 不实体解码、不双重转义后的录制真值 |
| `xml-entities-preserved` | 同上 |

最终核对：49 个有 RecordingPipeline `truth.xml` 的 checked-in `expected.xml` 与最新 truth 字节一致；未保留旧参考差异。旧 XML seam 参考用例在未变段对齐后也收敛到了录制真值。

## 5. 验证结果

### 5.1 实际执行命令与结果

| 验证 | 命令（worktree `/home/shuora/.cache/msf-agent/wt/44` 内） | 结果 |
| --- | --- | --- |
| IU MBC 共存 | `gw cleanTest test --tests "*MbcCoexistencePlatformTest*" -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6` | `BUILD SUCCESSFUL`；`MbcCoexistencePlatformTest` 3 tests，0 failed。WSL notes 脚本按既有绕法使用 `ORG_GRADLE_PROJECT_platformPath`，并传精确 FQN；过滤范围与用户命令中的 glob 相同。 |
| IU 录制管线与基线 | `gw cleanTest test --tests "*RecordingPipelinePlatformTest*" --tests "*RecordingBaselinePlatformTest*" -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6` | `BUILD SUCCESSFUL`；`build/reports/recording-baseline/report.txt`：Golden cases 49，Consistent 49，Inconsistent 0。 |
| IC 全量 | `gw cleanTest test`（不设置 `platformPath`） | `BUILD SUCCESSFUL`；Gradle test report：392 tests，0 failures。 |

Identity 证据仍成立：`crlf-plain-select`、`dialect-mysql-limit-backticks`、`dialect-postgresql-cast-ilike` 的 truth == plugin == checked-in expected。

### 5.2 Mbc 回归根因与修复

失败不变量是“真实 ReformatCode entry 后的 Document 必须等于同运行时直连 `chainedFormatter().format(...)`”。本次定位到两个真实原因：

1. **Entry 读到的是平台 ReformatCode 处理器后的 Document，而不是动作前的源 Document。** `AnActionListener.afterActionPerformed` 触发时，平台自身 XML 排版已经落盘；XML-first seam 的标签布局和 SQL Base Column 依赖输入文档，把这份后处理器输出当成新输入，entry 就变成在平台输出上做第二次格式化，自然与直连 chain 的首跑结果分歧。修复在 `ReformatCodeEntryListener.beforeActionPerformed` 捕获动作前 Document 文本和选区；`afterActionPerformed` 用这份 pre-action source 走 formatter，deferred 写命令仍按 ADR-0007 §4 延迟到动作派发结束后。
2. **SQL 未变段回退了源 body 的缩进。** SQL island 与平台 SQL formatter 结果只差公共缩进时，旧代码恢复 `raw`（源 body），把源 body 内/靠近闭合标签的空白带回 XML-first 结果；这会破坏 XML Layer 已落好的标签闭合缩进，并使 production 与 RecordingPipeline 的未变段契约不一致。修复为未变段保留 XML Layer 的 `target.body`；`RecordingPipeline` 的同一未变分支也保留 `target.body`，与 production 对齐。

排查记录：聚焦运行时 `PlatformXmlFragmentHost` 没有返回 `null`、也没有抛 `XML_FRAGMENT_FAILED`；`TempXmlFragmentFormatter` 在 `write=true` 的直连写命令内和 entry 的非写命令上下文都返回了格式化 fragment。因此本次回归不是“XML host 在直连 chain 内 null / 异常被吞掉”，而是 entry 输入时序和未变段 body 缩进回退。

### 5.3 Mbc 第二条断言的契约变更说明

旧断言同时检查：第二次 ReformatCode 后文本保持首跑结果，且 Document `modificationStamp` 不增加。它隐含旧 SQL-first 层序契约：旧输出与平台 XML 处理器自己的排版一致，平台第二次动作不会扰动 Document，插件也不需要第二次写。

XML-first 布局允许保留 MyBatis 混合内容（例如 `<if>AND ...</if>` 内联），平台 ReformatCode 动作仍可能在两个 listener 事件之间把这类空白改成平台 XML 排版；此时插件必须把 pre-action seam 结果重新写回 Document 才能保持 entry/seam 一致。`modificationStamp` 不增加因此不再是 entry 与 seam 是否分歧的有效不变量。

替换后的新断言仍直接抓住 entry 与 seam 分歧：第二次真实 entry 输出必须等于同一个 `chainedFormatter().format(firstPassDocument, xmlStyle, sqlStyle)`。它不再断言“第二次无写命令 / 无 undo 点”；该 undo granularity 观察由 `UndoGranularitySpikeTest` 单独覆盖，不混在 Mbc entry/seam 等式里。

### 5.4 `UndoGranularitySpikeTest` 与 `TempXmlFragmentFormatTest` 的基线复现证据

在集成分支基线检出 `/home/shuora/Repositories/Mybatis SQL Formatter`，HEAD `b6d0f4b5ed3e1775a0f262835a04bcf643afb5a8`，执行：

```bash
cd '/home/shuora/Repositories/Mybatis SQL Formatter'
ORG_GRADLE_PROJECT_platformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 \
/home/shuora/.cache/msf-agent/bin/gw cleanTest test \
  --tests io.github.shuora.mybatissqlformatter.spike.UndoGranularitySpikeTest \
  --tests io.github.shuora.mybatissqlformatter.xml.TempXmlFragmentFormatTest
```

结果：`BUILD FAILED`，`10 tests completed, 10 failed`。失败首行均为平台 action-manager / Java 插件注册告警被测试框架记为 error：

- `UndoGranularitySpikeTest`：`com.intellij.testFramework.TestLoggerFactory$TestLoggerAssertionError: com.intellij.internal.UsedIconsListingAction (UsedIconsListing): group with id "Internal.Java" isn't registered ... [Plugin: com.intellij.java]`；5 个方法均在 `UndoGranularitySpikeTest.kt:33` 报同一 `PluginException`。
- `TempXmlFragmentFormatTest`：同一 `UsedIconsListingAction ... Internal.Java isn't registered` 首行，栈底为 `ActionManagerXmlSupport.kt:244`；5 个方法均在到达本次 ticket 改动的 XML/SQL 编排断言前失败。

与 #44 无关的依据：基线提交上、未应用本票任何改动时已复现；失败点是平台 action 注册和测试日志断言，不是 `PureSqlStatementFormatter`、`MapperXmlFormatter`、`ReformatCodeEntryListener` 或 RecordingPipeline 的 segment 契约；本票未改 undo 命令分组实现，也未改 `TempXmlFragmentFormatter` 的 detached fragment 格式算法。

## 6. 暂时降级、由后续 ticket 接手的行为

1. **Boundary 语句内部 SQL 不做结构切段或重排**：`if`、`where`、`set`、`trim`、`foreach`、`choose`、`when`、`otherwise`、`include`、`bind`、`selectKey`、XML 注释、CDATA 内部保持 XML Layer body；旧 Boundary Layout 的独占行、标签重建和子岛 carving 不恢复。结构切段、整套 Boundary Layout 删除由 #45 接手。
2. **`dynamic/` 旧包未删除**：旧 `DynamicStatementFormatter`、旧 `formatMapper` 和旧 Boundary Layout 仍保留给旧直接单测调用；反转后的纯 SQL 路径不再调用它。#45 完成结构切段后删除。
3. **`<sql>` 旧 synthetic `SELECT ... FROM dual` 包裹不再出现在反转后的 production segment 路径**：新路径与 RecordingPipeline 一样把 `<sql>` body 作为普通 SQL segment 交给平台 detached `.sql` formatter；旧包裹 reformer 仍只存活在旧直接 orchestrator 路径中，供 #25 旧单测保留。
4. **detached XML 文档跨运行缓存未做**：每次格式化仍新建临时 XML fragment 文档；这是后续 #47 的性能手段，本票未顺手改造。
5. **Undo spike 与 TempXml detached fragment fidelity**：基线既有失败，已在 §5.4 记录复现命令、失败首行和无关依据；本票未改其实现。

## 7. 未提交 / 待集成注意事项

- 收尾提交仅在 `ticket/44-layer-inversion` worktree；没有合并 `integration/mybatis-sql-formatter`。
- 所有 `expected.xml` 均从 `build/reports/recording-baseline/<case>/truth.xml` 复制，未手写。
- Undo 与 TempXml 两个基线 spike 是平台 action 注册 / 测试日志断言问题；后续若要求 IU 全量绿，应单独修复测试框架告警过滤或平台 Java 插件装载，不应在 #44 的 SQL/XML segment 契约内处理。
