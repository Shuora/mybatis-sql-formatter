# Spike 研究：MBC No formatter 下的 ReformatCode 入口

> Issue: #4（parent #1）
> 日期：2026-12-09
> 分支：`ticket/4-spike-reformat-entry`
> 环境：本地 headless IntelliJ Community 2026.2.6（`/home/shuora/.local/ide-ic`），JDK 25，IntelliJ Platform Gradle Plugin 2.20.1，Kotlin 2.4.21，test-framework 262.13037.15。本机未安装 MBC 3.7.3，也没有 GUI。

## 1. 问题与范围

回答：MBC formatter 设为 `No formatter` 时，哪条入口能稳定拿到 Mapper XML 的 ReformatCode 调用。候选两条：

- **探针 A**：`com.intellij.psi.impl.source.codeStyle.PostFormatProcessor`（扩展点 `com.intellij.postFormatProcessor`）。
- **探针 B**：`com.intellij.openapi.actionSystem.ex.AnActionListener`（订阅 `AnActionListener.TOPIC`）。

本机没有 MBC、没有 GUI，无法真正“在装有 MBC 3.7.3 的沙箱 IDE 里点 Ctrl+Alt+L”。本研究把能在 headless 平台测试里得出结论的部分做成可重复测试；MBC 相关的拦截行为只做平台机制层面的推理，并在第 5、7 节明确标为未在本机验证。

## 2. 复现方式

- 探针与测试：`src/test/kotlin/io/github/shuora/mybatissqlformatter/spike/`（test-only；未被 `src/main` 引用，未修改 `plugin.xml`）。
- 注册方式：测试 `setUp` 中通过 `PostFormatProcessor.EP_NAME.point.registerExtension(probe, testRootDisposable)` 动态注册探针 A；通过 `ApplicationManager.getApplication().messageBus.connect(testRootDisposable).subscribe(AnActionListener.TOPIC, probe)` 订阅探针 B；随测试根 Disposable 自动注销。
- 触发方式：`myFixture.performEditorAction(IdeActions.ACTION_EDITOR_REFORMAT)`，动作 id `ReformatCode`，动作类 `com.intellij.codeInsight.actions.ReformatCodeAction`。
- 命令：`cd /home/shuora/.cache/msf-agent/wt/t4 && /home/shuora/.cache/msf-agent/bin/gw test --tests "*ReformatEntrySpikeTest*"`
- 原始测试输出：`docs/research/evidence/reformat-entry-spike-test-output.txt`。

## 3. 平台事实（来自本地平台 jar 字节码核对）

- EP：`com.intellij.postFormatProcessor`，接口 `...codeStyle.PostFormatProcessor`，抽象方法 `processElement(PsiElement, CodeStyleSettings)` 与 `processText(PsiFile, TextRange, CodeStyleSettings)`；`EP_NAME` 可直接取 `point` 动态注册。
- Action id 常量：`IdeActions.ACTION_EDITOR_REFORMAT = "ReformatCode"`（不是 `ACTION_REFORMAT`）。
- 显式格式化标记：`com.intellij.psi.formatter.FormatterUtil.isFormatterCalledExplicitly()`（静态 boolean）。
- 测试基类：`com.intellij.testFramework.fixtures.BasePlatformTestCase`（JUnit3 风格测试方法）。

## 4. 实测结果

测试类 `ReformatEntrySpikeTest`，6 个测试方法、7 次 ReformatCode 动作（最后一个方法连续触发两次）。探针 A 计数 = `PostFormatProcessor` 观测条数；探针 B 计数 = `AnActionListener.afterActionPerformed` 观测条数。原始观测见证据文件。

