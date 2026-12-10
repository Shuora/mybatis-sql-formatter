# MBC 3.7.3 共存 E2E 证据（issue #31）

> 日期：2026-12-10 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t31` ｜ 分支：`ticket/31-mbc-coexistence-e2e`
> 环境：headless IntelliJ Ultimate 2026.2.6（`/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6`，build `IU-262.13037.15`），JDK 25，IntelliJ Platform Gradle Plugin；对照组 Community 2026.2.6（`/home/shuora/.local/ide-ic`）。
> 本票档位：**档 A（Gradle 测试运行时里同时装载 MBC 3.7.3 与本插件两个真实插件，跑真实 IU 平台测试）**；但运行时是 headless 平台测试，不是 GUI `runIde`，证明力边界见 §6。

## 1. 版本与插件身份

| 项 | 值 | 来源 |
| --- | --- | --- |
| IDEA Ultimate build | `IU-262.13037.15`（2026.2.6） | `build/reports/mbc-coexistence/runtime.txt`；sandbox `idea.log` |
| MBC plugin id | `com.ccnode.codegenerator.MyBatisCodeHelperPro` | MBC `plugin.xml`；`docs/research/evidence/mbc-coexistence-runtime.txt` |
| MBC version | `3.7.3+2321` | `idea.log` 第 196 行 `MyBatisCodeHelperPro (3.7.3+2321)`；runtime 报告 `version=3.7.3+2321` |
| MBC 主 jar | `lib/instrumented-MyBatisCodeHelper-Pro241-3.7.3+2321.jar` | prepared 插件目录 `lib/` |
| MBC 平台依赖 | `<depends>com.intellij.modules.java</depends>`、`<depends>com.intellij.properties</depends>`；`<idea-version since-build="233" />`（无 until） | MBC `plugin.xml` 第 3、575–576 行 |
| MBC 格式化限制扩展 | `com.ccnode.codegenerator.V.j`（`lang.formatter.restriction`）；`lang.formatter language="MybatisOgnl" implementationClass="com.intellij.lang.a.b.b"` | MBC `plugin.xml` 第 740–741 行；runtime 报告 restriction 行 |
| MBC 动作（注册证据） | 跳转 `MybatisProGoToXml`；生成 `MybatisCodeHelperProgencodeusingalt` | runtime 报告 `navigationAction=true` / `generationAction=true` |
| 本插件 id / version | `io.github.shuora.mybatissqlformatter` / `0.1.0` | `idea.log` 第 197 行 `Loaded custom plugins: Mybatis SQL Formatter (0.1.0)` |

MBC 安装包来自 Marketplace files/9837/1229689（`MyBatisCodeHelper-Pro-3.7.3_2321-2023.3-2026.2obfuscated.zip`，29 MB），本机已解压到 `/home/shuora/.cache/msf-agent/mbc/v373/MyBatisCodeHelper-Pro`；测试不重复联网下载 Marketplace。

## 2. 复现命令

```bash
cd /home/shuora/.cache/msf-agent/wt/t31

# 可选：从原始解压目录生成测试挂载目录（剥离 MBC 捆绑的 Kotlin 1.9 运行库，原因见 §5）
bash scripts/prepare-mbc-test-plugin.sh

# IU 目标集：MBC + 本插件同时装载（默认挂载，条件见 §5）
/home/shuora/.cache/msf-agent/bin/gw cleanTest test --no-build-cache \
  -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 \
  --tests '*Mbc*' --tests '*Golden*' --tests '*Combination*' --tests '*Idempot*'

