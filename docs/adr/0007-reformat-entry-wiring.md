# ReformatCode 入口接线：AnActionListener、过滤链、显式调用与“相同则不写”

Issue: #10（parent #1，spec “ReformatCode 入口：仅显式调用”）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t10` ｜ 分支：`ticket/10-reformat-entry`

## 背景与约束

- ADR-0001（spike #4 追加 Decision）：生产入口选 `AnActionListener`，订阅 `AnActionListener.TOPIC`，在动作派发层观察 `ReformatCode`；`PostFormatProcessor` 仅留作未来辅助后处理，不进生产注册。
- ADR-0004：`MapperXmlFormatter.format(text, XmlCodeStyle, SqlCodeStyle)` 是 IDE-free 纯函数；样式在平台边界层从当前 `CodeStyleSettings` 拷贝成不可变快照；入口不把 Project / PSI / `CodeStyleSettings` 传进纯函数。
- ADR-0005（#9）：`MapperXmlDetector.isMapperXml(text)` 纯文本判定；文件类型 / 扩展名只是读取前快筛，内容判定权威。
- spike #8（`docs/research/spike-undo-cancel-perf.md`）：一个 `WriteCommandAction` 包住全部文档事件即合并为 1 个撤销步骤；取消是协作式的，计划阶段只读、逐岛检查点、写命令前再检查；2000 行 XML 层代理路径中位 65 ms，SQL Layer 成本本机未测。
- Coexistence Contract：不注册 `lang.formatter`、不实现 `CustomFormattingModelBuilder`、不碰 `LanguageFormattingRestriction`。
- 入口必须无副作用失败：任何异常记录日志、文档不动，不冒泡到 IDEA 的 ReformatCode 流程。

## 决策

### 1. 入口形态与注册点

> 修订（2026-12-31）：为兼容 IntelliJ IDEA 181–262+，`<applicationListeners>` 注册已由 `<application-components>` + `ApplicationEntryRegistrar` + `ActionListenerProxy` 取代；以下旧描述保留为历史决策，见 ADR-0027 与本文末尾修订。

生产类 `io.github.shuora.mybatissqlformatter.entry.ReformatCodeEntryListener : AnActionListener`，在 `plugin.xml` 的 `<applicationListeners>` 注册：

```xml
<applicationListeners>
    <listener topic="com.intellij.openapi.actionSystem.ex.AnActionListener"
              class="io.github.shuora.mybatissqlformatter.entry.ReformatCodeEntryListener"/>
</applicationListeners>
```

选 application 而非 project：

- `AnActionListener.TOPIC` 是 Application 总线 topic；project listener 挂在 Project 总线，收不到 Application topic 的广播。
- 监听者无状态：Project / 编辑器 / 文件全部从动作事件取；不需要按 Project 建实例或随 Project 释放。
- 一个应用级实例避免每个 Project 重复订阅；事件自带上下文，入口不持有 Project 级服务。

### 2. 过滤链（顺序与理由）

`afterActionPerformed` 内按下列顺序短路，任一前置条件不满足即返回，不做后续工作：

1. **动作身份 + 结果**：`ActionManager.getId(action) == IdeActions.ACTION_EDITOR_REFORMAT`，且 `result.isPerformed`。非 ReformatCode 动作直接返回；被忽略 / 未执行的动作不触发格式化。
2. **编辑器上下文**：事件数据里 Project、`Editor`、`VirtualFile` 三者齐备才继续。MVP 只处理编辑器内触发的 ReformatCode；Project 视图批量、无编辑器上下文（工具窗口等）no-op。
3. **XML 文件类型快筛**：`fileType === XmlFileType.INSTANCE` 或文件名以 `.xml` 结尾。这只是读文本前的快路径；识别仍以 `MapperXmlDetector` 的内容判定为准（ADR-0005）。
4. **Mapper 内容判定**：取 `Document` 原文调用 `MapperXmlDetector.isMapperXml(text)`；false 直接返回，文档不动。
5. **取快照 + 调用纯函数**：每次格式化都从当前 `CodeStyleSettings` 重新拷贝 `XmlCodeStyle` / `SqlCodeStyle`，不跨次缓存；调用 `formatter.format(original, xml, sql)`。
6. **相同则不写**：`formatted == original` 时不写 Document——避免空编辑与无意义撤销点；也不产生命令。
7. **整体替换**：文本不同时，在一个 `WriteCommandAction` 内把整个 Document 替换为 `formatted`。spike #8 §3（1b）实测一个写命令包住全部文档事件即合并为 1 个撤销步骤；#12 精修替换粒度（顶层元素 / SQL Island 级）时必须保持同一命令边界，不退化出 N 个撤销步骤（spike #8 §3 1c、风险 3）。本票不写多个碎片区域。

