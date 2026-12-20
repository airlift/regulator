#!/usr/bin/env python3

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import math
import re
import subprocess
import sys
import textwrap
from pathlib import Path


REPORT_ROOT = Path(__file__).resolve().parents[1]
REPOSITORY_ROOT = REPORT_ROOT.parent
sys.path.insert(0, str(REPOSITORY_ROOT / 'tools/re2-benchmark/language'))
import publication_data
import released_artifact
from language_data import CURRENT_PLATFORMS, RELEASE_1_0_PLATFORMS, mixed_campaign_comparisons
DATA_DIRECTORY = REPORT_ROOT / "data"
MANIFEST_FILE = DATA_DIRECTORY / "manifest.json"
README_FILE = REPOSITORY_ROOT / "README.md"
SUMMARY_START = "<!-- benchmark-summary:start -->"
SUMMARY_END = "<!-- benchmark-summary:end -->"
LANGUAGE_COMPARISON_START = "<!-- language-comparison:start -->"
LANGUAGE_COMPARISON_END = "<!-- language-comparison:end -->"
MANIFEST_SCHEMA_VERSION = 1
REPORT_SCHEMA_VERSION = 2
MAX_STORED_DATA_BYTES = 50 * 1024 * 1024


def read_data_bytes(path: Path) -> bytes:
    content = path.read_bytes()
    return gzip.decompress(content) if path.suffix == ".gz" else content


def load_json(path: Path):
    return json.loads(read_data_bytes(path).decode("utf-8"), parse_constant=reject_nonfinite_constant)


def reject_nonfinite_constant(value: str):
    raise ValueError(f"nonfinite JSON number is not allowed: {value}")


def encode_json(data, **arguments) -> str:
    return json.dumps(data, allow_nan=False, **arguments)


def require_finite_numbers(value) -> None:
    if isinstance(value, float) and not math.isfinite(value):
        raise ValueError("report data contains a nonfinite number")
    if isinstance(value, dict):
        for nested in value.values():
            require_finite_numbers(nested)
    elif isinstance(value, list):
        for nested in value:
            require_finite_numbers(nested)


def require_object(value, path: str) -> dict:
    if not isinstance(value, dict):
        raise ValueError(f"{path} must be an object")
    return value


def require_array(value, path: str) -> list:
    if not isinstance(value, list):
        raise ValueError(f"{path} must be an array")
    return value


def require_string(value, path: str) -> str:
    if not isinstance(value, str) or not value:
        raise ValueError(f"{path} must be a nonempty string")
    return value


