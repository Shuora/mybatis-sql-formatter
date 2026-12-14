# Issue #57 — the mapper tag scan did not respect quotes, so the statement tail was never formatted

Status: fixed in 0.3.0. Supersedes nothing; amends [ADR-0025](../adr/0025-statement-level-engine-unit.md)
§3 (sentinel shape) and adds the measurement behind §4.

## 1. Report

A real Oracle mapper (`OrdQueryDao.xml`, 1038 lines, 62,864 bytes) was formatted by 0.2.0 through the
IDEA `Reformat Code` entry. Two regions looked right and one did not:

| Region (0.2.0 output line) | 0.2.0 |
| --- | --- |
| 6–11 `<sql id="insAlgorRunStatusJoin">` derived table | `left join (` broken, body at +4, `)` back — correct |
| 26–97 select list, `left join oms_instrstkrum g` + `on` continuation | broken and indented — correct |
| **160–181** `group by … ) i` → `on …` → 5 `left join`s (two parenthesised) | **one flat block at 14 spaces, no relative indent anywhere** |
| 182+ `<where>` and its body | correct |

160–181 is the tail of the *same* `selectOrdQueryDao` statement whose head was formatted, so "the
statement is a fragment" cannot explain it: part of one engine input was laid out, part of it was
returned byte-identical.

## 2. Root cause: the open-tag scan stopped at a `>` inside an attribute value

Three carves in the SQL Layer located the end of an open tag with `[^>]*>`:

* `PureSqlStatementFormatter.STATEMENT_OPEN = Regex("""<(select|insert|update|delete|sql)\b[^>]*>""")`
* `PureSqlStatementFormatter.OPEN_TAG = Regex("""<([A-Za-z_][\w:.-]*)([^>]*?)(/?)>""")`
* `PureSqlStatementFormatter.matchClose` / `SqlTextMasker.matchClose` inner `openRegex`

A raw `>` is legal inside an XML attribute value and OGNL tests use it constantly. `OrdQueryDao.xml`
has it on lines 143, 212, 218, 224, 268, 398, 437, 443:

```xml
<if test="bsflagList != null and bsflagList.length > 0">
```

`[^>]*>` ends that tag at the `>` of `length > 0`. The tag is then seen as
`<if test="…bsflagList.length `, and the remainder of the open tag — ` 0">` — is carved as **SQL
text**. It enters the island, so the assembled statement is no longer parseable SQL:

```
… and b.claim_oper = _MsfPh0000_
 0">                      ← leaked tag remainder, now "SQL"
and h.mkt_code = _MsfPh0000_
```

Evidence (`build/reports/probe-subquery/stmt/in0-i6.txt`, `in0-i8.txt` under the old code) showed
islands whose first raw bytes are exactly ` 0">`. From that point the platform formatter parses the
statement into error nodes, and **a statement the formatter cannot parse comes back with whole spans
untouched**. Everything after the first leak — the `<where>` tail, `group by … ) i`, `on …`, the five
`left join`s — therefore kept its source layout. This is why the damage was "head formatted, tail
verbatim": the formatter did run, it just gave up halfway through.

It also explains the 20 `BACKFILL_MISMATCH … (ATTR_VALUE): original '">\n and h.bsflag in'` failures
in the same run: the leaked attribute value was anchored as a protected span.

## 3. What was ruled out first

| Hypothesis | Verdict |
| --- | --- |
| `statementGroups` did not merge the tail islands | **No.** Traced grouping: that statement has **41 islands in one group**, mode `ASSEMBLED`, not `INDEPENDENT` (`segments.txt`). |
| Sentinel shape (identifier / block comment / line comment / none / `/**/`) | **Not the cause** of the flat block, all five variants kept it (`variants.txt`). Kept as reference for §5. |
| The SQL text is genuinely unparseable at `) i on …` | Only for a synthetic `from ( … ) i on …` (dangling ON). The real text is `inner join ( … ) i on …`, which is valid. |
| Detached temp document vs project `.sql` file (dialect/style) | Already disproved in #55: byte-identical output on both paths. |

## 4. Fix

**a. `XmlTagScan` — quote-aware open-tag scanning** (`xml/XmlTagScan.kt`)

