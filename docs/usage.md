# Mybatis SQL Formatter — 使用说明

本文件是根 [`README.md`](../README.md) 的详细版：README 保持 5 分钟可读，完整口径、依据、复现命令和已知边界放在这里。两处重复出现的命令与数字以本文件引用的研究文档为准。

术语见根目录 [`GLOSSARY.md`](../GLOSSARY.md)；设计决策见 [`adr/`](adr/)；证据原始文件见 [`research/evidence/`](research/evidence/)。

> 上一项目（Markdown Enhancer）遗留的调研文件 `docs/README.md`、`docs/USAGE.md` 与本插件无关；它们未纳入 git 跟踪（见 `.gitignore`），本文件与根 README 是本插件的有效使用说明。

---

## 1. 安装与构建细节

### 1.1 安装产物

| 方式 | 命令 | 产物 / 结果 |
| --- | --- | --- |
| 打包插件 | `./gradlew buildPlugin` | `build/distributions/mybatis-sql-formatter-0.6.0.zip`（zip 内仅 `lib/mybatis-sql-formatter-0.6.0.jar`，不捆绑第三方库） |
| 磁盘安装 | IDEA `Settings | Plugins` → 齿轮 ⚙ → **Install Plugin from Disk...** | 选择上述 zip，重启 IDE 生效 |
| 开发预览 | `./gradlew runIde` | 启动装载本插件的临时 IDEA 实例；不影响日常工作 IDE 的配置与插件 |

`verifyPlugin` 验证的是 `build/distributions/` 下的打包产物，不是测试运行时；验证目标 IDE 在 `build.gradle.kts` 的 `pluginVerification.ides` 里固定为本地 IC + IU 2026.2.6，旧版 181/201/211/221 由同一 `verifyPlugin` 依赖的 `verifyPluginLegacy` 额外校验，与测试平台解耦（[plugin-verification.md](research/plugin-verification.md) §2、§15）。

### 1.2 尚未覆盖的发布环节

当前 `0.5.0` 是开发构建：未执行 Marketplace 实际上传、审核与兼容性声明页检查；未执行插件签名（`signPlugin` 不在 `verifyPlugin` 依赖链上）；兼容性验证覆盖 IntelliJ IDEA 181 / 201 / 211 / 221 与 2026.2.6 IC/IU（`sinceBuild=181`，2026.3+ 未测）。来源：[plugin-verification.md](research/plugin-verification.md) §7、§9、§15。

## 2. 触发条件与识别规则

插件入口由 `ApplicationEntryRegistrar` 在应用启动时注册 `ActionListenerProxy`（运行时实现 `AnActionListener`）；`ReformatCodeEntryListener` 在标准 Reformat Code 动作 `performed` 之后观察事件，只在动作派发层读取当前 `Project` / `Editor` / `VirtualFile`，不订阅文档级格式化，也没有第二个监听（[ADR-0007](adr/0007-reformat-entry-wiring.md)、[ADR-0027](adr/0027-ide-version-compatibility.md)、[scope-guard-evidence.md](research/scope-guard-evidence.md) §3）。

文件被判定为 Mapper XML **必须同时**满足（[ADR-0005](adr/0005-mapper-xml-detection.md)，判定逻辑见 `MapperXmlDetector`）：

1. 根元素是 `<mapper>`（XML prolog、注释、处理指令、DOCTYPE 之后的第一个元素）。
2. 至少一条 MyBatis 强证据：
   - mapper DOCTYPE：public id `-//mybatis.org//DTD Mapper 3.0//EN` 或 DTD 名 `mybatis-3-mapper.dtd`（忽略大小写）；MyBatis 配置 DTD `mybatis-3-config.dtd`、generator DTD 不算。
   - 根 `<mapper>` 上非空的 `namespace` 属性。

以下上下文入口完全 no-op，Document 逐字节不变：

- 根不是 `<mapper>`；`<mapper>` 根既无 namespace 也无 mapper DOCTYPE（伪 mapper）；
- 空白文本、非 XML 文本、malformed XML；
- `VirtualFile == null`、无打开的 Editor、无 Project；
- `.sql`、`.properties` 等其它文件类型；
- 文件名不参与判定，只作为边界层快速预过滤。

插件不注册自有 action 或菜单项；早期骨架的 Smoke Test 占位动作已在 issue #39 从描述符注销（遗留源码文件待确认后删除），格式化入口仍是唯一的 Reformat Code 动作监听。

