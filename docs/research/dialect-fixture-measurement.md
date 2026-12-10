# 方言 fixture 实测记录（issue #38 B4）

环境：IU 2026.2.6 headless，worktree `/home/shuora/.cache/msf-agent/wt/t38`，分支 `ticket/38-degrade-visible`；日期 2026-12-10。
证据：`build/reports/dialect-golden/<case>.actual.xml` 与 `<case>.meta.txt`（真实 SQL + XML 链一路输出，`expected.xml` 由该输出回填，非手写）。

## 样本

| fixture | 方言专属语法 |
| --- | --- |
| `dialect-mysql-limit-backticks` | 反引号标识符 `` `id` `` / `` `user_name` `` / `` `users` ``，`LIMIT #{offset}, #{count}` |
| `dialect-postgresql-cast-ilike` | `created_at::varchar` 类型转换，`name ilike #{pattern}` |

方言设定只走既有 per-file 机制（反射 `SqlDialectMappings.setMapping`，与 `SqlSettingsDialectPlatformTest` 同一测试 seam）；本票不新增设置项、不新增设置页。

## 实测结论

1. **per-file 映射被正确解析进快照**：`meta.txt` 记录 `snapshotDialect=MySQL` / `PostgreSQL`。`SqlDialectResolver` 链（per-file → 上级目录 mapping → 项目缺省 → `Generic`）在这两个文件上工作正确，未观察到错误回退到 `Generic` 的缺陷。
2. **方言专属 token 在输出中逐字守恒**：反引号、`LIMIT a, b`、`::varchar`、`ilike` 全部保留；两个岛都被引擎真正重排（SELECT 列表拆分、`FROM` / `WHERE` 各自换行），没有因为解析失败而整岛原样保留。
3. **本跑里观察不到 per-file 方言对 detached 排版输出的影响**：临时 SQL 文档没有自己的 `VirtualFile`，per-file 映射挂在 Mapper 文件上，detached PSI 无法继承；快照里的方言名随 island outcome 记录，但在当前实现里不驱动 detached 文档的方言（[ADR-0011](../adr/0011-sql-settings-dialect.md) §3 记录的开放边界，本票未改 plumbing）。因此两个 fixture 的排版结构一致（SELECT 列表拆分、`FROM` / `WHERE` 独立行），输出差异只来自 SQL 文本本身，不是方言驱动的格式化差异。项目缺省方言对 detached 排版的跟随由 `SqlSettingsDialectPlatformTest` 覆盖，不在本 fixture 范围。
4. **没有发现需要最小修复的方言解析 / 回退缺陷**：快照方言名正确、占位符与字面量锚定正常、解析不过则整岛原样的失败安全未被破坏。本票未改方言解析或回退逻辑。

## 边界与未验证

- 把快照方言绑定到 detached PSI（经 `TempSqlDocumentFormatter` 落到临时文档语言）是 ADR-0011 §3 的延后项；本票不实现。
- 样本各方言一条；窗口函数、正则运算符、JSON 类型等其它方言专属语法未覆盖。
- `build/reports/` 是构建产物；`expected.xml` 已回填真实链输出并随测试提交。
