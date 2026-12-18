import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { pathToFileURL } from "node:url";
import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { readData } from "./read-data.mjs";
import { loadReportModule } from "./load-report-module.mjs";
import { compactReport } from "./page-data.mjs";

const { report: exports, context } = await loadReportModule();
const { sorted, duration, comparisonText, comparisonIssue, downloadData, displayResult, outcomeLabel, lifecycleRows, workloadSection, workloadCommentary, LanguageReport, RowEvidence } = exports;
const detailsHtml = (row, reused, extra = {}) => renderToStaticMarkup(React.createElement(RowEvidence, {
  row: { ...row, measurementWarnings: row.result.warnings }, reused, comparator: 'native RE2', ...extra,
}));

const input = [{ id: "µs", ns: 1250 }, { id: "ns", ns: 950 }, { id: "timeout", ns: null }, { id: "ms", ns: 2000000 }];
assert.equal(sorted(input, { key: "ns", descending: false }, (row, key) => row[key]).map(row => row.id).join(","), "ns,µs,ms,timeout");
assert.equal(sorted(input, { key: "ns", descending: true }, (row, key) => row[key]).map(row => row.id).join(","), "ms,µs,ns,timeout");
assert.equal(duration(1250, true), "+1.25 µs");
assert.equal(duration(-0.25, true), "−0.25 ns");
assert.equal(comparisonText({ state: "compared", ratio: 1.01 }), "< 2% difference");
assert.equal(comparisonText({ state: "compared", ratio: .99 }), "< 2% difference");
assert.equal(comparisonText({ state: "compared", ratio: 1 }), "< 2% difference");
assert.equal(comparisonText({ state: "compared", ratio: 1.02 }), "2.0% slower");
assert.equal(comparisonText({ state: "compared", ratio: .98 }), "2.0% faster");
assert.equal(comparisonText({ state: "compared", ratio: 1.07 }), "7.0% slower");
assert.equal(comparisonText({ state: "compared", ratio: 1.8, deltaNs: 1.5 }), "1.80× slower");
assert.equal(comparisonText({ state: "did-not-finish" }), "did not finish");

const result = { state: "compared", candidateNs: 100, comparatorNs: 20, ratio: 5,
  minimumRatio: 4.9, maximumRatio: 5.1, deltaNs: 80, deltaNsPerByte: null, hosts: [], warnings: [] };
const row = { id: "single", caseId: "example", name: "Example", operation: "singleUseContains",
  model: "contains", population: "ordinary-scalar", family: "literal", language: "re2", platform: "c9g", memoryMode: "native", source: "language", inputBytes: 20, result };
const reused = { ...row, id: "reused", operation: "reusedContains", result: { ...result, deltaNs: -10, ratio: .5, candidateNs: 10, comparatorNs: 20 } };
assert.equal(lifecycleRows([row, reused])[0].breakEven, 9);
const earlyLead = lifecycleRows([{ ...row, result: { ...result, deltaNs: -10 } }, { ...reused, result }])[0];
assert.equal(earlyLead.breakEven, 1);
assert.match(earlyLead.reason, /slower on each reuse, so Regulator can fall behind/);
assert.equal(lifecycleRows([{ ...row, result: { ...result, warnings: ["variable"] } }, reused])[0].breakEven, null);
assert.throws(() => lifecycleRows([row]), /Missing reused lifecycle partner/);

const data = { schemaVersion: 2, sources: { currentLabel: "Test capture", currentCandidate: "abcdef123456", jdk: "JDK 25" },
  platforms: { c9g: "C9g", c8g: "C8g", c8i: "Intel" }, memoryModes: { native: "Native", safe: "Pure Java" },
  languages: { re2: { label: "RE2", comparator: "native RE2" }, java: { label: "Java regex", comparator: "JDK Pattern" }, trino: { label: "Trino regex", comparator: "Joni" }, like: { label: "LIKE", comparator: "Trino SQL LIKE" } },
  rows: [row, reused, { ...row, id: "compile", operation: "compile" }], methodology: ["Test method"], provenance: { candidate: "test" } };

// Each comparison is judged by its ratio and by Regulator's absolute gap: per input byte in the
// text-processing, literal-probe and stress sections, otherwise per call, as also when a row has no
// per-byte delta.
const { significance, rowSignificance, significanceTier, variantGain } = exports;
const { tieGap, clearGap, tieRatio, clearRatio } = significance;
const below = value => value * .999;
// Timings and host range follow from the ratio and the gap, as import derives them.
const loss = (changes, deltaNs, deltaNsPerByte, ratio = 1.5) => ({ ...reused, ...changes, result: { ...result, candidateNs: deltaNs * ratio / (ratio - 1),
  comparatorNs: deltaNs / (ratio - 1), ratio, minimumRatio: ratio, maximumRatio: ratio, deltaNs, deltaNsPerByte } });
const bulkLoss = (ns, ratio) => loss({ population: 'bulk-text', operation: 'execute', inputBytes: 1000 }, 1000 * ns, ns, ratio);
const everydayLoss = (ns, ratio) => loss({}, ns, ns / reused.inputBytes, ratio);
// A 10 ns loss over 1,000 bytes is a tie per byte and a clear loss per call.
const basisTier = { byte: 'tie', call: 'clear-loss' };
for (const [changes, basis] of [
  [{ population: 'bulk-text' }, 'byte'], [{ population: 'literal-probe' }, 'byte'],
  [{ population: 'diagnostics-and-stress' }, 'byte'], [{ population: 'bulk-text', caseId: 'unicode/codepoints/any-one' }, 'byte'],
  [{ population: 'ordinary-scalar' }, 'call'], [{ population: 'like', language: 'like' }, 'call'],
  [{ population: 'trino-operations', language: 'trino' }, 'call'], [{ population: 'specialized-patterns' }, 'call'],
]) {
  assert.equal(rowSignificance(loss({ operation: 'execute', ...changes }, 10, 10 / 1000)), basisTier[basis], JSON.stringify(changes));
}
assert.equal(rowSignificance(loss({ population: 'bulk-text', operation: 'execute', inputBytes: null }, 10, null)), basisTier.call);
// Any one tie condition makes a tie: a small gap, a ratio near 1, a host range or a ratio interval
// including 1. Clear needs both a large gap and a large ratio; every other win or loss is modest.
const tier = (lossOf, ratio, ns, changes = {}) => { const entry = lossOf(ns, ratio); return rowSignificance({ ...entry, result: { ...entry.result, ...changes } }); };
const interval = { method: 'hierarchical-bootstrap-v1', level: .95, ratioInterval: [1, 2.5], candidateIntervalNs: [99, 101],
  comparatorIntervalNs: [49, 51], forkMeanRangeNs: { candidate: null, comparator: null } };
for (const [actual, expected] of [
  [tier(bulkLoss, 2, 1), 'clear-loss'], [tier(bulkLoss, .5, -1), 'clear-win'],
  [tier(bulkLoss, 2, below(tieGap.byte)), 'tie'], [tier(bulkLoss, 2, tieGap.byte), 'modest-loss'],
  [tier(everydayLoss, 2, below(tieGap.call)), 'tie'], [tier(everydayLoss, .5, -below(tieGap.call)), 'tie'],
  [tier(bulkLoss, tieRatio[0], -1), 'tie'], [tier(bulkLoss, tieRatio[1], 1), 'tie'], [tier(bulkLoss, tieRatio[1] / below(1), 1), 'modest-loss'],
  [tier(bulkLoss, 2, 1, { minimumRatio: 1, maximumRatio: 2.5 }), 'tie'], [tier(bulkLoss, .5, -1, { minimumRatio: .4, maximumRatio: 1 }), 'tie'],
  [tier(bulkLoss, 2, 1, { uncertainty: interval }), 'tie'], [tier(bulkLoss, .5, -1, { uncertainty: { ...interval, ratioInterval: [.4, 1] } }), 'tie'],
  [tier(bulkLoss, clearRatio[0], -clearGap.byte), 'clear-win'], [tier(bulkLoss, clearRatio[1], clearGap.byte), 'clear-loss'],
  [tier(everydayLoss, clearRatio[1], clearGap.call), 'clear-loss'],
  [tier(bulkLoss, below(clearRatio[1]), 1), 'modest-loss'], [tier(bulkLoss, 2, below(clearGap.byte)), 'modest-loss'],
  [tier(everydayLoss, .5, -below(clearGap.call)), 'modest-win'], [tier(bulkLoss, .85, -1), 'modest-win'], [tier(everydayLoss, .85, -clearGap.call), 'modest-win'],
  // Timing warnings without an interval get no tier; with one, the interval decides.
  [tier(bulkLoss, 2, 1, { warnings: ['timing variable'] }), 'na'],
  [tier(bulkLoss, 2, 1, { warnings: ['timing variable'], uncertainty: { ...interval, ratioInterval: [1.5, 2.5] } }), 'clear-loss'],
  [significanceTier({ state: 'not-compatible' }, null), 'na'], [significanceTier({ state: 'did-not-finish' }, null), 'timeout'],
  // Gains between Regulator variants have no gap or host range; the ratio and its interval decide.
  [significanceTier(variantGain({ ...result, ratio: .5 }, { ...result, ratio: 1 }), null), 'clear-win'],
]) assert.equal(actual, expected);
// A tie names the conditions that held, in ns; no table converts a gap to instructions.
const tiedGap = tieGap.byte / 2;
const tiedRow = bulkLoss(tiedGap);
// Gaps round toward zero, so one just under the tie gap never reads as reaching it.
const nearTie = { ...bulkLoss(.0997), id: 'near-tie', caseId: 'near-tie', name: 'near-tie', model: 'count', workContract: 'public-find-count-v2' };
const gapHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: [{ ...tiedRow, id: 'bulk-loss',
  model: 'count', workContract: 'public-find-count-v2', result: { ...tiedRow.result, minimumRatio: .997, maximumRatio: 1.6 } }, nearTie] } }));
assert.doesNotMatch(gapHtml, /instruction|instr\/|class="measurement gap"/i);
assert.match(gapHtml, /class="comparison-row tie"/);
assert.ok(gapHtml.includes(`title="Tie: host ratio range 0.997–1.600× includes 1.0; gap ${tiedGap} ns/byte is under ${tieGap.byte} ns/byte. Regulator`));
assert.ok(gapHtml.includes(`gap 0.099 ns/byte is under ${tieGap.byte} ns/byte.`));
// A row at its own memory budget shows it beside its name; other rows show none.
const budgetHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: [{ ...nearTie, memoryBudgetBytes: 96 * 2 ** 20 }] } }));
assert.match(budgetHtml, /near-tie <span class="budget-pill" title="Every engine with a memory limit runs this row at a 96 MiB budget">96 MiB budget<\/span>/);
assert.doesNotMatch(gapHtml, /budget-pill/);

