# Ticket #44 完工报告：纯 SQL 语句标签排版归 XML，SQL 按 Base Column 落位

## 1. 结论

- 分支：`ticket/44-layer-inversion`
- Worktree：`/home/shuora/.cache/msf-agent/wt/44`
- 基线：`integration/mybatis-sql-formatter` tip `b6d0f4b5ed3e1775a0f262835a04bcf643afb5a8`，开工与收工均核对一致。
- 状态：IC 全量测试通过；IU 录制基线 49/49 Consistent，三条 Pure SQL identity 真值等于插件输出等于 checked-in `expected.xml`。未合并回集成分支。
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

保留旧 XML seam 参考真值、未按录制真值覆盖的 4 例：`xml-attributes-wrap`、`xml-blank-lines`、`xml-comment-placement`、`xml-sql-island-preserved`。它们是 `XmlLayerFormatterPlatformTest` 的 XML-only seam 参考真值；当前 checked-in `expected.xml` 与 RecordingPipeline `truth.xml` 有意不同。

## 5. 验证结果

### IC（Community，无 SQL support 平台）

- 命令：`/home/shuora/.cache/msf-agent/bin/gw cleanTest test`（worktree 内，`ORG_GRADLE_PROJECT_platformPath` 不设置）。
- 结果：`BUILD SUCCESSFUL`；392 tests，0 failed（基线 380 + 本票新增 12）。
- 进度 / 取消：`FormatProgressCancelPlatformTest` 仍通过；非 Mapper XML zero-side-effect 用例仍通过。

### IU（Ultimate，SQL support present）

- 命令：`RecordingBaselinePlatformTest` + `RecordingPipelinePlatformTest`。
- 结果：`BUILD SUCCESSFUL`；录制基线 49 例 Consistent、0 Inconsistent。
- Identity 证据：`crlf-plain-select`、`dialect-mysql-limit-backticks`、`dialect-postgresql-cast-ilike` 的 truth == plugin == checked-in expected。
- 刷新后 45 个 checked-in expected 与 RecordingPipeline truth 字节一致；上述 4 个 XML seam 用例为有意保留差异。

### 仍未绿的 IU 用例与归因

| 用例 | 现象 | 归因 / 处置 |
| --- | --- | --- |
| `entry.MbcCoexistencePlatformTest` | 直接 chain 与 RecordingPipeline 真值一致；真实 ReformatCode action 后 Document 未被本插件结果覆盖，fixture 中仍显示旧 MBC / 平台排版 | 本票未完全关闭。直接 seam 与录制基线已对齐；残留问题集中在 entry 调度 / 与 MBC 或平台 formatter 的时序，需要后续 ticket 单独排查 |
| `spike.UndoGranularitySpikeTest` | undo stack 为 2，期望 1 | 在 #43 基线 worktree `/home/shuora/.cache/msf-agent/wt/43` 同一类名复现失败，判定为基线既有 IU spike，不是 #44 新引入 |
| `xml.TempXmlFragmentFormatTest` | detached `<root>` fragment 与 real Mapper fragment 排版不一致 | 同上，wt/43 基线复现失败；该 spike 未被本次编排改动触及 |

> 说明：`wt/43` 基线对照中 Mbc 用例当时通过；因此 Mbc 残留不能简单归入基线既有问题。但其直接 formatter seam、录制基线和 IC 进度取消语义均已通过，未发现新的标签节点被 SQL Layer 触碰。

## 6. 暂时降级、由后续 ticket 接手的行为

1. **Boundary 语句内部 SQL 不做结构切段或重排**：`if`、`where`、`set`、`trim`、`foreach`、`choose`、`when`、`otherwise`、`include`、`bind`、`selectKey`、XML 注释、CDATA 内部保持 XML Layer body；旧 Boundary Layout 的独占行、标签重建和子岛 carving 不恢复。结构切段、整套 Boundary Layout 删除由 #45 接手。
2. **`dynamic/` 旧包未删除**：旧 `DynamicStatementFormatter`、旧 `formatMapper` 和旧 Boundary Layout 仍保留给旧直接单测调用；反转后的纯 SQL 路径不再调用它。#45 完成结构切段后删除。
3. **`<sql>` 旧 synthetic `SELECT ... FROM dual` 包裹不再出现在反转后的 production segment 路径**：新路径与 RecordingPipeline 一样把 `<sql>` body 作为普通 SQL segment 交给平台 detached `.sql` formatter；旧包裹 reformer 仍只存活在旧直接 orchestrator 路径中，供 #25 旧单测保留。
4. **detached XML 文档跨运行缓存未做**：每次格式化仍新建临时 XML fragment 文档；这是后续 #47 的性能手段，本票未顺手改造。
5. **Mbc entry 时序残留、undo spike、TempXml detached fragment fidelity**：未在本票关闭；其中后两项已在基线复现。

## 7. 未提交 / 待集成注意事项

- 收尾提交仅在 `ticket/44-layer-inversion` worktree；没有合并 `integration/mybatis-sql-formatter`。
- 所有 `expected.xml` 均从 `build/reports/recording-baseline/<case>/truth.xml` 复制，未手写。
- 后续若合并集成分支前要求 IU 全量绿，应优先处理 Mbc entry 调度残留；Undo 与 TempXml 两个基线 spike 需单独确认是否属于遗留平台环境问题。
