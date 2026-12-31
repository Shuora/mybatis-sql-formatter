# 0020 插件验证闸门：双 IDE Verifier、可选 Database 依赖与告警处置

Issue: #33（parent #1，发布前最后一道技术闸门）
Status: accepted
日期：2026-12-10 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t33` ｜ 分支：`ticket/33-plugin-verification`
上游：ADR-0010（SQL 层反射与缺失回退）、ADR-0013（注册面审计与单描述符不变量）、ADR-0019（幂等性发布门槛）；notes 33

## 背景与约束

- 验收：`verifyPlugin` 对 2026.2 通过；无内部 API 告警/错误；描述符 id/name/vendor/description/change-notes + sinceBuild 262；`com.intellij.database` optional 且缺失可降级；验证报告入库。
- 生产代码红线沿用 ADR-0010/0013：不 import `com.intellij.database.*`、不注册 formatter 竞争 EP、无设置页、打包资源只允许一个 plugin.xml。
- 工单要求最小生产改动：优先只动 descriptor 可选依赖与构建校验配置；不允许用 failureLevel / ignoredProblems 掩盖失败。

## 决策

### 1. 验证矩阵固定为本地 IC + IU 2026.2.6，failureLevel 不放松

`build.gradle.kts` 的 `pluginVerification.ides` 用 `local(...)` 固定两条与测试平台同 build 号（262.13037.15）的本地发行版：Community（无 DatabaseTools，降级腿）与 Ultimate（bundled DatabaseTools，SQL 在场腿）。不显式覆盖 `failureLevel`，保留 IPGP 默认 COMPATIBILITY_PROBLEMS + INTERNAL_API_USAGES + OVERRIDE_ONLY_API_USAGES；不配置 `ignoredProblemsFile`。报告默认 PLAIN + HTML 落在 `build/reports/pluginVerifier`，关键片段入库 `docs/research/evidence/plugin-verification-*`。

### 2. `com.intellij.database` 声明为 optional，但不拆 config-file

Descriptor 增加 `<depends optional="true">com.intellij.database</depends>`，与 IU 测试运行时 `bundledPlugin("com.intellij.database")` 使用同一插件 id。不按 verifier 提示补 `config-file`：本插件没有 database 专属的条件注册面（listener/action/service 全是平台级，SQL 集成是格式化时刻的反射探测），二级描述符将为空；且单描述符不变量（`NoPluginSettingsPageTest`）禁止新增打包 XML。config-file 结构告警作为有据偏差保留在报告中，不计入阻断 failureLevel。

### 3. 两条 deprecated 公开 API 调用本闸门不改

`CodeStyleSettingsManager.getCurrentSettings()` 的两处调用（快照提供者、反射 SQL 设置读取）是平台公开 API、Verifier 归类 Deprecated 而非 Internal；快照层无 PsiFile，属于平台注释允许的最后手段场景。为保持本票生产改动最小，保留现状并在研究报告中记录替代候选 `CodeStyle.getSettings(Project)` 与不变量影响（无）。

### 4. 证据口径

Verifier TXT 问题条目、patch 后描述符、控制台摘要、IC/IU 测试聚合摘要入库；完整 HTML 与 `build/` 产物不入库。IC 全量（56 suites / 355 tests）证明缺失降级在真实 headless 运行时成立；IU 子集（15 suites / 72 tests）证明 SQL 在场腿与 MBC 共存不回归。

## 不变量影响

- 新增的 optional 依赖只影响 descriptor 元数据与 Marketplace 兼容性声明；生产类、EP、listener、action、设置面零新增。
- 降级语义不变：SQL 缺失仍是 `SQL_LANGUAGE_MISSING` 的 decidable no-op，Mapper 逐字符不变、单次撤销、失败原文不变（ADR-0008/0010/0019）。
- 测试锁定不变量不受影响：`PluginDescriptorScopeAuditTest` 允许根子元素 `depends`（子元素名集合去重，第二个 optional `depends` 不改变允许集合）；`NoPluginSettingsPageTest` 不新增打包 XML。

## 未验证项

签名、Marketplace 上传审核、2026.2 之外版本、非 Linux 运行时；见 `docs/research/plugin-verification.md` §9。

## 修订（2026-12-26）：消除两条 deprecated 与一条 config-file 告警

Marketplace 对 0.5.0 的兼容性页仍显示 `2 usages of deprecated API` 与 `1 plugin configuration defect`。决定消除这两类告警，取代上文 §2 与 §3 的保留决定：

- 两处 `CodeStyleSettingsManager.getInstance(project).currentSettings` 改为平台公开门面 `CodeStyle.getSettings(project)`（`com.intellij.application.options.CodeStyle`，字节码委托同一个 `getCurrentSettings()`，快照语义不变）；测试中的同型调用一并替换。
- optional 依赖改为 `<depends optional="true" config-file="mybatis-sql-formatter-database.xml">com.intellij.database</depends>`，并新增打包的二级描述符 `META-INF/mybatis-sql-formatter-database.xml`。该描述符只有 `<idea-plugin/>`，不注册任何 EP、listener 或 component；optional 依赖仍然只承担 classloader 可见性。
- 单描述符不变量据此更新：`NoPluginSettingsPageTest` 允许且仅允许 `META-INF/plugin.xml` 与上述二级描述符两个打包 XML，并断言后者不含 `<extensions>` / `<component>`。
- 复验：`verifyPlugin` 在 IC / IU 262.13037.15 两条腿上均为 `Compatible`，无 deprecated 与结构告警（见 `docs/research/plugin-verification.md` §14）。

## 修订（2026-12-31）：验证矩阵扩展至 181 / 201 / 211 / 221 + 2026.2.6

- 兼容性目标扩展为单一产物覆盖 IntelliJ IDEA 181–262+（仅承诺 IDEA Community / Ultimate，见 ADR-0027）；`sinceBuild` 改为 `181`，描述符新增 `com.intellij.modules.java` 依赖。
- IntelliJ Platform Gradle Plugin 2.20.1 最低本地 IDE 版本为 233（2023.3），`pluginVerification.ides` 保持 2026.2.6 IC/IU，不加入旧 IDE。
- 新增 `VerifyLegacyPluginTask` 与 `verifyPluginLegacy` 任务：依赖 `buildPlugin`，使用 `intellijPluginVerifier` 配置中的 Plugin Verifier CLI（1.411）对 4 个本地旧 IDE（IC-181.5540.23、IC-201.7223.91、IC-211.6693.111、IC-221.5080.210）运行 `check-plugin -offline`；工作目录固定在 `build/legacy-verifier-work`；要求每个 verdict 为 `Compatible` 且没有 `Compatibility problems (`。
- `verifyPlugin` 依赖 `verifyPluginLegacy`，使默认验证门禁覆盖旧 build + 2026.2.6 IC/IU。
- `failureLevel` 仍保持默认，不配置 `ignoredProblemsFile`；旧 build 的 dynamic-plugin eligibility 提示不属于兼容性问题。
- 具体证据与运行时冒烟结果见 `docs/research/plugin-verification.md` §15。
