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

**语句网格（FROM/JOIN Grid，0.5.0 起仅兜底）**:
含 join 的语句在**兜底路径**（整句平台排版不可用或被拒绝）进入的列关系：每层列 = 语句 Base Column + SQL 缩进单位 × 括号深度。`from` 与同层 join 同列，`on` 深一级，派生表体比它的开括号行深一级，`)` 回到开括号那一层。单位读 `Code Style | SQL` 的 Indent，读不到才回落 XML；只改前导空白，不自造换行（issue #55，ADR-0025 §7.9；0.5.0 起主路径改由平台整句排版，网格只保留为兜底，见 ADR-0025 §8）。
_Avoid_: SQL 缩进、对齐缩进、网格缩进

**Boundary Tag 网格对齐（Boundary Tag Aligner，0.5.0 起仅兜底）**:
**兜底路径**里，含 join 的语句在第一条 `from` 之后的顶层 Boundary Tag 当成 SQL 流里的一行来取列：容器类（`<where>` / `<set>` / `<trim>` / `<choose>` / `<if>` / `<foreach>` / `<when>` / `<otherwise>`）落层列 = Base Column + SQL 缩进单位 × 括号深度（与同层 `from` / join 同列）；叶子类（`<include>` / `<bind>`）跟上一行 SQL 文本的列。整棵子树（标签、注释、SQL 正文、闭合标签）按差值整体平移，内部相对列不变，标签间每级宽度读 `Code Style | XML`。与 SQL 同行的标签不拆行；首 `from` 前、单表语句、顶层注释不动；幂等（issue #61 / #62，ADR-0025 §7.10；0.5.0 起主路径改由平台整句排版，网格对齐只保留为兜底，见 ADR-0025 §8）。
_Avoid_: 标签对齐、XML 缩进对齐

**整句平台排版（Whole-Statement Platform Layout）**:
0.5.0 起的主路径：一条 Statement Element 的 body 去掉边界标签后整句送进平台 SQL formatter（`Code Style | SQL`），平台决定整句的换行与列，插件只把标签按平台给标记的列焊回去；不再自造 FROM/JOIN 网格，也不再让 XML Layer 为标签挑列。覆盖 `<select>` / `<insert>` / `<update>` / `<delete>` / `<sql>`，包括无 join 的单表语句（ADR-0025 §8）。
_Avoid_: 网格排版、自有规则排版

**Boundary Tag 哨兵（Boundary Tag Marker）**:
整句送平台前，每个 Boundary Tag 被替换成的唯一块注释（默认命名空间 `/*__MSFTAG_n__*/`；原文已有同形注释时退避到 `/*__MSFTAG1_n__*/`、`/*__MSFTAG2_n__*/`……）。平台输出里每个哨兵必须恰好出现一次且顺序一致，否则整句被拒绝并走兜底（ADR-0025 §8）。
_Avoid_: 边界标记、占位符哨兵

**幽灵片段（Ghost Fragment）**:
容器类标签在送平台时临时合成的真实 SQL 子句 token：`<where>` 贡献 `where`，`<set>` 贡献 `set`，`<trim prefix suffix>` 贡献 `prefix` / `suffix` 属性值，`<foreach open close>` 贡献 `open` / `close` 属性值。平台按真实子句排版后、焊回标签前把这些 ghost token 删掉；分支标签与叶子标签不贡献 ghost（ADR-0025 §8）。
_Avoid_: 虚拟 SQL、合成片段

**前缀覆盖回插（Prefix Override Reinsert）**:
`<where>` 会先剥掉第一条 SQL 内容开头的 `AND` / `OR`，`<trim prefixOverrides>` 会先剥掉配置的前缀列表，让平台看到合法 SQL；排版完成后把剥掉的原始关键字插回第一条内容前（与内容同行、同列）。回插失败属于还原失败，不进入兜底（ADR-0025 §8）。
_Avoid_: 连接词恢复、override 还原

