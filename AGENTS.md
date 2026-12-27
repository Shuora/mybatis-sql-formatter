# Mybatis SQL Formatter

An IntelliJ Platform plugin that formats MyBatis Mapper XML with IDEA's own XML and SQL code styles. The plugin is zero-configuration and coexists with MyBatisCodeHelperPro (MBC): MBC keeps completion, navigation, and generation, while its formatter is switched off.

## Marketplace release

Use `scripts/marketplace/release.sh <version>` to publish a new version; see `docs/marketplace/README.md` for credentials and details. It bumps `version` / `pluginVersion` in `gradle.properties`, requires `<li><version>` change-notes entries in `build.gradle.kts` and `src/main/resources/META-INF/plugin.xml`, runs `test verifyPlugin --offline`, then signs and runs `publishPlugin` (`--dry-run` stops after the signed zip). The script never commits.

## Agent skills

### Issue tracker

Issues and specs live as GitHub issues in `Shuora/mybatis-sql-formatter`. See `docs/agents/issue-tracker.md`.

### Triage labels

The five canonical triage labels are used unchanged. See `docs/agents/triage-labels.md`.

### Domain docs

Single-context: `GLOSSARY.md` at the repo root and decisions under `docs/adr/`. See `docs/agents/domain.md`.
