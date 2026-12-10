# Spike：临时 `.sql` 文档的样式与方言保真（issue #6）

> 日期：2026-12-09
> 范围：spec #1 的 “Two-Layer Formatting → SQL Layer” 假设 3——临时 `.sql` 文档能否拿到当前项目 `Code Style | SQL` 与 `SQL Dialects`，并产出与直接格式化 `.sql` 逐字符一致的结果；覆盖 Generic / MySQL / PostgreSQL 三种方言，以及关键字大小写、逗号位置两组样式变化；记录 Database 插件缺失时的降级行为。
> 平台：IntelliJ IDEA Community 2026.2.6（本地 `/home/shuora/.local/ide-ic`，无 Database/SQL 插件）为默认构建与降级验证环境；IntelliJ IDEA Ultimate 2026.2.6（`/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6`，含 `plugins/DatabaseTools`）为 SQL 保真验证环境。JDK 25、Kotlin、IntelliJ Platform Gradle Plugin 2.20.1。
> 关联：`docs/adr/0004-test-seams.md`、spec #1 “Two-Layer Formatting / Spike Before Implementation” 第 3 条、“Known Risks”（SQL formatter 依赖 Ultimate Database 插件，缺失时必须明确降级而不是抛异常）、issue #6 验收标准、`docs/research/spike-temp-xml.md`（XML 侧临时文档做法，本 spike 沿用其线程/事务结论）。

## 1. 结论（TL;DR）

| 验收点 | 结论 | 证据 |
|---|---|---|
| 临时 `.sql` 文档读取项目当前 `Code Style | SQL` | **成立** | 翻转关键字大小写、逗号位置后，临时文档输出立即跟随翻转；与真实 `.sql` 在同一翻转样式下逐字符相等（§4.2） |
| Generic 方言：临时 vs 直接格式化 `.sql` 逐字符一致 | **成立** | `build/reports/spike-temp-sql/generic.txt`，两侧方言名均为 `Generic SQL`，diff 全 `=` |
| MySQL 方言：输出逐字符一致 | **文本一致；方言名不对称（已记录限制）** | `mysql.txt`：真实 fixture 解析为 `Generic SQL`，临时文档为 `MySQL`；同一句 SQL 两侧格式化文本逐字符相等 |
| PostgreSQL 方言：输出逐字符一致 | **文本一致；方言名不对称（已记录限制）** | `postgres.txt`：真实 fixture 解析为 `Generic SQL`，临时文档为 `PostgreSQL`；同一句 SQL 两侧格式化文本逐字符相等 |
| 关键字大小写翻转立即反映 | **成立** | `style-upper-comma-last.txt`（`SELECT ... FROM ... WHERE ... ORDER BY` 大写）与 `style-lower-comma-first.txt`（全小写、逗号前置）两侧一致，且两份输出互不相等 |
| 逗号位置翻转立即反映 | **成立（可见）** | 逗号后置：`SELECT first_name,` 每项一行；逗号前置：`     , last_name` 每行前导逗号；两侧逐字符相等 |
| 无 Database 插件时安全降级、不抛异常 | **成立（IC 实测绿）** | `Result.Unavailable(Reason.SQL_LANGUAGE_MISSING, detail)`；测试在 SQL 缺失时断言原因可判定、`detail` 非空、无异常抛出 |
| 生产代码不链接 `com.intellij.database` | **成立** | 生产对象 `TempSqlDocumentFormatter` 只 import 平台核心（`com.intellij.lang.Language`、`Project`、`PsiFile`、`PsiFileFactory`、`CodeStyleManager`）；Database 类型全部 `Class.forName` + 方法反射，字符串引用 |
| 构建侧自动开关 | **成立** | 仅当解析到的本地平台目录存在 `plugins/DatabaseTools` 时加 `bundledPlugin("com.intellij.database")`；默认 IC 不加；IU 路径不写进 `gradle.properties` |

**一句话 API**：`TempSqlDocumentFormatter.format(project, sql)` 在 **write command action** 内把原始 SQL island 包进 detached 内存 `.sql` PSI 文件，走标准 `CodeStyleManager.reformat` 管线；返回密封结果 `Result.Available(formattedText, languageId, dialectName)` 或 `Result.Unavailable(reason, detail)`，任何失败路径都不抛异常。

## 2. 环境与复现命令

