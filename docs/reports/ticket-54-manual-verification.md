# Ticket #54 手动验证步骤与预期观察（GUI 复现口径）

## 0. 执行状态

- 本票在 headless WSL2 环境收口，**本轮没有执行下面的 GUI 手动点击验证**；平台测试、探针、录制基线与 Plugin Verifier 均已在 headless 跑过（见 `ticket-54-completion-report.md` §3–§5）。
- 本文件是给人工 QA / 集成前复核的可复现步骤、预期观察点与记录表；不替代自动测试，也不声称 GUI 行为已被人工确认。
- 验证对象：worktree `/home/shuora/.cache/msf-agent/wt/54`，分支 `ticket/54-closing`，最终 integration tip `4c9e4e01c7ddff5cf4dcf1a0f6b8121d32fb70f5`（含 #50 修复 `6019d6a`）。

## 1. 准备

1. 在 WSL2 该 worktree 构建插件产物：

   ```bash
   /home/shuora/.cache/msf-agent/bin/gw buildPlugin
   # 产物：build/distributions/mybatis-sql-formatter-0.1.0.zip
   ```

2. 用 IntelliJ IDEA Ultimate 2026.2.6（build 262.13037.15，带 Database Tools）启动一个空配置或测试配置：`Settings → Plugins → ⚙ → Install Plugin from Disk...`，选择上面的 zip，按提示重启 IDEA。
   - IC 也能装载，但 IC 无 Database Tools，SQL Layer 走“缺席降级”：Mapper 保持原文，这是预期行为，不代表格式化失效。
3. 打开 fixture：`src/test/testData/fixtures/oracle-mapper-988/input.xml`（988 个 LF 行； provenance 见同目录 README）。

## 2. 全文件格式化观察点

触发：`Code → Reformat Code...`，不要勾选 Optimize Imports。

| # | 预期 | 实际（人工填写） | 结论 |
| --- | --- | --- | --- |
| 2.1 | 选中 `<select>` / `<insert>` 等 SQL 岛被平台 SQL formatter 重排；标签布局由 XML Layer 负责 |  |  |
| 2.2 | SQL 内可解码运算符实体在引擎侧解码，回填后 Mapper 仍保留源拼写：`&lt;` / `&gt;` / `&amp;` 不被写成裸 `<` / `>` / `&`，也不被双重转义 |  |  |
| 2.3 | `&quot;` / `&apos;`、数字实体、自定义实体、第二级转义与字符串 / CDATA / 注释内实体保持 raw，不解码、不双重转义 |  |  |
| 2.4 | 占位符 `#{}` / `${}`、OGNL 属性值、标签名与属性值字节守恒 |  |  |
| 2.5 | 第二次 `Reformat Code` 后文档 byte-for-byte 不变（第二遍幂等） |  |  |
| 2.6 | 无错误 / 失败通知；若某岛 Guard 或回填失败，该岛保留原文且兄弟岛仍可独立 reform（失败类别 `ENTITY_GUARD_FAILED` / `BACKFILL_MISMATCH` 等，见 ADR-0024 §2） |  |  |
| 2.7 | 一次格式化对应一个撤销单位；`Ctrl+Z` 一次应回到格式化前文档（headless 撤销粒度 spike 的既有 caveat 见完成报告 §7） |  |  |

## 3. 选区格式化观察点

1. 只选第 24–260 行：`<select id="selectOrdQueryDao">` 到对应 `</select>`（237 行）。
2. 对选区执行 Reformat Code（选区路径）。

| # | 预期 | 实际（人工填写） | 结论 |
| --- | --- | --- | --- |
| 3.1 | 只有选中语句子树被重排；选区外兄弟语句的标签布局与 SQL 岛文本保持原样 |  |  |
| 3.2 | `<include>` 不展开；选中语句通过 `<include>` 引用的未选 `<sql>` 共享片段**不被连带补排**。这是 ADR-0024 §1 记录的显式产品决策，不是遗漏 |  |  |
| 3.3 | 选区路径不做 SQL 文本遮罩；XML host 直接看到选中岛原始 SQL 文本 |  |  |
| 3.4 | 无错误通知；取消格式化（后台进度条 Cancel）不向真实 Document 写半个结果 |  |  |

> 收口后追加修复：早先探针观察到的选区外后缀岛续行缩进漂移，已由 #50 commit `6019d6a` 修复（XML Layer 按 ElementKey 在当前文本重锚，锚不上保留原块 + `BACKFILL_MISMATCH`），回归 `testRegions_outsideStatementContinuationIndent_isByteForByteUnchanged` 与探针外块逐字节断言在最终 tip `4c9e4e0` 绿。人工复核 3.1 如仍观察到选区外缩进漂移，请记录语句 id、行号与前后片段；那将是新的问题，不属于该已修复观察项。

## 4. 非 Mapper 与降级观察点

| # | 文件 / 场景 | 预期 | 实际（人工填写） |
| --- | --- | --- | --- |
| 4.1 | `pom.xml`、Spring `beans.xml` 等非 Mapper XML | 文档零改动 |  |
| 4.2 | IC 或无 Database Tools 环境 | SQL Layer 缺席降级，Mapper 原文保留；不抛 SQL 语言缺失异常 |  |
| 4.3 | MyBatis Mapper 与 MyBatisIDE/MBC 3.7.3 共存 | 本插件只处理自己识别的 Mapper；MBC 自身格式化行为不受影响（headless 由 `MbcCoexistencePlatformTest` 覆盖） |  |

## 5. 复核命令（与本票证据口径一致）

```bash
# IC 全量（默认平台，无 Database Tools）
/home/shuora/.cache/msf-agent/bin/gw test

# IU 全量（Database Tools + 真实 SQL formatter）
/home/shuora/.cache/msf-agent/bin/gw test \
  -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6

# Plugin Verifier（IC + IU 双平台）
/home/shuora/.cache/msf-agent/bin/gw verifyPlugin
```

最终 tip 测试数字与 Verifier PASS 行原文见：

- `docs/research/evidence/test-final-ic-summary.txt`
- `docs/research/evidence/test-final-iu-summary.txt`
- `docs/research/plugin-verification.md` §11