const releaseData = { ...data, platforms: { r9g: "R9g", r8g: "R8g", r8i: "R8i" },
  rows: data.rows.map(row => ({ ...row, platform: "r9g" })) };
assert.deepEqual(Array.from(exports.cpuOrder(releaseData)), ["r9g", "r8g", "r8i"]);
const releaseHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: releaseData }));
assert.match(releaseHtml, /R9g/);
assert.match(releaseHtml, /R8i/);
assert.doesNotMatch(releaseHtml, />C9g</);
const currentData = { ...releaseData, platforms: { r9g: "R9g", r8i: "R8i" } };
assert.deepEqual(Array.from(exports.cpuOrder(currentData)), ["r9g", "r8i"]);
const currentHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: currentData }));
assert.doesNotMatch(currentHtml, /R8g/);
assert.doesNotMatch(currentHtml, /Rust regex/);
const rustData = { ...currentData, languages: { ...currentData.languages, rust: { label: "Rust regex", comparator: "Rust regex crate" } } };
assert.deepEqual(Array.from(exports.languageOrder(rustData)), ["rust", "re2", "java", "trino", "like"]);
// A report with Rust opens on Rust.
const rustHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: rustData }));
assert.match(rustHtml, /About these results/);
assert.match(rustHtml, /https:\/\/github\.com\/airlift\/regulator\/blob\/main\/docs\/benchmarks\/HOW_WE_MEASURE\.md/);
assert.match(rustHtml, /https:\/\/github\.com\/airlift\/regulator\/blob\/main\/README\.md/);
assert.match(rustHtml, /https:\/\/github\.com\/airlift\/regulator\/blob\/main\/docs\/reference\/languages\/RUST_REGEXP\.md/);
assert.match(rustHtml, /Regulator vs Rust regex crate/);
assert.match(rustHtml, /Regulator receives input bytes as Slice values\./);
assert.match(rustHtml, /eligible DFAs can store an optional table of transition pointers off heap\. Pure Java uses a Java array for that table\. The other transition tables stay on the heap in both modes\./);
assert.match(rustHtml, /For bulk workloads, the crate uses its bytes API and Regulator uses byte mode if the source pattern disables Unicode or the input is invalid UTF-8\. Otherwise the crate receives the same bytes as str\. UTF-8 validation happens before timing\./);
const publishedReleaseHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: {
  ...releaseData, sources: { ...releaseData.sources, currentLabel: "Regulator 1.0 results", releaseVersion: "1.0" },
} }));
assert.match(publishedReleaseHtml, /<h1 class="release-title">Regulator 1.0 benchmarks<\/h1>/);
assert.match(publishedReleaseHtml, /class="source-line">JDK 25/);
assert.doesNotMatch(publishedReleaseHtml, /snapshot-badge|Regulator 1.0 results/);
assert.doesNotMatch(publishedReleaseHtml, /Engine abcdef/);
assert.doesNotMatch(publishedReleaseHtml, /Preliminary results\./);
assert.equal(exports.summaryRatios(releaseData).re2.everyday, exports.summaryRatios(data).re2.everyday);

// README columns give each eligible row equal weight and use the same
// classification and equivalent-work checks as the report tables.
const summaryRow = (family, ratio, changes = {}) => ({ ...reused, family,
  result: { ...result, ratio }, ...changes });
const summaryRows = [
  ...Array.from({ length: 10 }, () => summaryRow("many", 0.1)),
  summaryRow("middle", 2), summaryRow("last", 4),
  summaryRow("text", 0.25, { population: "bulk-text", operation: "execute" }),
  summaryRow("text", 0.75, { population: "bulk-text", operation: "execute" }),
];
const assertRatio = (actual, expected) => assert.ok(Math.abs(actual / expected - 1) < 1e-12, `${actual} != ${expected}`);
assertRatio(exports.summaryRatios({ ...data, rows: summaryRows }).re2.everyday, Math.pow(0.1 ** 10 * 2 * 4, 1 / 12));
assertRatio(exports.summaryRatios({ ...data, rows: summaryRows }).re2.textProcessing, Math.sqrt(0.25 * 0.75));
assert.deepEqual(exports.summaryRatios({ ...data, rows: summaryRows.map(row => ({ ...row, family: "one" })) }),
  exports.summaryRatios({ ...data, rows: summaryRows }), "Collection labels do not change the weighting");
const uncertain = summaryRow("variation", 0.5, { result: { ...result, ratio: 0.5,
  warnings: ["Hosts disagree about which engine is faster"] } });
assert.equal(comparisonText(uncertain.result), "no consistent winner");
// Valid variable measurements still contribute to descriptive summaries.
assertRatio(exports.summaryRatios({ ...data, rows: [uncertain] }).re2.everyday, 0.5);
assertRatio(exports.summaryRatios({ ...data, rows: [uncertain, summaryRow("other", 2)] }).re2.everyday, 1);
assertRatio(exports.summaryRatios({ ...data, rows: [1e200, 1e200, 1e-200, 1e-200]
  .map(ratio => summaryRow("range", ratio)) }).re2.everyday, 1);
const excluded = [
  { platform: "c8i" }, { memoryMode: "safe" }, { operation: "singleUseContains" },
  { operation: "compile" }, { operation: "reusedFind" }, { population: "diagnostics-and-stress" },
  { population: "bulk-text", caseId: "unicode/codepoints/any-one", operation: "execute" },
  { population: "bulk-text", caseId: "captures/contiguous-letters", operation: "execute" },
  { population: "bulk-text", caseId: "imported/sherlock/repeated-class-negation", operation: "execute" },
  { population: "bulk-text", operation: "execute", model: "count", workContract: "obsolete" },
  { result: { ...result, state: "did-not-finish", ratio: 0.001 } },
  { result: { ...result, state: "not-compatible", ratio: 0.001 } },
  ...[0, -1, NaN, Infinity].map(ratio => ({ result: { ...result, ratio } })),
].map(changes => summaryRow("excluded", 0.001, changes));
assert.deepEqual(exports.summaryRatios({ ...data, rows: [...summaryRows, ...excluded] }),
  exports.summaryRatios({ ...data, rows: summaryRows }));
const reclassified = summaryRow("text", 0.25, { caseId: "reported/i787-keywords/ascii",
  population: "diagnostics-and-stress", operation: "execute" });
assert.equal(exports.summaryRatios({ ...data, rows: [reclassified] }).re2.textProcessing, 0.25);
const likeSummaryRows = [
  summaryRow("LIKE", 0.25, { language: "like", population: "like", operation: "matches", caseId: "trino-like/ANY_ASCII" }),
  summaryRow("LIKE", 0.25, { language: "like", population: "like", operation: "matches", caseId: "trino-like/PREFIX_LARGE" }),
  summaryRow("Optional Trino DFA matcher", 0.75, { language: "like", population: "diagnostics-and-stress", operation: "matches",
    caseId: "trino-like/ANY_ASCII/optimized", comparator: "Trino DFA" }),
  summaryRow("LIKE", 100, { language: "like", population: "like", operation: "matches", caseId: "trino-like/ORDERED_DENSE_FALSE" }),
];
const likeSummary = exports.summaryRatios({ ...data, rows: likeSummaryRows }).like;
assertRatio(likeSummary.everyday, Math.cbrt(0.25 * 0.25 * 0.75));
assert.equal(likeSummary.textProcessing, null);
assert.equal(exports.summaryRatios({ ...data, rows: [] }).java.everyday, null);
// The language comparison relates Regulator's own time in each regex language to its Rust language
// on the same workload; reports without Rust have no comparison.
const ownTime = (language, caseId, candidateNs, changes = {}) => ({ ...reused, language, caseId, platform: "r9g",
  result: { ...result, candidateNs }, ...changes });