默认平台是本地 IC（`gradle.properties` 的 `platformPath`），克隆即可构建，SQL 支持缺失时走降级路径。

```bash
# IC（默认，无 SQL 插件）：全量测试，降级用例必须绿
cd /home/shuora/.cache/msf-agent/wt/t6
/home/shuora/.cache/msf-agent/bin/gw test

# IU（含 DatabaseTools）：只跑 SQL spike 测试（推荐的 SQL 保真验证命令）
cd /home/shuora/.cache/msf-agent/wt/t6
/home/shuora/.cache/msf-agent/bin/gw test \
  -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 \
  --tests '*TempSqlDocumentFormatterTest'
```

- 测试报告：`build/reports/spike-temp-sql/<id>.txt`（真实侧/临时侧完整文本 + 逐行 diff + 两侧方言名）；JUnit XML：`build/test-results/test/TEST-io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatterTest.xml`。
- 构建/测试由 `flock` 串行化所有 worktree；等待锁正常，不要并行跑 gradle，不要跑 `runIde`（无 GUI）。
- **本机实测结果**：IC 默认 `gw build`（含全量测试）BUILD SUCCESSFUL，合并 integration 后 92 用例 `failures=0 errors=0 skipped=0`；IU 上 SQL spike 5 用例全部通过（Generic / MySQL / PostgreSQL 文本对比、样式翻转、缺失支持降级观察），命令见上。
- **IU 验证范围**：#6 的 IU 验收只要求 SQL spike 测试在带 SQL 支持的平台真实跑通，命令只过滤 `*TempSqlDocumentFormatterTest`。完整 IU `gw test` 不是本 ticket 的验收范围：绕法只经 `MybatisPlatformTestBase` 伴生对象安装；直接继承 `BasePlatformTestCase`、未走该基类的集成测试在 IU 上仍会在 `setUp` 触发同一个 java 插件注册 ERROR（未在合并 integration 后的集成测试上复测）。另在合并前观察到 1 个既有 XML spike fixture 在标签换行上与 IC 不同（§7.3），与本 SQL spike 无关。

## 3. 生产 seam 与线程/事务要求

生产对象：`src/main/kotlin/io/github/shuora/mybatissqlformatter/sql/TempSqlDocumentFormatter.kt`。

```kotlin
object TempSqlDocumentFormatter {
    const val SQL_LANGUAGE_ID: String = "SQL"

    sealed interface Result {
        data class Available(
            val formattedText: String,
            val languageId: String,
            val dialectName: String,
        ) : Result

        data class Unavailable(
            val reason: Reason,
            val detail: String,   // 可判定的人类可读解释（类名 + 异常消息）
        ) : Result
    }

    enum class Reason {
        SQL_LANGUAGE_MISSING,   // Language.findLanguageByID("SQL") 返回 null
        PROJECT_REQUIRED,       // 需要打开的 Project，传入了 null
        PSI_CREATION_FAILED,     // PsiFileFactory 未能产出 SQL PSI
        FORMAT_FAILED,          // CodeStyleManager.reformat 失败
    }

    fun isSqlSupportPresent(): Boolean
    fun format(project: Project?, sql: String): Result
}
```

- **线程/事务（沿用 #5 XML spike 的实测结论）**：调用方必须在 write command action（`WriteCommandAction` 或 `CommandProcessor` 命令，内含 write action）内调用 `format`。`CodeStyleManager.reformat` 打开 PSI 事务；脱离命令会抛 `IncorrectOperationException: Must not change PSI outside command or undo-transparent action`。工具类自身**不获取**命令或写动作，避免嵌套命令与重复撤销组；`ReformatCode` 后处理器 / `ReformatCodeProcessor` 本就运行在这样的命令内。
- **Project 前提**：`project` 必须是打开、存活的项目；detached 文档没有虚拟文件、没有 Document、不落盘；SQL 样式在调用时从项目当前 `CodeStyleSettings` 解析，不跨次缓存。
- **输入前提**：入参是已剥离 Boundary Tag（`<if>`/`<where>`/`<foreach>`/…）、`#{}`/`${}` 占位符与 CDATA 体的纯 SQL island；切分动态语句、保留占位符是上游职责。
- **失败语义**：`format` 不抛异常。SQL 语言缺失、Project 缺失、PSI 创建失败、格式化失败分别落到 `Result.Unavailable` 的四个 `Reason`；调用方保留原始 island 文本，并把 `reason`/`detail` 上报给入口层。方言名读不到时回退 `SqlCodeStyle.DEFAULT_DIALECT`（`"Generic"`），不影响格式化主路径。