## 3. 排版模型

一次格式化分两层，设置都来自 IDEA 当前 Code Style，插件不维护第二套配置（[ADR-0002](adr/0002-two-layer-formatting.md)、[ADR-0010](adr/0010-sql-layer.md)、[ADR-0011](adr/0011-sql-settings-dialect.md)）：

| 层 | 规则来源 | 处理内容 |
| --- | --- | --- |
| XML Layer | `Settings | Editor | Code Style | XML` | 标签缩进、属性换行、标签间空行 |
| SQL Layer | `Settings | Editor | Code Style | SQL` | SQL token 大小写、换行、对齐、SELECT 列表逗号位置 |

- SQL 方言解析优先级：**per-file mapping → 上级目录 mapping → 项目缺省方言 → `Generic`**；空白名称按未配置处理；取不到配置时回退 `Generic`，不报错。
- 快照在每次格式化的边界层读取；纯格式化 seam 不直接读 Project / Code Style（[ADR-0004](adr/0004-test-seams.md)）。
- **整句平台排版（0.5.0 起主路径）**：一条 Statement Element（`<select>` / `<insert>` / `<update>` / `<delete>` / `<sql>`，含无 join 单表语句）的 body 作为整条语句送进平台 SQL formatter（`Code Style | SQL`），平台决定整句换行与列；插件只把边界标签按平台给哨兵的列焊回去，不再自造 FROM/JOIN 网格，也不用 XML Layer 的标签列。边界标签先替换成唯一块注释哨兵（原文已有同形注释时自动退避命名空间）；`<where>` / `<set>` / `<trim prefix suffix>` / `<foreach open close>` 会临时贡献对应的真实 SQL 子句 token（幽灵片段），平台排完后再删除；`<where>` / `<trim prefixOverrides>` 剥离的前导 `AND` / `OR` / 自定义前缀在排版后原样插回；CDATA / 注释 / `<selectKey>` 等保持不透明，`<selectKey>` 内 SQL 随后用同一整句路径排版（[ADR-0025](adr/0025-statement-level-engine-unit.md) §8）。
- **整句兜底（0.5.0 起，仅失败时）**：SQL 支持不可用 / formatter 不可用、标签哨兵丢失 / 重复 / 乱序、或平台输出与送入文本逐字节相同，则**仅该条语句**退回 0.4.2 自有规则：含 join 的语句套 FROM/JOIN 网格（每层列 = 语句基列 + SQL 缩进宽度 × 括号深度，`from` 与同层 join 同列，`on` 深一级，派生表体深一级、`)` 回落），并让第一条 `from` 之后的顶层 Boundary Tag 跟随该网格（容器类落层列，叶子类跟上一行 SQL 列，子树整体平移；每级宽度读 `Code Style | XML`）。单表语句不走网格。占位符 / 实体 / 前缀覆盖回插失败时保留该语句 XML slice 原样并记失败，不走兜底。
- 守恒项：SQL 占位符 `#{}` / `${}`、OGNL 表达式、标签名、每个属性名与属性值、XML 实体、DOCTYPE 均字节守恒；SQL 词文本由 token-anchored backfill 锚定回原始位置（[ADR-0006](adr/0006-token-anchored-backfill.md)、[ADR-0015](adr/0015-placeholder-preservation.md)）。

## 4. 选区行为

有选区时，格式化单位对齐到 **Minimal Complete Element**：与选区相交的最小完整顶层元素（一个 Statement Element、一个 `resultMap` 等）；选区解析是纯文本的，区域替换在一次整文档写入内完成（[ADR-0017](adr/0017-selection-minimal-complete-element.md)）。

## 5. 支持范围详表