顺序理由：先廉价且无副作用的身份 / 上下文判断，再读文本与样式；识别否定发生在任何写操作之前；样式快照只对已识别的 Mapper 读取。

### 3. “仅显式调用”靠什么保证

- **动作身份即显式**：入口只响应 `ReformatCode` 动作 id。用户通过菜单 / 快捷键触发的 ReformatCode 走该动作；保存时格式化、提交前格式化、Project 视图批量格式化由格式化管线直接调用（`CodeStyleManager` / formatter 内部路径），不派发 `AnAction`，动作监听层观察不到——因此这些路径天然到不了本入口。
- **不使用 `FormatterUtil.isFormatterCalledExplicitly()`**：spike #4 在动作层实测读到 `false`；该标记属于格式化管线内部，动作派发层看不到，不能用它判断显式性。
- 边界与未验证：本入口区分不了“由另一个复合动作内部委托触发的 ReformatCode”；MBC 动作 `MybatisReformatCurrentStatement` 抢占快捷键后监听到的动作 id / 类，仍属 spike #4 §7 待人工清单（本机无 MBC、无 GUI，未验证）。

### 4. 写命令延迟到下一个 EDT 周期

headless IC 2026.2.6 实测：在 `fireAfterActionPerformed` 期间同步跑写命令会触发事件队列 flush 并派发 AWT 事件，平台禁止该行为（`AWT events are prohibited inside fireAfterActionPerformed`），异常被入口兜底吞掉后文档不变。因此：

- 纯格式化（读文本、取快照、调纯函数）在监听回调内同步完成；
- Document 写入通过 `Application.invokeLater` 延迟到当前动作派发结束后的下一个 EDT 周期，再在 `WriteCommandAction` 内整体替换；
- 延迟写同样包 try/catch：失败只记日志、文档不动。

### 5. 样式快照的边界映射

- XML：`CodeStyleSettingsManager.getInstance(project).currentSettings.getIndentSize(XmlFileType.INSTANCE)` 填入 `XmlCodeStyle.indentSize`；取不到或非法值回落快照默认。
- SQL：本机无 Database 插件，方言解析不链接 `com.intellij.database`；`SqlCodeStyle()` 保持默认 `Generic`，SQL Layer 透传（ADR-0004 §4）。
- 快照字段随后续格式化 ticket 需要扩充；每字段带默认值（ADR-0004 §5）。本票只映射现有字段。

### 6. 失败兜底

过滤链或延迟写中的任何 `Throwable` 被捕获、记 `warn` 日志并吞掉；Document 保持原样，IDEA 自身的 ReformatCode 流程不被本插件破坏。识别否定（非 Mapper）属于零副作用路径，不记错误日志、不产生提示计数（提示去重归 #16）。

### 7. 占位动作收口（issue #39）

早期骨架（issue #2）在 `<actions>` 下注册过一个 Smoke Test 占位动作（id `MybatisSqlFormatter.SmokeTest`），仅用于证明插件装载，不参与格式化管线。issue #39（交付前评审修复）将其从 `plugin.xml` 注销：**描述符不再注册任何自有 action**，注册面只剩 §1 的 `AnActionListener` 监听。这是发布前收口，不改变任何运行时行为——入口仍是同一个监听，格式化命令、快捷键与事件语义不变。

审计测试随之由「断言存在唯一占位动作」改为正向不变量：描述符不含 `<actions>` / `<action>`，不引用 `io.github.shuora.mybatissqlformatter.actions.*` 类；生产源码（actions 包自身除外）不引用 actions 包。`actions/SmokeTestAction.kt` 源文件在本次收口时作为遗留文件保留（文件级删除待用户确认）：它已不被注册、不被平台加载、无生产引用；测试不断言该文件不存在，因此后续删除不会让构建变红。