**Include 展开（Include Expansion）**:
整句平台排版送平台之前，把**独占一行**、`refid` 为同一 Mapper 文本内字面量 id、且被引用 `<sql>` body 是纯 SQL 文本的 `<include>`（自闭合与成对标签同等）替换成该片段正文，让平台看到完整语句；一条语句里的多个可展开 `<include>` 各自独立展开。片段文本取自 XML 层输出里同 Mapper 的 `<sql id>`，同名多个 `<sql>` 视为歧义。不展开（保持叶子哨兵现状）：`${...}` / 跨命名空间 / 跨文件 refid、片段含 Boundary Tag / XML 注释 / CDATA / 嵌套 `<include>` / `<property>` 替换、与 SQL 同行的 include、以及展开后拼接出第二个括号外主语句关键字的语句。取代 ADR-0016 §7「`<include>` 不展开」不变量（ADR-0026）。
_Avoid_: include 内联、引入片段

**展开区收回（Include Collapse）**:
展开区在引擎文本里由**配对哨兵**（`<include>` 原哨兵作起点 + 配对结束哨兵）定界。整句平台排版完成后按这对哨兵切出平台排好的片段跨度，整段（含平台给它的换行、大小写、列）丢弃，换回原 `<include .../>` 字节（成对标签含闭合标签原字节），标签落在跨度首行经语句 Base Column 平移后的列。哨兵缺失 / 重复 / 乱序，或展开区首 token 与区外 SQL 被平台合并到同一行，判定边界失守：只把该 `<include>` 回退为叶子哨兵，语句其余展开不变。
_Avoid_: 回填 include、还原标签

**整句兜底（Whole-Statement Fallback）**:
整句平台排版不可用或被拒绝时，仅对触发的那条语句退回 0.4.2 自有规则（语句网格 + Boundary Tag 网格对齐，仍只处理含 join 语句）；触发条件为 SQL 支持不可用 / formatter 不可用、哨兵丢失 / 重复 / 乱序、输出与送入文本逐字节相同。占位符 / 实体 / 前缀覆盖还原失败走「岛原样保留」而不是兜底（ADR-0025 §8）。
_Avoid_: 旧路径、降级路径

**Minimal Complete Element**:
与用户选区相交的最小完整顶层元素（一个 Statement Element 或一个 `resultMap` 等）；有选区时，格式化以它为最小单位扩展。
_Avoid_: 选区单位

**Formatting Scope**:
任何 formatter 运行之前由选区解析出的一等排版范围：`WholeFile`，或 `Regions`（一组相交 Minimal Complete Element 的稳定 key 与原始 block 范围）。XML Layer、SQL Layer 与替换计划共用同一个 scope；不再"先排全文、再挑选区"。无选区、caret、零长度选区，或选区只落在元素间空白、prolog、尾部等无法锚定的区域 → `WholeFile`。
_Avoid_: 选区范围、格式化区域

**Formatting Pass（一趟）**:
一次 `formatOnce`：检测闸门通过后，XML Layer 与 SQL Layer 各跑一遍并组装成一份输出文本。性能门禁的单趟口径（`converge = false`）与各 tracer 分段计数都按 Formatting Pass 统计。
_Avoid_: 一次格式化、单轮、iteration

**Formatting Run（生产入口一次 Reformat）**:
用户在 Explicit Reformat 上触发一次、由 `MapperXmlFormatter` 在同一个 FormatProgress 与同一个运行内临时格式化会话下完成的整次调用；开启 Convergence 时包含 1~3 个 Formatting Pass（已格式化文件短路后 1 趟，仍会移动的文件 2~3 趟）。生产口径的性能数字按 Formatting Run 记录。
_Avoid_: 一次格式化、格式化任务、run

**Convergence（定点收敛）**:
生产入口 `ReformatCodeEntryListener` 开启的收敛契约（ADR-0025 §6.3）：重复 Formatting Pass，直到相邻两趟输出逐字节相同（输出不再移动），或达到 3 趟上限；第一趟结果已经等于输入文本时直接短路返回，不再执行确认趟。保证第二次 Reformat Code 是 no-op。
_Avoid_: 幂等、循环格式化、多次排版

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
