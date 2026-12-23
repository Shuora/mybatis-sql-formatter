# Mybatis SQL Formatter

一个零配置的 IntelliJ Platform 插件：对 MyBatis Mapper XML 整文件套用 IDEA 自己的 XML 与 SQL Code Style。插件挂在标准 **Reformat Code** 动作上，不注册自有 formatter、不绑定自有快捷键、没有设置页，也不引入第二套排版配置。

| 项 | 值 |
| --- | --- |
| Plugin id | `io.github.shuora.mybatissqlformatter` |
| Version | `0.5.0`（已签名候选包，尚未上架 Marketplace） |
| 兼容 IDE | IntelliJ IDEA 2026.2+（`since-build=262`） |
| Vendor | Shuora（`zhuang.shuo@qq.com`） |
| License | [Apache License 2.0](LICENSE) |
| 详细使用说明 | [`docs/usage.md`](docs/usage.md) |

---

## 1. 前置条件

- **IDEA 2026.2 或更新**（build 262+）。
- **SQL 排版需要 Database Tools and SQL 插件**：IDEA Ultimate 2026.2+ 自带；**Community 版没有该插件**，插件仍可安装，但 SQL 岛保持原样、只做 XML 层排版——这是预期内的降级行为，不是故障（证据见 [`docs/research/plugin-verification.md`](docs/research/plugin-verification.md) §6）。
- 插件不读取数据库、不连接数据源；SQL 方言只影响排版规则（关键字大小写、逗号位置等）。

## 2. 安装

### 方式 A：从源码打包后 Install Plugin from Disk

```bash
./gradlew buildPlugin
```

产物固定为：

```
build/distributions/mybatis-sql-formatter-0.5.0.zip
```

在 IDEA 中打开 `Settings | Plugins`，点击齿轮 ⚙ → **Install Plugin from Disk...**，选择该 zip，按提示重启 IDE。

### 方式 B：源码运行（开发者预览）

```bash
./gradlew runIde
```

启动一个装载了本插件的临时 IDEA 实例，供手动复验；实例与日常工作 IDE 隔离。

> 当前 `0.5.0` 是已签名的上架候选构建：本地已生成并验证签名包，尚未执行 Marketplace 上传与审核（见 [`docs/marketplace/README.md`](docs/marketplace/README.md)）。

## 3. 快速开始（约 10 分钟跑通一次格式化）