| # | 测试用例 | 文件 | 文件类型 | 选区 | 探针 A（阶段 / 次数） | 探针 B（次数 / 动作身份） | `isFormatterCalledExplicitly()`（A 内 / B 内） |
|---|---|---|---|---|---|---|---|
| 1 | `testMapperXmlWithoutSelection` | `UserMapper.xml`（rootTag=mapper） | XML | 无 | `processText` ×1；`processElement` ×0 | 1；actionId=`ReformatCode` | true / false |
| 2 | `testPlainXmlWithoutSelection` | `plain.xml`（rootTag=configuration） | XML | 无 | `processText` ×1；`processElement` ×0 | 1；actionId=`ReformatCode` | true / false |
| 3 | `testNonXmlJavaFile` | `Sample.java` | JAVA | 无 | `processText` ×1；`processElement` ×0 | 1；actionId=`ReformatCode` | true / false |
| 4 | `testMapperXmlWithSelection` | `UserMapper.xml` | XML | 选区 10 字符（`FROM users`） | `processText` ×1；`processElement` ×0 | 1；actionId=`ReformatCode` | true / false |
| 5 | `testPlainXmlWithSelection` | `plain.xml` | XML | 选区 6 字符（`layout`） | `processText` ×1；`processElement` ×0 | 1；actionId=`ReformatCode` | true / false |
| 6 | `testReformatTwice` | `UserMapper.xml` | XML | 无 | 每次运行 1，两次共 2；`processElement` ×0 | 每次动作 1，两次共 2 | true / false（每次动作一致） |

补充观测（同一批原始输出）：

- 每条探针 B 记录：`actionClass=com.intellij.codeInsight.actions.ReformatCodeAction`，`actionId=ReformatCode`。
- 探针 B 能拿到 `VirtualFile`（name / fileType）与选区（`selection`、长度 = `selectionEnd − selectionStart`）；拿不到 rootTag（rootTag 只在探针 A 的 PsiFile 侧记录）。
- 探针 A 在本流程里只走 `processText`；`processElement` 在全部 7 次动作中 0 次被调用。
- 连续触发两次：探针 B 每次动作 1 次（两次共 2），探针 A 每次格式化 1 次（两次共 2），同一次动作内没有重复触发。
- 探针 A 本次未按语言过滤（测试探针注册在语言无关的默认位置），所以对 Java、普通 XML 也触发；生产入口的 Mapper XML 过滤由插件自己负责，与探针注册方式无关。

### 显式调用判断

- 在探针 A（格式化管线内）读到 `explicit=true`；在探针 B（动作层）读到 `explicit=false`。
- 结论：`FormatterUtil.isFormatterCalledExplicitly()` 是格式化管线内的标记，动作层观察点看不到。生产入口不能靠它区分“显式 ReformatCode”，必须用动作身份（action id / 动作类）与事件上下文（编辑器在场、编辑器/Code 菜单上下文）判断。

## 5. 本机验证边界

### 已在本机 headless 验证

- 探针 B 对 Mapper XML、普通 XML、Java、无选区、有选区、连续两次触发都稳定触发，每次动作 1 次；能拿到文件与选区。
- 探针 A 在平台格式化确实运行时，每次动作经 `processText` 触发 1 次；`processElement` 未被调用。
- 动作身份可由探针 B 取得：action id `ReformatCode`，动作类 `ReformatCodeAction`。
- 显式标记在探针 A 内为 true、探针 B 内为 false；动作层不能用该标记判断显式调用。
- 两次触发之间计数稳定，没有在同一次动作内重复执行。

### 未在本机验证（平台机制推理或留待人工）

- MBC 3.7.3 安装、formatter=`No formatter` 时的真实拦截；本机无 MBC、无 Ultimate Database 插件。
- MBC 的 `LanguageFormattingRestriction` 在何处、以什么顺序拒绝 Mapper XML 格式化；本研究未加载该 restriction。
- 动作层是否也被 MBC 抑制（动作被禁用、被 MBC 动作吞掉或改派）：未验证。
- MBC 动作 `MybatisReformatCurrentStatement`（`use-shortcut-of="ReformatCode"`）与本插件动作并存时的派发顺序：未验证。
- 临时 XML / SQL 文档、SQL 方言、回填、撤销 / 取消、大文件性能：属于 spike #5 / #6 与后续 ticket，不在本票范围。

## 6. 结论与决策

**生产入口选探针 B：`AnActionListener`。**

理由：