## 拒绝的替代

- **`PostFormatProcessor` 作为主入口**：ADR-0001 已拒绝；restriction 拒绝格式化时整条被绕开。
- **注册 `lang.formatter` / `CustomFormattingModelBuilder` / `LanguageFormattingRestriction`**：违反 Coexistence Contract。
- **在动作层读 `isFormatterCalledExplicitly()`**：实测 false，语义属于管线内部。
- **缓存样式快照**：ADR-0002 要求改设置后下一次格式化立即生效；快照每次重建。
- **同步写命令**：被平台在 `fireAfterActionPerformed` 内禁止（见 §4）。
- **按文件名 / 扩展名单独判定 Mapper**：ADR-0005 已拒绝；文件类型只是快筛。

## 后果与未验证

- 选区 / Minimal Complete Element 的 TextRange 尚未解析：当前入口把整个 Document 文本交给纯函数；选区扩展与元素级范围归 #13。Issue #10 AC 中“有选区传正确 TextRange、无选区传整文件”在本票以整文件范围落地，选区路径待 #13。
- 撤销：当前整文件 `setText` 在一个写命令内，撤销步数符合 spike #8 1b；元素 / Island 级替换与命令分组由 #12 落地，保持一次格式化一个撤销单位。
- 取消与进度：协作式取消需要计划阶段只读、逐岛检查点、写命令前再检查（spike #8 §4、§7 推荐形状）；本票格式化器仍是透传，未引入进度指示器与检查点，归两层格式化 ticket。`ProcessCanceledException` 与其他异常一样由入口兜底，文档保持原样。
- 性能边界：spike #8 §5 实测 XML 层代理 2000 行中位 65 ms（目标 1 秒内有 ~15 倍余量）；SQL Layer 临时文档 / formatter / 方言成本本机未测，分段阈值待 SQL spike。
- 失败提示去重：归 #16。
- 延迟写与平台 ReformatCode 自身格式化的先后组合：本票格式化器仍是透传，组合顺序留给两层排版 ticket；入口先观察动作、延迟写在平台动作之后。
- MBC 3.7.3 + IDEA 2026.2 真机验证未做（spike #4 §7 清单）；动作被禁用 / 被 MBC 动作吞掉的失败模式未在本机复现。
- `CodeStyleSettingsManager.currentSettings` 在当前平台标 deprecated；功能可用，若后续平台移除再换 provider 路径。
- 生产 `plugin.xml` listener 由容器实例化：headless 测试以相同 TOPIC 手动订阅并注入 fake；真实 IDE 启动后的 listener 装载未在 headless 复核。

## 修订（2026-12-31）：跨 IDE 181–262+ 入口注册

- `plugin.xml` 不再使用 `<applicationListeners>`（181 不支持该标签），改为 `<application-components>` 注册 `ApplicationEntryRegistrar`（实现 `Disposable`）。
- `ReformatCodeEntryListener` 不再实现 `AnActionListener`，只保留普通回调方法 `beforeActionPerformed(action, dataContext, event)` / `afterActionPerformed(action, dataContext, event)`。
- `ActionListenerProxy.wrap` 用 `java.lang.reflect.Proxy` 在运行时实现当前 IDE 的 `AnActionListener`：不链接 181 缺失的 `AnActionResult`，也不 override 2022.1+ 已 deprecated 的接口方法；`afterActionPerformed` 同时分派旧 3 参数 `DataContext` 签名与新 3 参数 `AnActionResult` 签名，并在现代签名上用反射检查 `isPerformed`。
- `ApplicationEntryRegistrar` 在构造时按运行时能力注册：`AnActionListener.TOPIC` 存在时通过应用 `messageBus.connect().subscribe(topic, listener)` 订阅；不存在时反射调用 `ActionManager.addAnActionListener(listener)`；`dispose` 时断开连接或反射移除。
- 过滤链、动作身份、失败兜底和“相同则不写”语义不变。测试与描述符审计改为验证 application component + proxy 注册面，并保留“只有 `ApplicationEntryRegistrar.kt` 可以 `.subscribe(`”的不变量。
- 详见 ADR-0027 与 `docs/research/plugin-verification.md` §15。