`openTagAt(text, lt)` walks the tag with a quote state (`"` and `'` both delimit; a `<` outside quotes
means "not a tag"), and only the first `>` *outside* quotes ends the tag. Three call sites were moved
onto it, and the two regexes were deleted:

* `PureSqlStatementFormatter.collectRegions` → `XmlTagScan.findStatementOpen`
* `PureSqlStatementFormatter.parseSide` / `SqlTextMasker.walkBody` → `XmlTagScan.openTagAt`
* `PureSqlStatementFormatter.matchClose` / `SqlTextMasker.matchClose` → `XmlTagScan.nextOpenEnd`

**b. Two-form boundary strategy** (`SqlIslandReformer`)

Once the leak was gone the tail was *reached* but still flat, because the identifier sentinel itself
poisons the parse: an island boundary sits where an expression is expected (`and h.scr_code in` +
`<foreach>`-supplied `(`, `… =` + placeholder), and `in __MSFSTMTBOUND_2__` is a hard parse error.
Measured on the same statement, assembling the identical text with each sentinel shape:

| Sentinel | `left join (` → body relative indent (`ext` table) |
| --- | --- |
| identifier `__MSFSTMTBOUND_n__` (0.2.0) | **0 — flat** |
| block comment `/*__MSFB_n__*/` | **+11** |
| line comment `-- __MSFB_n__` | +11 |
| hollow `/**/` | +11 |
| no sentinel | +11 |

A comment is invisible to the parser, so the statement parses and the formatter lays it out. But the
comment form is not free: on a short island the formatter then leaves the source spacing alone
(`name =   #{name}`), which `dynamic-foreach-open-close` pins, and it needs a second engine call.

So the comment form is the **escape**, not the default:

1. assemble with the identifier sentinel (unchanged from 0.2.0) and format;
2. if the statement came back *changed* but at least one island that carries structure (>1 line and
   an opening paren) came back with **no layout at all** (`dedent(slice) == dedent(engineText)`), the
   formatter demonstrably lost the statement — re-assemble the same islands with the comment sentinel
   and format once more;
3. only that statement pays the extra call. A clean file never triggers it (`formatted == assembly`
   exits first), and a small fragment island never triggers it (no paren / one line).

**c. Convergence** (`MapperXmlFormatter.convergeToFixedPoint`, set by the entry)

The platform formatter's own layout is not always a fixed point: on this mapper a select list that
reaches the right margin moved its `as` column by 6 on the second run and settled on the third
(`ord568-p1.xml` vs `p2`). The delivered entry therefore repeats a pass while the text still moves
(bound at 3). A clean file costs exactly one pass. The flag is off by default so the unit seam and its
recording fakes keep observing "one island, one engine call"; convergence is a property of the
delivered entry (`ReformatCodeEntryListener`), which is what a user's second `Reformat Code` hits.

## 5. Before / after on the real file

Before = the 0.2.0 output (identical to the source for this span, `|nn|` is the leading-space count):

```
160 | 8| group by h.ins_sno, h.ins_mod_sno, h.ins_date, product_id, project_id, comb_id, h.rival_name,h.offering_type
161 | 8| ) i
162 |12| on a.ins_sno = i.ins_sno and a.ins_mod_sno = i.ins_mod_sno and a.ins_date = i.ins_date
163 |14| left join (select ins_sno, ins_date, max (sett_status) sett_status from oms_out_sett_record group by ins_sno, ins_date) o on a.ins_sno = o.ins_sno and a.ins_date = o.ins_date
164 |14| left join (
165 |14| select ins_sno, ins_mod_sno, ins_date
166 |14| , max (case
…
172 |14| from oms_ins_busi_ext_field f
173 |14| group by f.ins_sno, f.ins_mod_sno, f.ins_date
174 |14| ) ext on ext.ins_sno = a.ins_sno …
175 |14| left join oms_bank_ord r on …
176 |14| left join oms_bank_match p on …
177 |14| left join oms_ib_up_quote s on …
178 |14| left join (select oomc.ins_sno … max (oomc.out_status) as out_status
179 |14| from oms_otc_match_confirm oomc
180 |14| where oomc.deal_status != '5'
181 |14| group by ins_sno, ins_mod_sno, ins_date) q on …
```