const bulkTime = (language, caseId, candidateNs) => ownTime(language, caseId, candidateNs, { population: "bulk-text", operation: "execute" });
const comparisonRows = [
  ...[1, 1.1, 1.2, 1.3, 2].flatMap((ratio, index) => [ownTime("rust", `case-${index}`, 10), ownTime("re2", `case-${index}`, 10 * ratio)]),
  ...[.5, 1, 4].flatMap((ratio, index) => [bulkTime("rust", `text-${index}`, 10), bulkTime("re2", `text-${index}`, 10 * ratio)]),
  // Each operation joins with Rust's time for that operation.
  ownTime("rust", "case-0", 40, { operation: "reusedCount" }), ownTime("re2", "case-0", 40, { operation: "reusedCount" }),
  ownTime("re2", "no-rust-workload", 1000), ownTime("re2", "case-0", 1000, { memoryMode: "safe" }),
];
const languageComparison = exports.languageComparison({ ...rustData, rows: comparisonRows });
assert.deepEqual(Array.from(Object.keys(languageComparison)), ["re2", "java", "trino"]);
assertRatio(languageComparison.re2.everyday.r9g.geometricMean, Math.pow(1.1 * 1.2 * 1.3 * 2, 1 / 6));
// Percentiles interpolate linearly between the nearest ranks.
assertRatio(languageComparison.re2.everyday.r9g.p10, 1);
assertRatio(languageComparison.re2.everyday.r9g.p90, 1.65);
assert.equal(languageComparison.re2.everyday.r8i, null);
assertRatio(languageComparison.re2.textProcessing.geometricMean, Math.cbrt(2));
assertRatio(languageComparison.re2.textProcessing.median, 1);
assert.equal(languageComparison.java.textProcessing, null);
assert.equal(Object.keys(exports.languageComparison({ ...currentData, rows: comparisonRows })).length, 0);
assert.throws(() => exports.languageComparison({ ...rustData, rows: [...comparisonRows, ownTime("rust", "case-1", 5)] }), /Duplicate rust r9g/);
const html = renderToStaticMarkup(React.createElement(LanguageReport, { data }));
assert.match(html, /Regex pattern lifecycle/);
// Results collected before the find operation list each everyday workload's find after its other operations,
// with no times and no ratio, as not measured yet; measured results show their own.
const everydaySection = page => page.split('<h2>Everyday regex operations</h2>')[1].split('</section>')[0];
const unmeasuredFind = everydaySection(html).split('<tr').at(-1);
assert.match(unmeasuredFind, /Example<small>find<\/small>/);
assert.match(unmeasuredFind, /<td class="measurement"><\/td><td class="measurement"><\/td><td class="measurement"><span class="scan-result na" title="Not measured yet: these results were collected before the find operation.">not measured yet<\/span><\/td><td class="measurement delta"><\/td>/);
const measuredFind = everydaySection(renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: [...data.rows, { ...reused, id: "find", operation: "reusedFind" }] } })));
assert.doesNotMatch(measuredFind, /not measured yet/);
assert.match(measuredFind, /Example<small>find<\/small>.*2.00× faster/s);
assert.doesNotMatch(html, /<h2>Pattern construction/);
assert.ok(downloadData(data).rows.some(entry => entry.operation === 'compile'));
assert.doesNotMatch(html, /row-evidence-body/);
assert.match(detailsHtml(row, reused), /Compile the pattern, then test one input/);
assert.match(detailsHtml(row, reused), /reusing a warmed pattern/);
// A row at its own memory budget names it, and the compact page keeps it.
const budgeted = { ...reused, memoryBudgetBytes: 96 * 2 ** 20 };
assert.match(detailsHtml(budgeted), /uses a 96 MiB memory budget for compilation and execution/);
assert.doesNotMatch(detailsHtml(reused), /Memory budget/);
assert.equal(compactReport({ ...data, rows: [budgeted] }, exports).rows[0].memoryBudgetBytes, 96 * 2 ** 20);
// A compile sibling is a diagnostic row, off the page; the download keeps its budget.
assert.equal(downloadData({ ...data, rows: [{ ...budgeted, operation: "compile" }] }).rows[0].memoryBudgetBytes, 96 * 2 ** 20);
assert.equal(exports.budgetLabel(72 * 2 ** 20), "72 MiB");
assert.doesNotMatch(html, /Single-use measurements|Multi-use measurements/);
assert.match(html, /type="checkbox"/);
assert.match(html, /Pure Java/);
assert.ok(html.indexOf(">C9g<") < html.indexOf(">C8g<"));
assert.match(html, /aria-sort="none"/);
assert.match(html, /\+80.00 ns/);
assert.doesNotMatch(html.match(/<nav.*?<\/nav>/s)[0], /vs |native RE2|JDK Pattern|Joni/);
assert.match(html, /<h2 class="comparison-heading">Regulator vs native RE2<\/h2>/);
assert.match(html, /<p>Regulator receives input bytes as Slice values\.<\/p><p>Native RE2 receives the same bytes\.<\/p>/);
assert.doesNotMatch(html, /Execution timings reuse compiled patterns/);
assert.doesNotMatch(html, /report-toolbar|type="search"|Find a workload|Lower time is better|Within 2% is blue/);
assert.doesNotMatch(html, /Measurement method and source identity|Test method/);
assert.equal(downloadData(data).methodology, data.methodology);
assert.equal(downloadData(data).provenance, data.provenance);

const groupingCases = [
  ['captures/contiguous-letters', 'bulk-text', 'diagnostic-only'],
  ['grep/every-line', 'bulk-text', 'diagnostic-only'],
  ['wild/dot-star-capture/rust-src-tools', 'bulk-text', 'diagnostic-only'],
  ['reported/i787-keywords/opt-ascii', 'diagnostics-and-stress', 'diagnostic-only'],
  ['unicode/codepoints/any-one', 'bulk-text', 'synthetic-stress'],
  ['unicode/codepoints/any-all', 'bulk-text', 'synthetic-stress'],
  ['unicode/codepoints/letters-one', 'bulk-text', 'synthetic-stress'],
  ['unicode/codepoints/contiguous-greek', 'bulk-text', 'synthetic-stress'],
  ['unicode/overlapping-words/ascii', 'bulk-text', 'synthetic-stress'],
  ['unicode/overlapping-words/english', 'bulk-text', 'synthetic-stress'],
  ['unicode/overlapping-words/russian', 'bulk-text', 'synthetic-stress'],
  ['reported/i787-keywords/ascii', 'diagnostics-and-stress', 'bulk-text'],
  ['imported/leipzig/certain-long-strings-ending-x', 'bulk-text', 'diagnostics-and-stress'],
  ['imported/sherlock/repeated-class-negation', 'bulk-text', 'diagnostics-and-stress'],
  ['reported/i13-subset-regex/original-ascii', 'diagnostics-and-stress', 'diagnostics-and-stress'],
  ['curated/05-lexer-veryl/single', 'bulk-text', 'bulk-text'],
  ['wild/ruff/noqa', 'bulk-text', 'bulk-text'],
  ['wild/caddy/caddy', 'bulk-text', 'bulk-text'],
  ['wild/bibleref/short', 'bulk-text', 'bulk-text'],
  ['curated/12-dictionary/single', 'bulk-text', 'bulk-text'],
  ['curated/09-aws-keys/full', 'bulk-text', 'bulk-text'],
  ['unicode/word/boundary-any-english', 'bulk-text', 'bulk-text'],
  ['imported/sherlock/holmes-coword-watson', 'bulk-text', 'bulk-text'],
];
const groupingRows = groupingCases.map(([caseId, population]) => ({ ...reused, id: caseId, caseId, name: caseId,
  source: 'fixture', operation: 'execute', population, model: 'count', family: 'reported-regression' }));
for (const [index, [, , expected]] of groupingCases.entries()) {
  for (const state of ['compared', 'not-compatible', 'did-not-finish']) {
    assert.equal(workloadSection({ ...groupingRows[index], result: { ...result, state } }), expected);
  }
}
const groupedData = { ...data, rows: [...data.rows, ...groupingRows,
  { ...reused, id: 'external-compile', name: 'external-compile', operation: 'compile', population: 'compilation' },
  { ...reused, id: 'trino-operation', name: 'trino-operation', population: 'trino-operations' }] };
const groupedHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: groupedData }));
const headings = [...groupedHtml.matchAll(/<h2>(.*?)<\/h2>/g)].map(match => match[1]);
assert.deepEqual(headings, ['Everyday regex operations', 'Regex pattern lifecycle', 'Trino regex operations',
  'Text processing workloads', 'Adversarial and stress workloads', 'Measurement notes']);
const textSection = groupedHtml.split('<h2>Text processing workloads</h2>')[1].split('</section>')[0];
const stressSection = groupedHtml.split('<h2>Adversarial and stress workloads</h2>')[1].split('</section>')[0];
for (const [caseId, , expected] of groupingCases) {
  assert.equal(textSection.includes(caseId), expected === 'bulk-text', caseId);
  assert.equal(stressSection.includes(caseId), ['synthetic-stress', 'diagnostics-and-stress'].includes(expected), caseId);
  if (expected === 'diagnostic-only') assert.ok(!groupedHtml.includes(caseId), caseId);
}
assert.match(stressSection, /<details class="diagnostic-group"><summary>Synthetic stress/);
assert.doesNotMatch(groupedHtml, /Compiler stress|external-compile/);
const groupedDownload = downloadData(groupedData);
assert.equal(groupedDownload.rows.length, groupedData.rows.length);
assert.ok(groupedDownload.rows.every((entry, index) => entry.result === groupedData.rows[index].result
  && entry.population === groupedData.rows[index].population
  && entry.reportSection === workloadSection(groupedData.rows[index])));

// Literal-probe pairs show both comparator ratios and the host-normalized tuned gain.
const probe = (caseId, family, candidateNs, ratio) => ({ ...reused, id: `language-bulk/${caseId}/execute`, caseId, name: caseId,
  operation: 'execute', model: 'count', population: 'literal-probe', family, inputBytes: 1000, workContract: 'public-find-count-v2',
  result: { ...result, candidateNs, comparatorNs: candidateNs / ratio, ratio, minimumRatio: ratio, maximumRatio: ratio,
    deltaNs: candidateNs - candidateNs / ratio, deltaNsPerByte: (candidateNs - candidateNs / ratio) / 1000 } });
const probeRows = [probe('literal-probe/nginx-mozilla', 'uniform', 300, 1.5), probe('literal-probe/nginx-mozilla/tuned', 'sampled-log-lines', 100, .5)];
const [probePair] = exports.literalProbeRows(probeRows);
assert.equal(probePair.distribution, 'Learned from sample logs');
assertRatio(probePair.gain.ratio, 1 / 3);
assert.throws(() => exports.literalProbeRows([probeRows[0]]), /Missing tuned literal-probe partner/);
assert.throws(() => exports.literalProbeRows([probeRows[1]]), /Missing default literal-probe partner/);
assert.equal(exports.variantGain(probeRows[1].result, { ...result, state: 'did-not-finish', reason: 'timeout' }).state, 'did-not-finish');
const probeHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...groupedData, rows: [...groupedData.rows, ...probeRows] } }));
const probeHeadings = [...probeHtml.matchAll(/<h2>(.*?)<\/h2>/g)].map(match => match[1]);
assert.equal(probeHeadings.indexOf('Literal probe distributions'), probeHeadings.indexOf('Text processing workloads') + 1);
const probeSection = probeHtml.split('<h2>Literal probe distributions</h2>')[1].split('</section>')[0];
assert.match(probeSection, /Mozilla\/5.0 · nginx access log/);
assert.match(probeSection, /1.50× slower<\/span><\/td><td class="measurement">.*2.00× faster<\/span><\/td><td class="measurement">.*3.00× faster/s);
assert.doesNotMatch(probeSection, /gap/i);
assert.doesNotMatch(probeHtml.split('<h2>Text processing workloads</h2>')[1].split('</section>')[0], /literal-probe/);
assert.deepEqual(exports.summaryRatios({ ...data, rows: [...summaryRows, ...probeRows] }), exports.summaryRatios({ ...data, rows: summaryRows }));
assert.equal(exports.displayedMeasurements(probeRows).length, 2);
// Two ratios that each include parity cannot add up to a clear tuned gain.
const uncertainProbe = (row, ratioInterval) => ({ ...row, result: { ...row.result, uncertainty: { method: 'hierarchical-bootstrap-v1', level: .95, ratioInterval,
  candidateIntervalNs: [row.result.candidateNs * .99, row.result.candidateNs * 1.01], comparatorIntervalNs: [row.result.comparatorNs * .99, row.result.comparatorNs * 1.01],
  forkMeanRangeNs: { candidate: null, comparator: null } } } });
const uncertainProbeRows = [uncertainProbe(probe('literal-probe/nginx-mozilla', 'uniform', 100, 1), [.5, 1.5]),
  uncertainProbe(probe('literal-probe/nginx-mozilla/tuned', 'sampled-log-lines', 50, .5), [.2, 1.2])];
const uncertainProbeHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...groupedData, rows: [...groupedData.rows, ...uncertainProbeRows] } }));
assert.match(uncertainProbeHtml, /divided by default ratio: 0.5000×. Conservative interval 0.1333 to 2.4000×."><span class="tier-symbol" role="img" aria-label="Tie">≈<\/span>no clear difference</);

const partial = { state: 'did-not-finish', reason: 'comparator: execution exceeded 30 s on 2 attempts', warnings: [],
  hosts: [80, 100, 120].map((ns, index) => ({ instanceId: `host-${index}`, replica: index + 1,
    candidate: { state: 'compared', medianNs: ns }, comparator: { state: 'did-not-finish' } })) };
assert.equal(displayResult(partial).candidateNs, 100);
assert.equal(displayResult(partial).comparatorNs, undefined);
assert.equal(displayResult({ ...partial, deltaNs: 10, ratio: .5 }).deltaNs, undefined);
assert.equal(displayResult({ ...partial, deltaNs: 10, ratio: .5 }).ratio, undefined);
assert.equal(outcomeLabel(partial, 'Joni'), 'Joni did not finish');
const reversedPartial = { ...partial, hosts: partial.hosts.map(host => ({ ...host, candidate: host.comparator, comparator: host.candidate })) };
assert.equal(displayResult(reversedPartial).comparatorNs, 100);
assert.equal(displayResult(reversedPartial).candidateNs, undefined);
assert.equal(outcomeLabel(reversedPartial, 'Joni'), 'Regulator did not finish');
const incompatiblePartial = { ...partial, state: 'not-compatible', hosts: partial.hosts.map(host => ({ ...host, comparator: { state: 'not-compatible' } })) };
assert.equal(outcomeLabel(incompatiblePartial, 'Joni'), 'Joni not compatible');
assert.equal(outcomeLabel({ ...incompatiblePartial, hosts: incompatiblePartial.hosts.map(host => ({ ...host, candidate: { state: 'not-compatible' } })) }, 'Joni'), 'Neither engine is compatible');
assert.equal(displayResult({ ...partial, hosts: [partial.hosts[0], reversedPartial.hosts[0]] }).candidateNs, undefined);
assert.equal(displayResult({ ...partial, hosts: [] }).candidateNs, undefined);
const partialHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: [{ ...reused, result: partial }] } }));
assert.match(partialHtml, /<td class="measurement">100.00 ns<\/td><td class="measurement"><\/td>/);
assert.match(partialHtml, /native RE2 did not finish/);
assert.match(detailsHtml({ ...reused, result: partial }), /execution exceeded 30 s/);
assert.doesNotMatch(partialHtml, /class="outcome-reason"/);
assert.match(partialHtml, /class="measurement delta"><\/td>/);

context.window = { location: { hash: '#language=like&cpu=c9g&memory=native' } };
const likeRows = ['singleUse', 'matches', 'compile'].map(operation => ({ ...row, id: operation, operation, language: 'like', population: 'like' }));
const likeHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: likeRows } }));
assert.match(likeHtml, /LIKE pattern lifecycle/);
assert.doesNotMatch(likeHtml, /<h2>Pattern construction/);
assert.doesNotMatch(likeHtml, /reused match|<small>single use/);
const likeColorHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: likeRows.map(entry => ({
  ...entry, result: { ...entry.result, ratio: 1.8, minimumRatio: 1.8, maximumRatio: 1.8, deltaNs: 15, warnings: [] },
})) } }));
assert.match(likeColorHtml, /class="scan-result clear-loss"[^>]*><span class="tier-symbol"[^>]*>▼<\/span>1.80× slower/);
assert.match(likeColorHtml, /class="measurement delta clear-loss">\+15.00 ns/);
assert.doesNotMatch(likeColorHtml.split('<h2>Measurement notes</h2>')[0], /class="scan-result tie"|class="measurement delta tie"/);
assert.doesNotMatch(likeColorHtml, /Gap \(instructions\)|class="measurement gap"/);
// A gap under the tie gap makes both lifecycle deltas ties, whatever the ratio.
const likeTieHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: likeRows.map(entry => ({
  ...entry, result: { ...entry.result, ratio: 1.8, minimumRatio: 1.8, maximumRatio: 1.8, deltaNs: 1.5, warnings: [] },
})) } }));
assert.equal(likeTieHtml.match(/class="measurement delta tie"/g).length, 2);
const dfaRows = likeRows.map(entry => ({ ...entry, caseId: 'trino-like/ANY_ASCII', name: 'ANY_ASCII' }));
const enabled = { ...dfaRows[1], id: 'optimized', caseId: 'trino-like/ANY_ASCII/optimized', population: 'diagnostics-and-stress', comparator: 'Trino DFA', result: { ...result, ratio: 0.125 } };
const dfaLifecycle = lifecycleRows([...dfaRows, enabled]);
assert.equal(dfaLifecycle.length, 2);
assert.equal(dfaLifecycle[0].name, 'ANY_ASCII · DFA disabled');
assert.equal(dfaLifecycle[1].name, 'ANY_ASCII · DFA enabled');
assert.equal(dfaLifecycle[1].single, undefined);
assert.equal(dfaLifecycle[1].breakEven, null);
assert.equal(dfaLifecycle[1].reused.result.ratio, 0.125);
assert.equal(workloadSection(enabled), 'like');
assert.equal(workloadSection({ ...enabled, caseId: 'trino-like/EXACT_MATCH/optimized' }), 'diagnostic-only');
const dfaHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: [...dfaRows, enabled] } }));
assert.doesNotMatch(dfaHtml, /Adversarial|reused match|<small>single use/);
const enabledHtml = dfaHtml.match(/<tr><td><details[^]*?ANY_ASCII · DFA enabled[^]*?<\/tr>/)[0].split('ANY_ASCII · DFA enabled')[1];
assert.match(enabledHtml, /<td class="measurement"><\/td><td class="measurement delta "><\/td>/);
assert.doesNotMatch(dfaHtml, /break-even/i);
assert.match(detailsHtml(enabled, enabled, { missingSingle: true }), /Single-use timings were not collected/);
const enabledSingle = { ...dfaRows[0], id: 'optimized-single', caseId: enabled.caseId };
const completeDfaLifecycle = lifecycleRows([...dfaRows, enabled, enabledSingle]);
assert.equal(completeDfaLifecycle.length, 2);
assert.equal(completeDfaLifecycle[1].single.id, 'optimized-single');
const expectedLikeOrder = ['PREFIX_LARGE', 'SUFFIX_LARGE', 'EXACT_MATCH', 'CONTAINS_LATE', 'CONTAINS_ABSENT',
  'ORDERED_LATE', 'MIXED_LATE', 'MIXED_ABSENT', 'WILDCARD_CHAIN', 'ANY_ASCII', 'ANY_ASCII/optimized',
  'ANY_MULTIBYTE', 'ANY_MULTIBYTE/optimized', 'ORDERED_DENSE_FALSE'];
const shuffledLikeRows = [...expectedLikeOrder].reverse().flatMap(scenario => ['matches', 'singleUse'].map(operation => ({
  ...likeRows[0], id: `${scenario}/${operation}`, caseId: `trino-like/${scenario}`, name: scenario, operation,
})));
const orderedLike = lifecycleRows(shuffledLikeRows);
assert.equal(orderedLike.map(entry => entry.reused.caseId).join(','), expectedLikeOrder.map(scenario => `trino-like/${scenario}`).join(','));
assert.equal(shuffledLikeRows[0].caseId, 'trino-like/ORDERED_DENSE_FALSE');
const orderedLikeHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: shuffledLikeRows } }));
assert.ok(orderedLikeHtml.indexOf('prefix, 6 bytes') < orderedLikeHtml.indexOf('suffix, 6 bytes'));
assert.ok(orderedLikeHtml.indexOf('ANY_MULTIBYTE · DFA enabled') < orderedLikeHtml.indexOf('ordered dense false · stress test'));
assert.equal(sorted(orderedLike, { key: 'name', descending: false }, entry => entry.name)[0].name, 'ANY_ASCII · DFA disabled');
const regexOrder = lifecycleRows(shuffledLikeRows.map(entry => ({ ...entry, language: 'java' })));
assert.equal(regexOrder[0].reused.caseId, 'trino-like/ORDERED_DENSE_FALSE');
delete context.window;

// Each compiled pattern is one row: uncompiled and compiled times, each against the comparator, and the
// compiled gain over uncompiled with host speed cancelled. Regular-engine rows stay in the data but not on the page.
// Rows are shaped as the baseline import emits them, each variant with gain warnings over every earlier one.
const specializedSuites = { re2: ['re2-specialized-patterns', 're2-specialized'], java: ['java-specialized-patterns', 'java-specialized'],
  trino: ['trino-specialized-patterns', 'trino-specialized'], like: ['trino-like-specialized', 'trino-like-specialized'], rust: ['rust-specialized-patterns', 'rust-specialized'] };
const specialized = (language, workload, operation, variant, candidateNs, ratio, ratioInterval, gains, candidateUncertainty = .01) => {
  const [suite, prefix] = specializedSuites[language];
  return { ...reused, id: `baseline/${suite}/${workload}${language === 'like' ? '' : `/${operation}`}${variant}`, caseId: `${prefix}/${workload}${variant}`, name: workload,
    operation, model: operation, language, population: 'specialized-patterns', family: 'Specialized engine and compiler', source: 'baseline', inputBytes: null,
    ...(Object.keys(gains).length ? { variantGainWarnings: gains } : {}),
    result: { ...result, candidateNs, comparatorNs: candidateNs / ratio, ratio, minimumRatio: ratio, maximumRatio: ratio, deltaNs: candidateNs - candidateNs / ratio,
      uncertainty: { method: 'hierarchical-bootstrap-v1', level: .95, ratioInterval,
        candidateIntervalNs: [candidateNs * (1 - candidateUncertainty), candidateNs * (1 + candidateUncertainty)],
        comparatorIntervalNs: [candidateNs / ratio * .99, candidateNs / ratio * 1.01], forkMeanRangeNs: { candidate: null, comparator: null } } } };
};
const specializedVariants = (language, workload, operation, variants) => {
  const rows = [];
  for (const [variant, candidateNs, ratio, ratioInterval, candidateUncertainty] of variants) {
    rows.push(specialized(language, workload, operation, variant, candidateNs, ratio, ratioInterval, Object.fromEntries(rows.map(earlier => [earlier.id, []])), candidateUncertainty));
  }
  return rows;
};
// Compiled code has its own Joni measurement: its gain divides comparator-relative ratios (0.2 / 2), not raw times (50 / 400).
const trinoSpecialized = specializedVariants('trino', 'url-host', 'extract',
  [['/regular-engine', 400, 2, [1.8, 2.2], .4], ['', 200, 1, [.9, 1.1], .2], ['/generated', 50, .2, [.15, .25], .3]]);
