# 静默降级可见性：`DEFERRED_CONTENT` 类别与占位符还原失败的复用归类

Issue: #38
Status: accepted
日期：2026-12-10 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t38` ｜ 分支：`ticket/38-degrade-visible`
上游：[ADR-0014](0014-failure-reporting.md)（失败上报 seam 与去重）、[ADR-0006](0006-token-anchored-backfill.md)（token 锚定回填）、[ADR-0015](0015-placeholder-preservation.md)（占位符守卫）、[ADR-0016](0016-dynamic-statement-islands.md)（动态语句岛）、[ADR-0004](0004-test-seams.md)（测试 seam）

## 背景与约束

ADR-0014 把已知层失败接到了 `FailureSink`，但两条降级路径对用户完全不可见：

1. **deferred 整条跳过**：含 `<bind>`（或未注册标签）的 statement 被 splitter 判 `Rejected`，整条 SQL 原样落地；`PureSqlStatementFormatter` 的顶层路径与嵌套 strict 路径都不写 `FailureSink`。
2. **占位符还原 round-trip 失败**：`SqlIslandReformer` / `SqlFragmentReformer` 在 `PlaceholderGuard.restore` 返回 `null` 时静默返回 `null`，调用方保持原文；不经 `FailureSink`。

约束不变：失败安全语义（原文逐字节、不半写入、异常不冒泡）不改；不新增 EP / 设置项；生产代码不 `import com.intellij.database.*`；去重键仍是 `(fileKey, category)`；纯层保持 IDE-free。

## 决策

### 1. deferred 跳过新增 `FailureCategory.DEFERRED_CONTENT`

新增闭枚举类别 `DEFERRED_CONTENT`。不复用 `SQL_PARSE_FAILED`：这是保守的范围降级，平台 SQL 解析并未失败；也不复用 `BACKFILL_MISMATCH`：这里根本没有锚定尝试。

上报点都在真实链路上，覆盖两条进入 SQL 排版之前的路径：

- **顶层语句**：`PureSqlStatementFormatter.formatMapper`，`Rejected` 且 `reason == DEFERRED_TAG`；detail 带标签名与 1-based mapper 行号（由 region body 起点 + splitter 的 body 相对 offset 换算）。
- **嵌套语句**：`formatStatementBodyStrict`，同一 reason；嵌套 body 没有 mapper 级行号，detail 用嵌套 body 内 offset 定位。

两条路径经同一个 `FailureSink`；去重仍由 `DedupingFailureReporter` 按 `(url, category)` 完成：同一文件多条 deferred 语句只提示一次。

`Rejected` 的其它原因（`XML_COMMENT`、`MALFORMED`）本票保持静默：注释保留是后续票范围；malformed 语句与文档级 `MALFORMED_DOCUMENT` 边界不同，本票不扩大通知面。后续若要可见，应各自评估类别，不在本 ADR 内默认归类。

### 2. 占位符还原失败复用 `BACKFILL_MISMATCH`，不新增类别

`restore` 返回 `null` 表示回填成功之后，占位符哨兵清单没有 round-trip 回来：这是保护区（占位符）在回填之后一层的锚定 / 保护区不匹配，用户可见情形与 `BACKFILL_MISMATCH` 相同——格式化片段无法锚定回原文，原文保留。复用既有类别，detail 明确写 restore 阶段；不新增专用类别，避免把同一个用户处境拆成两个在补救上无法区分的通知。

失败安全不变：restore `null` → reformer 返回 `null` → 调用方保持整个语句 / 片段原文。测试 seam：`reform` / `reformBatch` 增加可选 `restore` 函数参数，默认 `PlaceholderGuard::restore`；生产 wiring 不变，测试注入返回 `null` 的 `restore` 以固定该路径的 sink 记录与原文落地。

### 3. 为什么不选「静默 + 文档说明」备选

工单允许第二条路径：复用既有类别 + 在 `docs/usage.md` 写明静默是设计行为。本票选择可见通道：deferred 跳过是用户最可能误以为「插件没生效」的降级（语句外观几乎不变），一次性、低噪的通知成本低；restore 失败是防御性不变量检查，复用既有类别不增加通知面。

## 不变量影响

- 去重键、通知生命周期、WARNING 级别、无堆栈：不变（ADR-0014 §3 / §4）。
- 描述符 / 注册面 / 设置项：不变；`NoPluginSettingsPageTest` 不受影响。
- 既有 golden `expected.xml`：除本票新增 fixture 外零改动。
- `restore` seam 是纯函数注入，不引入 Project / PSI 依赖（ADR-0004）。

## 测试指向

- `SqlLayerFailureSinkTest`：deferred `<bind>` 语句原文不变 + 恰好一次 `DEFERRED_CONTENT`（标签名 + 行号）；两条 deferred 语句经 `DedupingFailureReporter` 只到 delegate 一次；嵌套 `<selectKey>` 内 `<bind>` 中止父语句并上报；restore `null` → 岛返回 `null` + 恰好一次 `BACKFILL_MISMATCH`。
- `SqlFragmentWrapTest`：片段 restore `null` → 片段返回 `null` + 恰好一次 `BACKFILL_MISMATCH`。
- golden：`crlf-plain-select`、`dialect-mysql-limit-backticks`、`dialect-postgresql-cast-ilike`（platform-only，`expected.xml` 由 IU 真实链抽取，不手写）。