After (0.3.0, delivered entry, `build/reports/probe-subquery/rerun-after.xml` lines 366–394; the
rerun was produced with the final code and reproduces the earlier `ord568-after.xml` byte for byte):

```
366 |12| </if>
367 | 8| </where>
368 | 8| group by h.ins_sno, h.ins_mod_sno, h.ins_date, product_id, project_id, comb_id, h.rival_name, h.offering_type) i
369 |34| on a.ins_sno = i.ins_sno and a.ins_mod_sno = i.ins_mod_sno and a.ins_date = i.ins_date
370 |23| left join (select ins_sno, ins_date, max(sett_status) sett_status
371 |34| from oms_out_sett_record
372 |34| group by ins_sno, ins_date) o on a.ins_sno = o.ins_sno and a.ins_date = o.ins_date
373 |23| left join (select ins_sno
374 |39| , ins_mod_sno
375 |39| , ins_date
376 |39| , max(case
377 |49| when field_name = 'usedBonddebQty' then field_code
378 |22| end) as used_bonddeb_qty
379 |39| , max(CASE
380 |49| when field_name = 'usedRqQty' then field_code
381 |22| end) as used_rq_qty
382 |34| from oms_ins_busi_ext_field f
383 |34| group by f.ins_sno, f.ins_mod_sno, f.ins_date) ext
384 |33| on ext.ins_sno = a.ins_sno and ext.ins_mod_sno = a.ins_mod_sno and ext.ins_date = a.ins_date
385 |23| left join oms_bank_ord r
386 |33| on r.ins_sno = a.ins_sno and r.ins_mod_sno = a.ins_mod_sno and r.ins_date = a.ins_date and
387 |36| r.alr_cancel_flag = 'F' AND r.ord_status != '6'
388 |14| left join oms_bank_match p
389 |14| on p.ord_sno = r.ord_sno and p.ord_date = r.ord_date and p.match_status != '4'
390 |18| left join oms_ib_up_quote s on r.last_add_quote_id = s.sys_quote_id and r.last_add_quote_date = s.quote_date and s.quote_sno = -1
391 |18| left join (select oomc.ins_sno, oomc.ins_mod_sno, oomc.ins_date, max (oomc.out_status) as out_status
392 |18| from oms_otc_match_confirm oomc
393 |18| where oomc.deal_status != '5'
394 |18| group by ins_sno, ins_mod_sno, ins_date) q on q.ins_sno = a.ins_sno and q.ins_mod_sno = a.ins_mod_sno and q.ins_date = a.ins_date
```

Acceptance list, checked on that output:

| Requirement | Result |
| --- | --- |
| derived-table body indented relative to its `left join (` | **met** for the `o` table (370 @23 → 371/372 @34, `) o` @34) and the `ext` table (373 @23 → body @39/34, `) ext` @34, `on ext.…` @33) |
| `left join (select …) o on …` folds at the margin | **met**: the 168-character source line 163 becomes 370–372, and 373–383 breaks the second derived table out of the one-liner it shared with `left join (` |
| `left  join` / trailing `=` whitespace gone | **met inside this span**: `left  join` count in the whole file = 0; no `x  =` inside 366–394; `max (` → `max(` where the formatter laid the island out (370, 376, 379) |
| whole span idempotent for three passes | **met and stronger**: p1 = p2 = p3 = p4, all md5 `7d6d1f91fee921f1ed76321ca923e686`, 84,978 bytes — the fourth pass is the delivered entry re-run on its own output, i.e. a second `Reformat Code` is a no-op |

Residual, honest notes:

* the `q` derived table (391–394) is still **flat at 18**: its island (`left join (select oomc…`
  through `) q on …`) came back from the engine without layout, so it also keeps the source spelling
  `max (oomc.out_status)`. The retry heuristic (§4b) only fires on an island that came back with *no
  layout at all while the statement as a whole changed*; this island is inside a statement that did
  change, but the escape pass was spent on the earlier islands, and a second retry round was not
  implemented — deliberately, because the measured gain is one of five joins and the cost is another
  engine call on every degraded statement.
* the absolute indents inside this block are **ragged** (`on` 34, `left join` 23 / 14 / 18): the
  statement still holds `<where>` islands whose text is a bare conjunction (`or a.ins_status = ?`)
  with no `where` keyword and `<foreach>` islands whose parentheses only exist as tag attributes, so
  the parser only partially recovers. The relative structure is right, the absolute columns are the
  platform formatter's own choice for that degraded parse. Making it uniform needs the SQL Layer to
  synthesise clause punctuation for container tags — a separate design change, not this ticket.