## 4. 保真证据

### 4.1 方言对比（同一句原始 SQL）

原始 SQL：

```sql
select id, user_name, email from users where deleted = false order by id desc
```

| 目标方言 | 真实 `.sql` 侧方言 | 临时文档方言 | 格式化文本 | 报告 |
|---|---|---|---|---|
| Generic | `Generic SQL` | `Generic SQL` | 逐字符一致 | `generic.txt` |
| MySQL | `Generic SQL` | `MySQL` | 逐字符一致 | `mysql.txt` |
| PostgreSQL | `Generic SQL` | `PostgreSQL` | 逐字符一致 | `postgres.txt` |

两侧格式化后的文本（三种方言样本下相同）：

```text
select id, user_name, email
from users
where deleted = false
order by id desc
```

逐行 diff 全部为 `=`（无 `-`/`+` 行）。

### 4.2 样式翻转对比（同一句多列 SQL）

原始 SQL：

```sql
select first_name, last_name, email, phone from customers where country = 'CN' order by last_name, first_name
```

| 样式 | 真实 `.sql` 侧 | 临时文档侧 | 报告 |
|---|---|---|---|
| 关键字大写、逗号后置、每列一行 | 与临时侧逐字符一致 | 与真实侧逐字符一致 | `style-upper-comma-last.txt` |
| 关键字小写、逗号前置、每列一行 | 与临时侧逐字符一致 | 与真实侧逐字符一致 | `style-lower-comma-first.txt` |

大写 / 逗号后置输出：

```text
SELECT first_name,
       last_name,
       email,
       phone
FROM customers
WHERE country = 'CN'
ORDER BY last_name, first_name
```

小写 / 逗号前置输出：

```text
select first_name
     , last_name
     , email
     , phone
from customers
where country = 'CN'
order by last_name, first_name
```

两组输出互不相等（`assertNotEquals` 断言通过），证明翻转确实作用于临时文档，而不是复用了上一次排版结果。样式设置经测试侧反射读取项目 `CodeStyleSettings` 的自定义 `SqlCodeStyleSettings`：字段 `KEYWORD_CASE`（`TO_LOWER=1` / `TO_UPPER=2`）、`SELECT_EL_COMMA`（`EL_COMMA_FIRST=1` / `EL_COMMA_LAST=2`）、`SELECT_KEEP_N_ITEMS_IN_LINE`（置 1 强制每列一行以暴露逗号位置）；测试结束后恢复原值。

## 5. 方言解析路径

### 5.1 真实文件的方言解析（平台既有路径）

1. 项目 `SQL Dialects` 映射服务：`com.intellij.sql.dialects.SqlDialectMappings`（`getInstance(project)`），按 `VirtualFile` 维护 per-file 映射（继承链 `PerFileMappingsBase.setMapping(VirtualFile, T)` / `getMapping(VirtualFile)`）。
2. 解析顺序：per-file 显式映射 → 层级映射 → 项目配置的缺省 SQL 方言（`getConfiguredDefaultSqlDialect()` / `setDefaultSqlDialect(...)`）→ `GenericDialect`。
3. PSI 侧读取：`com.intellij.sql.psi.SqlFile#getSqlLanguage()` 返回 `SqlLanguageDialect`，再 `getDatabaseDialect().getDisplayName()` 得到方言显示名。

### 5.2 detached 临时文档的方言

- detached 文档由 `PsiFileFactory.createFileFromText` 创建，**没有 VirtualFile**，因此不存在 per-file 映射键；它只能继承项目配置的缺省方言（未配置时为 Generic）。
- 生产 `TempSqlDocumentFormatter.resolveDialectName` 反射读取产出 PSI 的方言显示名；`Class.forName` 失败、类型不匹配、显示名为空等任何情况都回退 `SqlCodeStyle.DEFAULT_DIALECT`（`"Generic"`），不抛异常。
- **与 seam 的衔接**：纯函数 seam（`MapperXmlFormatter.format(text, xmlStyle, sqlStyle)`）不解析方言；方言在平台边界从真实 Mapper 上下文解析后，作为不可变快照 `SqlCodeStyle.dialect` 传入。临时文档自身只能反映项目缺省方言，不能替代 per-file 方言解析；后续实现 ticket 应在边界层按真实文件/项目上下文确定方言，而不是依赖 detached PSI 反推。

