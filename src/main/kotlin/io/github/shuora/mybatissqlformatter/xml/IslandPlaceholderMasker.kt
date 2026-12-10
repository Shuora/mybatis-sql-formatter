// Issue #36 rejected candidate: SQL-text placeholder masking for the detached XML formatter.
// Probe (DetachedPlatformCostProbeTest) showed one neutral token per leaf is cheap, but the
// production per-token masking did not reduce CodeStyleManager.reformat cost on the SQL-layer body
// (XML_REFORMAT ~1591 ms/6 passes after masking, versus ~1389 ms before) and added an O(n) restore
// pass (~139 ms/6 passes); the masking transform was therefore not wired into XmlLayerFormatter.
// The experiment is retained here only as a code-level record of the rejected A/B.
