# SQL 设置与方言跟随：实时快照、解析优先级与受控 WORD 改写

Issue: #15（parent #1，spec “SQL Layer：SQL 设置与方言跟随”）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t15` ｜ 分支：`ticket/15-sql-settings-dialect-follow`

## 背景与约束

- ADR-0004（测试 seam）：纯 formatter 不读 `CodeStyleSettings`、不碰 Project/PSI；设置在边界层拷贝成不可变快照。
- ADR-0006（token 锚定回填）：对齐失败即原样，不写切片；受保护 span（`#{}`/`${}`、CDATA、XML 注释、引号内 OGNL/SQL 字面量、实体引用）逐字符比对。
- ADR-0010 §4/§6：`SqlCodeStyle.dialect` 签名预留但基线不消费；关键字大小写、逗号位置翻转会改普通 WORD token 文本，严格相等会在合法改写时误判失配，回填比较器/规范化器留给 #15。
- notes/06-sql.md：detached 临时 `.sql` 文档没有 `VirtualFile`，挂不上 per-file `SQL Dialects` 映射；方言必须在真实 Mapper 文件上下文解析。
- 平台约束：生产代码编译 Community 平台，**不得 import `com.intellij.database.*`**；Database 类型只允许反射 + 字符串引用；IC 无 SQL 支持时安全回退默认，不抛异常。
- 产品约束：插件**不新增任何设置项、无自有配置文件**；只跟随平台 `Code Style | SQL` 与项目 `SQL Dialects` 的实时值。

## 决策

### 1. 每跑重建快照，不跨次缓存

`CodeStyleSnapshotProvider.snapshots(project, file)` 在每次 ReformatCode 时从项目当前 `CodeStyleSettings` 与 `SQL Dialects` 映射读取实时值，映射成不可变 `SqlCodeStyle` 快照交给纯 formatter；不缓存跨次结果，因此改设置后下一次格式化立即生效（ADR-0002）。`file` 是真实 Mapper 的 `VirtualFile`：per-file 与层级方言映射只能在真实文件上下文解析；接口保留无参重载，既有测试 fake 与 #13 的共享调用点不受影响。

### 2. 快照字段与纯映射层

`SqlCodeStyle` 在 `dialect` 之外新增：

| 快照字段 | 平台来源（反射读取，字符串类名/字段名） | 映射规则 |
|---|---|---|
| `keywordCase: KeywordCase` | `com.intellij.sql.formatter.settings.SqlCodeStyleSettings.KEYWORD_CASE` | `1 → LOWER`，`2 → UPPER`，其余/`null` → `UNCHANGED` |
| `commaPosition: CommaPosition` | `…SqlCodeStyleSettings.SELECT_EL_COMMA`（SELECT 列表逗号位置） | `1 → BEFORE`（逗号前置），`2 → AFTER`（逗号后置），其余/`null` → `UNSPECIFIED` |
| `dialect: String` | `com.intellij.sql.dialects.SqlDialectMappings` 解析出的方言显示名 | 未配置/读不到 → `Generic` |

原始整数 → 枚举/快照的映射由 IDE-free 的 `settings/SqlSettingsSnapshotMapper` 完成；缺失、未知常量值一律落到保守默认，未知平台值不会放松任何排版规则。快照只承载“实际影响 token 文本或空白”的字段；其余 SQL formatter 规则仍由平台 `CodeStyleManager.reformat` 在 detached 文档上实时读取，快照不重复建模。

### 3. 方言解析优先级：per-file → 层级 → 项目缺省 → Generic

`settings/SqlDialectResolver` 是 IDE-free 纯函数，优先级固定为：

1. 显式 per-file 映射（`getDirectlyConfiguredMapping(file)`）；
2. 祖先目录层级映射（`getConfiguredMapping(file)`，per-file 缺失时才落到这一层）；
3. 项目缺省方言（静态 `getConfiguredDefaultSqlDialect()`）；
4. 都未配置/读不到 → `Generic`。

平台映射经窄接口 `SqlDialectMappingSource` 注入：纯 JUnit 用 fake 覆盖四级优先级与空白名降级；生产边界实现 `entry/ProjectSqlDialectMappingSource` 全部反射访问，任一缺失类/签名不符/读不到值都返回 `null`，由解析器逐级落回 `Generic`，不抛异常。

**已知边界（沿用 notes/06）**：本票只把解析出的方言名快照传给 SQL Layer；detached 文档仍继承项目缺省方言，per-file 方言尚未绑定到 detached PSI（PSI 创建后再挂映射会让已解析 PSI 与方言不一致，`FormatterImpl` 报 `Invalid root block PSI element`）。把 per-file 方言真正作用于 detached 排版属于 #16 整文件组合的接入范围。

### 4. 回填受控 WORD 改写：策略显式化，保护不放松

新增 `backfill/BackfillPolicy`：