# IC 全量回归（MBC 依赖 java 模块，IC 不挂载；测试用例对 MBC 缺席优雅降级）
/home/shuora/.cache/msf-agent/bin/gw cleanTest build --no-build-cache
```

Gradle 属性：

| 属性 | 默认 | 作用 |
| --- | --- | --- |
| `-PmbcPluginPath=<dir>` | `/home/shuora/.cache/msf-agent/mbc/v373/attached/MyBatisCodeHelper-Pro` | 覆盖 MBC prepared 目录 |
| `-PattachMbc=false` | `true` | 关闭挂载；挂载条件 = IU（DatabaseTools 在场）且目录存在且未关闭 |

## 3. 验收项逐条对应

| # | 工单验收要求 | 对应测试 / 证据 | 证明力与口径 |
| --- | --- | --- | --- |
| 1 | 真实 IDE E2E 清单完成，附日志/截图 | `entry/MbcCoexistencePlatformTest.testRuntime_loadsBothPlugins_mbcRestrictionAndCompletionRegistered_noMbcError`；证据：`docs/research/evidence/mbc-coexistence-runtime.txt`、`mbc-coexistence-idea-log.txt`、`mbc-coexistence-testcase-results.xml` | **实测（headless 真实 IU 平台测试运行时）**：两个插件都被平台装载；TestLogger 捕获 MBC 归属 ERROR = 0；`idea.log` ERROR 级 0 行、`PluginException` 0 行。**未取得 GUI 截图**：运行时无窗口，不以任何图片冒充截图；日志与格式化前后 diff 为替代证据。 |
| 2 | MBC `No formatter` 下 Ctrl+Alt+L 格式化整个 Mapper XML | `testMapperWhoFileReformat_matchesRealChainAndGolden_secondPassStable`；入口走真实 `ACTION_EDITOR_REFORMAT`（即 Reformat Code，默认快捷键 Ctrl+Alt+L）；证据：`mbc-coexistence-basic.{input,chain,actual}.xml`、`mbc-coexistence-before-after.diff`、golden `src/test/testData/golden/mbc-coexistence-basic/expected.xml`、runtime 报告 | **实测（格式化结果与幂等）**：挂载 MBC 后，真实 ReformatCode 动作产出 == 生产 SQL+XML 链输出 == golden expected，逐字符一致；第二遍 ReformatCode 稳定，`Document.modificationStamp` 不增（复用 #28 `IdempotencyAssert`）。**前提未实测翻转**：MBC `No formatter` 设置在 headless 运行时取不到 state（见 §4）；本插件不经过 MBC 的 formatter 选择链路，见 §4 等价论证。 |
| 3 | MBC 补全、跳转、生成仍然工作 | 同一 runtime 用例断言：MBC `CompletionContributor` 扩展 10 条注册、跳转动作 `MybatisProGoToXml` 注册、生成动作 `MybatisCodeHelperProgencodeusingalt` 注册；清单见 runtime 报告 | **仅注册证据**：扩展点与动作在运行时存在且归属 MBC。MBC Pro 功能（实际补全项、跳转解析、代码生成）受付费授权约束，headless 未激活授权，**其功能性未验证**；这是许可限制，不是本插件与 MBC 的冲突。（#37 按 2026-12-10 范围调整不再实测 Pro 行为，见 §9.6。） |
| 4 | 普通 XML 的格式化行为不变 | `testPlainXml_equalsPlatformBaseline_whenMbcAttached`，4 例（Spring beans、Maven project、logback `<configuration>`、无 namespace 伪 `<mapper>`） | **实测（挂载 MBC 条件下）**：同一文本先在独立临时 PSI 上跑平台 `CodeStyleManager.reformat` 取基线，再经订阅生产入口的 fixture 走真实 ReformatCode；Document 文本与基线逐字符相等。 |
| 5 | 记录 MBC 版本与 IDEA build | runtime 报告头部 `IDEA build: IU-262.13037.15`、`version=3.7.3+2321`；`idea.log` 第 196–197 行 | **实测记录**：版本号来自平台插件管理器装载记录，不是手写。 |

## 4. MBC `No formatter` 前提与等价论证

工单前提是「MBC formatter 设为 `No formatter`」。MBC 3.7.3 changelog（`plugin.xml` 第 120 行）：

> Add a No formatter setting and automatically migrate existing IDEA default formatter selections to it.

测试内做了最佳努力反射探针：按 MBC state 类名（`com.ccnode.codegenerator.myconfigurable.PluginState` / `DefaultState` / `ProjectState`，字段 `useformatter`）在 application / project service 里查找并尝试读取/设置。headless 运行时该 state 不可作为应用或项目服务取到，探针结果如实写入 runtime 报告：

> MBC formatter state not reachable as an application/project service from the headless runtime; left at out-of-box default (see docs/research/mbc-coexistence-e2e.md)

没有伪造「已切换到 No formatter」。等价论证：

- MBC 的 `No formatter` 控制的是 **MBC 自身 XML/OGNL 格式化器是否接管**；本插件不注册 `lang.formatter`、不注册 `LanguageFormattingRestriction`、不注册 `PostFormatProcessor`（ADR-0013 §1 已由 `PluginDescriptorScopeAuditTest` 锁死）。
- 本插件入口是动作派发层的 `AnActionListener`，在标准 ReformatCode 动作 `performed` 之后观察事件；XML/SQL 排版都在临时内存 PSI 上完成，结果以纯字符串整体回填（ADR-0009、ADR-0010）。它不进入 MBC formatter 的 `order` 选择，也不依赖 MBC formatter 开关的取值。
- 实测侧：MBC 的 restriction 扩展 `com.ccnode.codegenerator.V.j` 在运行时存在（runtime 报告 `restriction=true`），但本插件整文件回填仍成功——Mapper XML 在挂载 MBC restriction 的条件下被本插件格式化，结果与 golden 逐字符一致。

未覆盖：MBC 自身 formatter 在 `No formatter` 与其它选项之间的行为差异，本票不观测、不下结论。GUI 真机复核对本节等价论证的补充见 §9.3、§9.4。

## 5. 挂载机制与测试侧处理

- intellij-platform Gradle Plugin 2.20.1 的 `testLocalPlugin(File)` 把 prepared MBC 目录挂进 IU 测试运行时；IC 平台无 `com.intellij.modules.java`，挂载被 `platformHasDatabaseTools` 门控跳过。
- MBC 3.7.3 捆绑 Kotlin 1.9 `kotlin-stdlib` / `kotlin-stdlib-common` / `kotlin-reflect` 与 JetBrains `annotations` jar。在共享 headless 测试类路径上，它们遮蔽平台 Kotlin 2.4 stdlib，触发 `Debug metadata version mismatch. Expected: 1, got 2` 致命协程错误，测试项目初始化协程 Cancelling 后阻塞不再恢复。`scripts/prepare-mbc-test-plugin.sh` 把 MBC 复制到 prepared 目录并剥离这 4 类运行库 jar：33 → 29 jar；**MBC 生产代码与描述符未被修改**，仅测试挂载目录排除其捆绑运行库，由平台 Kotlin 运行时胜出。
- `idea.log` 第 56 行：MBC 的可选依赖 `plugin_databaseNavigator.xml`（Database Navigator）在本测试环境缺席而被排除；这是可选依赖 INFO，不是装载错误。
- 测试运行时里 `PluginManagerCore.getPlugin(MBC id)` 可能返回 `null`（`testLocalPlugin` 把 jar 放到共享测试类路径），因此 MBC 是否装载由运行时证据联合判定：restriction 扩展归属、completion 扩展归属、两个动作注册、`idea.log` 装载记录；归属识别先按包名前缀（`com.ccnode.codegenerator` → MBC id，`io.github.shuora.mybatissqlformatter.` → 本插件 id），再回退 `PluginUtils.getPluginDescriptorOrPlatformByClassName`。

## 6. 构建结果与用例计数

| 腿 | 命令 | 结果 | 计数 |
| --- | --- | --- | --- |
| IC 2026.2.6 全量 | `gw cleanTest build --no-build-cache` | BUILD SUCCESSFUL | tests=355，failures=0，errors=0，skipped=0，56 suites（`evidence/mbc-coexistence-ic-test-results.txt`） |
| IU 2026.2.6 目标集 | `gw cleanTest test --no-build-cache -PplatformPath=…/IU-2026.2.6 --tests '*Mbc*' --tests '*Golden*' --tests '*Combination*' --tests '*Idempot*'` | BUILD SUCCESSFUL | tests=72，failures=0，errors=0，skipped=0，15 suites（`evidence/mbc-coexistence-iu-test-results.txt`） |

IU 目标集含本票新增 `MbcCoexistencePlatformTest` 3 例；其余为既有 Golden / Combination / Idempotency 用例，在挂载 MBC 的运行时复跑保持绿。

日志中的 WARN 说明：

- `idea.log` 存在本插件入口记录的 `ReformatCode entry failed; Document left untouched` WARN，附带 `TestLoggerFactory$TestLoggerAssertionError: AWT events are prohibited inside fireAfterActionPerformed`。这是测试框架禁止动作回调内派发 AWT 事件的诊断，IC 基线全量构建中同样出现（IC 26 条 / IU 17 条，用例集不同故数量不同），不是 MBC 冲突；Document 按失败语义保持原文不变，JUnit `errors=0`，TestLogger 在 MBC 归属下捕获 ERROR = 0。
- 关闭阶段 `AlreadyDisposedException: VFS is disconnected` 来自平台 Spring `SpringProfilesDomListenerService` 的 VFS 断开诊断，堆栈不含 `com.ccnode.codegenerator`；与 MBC 无关。

## 7. 未验证项 / 已知边界

1. **Pro 功能功能性未验证（#37 按 2026-12-10 范围调整跳过）**：补全项内容、Mapper 方法跳转解析、CRUD / 按方法名生成代码、激活授权在 #37 不再验证，不逆向授权机制、不为授权写阻塞证据链；留给用户在已授权环境自测。注册层证据见 §3 行 3，Pro 跳过口径见 §9.6。
2. **GUI 复验部分完成（#37 §9）**：真实 Xvfb 窗口里 ReformatCode 动作到达本插件入口、整文件回填与 golden 逐字符一致；未在 GUI 操作的真机边界：撤销/重做归属、选区格式化、多文件批量 Reformat、Undo 栈归属仍需人工清单复验（沿用 ADR-0013 §4）。
3. **`No formatter` 开关未在 GUI 目视翻转**：见 §9.4；状态文件格式与 restriction 字节码口径已记录，一键脚本预置 `No formatter`；Settings 下拉框截图在 unattended Xvfb 会话未取得，本票不声称 UI 下拉已目视确认。
4. **Marketplace 在线解析未测**：挂载用本机预取的 MBC 3.7.3 本地目录；`plugin("com.ccnode.codegenerator.MyBatisCodeHelperPro:3.7.3+2321")` 在线解析路径未在本票验证。
5. **MBC 自身格式化输出未对照**：本票只验证本插件在 MBC 在场时的结果与不装 MBC 时的 golden 逐字符一致；不评价 MBC 自己的 XML 排版质量。
6. **测试侧运行库剥离仅限测试挂载**：`prepare-mbc-test-plugin.sh` 不改变生产代码、不改变发布插件内容；生产代码未 `import com.intellij.database.*`，未新增设置项或格式化扩展点。

## 8. 证据文件清单（`docs/research/evidence/`）

| 文件 | 内容 |
| --- | --- |
| `mbc-coexistence-runtime.txt` | 运行时报告：IDEA build、两插件装载与版本、restriction/completion/动作证据、TestLogger 错误数、formatter 设置探针结果 |
| `mbc-coexistence-idea-log.txt` | `idea.log` 摘录：两条插件装载记录、可选依赖排除、ERROR/PluginException 计数、关闭阶段诊断归属 |
| `mbc-coexistence-iu-test-results.txt` | IU 目标集各 suite 用例计数（72 / 0 / 0 / 0） |
| `mbc-coexistence-ic-test-results.txt` | IC 全量各 suite 用例计数（355 / 0 / 0 / 0） |
| `mbc-coexistence-testcase-results.xml` | `MbcCoexistencePlatformTest` JUnit XML 原始结果 |
| `mbc-coexistence-basic.input.xml` | Mapper 用例格式化前文本 |
| `mbc-coexistence-basic.chain.xml` | IU 生产 SQL+XML 链真实链路输出（golden 参考来源） |
| `mbc-coexistence-basic.actual.xml` | 挂载 MBC 后真实 ReformatCode 动作产出；与 `expected.xml` 逐字符一致 |
| `mbc-coexistence-before-after.diff` | input → expected 的整文件格式化 diff |

## 9. GUI 真机复核（issue #37，2026-12-10 范围调整后）

> 范围调整：本票只复核「MBC 在场时，本插件整文件 Reformat Code 入口仍被调用、Mapper XML 被整文件回填」；MBC Pro 补全 / 跳转 / 生成与激活**不验证**（见 §9.6）。

### 9.1 环境与启动方式

| 项 | 值 |
| --- | --- |
| 窗口 | Xvfb `:99` 1600x1000x24，无窗口管理器；键鼠注入用 JBR 自带 AWT Robot（`scripts/gui/RobotShot.java`），不依赖 xdotool / xwd / scrot / imagemagick |
| IDE | `IU-262.13037.15`（2026.2.6），安装目录不带 bundled JBR；JBR 25.0.5.1（jbr_jcef `25.0.5.1+1-b508.47-jcef`）从 Gradle 缓存 tarball 解压 |
| 装载插件 | `Mybatis SQL Formatter (0.1.0)` + `MyBatisCodeHelperPro (3.7.3+2321)`（`idea.log` 318 行；摘录见证据 `idea-log-excerpt.txt`） |
| 启动坑 | WSLg 泄漏 `WAYLAND_DISPLAY=wayland-0` 会让 JBR 选 WLToolkit、窗口画到 Wayland，导致 Xvfb 截图全黑；启动环境 `env -u WAYLAND_DISPLAY XDG_SESSION_TYPE=x11`，vmoptions 加 `-Dawt.toolkit.name=XToolkit` |
| 样例工程 | `CoexistenceMapper.xml`（golden `mbc-coexistence-basic/input.xml`）+ 非 Mapper `plain-beans.xml` |

### 9.2 实测步骤与证据

1. 起 Xvfb → 启 IDE → 走完 EUA / Data Sharing / Trust Project（键盘 Space / Tab / Enter；无 WM 下鼠标点击不落地，全程走键盘）。截图 `01-eua-dialog.png`、`02-main-frame.png`。
2. Go to File 打开 `CoexistenceMapper.xml`（`03-goto-file-popup.png`、`04b-editor-opened-before-reformat.png`）。
3. Ctrl+Alt+L 触发 Reformat Code；tooltip `Formatted 26 lines`（`05-editor-after-reformat.png`）。
4. **先 Ctrl+S 再读磁盘**：格式化先落 editor buffer，磁盘 flush 有延迟；未保存前读到的是旧文本，会误判为未格式化。
5. 落盘文件 `after-mapper.xml` 与 golden `expected.xml`、IU 生产链 `mbc-coexistence-basic.chain.xml` 逐字符一致（`after-vs-golden.diff`、`after-vs-chain.diff` 均为空）；`plain-beans.xml` 前后一致。

### 9.3 入口是否被 MBC restriction 拦截：结论

未被拦截。证据链：

- `idea.log` 堆栈：`ActionManagerImpl.fireAfterActionPerformed` → 本插件 `ReformatCodeEntryListener.afterActionPerformed:83` → `handle:99` → `FormatSession` 后台任务 `BackgroundableFormatTaskRunner.runCancellable`；`Last Action: ReformatCode`，`Plugin to blame: Mybatis SQL Formatter version: 0.1.0`（摘录 56–57、92–93、99–103 行）。
- 设计层：MBC restriction `com.ccnode.codegenerator.V.j` 是平台 `lang.formatter.restriction` 扩展，门控的是平台 `CodeStyleManager` 的格式化许可；本插件入口是动作派发层 `AnActionListener`，在动作 `performed` 之后观察事件，不经过 formatter 选择链路，也不注册任何 formatter / restriction / PostFormatProcessor（ADR-0013 §1，`PluginDescriptorScopeAuditTest` 锁死）。
- restriction 字节码口径：`isFormatterAllowed(element)` 在 `!profile.isFormatterDisabled()` 时返回 true；仅当 `useformatter == "No formatter"` 且 topLevelFile 是 MyBatis 文件时返回 false。它影响的是平台格式化器对 Mapper 的许可，不影响上述 listener 入口是否被派发。

### 9.4 `No formatter` 状态口径（实测边界）

- 本次采集会话 MBC 为出厂默认：持久化 `config/options/MyBatisCodeHelper.xml` 只有 `lastNotActivatedNotifyDate`，无 `useformatter` 选项。
- 状态组件 `com.ccnode.codegenerator.l.a`（`PersistentStateComponent<PluginState>`），`Profile.useformatter: String`；预置 `No formatter` 的持久化形式 = `<Profile>` 内 `<option name="useformatter" value="No formatter" />`。一键脚本 `run-mbc-gui-e2e.sh` 按此预置。
- **未取得** Settings 对话框下拉框显示 `No formatter` 的截图：unattended Xvfb 无 WM、键盘导航未在本票走完设置面板；本票不声称 UI 下拉已目视确认。
- §4 的等价论证在 GUI 下得到补充：restriction 扩展在场、listener 入口被真实动作派发到达、整文件回填成功；`No formatter` 翻转本身未在 GUI 观测。

### 9.5 GUI 下发现的两处 SEVERE 异常（本票未修生产代码）

headless 355 用例未暴露，真实 GUI 下 `idea.log` 记录两处归属本插件的 SEVERE：

1. **EDT 上未包 read action 读数据上下文**：`handle:99` 从 `event.getData(CommonDataKeys.VIRTUAL_FILE)` 取文件，`VirtualFileRule` → `PsiManager.findFile` 在 EDT 触发 `ThreadingAssertions.softAssertReadAccess`（摘录 8–57、89–93 行）。`softAssert` 只记录不中断，后台格式化任务仍启动并跑完、落盘结果正确；但按平台线程契约应把入口对 model 的读取包进 read action / WriteIntentReadAction。
2. **indeterminate 指示器上设 fraction**：`IndicatorFormatProgress.update:29` 对 `BackgroundableProcessIndicator` 调 `indicator.fraction = done/total`，指示器未 `setIndeterminate(false)`，抛 `IllegalStateException`（摘录 94–103 行）。异常在 SQL island 进度上报路径上抛出；本次各 island 已在临时 PSI 上完成、XML 回填与 golden 一致，但进度条状态与后续 island 的进度上报可能受影响。

未修的理由与边界：本票档位是复核入口是否被拦，不是修线程 / 进度缺陷；改生产代码需按工单要求说明不变量影响并复跑 IC 全量 355 + IU 目标集。两处缺陷的复现路径、堆栈与建议（入口读取包 read action；指示器先 `setIndeterminate(false)` 或仅在 determinate 时写 fraction）留在本节作为后续票输入。

非致命噪音（不计入上述缺陷）：缺 `platform-daemon-plugin/jetbrainsd_linux_x86_64.tar.gz` 的 DaemonClient SEVERE、缺 `/run/user/1000/jb.station.sock` 的 StationSocketConnectionLoop、fsnotifier 不可执行、文件 watcher 警告、MBC「插件未激活」通知。

### 9.6 Pro 功能：按范围调整跳过

MBC 补全项内容、Mapper 方法跳转解析、CRUD / 按方法名生成代码、激活授权：**本票不验证、不逆向授权机制、不为授权写阻塞证据链**；这些受付费授权约束，留给用户在已授权环境自测。证据 `04b / 05` 截图中的「MyBatisCodeHelperPro 插件未激活」通知与本结论一致。

### 9.7 复现命令与脚本边界

```bash
cd /home/shuora/.cache/msf-agent/wt/t37
bash scripts/gui/run-mbc-gui-e2e.sh
```

脚本幂等：固定 runtime 目录、按 pid 停旧 IDE、覆盖写证据，不删除已提交证据；缺插件 zip 时先 `gw buildPlugin`，缺 MBC prepared 目录时先跑 `prepare-mbc-test-plugin.sh`。脚本内首启对话框键盘序列由 §9.2 手工步骤转写；本次提交的证据来自手工 GUI 会话，脚本的完整无人值守复跑未在本票二次采集。

### 9.8 证据文件

见 `docs/research/evidence/mbc-gui-e2e/README.md` 与 `manifest.txt`。