def require_nonnegative_integer(value, path: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or not 0 <= value <= 2**53 - 1:
        raise ValueError(f"{path} must be a nonnegative JavaScript-safe integer")
    return value


def required_member(value: dict, field: str, path: str):
    if field not in value:
        raise ValueError(f"{path}.{field} is required")
    return value[field]


def require_unique(values, path: str, identity: str) -> None:
    seen = set()
    for value in values:
        if value in seen:
            raise ValueError(f"{path} contains duplicate {identity} {value!r}")
        seen.add(value)


def validate_report(data: dict) -> None:
    from language_data import validate_language_report

    data = require_object(data, "report")
    require_supported_report_schema(data.get("schemaVersion"), "report schemaVersion")
    require_finite_numbers(data)
    validate_language_report(data)


def validate_data_filename_value(value, path: str) -> str:
    if (not isinstance(value, str) or
            not value or
            "/" in value or
            "\\" in value or
            re.fullmatch(r"[A-Za-z0-9._-]+", value) is None or
            value in {".", ".."}):
        raise ValueError(f"{path} must be a data filename")
    return value


def require_supported_report_schema(value, path: str) -> int:
    schema_version = require_nonnegative_integer(value, path)
    if schema_version != REPORT_SCHEMA_VERSION:
        raise ValueError(f"unsupported report schema version: {schema_version}")
    return schema_version


def validate_manifest(value) -> dict:
    manifest = require_object(value, "manifest")
    schema_version = require_nonnegative_integer(
        required_member(manifest, "schemaVersion", "manifest"), "manifest.schemaVersion")
    if schema_version != MANIFEST_SCHEMA_VERSION:
        raise ValueError(f"unsupported report manifest schema: {schema_version}")
    require_supported_report_schema(
        required_member(manifest, "reportSchemaVersion", "manifest"),
        "manifest.reportSchemaVersion")
    validate_data_filename_value(
        required_member(manifest, "current", "manifest"), "manifest.current")
    releases = require_array(required_member(manifest, "releases", "manifest"), "manifest.releases")
    if not releases:
        raise ValueError("manifest must contain at least one release")
    for index, value in enumerate(releases):
        release_path = f"manifest.releases[{index}]"
        release = require_object(value, release_path)
        require_supported_report_schema(
            required_member(release, "schemaVersion", release_path),
            f"{release_path}.schemaVersion")
        require_string(required_member(release, "candidate", release_path), f"{release_path}.candidate")
        require_string(required_member(release, "label", release_path), f"{release_path}.label")
        validate_data_filename_value(
            required_member(release, "file", release_path), f"{release_path}.file")
    require_unique((release["file"] for release in releases), "manifest.releases", "file")
    return manifest


def load_manifest() -> dict:
    return validate_manifest(load_json(MANIFEST_FILE))


def report_file(filename: str) -> Path:
    path = DATA_DIRECTORY / filename
    if not path.is_file():
        raise ValueError(f"manifest data file does not exist: {filename}")
    return path


def current_data_file() -> Path:
    manifest = load_manifest()
    return report_file(manifest["current"])


def data_digest(path: Path) -> str:
    return hashlib.sha256(read_data_bytes(path)).hexdigest()[:16]


def file_sha256(path: Path) -> str:
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def validate_data_filename(path: Path) -> None:
    digest = data_digest(path)
    if digest not in path.name:
        raise ValueError(f"data filename does not contain its content hash {digest}")


# Frozen 1.0 workload identities.
def publication_key(row: dict) -> tuple:
    platform = row['platform']
    if platform.startswith('c'):
        platform = 'r' + platform[1:]
    return row['caseId'], row['operation'], row['language'], platform, row['memoryMode']


def released_publication_id(previous: dict) -> str:
    if (previous['language'] == 'like'
            and previous['operation'] in {'compile', 'singleUse'}
            and previous['caseId'].startswith('trino-like/')):
        scenario = previous['caseId'].removeprefix('trino-like/')
        if previous['id'] == f"like-lifecycle/{scenario}/{previous['operation']}":
            if previous['operation'] == 'compile':
                shard = 'like-compile'
            elif scenario.endswith('/optimized'):
                shard = 'like-dfa-single-use'
            else:
                shard = 'like-single-use'
            return f'baseline/{shard}/{scenario}'
    return previous['id']


def candidate_build(data: dict) -> bool:
    publication = data.get('publication')
    return isinstance(publication, dict) and publication.get('sourcePolicy') == 'candidate-build'


def preliminary_release(data: dict) -> bool:
    """A candidate-build report, possibly with rows replaced by a later candidate's targeted re-measure."""
    publication = data.get('publication')
    return (isinstance(publication, dict)
            and publication.get('sourcePolicy') in ('candidate-build', 'mixed-development-revisions'))


def validate_publication_scope(data: dict, releases: list[tuple[dict, Path, dict]]) -> None:
    sources = data['sources']
    version = sources.get('releaseVersion')
    scope = data.get('publicationScope')
    if version is None:
        if scope is not None:
            raise ValueError('publication scope requires a release version')
        if 'releasedArtifact' in data.get('provenance', {}) or candidate_build(data):
            raise ValueError('released-artifact or candidate-build report requires a release version')
        return
    if not isinstance(version, str) or re.fullmatch(publication_data.RELEASE_VERSION, version) is None:
        raise ValueError('report sources.releaseVersion is not a release version')
    scope = require_object(scope, 'report.publicationScope')
    # The 1.0 publication kept a frozen workload source's rows; later releases publish every row not hidden.
    frozen = version == '1.0'
    policy = 'user-facing-release-v1' if frozen else publication_data.POLICY
    if scope.get('policy') != policy:
        raise ValueError(f'release {version} report requires publication scope {policy}')
    # The 1.0 release also measured R8g; later releases measure the current platforms.
    if set(data.get('platforms', {})) != set(RELEASE_1_0_PLATFORMS if frozen else CURRENT_PLATFORMS):
        raise ValueError('publication platform set does not match the release platforms')
    if any('reportVisible' in row for row in data['rows']):
        raise ValueError('publication rows must not contain internal visibility flags')
    for index, row in enumerate(data['rows']):
        result = row['result']
        interval = result.get('uncertainty')
        if (result['state'] == 'compared'
                and (result.get('estimator') != 'mean'
                     or not isinstance(interval, dict)
                     or interval.get('method') != 'hierarchical-bootstrap-v1'
                     or interval.get('level') != .95)):
            raise ValueError(f'published comparison must use mean with uncertainty at row {index}')
    if (scope.get('publishedRows') != len(data['rows'])
            or scope.get('completeCampaignRows', -1) < len(data['rows'])
            or scope.get('excludedCampaignRows') != scope['completeCampaignRows'] - len(data['rows'])):
        raise ValueError('publication scope row counts do not reconcile')
    artifact = data.get('provenance', {}).get('releasedArtifact')
    if artifact is None and frozen:
        raise ValueError('release 1.0 report requires released-artifact provenance')
    if artifact is not None:
        expected_artifact = released_artifact.manifest(REPOSITORY_ROOT, version)
        if artifact != expected_artifact:
            raise ValueError('released-artifact report artifact identity does not match the frozen release manifest')
        expected_sources = {
            'currentCandidate': expected_artifact['source_commit'],
            'engineTree': expected_artifact['engine_tree'],
        }
        for field, expected in expected_sources.items():
            if sources.get(field) != expected:
                raise ValueError(f'released-artifact report sources.{field} does not match artifact provenance')
        if sources.get('currentLabel') != f'Regulator {version} results':
            raise ValueError(f'released-artifact report sources.currentLabel must be Regulator {version} results')
        if 'publication' in data:
            raise ValueError('released-artifact report must not carry publication metadata')
    else:
        # A re-measure's rows keep their own sources; the report names its base campaign's build.
        if not preliminary_release(data):
            raise ValueError(
                'report without released-artifact provenance requires preliminary publication metadata')
        if sources.get('currentLabel') != f'Regulator {version} preliminary results':
            raise ValueError(
                f'candidate-build report sources.currentLabel must be Regulator {version} preliminary results')
        collectors = data['provenance'].get('collectors')
        if (not isinstance(collectors, dict) or not collectors
                or any(not isinstance(collector, dict) for collector in collectors.values())):
            raise ValueError('candidate-build report requires collector provenance')
        if any(collector.get('engine_tree') != sources['engineTree'] for collector in collectors.values()):
            raise ValueError('collector engine tree differs from the measured candidate build')
        # The preliminary note names this commit, so a collector must have built it.
        if not any(collector.get('candidate_commit') == sources['currentCandidate']
                   for collector in collectors.values()):
            raise ValueError('candidate-build report sources.currentCandidate is not a collector commit')
        if data['publication']['sourcePolicy'] == 'mixed-development-revisions':
            validate_targeted_remeasure(data)
    if frozen:
        validate_frozen_workloads(data, scope, releases)


def validate_targeted_remeasure(data: dict) -> None:
    """Each row the re-measure replaced names its build and keeps the base campaign's result; no other row does."""
    # Each base suite's collector may have built its own commit of the measured tree.
    base = {collector.get('candidate_commit') for collector in data['provenance']['collectors'].values()}
    remeasure = data['provenance'].get('targetedRemeasure')
    collectors = remeasure.get('collectors') if isinstance(remeasure, dict) else None
    if (not isinstance(collectors, dict) or not collectors
            or any(not isinstance(collector, dict) for collector in collectors.values())):
        raise ValueError('mixed-revision report requires targeted re-measure collector provenance')
    build = {'campaign_id': remeasure.get('campaignId'), 'candidate_commit': remeasure.get('candidateCommit'),
             'engine_tree': remeasure.get('engineTree')}
    # A replaced row names the campaign that measured it; a report from before the inventory names only the
    # re-measure's own.
    campaigns = remeasure.get('campaignIds', [build['campaign_id']])
    if (not isinstance(campaigns, list) or not campaigns
            or any(not isinstance(campaign, str) or not campaign for campaign in campaigns)):
        raise ValueError('targeted re-measure requires its campaign inventory')
    if (not all(isinstance(value, str) and value for value in build.values()) or build['candidate_commit'] in base
            or any(collector.get('candidate_commit') != build['candidate_commit']
                   or collector.get('engine_tree') != build['engine_tree'] for collector in collectors.values())):
        raise ValueError('targeted re-measure collectors differ from its candidate build')
    # The merge records the rows it replaced, as (id, language, platform, memoryMode); a row's own fields cannot say
    # whether it was replaced, because baseline hosts name no build.
    inventory = remeasure.get('replacedRowKeys')
    if (not isinstance(inventory, list) or not inventory
            or any(not isinstance(key, list) or len(key) != 4 for key in inventory)):
        raise ValueError('mixed-revision report requires its replaced-row inventory')
    replaced = {tuple(key) for key in inventory}
    if len(replaced) != len(inventory) or not replaced <= {publication_data.row_key(row) for row in data['rows']}:
        raise ValueError('replaced-row inventory repeats a row or names a row the report lacks')
    for index, row in enumerate(data['rows']):
        # Language hosts name the build that measured them; baseline hosts name none.
        hosts = row['result'].get('hosts', [])
        builds = {host.get('collector') for host in hosts}
        if publication_data.row_key(row) not in replaced:
            if 'measurementSource' in row or 'originalResult' in row or not builds <= base | {None}:
                raise ValueError(f'row {index} carries replacement evidence outside the replaced-row inventory')
            continue
        source, original = row.get('measurementSource'), row.get('originalResult')
        # A language row names its own export's campaign; a baseline row is always the re-measure's own.
        if (not isinstance(source, dict)
                or source.get('campaign_id') not in (campaigns if row['source'] == 'language' else
                                                     [build['campaign_id']])
                or any(source.get(field) != build[field] for field in ('candidate_commit', 'engine_tree'))
                or not isinstance(original, dict) or not builds <= {build['candidate_commit'], None}):
            raise ValueError(
                f'replaced row {index} must name the targeted re-measure build and keep its original result')
        # The original is the base campaign's evidence, measured on other hosts.
        original_hosts = original.get('hosts', [])
        instances = {host.get('instanceId') for host in hosts}
        original_builds = {host.get('collector') for host in original_hosts}
        if (not original_hosts
                or not (original_builds == {None} if builds <= {None} else original_builds <= base - {None})
                or any(host.get('instanceId') in instances for host in original_hosts)):
            raise ValueError(f'replaced row {index} original result is not the base campaign evidence')
    # The inventory lists exactly the campaigns its replaced rows name.
    if 'campaignIds' in remeasure and campaigns != sorted({row['measurementSource']['campaign_id']
                                                           for row in data['rows']
                                                           if publication_data.row_key(row) in replaced}):
        raise ValueError("targeted re-measure campaign inventory differs from its replaced rows' campaigns")
    # Rows the report compares with each other came from one campaign, as the merge requires: a comparison holds no
    # rows of two re-measure campaigns, and no replaced row beside one the base campaign measured.
    base_campaign = ('base campaign',)
    mixed = mixed_campaign_comparisons(data['rows'], lambda row: row['measurementSource']['campaign_id']
                                       if publication_data.row_key(row) in replaced else base_campaign)
    if mixed:
        raise ValueError(f"the replaced rows take {len(mixed)} {'comparison' if len(mixed) == 1 else 'comparisons'} "
                         f"from two campaigns, e.g. {mixed[:3]}")
    # The importer takes each suite's case and language from one export, so their replaced rows name one campaign.
    exports = {}
    for row in data['rows']:
        if row['source'] == 'language' and publication_data.row_key(row) in replaced:
            exports.setdefault((row['id'].split('/', 1)[0], row['caseId'], row['language']), set()).add(
                row['measurementSource']['campaign_id'])
    split = sorted(key for key, sources in exports.items() if len(sources) > 1)
    if split:
        pairs = 'pair' if len(split) == 1 else 'pairs'
        raise ValueError(f'the replaced rows of {len(split)} case and language {pairs} come from two campaigns, '
                         f'e.g. {split[:3]}')


def validate_frozen_workloads(data: dict, scope: dict, releases: list[tuple[dict, Path, dict]]) -> None:
    if scope.get('workloadSourceRows') != len(data['rows']):
        raise ValueError('publication scope row counts do not reconcile')
    candidates = [(entry, path, report) for entry, path, report in releases
                  if entry.get('candidate') == scope.get('workloadSourceCandidate')
                  and file_sha256(path) == scope.get('workloadSourceSha256')]
    if len(candidates) != 1:
        raise ValueError('publication workload source is missing or ambiguous')
    source = candidates[0][2]
    if len(source['rows']) != len(data['rows']):
        raise ValueError('publication workload count changed')
    for index, (row, previous) in enumerate(zip(data['rows'], source['rows'])):
        if publication_key(row) != publication_key(previous):
            raise ValueError(f'publication workload identity changed at row {index}')
        if row['id'] != released_publication_id(previous):
            raise ValueError(f'publication workload id changed at row {index}')
        for field in ('name', 'caseId', 'operation', 'model', 'inputBytes', 'population', 'family'):
            if row[field] != previous[field]:
                raise ValueError(f'publication workload {field} changed at row {index}')
        current_workload = {key: value for key, value in row.get('workload', {}).items()
                            if key != 'performanceContext'}
        source_workload = {key: value for key, value in previous.get('workload', {}).items()
                           if key != 'performanceContext'}
        if current_workload != source_workload:
            raise ValueError(f'publication workload details changed at row {index}')
        # Frozen 1.0 rows record the source pattern's size; current rows record the measured pattern's size.
        for field in ('status', 'reason', 'patternPreview'):
            if row.get('mapping', {}).get(field) != previous.get('mapping', {}).get(field):
                raise ValueError(f'publication pattern mapping changed at row {index}')


def validate_published_data() -> tuple[dict, Path, dict, list[tuple[dict, Path, dict]]]:
    manifest = load_manifest()
    for path in DATA_DIRECTORY.iterdir():
        if path.is_file() and path.stat().st_size >= MAX_STORED_DATA_BYTES:
            raise ValueError(f"report data exceeds stored-file size limit: {path.name}")
    current_path = report_file(manifest["current"])
    validate_data_filename(current_path)
    current_data = load_json(current_path)
    validate_report(current_data)

    reports = {}
    for release in manifest["releases"]:
        release_path = report_file(release["file"])
        if release["file"] not in reports:
            validate_data_filename(release_path)
            report = load_json(release_path)
            validate_report(report)
            reports[release["file"]] = (release_path, report)
    releases = [(release, *reports[release['file']]) for release in manifest['releases']]
    validate_publication_scope(current_data, releases)
    return manifest, current_path, current_data, releases


def ratio_text(ratio: float) -> str:
    if 0.98 <= ratio <= 1.02:
        return "within 2%"
    if ratio < 1:
        speedup = 1 / ratio
        if speedup < 1.1:
            return f"{(speedup - 1) * 100:.1f}% faster"
        return f"{speedup:.1f}× faster"
    if ratio < 1.1:
        return f"{(ratio - 1) * 100:.1f}% slower"
    return f"{ratio:.1f}× slower"


def report_ratios(data: dict) -> dict:
    calculated = subprocess.run(['node', str(REPORT_ROOT / 'scripts/summary-ratios.mjs')],
                                input=encode_json(data), text=True, capture_output=True, check=True)
    return json.loads(calculated.stdout)


def source_text(data: dict) -> str:
    source = data['sources']['currentLabel']
    return source + (". Development builds with targeted updates; per-row sources are in the report"
                     if data.get('publication', {}).get('sourcePolicy') == 'mixed-development-revisions'
                     else f" `{data['sources']['currentCandidate']}`")


def summary_markdown(data: dict, ratios: dict | None = None) -> str:
    ratios = (ratios or report_ratios(data))['summary']
    comparators = {'rust': 'Rust regex crate', 're2': 'Native RE2', 'java': 'Java regex',
                   'trino': 'Trino regex (Joni)', 'like': 'Trino LIKE'}
    lines = [SUMMARY_START, "| Compared with | Everyday expressions | Text processing |", "|---|---:|---:|"]
    for language, comparator in comparators.items():
        if language not in ratios:
            continue
        cells = [ratio_text(value) if value is not None else '—'
                 for value in (ratios[language]['everyday'], ratios[language]['textProcessing'])]
        lines.append(f"| {comparator} | {' | '.join(cells)} |")
    platform = next(cpu for cpu in data['platforms'] if cpu in ('r9g', 'c9g')).capitalize()
    lines.extend(("", f"_Source: {source_text(data)}. {platform} with native access enabled and patterns reused. "
                  "Geometric mean of per-workload time ratios; input conversion excluded._", SUMMARY_END))
    return "\n".join(lines)


def prose(text: str) -> str:
    return textwrap.fill(text, width=80, break_long_words=False, break_on_hyphens=False)


# Reports without Rust, or without everyday workloads Rust shares, leave the comparison section empty.
def language_comparison_markdown(data: dict, ratios: dict | None = None) -> str:
    comparison = (ratios or report_ratios(data))['languageComparison']
    everyday = [cell['geometricMean'] for language in comparison.values()
                for cell in language['everyday'].values() if cell is not None]
    if not everyday:
        return f"{LANGUAGE_COMPARISON_START}\n{LANGUAGE_COMPARISON_END}"
    labels = {language: details['label'] for language, details in data['languages'].items()}
    platforms = list(next(iter(comparison.values()))['everyday'])
    # The spread matches the table's two-decimal cells, so a 1.01× language reads as within about 1%.
    spread = max(1, round(max(abs(ratio - 1) for ratio in everyday) * 100))
    lines = [LANGUAGE_COMPARISON_START,
             prose("Regulator's four regex languages compile onto the same matching engines, so the language "
                   f"barely changes matching speed. On everyday expressions they run within about {spread}% "
                   "of each other:"),
             "",
             f"| Time relative to Rust | {' | '.join(platform.capitalize() for platform in platforms)} |",
             "|---|" + "---:|" * len(platforms),
             f"| {labels['rust']} | {' | '.join('1.00×' for _ in platforms)} |"]
    for language, ratios in comparison.items():
        cells = ['—' if cell is None else f"{cell['geometricMean']:.2f}× ({cell['p10']:.2f}–{cell['p90']:.2f})"
                 for cell in ratios['everyday'].values()]
        lines.append(f"| {labels[language]} | {' | '.join(cells)} |")
    lines.extend(("", "_Regulator's own time for each language, relative to its Rust language: geometric mean of "
                  "per-workload ratios, with the 10th–90th percentile range, over reused contains and count. "
                  f"Native access enabled. Source: {source_text(data)}._"))
    text = {language: ratios['textProcessing'] for language, ratios in comparison.items()}
    if text.get('java') is not None and text.get('trino') is not None:
        # The median clause holds only while every language's median workload is within 2% of Rust's.
        median = (", though the median workload takes the same time in every language"
                  if all(ratios is not None and ratio_text(ratios['median']) == "within 2%" for ratios in text.values())
                  else "")
        lines.extend(("", prose(
            f"Text processing shows larger differences: Java takes about {text['java']['geometricMean']:.2f}× and "
            f"Trino about {text['trino']['geometricMean']:.2f}× Rust's time (geometric mean){median}. Rust's byte "
            "mode and RE2's Latin-1 mode match bytes, while Java and Trino match characters, and a few workloads "
            "take slower routes in Java and Trino today, mainly Unicode word boundaries and Trino's full case "
            "folding.")))
    lines.append(LANGUAGE_COMPARISON_END)
    return "\n".join(lines)


def readme_sections(data: dict) -> list[tuple[str, str, str, str]]:
    ratios = report_ratios(data)
    return [("benchmark summary", SUMMARY_START, SUMMARY_END, summary_markdown(data, ratios)),
            ("language comparison", LANGUAGE_COMPARISON_START, LANGUAGE_COMPARISON_END,
             language_comparison_markdown(data, ratios))]


def replace_section(readme: str, start: str, end: str, replacement: str) -> str:
    if readme.count(start) != 1 or readme.count(end) != 1:
        raise ValueError(f"README must contain exactly one {start} {end} marker pair")
    before, remainder = readme.split(start, 1)
    _, after = remainder.split(end, 1)
    return before + replacement + after


def check() -> None:
    _, _, data, _ = validate_published_data()
    readme = README_FILE.read_text()
    stale = [name for name, start, end, replacement in readme_sections(data)
             if replace_section(readme, start, end, replacement) != readme]
    if stale:
        print(f"README {' and '.join(stale)} is stale; run:", file=sys.stderr)
        print("  python3 benchmark-report/scripts/report_data.py update-readme", file=sys.stderr)
        raise SystemExit(1)

def import_data(source: Path) -> None:
    data = load_json(source)
    validate_report(data)
    stored = []
    if MANIFEST_FILE.exists():
        _, _, _, stored = validate_published_data()
        # A preliminary report would replace its release's final one as current.
        if preliminary_release(data) and any(
                'releasedArtifact' in report.get('provenance', {})
                and report['sources'].get('releaseVersion') == data['sources'].get('releaseVersion')
                for _, _, report in stored):
            raise ValueError("candidate-build report cannot replace its release's released-artifact report")
    elif DATA_DIRECTORY.exists() and any(DATA_DIRECTORY.iterdir()):
        raise ValueError("report data directory contains files but no valid manifest")
    schema_version = data["schemaVersion"]
    # Preserve the JSON encoding and its content hash independently of compression.
    indent = None if data.get('publication', {}).get('status') == 'preliminary' else 2
    encoded = (encode_json(data, indent=indent, ensure_ascii=False) + "\n").encode()
    digest = hashlib.sha256(encoded).hexdigest()[:16]
    candidate = data["sources"]["currentCandidate"]
    if not re.fullmatch(r"[A-Za-z0-9._-]+", candidate):
        raise ValueError("current candidate is not safe for a data filename")
    filename = f"regulator-{candidate}-{digest}.json.gz"
    compressed = gzip.compress(encoded, compresslevel=6, mtime=0)
    if len(compressed) >= MAX_STORED_DATA_BYTES:
        raise ValueError("report data exceeds stored-file size limit")

    publication_sources = [
        (release, path, report)
        for release, path, report in stored
        if (release["candidate"] != candidate
            and release["file"].removesuffix(".gz") != filename.removesuffix(".gz"))
    ]
    validate_publication_scope(data, publication_sources)
    # The hide list gates what is published next; stored reports predate later edits to it.
    if (data['sources'].get('releaseVersion') not in (None, '1.0')
            and any(publication_data.hidden(row) for row in data['rows'])):
        raise ValueError('publication contains a hidden row')
    releases = [release for release, _, _ in publication_sources]
    releases.insert(0, {
        "schemaVersion": schema_version,
        "candidate": candidate,
        "label": data["sources"]["currentLabel"],
        "file": filename,
    })
    manifest = {
        "schemaVersion": MANIFEST_SCHEMA_VERSION,
        "reportSchemaVersion": schema_version,
        "current": filename,
        "releases": releases,
    }
    validate_manifest(manifest)

    DATA_DIRECTORY.mkdir(parents=True, exist_ok=True)
    destination = DATA_DIRECTORY / filename
    destination.write_bytes(compressed)
    MANIFEST_FILE.write_text(encode_json(manifest, indent=2) + "\n")
    print(f"Imported {source} as {destination}")


def update_readme() -> None:
    data = load_json(current_data_file())
    validate_report(data)
    readme = README_FILE.read_text()
    for _, start, end, replacement in readme_sections(data):
        readme = replace_section(readme, start, end, replacement)
    README_FILE.write_text(readme)


def parse_arguments():
    parser = argparse.ArgumentParser()
    subparsers = parser.add_subparsers(dest="command", required=True)
    subparsers.add_parser("check")
    import_parser = subparsers.add_parser("import")
    import_parser.add_argument("source", type=Path)
    subparsers.add_parser("update-readme")
    return parser.parse_args()


def main() -> None:
    arguments = parse_arguments()
    if arguments.command == "check":
        check()
    elif arguments.command == "import":
        import_data(arguments.source)
    else:
        update_readme()


if __name__ == "__main__":
    main()