| 范围 | 本版本行为 | 依据 / 测试指向 |
| --- | --- | --- |
| 整文件 Mapper XML 排版 | XML Layer 整文件布局，随后每条 Statement Element 走整句平台排版（失败才按语句兜底） | [ADR-0023](adr/0023-xml-authoritative-layout-and-layer-reversal.md)、[ADR-0025](adr/0025-statement-level-engine-unit.md) §8、`WholeFileCombinationTest` / `WholeFileCombinationPlatformTest` |
| Statement Element（含无 join 单表） | `<select>` / `<insert>` / `<update>` / `<delete>` / `<sql>` 整句送平台 SQL formatter，标签以哨兵焊接；`<selectKey>` 内 SQL 同路径排版 | [ADR-0025](adr/0025-statement-level-engine-unit.md) §8、`WholeStatementPlatformTest`、`SelectOrdQueryDaoExtFixturePlatformTest` |
| 纯 SQL 语句岛 | 无 Boundary Tag 的语句 body 进入整句平台排版，而非逐岛拼接 | [ADR-0010](adr/0010-sql-layer.md)、[ADR-0025](adr/0025-statement-level-engine-unit.md) §8、`PureSqlStatementFormatterTest` / `PureSqlStatementFormatterPlatformTest` |
| `<if>` | 哨兵占位，body 随整句进平台排版；`test` 属性字节原样 | [ADR-0025](adr/0025-statement-level-engine-unit.md) §8、golden `dynamic-if-where-foreach` 等 |
| `<where>` | 幽灵片段贡献 `where` 并剥离首条 `AND` / `OR`，排版后回插；标签按平台给哨兵的列落位 | [ADR-0025](adr/0025-statement-level-engine-unit.md) §8、`PlatformStatementLayoutTest`、golden `dynamic-where-*` |
| `<foreach>` | `open` / `close` 作为幽灵片段进入排版，`separator` 仅属性值；`collection` / `item` / `index` 属性字节原样 | [ADR-0025](adr/0025-statement-level-engine-unit.md) §8、golden `dynamic-foreach-*` |
| `<set>` | 幽灵片段贡献 `set`；body 随整句排版，前导 / 尾随逗号锚定原位；插件不模拟 MyBatis 运行时的逗号剥离 | [ADR-0025](adr/0025-statement-level-engine-unit.md) §8、golden `dynamic-set-*` |
| `<trim>` | `prefix` / `suffix` 作为幽灵片段，`prefixOverrides` 剥离并在排版后回插；所有属性值字节原样 | [ADR-0025](adr/0025-statement-level-engine-unit.md) §8、golden `dynamic-trim-*` |
| `<choose>/<when>/<otherwise>` | 分支标签以哨兵占位、不贡献幽灵片段；`<when>` 的 `test` 属性原样，空 `<otherwise>` 原样保留，不展开也不折叠 | [ADR-0025](adr/0025-statement-level-engine-unit.md) §8、golden `dynamic-choose-*` |
| `<selectKey>` | 外层整句将它作为不透明叶子随句移动，焊回后再用同一整句平台路径排版其内部 SQL；所有属性字节原样 | [ADR-0025](adr/0025-statement-level-engine-unit.md) §8、golden `dynamic-selectkey-*` |
| `<include>` + `<property>` | 通过准入的独占行 `<include>` 在整句平台排版主路径上做「展开 → 排版 → 收回」：`refid` 为同一 Mapper 内字面量 id、唯一 `<sql id>` 且片段为纯 SQL 文本时，片段正文先与整条语句一起送平台，排版后按配对哨兵整段换回原 `<include>` 字节（含成对闭合标签），标签落在展开区首行经语句 Base Column 平移后的列，使 `where` / `group by` / `having` / `order by` / `limit` / `union` 与语句其余顶层子句同列。与 SQL 同行、`${...}` 动态 `refid`、跨命名空间、同名多个 `<sql>`、片段含标签 / 注释 / CDATA / 嵌套 include / `<property>`、展开后出现第二个主语句关键字、以及 0.4.x 兜底路径均保持不透明引用：标签、`<property>` 子元素与所有属性值原样复制 | [ADR-0026](adr/0026-include-expansion-and-collapse.md)、golden `dynamic-include-*` |
| CDATA（闭合） | 整体作为 OpaquePart 原样复制；内部 SQL 不进入 SQL 引擎，内部字节不重排 | [ADR-0016](adr/0016-dynamic-statement-islands.md)、golden `dynamic-cdata-*` |
| 实体 / DOCTYPE 往返 | 双层转义实体、DOCTYPE 声明往返安全 | `EntitiesCdataDoctypeRoundtripTest`、`EntityPreservationTest` / `EntityPreservationPlatformTest` |
| `<sql>` 片段 | 列清单形态可临时包裹成 `SELECT ... FROM dual` 排版；完整 statement 或 WHERE 切片走 fail-safe 原样 | `SqlFragmentWrapTest` / `SqlFragmentWrapPlatformTest`、golden `sql-fragment-column-list`、`sql-fragment-where-fallback` |
| 占位符 | `#{}` / `${}` 经哨兵遮蔽与有序还原；回填是第二道防线 | [ADR-0015](adr/0015-placeholder-preservation.md)、`PlaceholderGuardTest`、golden `placeholders-preserved` |
| 二次格式化 | 两遍输出逐字节稳定；第二遍判定 `Unchanged`，不打开写命令、不增加撤销点 | [ADR-0019](adr/0019-idempotency-release-gate.md)、`Idempotency*Test` |

