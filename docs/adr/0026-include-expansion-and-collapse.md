# 0026 Include 展开与收回：独占行 `<include>` 参与整句平台排版（0.6.0）

Issue: #69（spec），tickets #70 / #71 / #72
Status: Accepted
日期：2026-12-29 ｜ 基线 `ef63d87`（0.5.1）
上游：[ADR-0016](0016-dynamic-statement-islands.md)（§7 `<include>` 不展开——本 ADR 取代该不变量）、[ADR-0025](0025-statement-level-engine-unit.md)（§8 整句平台排版 / Boundary Tag 哨兵 / 幽灵片段 / 整句兜底）

## 背景与约束

真实 mapper `RptVersionMapper.xml` 的 `<select id="findVersionsByReportId">` 以 `<include refid="versionDetailColumns"/>` 开头，后面是 `where … order by …`。0.5.1 的整句平台排版把 `<include>` 当叶子 Boundary Tag 的不透明块注释哨兵送进平台：

```
/*__MSFTAG_1__*/ where v.REPORT_ID = … order by v.VERSION_NO desc
```

平台看到的不是一条 SELECT，而是注释 + `where` 开头的片段，排版后 `order by` 落到比 `where` 深 4 格（12 vs 8）。同形状语句的顶层子句（`group by` / `having` / `limit` / `union`）同样会歪；`<sql id="versionDetailColumns">` 自身是完整 SELECT，排版正常。

约束沿用 ADR-0004 / 0008 / 0015 / 0018 / 0022 / 0025：一次格式化一个撤销单位、后台可取消；token 来自源码、空白来自 formatter；占位符 / OGNL 属性值 / 标签字节守恒；纯文本、无 PSI、无 Project；整句兜底仍在平台不可用或被拒绝时触发。

## 决策

grill 三轮（Q1–Q16 均确认）定稿。

### 1. 新不变量：顶层子句同列（Q1）

整句平台排版主路径下，一条语句的顶层子句关键字（`where` / `group by` / `having` / `order by` / `limit` / `union`）必须与语句其余顶层子句同列（语句 Base Column）。`order by` 在 include 后歪掉是首例。

### 2. 主方案：展开 → 整句排版 → 收回（Q2）

送平台之前，把可展开的 `<include>` 替换为其引用的 `<sql>` 片段正文，让平台看到完整语句；平台排版后把展开区整段换回原 `<include .../>` 字节（展开区收回）。

### 3. 展开准入（Q3–Q5、Q9、Q10、Q15）

- **位置**：仅**独占一行**的 `<include>`；与 SQL 同行的（`select <include/> from …`）不展开。
- **refid**：仅同一 Mapper 文本内字面量 id，精确匹配唯一的 `<sql id>`。`${...}` 动态 refid、跨命名空间、跨文件、同名多个 `<sql>` 不展开。
- **片段**：被引用 `<sql>` body 必须是纯 SQL 文本——不含 Boundary Tag、XML 注释、CDATA、嵌套 `<include>`、`<property>` 子元素；`<include></include>` 成对标签（无 property 子元素）与自闭合 `<include/>` 同等对待。
- **拼接**：展开后文本若在括号外出现第二个主语句关键字（`select|insert|update|delete|merge|with`）不展开（`dynamic-include-middle` 保持现有 golden）。
- **时机**：任何通过准入的独占行 include 都先展开再送平台，不按"是否位于语句起始段"打补丁。
- **多条**：一条语句里多个可展开 include 各自独立展开，各有自己的配对哨兵。
- 不满足准入的 include 保持现状叶子哨兵；`<sql>` 元素自身照旧作为 Statement Element 单独排版。

### 4. 片段文本来源（Q11）

从 XML 层输出（`afterXml`）的整份文档文本里取同 Mapper 的 `<sql id>` body。展开区内部的排版结果（占位符、大小写、换行）在收回时全部丢弃，只保留外层 SQL。

### 5. 展开区边界与收回（Q6、Q8、Q12、Q14）

- **边界**：沿用 Boundary Tag 哨兵机制加**配对哨兵**——原 `<include>` 哨兵作起点，新增配对结束哨兵（如 `/*__MSFTAG_1E__*/`）；校验仍是每个哨兵恰好出现一次、顺序一致，命名空间退避同时覆盖结束哨兵。
- **收回**：按配对哨兵切出平台排好的片段跨度，整段换回原 `<include .../>` 字节（成对标签含闭合标签原字节），标签落在跨度首行经语句 Base Column 平移后的列。
- **失败**：哨兵缺失 / 重复 / 乱序，或排除哨兵后展开区首 token 仍与区外 SQL 被平台合并到同一行 → 判定边界失守，只把该 `<include>` 回退成叶子哨兵，语句其余展开不变。

### 6. 与整句兜底的关系（Q13）

展开只属于整句平台排版主路径；主路径被拒绝走 0.4.x 整句兜底（`OWN_RULE_FALLBACK`）时 `<include>` 仍是叶子哨兵、不展开。

### 7. 版本（Q16）

0.6.0（include 展开是新行为，不塞进 0.5.x 补丁）。

## 替代方案

- **只做轻量补丁**：焊回后把被平台挂深的顶层子句拉回基列（纯空白修正）。只遮 `order by` 一个症状，include 展开出 join / 子查询时列关系仍会歪。否决。
- **只靠 token 序列锚定展开区首尾**：`v.VERSION_ID as VERSION_ID` 这类重复 token 有歧义。否决，改配对哨兵（Q8）。
- **伪造语句头**（拼 `select 1 from …` 之类）：ADR-0025 已否决，且把非源码 token 带进回填。否决。

## 代价与风险

- 语句引擎文本变长（展开片段进入排版），`SQL_REFORMAT` 成本上升；片段只在收回时丢弃，输出体积不变。
- 每条展开多一对哨兵；哨兵命名空间退避需同时覆盖结束哨兵。
- 展开准入是纯文本扫描 `<sql id>`，不解析 MyBatis 运行时语义（`<property>` 替换、跨文件 import / namespace 继承都不支持）。
- 若片段与引用处方言 / 上下文不兼容（罕见），平台排版可能非预期；哨兵校验 + 拼接准入是 fail-safe 护栏，失败回退叶子哨兵。

## 不变量影响

- **取代** ADR-0016 §7「`<include>` 不展开」：仅对「独占行 + 本地字面量 id + 纯 SQL 片段」放开，其余保持不展开。
- ADR-0025 §8 的哨兵校验、幽灵片段、前缀覆盖回插、整句兜底、一次撤销单位、可取消均不变。
- 新增不变量：顶层子句同列（§1）；收回后 XML 里 `<include>` 字节原样。

## 测试指向

- 纯测：展开准入（位置 / refid / 片段纯度 / 拼接检查）、配对哨兵编码与命名空间退避、展开区收回（原字节、落列、边界失守回退）、多 include 独立、成对 `<include></include>`。
- 平台测（IU）：用户真实形状 golden（`<include/>` 开头 + `where` + `order by`：`where` / `order by` 与 `<include/>` 同列）、多遍幂等；`dynamic-include-middle` 保持原 golden；多 include 语句。
- 回归：现有 include golden（self-close / middle / property / prefix-refid / derived-table）逐字节不变。

## 相关位置

- `sql/PlatformStatementLayout.kt`（哨兵、weld、展开区）
- `sql/PureSqlStatementFormatter.kt`（整句主路径）
- `xml/` 纯文本 `<sql id>` 索引（新增，复用 `XmlTagScan`）
- `GLOSSARY.md`（Include 展开 / 展开区收回）