const likeSpecialized = specializedVariants('like', 'Q02_TYPE_BRASS', 'matches', [['', 100, .5, [.4, .6]], ['/generated', 50, .25, [.2, .3]]])
  .map(entry => ({ ...entry, workload: { pattern: '%BRASS', description: 'Matches part types that end in BRASS.', columnRows: 16384,
    inputDescription: 'Each operation scans the first 16,384 rows of TPC-H part.type at scale factor 1.' } }));
assert.throws(() => exports.specializedPatternRows([trinoSpecialized[2]]), /Missing uncompiled partner/);
assert.equal(exports.displayedMeasurements(trinoSpecialized).length, 2);
// The two shown variants share one Joni measurement, which the quality summary counts once.
assert.equal(exports.qualityDistribution(exports.displayedMeasurements(trinoSpecialized), 'candidate').count, 2);
assert.equal(exports.qualityDistribution(exports.displayedMeasurements(trinoSpecialized), 'comparator').count, 1);
assert.deepEqual(exports.summaryRatios({ ...data, rows: [...likeSummaryRows, ...likeSpecialized] }).like, likeSummary);
const specializedPage = (language, rows, pageData = data) => {
  context.window = { location: { hash: `#language=${language}&cpu=c9g&memory=native` } };
  let html;
  try {
    html = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...pageData, rows } }));
  } finally {
    delete context.window;
  }
  const section = html.split('<h2>Compiled patterns</h2>')[1]?.split('</section>')[0];
  return { headings: [...html.matchAll(/<h2>(.*?)<\/h2>/g)].map(match => match[1]), section,
    columns: section && [...section.matchAll(/<button type="button" class="sort-button"[^>]*>(.*?)<span/g)].map(match => match[1]) };
};
const regular = /regular/i;
// A second operation on one workload keeps its own row.
const replaceSpecialized = specializedVariants('trino', 'url-host', 'replace',
  [['/regular-engine', 300, 1, [.9, 1.1]], ['', 300, 1, [.9, 1.1]], ['/generated', 450, 1.5, [1.4, 1.6]]]);
const trinoPage = specializedPage('trino', [...data.rows, ...data.rows.map(entry => ({ ...entry, id: `trino-${entry.id}`, language: 'trino' })), ...trinoSpecialized, ...replaceSpecialized]);
assert.deepEqual(trinoPage.headings, ['Everyday regex operations', 'Compiled patterns', 'Regex pattern lifecycle', 'Measurement notes']);
assert.deepEqual(trinoPage.columns, ['Pattern / operation', 'Joni', 'Uncompiled', 'Compiled',
  'Uncompiled vs Joni', 'Compiled vs uncompiled', 'Compiled vs Joni']);
assert.match(trinoPage.section, /url-host<small>extract<\/small>.*200.00 ns.*200.00 ns.*50.00 ns.*no clear difference.*5.00× faster.*5.00× faster/s);
assert.equal(trinoPage.section.split('<tbody>')[1].match(/<tr>/g).length, 2);
assert.match(trinoPage.section, /Compiled ratio divided by uncompiled ratio: 0.2000×. Conservative interval 0.1364 to 0.2778×./);
assert.match(trinoPage.section, /Each pattern runs in its own JVM, and the benchmark binds the compiled pattern as a constant at its call site, as a query engine such as Trino binds a constant pattern\. This favors JIT inlining\. Calls that switch between patterns may see less benefit\./);
assert.doesNotMatch(trinoPage.section, regular);
// Each variant's time carries its own uncertainty marker; the regular engine's is not shown.
assert.doesNotMatch(trinoPage.section, /400.00 ns|40.0%/);
assert.match(trinoPage.section, /200.00 ns<sup><button[^>]*title="Regulator timing uncertainty: 20.0%. Exceeds 5%."/);
assert.match(trinoPage.section, /50.00 ns<sup><button[^>]*title="Regulator timing uncertainty: 30.0%. Exceeds 5%."/);
assert.equal(trinoPage.section.match(/quality-marker/g).length, 2);
assert.equal(specializedPage('re2', [...data.rows, ...trinoSpecialized]).section, undefined);
const likePage = specializedPage('like', compactReport({ ...data, rows: [...likeRows, ...likeSpecialized] }, exports).rows);
assert.deepEqual(likePage.headings, ['Compiled patterns', 'LIKE pattern lifecycle', 'Measurement notes']);
assert.deepEqual(likePage.columns, ['Pattern', 'Trino SQL LIKE', 'Uncompiled', 'Compiled', 'Uncompiled vs Trino SQL LIKE', 'Compiled vs uncompiled', 'Compiled vs Trino SQL LIKE']);
assert.match(likePage.section, /Compiled ratio divided by uncompiled ratio: 0.5000×. Conservative interval 0.3333 to 0.7500×./);
assert.doesNotMatch(likePage.section, /reused match/);
assert.doesNotMatch(likePage.section, regular);
// Each LIKE time scans many column rows, not one input.
assert.match(likePage.section, /Each time scans the first 16,384 rows of a TPC-H column\./);
const likeDetails = renderToStaticMarkup(React.createElement(RowEvidence, { row: likeSpecialized[0], comparator: 'Trino SQL LIKE' }));
assert.match(likeDetails, /Count the rows of one column that match a warmed LIKE pattern\..*first 16,384 rows of TPC-H part.type/s);
assert.doesNotMatch(likeDetails, /one complete input/);
// Every regex language whose catalog rows the import accepts gets the section with its own comparator and variants.
const withRust = { ...data, languages: { ...data.languages, rust: { label: 'Rust regex', comparator: 'Rust regex crate' } } };
// Only Trino's API has an extractAll call that returns a Slice list; the other languages' rows loop over a matcher.
const extractAllDetails = (language, comparator) => renderToStaticMarkup(React.createElement(RowEvidence, {
  row: specialized(language, 'query-parameter-names', 'extractAll', '', 100, .5, [.4, .6], {}), comparator }));
assert.match(extractAllDetails('trino', 'Joni'), /every match into a Slice list/);
for (const [language, comparator] of [['re2', 'native RE2'], ['java', 'JDK Pattern'], ['rust', 'Rust regex crate']]) {
  const page = specializedPage(language, [...data.rows.map(entry => ({ ...entry, language })),
    ...specializedVariants(language, 'query-parameter-names', 'extractAll', [['/regular-engine', 200, 1, [.9, 1.1]], ['', 100, .5, [.4, .6]], ['/generated', 50, .25, [.2, .3]]])], withRust);
  assert.deepEqual(page.columns, ['Pattern / operation', comparator, 'Uncompiled', 'Compiled',
    `Uncompiled vs ${comparator}`, 'Compiled vs uncompiled', `Compiled vs ${comparator}`], language);
  assert.match(page.section, /query-parameter-names<small>extractAll<\/small>/);
  assert.doesNotMatch(page.section, regular);
  const details = extractAllDetails(language, comparator);
  assert.match(details, /Extract the selected capture from every match\./);
  assert.doesNotMatch(details, /Slice list/);
}

// Application rows get their own section in reading order: each operation, rules as written before simplified,
// and the filtered collection before its loop control. They stay out of the headline summaries and, beside their
// Rust partners, out of the language comparison.
const applicationOperations = [['browser-parse', 'browser parse'], ['os-parse', 'OS parse'],
  ['os-parse-ua', 'OS parse of browser agents'], ['browser-build', 'browser build'], ['os-build', 'OS build']];
const javaNote = search => `Java has no prefilter like the ones RE2, the Rust crate and Regulator use${search ? ', so every rule before the winner runs a full search and these rows are very slow' : ''}. Products such as Elasticsearch and uap-java run uap-core this way, which is why it is measured this way.`;
const application = (language, ruleSet, [operation, name], loop = false) => ({ ...reused, platform: 'c9g',
  id: `baseline/${language}-uap-core/${ruleSet}/${operation}${loop ? '/loop' : ''}`, caseId: `uap-core/${ruleSet}/${operation}${loop ? '/loop' : ''}`,
  name: `${name}${ruleSet === 'simplified' ? ' · simplified rules' : ''}${loop ? ' · Regulator loop' : ''}`,
  operation, model: operation, language, population: 'applications', family: 'uap-core user agents', source: 'baseline', inputBytes: null,
  result: { ...result, uncertainty: interval },
  workload: { performanceContext: `${loop ? 'Control: Regulator without its prefilter. ' : ''}${language === 'java' ? javaNote(!operation.endsWith('-build')) : 'The comparator is regex-filtered as uap-rust runs it.'}` } });
const ordered = applicationOperations.flatMap(operation => ['as-written', 'simplified'].flatMap(ruleSet =>
  [application('java', ruleSet, operation), application('java', ruleSet, operation, true)]));
const applications = [...ordered].reverse();
const rustApplications = applicationOperations.flatMap(operation => ['as-written', 'simplified'].map(ruleSet => application('rust', ruleSet, operation)));
assert.deepEqual(exports.applicationRows([...data.rows, ...applications]).map(entry => entry.id), ordered.map(entry => entry.id));
assert.equal(exports.displayedMeasurements(applications).length, 20);
// A control row shares its filtered row's comparator measurement, which the quality summary counts once.
assert.equal(exports.qualityDistribution(applications, 'candidate').count, 20);
assert.equal(exports.qualityDistribution(applications, 'comparator').count, 10);
assert.deepEqual(exports.summaryRatios({ ...data, rows: [...summaryRows, ...applications, ...rustApplications] }), exports.summaryRatios({ ...data, rows: summaryRows }));
assert.deepEqual(exports.languageComparison({ ...rustData, rows: [...comparisonRows, ...[...applications, ...rustApplications].map(entry => ({ ...entry, platform: 'r9g' }))] }), languageComparison);
const javaPage = specializedPage('java', [...data.rows.map(entry => ({ ...entry, language: 'java' })), ...applications]);
assert.deepEqual(javaPage.headings, ['Everyday regex operations', 'Regex pattern lifecycle', 'Applications', 'Measurement notes']);
context.window = { location: { hash: '#language=java&cpu=c9g&memory=native' } };
const applicationSection = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: applications } }))
  .split('<h2>Applications</h2>')[1].split('</section>')[0];
