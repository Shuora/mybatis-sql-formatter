# MyBatis SQL Formatter

这个项目的上下文：一个只服务 MyBatis Mapper XML 的格式化插件，排版结果跟随 IntelliJ 的 XML / SQL 代码样式。

## Language

**Mapper XML**:
根标签为 `<mapper>`、带 MyBatis 特征（namespace 或 mapper DOCTYPE）的 MyBatis 映射文件；识别规则与强 / 弱判据见 `docs/adr/0005-mapper-xml-detection.md`。
_Avoid_: mapper 文件、MyBatis 配置

**Statement Element**:
Mapper XML 中直接承载一条 SQL 的元素：`<select>`、`<insert>`、`<update>`、`<delete>`、`<sql>`。
_Avoid_: SQL 标签、语句标签

**SQL-Bearing Element**:
Statement Element 与 `<selectKey>` 的统称——它们的内容需要按 SQL 规则排版。
_Avoid_: SQL 容器

**Boundary Tag**:
出现在 Statement Element 内部、把 SQL 切成多段、本身不构成独立语句的标签，如 `<if>`、`<where>`、`<set>`、`<trim>`、`<foreach>`、`<choose>`、`<when>`、`<otherwise>`、`<include>`、`<bind>`。
_Avoid_: 动态标签、MyBatis 标签

**SQL Island**:
SQL-Bearing Element 内两个 Boundary Tag 之间（或标签与元素边界之间）的连续 SQL 文本。
_Avoid_: SQL 片段、SQL 块

**Pure SQL Statement**:
不含任何 Boundary Tag、整段可以被 SQL 解析器当作一条语句处理的 Statement Element。
_Avoid_: 静态 SQL

**Dynamic Statement**:
含至少一个 Boundary Tag、无法作为单条 SQL 解析的 Statement Element。
_Avoid_: 动态 SQL

**XML Layer**:
排版的一层：标签缩进、属性换行、标签间空行，规则来自 `Settings | Editor | Code Style | XML`。SQL 文本在这一层是不透明文本：不解析、不重排、不在标签之外产生任何自有行。
_Avoid_: 结构层

**SQL Layer**:
排版的一层：SQL Island 内部的 token 大小写、换行、对齐、逗号位置，规则来自 `Settings | Editor | Code Style | SQL`。岛文本就地替换，缩进跟随 XML 层给出的上下文。
_Avoid_: 内容层

**Base Column**:
一个 SQL Island 首行应有的起始列：其父元素所在行的缩进 + 一个 XML 缩进单位（tab 还是空格、多宽，读 `Code Style | XML` 的 Indent 页）。SQL 层把 SQL formatter 的整段输出等量平移到这一列，不逐行重算，也不改变「哪个标签与哪段 SQL 共享一行」。嵌套沿用 XML 嵌套：`<if>` / `<when>` / `<otherwise>` 的内容同样比其标签深一级，不做特例。
_Avoid_: 缩进深度、depth、层级、缩进量

**语句网格（FROM/JOIN Grid）**:
含 join 的语句进入的列关系：每层列 = 语句 Base Column + SQL 缩进单位 × 括号深度。`from` 与同层 join 同列，`on` 深一级，派生表体比它的开括号行深一级，`)` 回到开括号那一层。单位读 `Code Style | SQL` 的 Indent，读不到才回落 XML；只改前导空白，不自造换行（issue #55，ADR-0025 §7.9）。
_Avoid_: SQL 缩进、对齐缩进、网格缩进

**Boundary Tag 网格对齐（Boundary Tag Aligner）**:
含 join 的语句里，第一条 `from` 之后的顶层 Boundary Tag 当成 SQL 流里的一行来取列：容器类（`<where>` / `<set>` / `<trim>` / `<choose>` / `<if>` / `<foreach>` / `<when>` / `<otherwise>`）落层列 = Base Column + SQL 缩进单位 × 括号深度（与同层 `from` / join 同列）；叶子类（`<include>` / `<bind>`）跟上一行 SQL 文本的列。整棵子树（标签、注释、SQL 正文、闭合标签）按差值整体平移，内部相对列不变，标签间每级宽度读 `Code Style | XML`。与 SQL 同行的标签不拆行；首 `from` 前、单表语句、顶层注释不动；幂等（issue #61 / #62，ADR-0025 §7.10）。
_Avoid_: 标签对齐、XML 缩进对齐

**Minimal Complete Element**:
与用户选区相交的最小完整顶层元素（一个 Statement Element 或一个 `resultMap` 等）；有选区时，格式化以它为最小单位扩展。
_Avoid_: 选区单位

**Formatting Scope**:
任何 formatter 运行之前由选区解析出的一等排版范围：`WholeFile`，或 `Regions`（一组相交 Minimal Complete Element 的稳定 key 与原始 block 范围）。XML Layer、SQL Layer 与替换计划共用同一个 scope；不再"先排全文、再挑选区"。无选区、caret、零长度选区，或选区只落在元素间空白、prolog、尾部等无法锚定的区域 → `WholeFile`。
_Avoid_: 选区范围、格式化区域

**SQL 文本遮罩**:
WholeFile XML host 解析 body 之前，把符合条件的多行 SQL Island 内部替换为短哨兵、host 排好标签布局后逐字还原的保护机制（issue #53，ADR-0024 §3）。只遮罩岛内部，岛边界前后空白保留；inline 与 own-line 单行岛保持原文；Regions 选区路径不遮罩。目标是压低密集 Mapper 的 XML_HOST / XML_REFORMAT 成本，不是脱敏或改写 SQL 语义。
_Avoid_: SQL 脱敏、SQL 掩码、占位符遮罩

**Explicit Reformat**:
用户主动触发的 Reformat Code（快捷键或 Code 菜单），不包含保存时、提交前的自动触发。
_Avoid_: 手动格式化

**Coexistence Contract**:
本插件与 MyBatisCodeHelperPro 的约定：MBC 保留安装但关闭其 formatter；插件不注册 `lang.formatter`，只挂 Reformat Code 动作，不改动 MBC 的其他功能。
_Avoid_: 兼容方案

**Mapper XML Detection**:
纯文本识别：根标签 `<mapper>` 且具备 mapper DOCTYPE 或非空 namespace；其余 XML、malformed XML、非 XML 一律不进入格式化，`MapperXmlFormatter.format` 对判定为负的输入原样返回。强 / 弱判据分层见 `docs/adr/0005-mapper-xml-detection.md`。
_Avoid_: mapper 识别、文件类型判断

**Mapper Envelope**:
共享的根标签 / prolog 纯文本解析点（`xml/MapperEnvelope`，issue #35 / ADR-0021）：一次性给出 prolog 区间、根开标签区间与属性（含自闭合判定）、body 区间、闭标签区间与尾部区间；检测闸门、XML 锚定、选区元素扫描三处都从它派生，不再各自扫描根标签。
_Avoid_: 信封、根节点对象