## 6. Out of Scope 详表

| 项 | 行为 | 原因 / 依据 |
| --- | --- | --- |
| 注解里的 SQL（`@Select` 等 Java Mapper 接口注解） | 不处理 | 插件目标是 Mapper XML；注解 SQL 属于 MybatisX 等其它插件的扩展面（[existing-formatters.md](research/existing-formatters.md) §MybatisX） |
| CDATA 内部的 SQL | 内部字节原样，不排版 | spec Out of Scope；CDATA 作为 OpaquePart 处理（[ADR-0016](adr/0016-dynamic-statement-islands.md)） |
| `<include>` 展开的边界 | 跨命名空间 / 跨文件 `refid`、`<include><property/></include>` 属性替换、嵌套 `<include>` 递归、与 SQL 同行的 include 不展开；0.4.x 兜底路径不展开 | 见 [ADR-0026](adr/0026-include-expansion-and-collapse.md)：第一版只解析同一 Mapper 文本内字面量 id 且片段为纯 SQL 文本的独占行 include |
| `<bind>` | **deferred**：携带 `<bind>` 的整条语句原样保留；同一文件该类降级只提示一次（类别 `DEFERRED_CONTENT`，detail 带标签名与 mapper 行号） | 注册表标记 `DEFERRED`；认领时复用 `<include>` 的 OPAQUE_TAG part 模型，其 OGNL 值绝不能被改写为 SQL（`DynamicTagRegistry` follow-up 注释）；可见性决策见 [ADR-0022](adr/0022-deferred-and-restore-visibility.md) |
| 语句体内 XML 注释 | 整条语句 Rejected，原样保留 | 注释保留是后续票范围（RejectReason `XML_COMMENT`，[ADR-0016](adr/0016-dynamic-statement-islands.md)） |
| 未注册标签 / 嵌套不平衡 / 未闭合 CDATA / 无法保守解析的标记 | 整条语句 Rejected，原样保留 | RejectReason `DEFERRED_TAG` / `MALFORMED`；splitter 永不返回可能被部分应用的切分结果 |
| 批量 / 多文件格式化 | 一次显式 Reformat Code 只处理当前编辑器文件或选区；无目录批量、保存时触发、提交前触发 | 入口只响应显式 Reformat Code 动作（GLOSSARY "Explicit Reformat"；[ADR-0007](adr/0007-reformat-entry-wiring.md)） |
| 无 Database Tools 的 IDE（如 Community） | SQL 岛 Unavailable、原样保留；只做 XML 排版 | SQL 能力靠 `Language.findLanguageByID("SQL")` 探测 + 反射；生产树不 `import com.intellij.database.*`；缺失时返回 `SqlIslandOutcome.Unavailable("SQL_LANGUAGE_MISSING", ...)`（[ADR-0010](adr/0010-sql-layer.md)、[plugin-verification.md](research/plugin-verification.md) §6.1） |
| `<sql>` 片段中的完整 statement / WHERE 切片 | fail-safe 原样 | 包裹为临时 SQL 的条件仅限列清单形态；其余形态解析恢复不可靠，不冒险回填（`SqlFragmentReformer`） |

## 7. 与 MyBatisCodeHelperPro 共存

### 7.1 用户侧设置

适用 MBC 3.7.3+。在 MBC 自己的设置面板中把 formatter 选项设为 **`No formatter`**（设置模型 `Profile.useformatter`；MBC 3.7.3 设置界面只提供 `Plugin formatter` 与 `No formatter` 两项；遗留 `IDEA default formatter` 会被迁移为 `No formatter`，来源：[existing-formatters.md](research/existing-formatters.md) §MyBatisCodeHelperPro 3.7.3）。

