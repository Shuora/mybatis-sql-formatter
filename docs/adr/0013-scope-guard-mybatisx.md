# 0013 范围守卫与 MybatisX 共存：注册面审计、单入口、幂等第二次 no-op

Issue: #32（parent #1，spec “Coexistence Contract / Scope and Selection”）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t32` ｜ 分支：`ticket/32-scope-guard`

## 背景与约束

- ADR-0001 / ADR-0007：本插件不注册 `lang.formatter`、`CustomFormattingModelBuilder`、`LanguageFormattingRestriction`、`PostFormatProcessor`；生产入口是订阅 `AnActionListener.TOPIC`、观察标准 ReformatCode 动作的动作层监听。
- #13 / #14 已把 XML / SQL 两层接入 `MapperXmlFormatter`；#15 / #16 正在并行改动。本票改动集中在 `plugin.xml` 注册面审计、入口守卫测试与文档，不改 `MapperXmlFormatter`、`xml/`、`sql/` 内部。
- 本票验收：`plugin.xml` 没有 `lang.formatter`；装好插件后普通 XML 格式化结果与不装插件时逐字符一致；非 Mapper 守卫用例零改写；Mapper XML 只被本插件处理一次；同一文档连续两次 ReformatCode 输出稳定，第二次是 `Unchanged`、不进撤销栈；`plugin.xml` 每个注册项逐条说明为什么不与第三方格式化器竞争。

## 决策

### 1. 注册面最终审计

`plugin.xml` 的注册面由 `PluginDescriptorScopeAuditTest`（纯 JUnit，不依赖平台 fixture）在每次构建上锁死：根元素子节点走 allowlist；描述符文本剥离 XML 注释后不得出现任何格式化扩展点标记；`src/main/kotlin` 源码不得实现或引用格式化器 / restriction / post-processor 类型；生产代码只有入口类引用 `AnActionListener`，且不在生产代码里做消息总线订阅——接线只存在于 `plugin.xml`。

| 注册项 | 位置 | 为什么不与第三方格式化器竞争 | 强制测试 |
| --- | --- | --- | --- |
| `AnActionListener` 监听 `ReformatCode` | `<applicationListeners>` 下唯一一个 `<listener>`，topic `com.intellij.openapi.actionSystem.ex.AnActionListener`，class `ReformatCodeEntryListener` | 这是动作派发层观察点，不是格式化扩展点：不参与 `FormattingModelBuilder` 的 `order` 选择，不实现 `LanguageFormattingRestriction`，也不在格式化模型构建之后改文档。事件在动作 `performed` 之后才被读到；入口再按动作 id `ReformatCode` 过滤，其他动作直接返回。 | `descriptorSubscribesExactlyOneApplicationActionListenerEntry` |
| 自有动作（issue #39 已收口） | issue #2 骨架曾在 `<actions>` 下挂一个 Smoke Test 占位动作；issue #39 起描述符零自有 action，`actions/SmokeTestAction.kt` 仅作为待用户确认删除的遗留文件保留，不被注册、不被加载 | 占位动作本就不参与格式化管线；移除后注册面只剩 `AnActionListener` 监听，运行时行为不变。审计正向断言描述符不含 `<actions>` / `<action>`、不引用 actions 包类 | `descriptorRegistersNoOwnAction` |
| 平台依赖 `<depends>com.intellij.modules.platform</depends>` | 描述符依赖声明 | 不声明 Database 插件依赖；SQL 支持由 SQL 层在运行时反射探测、缺失即降级（ADR-0010）。本插件不为 XML 或 SQL 注册 `lang.formatter`，因此不会和 MybatisX 的 XML formatter 抢同一个语言的唯一 builder。 | `descriptorDeclaresOnlyTheAllowedRegistrationSurface` |
| 显式缺失的注册 | 无 `<extensions>` / `<extensionPoints>`、无 `<service>`、无 `<projectListeners>`、无启动活动、无 keymap、无 `postFormatProcessor`、无 `formatting.injectedOptions`、无 `lang.formatter.restriction` | 格式化管线里能改文档的挂钩（builder、restriction、post-processor、注入选项提供者）一个都不注册；第三方插件的 `order` / restriction 判定 / 格式化后回调链路里不会出现本插件的组件。 | `descriptorDeclaresOnlyTheAllowedRegistrationSurface`、`mainSourcesImplementNoFormatterBuilderRestrictionOrPostProcessor`、`productionCodeHasOneActionListenerEntryAndNoBusSubscriptionInCode` |