1. 观察点在动作派发层，先于任何 formatter 与 `LanguageFormattingRestriction`；即使平台格式化被 restriction 拒绝，动作派发仍然发生，探针 B 仍能拿到这次 ReformatCode 调用。探针 A 只有在格式化管线真正构建出格式化模型之后才会被调用；一旦 restriction 在模型构建前拒绝格式化，探针 A 整条被绕开（spec #1 Known Risks 第 1 条；平台机制推理，未在 MBC 机器上实测）。
2. 实测中探针 B 对 Mapper XML、普通 XML、Java、无 / 有选区、连续两次都稳定触发 1 次 / 动作；能拿到文件与选区，满足 spec“范围与选区”所需的入口信息。
3. 探针 A 与格式化生命周期耦合：平台拒绝格式化时它拿不到调用；且本流程里 `processElement` 未被调用，可挂钩的只有 `processText`，作为主入口更弱。

为什么不用探针 A 作为主入口：

- 失败模式确定性更高：restriction 生效即静默丢失，且动作层没有证据可兜底。
- 只能“搭平台格式化的便车”，无法在平台拒绝格式化时自己接管 XML / SQL 两层排版；本插件的 XML Layer / SQL Layer 本来就要自己排版（ADR-0002），入口需要在格式化被拒绝时仍能触发。
- 可作为未来辅助后处理（平台格式化确实跑起来之后做后校正），但不作为生产入口，也不注册进生产路径。

### 选中入口的失败模式与兜底

1. **动作本身被抑制（选中入口的主要失败模式）**：若在装了 MBC 3.7.3 的机器上，ReformatCode 动作对 Mapper XML 被禁用，或被 MBC 动作吞掉 / 改派，探针 B 同样拿不到调用。
   - 兜底（spec #1 “Spike Before Implementation”：spike 失败则回退到 MBC formatter 开启）：人工验证确认该失败后，放弃 No-formatter 共存方案，回退为保留 MBC `Plugin formatter`，不进入 MVP。
   - 上线前必须在 MBC 3.7.3 + IDEA 2026.2 的机器上完成第 7 节清单。
2. **误触发非目标文件**：探针 B 对所有文件类型触发。入口必须自己过滤：从事件数据取编辑器与虚拟文件；解析为 Mapper XML（root `<mapper>` 且有 namespace）才动作；非 Mapper XML、Java / Kotlin、无编辑器上下文、Project 视图批量等场景全部 no-op。
3. **重复执行**：实测每次动作探针 B 只触发一次；生产侧仍需：只响应 `ReformatCode` 动作身份；对同一文件设置在飞标志，避免插件自己的写操作再次派发 ReformatCode；幂等性由纯函数 seam 与 golden / 幂等测试保证（spec Testing Decisions）。
4. **显式性判断**：不要在动作层使用 `isFormatterCalledExplicitly()`（实测为 false）；显式性按动作 id / 动作类 + 编辑器上下文判断；保存时、提交前、Project 视图批量不在 MVP 范围（spec Scope and Boundaries）。

## 7. 待人工验证清单（MBC 3.7.3 机器，IDEA Ultimate 2026.2）

- [ ] 安装 MBC 3.7.3，formatter 设为 `No formatter`；对 Mapper XML 按 ReformatCode：探针 B（动作监听）是否被调用、`VirtualFile` 是否为该 Mapper、选区是否可见。
- [ ] 同一环境：探针 A（postFormatProcessor）是否确实 0 次调用（验证“restriction 绕开 post processor”的推理）。
- [ ] MBC 动作 `MybatisReformatCurrentStatement` 抢占 Ctrl+Alt+L 后，本插件监听到的是哪个动作 id / 类；快捷键改绑后是否跟随。
- [ ] 非 Mapper XML、Java 文件触发 ReformatCode 时，本插件入口过滤后是否完全 no-op。
- [ ] 撤销 / 重做、选区格式化、连续两次格式化结果不变（结合后续格式化 ticket 的集成测试在真实 IDE 复验）。

## 8. 证据与代码位置

- 探针与测试：`src/test/kotlin/io/github/shuora/mybatissqlformatter/spike/`
- 原始测试输出：`docs/research/evidence/reformat-entry-spike-test-output.txt`
- 本文件：`docs/research/spike-reformat-entry.md`
- ADR：`docs/adr/0001-coexist-with-mybatiscodehelper.md`（追加 Decision / Consequences，未改动原结论）。