> 注意：MBC 的 `No formatter` 并不是「把格式化交给 IDE」——它通过 `LanguageFormattingRestriction` 拒绝 Mapper XML 走标准格式化管线。本插件不依赖该管线：它在动作派发层观察 Reformat Code，排版在临时内存 PSI 上完成后整文件字符串回填，因此 restriction 是否介入不影响本插件的回填路径（等价论证见 [mbc-coexistence-e2e.md](research/mbc-coexistence-e2e.md) §4）。

### 7.2 隔离事实（注册面审计）

本插件的注册面被 `PluginDescriptorScopeAuditTest` 锁死：`plugin.xml` 仅有 `id` / `name` / `vendor` / `description` / `change-notes` / `depends` / `application-components`；唯一 application component 是 `ApplicationEntryRegistrar`，启动时按运行时能力把 `ActionListenerProxy` 订阅到 `AnActionListener` topic 或反射注册到 `ActionManager`，不注册任何自有 action（早期 Smoke Test 占位动作已在 issue #39 从描述符注销）。主源码（actions 遗留包自身除外）不引用 actions 包，也不出现 `CustomFormattingModelBuilder`、`LanguageFormattingRestriction`、`PostFormatProcessor`、`InjectedFormattingOptionsProvider`、`FormattingModelBuilder`、`com.intellij.lang.formatter`（[ADR-0013](adr/0013-scope-guard-mybatisx.md) §1、[scope-guard-evidence.md](research/scope-guard-evidence.md) §3）。

因此 MBC 的补全、跳转、生成扩展与动作不在本插件的竞争面上；本插件不改动这些功能，MBC Pro 授权也不受本插件影响。

### 7.3 证据矩阵（headless IU 2026.2.6 + MBC 3.7.3+2321）

| 验收点 | 证据 | 证明力口径 |
| --- | --- | --- |
| 两插件同时装载、MBC 归属 ERROR = 0 | `MbcCoexistencePlatformTest`、`evidence/mbc-coexistence-runtime.txt`、`mbc-coexistence-idea-log.txt` | 实测（headless 真实 IU 平台测试运行时） |
| `No formatter` 前提下 Reformat Code 格式化整个 Mapper XML，第二遍稳定 | `testMapperWhoFileReformat_matchesRealChainAndGolden_secondPassStable`；input / chain / actual XML 与 `before-after.diff` | 实测（格式化结果与幂等）；**前提开关未在 headless 翻转**，见 §7.4 |
| MBC 补全、跳转、生成仍然注册 | runtime 报告：completion 扩展 10 条、跳转动作 `MybatisProGoToXml`、生成动作 `MybatisCodeHelperProgencodeusingalt` | 仅注册证据；Pro 功能性受付费授权约束，headless 未激活 |
| 普通 XML 格式化结果不变 | `testPlainXml_equalsPlatformBaseline_whenMbcAttached`（Spring beans、Maven project、logback、伪 mapper 4 例） | 实测：Document 与平台 `CodeStyleManager.reformat` 基线逐字符相等 |

完整复现命令见 §11；原始证据清单见 [mbc-coexistence-e2e.md](research/mbc-coexistence-e2e.md) §8。

### 7.4 已知边界（未在本仓库验证）

1. **Pro 功能功能性未验证**：补全项内容、Mapper 方法跳转解析、CRUD / 按方法名生成代码需付费授权激活；headless 未激活。本仓库只证明 MBC 扩展与动作仍注册、未与本插件在装载 / 扩展点层面冲突。
2. **无 GUI 手动复验与截图**：未跑 `runIde` 的人工点击；格式化链路由平台测试 fixture 走真实 Reformat Code 动作入口替代。真机动作派发顺序、选区行为、撤销 / 重做归属仍需人工清单复验。
3. **`No formatter` 开关未实际翻转**：headless 运行时取不到 MBC state；等价论证基于本插件不进入 MBC formatter 选择链路的隔离设计，加上 restriction 在场下整文件回填成功的实测。
4. **Marketplace 在线解析未测**：挂载用本机预取的 MBC 3.7.3 本地目录；在线 `plugin("com.ccnode.codegenerator.MyBatisCodeHelperPro:3.7.3+2321")` 解析路径未验证。
5. **MBC 自身格式化输出未对照**：本仓库只验证本插件在 MBC 在场时的结果与不装 MBC 时的 golden 逐字符一致；不评价 MBC 自己的 XML 排版质量。
6. **测试侧运行库剥离仅限测试挂载**：`scripts/prepare-mbc-test-plugin.sh` 只剥离 MBC 捆绑的 Kotlin 1.9 / annotations jar 以避免 headless 类路径遮蔽；MBC 生产代码、描述符与发布插件内容均未被修改。