delete context.window;
assert.match(applicationSection, /Regulator loop rows disable the prefilter as a control, trying each rule in order\. Expand a row for how JDK Pattern runs the rules/);
assert.match(applicationSection, /<summary>browser parse<\/summary>/);
// The Rust page's applications compare with regex-filtered, not the regex crate of the rest of the page.
context.window = { location: { hash: '#language=rust&cpu=c9g&memory=native' } };
const rustApplicationPage = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, languages: { ...data.languages, rust: rustData.languages.rust }, rows: rustApplications } }));
const rustApplicationSection = rustApplicationPage.split('<h2>Applications</h2>')[1].split('</section>')[0];
delete context.window;
assert.match(rustApplicationSection, /Expand a row for how regex-filtered runs the rules/);
assert.match(rustApplicationSection, /vs regex-filtered/);
assert.doesNotMatch(rustApplicationSection, /regex crate/);
// The quality summary pools those measurements with the page's, so it names both comparators.
assert.match(rustApplicationPage, /<th>Rust regex crate and regex-filtered<\/th>/);
const controlDetails = renderToStaticMarkup(React.createElement(RowEvidence, { row: applications[0], comparator: 'JDK Pattern' }));
assert.match(controlDetails, /<h4>Performance context<\/h4><p>Control: Regulator without its prefilter\. Java has no prefilter like the ones RE2, the Rust crate and Regulator use\. Products such as Elasticsearch and uap-java run uap-core this way, which is why it is measured this way\.<\/p><p>Build the OS-rule parser from its rule text\.<\/p>/);

// Without intervals, a gain cell shows the host-paired warnings the import supplies against the uncompiled row,
// not either variant's warnings against Joni and not those against the regular engine. Against Joni uncompiled
// code is 0.8, 1.0 and 1.2 and compiled code 0.1, 0.125 and 0.15, so the uncompiled hosts disagree about Joni,
// yet compiled code is 0.125 of uncompiled code on every host. Against the regular engine it is 0.8, 1.0 and 1.2.
const hostRun = (entry, candidates, warnings, gains) => {
  const ratios = candidates.map(ns => ns / 100);
  return { ...entry, ...(gains ? { variantGainWarnings: gains } : {}), result: { state: 'compared', candidateNs: candidates[1], comparatorNs: 100, ratio: ratios[1],
    minimumRatio: ratios[0], maximumRatio: ratios[2], deltaNs: candidates[1] - 100, deltaNsPerByte: null, warnings,
    hosts: candidates.map((ns, index) => ({ replica: index + 1, instanceId: `i-${index + 1}`, candidate: { state: 'compared', medianNs: ns }, comparator: { state: 'compared', medianNs: 100 } })) } };
};
const variation = 'Host ratio variation exceeds 5%';
const disagree = 'Hosts disagree about which engine is faster';
const [regularRun, uncompiledRun, compiledRun] = trinoSpecialized;
const constantGain = [hostRun(regularRun, [12.5, 12.5, 12.5], []),
  hostRun(uncompiledRun, [80, 100, 120], [variation, disagree], { [regularRun.id]: [variation] }),
  hostRun(compiledRun, [10, 12.5, 15], [variation], { [regularRun.id]: [variation, disagree], [uncompiledRun.id]: [] })];
// Compiled code is 0.9, 1.0 and 1.1 of uncompiled code, so those host pairs disagree about which variant is faster,
// while it is 1.8, 2.0 and 2.2 of the regular engine.
const [regularCross, uncompiledCross, compiledCross] = replaceSpecialized;
const crossingGain = [hostRun(regularCross, [50, 50, 50], []), hostRun(uncompiledCross, [100, 100, 100], [], { [regularCross.id]: [] }),
  hostRun(compiledCross, [90, 100, 110], [variation], { [regularCross.id]: [variation], [uncompiledCross.id]: [variation, disagree] })];
const preliminary = { ...data, publication: { status: 'preliminary', sourcePolicy: 'mixed-development-revisions', note: 'Preliminary.' } };
const constantRows = compactReport({ ...preliminary, rows: [...constantGain, ...crossingGain] }, exports).rows;
const constantPage = specializedPage('trino', constantRows, preliminary);
const [constantRow, crossingRow] = ['extract', 'replace'].map(operation => constantPage.section.split('<tr>').find(cells => cells.includes(`<small>${operation}</small>`)));
// The uncompiled ratio keeps its own disagreement with Joni; the gain shows none.
assert.match(constantRow, /100.00 ns.*100.00 ns.*12.50 ns.*no consistent winner.*Compiled ratio divided by uncompiled ratio: 0.1250×.">.*?8.00× faster.*8.00× faster/s);
assert.equal(constantRow.match(/no consistent winner/g).length, 1);
assert.match(crossingRow, /Compiled ratio divided by uncompiled ratio: 1.0000×.">no consistent winner/);
assert.throws(() => specializedPage('trino', [constantGain[0], constantGain[1], { ...constantGain[2], variantGainWarnings: {} }]), /Missing host-paired gain warnings/);
// The preliminary cells hide variation warnings; the row details keep every variant's full warnings.
const [constantPattern] = exports.specializedPatternRows(constantRows.filter(entry => entry.operation === 'extract').map(entry => ({ ...entry, measurementWarnings: entry.result.warnings })));
const constantDetails = renderToStaticMarkup(React.createElement(RowEvidence, { row: constantPattern.anchor, variants: constantPattern.evidence, comparator: 'Joni' }));
assert.match(constantDetails, /<h4>Uncompiled measurement variation<\/h4><p>Host ratio variation exceeds 5%. Hosts disagree about which engine is faster.<\/p>/);
assert.match(constantDetails, /<h4>Compiled measurement variation<\/h4><p>Host ratio variation exceeds 5%.<\/p>/);
assert.doesNotMatch(constantDetails, regular);
const classified = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: [
  ...data.rows,
  { ...reused, id: 'timeout', name: 'Timed out', result: { state: 'did-not-finish', reason: 'execution exceeded 30 s on 2 attempts', hosts: [], warnings: [] } },
  { ...reused, id: 'incompatible', name: 'Not representable', result: { state: 'not-compatible', reason: 'No equivalent Unicode contract', hosts: [], warnings: [] } },
] } }));
assert.match(classified, /comparison-row timeout/);
assert.match(classified, /execution exceeded 30 s on 2 attempts/);
assert.match(classified, /comparison-row na/);
assert.match(classified, /No equivalent Unicode contract/);
assert.doesNotMatch(classified, /NaN|Infinity|undefined/);
const qualified = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: [
  { ...reused, source: 'baseline-qualified', originalResult: result },
] } }));
assert.doesNotMatch(qualified, /Original shorter-interval measurements/);
assert.match(qualified, /Download raw results/);
assert.doesNotMatch(qualified, /NaN|Infinity|undefined/);
const publicApi = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: [
  { ...reused, originalResult: result, originalResultLabel: 'Previous count-by-matcher-iteration measurements' },
] } }));
assert.doesNotMatch(publicApi, /Previous count-by-matcher-iteration measurements/);
assert.doesNotMatch(publicApi, /Original shorter-interval measurements|NaN|Infinity|undefined/);
assert.equal(downloadData({ ...data, rows: [{ ...reused, originalResult: result }] }).rows[0].originalResult, result);
const mismatched = { ...reused, source: 'baseline', operation: 'possibleMatchRangePrefix', population: 'diagnostics-and-stress', result };
const mismatchedHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: [mismatched] } }));
assert.match(mismatchedHtml, /Measurements awaiting alignment/);
assert.match(mismatchedHtml, /Different API work/);
assert.match(detailsHtml(mismatched), /internal program range analysis/);
assert.match(mismatchedHtml, /comparison-row na/);
assert.match(mismatchedHtml, /100.00 ns/);
const annotated = downloadData({ ...data, rows: [mismatched] });
assert.equal(annotated.rows[0].comparisonAssessment.label, 'Different API work');
assert.equal(annotated.rows[0].result, mismatched.result);
assert.ok(!('comparisonAssessment' in mismatched));
assert.doesNotMatch(mismatchedHtml, /5.00× slower|\+80.00 ns|scan-result (clear|modest)-(loss|win)/);
assert.equal(comparisonIssue({ ...mismatched, operation: 'programPossibleMatchRangePrefix' }), null);
for (const operation of ['dotMatch', 'asciiMatch', 'searchPhoneRe2', 'searchEasy0Dfa', 'searchAltMatchRe2']) {
  assert.equal(comparisonIssue({ ...mismatched, operation }).label, 'Needs remeasurement');
}
for (const operation of ['dotMatchCaptures', 'asciiMatchCaptures', 'searchPhoneRe2Captures', 'searchEasy0DfaBoolean', 'searchAltMatchRe2FullMatch']) {
  assert.equal(comparisonIssue({ ...mismatched, operation }), null);
}
const bulk = { ...reused, population: 'bulk-text', operation: 'execute', model: 'count' };
assert.equal(comparisonIssue(bulk).label, 'Historical API path');
assert.equal(comparisonIssue({ ...bulk, measurementSource: { candidate_commit: 'followup' } }), null);
assert.equal(comparisonIssue({ ...bulk, language: 'trino', model: 'count-captures' }).label, 'Different API work');
assert.equal(comparisonIssue({ ...bulk, language: 'trino', model: 'count-spans' }).label, 'Different API work');
assert.equal(comparisonIssue({ ...bulk, language: 'trino', model: 'count-spans', workContract: 'trino-matcher-count-v3' }), null);
assert.equal(comparisonIssue({ ...bulk, language: 'trino', model: 'count-spans', workContract: 'public-for-each-match-v1' }), null);
assert.equal(comparisonIssue({ ...bulk, language: 'trino', model: 'count-captures', workContract: 'trino-output-assisted-count-v1' }).label, 'Different API work');
assert.equal(comparisonIssue({ ...bulk, language: 'trino' }), null);
assert.equal(comparisonIssue({ ...mismatched, language: 'trino', operation: 'split' }).label, 'Different output APIs');
for (const operation of ['extractAll', 'split', 'replaceLambda']) {
  assert.equal(comparisonIssue({ ...mismatched, language: 'trino', operation, workContract: 'joni-slice-output-v1' }), null);
  assert.equal(comparisonIssue({ ...mismatched, language: 'trino', operation, workContract: 'sql-block-output-v1' }).label, 'Different output APIs');
}
assert.equal(comparisonText({ ...result, warnings: ['sample precision exceeds 5%'] }), 'timing variable');
assert.equal(comparisonText({ ...result, warnings: ['Hosts disagree about which engine is faster'] }), 'no consistent winner');
const variableHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: [{ ...reused, result: { ...result, warnings: ['sample precision exceeds 5%'] } }] } }));
assert.match(variableHtml, /comparison-row na/);
assert.match(variableHtml, /timing variable/);
assert.doesNotMatch(variableHtml, /5.00× slower/);
assert.match(variableHtml, /Download raw results/);
const preliminaryPublication = { status: 'preliminary', sourcePolicy: 'mixed-development-revisions', note: 'Development builds with targeted updates.' };
const preliminaryData = { ...data, publication: preliminaryPublication, rows: [{ ...reused, result: { ...result, warnings: ['sample precision exceeds 5%'] } }] };
const preliminaryHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: preliminaryData }));
assert.match(preliminaryHtml, /Development builds with targeted updates/);
assert.match(preliminaryHtml, /5.00× slower/);
assert.match(detailsHtml(preliminaryData.rows[0]), /Measurement variation/);
assert.match(detailsHtml(preliminaryData.rows[0]), /sample precision exceeds 5%/);
assert.doesNotMatch(preliminaryHtml, /Engine abcdef/);
const disputedHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...preliminaryData, rows: [{ ...reused, result: { ...result, warnings: ['Hosts disagree about which engine is faster'] } }] } }));
assert.match(disputedHtml, /no consistent winner/);
assert.doesNotMatch(disputedHtml, /5.00× slower/);
assert.deepEqual(downloadData(preliminaryData).rows[0].result.warnings, ['sample precision exceeds 5%']);

