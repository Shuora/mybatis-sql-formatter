# 两层排版：XML 交给平台 XML formatter，SQL 交给平台 SQL formatter

整文件格式化同时包含标签与 SQL，插件不自带样式。决定：把待排片段包进根标签不是 `<mapper>` 的临时 XML 文件，用 `CodeStyleManager.reformat` 借平台 XML formatter 排标签；把 SQL Island 包进临时 `.sql` 文件借平台 SQL formatter 排 SQL，再按 token 序列回填。XML 规则读 `Code Style | XML`，SQL 规则读 `Code Style | SQL`，改设置后下一次格式化立即生效。

Status: proposed
