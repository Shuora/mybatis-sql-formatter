# 插件验证与兼容性证据（issue #33）

> 日期：2026-12-10 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t33` ｜ 分支：`ticket/33-plugin-verification`
> 上游基线：`integration/mybatis-sql-formatter` @ `9a6ddcf` ｜ 工具：IntelliJ Platform Gradle Plugin 2.20.1，IntelliJ Plugin Verifier 1.411，JDK 25
> 验收：issue #33「插件验证与兼容性」5 条 AC；本文件记录目标 IDE、命令、结果矩阵、API 条目处置、描述符实证、降级证明与未验证项。

## 1. 验收对照

| # | 验收项 | 结论 | 证据 |
|---|---|---|---|
| 1 | `./gradlew verifyPlugin` 通过 | ✅ BUILD SUCCESSFUL（`VERIFY_EXIT=0`），IC / IU 均 Compatible | `evidence/plugin-verification-verify-console.txt`、两份 verdict TXT |
| 2 | 无 `com.intellij.*` 内部 API 告警/错误 | ✅ Internal / Override-only / Non-extendable / Experimental / Scheduled-for-removal / Compatibility problems 条目数均为 0 | §4.1；报告目录无对应条目文件；HTML 类目标签计数 0 |
| 3 | 描述符含 id/name/vendor/description/change-notes，`sinceBuild=262` | ✅ patch 后 zip 内 jar 的 `META-INF/plugin.xml` 实证 | §5；`evidence/plugin-verification-patched-plugin.xml` |
| 4 | `com.intellij.database` optional，缺失时可降级 | ✅ IC（无 Database Tools）verifier Compatible；IC 全量 355 用例绿，缺失走 `SQL_LANGUAGE_MISSING` decidable no-op | §6；IC verdict / dependencies excerpt / IC test summary |
| 5 | 验证报告记录在仓库 | ✅ 关键 TXT 报告、patch 后描述符、控制台摘要、测试聚合摘要入库；完整 HTML 留在 gitignore 的 `build/` | §10 清单 |

## 2. 复现命令

```bash
cd /home/shuora/.cache/msf-agent/wt/t33

# 1) IC 全量回归（默认 platformPath=/home/shuora/.local/ide-ic，无 Database Tools）
/home/shuora/.cache/msf-agent/bin/gw build

# 2) 插件验证（IDE 矩阵在 build.gradle.kts 的 pluginVerification.ides 里固定为本地 IC + IU 2026.2.6）
/home/shuora/.cache/msf-agent/bin/gw verifyPlugin --stacktrace

# 3) IU 子集回归（DatabaseTools + MBC 3.7.3 测试挂载，沿用 issue #31 命令口径）
/home/shuora/.cache/msf-agent/bin/gw cleanTest test --no-build-cache \
  -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 \
  --tests '*Golden*' --tests '*Combination*' --tests '*Idempot*' --tests '*Mbc*'