1. 按上节安装插件并重启；打开一个真实 Mapper XML（根元素 `<mapper>` 带 `namespace` 或 mapper DOCTYPE，识别规则见 [ADR-0005](docs/adr/0005-mapper-xml-detection.md)）。
2. **可选**：若同时安装了 MyBatisCodeHelperPro（MBC），先按 [§4](#4-与-mybatiscodehelperpro-mbc-共存) 把它的 formatter 设为 `No formatter`。
3. 触发 **Code | Reformat Code**（键位来自 Keymap，默认 Ctrl+Alt+L；见 [§5](#5-快捷键继承-keymap不硬编码)）。

下面是**代码文本对比，不是真机截图**——本仓库文档没有真实 GUI 截图，用输入 → 输出代码块代替：

输入：

```xml
<mapper namespace="com.example.UserMapper">
<select id="selectByAge" resultType="User">
SELECT id, user_name, age FROM user
WHERE age &gt; #{minAge}
<if test="name != null">AND user_name LIKE #{name}</if>
ORDER BY id DESC
</select>
</mapper>
```

输出（结构示意；关键字大小写、逗号位置等具体结果以你的 Code Style 与方言为准）：

```xml
<mapper namespace="com.example.UserMapper">
    <select id="selectByAge" resultType="User">
        SELECT id,
               user_name,
               age
        FROM user
        WHERE age &gt; #{minAge}
        <if test="name != null">
            AND user_name LIKE #{name}
        </if>
        ORDER BY id DESC
    </select>
</mapper>
```

## 4. 与 MyBatisCodeHelperPro (MBC) 共存

适用 MBC **3.7.3+**。

1. 在 MBC 自己的设置面板里，把 formatter 选项从 `Plugin formatter` 改为 **`No formatter`**（3.7.3 起提供该选项；遗留的 `IDEA default formatter` 值会被自动迁移为 `No formatter`）。
2. 这样设置是为了避免 MBC 自己的 XML formatter 接管 Mapper XML 的格式化管线。

隔离事实（本插件侧）：

- 本插件**不注册** `lang.formatter`、`LanguageFormattingRestriction`、`PostFormatProcessor`，也没有自有配置文件；它在动作派发层观察标准 Reformat Code，排版在临时内存 PSI 上完成，再以纯字符串整体回填，不进入 MBC formatter 的 `order` 选择链路（[ADR-0013](docs/adr/0013-scope-guard-mybatisx.md)、[ADR-0007](docs/adr/0007-reformat-entry-wiring.md)）。
- 本插件不改动 MBC 的补全、跳转、生成；**MBC Pro 的授权功能不受本插件影响**。

共存证据与已知边界：[`docs/research/mbc-coexistence-e2e.md`](docs/research/mbc-coexistence-e2e.md)（headless IU 2026.2.6 + MBC 3.7.3+2321，两插件同时装载；真实 Reformat Code 产出与 golden 逐字符一致、第二遍稳定）。已知边界：headless 运行时未实际翻转 `No formatter` 开关；MBC Pro 功能（补全项内容、跳转解析、代码生成）需付费授权，headless 未激活，其功能性未在本仓库验证；无真机 GUI 复验。完整清单见 [`docs/usage.md`](docs/usage.md) §7。

## 5. 快捷键：继承 Keymap，不硬编码

- 插件只观察 IDEA 标准 Reformat Code 动作（`ACTION_EDITOR_REFORMAT`），**没有注册自己的 action、快捷键或 Keymap 绑定**。
- 因此触发键位完全跟随 `Settings | Keymap` 中 Reformat Code 的绑定：默认 Ctrl+Alt+L（Windows/Linux；macOS 为 Keymap 中 Reformat Code 的默认绑定）。你在 Keymap 里改绑 Reformat Code，本插件自动跟随；插件内部不存在写死的 Ctrl+Alt+L。
- 只响应**显式** Reformat Code（快捷键或 Code 菜单）；不挂钩保存时格式化、提交前格式化。

## 6. 支持范围与 Out of Scope

### 本版本支持

| 范围 | 行为 |
| --- | --- |
| 整文件 Mapper XML 排版 | XML Layer 按 `Code Style | XML`：标签缩进、属性换行、标签间空行 |
| 纯 SQL 语句岛 | SQL Layer 按 `Code Style | SQL`：关键字大小写、换行、对齐、逗号位置 |
| 动态标签 | `<if>` `<where>` `<set>` `<trim>` `<foreach>`（`collection`/`item`/`index`/`separator` 等属性字节原样）、`<choose>/<when>/<otherwise>`、`<selectKey>` |
| `<include>` + `<property>` | 作为不透明引用原样保留；**不解析、不内联**被引用的 `<sql>` 片段或其它 Mapper 文件 |
| CDATA | 闭合 CDATA 节整体原样复制，内部 SQL 不进入 SQL 引擎 |
| 实体 / DOCTYPE / OGNL / 属性值 | 往返安全，字节守恒 |
| `<sql>` 片段 | 列清单类可包裹成 `SELECT ... FROM dual` 排版；完整 statement 或 WHERE 切片走 fail-safe 原样 |
| 选区 | 格式化单位对齐到 Minimal Complete Element |

### Out of Scope（本版本不做或降级）

- **注解里的 SQL**（Java Mapper 接口的 `@Select` 等）：插件只处理 Mapper XML。
- **CDATA 内部的 SQL**：spec 即 Out of Scope，内部字节原样。
- **`<include>` 展开**：被引用的 `<sql>` 片段 / Mapper 文件不会被读取或内联。
- **`<bind>`**：deferred 标签；携带它的整条语句原样保留。
- **语句体内 XML 注释、未注册标签、嵌套不平衡、未闭合 CDATA**：整条语句被 Rejected，原样保留，不做部分写入。
- **批量 / 多文件格式化**：一次显式 Reformat Code 只处理当前编辑器文件或选区；没有目录批量、保存时触发、提交前触发。
- **无 Database Tools 的 IDE**（如 Community）：SQL 岛 Unavailable、原样保留，只做 XML 排版。

每条口径的设计依据与测试指向见 [`docs/usage.md`](docs/usage.md) §5、§6。

## 7. 排查清单

### A. 触发后完全没有反应

1. **文件未被识别为 Mapper XML**：根元素必须是 `<mapper>`，且带 mapper DOCTYPE（`-//mybatis.org//DTD Mapper 3.0//EN` 或 `mybatis-3-mapper.dtd`，忽略大小写）或非空 `namespace`；缺任一项按伪 mapper 处理，完全 no-op（[ADR-0005](docs/adr/0005-mapper-xml-detection.md)）。空文本、非 XML、malformed XML 同样 no-op；文件名不影响判定。
2. **文件只读、不在项目视图、或没有打开的 Editor**：入口从动作事件取 Project / Editor / `VirtualFile`；`VirtualFile == null` 或无 Editor 时 no-op。只读文件请先在 IDEA 里解除只读。
3. **SQL 插件缺失时你期待 SQL 变化**：Community 无 Database Tools，SQL 岛原样；XML 层仍会排版。先核对 [§1 前置条件](#1-前置条件)。
4. **MBC 或其他插件接管了 Reformat 链路**：MBC formatter 未设为 `No formatter` 时，其 formatter / restriction 可能先介入；按 [§4](#4-与-mybatiscodehelperpro-mbc-共存) 处理。普通非 Mapper XML 的格式化结果不受本插件影响——与平台基线 `CodeStyleManager.reformat` 逐字符相等（[`docs/research/scope-guard-evidence.md`](docs/research/scope-guard-evidence.md)）。
5. **第二次 Reformat Code 没有改动**：这是幂等行为——第二遍输出等于输入时，入口在写命令之前判定 `Unchanged`，不产生文档修改、不增加撤销点（[ADR-0019](docs/adr/0019-idempotency-release-gate.md)），不是故障。
6. **确认插件已加载**：插件不注册自有 action 或菜单项；装载与注册面由 `PluginDescriptorScopeAuditTest` 正向锁定（描述符零自有 action，issue #39）。

### B. 文件被排版了，但 SQL 没动

1. **SQL 语言不可用**：运行时探测 `Language.findLanguageByID("SQL")` 失败时，SQL 岛返回 Unavailable（`SQL_LANGUAGE_MISSING`）并原样保留；这是环境降级，不是解析错误（[plugin-verification.md](docs/research/plugin-verification.md) §6.2）。
2. **方言未配置**：方言解析链为 per-file mapping → 上级目录 mapping → 项目缺省 → `Generic`；取不到配置时回退 `Generic`，不报错。
3. **语句是 deferred / rejected 形态**：见 [§6 Out of Scope](#out-of-scope本版本不做或降级) 第 4–5 条；整条语句原样保留。
4. **岛解析或回填失败**：SQL 解析失败、token 锚定回填错位、XML 片段失败、文档缺有效锚点或意外错误时，原始区域乃至整个 Document 保持原样，**绝不半写入**。IDEA 通知条给出失败类别与一行 `throwable class: message`（不含堆栈）；同一文件、同一类别只提示一次（[ADR-0014](docs/adr/0014-failure-reporting.md)）。类别全表见 [`docs/usage.md`](docs/usage.md) §9。

### C. 格式与期望不同

1. **结果由 IDEA Code Style 决定**：XML 看 `Settings | Editor | Code Style | XML`；SQL 看 `Code Style | SQL`（关键字大小写、SELECT 列表逗号位置、方言）。本插件不维护第二套配置。
2. `<include>` 不展开、CDATA 内部不动；占位符 `#{}` / `${}`、OGNL 表达式与属性值字节守恒，不会被 SQL 重写。
3. `<sql>` 片段只有列清单形态会被临时包裹排版；完整 statement / WHERE 切片原样保留。

### D. 撤销与性能

- **一次 Reformat Code = 一个撤销步骤**：整文档在一个 `WriteCommandAction` 内写入；失败或取消时文档逐字节不变，绝不部分写入（[ADR-0008](docs/adr/0008-format-transaction.md)）。
- headless 下 detached 层命令会让撤销栈深度多 1（#27 / [ADR-0017](docs/adr/0017-selection-minimal-complete-element.md) §5）；用户可见口径仍是「一次 Reformat Code = 一次撤销」。
- **性能参考**（benchmark fixture 口径，不是 SLA）：Ultimate 2000 行 Mapper 中位 **2831 ms**、最坏 **3133 ms**（5 s 硬上限）；Community 无 SQL 路径中位 **116 ms**。环境为 WSL2、JDK 25、headless 2026.2.6；真实 GUI、更大文件或平台负载下数字可能不同。来源 [`docs/research/progress-cancel-perf.md`](docs/research/progress-cancel-perf.md) §7；不要把 1 秒当作承诺。

## 8. 开发者命令

```bash
./gradlew build         # 编译 + 默认 IC 平台全量测试 + 常规校验
./gradlew test          # 跑测试（默认 IC 平台）
./gradlew runIde        # 启动装载本插件的临时 IDEA 实例，供手动复验
./gradlew verifyPlugin  # 用 Plugin Verifier 校验 build/distributions 下的插件 zip（本地 IC + IU 2026.2.6）
./gradlew buildPlugin   # 打包插件 zip：build/distributions/mybatis-sql-formatter-0.5.0.zip
```

Windows 用 `gradlew.bat`，Linux / macOS 用 `./gradlew`。`verifyPlugin` 不挂在 `build` 上，需要单独执行。IU（Database Tools + MBC 3.7.3 测试挂载）目标集复现命令、Gradle 属性与口径见 [`docs/usage.md`](docs/usage.md) §11 与 [`docs/research/mbc-coexistence-e2e.md`](docs/research/mbc-coexistence-e2e.md) §2。

## 9. 质量现状（截至本仓库当前提交）

- Community 2026.2.6 全量：**80 suites / 425 tests**，0 failures / 0 errors / 0 skipped。
- Ultimate 2026.2.6 全量：**80 suites / 425 tests**，2 failures —— 两个都是 #54 遗留的既有基线红（`UndoGranularitySpikeTest::testPlatformReformatCode_oneUndoStep_restoresOriginal`、`TempXmlFragmentFormatTest::testNestedDynamicTagsMatchRealMapperWithDoctype`），在 0.3.0 合并点 `8dd86b0` 上同样红，见 [`docs/research/issue-58-statement-layout.md`](docs/research/issue-58-statement-layout.md) §7。
- Plugin Verifier：IC 与 IU 2026.2.6 **双 Compatible**；只余 2 处既有 deprecated API（`CodeStyleSettingsManager.getCurrentSettings()`）与 1 条既有结构建议（可选依赖 `com.intellij.database` 建议声明 `config-file`）；Internal / Override-only / Non-extendable / Experimental / Scheduled-for-removal / Compatibility problems 条目均为 **0**。
- 证据：[`docs/research/plugin-verification.md`](docs/research/plugin-verification.md)；性能：[`docs/research/progress-cancel-perf.md`](docs/research/progress-cancel-perf.md)；共存：[`docs/research/mbc-coexistence-e2e.md`](docs/research/mbc-coexistence-e2e.md)；幂等门槛：[ADR-0019](docs/adr/0019-idempotency-release-gate.md)。
- 未覆盖：Marketplace 实际上传与审核、2026.2 之外的平台版本、真实 GUI 手动复验（详见上述研究文档的未验证项章节）。

## 10. 文档导航

- [`docs/usage.md`](docs/usage.md)：详细使用说明、完整支持 / 不支持表、排查口径、失败类别全表与复现命令。
- [`docs/adr/`](docs/adr/)：架构决策记录（识别规则 [ADR-0005](docs/adr/0005-mapper-xml-detection.md)、入口接线 [ADR-0007](docs/adr/0007-reformat-entry-wiring.md)、事务与撤销 [ADR-0008](docs/adr/0008-format-transaction.md)、范围守卫 [ADR-0013](docs/adr/0013-scope-guard-mybatisx.md)、动态语句 [ADR-0016](docs/adr/0016-dynamic-statement-islands.md)、选区 [ADR-0017](docs/adr/0017-selection-minimal-complete-element.md)、性能与取消 [ADR-0018](docs/adr/0018-progress-cancel-performance.md)、幂等门槛 [ADR-0019](docs/adr/0019-idempotency-release-gate.md)、验证闸门 [ADR-0020](docs/adr/0020-plugin-verification-gate.md)）。
- [`docs/research/plugin-verification.md`](docs/research/plugin-verification.md)、[`docs/research/mbc-coexistence-e2e.md`](docs/research/mbc-coexistence-e2e.md)、[`docs/research/progress-cancel-perf.md`](docs/research/progress-cancel-perf.md)
- [`GLOSSARY.md`](GLOSSARY.md)：术语表（Mapper XML、SQL Island、XML Layer / SQL Layer、Minimal Complete Element 等）。
