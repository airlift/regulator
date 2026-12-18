import { Fragment, StrictMode, useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import { descriptions, performance as performanceNotes } from "./workload-notes.json";

export type Result = {
  // A not-measured result exists only on the page, for an operation its results lack; see withUnmeasuredFinds.
  state: "compared" | "not-compatible" | "did-not-finish" | "not-measured";
  reason?: string;
  estimator?: "median" | "mean";
  uncertainty?: {
    method: string;
    level: number;
    ratioInterval: [number, number];
    candidateIntervalNs: [number, number];
    comparatorIntervalNs: [number, number];
    forkMeanRangeNs: { candidate: [number, number] | null; comparator: [number, number] | null };
  };
  candidateNs?: number;
  comparatorNs?: number;
  ratio?: number;
  minimumRatio?: number;
  maximumRatio?: number;
  deltaNs?: number;
  deltaNsPerByte?: number | null;
  warnings: string[];
  hosts: Array<{
    instanceId?: string;
    instanceType?: string;
    allocatedVcpus?: number;
    replica?: number;
    candidate: { medianNs?: number; meanNs?: number; epochMeansNs?: number[]; state: string; reason?: string };
    comparator: { medianNs?: number; meanNs?: number; epochMeansNs?: number[]; state: string; reason?: string };
  }>;
};
export type Row = {
  id: string;
  caseId: string;
  name: string;
  operation: string;
  model: string;
  population: string;
  family: string;
  language: string;
  platform: string;
  memoryMode: string;
  inputBytes: number | null;
  source: string;
  comparator?: string | null;
  mapping?: { status: string; reason: string; patternPreview: string; patternBytes: number };
  result: Result;
  originalResult?: Result;
  originalResultLabel?: string;
  measurementSource?: Record<string, unknown>;
  hardware?: { instanceType: string; allocatedVcpus: number };
  measurementWarnings?: string[];
  workContract?: string;
  // The memory budget every engine with a memory limit runs this row at, in place of its default.
  memoryBudgetBytes?: number;
  workload?: { pattern?: string; description?: string; performanceContext?: string; inputDescription?: string; flags?: string[]; inputs?: Array<{ text: string; bytes: number }>; columnRows?: number };
  // Warnings for this specialized-pattern variant's gain over each earlier variant, keyed by that variant's row id.
  variantGainWarnings?: Record<string, string[]>;
  patternSummary?: { bytes: number; sourceUrl?: string; fullPatternAvailable: boolean };
};
// A harness's null engine, which returns each input's byte length through the boundary that harness's engines are
// reached by: its median time per input on one case, the harness's own overhead. Never a comparison.
export type HarnessOverhead = { harness: string; operation: string; caseId: string; medianNs: number; hostMedianNs: number[] };
export type ReportData = {
  schemaVersion: 2;
  sources: { currentLabel: string; currentCandidate: string; engineTree: string; jdk: string; releaseVersion?: string };
  platforms: Record<string, string>;
  memoryModes: Record<string, string>;
  languages: Record<string, { label: string; comparator: string }>;
  rows: Row[];
  methodology: string[];
  provenance: Record<string, unknown>;
  publication?: { status: "preliminary"; note: string; sourcePolicy: "mixed-development-revisions" | "candidate-build" };
  // Each platform's harness overhead, from captures that measured null engines.
  harnessOverhead?: Record<string, HarnessOverhead[]>;
  fullResultsUrl?: string;
  selection?: Selection;
};

type Sort = { key: string; descending: boolean } | null;
type SortValue = string | number | null | undefined;
type Selection = { language: string; cpu: string; memory: string };
// The 1.0 release also measured R8g; later campaigns measure only R9g and R8i.
const cpuOrders = [["r9g", "r8g", "r8i"], ["r9g", "r8i"], ["c9g", "c8g", "c8i"]];
export function cpuOrder(data: Pick<ReportData, "platforms">): string[] {
  return cpuOrders.find(order => order.every(cpu => Object.hasOwn(data?.platforms || {}, cpu))) || [];
}
// Rust leads because its crate is the comparison most readers want. The 1.0 release measured three
// regex languages; later campaigns add Rust.
const languageOrders = [["rust", "re2", "java", "trino", "like"], ["re2", "java", "trino", "like"]];
export function languageOrder(data: Pick<ReportData, "languages">): string[] {
  return languageOrders.find(order => order.every(language => Object.hasOwn(data?.languages || {}, language))) || [];
}
const repoUrl = "https://github.com/airlift/regulator";
const docsBase = `${repoUrl}/blob/main`;
const docsLinks = {
  readme: `${docsBase}/README.md`,
  howWeMeasure: `${docsBase}/docs/benchmarks/HOW_WE_MEASURE.md`,
  languages: `${docsBase}/docs/integrations/REGEXP_LANGUAGES.md`,
  workloads: `${docsBase}/docs/benchmarks/WORKLOAD_ORGANIZATION.md`,
};
const languageDocLinks: Record<string, string> = {
  rust: `${docsBase}/docs/reference/languages/RUST_REGEXP.md`,
  re2: `${docsBase}/docs/reference/languages/RE2.md`,
  java: `${docsBase}/docs/reference/languages/JAVA_REGEXP.md`,
  trino: `${docsBase}/docs/reference/languages/TRINO_REGEXP.md`,
  like: `${docsBase}/docs/reference/languages/TRINO_LIKE.md`,
};
const numberFormat = new Intl.NumberFormat("en-US", { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const percentFormat = new Intl.NumberFormat("en-US", { minimumFractionDigits: 1, maximumFractionDigits: 1 });
// Gap magnitudes truncate, so a gap under a cut-off never displays at or above it.
const gapFormat = new Intl.NumberFormat("en-US", { maximumSignificantDigits: 2, roundingMode: "trunc" });

// Every significance threshold. Gaps are ns per input byte or per call; a difference under the
// tie gap is too small for its ratio to say much about cost.
const tieGap = { byte: .1, call: 2 }, clearGap = { byte: .3, call: 5 };
export const significance = { tieGap, clearGap, tieRatio: [.95, 1.05], clearRatio: [.8, 1.25] } as const;
type Significance = "clear-win" | "modest-win" | "tie" | "modest-loss" | "clear-loss";
type Tier = Significance | "na" | "timeout";
const significanceSymbols: Record<Significance, [string, string]> = {
  "clear-win": ["▲", "Clear win"], "modest-win": ["△", "Modest win"], tie: ["≈", "Tie"],
  "modest-loss": ["▽", "Modest loss"], "clear-loss": ["▼", "Clear loss"],
};

type ComparisonIssue = { label: string; reason: string };

// Classify the recorded call contract, never today's implementation or the ratio.
// Renamed traditional methods identify corrected captures; old names stay historical.
export function comparisonIssue(row: Row): ComparisonIssue | null {
  if (row.source.startsWith("baseline") && row.language === "re2") {
    if (row.operation.startsWith("possibleMatchRange")) return { label: "Different API work", reason: "Regulator internal program range analysis was paired with RE2 public prefix-aware range analysis. Needs a new program-to-program measurement." };
    if (["dotMatch", "asciiMatch", "searchPhoneRe2"].includes(row.operation)) return { label: "Needs remeasurement", reason: "Regulator requested a boolean; native RE2 also extracted captures. Corrected benchmarks request captures on both sides." };
    if (/^search.*Dfa$/.test(row.operation)) return { label: "Needs remeasurement", reason: "Regulator requested a match boundary; native DFA requested only a boolean. Corrected benchmarks request only a boolean on both sides." };
    if (["searchSuccessRe2", "searchSuccess1Re2", "searchAltMatchRe2"].includes(row.operation)) return { label: "Needs remeasurement", reason: "Regulator requested a prefix match; native RE2 requested a full match. Corrected benchmarks request a full match on both sides." };
  }
  if (row.source === "language" && row.operation === "execute") {
    if (row.language === "trino" && ["count-spans", "count-captures", "grep-captures"].includes(row.model) && row.workContract !== "trino-matcher-count-v3" && row.workContract !== "public-for-each-match-v1") return {
      label: "Different API work", reason: row.model === "count-spans"
        ? "Regulator builds an extracted-value list before summing lengths; Joni sums match boundaries without that list. These timings do not isolate matching speed."
        : "Regulator constructs capture lists and replacement output to count captures; Joni counts capture regions without constructing replacement output. These timings do not isolate matching speed.",
    };
    if (["re2", "java"].includes(row.language) && ["grep", "count"].includes(row.model) && !row.measurementSource && row.workContract !== "public-find-count-v2") return {
      label: "Historical API path", reason: row.model === "grep"
        ? "This capture used matcher boundary discovery, not the current public boolean find call. Retained for reference; needs remeasurement."
        : "This capture used reusable matcher iteration, not the current public count call. Retained for reference; needs remeasurement.",
    };
  }
  if (row.source.startsWith("baseline") && row.language === "trino" && ["extractAll", "split", "replaceLambda"].includes(row.operation) && row.workContract !== "joni-slice-output-v1") return {
    label: "Different output APIs", reason: "Regulator uses Slice lists; the Trino/Joni comparator uses SQL Blocks, including value-copying for extraction and split. These are different integration boundaries, not a pure engine comparison.",
  };
  return null;
}

export function downloadData(data: ReportData) {
  return { ...data, rows: data.rows.map(row => ({ ...row, comparisonAssessment: comparisonIssue(row), reportSection: workloadSection(row), commentary: workloadCommentary(row) })) };
}

export function workloadSection(row: Row): string {
  if (row.operation === "compile" || row.population === "compilation") return "diagnostic-only";
  if (row.language === "like" && row.caseId.endsWith("/optimized")) return likeDfaVariant(row) ? "like" : "diagnostic-only";
  if (["captures/contiguous-letters", "grep/every-line", "wild/dot-star-capture/rust-src-tools", "reported/i787-keywords/opt-ascii"].includes(row.caseId)) return "diagnostic-only";
  if (row.caseId.startsWith("unicode/codepoints/") || row.caseId.startsWith("unicode/overlapping-words/")) return "synthetic-stress";
  if (row.caseId === "reported/i787-keywords/ascii") return "bulk-text";
  if (["imported/leipzig/certain-long-strings-ending-x", "imported/sherlock/repeated-class-negation"].includes(row.caseId)) return "diagnostics-and-stress";
  return row.population;
}

// Sum logs instead of multiplying ratios, which can overflow or underflow.
function geometricMean(ratios: number[]): number | null {
  return ratios.length ? Math.exp(ratios.reduce((sum, ratio) => sum + Math.log(ratio), 0) / ratios.length) : null;
}

// Interpolate linearly between the two nearest ranks, as spreadsheets and NumPy do by default.
function percentile(sortedRatios: number[], fraction: number): number {
  const position = fraction * (sortedRatios.length - 1), lower = Math.floor(position);
  const upper = Math.min(lower + 1, sortedRatios.length - 1);
  return sortedRatios[lower] + (sortedRatios[upper] - sortedRatios[lower]) * (position - lower);
}

// Compare Regulator's own time in each regex language with its Rust language on the same
// workloads. Reports without Rust have no reference language and no comparison.
export function languageComparison(data: ReportData) {
  if (languageOrder(data)[0] !== "rust") return {};
  const eligible = data.rows.filter(row => row.memoryMode === "native" && row.result.state === "compared" && !comparisonIssue(row)
    && Number.isFinite(row.result.candidateNs) && row.result.candidateNs! > 0);
  const everyday = (row: Row) => workloadSection(row) === "ordinary-scalar" && ["reusedContains", "reusedCount"].includes(row.operation);
  const textProcessing = (row: Row) => workloadSection(row) === "bulk-text";
  const workload = (row: Row) => `${row.caseId}\n${row.operation}`;
  const ratios = (language: string, cpu: string, section: (row: Row) => boolean) => {
    const rows = eligible.filter(row => row.platform === cpu && section(row));
    // A second row for one workload would silently replace the first in the join.
    const times = (timed: string) => rows.filter(row => row.language === timed).reduce((byWorkload, row) => {
      if (byWorkload.has(workload(row))) throw new Error(`Duplicate ${timed} ${cpu} comparison row for ${row.caseId} ${row.operation}`);
      return byWorkload.set(workload(row), row.result.candidateNs!);
    }, new Map<string, number>());
    const rust = times("rust");
    return [...times(language)].filter(([key]) => rust.has(key))
      .map(([key, candidateNs]) => candidateNs / rust.get(key)!).sort((left, right) => left - right);
  };
  return Object.fromEntries(languageOrder(data).filter(language => !["rust", "like"].includes(language)).map(language => {
    const text = ratios(language, cpuOrder(data)[0], textProcessing);
    return [language, {
      everyday: Object.fromEntries(cpuOrder(data).map(cpu => {
        const values = ratios(language, cpu, everyday);
        return [cpu, values.length ? { geometricMean: geometricMean(values), p10: percentile(values, .1), p90: percentile(values, .9) } : null];
      })),
      textProcessing: text.length ? { geometricMean: geometricMean(text), median: percentile(text, .5) } : null,
    }];
  }));
}

export function summaryRatios(data: ReportData) {
  const ratioMean = (rows: Row[]) => geometricMean(rows.map(row => row.result.ratio!));
  return Object.fromEntries(languageOrder(data).map(language => {
    // Host disagreement describes variability, not invalid measurements. Keep
    // those row estimates in this summary; individual rows retain their warnings.
    const rows = data.rows.filter(row => row.language === language && row.platform === cpuOrder(data)[0]
      && row.memoryMode === "native" && row.result.state === "compared" && !comparisonIssue(row)
      && Number.isFinite(row.result.ratio) && row.result.ratio! > 0);
    return [language, {
      everyday: ratioMean(rows.filter(row => language === "like"
        ? workloadSection(row) === "like" && row.operation === "matches" && row.caseId !== "trino-like/ORDERED_DENSE_FALSE"
        : workloadSection(row) === "ordinary-scalar" && ["reusedContains", "reusedCount"].includes(row.operation))),
      textProcessing: language === "like" ? null : ratioMean(rows.filter(row => workloadSection(row) === "bulk-text")),
    }];
  }));
}

export function workloadCommentary(row: Row) {
  const matches = (note: { cases?: string[]; prefixes?: string[] }) =>
    note.cases?.includes(row.caseId) || note.prefixes?.some(prefix => row.caseId.startsWith(prefix));
  return {
    description: descriptions.find(matches)?.text,
    performance: row.result.state === "not-compatible" ? undefined : (row.workload?.performanceContext ?? performanceNotes.find(note => matches(note)
      && (!note.languages || note.languages.includes(row.language))
      && note.operations.includes(row.operation)
      && (!note.qualifiedOnly || row.measurementSource?.cohort != null))?.text) || undefined,
  };
}

// Results collected before the find operation hold no reusedFind rows. Each everyday workload still shows one,
// after its other operations, as not measured yet rather than missing or blank.
export function withUnmeasuredFinds(rows: Row[]): Row[] {
  const measured = new Set(rows.filter(row => row.operation === "reusedFind").map(row => row.caseId));
  const last = new Map(rows.filter(row => row.source === "language").map(row => [row.caseId, row]));
  return rows.flatMap(row => measured.has(row.caseId) || last.get(row.caseId) !== row ? [row] : [row, {
    ...row, id: row.id.replace(/[^/]+$/, "reusedFind"), operation: "reusedFind", model: "reusedFind",
    result: { state: "not-measured", reason: "Not measured yet: these results were collected before the find operation.", warnings: [], hosts: [] },
    originalResult: undefined, originalResultLabel: undefined, measurementSource: undefined, measurementWarnings: undefined,
  }]);
}

export function displayResult(result: Result): Result {
  if (result.state === "compared") return result;
  const completedTime = (side: "candidate" | "comparator") => {
    const hosts = result.hosts;
    if (!hosts.length || hosts.some(host => host[side].state !== "compared" || !Number.isFinite(host[side].medianNs))) return undefined;
    const values = hosts.map(host => host[side].medianNs!).sort((a, b) => a - b);
    const middle = Math.floor(values.length / 2);
    return values.length % 2 ? values[middle] : (values[middle - 1] + values[middle]) / 2;
  };
  // Preserve the successful engine's measured host median, never a timeout limit
  // or an estimate. Without both engines there is no numerical comparison.
  return { ...result, candidateNs: completedTime("candidate"), comparatorNs: completedTime("comparator"),
    ratio: undefined, minimumRatio: undefined, maximumRatio: undefined, deltaNs: undefined, deltaNsPerByte: undefined };
}

export function outcomeLabel(result: Result, comparator: string): string {
  if (result.hosts.length > 0 && result.hosts.every(host =>
    host.candidate.state === "not-compatible" && host.comparator.state === "not-compatible")) {
    return "Neither engine is compatible";
  }
  const labels: string[] = [];
  for (const [side, name] of [["candidate", "Regulator"], ["comparator", comparator]] as const) {
    const states = new Set(result.hosts.map(host => host[side].state));
    if (states.has("not-compatible")) labels.push(`${name} not compatible`);
    else if (states.has("did-not-finish")) labels.push(`${name} did not finish`);
  }
  return labels.join("; ") || comparisonText(result);
}

export function sorted<T>(rows: T[], sort: Sort, value: (row: T, key: string) => SortValue): T[] {
  if (!sort) return rows;
  return [...rows].sort((left, right) => {
    const a = value(left, sort.key), b = value(right, sort.key);
    if (a == null) return b == null ? 0 : 1;
    if (b == null) return -1;
    const difference = typeof a === "number" && typeof b === "number"
      ? a - b : String(a).localeCompare(String(b), undefined, { numeric: true });
    return sort.descending ? -difference : difference;
  });
}

export function duration(ns: number | null | undefined, signed = false): string {
  if (ns == null) return "";
  const magnitude = Math.abs(ns);
  const sign = signed ? ns < 0 ? "−" : ns > 0 ? "+" : "" : "";
  const [divisor, unit] = magnitude >= 1e9 ? [1e9, "s"]
    : magnitude >= 1e6 ? [1e6, "ms"] : magnitude >= 1e3 ? [1e3, "µs"] : [1, "ns"];
  return `${sign}${numberFormat.format(magnitude / divisor)} ${unit}`;
}

export function comparisonText(result: Result): string {
  if (result.state === "not-measured") return "not measured yet";
  if (result.state === "not-compatible") return "not compatible";
  if (result.state === "did-not-finish") return "did not finish";
  if (intervalIncludesOne(result)) return "no clear difference";
  if (!result.uncertainty && result.warnings?.some(warning => warning.includes("disagree"))) return "no consistent winner";
  if (!result.uncertainty && result.warnings?.length) return "timing variable";
  const ratio = result.ratio!;
  if (!result.uncertainty && ratio > .98 && ratio < 1.02) return "< 2% difference";
  const factor = ratio < 1 ? 1 / ratio : ratio;
  const change = ratio < 1 ? "faster" : "slower";
  return factor < 1.1 ? `${percentFormat.format((factor - 1) * 100)}% ${change}`
    : `${numberFormat.format(factor)}× ${change}`;
}

// The site's test for no clear difference.
function intervalIncludesOne(result: Result): boolean {
  const interval = result.uncertainty?.ratioInterval;
  return !!interval && interval[0] <= 1 && 1 <= interval[1];
}

const bytesBasisSections = ["bulk-text", "literal-probe", "synthetic-stress", "diagnostics-and-stress"];
type Gap = { basis: "byte" | "call"; ns: number };

// Regulator's signed time difference: per input byte in the text-processing, literal-probe and
// stress sections, otherwise per call, as also when a row has no per-byte delta.
function comparisonGap(row: Row): Gap | null {
  const { state, deltaNs, deltaNsPerByte } = row.result;
  if (state !== "compared" || deltaNs == null) return null;
  return bytesBasisSections.includes(workloadSection(row)) && deltaNsPerByte != null ? { basis: "byte", ns: deltaNsPerByte } : { basis: "call", ns: deltaNs };
}

function gapSize(gap: Gap): string {
  return `${gapFormat.format(Math.abs(gap.ns))} ns/${gap.basis}`;
}

// Each tie condition that holds, in words: the ratio interval or the host range includes 1.0, the
// ratio is near 1, or the gap is small.
function tieConditions(result: Result, gap: Gap | null): string[] {
  const { tieGap, tieRatio: [low, high] } = significance;
  const range = ([from, to]: [number, number]) => `${from.toFixed(3)}–${to.toFixed(3)}×`;
  const { minimumRatio, maximumRatio } = result;
  return [
    intervalIncludesOne(result) && `ratio interval ${range(result.uncertainty!.ratioInterval)} includes 1.0`,
    minimumRatio != null && maximumRatio != null && minimumRatio <= 1 && 1 <= maximumRatio && `host ratio range ${range([minimumRatio, maximumRatio])} includes 1.0`,
    low <= result.ratio! && result.ratio! <= high && `ratio ${result.ratio!.toFixed(3)}× is within ${low}–${high}×`,
    gap && Math.abs(gap.ns) < tieGap[gap.basis] && `gap ${gapSize(gap)} is under ${tieGap[gap.basis]} ns/${gap.basis}`,
  ].filter((condition): condition is string => typeof condition === "string");
}

// Any one tie condition makes a tie. Clear needs both a large gap and a large ratio. Without a gap,
// as for gains between Regulator variants, the ratio and its interval decide. Results that were not
// compared, and timing warnings without an interval, get no tier.
export function significanceTier(result: Result, gap: Gap | null): Tier {
  if (result.state !== "compared") return result.state === "did-not-finish" ? "timeout" : "na";
  if (!result.uncertainty && result.warnings.length > 0) return "na";
  if (tieConditions(result, gap).length > 0) return "tie";
  const ratio = result.ratio!;
  const [clearLow, clearHigh] = significance.clearRatio;
  const clear = (!gap || Math.abs(gap.ns) >= significance.clearGap[gap.basis]) && (ratio <= clearLow || ratio >= clearHigh);
  return `${clear ? "clear" : "modest"}-${ratio < 1 ? "win" : "loss"}`;
}

export function rowSignificance(row: Row): Tier {
  return significanceTier(row.result, comparisonGap(row));
}

function TierSymbol({ tier }: { tier: Tier }) {
  if (tier === "na" || tier === "timeout") return null;
  const [symbol, name] = significanceSymbols[tier];
  return <span className="tier-symbol" role="img" aria-label={name}>{symbol}</span>;
}

// A tie names the conditions that made it one.
function tierSentence(result: Result, gap: Gap | null, tier: Tier): string[] {
  if (tier === "na" || tier === "timeout") return [];
  if (tier === "tie") return [`Tie: ${tieConditions(result, gap).join("; ")}.`];
  return [`${significanceSymbols[tier][1]}.`];
}

function evidence(row: Row, tier: Tier): string {
  const { result } = row;
  if (result.state !== "compared") return result.reason || result.state;
  return [
    ...tierSentence(result, comparisonGap(row), tier),
    `Regulator ${duration(result.candidateNs)}; comparator ${duration(result.comparatorNs)}.`,
    `${result.estimator === "mean" ? "Ratio of mean costs" : "Same-host ratio median"} ${result.ratio!.toFixed(4)}×; host ratio range ${result.minimumRatio!.toFixed(4)}–${result.maximumRatio!.toFixed(4)}×.`,
    ...(result.uncertainty ? [`Approximate 95% ratio interval ${result.uncertainty.ratioInterval.map(value => value.toFixed(4)).join(" to ")}×.`] : []),
    `${result.hosts.length} independent hosts; the observed range is not a confidence interval.`,
    ...result.warnings,
  ].join(" ");
}

function Ratio({ row, comparator, children }: { row?: Row; comparator: string; children?: React.ReactNode }) {
  if (!row) return null;
  const tier = rowSignificance(row);
  return <span className={`scan-result ${tier}`} title={evidence(row, tier)}>
    <TierSymbol tier={tier} />{row.result.state === "compared" ? comparisonText(row.result) : outcomeLabel(row.result, comparator)}{children}
  </span>;
}

type TimingSide = "candidate" | "comparator";

export function timingUncertainty(result: Result, side: TimingSide): number | null {
  const cost = side === "candidate" ? result.candidateNs : result.comparatorNs;
  if (result.state !== "compared" || !result.uncertainty || !cost || cost <= 0) return null;
  const [low, high] = result.uncertainty[side === "candidate" ? "candidateIntervalNs" : "comparatorIntervalNs"];
  return (high - low) / (2 * cost);
}

function QualityMarker({ symbol, target, label }: { symbol: string; target: string; label: string }) {
  return <sup><button type="button" className="quality-marker" title={label} aria-label={label} onClick={() => {
    const note = document.getElementById(target);
    note?.scrollIntoView({ block: "center" });
    note?.focus({ preventScroll: true });
  }}>{symbol}</button></sup>;
}

function TimingFlags({ row, side, comparator }: { row: Row; side: TimingSide; comparator: string }) {
  const uncertainty = timingUncertainty(row.result, side);
  const engine = side === "candidate" ? "Regulator" : comparator;
  return uncertainty !== null && uncertainty > .05 ? <QualityMarker symbol="*" target="quality-high"
    label={`${engine} timing uncertainty: ${percentFormat.format(100 * uncertainty)}%. Exceeds 5%.`} /> : null;
}

function LifecycleFlags({ row, comparator }: { row?: Row; comparator: string }) {
  if (!row) return null;
  const sides = (["candidate", "comparator"] as const).filter(side => (timingUncertainty(row.result, side) ?? 0) > .05);
  return sides.length > 0 ? <QualityMarker symbol="*" target="quality-high" label={sides.map(side =>
    `${side === "candidate" ? "Regulator" : comparator} timing uncertainty: ${percentFormat.format(100 * timingUncertainty(row.result, side)!)}%`).join("; ")} /> : null;
}

export function displayedMeasurements(rows: Row[]): Row[] {
  const eligible = rows.filter(row => workloadSection(row) !== "diagnostic-only" && !comparisonIssue(row) && !regularEngineRow(row));
  const displayed = eligible.filter(row => (row.population === "ordinary-scalar" && row.operation.startsWith("reused"))
    || row.population === "trino-operations"
    || ["specialized-patterns", "applications", "bulk-text", "literal-probe", "diagnostics-and-stress", "synthetic-stress"].includes(workloadSection(row)));
  for (const pair of lifecycleRows(eligible)) {
    if (pair.single) displayed.push(pair.single);
    displayed.push(pair.reused);
  }
  return [...new Map(displayed.map(row => [row.id, row])).values()];
}

export function qualityDistribution(rows: Row[], side: TimingSide) {
  // Specialized-pattern variants share one comparator measurement, carried by the uncompiled row, and an application's
  // control row shares its filtered row's.
  const measured = side === "comparator" ? rows.filter(row => (row.population !== "specialized-patterns" || specializedVariantOf(row) === uncompiledVariant)
    && !applicationControlRow(row)) : rows;
  const values = measured.map(row => timingUncertainty(row.result, side)).filter((value): value is number => value !== null).sort((a, b) => a - b);
  if (!values.length) return null;
  const quantile = (fraction: number) => {
    const index = (values.length - 1) * fraction;
    const low = Math.floor(index);
    return values[low] + (values[Math.min(low + 1, values.length - 1)] - values[low]) * (index - low);
  };
  return { count: values.length, median: quantile(.5), p90: quantile(.9), aboveFive: values.filter(value => value > .05).length };
}

const listFormat = new Intl.ListFormat("en-US");

function AboutResults({ data, language }: { data: ReportData; language: string }) {
  const platforms = listFormat.format(cpuOrder(data).map(id => data.platforms[id]));
  const languageDoc = languageDocLinks[language];
  const languageLabel = data.languages[language]?.label;
  const preliminary = data.publication?.status === "preliminary";
  return <details className="about-results" open>
    <summary>About these results</summary>
    <div className="about-results-body">
      <p>Each tab compares one Regulator API with its counterparts on prepared inputs. Timings exclude input conversion. Most tables measure warmed, reused patterns. The lifecycle table also shows compilation plus the first run. Regulator and the other JVM libraries run on {data.sources.jdk}. The report covers {platforms}. With native access, eligible DFAs can store an optional table of transition pointers off heap. Pure Java uses a Java array for that table. The other transition tables stay on the heap in both modes. LIKE has no native-memory route, so both views use the same measurements.</p>
      <p><strong>Reading ratios and symbols.</strong> For mean timings, divide Regulator’s mean by the other library’s mean to get the ratio. A ratio below 1× or a negative Δ means Regulator took less time. The <a href={`${docsLinks.howWeMeasure}#significance-tiers`}>significance tiers</a> are ▲ clear win, △ modest win, ≈ tie, ▽ modest loss and ▼ clear loss. An asterisk (*) marks a mean time when its approximate 95% interval half-width exceeds 5% of the mean. Expand a row for details or see the measurement notes below for thresholds.</p>
      {preliminary && <p><strong>Preliminary results.</strong> These timings measure pre-release builds. Measurements of the published Maven JAR would supersede them.</p>}
      <p><strong>Where Regulator can lose.</strong> For some patterns, Regulator spends more time compiling than backtracking engines such as JDK Pattern and Joni. That matters most for patterns you use only once or a few times. Even with reuse, some operations on short inputs can be slower, such as finding the first match’s bounds or counting captures. If you start with Java <code>String</code> values, factor in the extra cost of encoding them as UTF-8. See <a href={`${docsLinks.howWeMeasure}#where-regulator-loses`}>examples</a>.</p>
      <p className="about-links">
        <a href={docsLinks.howWeMeasure}>How we measure</a>
        <a href={docsLinks.readme}>README</a>
        {languageDoc && languageLabel && <a href={languageDoc}>{languageLabel} reference</a>}
        <a href={docsLinks.languages}>Pattern languages</a>
        <a href={repoUrl}>GitHub repository</a>
      </p>
    </div>
  </details>;
}

function MeasurementQuality({ rows, comparator, platform, memory, cpu, releaseVersion, overhead }: { rows: Row[]; comparator: string; platform: string; memory: string; cpu: string; releaseVersion?: string; overhead?: HarnessOverhead[] }) {
  const candidate = qualityDistribution(rows, "candidate");
  const control = qualityDistribution(rows, "comparator");
  if (!candidate || !control) return null;
  const percent = (value: number) => `${numberFormat.format(value * 100)}%`;
  return <details className="measurement-quality" aria-label="Measurement quality">
    <summary>Median timing uncertainty: Regulator {percent(candidate.median)} · {comparator} {percent(control.median)} <span className="quality-details-label">Details</span></summary>
    <div className="quality-details">
    <p>{platform} · {memory} · {candidate.count} distinct numeric comparisons on this page, including expandable stress and diagnostic groups. Rows shown in multiple tables count once.</p>
    <div className="table-scroll"><table className="quality-summary"><thead><tr><th>Timing uncertainty</th><th>Regulator</th><th>{comparator}</th></tr></thead>
      <tbody><tr><th>Median</th><td>{percent(candidate.median)}</td><td>{percent(control.median)}</td></tr>
      <tr><th>90th percentile</th><td>{percent(candidate.p90)}</td><td>{percent(control.p90)}</td></tr>
      <tr><th>Above 5%</th><td>{candidate.aboveFive} of {candidate.count}</td><td>{control.aboveFive} of {control.count}</td></tr></tbody></table></div>
    <p>Timing uncertainty is half the approximate 95% interval width divided by the mean time. JVM benchmarks use JMH and native comparators use Google Benchmark. We average iterations within processes, then processes within hosts, then hosts equally. Times from individual processes can vary more than the interval around the mean suggests. Expand a flagged row for its note or see <a href={`${docsLinks.howWeMeasure}#timing-and-uncertainty`}>How we measure</a>. Full intervals and process data are in the results download.</p>
    <details className="quality-methodology"><summary>Measurement methodology</summary>
      <p>Approximate 95% intervals resample paired hosts and whole processes (keeping repetitions within one native process together). “No clear difference” means the ratio interval includes 1, regardless of the 5% annotation threshold.</p>
      {releaseVersion === "1.0" && <p>The measurement follow-up replaced affected collections with isolated JMH forks, longer qualified timing windows and separate allocation profiling. Other results retain their original samples. The Regulator 1.0 implementation did not change.</p>}
      <p>Intervals reflect only the sampled hosts and processes and do not guarantee repeatability across future runs.{releaseVersion === "1.0" && " The full assessment also covers independent-run differences and distinct process timing levels in diagnostic workloads."}</p>
      {releaseVersion === "1.0" && <p><a href="./measurement-quality.txt" target="_blank" rel="noreferrer">Full measurement-quality assessment</a></p>}
    </details>
    {releaseVersion === "1.0" && <PlatformMeasurements cpu={cpu} />}
    {overhead && overhead.length > 0 && <HarnessOverheadTable overhead={overhead} platform={platform} />}
    </div>
  </details>;
}

const harnessLabels: Record<string, string> = { jvm: "JMH (Java engines)", "native-re2": "Google Benchmark (native RE2)", "native-rust": "Google Benchmark (Rust regex crate)" };
const harnessOperations: Array<[string, string]> = [["reusedContains", "Contains"], ["reusedCount", "Count"], ["reusedFind", "Find"]];

function HarnessOverheadTable({ overhead, platform }: { overhead: HarnessOverhead[]; platform: string }) {
  const harnesses = Object.keys(harnessLabels).filter(harness => overhead.some(entry => entry.harness === harness));
  const cases = [...new Set(overhead.map(entry => entry.caseId))];
  const time = (harness: string, operation: string) => overhead.find(entry => entry.harness === harness && entry.operation === operation)?.medianNs;
  return <details className="quality-methodology"><summary>Harness overhead</summary>
    <p>Each harness times a null engine that returns the input’s byte length through the same call boundary as its measured engines, using the inputs of {cases.join(", ")}. Values on {platform} are the median of the three host medians and show harness cost alone, not a comparison.</p>
    <div className="table-scroll"><table className="quality-summary"><thead><tr><th>ns per input</th>{harnessOperations.map(([operation, label]) => <th key={operation}>{label}</th>)}</tr></thead>
      <tbody>{harnesses.map(harness => <tr key={harness}><th>{harnessLabels[harness]}</th>
        {harnessOperations.map(([operation]) => { const ns = time(harness, operation); return <td key={operation}>{ns === undefined ? "–" : numberFormat.format(ns)}</td>; })}</tr>)}</tbody></table></div>
  </details>;
}

function PlatformMeasurements({ cpu }: { cpu: string }) {
  // Fixed 256 KiB C++ control observations from the 1.0 measurement follow-up.
  const controls = ({ r8g: ["0.06%", "0.03%"], r9g: ["0.44%", "0.24%"], r8i: ["1.03%", "0.41%"] } as Record<string, string[]>)[cpu];
  return <>
    {controls && <details className="quality-methodology"><summary>Platform measurements: native controls</summary>
      <p>Across 270 instances of this CPU family, fixed 256 KiB native RE2 controls had host-to-host coefficients of variation of {controls[0]} for Easy0 and {controls[1]} for Easy2. These are standard deviations relative to mean cost, not confidence intervals or minimum-to-maximum ranges.</p>
      <p>These controls describe those workloads under the follow-up collection conditions, not inherent machine variability. Large native working sets can vary substantially more.</p>
    </details>}
  </>;
}

function MeasurementNotes({ rows }: { rows: Row[] }) {
  const high = rows.some(row => (["candidate", "comparator"] as const).some(side => (timingUncertainty(row.result, side) ?? 0) > .05));
  const compared = rows.some(row => row.result.state === "compared");
  if (!high && !compared) return null;
  const { tieGap, clearGap, tieRatio, clearRatio } = significance;
  const symbol = (tier: Significance) => <TierSymbol tier={tier} />;
  return <section id="measurement-notes" className="measurement-notes" aria-label="Measurement notes"><h2>Measurement notes</h2>
    {high && <p id="quality-high" tabIndex={-1}><strong>* Higher uncertainty.</strong> For the marked timing, the approximate 95% interval half-width exceeds 5% of the mean. In lifecycle tables, the marker can apply to either engine; expand the row to see which. This flags timing uncertainty, not a failed measurement.</p>}
    {compared && <p><strong>Reading a comparison.</strong> Engine comparisons use both the ratio and the absolute time gap. For text processing, literal-probe and stress rows, the gap is per input byte when available. Otherwise it is per call.
      A row is a tie ({symbol("tie")}, gray) if any one of these holds: the gap is under {tieGap.byte} ns/byte or {tieGap.call} ns/call; the ratio is within {tieRatio[0]}×–{tieRatio[1]}×; or either the host ratio range or 95% ratio interval includes 1.0.
      A clear win or loss ({symbol("clear-win")} or {symbol("clear-loss")}, full green or red) requires both a gap of at least {clearGap.byte} ns/byte or {clearGap.call} ns/call and a ratio of at most {clearRatio[0]}× or at least {clearRatio[1]}×.
      Remaining wins and losses are modest ({symbol("modest-win")} or {symbol("modest-loss")}, pale green or red). Gains between Regulator variants use only the ratio and its interval. Where shown, the gain interval is a conservative range without a calibrated confidence level. Hover over a tie to see which conditions applied. <a href={`${docsLinks.howWeMeasure}#significance-tiers`}>Full rules</a>.
      <span className="significance-legend">{(Object.keys(significanceSymbols) as Significance[]).map(tier => <span key={tier} className={`scan-result ${tier}`}>{symbol(tier)}{significanceSymbols[tier][1].toLowerCase()}</span>)}</span></p>}
  </section>;
}

function Header({ label, column, sort, setSort, title }: {
  label: string; column: string; sort: Sort; setSort: (sort: Sort) => void; title?: string;
}) {
  const active = sort?.key === column;
  return <th aria-sort={active ? sort.descending ? "descending" : "ascending" : "none"}>
    <button type="button" className="sort-button" title={title} onClick={() => setSort({ key: column, descending: active ? !sort.descending : false })}>
      {label}<span aria-hidden="true">{active ? sort.descending ? "↓" : "↑" : "↕"}</span>
    </button>
  </th>;
}

function operationDescription(row: Row): string {
  if (row.workload?.columnRows != null) return "Count the rows of one column that match a warmed LIKE pattern.";
  const operation = row.operation === "execute" ? row.model : row.operation;
  // Only Trino's API has an extractAll call that returns a Slice list; other languages' rows loop over a matcher.
  if (operation === "extractAll" && row.language !== "trino") return "Extract the selected capture from every match.";
  return ({
    count: "Count all non-overlapping matches in the input.",
    "count-spans": "Find all matches and sum their matched lengths.",
    "count-captures": "Find all matches and count participating capture groups, including the whole match.",
    grep: "Test each line for a match and count matching lines.",
    "grep-captures": "Find the first match on each line and count its participating capture groups.",
    compile: "Construct the pattern without executing it.",
    reusedContains: "Test one input for a match, reusing a warmed pattern.",
    reusedCount: "Count matches in one input, reusing a warmed pattern.",
    reusedFind: "Find the first match’s bounds in one input, reusing a warmed pattern.",
    singleUseContains: "Compile the pattern, then test one input for a match.",
    singleUseCount: "Compile the pattern, then count matches in one input.",
    singleUse: "Compile the LIKE pattern, then match one input.",
    matches: "Match one complete input using a warmed LIKE pattern.",
    contains: "Test one input for a match.",
    extract: "Extract the selected capture from the first match.",
    extractAll: "Extract the selected capture from every match into a Slice list.",
    split: "Split the input at matches and return a Slice list.",
    replace: "Replace matches and construct the resulting Slice.",
    replaceLambda: "Replace matches using a capture-based function and construct the resulting Slice.",
    "browser-parse": "Parse every user agent in uap-core’s browser test file using the browser rules.",
    "os-parse": "Parse every user agent in uap-core’s OS test file using the OS rules.",
    "os-parse-ua": "Parse every user agent in uap-core’s browser test file using the OS rules, as a full parse does.",
    "browser-build": "Build the browser-rule parser from its rule text.",
    "os-build": "Build the OS-rule parser from its rule text.",
  } as Record<string, string>)[operation] || operationName(operation);
}

// Variants are labelled rows measured beside the summary row, such as each specialized-pattern variant.
type EvidenceProps = { row: Row; reused?: Row; variants?: Array<{ label: string; row: Row }>; comparator: string; hideOperation?: boolean; missingSingle?: boolean };

export function budgetLabel(bytes: number): string {
  return `${new Intl.NumberFormat("en-US", { maximumFractionDigits: 2 }).format(bytes / 2 ** 20)} MiB`;
}

// The leading space separates the pill from the row name in copied text and for screen readers.
function BudgetPill({ bytes }: { bytes: number }) {
  return <>{" "}<span className="budget-pill" title={`Every engine with a memory limit runs this row at a ${budgetLabel(bytes)} budget`}>{budgetLabel(bytes)} budget</span></>;
}

function Name(props: EvidenceProps) {
  const [open, setOpen] = useState(false);
  const { row, hideOperation = false } = props;
  return <details className="row-evidence" onToggle={event => setOpen(event.currentTarget.open)}>
    <summary>{row.name.replace(/^everyday\//, "")}{row.memoryBudgetBytes != null && <BudgetPill bytes={row.memoryBudgetBytes} />}{!hideOperation && <small>{row.operation === "execute" ? row.model : operationName(row.operation)}</small>}</summary>
    {open && <RowEvidence {...props} />}
  </details>;
}

export function RowEvidence({ row, reused, variants, comparator, missingSingle = false }: EvidenceProps) {
  const reason = (result: Result) => result.reason?.replace(/\bcandidate:/g, "Regulator:").replace(/\bcomparator:/g, `${comparator}:`);
  const commentary = workloadCommentary(reused ?? row);
  const singleUseCommentary = reused ? workloadCommentary(row).performance : undefined;
  const phases: Array<{ label?: string; variation: string; row: Row }> = variants?.map(variant => ({ ...variant, variation: `${variant.label} measurement variation` }))
    ?? (reused ? [{ label: "Single use", variation: "Single-use measurement variation", row }, { label: "Multi-use", variation: "Multi-use measurement variation", row: reused }]
      : [{ variation: "Measurement variation", row }]);
  return <div className="row-evidence-body">
      {missingSingle && <p>Single-use timings were not collected with Trino’s DFA enabled, so single-use cells are blank.</p>}
      {comparisonIssue(row) && <p>{comparisonIssue(row)!.reason}</p>}
      {phases.map(phase => phase.row.result.reason && <p key={phase.variation}>{phase.label && `${phase.label}: `}{reason(phase.row.result)}</p>)}
      {(commentary.description || row.workload?.description) && <><h4>What this tests</h4><p>{commentary.description ?? row.workload?.description}</p></>}
      {singleUseCommentary && singleUseCommentary !== commentary.performance && <><h4>Single-use performance context</h4><p>{singleUseCommentary}</p></>}
      {commentary.performance && <><h4>{reused && singleUseCommentary !== commentary.performance ? "Multi-use performance context" : "Performance context"}</h4><p>{commentary.performance}</p></>}
      {(row.workload?.pattern !== undefined || row.mapping?.patternPreview !== undefined) && <><h4>Pattern</h4><pre>{row.workload?.pattern ?? row.mapping?.patternPreview}</pre></>}
      {row.patternSummary && <p>This pattern contains {numberFormat.format(row.patternSummary.bytes / 1000)} KB of regex text. Only a short preview is shown.
        {row.patternSummary.sourceUrl && <> See the <a href={row.patternSummary.sourceUrl}>benchmark definition and pattern source</a>.</>}
        {row.patternSummary.fullPatternAvailable && <> The full pattern is also included in the full results download.</>}</p>}
      {row.workload?.flags?.length ? <p>Flags: {row.workload.flags.join(", ")}</p> : null}
      {row.memoryBudgetBytes != null && <><h4>Memory budget</h4><p>This row uses a {budgetLabel(row.memoryBudgetBytes)} memory budget for compilation and execution instead of each engine’s default. Every engine with a memory limit applies it: Regulator, the Rust crate (the full budget for the compiled program and for each lazy DFA cache), and native RE2 (max_mem). JDK Pattern and Joni have no memory limit. Rows without a budget pill use each engine’s default.</p></>}
      <p>{operationDescription(row)}{reused && ` ${operationDescription(reused)}`}</p>
      {row.inputBytes != null && <p>{new Intl.NumberFormat("en-US", { maximumFractionDigits: 2 }).format(row.inputBytes)} input bytes per operation{!Number.isInteger(row.inputBytes) && " on average"}.</p>}
      {row.workload?.inputDescription && <p>{row.workload.inputDescription}</p>}
      {row.workload?.inputs && <><h4>Rotating inputs</h4>{row.workload.inputs.map((input, index) => <pre key={index}>{input.text}</pre>)}</>}
      {phases.map(phase => <MeasurementAnnotations key={phase.variation} row={phase.row} comparator={comparator} phase={phase.label} />)}
      {phases.map(phase => !phase.row.result.uncertainty && phase.row.measurementWarnings?.length
        ? <Fragment key={phase.variation}><h4>{phase.variation}</h4><p>{phase.row.measurementWarnings.join(". ")}.</p></Fragment> : null)}
      {row.mapping && !row.result.reason && !["identical", "direct"].includes(row.mapping.status) && <p>{row.mapping.reason}</p>}
    </div>;
}

function MeasurementAnnotations({ row, comparator, phase }: { row: Row; comparator: string; phase?: string }) {
  const notes: string[] = [];
  for (const side of ["candidate", "comparator"] as const) {
    const uncertainty = timingUncertainty(row.result, side);
    if (uncertainty !== null && uncertainty > .05) {
      notes.push(`* ${side === "candidate" ? "Regulator" : comparator} timing uncertainty: ${percentFormat.format(100 * uncertainty)}%, above the 5% annotation threshold.`);
    }
  }
  if (!notes.length) return null;
  return <><h4>{phase ? `${phase} measurement notes` : "Measurement notes"}</h4>
    {notes.map(note => <p key={note}>{note}</p>)}</>;
}

function operationName(operation: string): string {
  return ({ reusedContains: "contains", reusedCount: "count", reusedFind: "find", singleUseContains: "single-use contains", singleUseCount: "single-use count", compile: "construction", singleUse: "single use", matches: "reused match" } as Record<string, string>)[operation] || operation;
}

function ResultsTable({ rows, comparator, hideOperation }: { rows: Row[]; comparator: string; hideOperation?: boolean }) {
  const [sort, setSort] = useState<Sort>(null);
  const bytes = rows.some(row => !comparisonIssue(row) && row.result.deltaNsPerByte != null);
  const numeric = rows.some(row => row.result.candidateNs != null || row.result.comparatorNs != null);
  const comparable = rows.some(row => !comparisonIssue(row));
  const ordered = sorted(rows, sort, (row, key) => key === "name" ? row.name : comparisonIssue(row) && ["ratio", "deltaNs", "deltaNsPerByte"].includes(key) ? null : (row.result as unknown as Record<string, SortValue>)[key]);
  return <div className="table-scroll"><table className="measurement-table">
    <thead><tr>
      <Header label="Pattern / workload" column="name" sort={sort} setSort={setSort} />
      {numeric && <><Header label="Regulator" column="candidateNs" sort={sort} setSort={setSort} />
        <Header label={comparator} column="comparatorNs" sort={sort} setSort={setSort} /></>}
      <Header label={`vs ${comparator}`} column="ratio" sort={sort} setSort={setSort} />
      {numeric && comparable && <Header label="Δ / operation" column="deltaNs" sort={sort} setSort={setSort} />}
      {bytes && <Header label="Δ ns / byte" column="deltaNsPerByte" sort={sort} setSort={setSort} />}
    </tr></thead>
    <tbody>{ordered.map(row => <tr key={row.id} className={`comparison-row ${comparisonIssue(row) ? "na" : rowSignificance(row)}`}>
      <td><Name row={row} comparator={comparator} hideOperation={hideOperation} /></td>
      {numeric && <><td className="measurement">{duration(row.result.candidateNs)}<TimingFlags row={row} side="candidate" comparator={comparator} /></td><td className="measurement">{duration(row.result.comparatorNs)}<TimingFlags row={row} side="comparator" comparator={comparator} /></td></>}
      <td className="measurement">{comparisonIssue(row) ? <span>{comparisonIssue(row)!.label}</span> : <Ratio row={row} comparator={comparator} />}</td>
      {numeric && comparable && <td className="measurement delta">{!comparisonIssue(row) && duration(row.result.deltaNs, true)}</td>}
      {bytes && <td className="measurement delta" title={row.result.deltaNsPerByte != null ? `${row.result.deltaNsPerByte} ns per input byte` : ""}>
        {!comparisonIssue(row) && row.result.deltaNsPerByte != null && `${row.result.deltaNsPerByte < 0 ? "−" : row.result.deltaNsPerByte > 0 ? "+" : ""}${numberFormat.format(Math.abs(row.result.deltaNsPerByte))}`}
      </td>}
    </tr>)}</tbody>
  </table></div>;
}

// Application rows in reading order: each operation, its rules as written before simplified, and Regulator's
// filtered collection before its loop control.
const applicationOperations = ["browser-parse", "os-parse", "os-parse-ua", "browser-build", "os-build"];
// The Rust page's applications compare with the regex-filtered crate, the engine uap-rust uses, not the regex crate
// the rest of the page compares with.
const applicationComparators: Record<string, string> = { rust: "regex-filtered" };

function applicationControlRow(row: Row): boolean {
  return row.population === "applications" && row.caseId.endsWith("/loop");
}

export function applicationRows(rows: Row[]): Row[] {
  const simplified = (row: Row) => Number(row.caseId.includes("/simplified/"));
  return rows.filter(row => row.population === "applications").sort((left, right) =>
    applicationOperations.indexOf(left.operation) - applicationOperations.indexOf(right.operation)
      || simplified(left) - simplified(right)
      || Number(applicationControlRow(left)) - Number(applicationControlRow(right)));
}

// Only these collected LIKE workloads select Trino's DFA when enabled; LIKE_DFA_PATTERNS in
// scripts/publication_data.py keeps the same set public.
function likeDfaVariant(row: Row): boolean {
  return row.language === "like" && /^trino-like\/ANY_(ASCII|MULTIBYTE)(\/optimized)?$/.test(row.caseId);
}

type Lifecycle = { id: string; name: string; single?: Row; reused: Row; breakEven: number | null; reason: string };

// Default reading order follows workload purpose, never measured performance.
const likeWorkloadOrder = [
  "PREFIX_LARGE", "SUFFIX_LARGE", "EXACT_MATCH", "CONTAINS_LATE", "CONTAINS_ABSENT",
  "ORDERED_LATE", "MIXED_LATE", "MIXED_ABSENT", "WILDCARD_CHAIN", "ANY_ASCII", "ANY_MULTIBYTE",
];

export function lifecycleRows(rows: Row[]): Lifecycle[] {
  const byKey = new Map(rows.map(row => [`${row.caseId}/${row.operation}`, row]));
  const lifecycle: Lifecycle[] = rows.filter(row => ["singleUseContains", "singleUseCount", "singleUse"].includes(row.operation)).map(single => {
    const reusedName = single.operation === "singleUse" ? "matches" : single.operation.replace("singleUse", "reused");
    const reused = byKey.get(`${single.caseId}/${reusedName}`);
    if (!reused) throw new Error(`Missing reused lifecycle partner for ${single.id}`);
    const bothCompared = single.result.state === "compared" && reused.result.state === "compared";
    const unresolved = comparisonIssue(single) || comparisonIssue(reused)
      || (single.result.uncertainty ? intervalIncludesOne(single.result) : single.result.warnings.length > 0)
      || (reused.result.uncertainty ? intervalIncludesOne(reused.result) : reused.result.warnings.length > 0);
    const deficit = single.result.deltaNs!;
    const saving = -reused.result.deltaNs!;
    // One single-use operation already includes the first execution. Each
    // subsequent use adds the measured reused-operation difference.
    const breakEven = bothCompared && !unresolved ? deficit <= 0 ? 1 : saving > 0 ? 1 + Math.ceil(deficit / saving) : null : null;
    const reason = !bothCompared ? "Cannot estimate without both lifecycle comparisons" : unresolved ? "No reliable estimate (ratio interval includes 1, timing warning or incomparable operations)"
      : deficit <= 0 ? saving < 0 ? "No slower on first use, but slower on each reuse, so Regulator can fall behind" : "At least as fast from first use"
      : saving <= 0 ? "Does not catch up (no per-use saving)" : "Estimated from separately measured single-use and multi-use operations";
    const suffix = single.language !== "like" ? ` · ${operationName(reused.operation)}`
      : likeDfaVariant(single) ? ` · DFA ${single.caseId.endsWith("/optimized") ? "enabled" : "disabled"}` : "";
    const name = ({
      "trino-like/SUFFIX_LARGE": "suffix, 6 bytes · 32 KiB input",
      "trino-like/PREFIX_LARGE": "prefix, 6 bytes · 32 KiB input",
      "trino-like/ORDERED_DENSE_FALSE": "ordered dense false · stress test",
    } as Record<string, string>)[single.caseId] ?? single.name.replace(/^everyday\//, "");
    return { id: single.id, name: name + suffix, single, reused, breakEven, reason };
  });
  for (const reused of rows.filter(row => likeDfaVariant(row) && row.caseId.endsWith("/optimized") && row.operation === "matches")) {
    if (byKey.has(`${reused.caseId}/singleUse`)) continue;
    const disabledIndex = lifecycle.findIndex(row => row.reused.caseId === reused.caseId.replace(/\/optimized$/, ""));
    const name = disabledIndex >= 0 ? lifecycle[disabledIndex].name.replace(/ · DFA disabled$/, "") : reused.name;
    const enabled = { id: reused.id, name: `${name} · DFA enabled`, reused, breakEven: null, reason: "Single-use timings not collected" };
    lifecycle.splice(disabledIndex >= 0 ? disabledIndex + 1 : lifecycle.length, 0, enabled);
  }
  if (lifecycle.every(row => row.reused.language === "like")) {
    const rank = (row: Lifecycle) => {
      const scenario = row.reused.caseId.split("/")[1];
      if (scenario === "ORDERED_DENSE_FALSE") return likeWorkloadOrder.length + 1;
      const index = likeWorkloadOrder.indexOf(scenario);
      return index < 0 ? likeWorkloadOrder.length : index;
    };
    lifecycle.sort((left, right) => rank(left) - rank(right)
      || Number(left.reused.caseId.endsWith("/optimized")) - Number(right.reused.caseId.endsWith("/optimized")));
  }
  return lifecycle;
}

function LifecycleTable({ rows, like, comparator }: { rows: Row[]; like: boolean; comparator: string }) {
  const [sort, setSort] = useState<Sort>(null);
  const lifecycle = lifecycleRows(rows);
  const bytes = lifecycle.some(row => row.reused.result.deltaNsPerByte != null);
  const ordered = sorted(lifecycle, sort, (row, key) => {
    if (key === "name") return row.name;
    if (key === "breakEven") return row.breakEven;
    if (key === "reusedBytes") return row.reused.result.deltaNsPerByte;
    return key === "single" ? row.single?.result.ratio : key === "singleDelta" ? row.single?.result.deltaNs
      : key === "reused" ? row.reused.result.ratio : row.reused.result.deltaNs;
  });
  return <div className="table-scroll"><table className="measurement-table lifecycle-table"><thead><tr>
    {[[like ? "Pattern" : "Pattern / operation", "name"], ["Single use", "single"], ["Single-use Δ", "singleDelta"], ["Multi-use", "reused"], ["Per-use Δ", "reusedDelta"], ...(bytes ? [["Δ ns / byte", "reusedBytes"]] : []), ...(!like ? [["Break-even uses", "breakEven"]] : [])].map(([label, column]) => <Header key={column} label={label} column={column} sort={sort} setSort={setSort} title={column === "reusedBytes" ? "Multi-use time difference per input byte" : undefined} />)}
  </tr></thead><tbody>{ordered.map(row => <tr key={row.id}>
    <td><Name row={{ ...(row.single ?? row.reused), name: row.name }} reused={row.single ? row.reused : undefined} comparator={comparator} hideOperation={like} missingSingle={!row.single} /></td>
    <td className="measurement"><Ratio row={row.single} comparator={comparator}><LifecycleFlags row={row.single} comparator={comparator} /></Ratio></td>
    <td className={`measurement delta ${row.single ? rowSignificance(row.single) : ""}`}>{duration(row.single?.result.deltaNs, true)}</td>
    <td className="measurement"><Ratio row={row.reused} comparator={comparator}><LifecycleFlags row={row.reused} comparator={comparator} /></Ratio></td>
    <td className={`measurement delta ${rowSignificance(row.reused)}`}>{duration(row.reused.result.deltaNs, true)}</td>
    {bytes && <td className={`measurement delta ${rowSignificance(row.reused)}`} title={row.reused.result.deltaNsPerByte != null ? `${row.reused.result.deltaNsPerByte} ns per input byte` : ""}>
      {row.reused.result.deltaNsPerByte != null && `${row.reused.result.deltaNsPerByte < 0 ? "−" : row.reused.result.deltaNsPerByte > 0 ? "+" : ""}${numberFormat.format(Math.abs(row.reused.result.deltaNsPerByte))}`}
    </td>}
    {!like && <td className="measurement" title={row.reason}>{!row.single ? "" : row.breakEven === 1 ? "first use" : row.breakEven != null ? row.breakEven.toLocaleString() : "not determined"}</td>}
  </tr>)}</tbody></table></div>;
}

type LiteralProbe = { id: string; name: string; distribution: string; standard: Row; tuned: Row; gain: Result };

const literalProbeWorkloads: Record<string, { name: string; description: string }> = {
  "literal-probe/sherlock-exactly": { name: "exactly · Sherlock Holmes text",
    description: "Count the word exactly in the Sherlock Holmes text from the rebar benchmark corpus. The tuned row uses the English text byte-frequency preset." },
  "literal-probe/gharchive-pull-request-event": { name: "\"type\":\"PullRequestEvent\" · GitHub events JSON",
    description: "Count pull request events in the first 8 MiB of one hour of GitHub public events from GH Archive. The tuned row uses the JSON byte-frequency preset." },
  "literal-probe/nginx-mozilla": { name: "Mozilla/5.0 · nginx access log",
    description: "Count Mozilla/5.0 user agents in the second half of the elastic/examples nginx access log. The tuned distribution is learned from up to 256 KiB of whole lines from the first half of each of the Apache and nginx logs, and is built before timing." },
};
const distributionLabels: Record<string, string> = {
  "english-text": "English text preset", json: "JSON preset", "sampled-log-lines": "Learned from sample logs",
};

// Each literal-probe distribution runs on its own hosts beside its own comparator
// run; specialized-pattern variants share each host's comparator run. Either way,
// dividing the two comparator-relative ratios cancels host speed from the
// variant's gain over its baseline. Dividing the far ends of their intervals gives
// a conservative envelope, not a calibrated interval, so the usual
// no-clear-difference rule applies to the gain. Warnings paired host by host, when
// supplied, replace the two variants' warnings against the comparator.
export function variantGain(variant: Result, baseline: Result, pairedWarnings?: string[]): Result {
  const failed = [variant, baseline].find(result => result.state !== "compared");
  if (failed) return { state: failed.state, reason: failed.reason, warnings: [], hosts: [] };
  const [variantLow, variantHigh] = variant.uncertainty?.ratioInterval ?? [];
  const [baselineLow, baselineHigh] = baseline.uncertainty?.ratioInterval ?? [];
  // Only ratio and ratioInterval are read; the other fields only satisfy the Result type.
  const uncertainty = variant.uncertainty && baseline.uncertainty ? {
    method: "conservative-ratio-envelope", level: Math.min(variant.uncertainty.level, baseline.uncertainty.level),
    ratioInterval: [variantLow! / baselineHigh!, variantHigh! / baselineLow!] as [number, number],
    candidateIntervalNs: variant.uncertainty.candidateIntervalNs, comparatorIntervalNs: baseline.uncertainty.candidateIntervalNs,
    forkMeanRangeNs: { candidate: variant.uncertainty.forkMeanRangeNs.candidate, comparator: baseline.uncertainty.forkMeanRangeNs.candidate },
  } : undefined;
  return { state: "compared", ratio: variant.ratio! / baseline.ratio!, ...(uncertainty ? { uncertainty } : {}),
    warnings: pairedWarnings ?? [...new Set([...baseline.warnings, ...variant.warnings])], hosts: [] };
}

function Gain({ result, label }: { result?: Result; label: string }) {
  if (!result) return null;
  const tier = significanceTier(result, null);
  return <span className={`scan-result ${tier}`}
    title={result.state === "compared" ? [...tierSentence(result, null, tier), `${label}: ${result.ratio!.toFixed(4)}×.${result.uncertainty ? ` Conservative interval ${result.uncertainty.ratioInterval.map(value => value.toFixed(4)).join(" to ")}×.` : ""}`].join(" ") : result.reason}><TierSymbol tier={tier} />{comparisonText(result)}</span>;
}

export function literalProbeRows(rows: Row[]): LiteralProbe[] {
  const probes = rows.filter(row => row.population === "literal-probe");
  const byCase = new Map(probes.map(row => [row.caseId, row]));
  for (const tuned of probes.filter(row => row.caseId.endsWith("/tuned"))) {
    if (!byCase.has(tuned.caseId.replace(/\/tuned$/, ""))) throw new Error(`Missing default literal-probe partner for ${tuned.id}`);
  }
  return probes.filter(row => !row.caseId.endsWith("/tuned")).map(standard => {
    const tuned = byCase.get(`${standard.caseId}/tuned`);
    if (!tuned) throw new Error(`Missing tuned literal-probe partner for ${standard.id}`);
    return { id: standard.id, name: literalProbeWorkloads[standard.caseId]?.name ?? standard.name,
      distribution: distributionLabels[tuned.family] ?? tuned.family, standard, tuned, gain: variantGain(tuned.result, standard.result) };
  });
}

function LiteralProbeTable({ rows, comparator }: { rows: Row[]; comparator: string }) {
  const [sort, setSort] = useState<Sort>(null);
  const ordered = sorted(literalProbeRows(rows), sort, (row, key) => ({
    name: row.name, distribution: row.distribution, comparatorNs: row.standard.result.comparatorNs,
    standardNs: row.standard.result.candidateNs, tunedNs: row.tuned.result.candidateNs,
    standard: row.standard.result.ratio, tuned: row.tuned.result.ratio, gain: row.gain.ratio,
  } as Record<string, SortValue>)[key]);
  return <div className="table-scroll"><table className="measurement-table literal-probe-table"><thead><tr>
    {[["Pattern · corpus", "name"], ["Tuned distribution", "distribution"], [`${comparator} (default run)`, "comparatorNs"], ["Regulator default", "standardNs"], ["Regulator tuned", "tunedNs"],
      [`Default vs ${comparator}`, "standard"], [`Tuned vs ${comparator}`, "tuned"], ["Tuned vs default", "gain"]].map(([label, column]) =>
      <Header key={column} label={label} column={column} sort={sort} setSort={setSort} />)}
  </tr></thead><tbody>{ordered.map(row => <tr key={row.id}>
    <td><Name row={{ ...row.standard, name: row.name, workload: { ...row.standard.workload, description: literalProbeWorkloads[row.standard.caseId]?.description } }} comparator={comparator} hideOperation /></td>
    <td>{row.distribution}</td>
    <td className="measurement">{duration(row.standard.result.comparatorNs)}</td>
    <td className="measurement">{duration(row.standard.result.candidateNs)}</td>
    <td className="measurement">{duration(row.tuned.result.candidateNs)}</td>
    <td className="measurement"><Ratio row={row.standard} comparator={comparator}><LifecycleFlags row={row.standard} comparator={comparator} /></Ratio></td>
    <td className="measurement"><Ratio row={row.tuned} comparator={comparator}><LifecycleFlags row={row.tuned} comparator={comparator} /></Ratio></td>
    <td className="measurement"><Gain result={row.gain} label="Tuned ratio divided by default ratio" /></td>
  </tr>)}</tbody></table></div>;
}

type SpecializedVariant = { key: "uncompiled" | "compiled"; suffix: string; label: string };
type SpecializedPattern = { id: string; anchor: Row; variants: Partial<Record<SpecializedVariant["key"], Row>>;
  gain?: Result; evidence: Array<{ label: string; row: Row }> };

// Column order. The default compile interprets the pattern's scan plan; compilation to bytecode is opt-in.
const specializedVariants: SpecializedVariant[] = [
  { key: "uncompiled", suffix: "", label: "Uncompiled" },
  { key: "compiled", suffix: "/generated", label: "Compiled" },
];
const [uncompiledVariant, compiledVariant] = specializedVariants;

// Regular-engine rows stay in the data and downloads; the page compares compiled and uncompiled patterns only.
function regularEngineRow(row: Row): boolean {
  return row.population === "specialized-patterns" && row.caseId.endsWith("/regular-engine");
}

function specializedVariantOf(row: Row): SpecializedVariant {
  return specializedVariants.find(variant => variant.suffix && row.caseId.endsWith(variant.suffix)) ?? uncompiledVariant;
}

// Each pattern's compiled gain is over its uncompiled row, computed once per pattern.
export function specializedPatternRows(rows: Row[]): SpecializedPattern[] {
  const patterns = rows.filter(row => row.population === "specialized-patterns" && !regularEngineRow(row));
  const anchorKey = (row: Row) => `${row.caseId.slice(0, row.caseId.length - specializedVariantOf(row).suffix.length)}/${row.operation}`;
  const byAnchor = new Map<string, SpecializedPattern>(patterns.filter(row => specializedVariantOf(row) === uncompiledVariant)
    .map(anchor => [anchorKey(anchor), { id: anchor.id, anchor, variants: { uncompiled: anchor }, evidence: [] }]));
  for (const row of patterns.filter(row => specializedVariantOf(row) !== uncompiledVariant)) {
    const pattern = byAnchor.get(anchorKey(row));
    if (!pattern) throw new Error(`Missing uncompiled partner for ${row.id}`);
    pattern.variants[specializedVariantOf(row).key] = row;
  }
  for (const pattern of byAnchor.values()) {
    pattern.evidence = specializedVariants.flatMap(variant => pattern.variants[variant.key] ? [{ label: variant.label, row: pattern.variants[variant.key]! }] : []);
    const compiled = pattern.variants.compiled;
    if (!compiled) continue;
    // The importer pairs each host's two variant times; their warnings against the comparator do not apply.
    const warnings = compiled.variantGainWarnings?.[pattern.anchor.id];
    if (!warnings) throw new Error(`Missing host-paired gain warnings for ${compiled.id}`);
    pattern.gain = variantGain(compiled.result, pattern.anchor.result, warnings);
  }
  return [...byAnchor.values()];
}

function SpecializedPatternTable({ rows, like, comparator }: { rows: Row[]; like: boolean; comparator: string }) {
  const [sort, setSort] = useState<Sort>(null);
  const ordered = sorted(specializedPatternRows(rows), sort, (pattern, key) => ({
    name: `${pattern.anchor.name} ${pattern.anchor.operation}`, comparatorNs: pattern.anchor.result.comparatorNs, gain: pattern.gain?.ratio,
    ...Object.fromEntries(specializedVariants.flatMap(variant => [[`${variant.key}Ns`, pattern.variants[variant.key]?.result.candidateNs],
      [`${variant.key}Ratio`, pattern.variants[variant.key]?.result.ratio]])),
  } as Record<string, SortValue>)[key]);
  const [uncompiled, compiled] = [uncompiledVariant.label, compiledVariant.label];
  return <div className="table-scroll"><table className="measurement-table specialized-pattern-table"><thead><tr>
    <Header label={like ? "Pattern" : "Pattern / operation"} column="name" sort={sort} setSort={setSort} />
    <Header label={comparator} column="comparatorNs" sort={sort} setSort={setSort} title={`${comparator}, measured once per host and shared by both Regulator variants`} />
    {specializedVariants.map(variant => <Header key={variant.key} label={variant.label} column={`${variant.key}Ns`} sort={sort} setSort={setSort} />)}
    <Header label={`${uncompiled} vs ${comparator}`} column="uncompiledRatio" sort={sort} setSort={setSort} />
    <Header label={`${compiled} vs ${uncompiled.toLowerCase()}`} column="gain" sort={sort} setSort={setSort} />
    <Header label={`${compiled} vs ${comparator}`} column="compiledRatio" sort={sort} setSort={setSort} />
  </tr></thead><tbody>{ordered.map(pattern => <tr key={pattern.id}>
    <td><Name row={pattern.anchor} variants={pattern.evidence} comparator={comparator} hideOperation={like} /></td>
    <td className="measurement">{duration(pattern.anchor.result.comparatorNs)}<TimingFlags row={pattern.anchor} side="comparator" comparator={comparator} /></td>
    {specializedVariants.map(variant => {
      const row = pattern.variants[variant.key];
      return <td key={variant.key} className="measurement">{row && <>{duration(row.result.candidateNs)}<TimingFlags row={row} side="candidate" comparator={comparator} /></>}</td>;
    })}
    <td className="measurement"><Ratio row={pattern.variants.uncompiled} comparator={comparator} /></td>
    <td className="measurement"><Gain result={pattern.gain} label={`${compiled} ratio divided by ${uncompiled.toLowerCase()} ratio`} /></td>
    <td className="measurement"><Ratio row={pattern.variants.compiled} comparator={comparator} /></td>
  </tr>)}</tbody></table></div>;
}

function selectionFromUrl(data?: Pick<ReportData, "platforms" | "languages">): Selection {
  const parameters = new URLSearchParams(typeof window === "undefined" ? "" : window.location.hash.slice(1));
  const available = data ? cpuOrder(data) : cpuOrders.flat();
  const languages = data ? languageOrder(data) : languageOrders[0];
  return { language: languages.includes(parameters.get("language") || "") ? parameters.get("language")! : languages[0],
    cpu: available.includes(parameters.get("cpu") || "") ? parameters.get("cpu")! : data ? available[0] : "c9g",
    memory: parameters.get("memory") === "safe" ? "safe" : "native" };
}

export function LanguageReport({ data, selection = selectionFromUrl(data), onSelect, loading, error, onRetry }: {
  data: ReportData; selection?: Selection; onSelect?: (selection: Selection) => void;
  loading?: boolean; error?: string | null; onRetry?: () => void;
}) {
  const select = (changes: Partial<Selection>) => {
    const next = { ...selection, ...changes };
    onSelect?.(next);
    window.location.hash = new URLSearchParams(next).toString();
  };
  const { language, cpu, memory } = selection;
  const comparator = data.languages[language].comparator;
  const applicationComparator = applicationComparators[language] ?? comparator;
  // The 1.0 preliminary snapshot mixed development revisions with median estimates. A later release's mixed report
  // keeps each row's mean estimate and warnings, so it renders like a candidate build.
  const mixed = data.publication?.sourcePolicy === "mixed-development-revisions" && !data.sources.releaseVersion;
  // Mixed preliminary tables show median estimates, but never assert a consistent winner when hosts
  // disagree. Full measurement warnings remain in row details; full gain warnings remain in downloads.
  const shownWarnings = (warnings: string[]) => mixed ? warnings.filter(warning => warning.includes("disagree")) : warnings;
  const selectedRows = data.rows.filter(row => row.language === language && row.platform === cpu && row.memoryMode === memory && workloadSection(row) !== "diagnostic-only")
    .map(row => ({ ...row, measurementWarnings: row.result.warnings, result: { ...displayResult(row.result), warnings: shownWarnings(row.result.warnings) },
      ...(row.variantGainWarnings ? { variantGainWarnings: Object.fromEntries(Object.entries(row.variantGainWarnings).map(([id, warnings]) => [id, shownWarnings(warnings)])) } : {}) }));
  const pending = selectedRows.filter(row => comparisonIssue(row));
  const rows = selectedRows.filter(row => !comparisonIssue(row));
  const ordinary = withUnmeasuredFinds(rows.filter(row => row.population === "ordinary-scalar" && row.operation.startsWith("reused")));
  const bulk = rows.filter(row => workloadSection(row) === "bulk-text");
  const literalProbes = rows.filter(row => workloadSection(row) === "literal-probe");
  const specialized = rows.filter(row => workloadSection(row) === "specialized-patterns" && !regularEngineRow(row));
  const columnRows: number[] = [...new Set(specialized.flatMap(row => row.workload?.columnRows ?? []))].sort((left, right) => left - right);
  const operations = rows.filter(row => row.population === "trino-operations");
  const applications = applicationRows(rows);
  const diagnostic = rows.filter(row => workloadSection(row) === "diagnostics-and-stress")
    .map(row => row.population === "bulk-text" ? { ...row, family: "reported-regression" } : row);
  const stress = rows.filter(row => workloadSection(row) === "synthetic-stress");
  const lifecycle = rows;
  const hasLifecycle = lifecycle.some(row => row.operation.startsWith("singleUse"));
  const groupNames = [...new Set(diagnostic.map(row => row.family))].sort();
  const qualityRows = displayedMeasurements(rows);
  // The quality summary pools every displayed comparator measurement, so it names the Applications comparator too.
  const qualityComparator = applications.length > 0 && applicationComparator !== comparator ? `${comparator} and ${applicationComparator}` : comparator;
  const section = (title: string, explanation: React.ReactNode, contents: React.ReactNode) => <section className="scan-section"><div className="scan-title"><h2>{title}</h2></div><p className="section-note">{explanation}</p>{contents}</section>;
  return <main className="scan-page language-page">
    <header className="scan-header"><div>{!data.sources.releaseVersion && <span className="snapshot-badge">{data.sources.currentLabel}</span>}
      <h1 className={data.sources.releaseVersion ? "release-title" : undefined}>Regulator{data.sources.releaseVersion && ` ${data.sources.releaseVersion}`} benchmarks</h1>
      <p className="source-line">{data.sources.releaseVersion
        ? ""
        : !mixed ? `Engine ${data.sources.currentCandidate.slice(0, 12)} · ` : ""}{data.sources.jdk}</p>
      {data.publication && <p className="source-line">{data.publication.note}</p>}</div>
      <div className="benchmark-controls"><div className="platform-switch">{cpuOrder(data).map(platform => <button key={platform} className={cpu === platform ? "active" : ""} onClick={() => select({ cpu: platform })}>{data.platforms[platform]}</button>)}</div>
        <label className="safe-toggle"><input type="checkbox" checked={memory === "safe"} onChange={event => select({ memory: event.target.checked ? "safe" : "native" })} /> Pure Java · no native memory</label>
      </div></header>
    <AboutResults data={data} language={language} />
    <nav className="language-tabs" aria-label="Pattern API">{languageOrder(data).map(id => <button key={id} className={id === language ? "active" : ""} onClick={() => select({ language: id })}>{data.languages[id].label}</button>)}</nav>
    <div className="comparison-intro">
      <h2 className="comparison-heading">Regulator vs {comparator}</h2>
      {language === "re2" && <><p>Regulator receives input bytes as Slice values.</p><p>Native RE2 receives the same bytes.</p></>}
      {language === "java" && <><p>Regulator receives UTF-8 inputs as Slice values.</p><p>JDK Pattern receives precomputed UTF-16 Java strings. Input conversion is outside the timings.</p></>}
      {language === "trino" && <><p>Regulator receives UTF-8 inputs as Slice values.</p><p>Joni, as pinned by Trino, receives the same UTF-8 bytes.</p></>}
      {language === "rust" && <><p>Regulator receives input bytes as Slice values.</p><p>For bulk workloads, the crate uses its bytes API and Regulator uses byte mode if the source pattern disables Unicode or the input is invalid UTF-8. Otherwise the crate receives the same bytes as str. UTF-8 validation happens before timing.</p></>}
      {language === "like" && <><p>Regulator receives UTF-8 inputs and patterns as Slice values.</p><p>Trino LikeMatcher receives UTF-8 input bytes and patterns as Java strings.</p></>}
    </div>
    <MeasurementQuality rows={qualityRows} cpu={cpu} comparator={qualityComparator} platform={data.platforms[cpu]} memory={memory === "safe" ? "pure Java" : "native access"} releaseVersion={data.sources.releaseVersion} overhead={data.harnessOverhead?.[cpu]} />
    {pending.length > 0 && <p className="section-note">{pending.length} measurements are separated below because they need remeasurement or use different API work. Their recorded times remain available, but they are excluded from speed comparisons.</p>}
    {ordinary.length > 0 && section("Everyday regex operations", "Warmed, reused patterns run over each workload’s inputs in order. Contains, count, and find are timed separately.", <ResultsTable rows={ordinary} comparator={comparator} />)}
    {specialized.length > 0 && section("Compiled patterns", <>For the patterns here, Regulator interprets the plan by default (Uncompiled). Enabling <code>setGenerateBytecode</code> generates pattern-specific JVM bytecode (Compiled). Each pattern runs in its own JVM, and the benchmark binds the compiled pattern as a constant at its call site, as a query engine such as Trino binds a constant pattern. This favors JIT inlining. Calls that switch between patterns may see less benefit. Both variants measure warmed execution and exclude pattern construction and code generation.{columnRows.length > 0 && ` Each time scans the first ${columnRows.map(count => count.toLocaleString("en-US")).join(" or ")} rows of a TPC-H column.`} Compiled vs uncompiled divides the two {comparator}-relative ratios so host differences cancel.</>, <SpecializedPatternTable rows={specialized} like={language === "like"} comparator={comparator} />)}
    {hasLifecycle && section(language === "like" ? "LIKE pattern lifecycle" : "Regex pattern lifecycle", <>Single use includes compilation and the first operation. Multi-use measures each operation on a warmed, reused pattern.{language !== "like" && " Break-even estimates how many uses it takes for Regulator to catch up. A first-use lead can reverse if reuse is slower."}
      {language === "like" && <><br />Trino’s DFA optimization applies only to some patterns; those patterns have separate enabled and disabled rows.</>}</>, <LifecycleTable rows={lifecycle} like={language === "like"} comparator={comparator} />)}
    {operations.length > 0 && section("Trino regex operations", "Complete public TrinoRegexp operations (such as extracting matches, splitting, and replacing) using reused patterns over each workload’s Slice values in order, compared with pinned Joni. Timings exclude Trino’s SQL function wrapper, including construction of SQL Blocks.", <ResultsTable rows={operations} comparator={comparator} />)}
    {applications.length > 0 && section("Applications", <>With uap-core’s browser or OS rules, the first rule matching a user agent fills the result fields, and unmatched text parses as Other. Each parse covers every user agent in one test file. Each build constructs one section’s parser from its rules. Rows marked “simplified rules” use the simplified set. Other rows use the rules as written. To preserve uap-core’s ASCII semantics, both sets spell out <code>{"\\d"}</code>, <code>{"\\w"}</code>, <code>{"\\D"}</code> and <code>{"\\W"}</code> as ASCII classes. Both keep <code>{"\\s"}</code> and <code>{"\\b"}</code> as written. The simplified rules also make certain long bounded repeats unbounded, as in uap-rust’s rewrite. Regulator runs each section as a filtered collection that skips rules whose required literals are absent.{applications.some(applicationControlRow) && " Regulator loop rows disable the prefilter as a control, trying each rule in order."} Expand a row for how {applicationComparator} runs the rules, or see <a href={`${docsLinks.workloads}#applications`}>rule-set details</a>.</>, <ResultsTable rows={applications} comparator={applicationComparator} hideOperation />)}
    {bulk.length > 0 && section("Text processing workloads", "Document searches, tokenization, log parsing, and capture workloads using reused patterns. Expand any row for its pattern, operation, and input details.", <ResultsTable rows={bulk} comparator={comparator} />)}
    {literalProbes.length > 0 && section("Literal probe distributions", <>Count every match of one literal across a corpus. Regulator runs with its default uniform byte-frequency distribution and with a distribution tuned to the corpus; {comparator} has no equivalent option. Tuned vs default divides the two {comparator}-relative ratios so host differences cancel.</>, <LiteralProbeTable rows={literalProbes} comparator={comparator} />)}
    {(diagnostic.length > 0 || stress.length > 0) && section("Adversarial and stress workloads", "Pathological inputs and synthetic stress tests. They do not represent typical application work; read each row individually.", <div className="adversarial-groups">
      {groupNames.map(family => <details className="diagnostic-group" key={family}><summary>{family}<span>{diagnostic.filter(row => row.family === family).length} rows</span></summary><ResultsTable rows={diagnostic.filter(row => row.family === family)} comparator={diagnostic.find(row => row.family === family)?.comparator || comparator} /></details>)}
      {stress.length > 0 && <details className="diagnostic-group"><summary>Synthetic stress<span>{stress.length} rows</span></summary><ResultsTable rows={stress} comparator={comparator} /></details>}
    </div>)}
    {pending.length > 0 && section("Measurements awaiting alignment", "These measurements use different work across engines or an older API path. They are excluded from speed comparisons. Expand a row for the reason. All timings are as recorded.", <ResultsTable rows={pending} comparator={comparator} />)}
    {loading ? <p role="status">Loading benchmark results…</p> : error ? <p role="alert">Unable to load results: {error} <button onClick={onRetry}>Retry</button></p> : selectedRows.length === 0 && <p>No measurements are available for this selection.</p>}
    <MeasurementNotes rows={qualityRows} />
    <footer className="scan-footer">
      <div className="footer-links">
        <a href={docsLinks.howWeMeasure}>How we measure</a>
        <a href={docsLinks.readme}>README</a>
        <a href={docsLinks.languages}>Pattern languages</a>
        <a href={repoUrl}>GitHub repository</a>
      </div>
      {data.fullResultsUrl ? <a href={data.fullResultsUrl} download>Download report data (JSON.gz)</a> : <button type="button" onClick={() => {
        const url = URL.createObjectURL(new Blob([JSON.stringify(downloadData(data))], { type: "application/json" }));
        const link = document.createElement("a");
        link.href = url;
        link.download = "regulator-benchmark-results.json";
        link.click();
        setTimeout(() => URL.revokeObjectURL(url), 1000);
      }}>Download raw results (JSON)</button>}
    </footer>
  </main>;
}

declare global { interface Window { __REGULATOR_REPORT__?: ReportData } }

type SiteManifest = Omit<ReportData, "rows"> & { siteSchemaVersion: 1; pages: Record<string, string> };
export const selectionKey = ({ language, cpu, memory }: Selection) => `${language}-${cpu}-${memory}`;

// The manifest renders the loading view before any page arrives. Check the same
// display contract for both; full benchmark-evidence validation stays in tooling.
function validateDisplayMetadata(data: Omit<ReportData, "rows">) {
  const text = (value: unknown) => typeof value === "string" && value.trim().length > 0;
  if (!["currentLabel", "currentCandidate", "jdk"].every(key => text(data?.sources?.[key as keyof ReportData["sources"]]))
      || (data?.sources?.releaseVersion !== undefined && !text(data.sources.releaseVersion))
      || cpuOrder(data).length === 0 || Object.keys(data?.platforms || {}).length !== cpuOrder(data).length
      || (data?.sources?.releaseVersion === "1.0" && !cpuOrder(data).includes("r8g"))
      || !cpuOrder(data).every(cpu => text(data?.platforms?.[cpu]))
      || languageOrder(data).length === 0 || Object.keys(data?.languages || {}).length !== languageOrder(data).length
      || !languageOrder(data).every(language => text(data?.languages?.[language]?.label) && text(data?.languages?.[language]?.comparator))
      || (data?.publication !== undefined && !text(data.publication?.note))) {
    throw new Error("Invalid report display metadata");
  }
}

export function createReportLoader(request: typeof fetch) {
  let manifestPromise: Promise<SiteManifest> | undefined;
  const pages = new Map<string, Promise<ReportData>>();
  async function read(url: string, options?: RequestInit) {
    const response = await request(url, options);
    if (!response.ok) throw new Error(`Request failed: ${response.status}`);
    return response.json();
  }
  return {
    manifest(): Promise<SiteManifest> {
      manifestPromise ??= read("./data/manifest.json", { cache: "no-cache" }).then((value: SiteManifest) => {
        validateDisplayMetadata(value);
        if (value.siteSchemaVersion !== 1 || value.schemaVersion !== 2 || !value.pages
            || !/^\.\/data\/[A-Za-z0-9._-]+\.json\.gz$/.test(value.fullResultsUrl || "")) throw new Error("Unsupported report manifest");
        return value;
      }).catch(error => { manifestPromise = undefined; throw error; });
      return manifestPromise;
    },
    page(selection: Selection, manifest: SiteManifest): Promise<ReportData> {
      const selectionId = selectionKey(selection);
      const filename = manifest.pages[selectionId];
      if (!filename || !/^[A-Za-z0-9._-]+\.json$/.test(filename)) return Promise.reject(new Error("Missing report selection"));
      const key = `${selectionId}/${filename}`;
      if (!pages.has(key)) {
        const requestedManifest = manifestPromise;
        pages.set(key, read(`./data/${filename}`).then((value: ReportData) => {
          validateDisplayMetadata(value);
          if (value.schemaVersion !== 2 || !value.selection || selectionKey(value.selection) !== selectionId
              || !Array.isArray(value.rows) || value.rows.some(row => row.language !== selection.language
                || row.platform !== selection.cpu || row.memoryMode !== selection.memory)) throw new Error("Incorrect report selection");
          return value;
        }).catch(error => {
          pages.delete(key);
          // A deployment may have removed this manifest's files. Let the next
          // attempt revalidate it, without evicting a newer in-flight manifest.
          if (manifestPromise === requestedManifest) manifestPromise = undefined;
          throw error;
        }));
      }
      return pages.get(key)!;
    },
  };
}

function App() {
  const embedded = window.__REGULATOR_REPORT__;
  const [selection, setSelection] = useState(() => selectionFromUrl(embedded));
  const [loader] = useState(() => createReportLoader(fetch));
  const [manifest, setManifest] = useState<SiteManifest | null>(null);
  const [loaded, setLoaded] = useState<ReportData | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    const onChange = () => setSelection(selectionFromUrl(embedded || manifest || undefined));
    window.addEventListener("hashchange", onChange);
    return () => window.removeEventListener("hashchange", onChange);
  }, [embedded, manifest]);
  useEffect(() => {
    if (embedded) return;
    let cancelled = false;
    setError(null);
    void loader.manifest().then(async manifest => {
      if (cancelled) return;
      setManifest(manifest);
      if (!Object.hasOwn(manifest.languages, selection.language)) {
        setSelection({ ...selection, language: languageOrder(manifest)[0] });
        return;
      }
      if (!Object.hasOwn(manifest.platforms, selection.cpu)) {
        const order = cpuOrder(manifest);
        setSelection({ ...selection, cpu: order.find(cpu => cpu.slice(1) === selection.cpu.slice(1)) || order[0] });
        return;
      }
      const data = await loader.page(selection, manifest);
      if (!cancelled) setLoaded(data);
    }).catch(failure => { if (!cancelled) setError(String(failure)); });
    // Requests are cached across selections. A late response cannot replace the active view.
    return () => { cancelled = true; };
  }, [selection.language, selection.cpu, selection.memory, attempt, embedded, loader]);
  const active = embedded || (loaded?.selection && selectionKey(loaded.selection) === selectionKey(selection) ? loaded : null);
  const data = active || (manifest && { ...manifest, rows: [] });
  const retry = () => setAttempt(value => value + 1);
  if (!data) return <main className="loading-page">{error
    ? <p role="alert">Unable to load results: {error} <button onClick={retry}>Retry</button></p>
    : <p role="status">Loading benchmark results…</p>}</main>;
  return <LanguageReport data={data} selection={selection} onSelect={setSelection}
    loading={!active && !error} error={error} onRetry={retry} />;
}

const root = typeof document === "undefined" ? null : document.getElementById("root");
if (root) createRoot(root).render(<StrictMode><App /></StrictMode>);