* two other statements in the same file (`selectOrdQuerySonDaoExt`, `selectOrdQuerySonDao`, output
  lines 1012–1266) still keep a handful of `  =  ` double spaces; they were in that state before #57
  and carry `<!-- commented SQL -->` islands that go `INDEPENDENT`. 21 lines in the whole file still
  match `\S {2,}=`: 8 are `<if test="…  !=  null">` attribute values (the XML Layer keeps attribute
  text as written), 11 are SQL inside those two statements, 2 are inside XML comments — none inside
  366–394.

## 6. Regression

* `src/test/testData/golden/dynamic-where-tail-derived-table/` — a mapper modelled on this exact
  shape: `<where>` then `group by … ) i`, `on …`, five joins of which two are parenthesised derived
  tables, with `<if test="…bsflagList.length > 0">` (bare `>`) and `<foreach open="(" separator=",">`
  in the body. Platform-only golden, byte-compared by `DynamicStatementPlatformTest`.
* `dynamic/TailDerivedTableRegressionTest` — the same fixture asserted structurally, because the
  byte golden alone cannot say *why* it matters: derived-table body indent > its `left join (` indent
  (twice), at least two parenthesised joins folded onto their own line and no `left join` glued to a
  previous `) ext`, the `on` continuation after `) i` deeper than `group by`, and second/third pass
  byte stability.
* `xml/XmlTagScanTest` — unit lock on the quote rule: a bare `>` inside `"`/`'` does not end the tag,
  the leftover ` 0">` is not a tag, self-closing tags, statement-tag filtering, and depth-counted
  `nextOpenEnd`.
## 7. Suite, baseline reds, packaging

Full suite, both legs, on the final tree (`bash …/full57.sh`, JDK 25.0.5.1+2,
IC `/home/shuora/.local/ide-ic`, IU `/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6`):

| Leg | Tests | Failures | Build | Notes |
| --- | --- | --- | --- | --- |
| IC 2026.2.6 (no Database Tools — SQL Layer degrades to pass-through) | 417 | **0** | BUILD SUCCESSFUL in 35 s | green |
| IU 2026.2.6 (Database Tools, real SQL formatting) | 417 | **2** | BUILD FAILED in 1 m 58 s | both reds pre-date #57 |

Red 1 `spike.UndoGranularitySpikeTest#testPlatformReformatCode_oneUndoStep_restoresOriginal`
(`expected:<1> but was:<2>`), Red 2
`xml.TempXmlFragmentFormatTest#testNestedDynamicTagsMatchRealMapperWithDoctype` (doctype fragment
comparison). Both were already red at the #54 tip and neither is touched by this ticket — proved by
re-running the whole IU leg with convergence switched **off** at the entry (i.e. the pre-#57 wiring):
`418 tests` (the extra one was this ticket's temporary rerun probe, since deleted), `2 failed`, the
*same two* tests with the *same* first message. Convergence therefore adds no failure; the undo test
counts the platform's own Reformat write plus the plugin's write, which is a property of the entry
design (#12), not of the number of format passes (all passes happen in the read-only plan phase).

Packaging (0.3.0):

* `gradle.properties`: `version = 0.3.0`, `pluginVersion = 0.3.0`;
  `build.gradle.kts` change-notes gained the 0.3.0 entry.
* `./gradlew buildPlugin --no-configuration-cache --rerun-tasks` → **BUILD SUCCESSFUL** (2 s, warm
  daemon), artifact `build/distributions/mybatis-sql-formatter-0.3.0.zip`, **268,938 bytes**,
  SHA-256 `79e2b40f82424aeb4549b233a0e7a7c3df66d0d29f0863334f466c969a6c76c9`.
* Contents checked: `mybatis-sql-formatter/lib/mybatis-sql-formatter-0.3.0.jar` (293,259 bytes) carries
  `META-INF/plugin.xml` with `<version>0.3.0</version>`, the 0.3.0 change-note, and the new
  `xml/XmlTagScan.class` / `sql/SqlIslandReformer$BoundaryForm.class`.