## 8. Keymap 与动作口径

- 插件没有自有 action 快捷键、没有 `use-shortcut-of`、没有 Keymap 扩展点；触发键位 = `Settings | Keymap` 中 **Reformat Code** 的绑定。平台默认 Ctrl+Alt+L（Windows/Linux；macOS 为 Keymap 默认对应组合）；用户改绑 Reformat Code，插件自动跟随。
- 只响应显式 Reformat Code（快捷键或 Code 菜单）；保存时格式化、提交前格式化不经过本插件入口。
- 一次 Reformat Code 动作内，入口 formatter 恰好调用一次；生产代码仅 `ApplicationEntryRegistrar.kt` 可以 `.subscribe(`（`MapperCoexistencePlatformTest`、`PluginDescriptorScopeAuditTest`）。

## 9. 排查清单（完整版）

### 9.1 触发后完全没有反应

| # | 现象 / 判据 | 处理 | 依据 |
| --- | --- | --- | --- |
| 1 | 文件不满足 Mapper XML 双判据（§2） | 补全 mapper DOCTYPE 或非空 `namespace`；确认根元素是 `<mapper>` | [ADR-0005](adr/0005-mapper-xml-detection.md) |
| 2 | 文件只读、不在项目视图、无打开 Editor、`VirtualFile == null` | 解除只读；把文件纳入项目视图；在编辑器中打开后再触发 | `NonMapperScopeGuardPlatformTest` |
| 3 | 期待 SQL 变化但 IDE 无 Database Tools（Community） | SQL 岛原样是预期降级；XML 层仍排版；SQL 排版需 Ultimate 并启用 Database Tools and SQL 插件（2026.2 及旧版 Community 均无该插件） | [plugin-verification.md](research/plugin-verification.md) §6.2、§15.3 |
| 4 | MBC formatter 仍为 `Plugin formatter`，或其它 XML formatter 介入 | 按 §7.1 把 MBC formatter 设为 `No formatter`；普通非 Mapper XML 不受本插件影响 | [scope-guard-evidence.md](research/scope-guard-evidence.md) §2 |
| 5 | 第二遍 Reformat Code 无改动 | 幂等预期：`Unchanged` 不产生文档修改、不增加撤销点 | [ADR-0019](adr/0019-idempotency-release-gate.md) |
| 6 | 怀疑插件未装载 | 插件不注册自有动作或菜单项；注册面由 `PluginDescriptorScopeAuditTest` 正向断言：描述符不含 `<actions>` / `<action>`、不引用 `...actions.*` 类（issue #39） | `plugin.xml`、`PluginDescriptorScopeAuditTest` |

### 9.2 文件被排版了，但 SQL 没动

| # | 原因 | 行为与判据 | 依据 |
| --- | --- | --- | --- |
| 1 | SQL 语言 / Database Tools 缺失，或需要打开的 Project 但缺失 | SQL 岛 Unavailable、原样保留；环境降级，不是解析错误；通知类别 `SQL_UNAVAILABLE` | [ADR-0010](adr/0010-sql-layer.md)、`FailureCategory.SQL_UNAVAILABLE` |
| 2 | 方言未配置 | 解析链落空后回退 `Generic`；不报错、不中断 | `SqlDialectResolver`、[ADR-0011](adr/0011-sql-settings-dialect.md) |
| 3 | 语句携带 deferred 形态（`<bind>`、未注册标签） | 整条语句原样保留；通知类别 `DEFERRED_CONTENT`，detail 带标签名与 1-based mapper 行号；同文件同类只提示一次。XML 注释、嵌套不平衡等其它 Rejected 形态本票仍静默，见 §6 | §6 表、`RejectReason`、[ADR-0022](adr/0022-deferred-and-restore-visibility.md) |
| 4 | 岛解析或回填失败 | 原始区域乃至整个 Document 保持原样，绝不半写入；通知条给类别 + 一行 `throwable class: message`（无堆栈）；同文件同类别只提示一次 | [ADR-0014](adr/0014-failure-reporting.md)、[ADR-0006](adr/0006-token-anchored-backfill.md) |

### 9.3 失败类别全表

通知标题为 *MyBatis SQL Formatter*，WARNING 级别；去重键为 `(fileKey, category)`。