### 5.3 headless fixture 里观察到的方言名不对称（限制，非失败）

IU 测试中，`myFixture.configureByText("compare-<dialect>.sql", ...)` 产生的内存 fixture 文件即使在 `setDefaultSqlDialect` 之后，其 PSI 方言仍解析为 `Generic SQL`；而 detached 临时文档继承了配置缺省，解析为所选方言（`MySQL` / `PostgreSQL`）。测试因此**不断言两侧方言名相等**，只断言格式化文本逐字符相等，并把两侧方言名写进报告。

曾尝试在文件创建后用 `SqlDialectMappings.setMapping(virtualFile, dialect)` 给真实 fixture 显式绑方言：已解析的 PSI 与后绑的方言不一致，`FormatterImpl.format` 报 `Invalid root block PSI element`，真实侧 `reformat` 直接失败。结论：**PSI 创建之后再补 per-file 方言映射在测试侧不可行**；方言必须在文件解析前由上下文确定。该不对称只影响 headless fixture 的方言标签，不影响本 spike 要验证的“临时文档读取项目 SQL 样式并产出与直接格式化一致的文本”。

## 6. 无 Database 插件时的降级行为

| 条件 | 行为 |
|---|---|
| `Language.findLanguageByID("SQL") == null`（IC 默认平台） | `format` 返回 `Unavailable(SQL_LANGUAGE_MISSING, detail)`；`detail` 说明语言查找返回 null、Database Tools and SQL 插件未安装；不创建 PSI、不触碰 formatter |
| `project == null` | `Unavailable(PROJECT_REQUIRED, detail)` |
| `PsiFileFactory` 抛任何 `Throwable` | `Unavailable(PSI_CREATION_FAILED, describe(t))`，`describe` 为 `异常类名: 消息` |
| `CodeStyleManager.reformat` 抛任何 `Throwable` | `Unavailable(FORMAT_FAILED, describe(t))`；不把半成品 PSI 文本回填 |
| 方言类型/显示名反射不可读 | 格式化照常；`dialectName` 回退 `"Generic"` |
| 测试环境无 SQL 支持 | 方言/样式对比用例在 `isSqlSupportPresent() == false` 时直接 `return`（条件跳过，不是失败）；缺失支持行为本身在所有平台都跑并断言 |

IC 实测：SQL 语言缺失时结果为 `Unavailable`，`reason == SQL_LANGUAGE_MISSING`，`detail` 非空，全程无异常。

## 7. 构建侧开关与 IU 测试环境绕法

### 7.1 自动构建开关（`build.gradle.kts`）

- `platformPath` 来自 `-PplatformPath=...`（或 `gradle.properties`）；解析到的本地平台目录存在 `plugins/DatabaseTools` 时，才在 `intellijPlatform { bundledPlugin("com.intellij.database") }`。
- 默认 IC 目录没有该插件目录，不加任何 SQL 插件；`gradle.properties` 不写 IU 路径，保证别人 clone 后默认按 IC 构建。
- 已验证：IC 默认 `gw test` 绿；IU `-PplatformPath=<IU>` 时 SQL 语言可被 `findLanguageByID("SQL")` 找到，SQL 用例真实执行。

### 7.2 IU 上 `BasePlatformTestCase` 的启动 ERROR 绕法（测试侧临时手段，不进生产运行时）

**症状**：IU 2026.2.6 上任何 `BasePlatformTestCase` 在 `setUp` 阶段失败：

```text
TestLoggerAssertionError: com.intellij.internal.UsedIconsListingAction (UsedIconsListing):
group with id "Internal.Java" isn't registered ... [Plugin: com.intellij.java]
```

 bundled Java 插件把内部 `UsedIconsListing` action 注册进内部专用 `Internal.Java` action 组；非内部测试应用里该组未注册，注册路径仍记录一条 PluginException ERROR；测试日志把每条 ERROR 变成测试失败，因此在任何测试体运行前就失败。与本插件代码无关。

**已试过且无效**（前序探针 + 本 spike 复核）：`-Didea.is.internal=true|false`；`-Didea.load.plugins.id=com.intellij.database`（java 插件仍被加载，ERROR 仍被记录）。