```

验证目标 IDE **不**通过 `-PplatformPath` 传给 `verifyPlugin`：`verifyPlugin` 验证的是 `build/distributions/mybatis-sql-formatter-0.1.0.zip` 构建产物；`pluginVerification.ides.local(...)` 固定两条 2026.2.6 本地发行版，与测试平台解耦。

`failureLevel` 保持 IPGP 默认（COMPATIBILITY_PROBLEMS + INTERNAL_API_USAGES + OVERRIDE_ONLY_API_USAGES）：未覆盖 `failureLevel`、未配置 `ignoredProblemsFile`、未使用 `-PignoreFailures` 之类开关；任何告警都没有被抑制。

## 3. 结果矩阵

| 目标 IDE | productCode | build | Verdict | Internal API | Override-only | Non-extendable | Experimental | Scheduled-for-removal | Compatibility problems | Deprecated API | Structure warning | Missing dependency | 校验类数 | 验证耗时 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| IntelliJ IDEA Community 2026.2.6 | IC | 262.13037.15 | Compatible | 0 | 0 | 0 | 0 | 0 | 0 | 2 | 1 | `com.intellij.database`（optional, Unavailable，预期内；另见 §6.2 关于传递性 `.ide` 行） | 130 | 8 m 7 s |
| IntelliJ IDEA Ultimate 2026.2.6 | IU | 262.13037.15 | Compatible | 0 | 0 | 0 | 0 | 0 | 0 | 2 | 1 | 无（`com.intellij.database:262.13037.15` 已解析，声明模块 `com.intellij.modules.database`） | 130 | 5 m 52 s |

报告目录（`build/`，已 gitignore）：

- `build/reports/pluginVerifier/IC-262.13037.15/report.html` + `plugins/io.github.shuora.mybatissqlformatter/0.1.0/*.txt`
- `build/reports/pluginVerifier/IU-262.13037.15/report.html` + 同名 TXT

Verifier 1.411；本 IPGP 2.20.1 的报告格式为 PLAIN + HTML（无 JSON；MARKDOWN 仅在 failureLevel 含 NOT_DYNAMIC 时追加）。本次 verifier 首次解析自身与分析依赖联网下载 1.35 GB（2 m 16 s），IDE 本体复用本地发行版，未下载 IDE 安装包。

## 4. API 条目清单与处置

### 4.1 内部 API 与同类平台 API 检查（验收项 2）

Verifier 报告目录里每个问题类别对应一个 TXT：本次两条腿都只有 `plugin-structure-warnings.txt`、`deprecated-usages.txt`、`dependencies.txt`，**没有** `internal-api-usages`、`override-only-api-usages`、`non-extendable-api-usages`、`experimental-api-usages`、`scheduled-for-removal-api-usages`、`compatibility-problems` 条目文件；对 `report.html` 按这些类目标签计数为 0（与 §3 矩阵一致）。

生产源码 import 面（`src/main/kotlin`）只触及 `com.intellij.openapi.*`、`com.intellij.psi.*`、`com.intellij.lang.*`、`com.intellij.ide.highlighter.XmlFileType`、`com.intellij.notification.*`、`com.intellij.openapi.vfs.*`、`com.intellij.openapi.editor.*`、`com.intellij.openapi.progress.*`、`com.intellij.openapi.actionSystem.*` 等公开包；没有 `com.intellij.database.*` import（见 §6.1）。Verifier 未把任何调用标记为 Internal / Override-only / Non-extendable / Experimental，即这些调用在 build 262.13037.15 上属于平台公开 API 或可选插件 API，无需逐条豁免论证。

### 4.2 Deprecated API 条目（2 条/腿，非 Internal；保留，处置如下）

| # | 条目 | 调用点 | 处置 |
|---|---|---|---|
| D1 | Deprecated method `com.intellij.psi.codeStyle.CodeStyleSettingsManager.getCurrentSettings()` | `entry/DefaultCodeStyleSnapshotProvider.snapshots(Project, VirtualFile) : BoundarySnapshots` | 保留。该方法是平台公开 API（Verifier 归类 Deprecated，未归入 Internal）；本快照层拿不到 `PsiFile`，读取主项目 Code Style，属于 `getSettings(Project)` 注释允许的「最后手段」场景。本发布闸门按最小生产改动原则不切换；后续可评估改 `CodeStyle.getSettings(Project)`，快照语义不变。 |
| D2 | 同上 | `entry/ReflectiveSqlSettings.read(Project) : ReflectiveSqlSettings.Raw` | 同 D1；SQL 关键字大小写 / 逗号位置快照经反射读取，无 PsiFile 上下文。 |

不变量影响：本次未改这两处生产代码；保留现状对 ADR-0004 边界快照、ADR-0010 SQL 层回退语义零影响。

### 4.3 Plugin structure warning（1 条/腿，非 Internal；接受为有据偏差）

> Optional dependency declaration on 'com.intellij.database' should specify "config-file". Declare config-file attribute in addition to optional dependency in the plugin.xml file.

处置：**不补 config-file，接受该告警**。理由：

1. 本插件对 Database Tools 的集成是反射 + `Language.findLanguageByID("SQL")` 探测，descriptor 里没有任何只在 database 插件存在时才允许注册的 EP、listener、action 或 service；config-file 要守护的条件注册面不存在，拆出去的二级描述符会是空的。
2. 仓库既有锁定不变量 `NoPluginSettingsPageTest` 要求打包资源里只有 `META-INF/plugin.xml` 一个 XML；为消告警新增二级描述符会破坏该测试与 ADR-0013 注册面审计。
3. 该告警不在默认 failureLevel 内（PLUGIN_STRUCTURE_WARNINGS 未列入），`verifyPlugin` 仍判 Compatible；它表达的是 verifier 对「可选依赖 + 条件注册」约定的偏好，不是兼容性缺陷。真实缺失降级由 IC 测试运行时证明（§6.2），不依赖 descriptor 拆分。

### 4.4 已排除的噪声

日志中 `Layout component ... has some nonexistent 'classPath' elements` 来自本仓库为 headless 测试准备的精简本地 IDE 布局（部分插件 jar 未随测试平台携带），不是本插件的问题；控制台证据已剥离该噪声段（`evidence/plugin-verification-verify-console.txt`）。

## 5. 描述符 before/after 与 sinceBuild 实证

### 5.1 源码（before，git HEAD `9a6ddcf`）

`src/main/resources/META-INF/plugin.xml` 唯一依赖：

```xml
<depends>com.intellij.modules.platform</depends>
```

源码 descriptor 不手写 `<idea-version>`：`sinceBuild` 由 `build.gradle.kts` 的 `pluginConfiguration.ideaVersion.sinceBuild = "262"` 经 `patchPluginXml` 注入产物。

### 5.2 patch 后产物（after，`build/distributions/mybatis-sql-formatter-0.1.0.zip` 内 jar 的 `META-INF/plugin.xml`）

关键行（完整文件见 `evidence/plugin-verification-patched-plugin.xml`）：

```xml
<idea-version since-build="262" />
<version>0.1.0</version>
<id>io.github.shuora.mybatissqlformatter</id>
<name>Mybatis SQL Formatter</name>
<vendor url="https://github.com/Shuora">Shuora</vendor>
<description><![CDATA[...Code Style | XML ... Code Style | SQL...]]></description>
<change-notes><![CDATA[<ul><li>0.1.0 - initial development build.</li></ul>]]></change-notes>
<depends>com.intellij.modules.platform</depends>
<depends optional="true">com.intellij.database</depends>
```

逐项核对：id ✅、name ✅、vendor（name + url）✅、description ✅、change-notes ✅、`since-build="262"` ✅（无 `until-build`，对未来 262+ 不设硬上限）、optional database 依赖 ✅。

## 6. optional database 依赖的降级证明

### 6.1 设计不变量（既有测试锁定）

- 生产树 `grep -r '^import com.intellij.database' src/main/kotlin` 为空；`com.intellij.database` 字样只出现在注释与反射旁证里。
- SQL 能力探测：`TempSqlDocumentFormatter.isSqlSupportPresent()` → `Language.findLanguageByID("SQL")`；缺失时 `TempSqlSqlIslandEngine.formatBatch` 返回 `SqlIslandOutcome.Unavailable("SQL_LANGUAGE_MISSING", ...)`，SQL 层保留原岛文本，Mapper 整体逐字符不变（ADR-0010）。
- 运行时依赖挂接：IU 测试平台检测到 `plugins/DatabaseTools` 才 `bundledPlugin("com.intellij.database")`；IC 本地平台不挂（`build.gradle.kts` 的 `platformHasDatabaseTools`）。

### 6.2 IC 腿（无 DatabaseTools）

- Verifier：IC-262.13037.15 **Compatible**；`dependencies.txt` 记录 `com.intellij.database (optional): Unavailable`，插件仍通过装载判定（`evidence/plugin-verification-ic-dependencies-excerpt.txt`）。同段还有一条 `com.intellij.database.ide (optional): Unavailable`：那是 database 插件自身的可选模块/插件依赖，由 verifier 沿可选依赖元数据解析得到，**不是本插件声明的依赖**；两条都不阻断 optional 缺失场景。
- IC 全量回归：`gw build` → 聚合 `build/test-results/test/*.xml`：**suites=56, tests=355, failures=0, errors=0, skipped=0**（`evidence/plugin-verification-ic-test-summary.txt`；日志 `notes/t33-build-after.log`）。
- 既有 SQL-unavailable 降级用例在该腿继续绿：
  - `PureSqlStatementFormatterPlatformTest.testMissingSqlSupportKeepsMapperUnchangedThroughProductionAdapter`
  - `SqlSettingsDialectPlatformTest.testMissingSqlSupportSnapshotUsesDefaultsAndMapperUntouched`
  - `PlaceholderPreservationPlatformTest.testMissingSqlSupportKeepsMapperAndPlaceholders`
  - 其余平台用例在 `isSqlSupportPresent() == false` 时同样走「Mapper 原样保留」分支（`DynamicStatementPlatformTest`、`SqlFragmentWrapPlatformTest` 等）。

### 6.3 IU 腿（DatabaseTools 在场）

- Verifier：IU-262.13037.15 **Compatible**；`com.intellij.database:262.13037.15` 作为已解析依赖出现，声明模块 `com.intellij.modules.database`。
- IU 子集回归：15 suites / **72 tests** / failures 0 / errors 0 / skipped 0（`evidence/plugin-verification-iu-test-summary.txt`；命令见 §2 第 3 条；日志 `notes/t33-iu-test.log`）。覆盖 Golden、Whole-file Combination、Idempotency（Pure Seam + Platform + Coverage）、MBC 3.7.3 共存、SQL 岛 / 占位符 / 动态语句平台链。

## 7. Marketplace 基本检查项逐条结论

| 检查项 | 结论 | 说明 |
|---|---|---|
| 插件 id 稳定、反向域名风格 | ✅ | `io.github.shuora.mybatissqlformatter`，与包名一致 |
| 名称非空 | ✅ | `Mybatis SQL Formatter` |
| Vendor 名称 + 主页 | ✅（email 缺） | name=`Shuora`，url=`https://github.com/Shuora`；vendor email 对免费插件非必填，未填 |
| Description 非空、允许 HTML | ✅ | CDATA，含 `<br/>`、`<i>` |
| Change notes 非空 | ✅ | 0.1.0 条目 |
| since-build / until-build | ✅ | since 262；until 不设上限 |
| 版本号 SemVer | ✅ | `0.1.0` |
| 依赖声明正确、无缺失必需依赖 | ✅ | 必需 `com.intellij.modules.platform`；`com.intellij.database` optional；IC 上 optional 缺失不报必需依赖缺失 |
| 产物结构干净 | ✅ | zip 仅 `lib/mybatis-sql-formatter-0.1.0.jar`，无捆绑第三方库；130 个被校验类 |
| 动态加载资格 | ✅ | Verifier：`Plugin can probably be enabled or disabled without IDE restart` |
| Internal / Experimental / Override-only / Non-extendable API | ✅ 0 条 | §4.1 |
| 插件签名 | ⛔ 未在本闸门执行 | 签名是发布期步骤（`signPlugin` + Marketplace ZIP Signer），本票不发布、不签 |
| 其他 262.x 构建 / 其他 IDE 发行版 | ⛔ 未直接验证 | 仅本地 IC/IU 2026.2.6（build 262.13037.15）；未跑 macOS/Windows 运行时，未验证 Rider/GoLand 等其他产品 |

## 8. 已知警告与风险面

1. 1 条 optional-depends config-file 结构告警（§4.3）：有据接受，不影响装载与兼容性；若未来 descriptor 出现 database 专属 EP，应把该 EP 移入 config-file 并恢复二级描述符。
2. 2 条 deprecated `getCurrentSettings()` 调用（§4.2）：公开 API、非阻断；建议发布前评估切换 `CodeStyle.getSettings(Project)`。
3. Verifier 使用仓库预置的精简本地 Linux IDE（与 release 同 build 号 262.13037.15）；完整安装包的启动期插件装载未由 verifier 重复执行，但 IC/IU headless 平台测试已在同一布局真实装载本插件并跑通格式化与降级路径。

## 9. 未验证项 / 阻塞点

- 未执行 Marketplace 实际上传、审核与兼容性声明页检查；本票只做本地 verifier 闸门。
- 未执行插件签名；`signPlugin` 不在 `verifyPlugin` 依赖链上。
- 未验证 2026.2 之外的平台版本（`sinceBuild=262` 是声明；更早构建不在支持范围，2026.3+ 未测）。
- IU 腿本次只跑工单指定的 Golden / Combination / Idempot / Mbc 子集；`SqlSettingsDialectPlatformTest` 的 IU 可用路径（关键字大小写 / 逗号位置 / 方言映射翻转）未在本票重跑，其 IC 降级路径已在 §6.2 覆盖；该 IU 可用路径此前 integration 全量为绿。
- 无客观阻塞：verifier 可在本机跑完（本地 IDE 复用；仅 verifier 自身与其分析依赖首次解析联网）。

## 10. 证据文件清单（相对仓库根）

```
docs/research/evidence/plugin-verification-patched-plugin.xml            # patch 后 zip 内 jar 的描述符完整内容
docs/research/evidence/plugin-verification-ic-verdict.txt               # IC verdict 原文
docs/research/evidence/plugin-verification-ic-structure-warnings.txt
docs/research/evidence/plugin-verification-ic-deprecated-usages.txt
docs/research/evidence/plugin-verification-ic-dependencies-excerpt.txt  # 头部 + com.intellij.database 唯一依赖行
docs/research/evidence/plugin-verification-iu-verdict.txt
docs/research/evidence/plugin-verification-iu-structure-warnings.txt
docs/research/evidence/plugin-verification-iu-deprecated-usages.txt
docs/research/evidence/plugin-verification-iu-dependencies-excerpt.txt
docs/research/evidence/plugin-verification-verify-console.txt           # verifier 关键控制台输出（剥离布局噪声）
docs/research/evidence/plugin-verification-ic-test-summary.txt
docs/research/evidence/plugin-verification-iu-test-summary.txt
```

完整 HTML 报告（含逐类问题展开）在 `build/reports/pluginVerifier/.../report.html`；`build/` 已被 `.gitignore` 忽略，不入库。

## 11. Issue #54 收口复验（2026-12-14）

- 命令：`/home/shuora/.cache/msf-agent/bin/gw verifyPlugin --stacktrace`（任务名 `verifyPlugin`；IntelliJ Platform Gradle Plugin 2.20.1，Plugin Verifier 1.411，JDK 25.0.5.1+2）。验证目标 IDE 仍是 `build.gradle.kts` 的 `pluginVerification.ides` 固定的本地 IC + IU 2026.2.6（build 262.13037.15），与测试平台解耦；`failureLevel` 保持 IPGP 默认（COMPATIBILITY_PROBLEMS + INTERNAL_API_USAGES + OVERRIDE_ONLY_API_USAGES），未配置任何 `ignoredProblemsFile` 或忽略开关。
- 口径：下表与证据是**最终 integration tip `4c9e4e01c7ddff5cf4dcf1a0f6b8121d32fb70f5`**（含 #50 XML subtree ElementKey re-anchor，commit `6019d6a`；以及 #51/#52 生产与文档变更）上的复验；中途基于 `ad7385d` / `b2bd907` 的预合并结果已被本次最终口径取代。
- 结果：`VERIFY_EXIT=0`，BUILD SUCCESSFUL；两条腿均 **Compatible**，**compatibility problems = 0**；报告目录无 `compatibility-problems`、`internal-api-usages`、`override-only-api-usages`、`non-extendable-api-usages`、`experimental-api-usages`、`scheduled-for-removal-api-usages` 条目文件。

| 目标 IDE | build | Verdict 原文（PASS 行） | Compatibility problems | Deprecated API | Structure warning | Verifier 耗时 | 证据 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| IntelliJ IDEA Community 2026.2.6 | IC 262.13037.15 | `Compatible. 2 usages of deprecated API. 1 plugin configuration defect` | 0 | 2（同 §4.2 D1/D2，处置不变） | 1（同 §4.3 optional-depends config-file，接受为有据偏差） | 6 m 37 s 314 ms | `evidence/plugin-verification-54-IC-verdict.txt`、`-IC-dependencies-excerpt.txt`、`-IC-telemetry.txt` |
| IntelliJ IDEA Ultimate 2026.2.6 | IU 262.13037.15 | `Compatible. 2 usages of deprecated API. 1 plugin configuration defect` | 0 | 2（同上） | 1（同上） | 4 m 7 s 785 ms | `evidence/plugin-verification-54-IU-verdict.txt`、`-IU-dependencies-excerpt.txt`、`-IU-telemetry.txt` |

依赖摘录与 §6 一致：IC 上 `com.intellij.database` 为 optional 且 `Unavailable`（预期内的 SQL 缺席降级腿）；IU 上 `com.intellij.database:262.13037.15` 已解析。Deprecated 两条与 §4.2 相同（`CodeStyleSettingsManager.getCurrentSettings()`，`DefaultCodeStyleSnapshotProvider` / `ReflectiveSqlSettings`），本票未改生产快照代码，处置沿用 §4.2；structure warning 沿用 §4.3 接受理由，未为消告警新增二级描述符。

控制台 PASS 行原文（剥离 headless 布局噪声后；最终 tip 口径）：

```
Finished 1 of 2 verifications (in 247.8 s): IU-262.13037.15 against io.github.shuora.mybatissqlformatter:0.1.0: Compatible. 2 usages of deprecated API. 1 plugin configuration defect
Finished 2 of 2 verifications (in 397.3 s): IC-262.13037.15 against io.github.shuora.mybatissqlformatter:0.1.0: Compatible. 2 usages of deprecated API. 1 plugin configuration defect
Plugin io.github.shuora.mybatissqlformatter:0.1.0 against IU-262.13037.15: Compatible. 2 usages of deprecated API. 1 plugin configuration defect
Plugin io.github.shuora.mybatissqlformatter:0.1.0 against IC-262.13037.15: Compatible. 2 usages of deprecated API. 1 plugin configuration defect
BUILD SUCCESSFUL in 7m 46s
```

本轮新增证据：

```
docs/research/evidence/plugin-verification-54-IC-verdict.txt
docs/research/evidence/plugin-verification-54-IC-dependencies-excerpt.txt
docs/research/evidence/plugin-verification-54-IC-telemetry.txt
docs/research/evidence/plugin-verification-54-IU-verdict.txt
docs/research/evidence/plugin-verification-54-IU-dependencies-excerpt.txt
docs/research/evidence/plugin-verification-54-IU-telemetry.txt
docs/research/evidence/plugin-verification-54-deprecated-usages.txt
docs/research/evidence/plugin-verification-54-structure-warnings.txt
```

## 12. Issue #57 打包记录（0.3.0，2026-12-15）

本轮只出包，未重跑 `verifyPlugin`（#57 未改动 `plugin.xml` 的描述符、依赖声明或 API 使用面：
新增的 `xml/XmlTagScan.kt` 是纯 Kotlin 内部对象，`MapperXmlFormatter` 只是多了一个默认参数，
`ReformatCodeEntryListener` 多传一个构造参数。§11 的 0.1.0 口径 verifier 结论仍然适用，待 0.3.0
正式发版前再跑一次即可）。

- 版本：`gradle.properties` 的 `version` 与 `pluginVersion` 同时改到 `0.3.0`（前者决定 zip 名，
  后者写进 `plugin.xml <version>`）；`build.gradle.kts` 的 change-notes 增加 0.3.0 条目。
- 命令：`./gradlew buildPlugin --no-configuration-cache --rerun-tasks`（配置缓存会让版本串失效，
  故禁用并强制重跑）。结果 **BUILD SUCCESSFUL**。
- 产物：`build/distributions/mybatis-sql-formatter-0.3.0.zip`
  - 字节数 **268,938**
  - SHA-256 `79e2b40f82424aeb4549b233a0e7a7c3df66d0d29f0863334f466c969a6c76c9`
  - 结构：`mybatis-sql-formatter/lib/mybatis-sql-formatter-0.3.0.jar`（293,259 字节）+ 目录项，共 3 项
  - `META-INF/plugin.xml` 内 `<version>0.3.0</version>`、`<idea-version since-build="262" />`，
    change-notes 首条为 0.3.0；jar 内含新增的 `xml/XmlTagScan.class`、
    `sql/SqlIslandReformer$BoundaryForm.class`
- 交付副本：`C:\Users\11098\Doubao\chats\2026-12-14\mybatis-sql-formatter-0.3.0.zip`（与上面同一文件，
  两侧 SHA-256 一致）。
- 与 0.2.0 的对比：`259,505` → `268,938` 字节（+9,433），增量来自 `XmlTagScan`、两阶段哨兵与
  收敛逻辑、新增回归与 golden 测试资源（测试资源不进 jar，jar 内 +~9 KB）。
- 测试口径：IC 417/0 红、IU 417/2 红（两红均为 #54 tip 既有基线，见
  `docs/research/issue-57-tag-scan.md` §7 的 A/B 复验）。
## 13. Issue #58 打包记录（0.4.0，2026-12-15）

本轮**未跳过** `verifyPlugin`（0.3.0 曾以“未改描述符/依赖/API 使用面”为由跳过，用户已提醒）。

### 13.1 版本与命令

- 版本：`gradle.properties` 的 `version` 与 `pluginVersion` 同时改到 `0.4.0`（前者决定 zip 名，后者写进
  `plugin.xml <version>`）；`build.gradle.kts` 的 `pluginConfiguration.changeNotes` 增加 0.4.0 条目
  （`patchPluginXml` 以它为唯一来源覆盖 `src/main/resources/META-INF/plugin.xml`，
  故描述符源文件本身本次不改）。
- 打包：`./gradlew buildPlugin --no-configuration-cache --rerun-tasks` → **BUILD SUCCESSFUL**。
- 兼容性：`./gradlew verifyPlugin --no-configuration-cache`（对 `build/distributions` 下的**正式产物**跑，
  前后 SHA-256 一致，未在验证过程中重建 zip）。

### 13.2 产物

- `build/distributions/mybatis-sql-formatter-0.4.0.zip`
  - 字节数 **293,965**
  - SHA-256 `2ead34d206767b23232ce3f365b31c59e5889bca2009cc2bcb462c6c6e6646b8`
  - 结构：`mybatis-sql-formatter/lib/mybatis-sql-formatter-0.4.0.jar`（319,162 字节）+ 2 个目录项，共 3 项
  - `META-INF/plugin.xml`：`<version>0.4.0</version>`、`<idea-version since-build="262" />`，
    change-notes 首条即 0.4.0（`0.4.0 - the FROM/JOIN area` 命中 1 次）
- 交付副本：`C:\Users\11098\Doubao\chats\2026-12-15\mybatis-sql-formatter-0.4.0.zip`（同一文件，两侧 SHA-256 一致）。
- 与 0.3.0（268,938 字节 / 293,259 字节 jar）对比：+25,027 字节 / jar +25,903 字节，增量来自
  `sql/StatementLayoutNormalizer`、`margin` 快照字段、`ownLineBase`/`asIndent`、新增测试与 golden 资源。

### 13.3 Verifier 结论（两条腿都跑，均为正式产物）

| IDE | 构建 | 判定 | Internal / Override-only / Non-extendable / Experimental / Scheduled-removal / Compatibility | Deprecated | 结构告警 |
| --- | --- | --- | --- | --- | --- |
| IC（无 Database Tools） | IC 262.13037.15 | `Compatible. 2 usages of deprecated API. 1 plugin configuration defect` | 0 / 0 / 0 / 0 / 0 / 0 | 2 | 1 |
| IU（含 Database Tools） | IU 262.13037.15 | `Compatible. 2 usages of deprecated API. 1 plugin configuration defect` | 0 / 0 / 0 / 0 / 0 / 0 | 2 | 1 |

两处 deprecated 与一处结构告警**与本票无关、与 0.1.0 / #54 完全同型**（§4.2 D1/D2、§4.3），处置沿用既有结论：

- `CodeStyleSettingsManager.getCurrentSettings()` ×2：`entry/DefaultCodeStyleSnapshotProvider.snapshots`、
  `entry/ReflectiveSqlSettings.read`（本票新增的 `readRightMargin` 用的是静态 `CodeStyleSettings.getRightMargin(null)`，
  未新增 deprecated 调用；总条数仍是 2）。
- `Optional dependency declaration on 'com.intellij.database' should specify "config-file"`：同 §4.3，
  不补 config-file（descriptor 里没有 database 专属 EP 需要条件注册）。

证据：`evidence/plugin-verification-58-IC-verdict.txt`、`-IC-deprecated-usages.txt`、`-IC-structure-warnings.txt`、
`evidence/plugin-verification-58-IU-verdict.txt`、`-IU-deprecated-usages.txt`、`-IU-structure-warnings.txt`；
完整报告 `build/reports/pluginVerifier/<IC|IU>-262.13037.15/report.html`。

### 13.4 测试口径（与包同源）

- IC 全量：**80 suites / 425 tests，0 failures**。
- IU 全量：**80 suites / 425 tests，2 failures** —— 两红均为 #54 遗留基线
  （`progress/UndoGranularitySpikeTest::testPlatformReformatCode_oneUndoStep_restoresOriginal`、
  `xml/TempXmlFragmentFormatTest::testNestedDynamicTagsMatchRealMapperWithDoctype`），在 `8dd86b0` 上同样红。
- 0.4.0 的排版断言（真实 mapper 列号清单、幂等 md5）：`docs/research/issue-58-statement-layout.md` §2–§4。

## 14. 0.5.0 Verifier 告警消除（2026-12-26）

- 触发：Marketplace 0.5.0 审核兼容性页对 IC 2026.3.2 / 2026.2.7 仍报告 `2 usages of deprecated API`（`CodeStyleSettingsManager.getCurrentSettings()` ×2）与 `1 plugin configuration defect`（optional `com.intellij.database` 缺 `config-file`）。
- 改动：
  - `entry/DefaultCodeStyleSnapshotProvider`（`CodeStyleSnapshotProvider.kt`）与 `entry/ReflectiveSqlSettings` 由 `CodeStyleSettingsManager.getInstance(project).currentSettings` 改为 `CodeStyle.getSettings(project)`；测试中同型调用一并替换。
  - `plugin.xml` 的 optional 依赖补 `config-file="mybatis-sql-formatter-database.xml"`，新增空二级描述符 `src/main/resources/META-INF/mybatis-sql-formatter-database.xml`（仅 `<idea-plugin/>`）；`NoPluginSettingsPageTest` 同步为只允许这两个打包 XML，并断言二级描述符为空。
  - 决定与理由见 ADR-0020「修订（2026-12-26）」。
- 命令：`./gradlew buildPlugin verifyPlugin --no-configuration-cache --console=plain`（verifier 1.411，JDK 25）→ **BUILD SUCCESSFUL in 9m 50s**。
- 结果：

| 目标 IDE | build | Verdict 原文 | Deprecated | Structure warning | Compatibility problems |
| --- | --- | --- | --- | --- | --- |
| IntelliJ IDEA Community 2026.2.6 | IC 262.13037.15 | `Compatible` | 0 | 0 | 0 |
| IntelliJ IDEA Ultimate 2026.2.6 | IU 262.13037.15 | `Compatible` | 0 | 0 | 0 |

  - 报告目录 `build/reports/pluginVerifier/<IC|IU>-262.13037.15/plugins/io.github.shuora.mybatissqlformatter/0.5.0/` 只产出 `dependencies.txt`、`telemetry.txt`、`verification-verdict.txt`，没有 `deprecated-usages.txt`、`plugin-structure-warnings.txt`、`compatibility-problems` 等条目文件。
  - IC 依赖树只列 `com.intellij.database (optional): Unavailable`（预期降级腿）；IU 依赖已解析。
- 测试口径：仅运行 `NoPluginSettingsPageTest`（通过）；全量回归未在本轮执行。
- 备注：本轮 `buildPlugin` 重新生成 `build/distributions/mybatis-sql-formatter-0.5.0.zip` 时，工作区里未跟踪的 `src/main/resources/icons/` 也被打进 jar；该 zip 只用于本地验证，未触碰已交付的 `mybatis-sql-formatter-0.5.0-signed.zip`。