| 类别 | 通知一句原文（平台通知内容） | 语义 |
| --- | --- | --- |
| `SQL_UNAVAILABLE` | SQL formatting is unavailable in this IDE; the SQL island was left unchanged. | SQL 语言 / Database Tools 插件缺失，或缺打开的 Project；环境降级，SQL 岛逐字节保留 |
| `SQL_PARSE_FAILED` | The SQL island could not be reformatted; it was left unchanged. | 平台 SQL formatter 无法解析或重排该岛（PSI 创建、`CodeStyleManager.reformat` 或 detached 写命令失败）；岛原样保留 |
| `BACKFILL_MISMATCH` | The formatted fragment could not be anchored back onto the original; the original was kept. | SQL 层或 XML 层 token 数量 / 种类 / 文本 / 保护区不匹配；原始区域与整个 Document 保留，不应用格式化片段的任何切片 |
| `XML_FRAGMENT_FAILED` | The mapper XML fragment could not be formatted; the original was kept. | detached XML 片段宿主抛异常或未返回片段；原始 mapper 区域保留 |
| `MALFORMED_DOCUMENT` | The mapper XML did not expose a valid formatting region; the original was kept. | 识别为 Mapper 的文档暴露不出可锚定的 `<mapper> ... </mapper>` 区域（开标签 malformed、缺闭标签等）；原始文档保留 |
| `DEFERRED_CONTENT` | The statement contains unsupported deferred dynamic content (e.g. `<bind>`); it was left unchanged. | 语句携带 deferred / 未注册动态标签（当前为 `<bind>`），整条跳过 SQL 排版、逐字节保留；detail 带标签名与 1-based mapper 行号；不是解析或锚定故障 |
| `INTERNAL_ERROR` | The formatter hit an unexpected internal error; the document was left untouched. | `FormatSession` 安全网捕获的 typed 层失败之外的意外 throwable；Document 原样；已知层降级不使用该类别 |

### 9.4 格式与期望不同

| # | 原因 | 处理 |
| --- | --- | --- |
| 1 | 排版结果跟随 IDEA Code Style：XML 看 `Code Style | XML`，SQL 看 `Code Style | SQL`（关键字大小写、逗号位置、方言） | 在对应 Code Style 页调整；插件不提供第二套设置页或配置文件 |
| 2 | `<include>` 不展开、CDATA 内部不动、占位符 / OGNL / 属性值字节守恒 | 属 Out of Scope 或守恒保证，见 §5、§6 |
| 3 | `<sql>` 片段是完整 statement 或 WHERE 切片 | fail-safe 原样；只有列清单形态会被包裹排版 |

### 9.5 撤销与性能口径

- **撤销粒度**：一次 Reformat Code = 一个撤销步骤；整文档在一个 `WriteCommandAction` 内一次写入。失败 / 取消时文档逐字节不变，没有部分写入（[ADR-0008](adr/0008-format-transaction.md)、`FormatSessionTransactionTest`）。
- **headless 撤销栈细节**：detached 层命令在 headless `UndoManagerImpl` 中仍记为项目级命令，撤销栈深度多 1（#27 / [ADR-0017](adr/0017-selection-minimal-complete-element.md) §5）；用户可见口径仍是一次动作一次撤销。真机撤销 / 重做归属未在 GUI 复验（§7.4 第 2 条）。
- **性能数字**：只来自独立测试类 `FormatPerformanceBenchmarkTest`；口径为计划阶段墙钟（detached PSI 排版 + 回填），不含真实 Document 写命令；3 次预热 + 7 次重复。当前口径（合并 integration #17/#18/#27 后）：

| 平台 | 规模标签 | 实际行数 | 元素 / 顶层语句 | 中位 ms | P95 / 最坏 ms | 幂等 |
| --- | --- | --- | --- | --- | --- | --- |
| Community（`sqlSupport=false`） | 10 | 16 | 1 / 1 | 10 | 16 | 是 |
| Community | 200 | 145 | 30 / 24 | 26 | 33 | 是 |
| Community | 2000 | 1986 | 430 / 356 | 116 | 194 | 是 |
| Ultimate（`sqlSupport=true`） | 10 | 16 | 1 / 1 | 24 | 42 | 是 |
| Ultimate | 200 | 145 | 30 / 24 | 239 | 279 | 是 |
| Ultimate | 2000 | 1986 | 430 / 356 | 2831 | 3133 | 是 |

