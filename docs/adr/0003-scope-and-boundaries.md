# 范围与边界：整个 Mapper 文件，纯 SQL 严格、动态 SQL 结构等价

格式化范围是整个 Mapper XML（statement、resultMap、cache、注释、空行），有选区时扩到 Minimal Complete Element。Pure SQL Statement 与 IDEA 直接格式化 `.sql` 的结果逐字符一致；Dynamic Statement 只保证结构等价，Boundary Tag 各占一行，SQL Layer 只作用于 SQL Island。CDATA 内容保持原样；`<selectKey>` 视为 SQL-Bearing Element；`<include>` 不展开；OGNL 不碰；解析失败的 SQL Island 保持原样并每文件提示一次；实体转义（`&lt;` 等）必须保留。

Status: proposed