**采用的绕法**（`src/test/.../platform/TestPlatformWorkarounds.kt`，仅测试代码）：

- 反射替换测试框架静态私有字段 `LoggedErrorProcessor.ourInstance`：宽容处理器仅对消息与异常文本同时包含 `Internal.Java` 和 `UsedIconsListing` 的错误返回 `Action.NONE`（不记录、不回显 stderr、不 rethrow），其余错误委托默认处理器；
- 反射调用 `TestLoggerKt.getErrorLog().takeLoggedErrors()` 清空已记录错误，避免上一个测试的记录拖垮后续测试；
- 安装在 `MybatisPlatformTestBase` 伴生对象初始化块里，先于 `BasePlatformTestCase.setUp` 创建测试应用、加载插件；安装幂等；反射布局与其他平台版本不符时静默回退默认处理器，不让绕法本身让测试安装失败。

验证：spike 调试期曾在 `/tmp/wa-debug.txt` 记录 `installed readBackSame=true`（替换后读回的处理器身份与宽容实例同一对象）；该临时调试写入在交付前已移除。此绕法是测试脚手架，生产插件运行时不加载、不调用。

### 7.3 本机未覆盖 / 已知限制

- **方言专属排版差异未覆盖**：样本 SQL 不含 MySQL 反引号/标识引用、PostgreSQL 引用标识或方言专属子句；“三种方言格式化文本一致”是与 Generic formatter 输出对比得到的，未验证各方言专属排版规则下的差异。
- **真实 Mapper XML 内嵌 SQL 端到端**不在本 spike 范围；本 spike 只对比 detached `.sql` 与独立 `.sql`。真实 Mapper 上下文里的方言解析、SQL island 切分、token 序列回填留给后续 ticket（见 `notes/06-sql.md` 给 #14/#15/#16 的接口说明）。
- **IU 上 1 个既有 XML spike fixture 标签换行不一致**：`TempXmlFragmentFormatTest` 的 `nested-dynamic-tags`（带 DOCTYPE）在 IU 上真实 Mapper 与临时 `<root>` 在 `<where>`/`<if>` 的换行位置不同；同一 fixture 在 IC 逐字符一致。属 XML Layer 行为、与 SQL Layer 无关；本 spike 未定位它是 IU XML 默认样式差异还是 Database 插件介入所致（未验证）。合并 integration 后未在 IU 复测该 fixture。
- **直接继承 `BasePlatformTestCase` 的测试在 IU 上仍会 setUp 失败**：绕法处理器由 `MybatisPlatformTestBase` 安装；新增平台测试类应继承该基类，而不是直接继承 `BasePlatformTestCase`。
- `SqlCodeStyleSettings` 字段与常量反射只在 262.13037.15 / IU 2026.2.6 上验证过；其他平台版本的字段名/常量值未验证。
- 样式翻转只覆盖关键字大小写与逗号位置两组；子句换行、空格缩进、右距换行等其他 SQL 样式未做翻转对比（spec Test Matrix 的其余项留给后续集成测试）。

## 8. 测试清单

| 测试 | 平台行为 |
|---|---|
| `testMissingSqlSupportReportsDecidableReasonAndDoesNotThrow` | 所有平台运行：SQL 缺失时断言 `Unavailable` + 可判定原因 + 非空 detail + 不抛异常；SQL 存在时断言 `Available.formattedText` 非空 |
| `testGenericDialectMatchesDirectSqlFile` | 无 SQL 支持时条件跳过；IU 上对比 Generic 方言文本与方言名 |
| `testMySqlDialectMatchesDirectSqlFile` | 同上；IU 上对比 MySQL 文本（方言名不对称见 §5.3） |
| `testPostgreSqlDialectMatchesDirectSqlFile` | 同上；IU 上对比 PostgreSQL 文本（方言名不对称见 §5.3） |
| `testKeywordCaseAndCommaPositionAreReflectedInTempDocument` | 无 SQL 支持时跳过；IU 上两组样式翻转的真实/临时对比 + 翻转前后输出互不相等 |

测试源码：`src/test/kotlin/io/github/shuora/mybatissqlformatter/sql/TempSqlDocumentFormatterTest.kt`；方言桥 `SqlDialectBridge` 为纯测试侧反射封装，不进生产代码。
