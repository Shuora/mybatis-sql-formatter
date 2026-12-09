# 范围守卫与 MybatisX 共存证据（issue #32）

> 日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t32` ｜ 分支：`ticket/32-scope-guard`
> 环境：headless IntelliJ Community 2026.2.6（`/home/shuora/.local/ide-ic`），JDK 25，IntelliJ Platform Gradle Plugin。本机未安装 MybatisX / MyBatisCodeHelperPro，也没有 GUI。
> 原始控制台摘录：`docs/research/evidence/scope-guard-test-output.txt`。

## 1. 复现方式

```bash
cd /home/shuora/.cache/msf-agent/wt/t32
/home/shuora/.cache/msf-agent/bin/gw test          # 全量测试
/home/shuora/.cache/msf-agent/bin/gw build         # 构建 + 插件校验
```

本票新增 4 个测试类、18 个用例；merge `integration/mybatis-sql-formatter` 后全量套件 209 个用例，0 failures / 0 errors（headless IC 2026.2.6，JDK 25）：

| 测试类 | 用例数 | 性质 |
| --- | --- | --- |
| `entry/PluginDescriptorScopeAuditTest` | 5 | 纯 JUnit，描述符 + 主源码注册面审计 |
| `entry/NonMapperScopeGuardPlatformTest` | 6 | 平台测试，继承 `MybatisPlatformTestBase` |
| `entry/PlainXmlPlatformUnchangedTest` | 4 | 平台测试，继承 `MybatisPlatformTestBase` |
| `entry/MapperCoexistencePlatformTest` | 3 | 平台测试，继承 `MybatisPlatformTestBase` |

## 2. 验收口径映射

| 验收要求 | 对应测试 | 证据口径 |
| --- | --- | --- |
| `plugin.xml` 没有 `lang.formatter`，不抢平台 formatter | `PluginDescriptorScopeAuditTest.descriptorDeclaresOnlyTheAllowedRegistrationSurface`、`mainSourcesImplementNoFormatterBuilderRestrictionOrPostProcessor` | **实测**：解析描述符、剥离注释后扫描禁止 token；遍历 `src/main/kotlin` 扫描格式化器 / restriction / post-processor 类型引用 |
| 普通 XML（非 Mapper）格式化结果不变，逐字符等于平台直接 `CodeStyleManager.reformat` | `PlainXmlPlatformUnchangedTest`（4 用例：Spring beans、Maven project、logback、伪 mapper 无 namespace） | **实测**：同一文本先在临时 PSI 上跑独立 `CodeStyleManager.reformat` 取基线；再经真实 ReformatCode 动作跑订阅了生产入口的 fixture；Document 文本与基线逐字符相等 |
| 非 Mapper XML / 非 XML 零改写 | `NonMapperScopeGuardPlatformTest`（6 用例：无 namespace `<mapper>`、`<project>`、`.sql`、`.properties`、`VirtualFile == null`、无 Editor） | **实测**：记录 formatter 调用次数与 Document 原文；守卫拒绝后调用 0 次、Document 逐字符不变 |
| Mapper XML 只被本插件处理一次，单次动作无重复介入 | `MapperCoexistencePlatformTest.testOneReformatAction_invokesEntryFormatterExactlyOnce`；审计 `productionCodeHasOneActionListenerEntryAndNoBusSubscriptionInCode` | **实测**：订阅真实 `AnActionListener.TOPIC` 后执行一次 ReformatCode，记录 formatter 恰好调用一次；生产代码只有入口类引用 `AnActionListener`，且不在代码里 `.subscribe(` |
| 不注册 formatter、不订阅文档级格式化 | `PluginDescriptorScopeAuditTest` 全部 5 用例 | **实测**：描述符 allowlist + 禁止 token + 主源码类型扫描；无 `<extensions>` / 服务 / 项目级监听 / post-processor |
| 同一文档连续两次 ReformatCode 输出稳定，第二次 `Unchanged`、不进撤销栈 | `MapperCoexistencePlatformTest.testSecondPass_entryUnchanged_addsNoEntryUndoPoint`、`testSecondPassWithRealLayer_documentStableAndIdempotent` | **实测（入口 / 会话路径）**：第二次 Document 稳定、spy 返回自身输入；去掉层内 detached 协作器的第二次 no-op 用例断言撤销栈不增长。**等价论证**：层内 detached 命令归属见 §4 |
| 注册项逐条说明为什么不与第三方竞争 | ADR `docs/adr/0013-scope-guard-mybatisx.md` §1 审计表 | **设计记录**：每条注册项对应的竞争面与隔离理由 |

## 3. 实测观察（headless IC 2026.2.6）

- **注册面**：`plugin.xml` 根元素子节点仅 `id`、`name`、`vendor`、`description`、`change-notes`、`depends`、`applicationListeners`、`actions`；唯一一个 listener 挂 Application 总线、topic `AnActionListener`、class `ReformatCodeEntryListener`；唯一一个 action 是 Smoke Test 占位动作，无 `use-shortcut-of` / `override-text`。主源码未出现 `CustomFormattingModelBuilder`、`LanguageFormattingRestriction`、`PostFormatProcessor`、`InjectedFormattingOptionsProvider`、`FormattingModelBuilder`、`com.intellij.lang.formatter`。
- **守卫零改写**：6 个非目标上下文中，记录 formatter 调用均为 0；Document 与触发前逐字符相等（含 `.sql` 与 `VirtualFile == null`、无 Editor 上下文）。
- **普通 XML 等价**：4 类非 Mapper XML 经真实 ReformatCode 动作后的 Document 文本，与独立 `CodeStyleManager.reformat` 基线逐字符相等。
- **单入口单次调用**：一次 ReformatCode 动作内，入口 formatter 调用 1 次；未观察到同一次动作重复触发。
- **第二次幂等**：第二次 dispatch 后 Document 与第一次后相等；生产 formatter spy 第二次返回自身输入；entry/session 路径第二次 no-op 不增加撤销点。

## 4. 等价论证与边界（本机未实测）

MybatisX / MBC 未安装，以下结论由注册面隔离 + 单入口 + 幂等 seam 等价推出，而不是真机共存观测：

1. **不进入格式化管线竞争**：本插件不注册 `lang.formatter` / `CustomFormattingModelBuilder` / `LanguageFormattingRestriction` / `PostFormatProcessor` / 注入选项提供者。MybatisX 的 XML formatter 与 post-processor 所在的扩展点链路上不会出现本插件组件；`order` 选择、restriction 判定、格式化后回调都不会调用本插件。
2. **不存在本插件造成的二次排版**：入口只在动作派发层观察 `ReformatCode`；生产代码没有第二个监听订阅、没有文档级格式化挂钩。入口写命令基于动作时刻捕获的原始文本，不二次解析第三方格式化模型。
3. **第二次 no-op 不会来回抖**：纯函数 seam 幂等（golden / 幂等测试已覆盖）；第二次 formatter 输出等于输入时，入口在写命令之前判定 `Unchanged`，不打开 `WriteCommandAction`、不产生撤销点。
4. **层内 detached 命令的撤销归属**：真实 XML 层在临时内存 PSI 上开自己的 detached `WriteCommandAction`（#13）。该命令不引用 Mapper Document，但 headless `UndoManagerImpl` 仍把它记为项目级命令；本票未把该层内命令计入入口撤销断言。真机上临时命令是否污染 Mapper 撤销栈，归 #13 / #16 复核；本票未改 `xml/`、`sql/` 内部。

## 5. 未验证清单（沿用 spike #4 §7，需真机人工复验）

- [ ] 安装 MybatisX / MBC 3.7.3 后，对 Mapper XML 按 ReformatCode：动作监听是否被调用、`VirtualFile` 与选区是否可见。
- [ ] MBC 动作 `MybatisReformatCurrentStatement` 抢占 `ReformatCode` 快捷键后，本插件监听到的动作 id / 动作类；快捷键改绑后是否跟随。
- [ ] 非 Mapper XML、Java / SQL 文件触发 ReformatCode 时，入口过滤后是否完全 no-op（真机）。
- [ ] Ultimate Database Tools and SQL 插件在场时，SQL 临时文档格式化与方言路径的行为；本 headless IC 环境无 SQL 语言。
- [ ] 连续两次格式化在真机 IDE 的撤销 / 重做表现。

## 6. 与既有决策 / spike 的关系

- 入口形态与过滤链：ADR-0007、spike `docs/research/spike-reformat-entry.md`。
- 检测器纯文本规则：ADR-0005。
- 事务 / 撤销粒度：ADR-0008、`FormatSessionTransactionTest`。
- 与 MBC / MybatisX 的扩展点事实：`docs/research/existing-formatters.md`。
- 本票只把上述既有决策固化为注册面审计、守卫与等价测试；未改动 XML / SQL 两层内部。