审计禁止进入主源码的类型：`CustomFormattingModelBuilder`、`LanguageFormattingRestriction`、`PostFormatProcessor`、`InjectedFormattingOptionsProvider`、`FormattingModelBuilder`、`com.intellij.lang.formatter`。测试探针（`src/test/.../spike`）不在扫描范围内。

### 2. 非 Mapper 守卫收口结论

复核 `ReformatCodeEntryListener` 过滤链：动作身份 + `isPerformed` → Project / Editor / `VirtualFile` 齐备 → XML 文件类型快筛 → `MapperXmlDetector` 内容判定 → 样式快照 + 纯函数 → 相同不写、不同才在延迟写命令里整体替换。

本票复核未发现仍能在非目标文件上触发的路径，因此**没有补生产过滤**：文件类型 / 扩展名只是读取文本前的快路径，内容判定才权威（ADR-0005）；空白、非 XML、malformed XML 都由检测器收敛为 `false`，识别否定路径在任何写操作之前返回。新增守卫如果要读取 PSI 或 VFS，会违反 ADR-0004 纯 seam 边界，本票不引入。

守卫用例由 `NonMapperScopeGuardPlatformTest`（继承 `MybatisPlatformTestBase`）锁定，全部满足：formatter 零调用、Document 逐字符不变：

- 无 namespace、无 mapper DOCTYPE 的伪 `<mapper>`；
- Maven `<project>` 普通 XML；
- `.sql` 文件（XML 快筛先拒绝，检测器不参与）；
- 非 XML 的 `.properties` 文件；
- 事件上下文 `VirtualFile == null`；
- 事件上下文没有 Editor。

普通 XML 与平台直出的逐字符等价由 `PlainXmlPlatformUnchangedTest` 锁定：对同一非 Mapper XML，先用独立的 `CodeStyleManager.reformat` 在临时 PSI 上取“不装本插件”的平台基线；再让订阅了生产入口的 fixture 走真实 ReformatCode 动作；断言最终 Document 文本与基线逐字符相等。覆盖 Spring beans、Maven project、logback `<configuration>`、伪 mapper 无 namespace 四类。

### 3. 与 MybatisX 的分工

- MybatisX 注册 XML `lang.formatter`、`postFormatProcessor` 和自己的格式化动作（见 `docs/research/existing-formatters.md`）；本插件三者都不注册，因此不进入同一个格式化模型 `order` 竞争，也不在格式化完成后再挂钩改文档。
- 单次 ReformatCode 动作只介入一次：Application 总线只有一个 listener 实例；入口只认动作 id；`MapperCoexistencePlatformTest.testOneReformatAction_invokesEntryFormatterExactlyOnce` 订阅真实 `AnActionListener.TOPIC` 后执行一次 ReformatCode，记录 formatter 恰好调用一次。
- 第二次幂等 no-op：生产 formatter 幂等；第二次 spy 返回自身输入，入口 `formatted == original` 判定 `Unchanged`，不开写命令、不产生撤销点。入口 / 会话路径上的第二次 no-op 由 `testSecondPass_entryUnchanged_addsNoEntryUndoPoint` 锁定（该用例去掉真实 XML / SQL 层协作器，排除层内 detached 命令对撤销栈的干扰）；真实 XML host 下第二次 Document 稳定且返回自身输入，由 `testSecondPassWithRealLayer_documentStableAndIdempotent` 锁定。
- 不会来回抖动的原因：本插件不在实时 Mapper PSI 上调用平台 reformat；XML / SQL 排版都在临时内存 PSI 上完成，结果以纯字符串回填（ADR-0009、ADR-0010）；入口写命令基于动作时刻捕获的原始文本，不二次解析 MybatisX / 平台产出的格式化模型；纯函数 seam 的幂等性由 golden 与幂等测试保证。

### 4. 实测与等价论证边界

本机 headless 环境未安装 MybatisX / MyBatisCodeHelperPro，也没有 GUI；共存保证按 `docs/research/scope-guard-evidence.md` 的口径分层：

- **实测**：描述符注册面、主源码扫描、守卫零改写、普通 XML 与平台基线逐字符相等、单次动作单次调用、第二次 Document 稳定且返回自身输入、entry/session 第二次 no-op 不增撤销点。
- **等价论证**：不注册格式化扩展点 ⇒ 不进入 MybatisX / MBC 所在的格式化管线；单动作层入口 ⇒ 不存在本插件自己的第二次挂钩；幂等 seam ⇒ 第二次排版结果收敛到同一文本。
- **未在本机验证**：真机安装 MybatisX / MBC 后的动作派发顺序；MBC `MybatisReformatCurrentStatement` 抢占快捷键后本插件监听到的动作 id / 类；Ultimate Database 插件下的 SQL 方言路径；临时 XML / SQL 命令在真机撤销栈中的归属。这些沿用 spike #4 §7 人工清单。