- `STRICT`：#11 基线，所有锚点 token 文本逐字符相等，重建文本永远取原片段 token 文本；XML 层与任何不接受 formatter 改写 token 文本的调用方继续用它。
- `SQL_WORD_CASE`：SQL Layer 专用。普通 `WORD` token 允许**仅字母大小写不同**（`equals(ignoreCase = true)`）；命中这一窄路径时采用格式化片段的 WORD 文本（合法关键字大小写改写落地到输出）。

不放松的部分（与 `STRICT` 完全一致）：

- 受保护 span：`#{...}` / `${...}` 占位符、CDATA、XML 注释、引号 OGNL/SQL 字面量、实体引用——任何文本差异仍判 `PROTECTED_SPAN_MISMATCH`；
- 标签名、属性名、数字、标点——文本差异仍判 `TOKEN_TEXT_MISMATCH`；
- WORD 字母不同（标识符被改名等）不在大小写容差内，失败安全；
- 数量/种类失配、失败即原样、绝不部分写入的语义不变；二次回填幂等。

拒绝的替代：全局把 WORD 比较改成大小写不敏感且静默丢弃文本——会吞掉标识符改名与占位符/字面量内部改写，破坏 ADR-0006 保护清单。容差被限制在“大小写差异 + 仅 WORD 种类 + 显式策略参数”三个条件同时成立时才成立。

### 5. 无设置页、无自有配置文件

插件不注册 `applicationConfigurable` / `projectConfigurable`，不持久化任何组件状态，`src/main/resources` 下除 `META-INF/plugin.xml` 外没有第二个 XML 配置。该约束由纯 JUnit `NoPluginSettingsPageTest` 断言现有资源：描述符不含 configurable/extensions/component 注册，打包资源只有 plugin.xml。

### 6. 最小接缝改动（与 #13 并行）

- `CodeStyleSnapshotProvider` 新增带 `VirtualFile?` 的重载，默认委托旧签名；
- `ReformatCodeEntryListener` 仅把取快照的一行调用改为传入真实文件；
- `SqlIslandEngine` seam、`MapperXmlFormatter` 三参/四参签名、检测器闸门、非 Mapper 透传行为均未变；
- SQL 层 `formatBody` 改用 `SQL_WORD_CASE` 策略；其余编排、降级路径不变。

## 已验证（IU 2026.2.6 / IC 2026.2.6，JDK 25）

- IC（无 Database Tools）：快照回退 `Generic` / `UNCHANGED` / `UNSPECIFIED`，不抛异常；生产适配器路径 mapper 逐字符原样。
- IU：翻转 `KEYWORD_CASE`（upper/lower）与 `SELECT_EL_COMMA`（后置/前置）后，下一次格式化输出随之变化，且与同一设置样式下直接 Reformat 同一 `.sql` 逐字符一致；快照枚举与原始设置值一致；占位符与字面量逐字符保留；二次格式化逐字符稳定。
- IU：项目缺省方言在 MySQL ↔ PostgreSQL 之间切换后，快照方言名与 detached 排版都跟随；per-file 映射覆盖项目缺省；未配置项目解析为 `Generic`。
- 纯 JUnit：映射表、方言四级优先级、空白名降级、WORD 大小写容差的成功/失败路径、保护 span 不放松、数字/标点/标签名严格、二次回填幂等。

## 未验证 / 留给后续

- per-file 方言绑定到 detached PSI（见 §3 已知边界）：#16。
- 其余 SQL Code Style 规则（换行、对齐、引号标识符大小写等）尚未建模进快照；平台 reformat 实时读取，纯层不感知。
- 入口生产路径上 detached reformat 的命令/事务归属：#16/#27。
- 反射字段名/常量值只在平台 262.13037.15 / IU 2026.2.6 验证过；升级平台后先复核 `KEYWORD_CASE`、`SELECT_EL_COMMA`、`SELECT_KEEP_N_ITEMS_IN_LINE` 与 `SqlDialectMappings` 方法签名。
- 动态语句 island、`<selectKey>`、CDATA 体、占位符专项保护：#17-#26。

## 相关位置

- 生产：`style/SqlCodeStyle.kt`、`settings/SqlSettingsSnapshotMapper.kt`、`settings/SqlDialectResolver.kt`、`entry/ReflectiveSqlSettings.kt`、`entry/ProjectSqlDialectMappingSource.kt`、`entry/CodeStyleSnapshotProvider.kt`、`backfill/BackfillPolicy.kt`、`backfill/TokenAnchoredBackfill.kt`、`sql/SqlDialectDisplayNames.kt`。
- 测试：`settings/SqlSettingsSnapshotMapperTest.kt`、`settings/SqlDialectResolverTest.kt`、`backfill/BackfillWordCasePolicyTest.kt`、`entry/NoPluginSettingsPageTest.kt`、`sql/SqlSettingsDialectPlatformTest.kt`。
- 接入要点：`/home/shuora/.cache/msf-agent/notes/15-sql-settings.md`。