const contextRow = { ...reused, workload: { pattern: 'a<b>.*', inputDescription: '20 bytes of text.', inputs: [{ text: 'example <input>', bytes: 15 }] } };
const contextHtml = detailsHtml(contextRow);
assert.match(contextHtml, /a&lt;b&gt;\.\*/);
assert.match(contextHtml, /20 input bytes per operation/);
assert.match(contextHtml, /Rotating inputs/);
assert.match(contextHtml, /example &lt;input&gt;/);
assert.doesNotMatch(contextHtml.match(/class="row-evidence-body">(.*?)<\/div>/s)[1], /independent hosts/);

const literalCount = { ...reused, caseId: 'everyday/trinoLiteral', language: 'java', operation: 'reusedCount',
  measurementSource: { cohort: 'routing-20260911-probes-r2' } };
assert.match(workloadCommentary(literalCount).performance, /accelerated prefix scanner/);
assert.equal(workloadCommentary({ ...literalCount, measurementSource: undefined }).performance, undefined);
assert.equal(workloadCommentary({ ...literalCount, operation: 'reusedContains' }).performance, undefined);
assert.equal(workloadCommentary({ ...literalCount, language: 'trino' }).performance, undefined);
assert.equal(workloadCommentary({ ...literalCount, result: { ...result, state: 'not-compatible' } }).performance, undefined);
assert.match(workloadCommentary({ ...literalCount, memoryMode: 'safe' }).performance, /accelerated prefix scanner/);
const delimiterCount = { ...literalCount, caseId: 'everyday/delimiter' };
assert.match(workloadCommentary(delimiterCount).performance, /shared byte-class scanner/);
assert.match(workloadCommentary({ ...delimiterCount, operation: 'reusedContains' }).performance, /shared byte-class scanner/);
assert.equal(workloadCommentary({ ...delimiterCount, measurementSource: undefined }).performance, undefined);
assert.match(workloadCommentary({ ...literalCount, caseId: 'everyday/whitespace' }).performance, /character-run counter over bytes/);
assert.match(workloadCommentary({ ...literalCount, caseId: 'everyday/whitespace', operation: 'reusedContains' }).performance, /never builds the DFA/);
const veryl = { ...reused, caseId: 'curated/05-lexer-veryl/single', language: 'java', operation: 'execute',
  population: 'bulk-text', source: 'fixture', workload: { pattern: '(token)' } };
assert.match(workloadCommentary(veryl).description, /not single-use compilation/);
assert.equal(workloadCommentary(veryl).performance, undefined);
const qualifiedVeryl = { ...veryl, measurementSource: { cohort: 'repeats-final.json' } };
assert.match(workloadCommentary(qualifiedVeryl).performance, /capture bookkeeping/);
assert.match(workloadCommentary({ ...qualifiedVeryl, language: 're2' }).performance, /tagged alternation/);
assert.equal(workloadCommentary({ ...qualifiedVeryl, caseId: 'reported/i13-subset-regex/huge-unicode-nosuffixlit' }).performance, undefined);
assert.match(workloadCommentary({ ...qualifiedVeryl, caseId: 'reported/i13-subset-regex/huge-unicode' }).performance, /ending x first/);
context.window = { location: { hash: '#language=java&cpu=c9g&memory=native' } };
const commentaryHtml = detailsHtml(qualifiedVeryl);
assert.ok(commentaryHtml.indexOf('What this tests') < commentaryHtml.indexOf('<h4>Pattern</h4>'));
assert.match(commentaryHtml, /<h4>Performance context<\/h4>/);
const lifecycleCommentaryHtml = detailsHtml({ ...literalCount, id: 'single-literal-count', operation: 'singleUseCount' }, literalCount);
assert.match(lifecycleCommentaryHtml, /Multi-use performance context/);
delete context.window;
assert.equal(workloadCommentary({ ...reused, caseId: 'unannotated' }).description, undefined);
assert.equal(workloadCommentary({ ...reused, caseId: 'unannotated' }).performance, undefined);
assert.equal(downloadData({ ...data, rows: [qualifiedVeryl] }).rows[0].commentary.performance, workloadCommentary(qualifiedVeryl).performance);

const suffixSingle = { ...row, language: 'like', caseId: 'trino-like/SUFFIX_LARGE', name: 'suffix large', operation: 'singleUse' };
const suffixReused = { ...suffixSingle, id: 'suffix-reused', operation: 'matches' };
assert.equal(lifecycleRows([suffixSingle, suffixReused])[0].name, 'suffix, 6 bytes · 32 KiB input');
assert.match(workloadCommentary(suffixReused).description, /not because the suffix is long/);
assert.match(workloadCommentary(suffixReused).performance, /two overlapping words/);
const refreshedSuffix = { ...suffixReused, workload: { pattern: '%needle', performanceContext: 'Short literals use precomputed word comparisons.' } };
assert.equal(workloadCommentary(refreshedSuffix).performance, refreshedSuffix.workload.performanceContext);
assert.equal(downloadData({ ...data, rows: [refreshedSuffix] }).rows[0].commentary.performance, refreshedSuffix.workload.performanceContext);
assert.equal(workloadCommentary({ ...refreshedSuffix, result: { state: 'not-compatible' } }).performance, undefined);
assert.match(workloadCommentary({ ...suffixReused, caseId: 'trino-like/ORDERED_DENSE_FALSE' }).description, /Synthetic stress test/);
assert.match(workloadCommentary({ ...suffixReused, caseId: 'trino-like/ORDERED_DENSE_FALSE' }).performance, /linear-time KMP/);
assert.match(workloadCommentary({ ...suffixSingle, caseId: 'trino-like/ANY_ASCII/optimized' }).performance, /construction advantage/);
assert.match(workloadCommentary({ ...suffixSingle, caseId: 'trino-like/ANY_ASCII' }).performance, /DFA optimization disabled/);
assert.match(workloadCommentary({ ...suffixSingle, caseId: 'trino-like/ANY_MULTIBYTE' }).performance, /DFA optimization disabled/);
context.window = { location: { hash: '#language=like&cpu=c9g&memory=native' } };
const likeNotesHtml = detailsHtml(suffixSingle, suffixReused);
assert.match(likeNotesHtml, /Single-use performance context/);
assert.match(likeNotesHtml, /Multi-use performance context/);
assert.match(likeNotesHtml, /compact equality, prefix, or suffix plan/);
assert.match(likeNotesHtml, /six literal bytes/);

const dataDirectory = process.env.REPORT_DATA_DIRECTORY
  ? pathToFileURL(`${process.env.REPORT_DATA_DIRECTORY}/`)
  : new URL('../data/', import.meta.url);