撤销栈边界（与 #13 / #16 的分工）：真实 XML 层在临时内存 PSI 上开自己的 detached `WriteCommandAction`；该命令不引用 Mapper Document，但 headless `UndoManagerImpl` 仍把它记为项目级命令。入口自身 `Unchanged` 不开写命令的保证，由 `FormatSessionTransactionTest.testUnchangedResult_noUndoPointAndNoDocumentWrite` 和本票 entry no-undo 用例锁定；层内 detached 命令的撤销归属属于 #13 / #16 复核范围，本票不改 `xml/`、`sql/` 内部。

### 5. Issue #31：MBC 3.7.3 真实插件装载共存实测（2026-12-10）

#31 在 headless IU 2026.2.6 测试运行时里通过 `testLocalPlugin` 同时装载 MBC `com.ccnode.codegenerator.MyBatisCodeHelperPro` 3.7.3+2321 与本插件，对 §1 的隔离决策补了一层真实插件证据；**没有引入新的共存规则，也没有放宽 §1 的注册面审计**，因此证据追加在本 ADR 而不是新开 ADR：

- **装载无错误**：`idea.log` 同时记录 `MyBatisCodeHelperPro (3.7.3+2321)` 与 `Mybatis SQL Formatter (0.1.0)`；ERROR 级 0 行、`PluginException` 0 行；TestLogger 捕获的 MBC 归属 ERROR 为 0。
- **restriction 在场但不阻断本插件整文件回填**：MBC 的 `LanguageFormattingRestriction` 实现 `com.ccnode.codegenerator.V.j` 已注册；本插件仍不注册任何 restriction（既有断言保持），Mapper XML 在该 restriction 在场条件下经真实 ReformatCode 动作整文件格式化，产出与不装 MBC 时由 IU 真实链路抽取的 golden `mbc-coexistence-basic/expected.xml` 逐字符一致，第二遍稳定（`IdempotencyAssert`）。
- **普通 XML 在 MBC 在场下仍等于平台基线**：4 类非 Mapper XML（Spring beans、Maven project、logback、无 namespace 伪 mapper）经真实 ReformatCode 后与独立 `CodeStyleManager.reformat` 基线逐字符相等。
- **MBC 扩展/动作注册证据**：10 条 MBC `CompletionContributor`、跳转动作 `MybatisProGoToXml`、生成动作 `MybatisCodeHelperProgencodeusingalt` 在运行时存在；Pro 功能受付费授权约束，其功能性未在 headless 验证（许可限制，非冲突）。
- **`No formatter` 前提**：MBC formatter state 在 headless 运行时不可反射取得，未伪造开关；本插件不进入 MBC formatter 选择链路的隔离论证见 `docs/research/mbc-coexistence-e2e.md` §4。

完整命令、计数（IC 355 / IU 72，均 0 failures / 0 errors / 0 skipped）、日志摘录、前后 diff 与未验证清单见 `docs/research/mbc-coexistence-e2e.md`。

## 拒绝的替代

- **注册 `lang.formatter` 用 `order` 压过 MybatisX**：ADR-0001 已拒绝；一个语言只有一个 builder 生效，再写第三个 formatter 是三方竞争。
- **补注册 `PostFormatProcessor` 做后校正**：ADR-0001 / ADR-0007 已拒绝；restriction 拒绝格式化时整条绕开 post-processor，且该路径与格式化生命周期耦合。生产路径不注册。
- **在飞标志防重入**：本插件的延迟整文档写命令不派发任何动作，spike #4 实测每次动作监听一次；当前不引入跨次状态。若未来选区路径内部触发动作，再在入口层评估。
- **按文件名 / 扩展名判定 Mapper**：ADR-0005 已拒绝；扩展名只是快筛，内容证据才是强判据。

## 后果与未验证

- 改动范围：只新增测试与文档；未改 `MapperXmlFormatter`、`xml/`、`sql/` 内部。
- 未验证项见 §4；真机共存清单仍需在装有 MybatisX / MBC 3.7.3 的 IDEA 2026.2 机器上人工复验。
- 若后续发现层内 detached 命令污染真实 Mapper 的撤销栈，应回到 #13 / #16 调整层内命令边界，不在入口层补命令分组或撤销合并。