断言只锁 5 秒硬上限；1 秒是产品软目标，不是脆性断言，也不是对外 SLA。环境：WSL2 Ubuntu、JDK 25、headless 2026.2.6；真实 GUI、更大 fixture、超长单行 SQL、复杂嵌套动态标签、CRLF 行尾、翻转方言 / Code Style、长稳 JIT 后的稳态耗时均未在基准覆盖（[progress-cancel-perf.md](research/progress-cancel-perf.md) §5）。

## 10. 输入 → 输出示例与证据索引

本仓库不提供真机 GUI 截图；格式化前后对比以代码文本与 unified diff 为准：

- MBC 共存基础用例：`evidence/mbc-coexistence-basic.input.xml`（前）、`mbc-coexistence-basic.chain.xml`（生产 SQL+XML 链输出）、`mbc-coexistence-basic.actual.xml`（挂载 MBC 后真实 ReformatCode 产出）、`mbc-coexistence-before-after.diff`；golden 在 `src/test/testData/golden/mbc-coexistence-basic/expected.xml`。
- 各动态标签、CDATA、include、占位符、实体与 `<sql>` 片段的前后文本：`src/test/testData/golden/` 下同名 `input.xml` / `expected.xml`。
- 性能观测行：`build/test-results/test/` 中按 `MSF-PERF-BENCH`、`MSF-PERF-CANCEL`、`MSF-PERF-CANCEL-LATENCY` 检索；原始记录在 `evidence/progress-cancel-perf-*-post17.txt`。

## 11. 开发者复现命令

```bash
# IC 全量回归（默认 platformPath=/home/shuora/.local/ide-ic，无 Database Tools）
./gradlew build

# 只跑测试（IC 平台）
./gradlew test

# IU 目标集：DatabaseTools + MBC 3.7.3 测试挂载
./gradlew cleanTest test --no-build-cache \
  -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 \
  --tests '*Golden*' --tests '*Combination*' --tests '*Idempot*' --tests '*Mbc*'

# 插件兼容性验证（校验 build/distributions 下的 zip；旧版 181/201/211/221 + 本地 IC/IU 2026.2.6）
./gradlew verifyPlugin --stacktrace

# 打包插件 zip
./gradlew buildPlugin
```

Gradle 属性（MBC 测试挂载，仅测试运行时生效）：

| 属性 | 默认 | 作用 |
| --- | --- | --- |
| `-PmbcPluginPath=<dir>` | `/home/shuora/.cache/msf-agent/mbc/v373/attached/MyBatisCodeHelper-Pro` | 覆盖 MBC prepared 目录 |
| `-PattachMbc=false` | `true` | 关闭 MBC 挂载；挂载条件 = IU（DatabaseTools 在场）且目录存在且未关闭 |

产物与报告路径：

- 插件 zip：`build/distributions/mybatis-sql-formatter-0.6.0.zip`
- Verifier 报告：`build/reports/pluginVerifier/<IC|IU>-262.13037.15/report.html` 及 `plugins/io.github.shuora.mybatissqlformatter/0.6.0/*.txt`；旧版由 `verifyPluginLegacy` 输出 181/201/211/221 的 `Compatible` verdict
- 测试结果：`build/test-results/test/*.xml`

测试平台约束：平台测试必须继承 `src/test/kotlin/.../platform/MybatisPlatformTestBase.kt`，不要直接继承 `BasePlatformTestCase`（IU 上会被 java 插件的 `Internal.Java` 启动 ERROR 弄挂）。

## 12. 文档与证据索引

| 主题 | 入口 |
| --- | --- |
| 插件验证与兼容性矩阵、API 条目处置、降级证明 | [research/plugin-verification.md](research/plugin-verification.md) |
| MBC 3.7.3 共存 E2E 证据、挂载机制、未验证项 | [research/mbc-coexistence-e2e.md](research/mbc-coexistence-e2e.md) |
| 进度细化、取消语义、大文件性能实测 | [research/progress-cancel-perf.md](research/progress-cancel-perf.md) |
| 范围守卫与 MybatisX 共存证据 | [research/scope-guard-evidence.md](research/scope-guard-evidence.md) |
| 既有 formatter 与扩展点事实 | [research/existing-formatters.md](research/existing-formatters.md) |
| 架构决策 | [adr/](adr/) |
| 术语 | [GLOSSARY.md](../GLOSSARY.md) |