const manifest = JSON.parse(await readFile(new URL('manifest.json', dataDirectory), 'utf8'));
const capture = JSON.parse((await readData(new URL(manifest.current, dataDirectory))).toString('utf8'));
for (const entry of capture.rows.filter(entry => entry.language === 'like'
    && ['matches', 'singleUse'].includes(entry.operation)
    && workloadSection(entry) !== 'diagnostic-only'
    && entry.result.state === 'compared'
    && (entry.result.ratio > 1.02 || entry.result.ratio < .2))) {
  assert.ok(workloadCommentary(entry).performance, `Missing LIKE outlier commentary: ${entry.caseId}/${entry.operation}`);
}
const notes = JSON.parse(await readFile(new URL('../src/workload-notes.json', import.meta.url), 'utf8'));
for (const note of [...notes.descriptions, ...notes.performance]) {
  assert.ok(note.text && (note.cases?.length || note.prefixes?.length));
  for (const caseId of note.cases || []) assert.ok(capture.rows.some(entry => entry.caseId === caseId), `Unknown commentary case: ${caseId}`);
  for (const prefix of note.prefixes || []) assert.ok(capture.rows.some(entry => entry.caseId.startsWith(prefix)), `Unknown commentary prefix: ${prefix}`);
}
// This immutable snapshot is the counterexample: retain every row, but classify its recorded work.
if (manifest.current === 'regulator-f9a982f9f8efc2ca5af0e889a2739dab673ed7ea-9fbaffde10f49400.json') {
  const historical = capture.rows.filter(row => comparisonIssue(row)?.label === 'Historical API path');
  assert.equal(historical.length, 768);
  assert.equal(historical.filter(row => row.result.state === 'compared').length, 750);
  const counts = new Map();
  for (const entry of capture.rows) {
    const issue = comparisonIssue(entry);
    if (issue) counts.set(issue.label, (counts.get(issue.label) || 0) + 1);
  }
  assert.equal(counts.get('Needs remeasurement'), 726);
  assert.equal(counts.get('Different API work'), 834);
  assert.equal(counts.get('Different output APIs'), 810);
}
if (capture.schemaVersion === 2) {
  if (capture.provenance.fairComparisonQualification) {
    assert.equal(capture.rows.filter(entry => comparisonIssue(entry)).length, 0,
      'Qualified comparisons must not still await API alignment');
  }
  let views = 0;
  for (const language of exports.languageOrder(capture)) {
    for (const cpu of exports.cpuOrder(capture)) {
      for (const memory of Object.keys(capture.memoryModes)) {
        views++;
        const selected = capture.rows.filter(entry => entry.language === language && entry.platform === cpu && entry.memoryMode === memory);
        assert.ok(selected.length > 0, `Missing view ${language}/${cpu}/${memory}`);
        context.window = { location: { hash: `#language=${language}&cpu=${cpu}&memory=${memory}` } };
        const rendered = renderToStaticMarkup(React.createElement(LanguageReport, { data: capture }));
        const visible = selected.filter(entry => workloadSection(entry) !== 'diagnostic-only');
        assert.match(rendered, /<h2 class="comparison-heading">Regulator vs /);
        assert.doesNotMatch(rendered, /report-toolbar|type="search"|Within 2% is blue|negative Δ saves time/);
        const intro = rendered.match(/<div class="comparison-intro">(.*?)<\/div>/s)[1];
        assert.equal([...intro.matchAll(/<p>/g)].length, 2);
        assert.doesNotMatch(intro, /Execution timings|lifecycle|first use/);
        if (language === 'java') assert.match(rendered, /precomputed UTF-16 Java strings/);
        if (language === 'like') {
          assert.match(intro, /Trino LikeMatcher receives UTF-8 input bytes/);
          assert.doesNotMatch(intro, /standard SQL LIKE configuration|not enabled by the SQL LIKE path/);
          assert.match(rendered, /DFA optimization applies only to some patterns/);
          assert.doesNotMatch(rendered, /break-even/i);
          assert.doesNotMatch(rendered, /reused match|<small>single use/);
          assert.doesNotMatch(rendered, /SQL wrapper overhead|pure-Java kernels in both memory settings/);
          assert.doesNotMatch(rendered.split('<h2>LIKE pattern lifecycle</h2>')[1], /optimize=false/);
        }
        assert.equal(/type="checkbox" checked=""/.test(rendered), memory === 'safe');
        assert.match(rendered, /Download raw results \(JSON\)/);
        assert.doesNotMatch(rendered, /Measurement method and source identity/);
        assert.doesNotMatch(rendered.match(/<footer.*?<\/footer>/s)[0], /<details|<pre/);
        assert.doesNotMatch(rendered, /<h2>Pattern construction/);
        if (selected.some(entry => entry.operation.startsWith('singleUse') && !comparisonIssue(entry))) {
          assert.match(rendered, language === 'like' ? /LIKE pattern lifecycle/ : /Regex pattern lifecycle/);
          if (language !== 'like') assert.match(rendered, /Break-even uses/);
          assert.doesNotMatch(rendered, /Multi-use Δ ns \/ byte/);
          if (lifecycleRows(visible).some(entry => entry.reused.result.deltaNsPerByte != null)) {
            assert.match(rendered, /title="Multi-use time difference per input byte">Δ ns \/ byte/);
          }
        }
        assert.doesNotMatch(rendered, /<td class="measurement[^"]*"[^>]*>(?:NaN|Infinity|undefined)(?:<|$)/);
        assert.equal(rendered.includes('Measurements awaiting alignment'), visible.some(entry => comparisonIssue(entry)));
        lifecycleRows(selected);
        for (const key of ['candidateNs', 'comparatorNs', 'ratio', 'deltaNs', 'deltaNsPerByte']) {
          const values = sorted(selected, { key, descending: false }, entry => entry.result[key])
            .map(entry => entry.result[key]).filter(value => value != null);
          assert.ok(values.every((value, index) => index === 0 || value >= values[index - 1]));
        }
      }
    }
  }
  delete context.window;
  assert.equal(views, Object.keys(capture.languages).length * Object.keys(capture.platforms).length
    * Object.keys(capture.memoryModes).length, 'Every declared language/CPU/memory view is checked');
  const downloadable = downloadData(capture);
  assert.equal(downloadable.rows.length, capture.rows.length);
  assert.ok(downloadable.rows.every((entry, index) => entry.result === capture.rows[index].result));
  console.log(`All ${views} current-data language/CPU/memory views and raw download contents passed`);
}
console.log("Language report rendering, contract isolation, unit sorting, lifecycle and display tests passed");

// A precise small difference and an uncertain large point estimate are different outcomes.
const meanEstimate = { ...result, estimator: "mean", ratio: .999, candidateNs: 99.9,
  comparatorNs: 100, deltaNs: -.1, hosts: [{}, {}, {}], warnings: [], uncertainty: {
    method: "hierarchical-bootstrap-v1", level: .95, ratioInterval: [.98, 1.02],
    candidateIntervalNs: [98, 102], comparatorIntervalNs: [99, 101],
    forkMeanRangeNs: { candidate: [97, 103], comparator: [98, 102] },
  } };
assert.equal(comparisonText(meanEstimate), "no clear difference");
const preciseMean = { ...meanEstimate, ratio: .99,
  uncertainty: { ...meanEstimate.uncertainty, ratioInterval: [.985, .995] } };
assert.match(comparisonText(preciseMean), /faster/);
const meanRow = { id: "mean-test", caseId: "mean-test", name: "mean-test", operation: "execute",
  model: "count", population: "bulk-text", family: "test", language: "java", platform: "r9g",
  memoryMode: "native", inputBytes: 100, source: "language", result: meanEstimate };
const meanHtml = detailsHtml(meanRow);
assert.doesNotMatch(meanHtml, /Measurement notes|Approximate 95% intervals|Observed process means|Ratio of mean costs|independent hosts|EC2 allocation/);
// A candidate build's preliminary report is titled with its release and shows its note in place of the engine.
const candidateHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...currentData,
  sources: { ...currentData.sources, releaseVersion: '2.0' }, rows: currentData.rows.map(row => ({ ...row, result: meanEstimate })),
  publication: { status: 'preliminary', sourcePolicy: 'candidate-build', note: 'Preliminary results from candidate build abcdef123456, measured before the 2.0 release.' } } }));
assert.match(candidateHtml, /Regulator 2\.0 benchmarks/);
assert.match(candidateHtml, /Preliminary results from candidate build abcdef123456, measured before the 2\.0 release\./);
assert.match(candidateHtml, /Preliminary results\.<\/strong> These timings measure pre-release builds/);
assert.doesNotMatch(candidateHtml, /Engine abcdef/);

// Quality annotations describe each engine, not the uncertainty of their ratio.
const qualityResult = { ...result, estimator: 'mean', uncertainty: {
  method: 'hierarchical-bootstrap-v1', level: .95, ratioInterval: [.9, 1.1],
  candidateIntervalNs: [95, 105], comparatorIntervalNs: [18, 22],
  forkMeanRangeNs: { candidate: [95, 105], comparator: [18, 22] },
} };
assert.equal(exports.timingUncertainty(qualityResult, 'candidate'), .05);
assert.equal(exports.timingUncertainty(qualityResult, 'comparator'), .10);
assert.equal(exports.timingUncertainty(result, 'candidate'), null);
const qualityRow = { ...row, result: qualityResult };
const qualityReused = { ...reused, result: qualityResult };
const qualityRows = exports.displayedMeasurements([qualityRow, qualityReused,
  { ...row, id: 'compile', operation: 'compile', result: qualityResult }]);
assert.equal(qualityRows.length, 2); // Reused appears in two tables, but counts once.
assert.equal(exports.qualityDistribution(qualityRows, 'candidate').aboveFive, 0);
assert.equal(exports.qualityDistribution(qualityRows, 'comparator').aboveFive, 2);
assert.equal(exports.qualityDistribution([], 'candidate'), null);
const qualityHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...data, rows: [qualityRow, qualityReused] } }));
assert.match(qualityHtml, /2 distinct numeric comparisons/);
assert.match(qualityHtml, /Median/);
assert.match(qualityHtml, /native RE2 timing uncertainty: 10.0%/);
assert.doesNotMatch(qualityHtml, /Regulator timing uncertainty: 5.0%/);
assert.doesNotMatch(qualityHtml, /ratio-interval/);
assert.match(qualityHtml, /No clear difference/i);
assert.match(qualityHtml, /<span class="scan-result tie"[^>]*><span class="tier-symbol" role="img" aria-label="Tie">≈<\/span>no clear difference<sup><button[^>]*>\*<\/button><\/sup><\/span>/);
assert.match(qualityHtml, /id="quality-high"/);
// The native-control figures and the measurement follow-up belong to the 1.0 release only.
const controlsHtml = (base, sources) => renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...base, sources,
  rows: [qualityRow, qualityReused].map(row => ({ ...row, platform: "r9g" })) } }));
const releaseControlsHtml = controlsHtml(releaseData, { ...releaseData.sources, releaseVersion: "1.0" });
assert.match(releaseControlsHtml, /native controls/);
assert.match(releaseControlsHtml, /measurement follow-up/);
for (const sources of [currentData.sources, { ...currentData.sources, releaseVersion: "1.1" }]) {
  assert.doesNotMatch(controlsHtml(currentData, sources), /native controls|measurement follow-up/);
}
// The harness overhead of the page's CPU renders in the methodology as a table, never as a comparison row;
// a capture without null engines renders as before.
const overhead = { r9g: [{ harness: "native-re2", operation: "reusedContains", caseId: "everyday/logLevel", medianNs: 1.25, hostMedianNs: [1.2, 1.25, 1.3] },
  { harness: "jvm", operation: "reusedFind", caseId: "everyday/logLevel", medianNs: 2.5, hostMedianNs: [2.5, 2.5, 2.6] }],
  r8i: [{ harness: "jvm", operation: "reusedFind", caseId: "everyday/logLevel", medianNs: 9.75, hostMedianNs: [9.75, 9.75, 9.75] }] };
const overheadHtml = renderToStaticMarkup(React.createElement(LanguageReport, { data: { ...currentData, harnessOverhead: overhead,
  rows: [qualityRow, qualityReused].map(row => ({ ...row, platform: "r9g" })) }, selection: { language: "re2", cpu: "r9g", memory: "native" } }));
assert.match(overheadHtml, /<summary>Harness overhead<\/summary>/);
assert.match(overheadHtml, /<th>JMH \(Java engines\)<\/th><td>–<\/td><td>–<\/td><td>2\.50<\/td>/);
assert.match(overheadHtml, /<th>Google Benchmark \(native RE2\)<\/th><td>1\.25<\/td>/);
assert.doesNotMatch(overheadHtml, /9\.75/);
assert.doesNotMatch(controlsHtml(currentData, currentData.sources), /Harness overhead/);

// Expanded rows explain only applicable markers; unflagged measurements stay quiet.
const flaggedDetails = detailsHtml(qualityRow);
assert.match(flaggedDetails, /\* native RE2 timing uncertainty: 10.0%/);
assert.doesNotMatch(flaggedDetails, /Regulator timing uncertainty|Approximate 95% intervals|Observed process means|independent hosts|EC2 allocation/);
assert.match(detailsHtml(qualityRow, qualityReused), /Multi-use measurement notes/);
