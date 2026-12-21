"""Import complete release campaigns, of the released artifact or a candidate build, and a later candidate build's
targeted re-measures, while retaining artifact and collector identities."""

import csv
import hashlib
import json
from pathlib import Path
import re
import sys
import tarfile
import tempfile

from baseline_data import CATALOGS, baseline_rows, read_rows
from language_data import CURRENT_PLATFORMS, LANGUAGES, MEMORY_MODES, digest, harness_overhead, language_rows
from publication_data import RELEASE_VERSION
from report_data import validate_report

ROOT = Path(__file__).resolve().parents[2]
BASELINE = ROOT / 'tools/re2-benchmark/baseline'
# Run and environment metadata keys in which a host records the release it loaded: baseline/run-shard.sh writes the
# first two and aws/run-host.sh the third.
RELEASE_METADATA = {'release_version', 'release_artifact_sha256', 'regulator_release_version'}
# A frozen collector's deterministic archive, beside its pin as baseline/run-campaign.py writes them: its commit, with
# the baseline tables its own generator made beside the baseline tooling.
COLLECTOR_ARCHIVE = 'regulator.tar.gz'
sys.path.insert(0, str(BASELINE))
sys.path.insert(0, str(ROOT / 'tools/re2-benchmark/language'))
import collection
import fleet
import released_artifact
import unit_session
import work_units

# The benchmark tools in a collector's archive.
ARCHIVED_TOOLS = 'tools/re2-benchmark'
# The baseline manifests and generated tables a campaign validates against, from its collector's archive.
BASELINE_TABLES = ('rows.tsv', 'shards.tsv', 'platforms.tsv', *work_units.TABLES)
# The reducer, relative to the benchmark tools, whose identity a capture records when the reduction's summary names
# no reducer.
REDUCER = 'baseline/aggregate_results.py'
# Every benchmark tool file a baseline import reads from its collector's archive rather than the checkout: its tables,
# the catalogs that describe its rows and its reducer, the fallback for a reduction that names none.
ARCHIVED_FILES = (*(f'baseline/{table}' for table in BASELINE_TABLES), *CATALOGS, REDUCER)


def load(path):
    return json.loads(Path(path).read_text())


def collector_pin(item, plan):
    """The path of the collector pin a suite names, or the campaign's."""
    path = item.get('candidate_provenance', plan.get('candidate_provenance'))
    if not path:
        raise ValueError('each release capture requires a pinned collector')
    return Path(path)


def load_collector(item, plan, engine_tree):
    """The collector a suite names, or the campaign's; unless engine_tree is None, it must build that production
    tree."""
    with collector_pin(item, plan).open() as source:
        collectors = list(csv.DictReader(source, delimiter='\t'))
    if len(collectors) != 1 or (engine_tree is not None and collectors[0]['engine_tree'] != engine_tree):
        raise ValueError('collector pin must contain exactly one row matching the expected production tree')
    return collectors[0]


def normalize_language(data, manifest, release, engine_tree, collector, receipts, units, targeted=False):
    """Import a plan's export. Its hosts must be exactly the accepted unit groups in receipts, and each must hold
    exactly its group's rows of the plan's units. Each host must measure engine_tree, using release's JAR when given
    and a candidate build otherwise. Only a targeted re-measure's plan may select some of the matrix."""
    plan = data['plan']
    if 'selection' in plan and not targeted:
        raise ValueError('release language capture requires the complete matrix')
    allocations = fleet.platform_allocations(manifest['suite'], plan['platforms'])
    if plan.get('schema_version') != 4 or plan.get('platform_allocations') != allocations:
        raise ValueError('release language capture changed its frozen worker allocations')
    expected_candidate = {'source_commit': collector['candidate_commit'], 'source_tree': collector['root_tree']}
    if any(data['candidate'][key] != value for key, value in expected_candidate.items()):
        raise ValueError('language capture changed the collector identity')
    for receipt in receipts:
        if (receipt['engine_tree'] != engine_tree or
                receipt['candidate_commit'] != collector['candidate_commit'] or
                receipt['candidate_archive_sha256'] != collector['archive_sha256']):
            raise ValueError('accepted language unit changed the measured build or collector')
    def attempt_group(row):
        return row['unit_attempt_id'], row['group_id']

    accepted = {attempt_group(receipt): receipt for receipt in receipts}
    if (len(accepted) != len(receipts) or len(data['hosts']) != len(receipts) or
            any(accepted.get(attempt_group(host['receipt'])) != host['receipt'] for host in data['hosts'])):
        raise ValueError('language capture has missing, duplicate, or changed hosts')
    owned = {attempt_group(host['receipt']): set() for host in data['hosts']}
    for row in data['observations']:
        owned.setdefault(attempt_group(row), set()).add(row['id'])
    expected = {attempt_group(host['receipt']): set(work_units.unit_group(
        units[host['receipt']['unit_id']], host['receipt']['group_id'])['owned']) for host in data['hosts']}
    if owned != expected:
        raise ValueError("language capture's observations differ from their accepted groups' rows")
    by_partition = {part['id']: part for part in plan['partitions']}
    cases = {case['id']: case for case in manifest['cases']}
    identities, hosts = {}, []
    for host in data['hosts']:
        receipt = host['receipt']
        exports = [(part['id'], part['export_sha256']) for part in host['partitions']]
        if fleet.exports_digest(exports) != receipt['observed_rows_sha256']:
            raise ValueError('language host differs from its accepted exports')
        allocation = allocations.get(receipt['platform'])
        if (receipt['platform'] not in CURRENT_PLATFORMS or allocation is None or
                receipt['instance_type'] != allocation['instance_type']):
            raise ValueError("language host differs from its shard's frozen allocation")
        for part in host['partitions']:
            provenance = part['provenance']
            artifact = provenance['jvm_build'].get('released_artifact')
            if release is None:
                if artifact is not None:
                    raise ValueError('candidate-build capture contains a released-artifact host')
            elif artifact is None or artifact['manifest'] != release:
                raise ValueError('language host did not measure the published release')
            else:
                released_artifact.validate_saved(artifact, provenance['jvm_build']['jvm'])
            if any(provenance[key] != value for key, value in expected_candidate.items()):
                raise ValueError('language host changed the collector identity')
            instance = provenance['instance_identity']
            if (instance['instanceId'], instance['instanceType']) != (receipt['instance_id'], receipt['instance_type']):
                raise ValueError('language host differs from its accepted instance')
            comparison = by_partition[part['id']]
            identity = [manifest['suite'], comparison['case'], comparison['language'], receipt['platform'],
                        int(receipt['replica_id']), receipt['unit_id']]
            identities[receipt['unit_attempt_id'], part['id']] = identity
            encoded_case = json.dumps(cases[comparison['case']], sort_keys=True, ensure_ascii=True,
                                      allow_nan=False).encode()
            hosts.append({'logical_identity': identity, 'case_sha256': hashlib.sha256(encoded_case).hexdigest(),
                          'instance_id': instance['instanceId'], 'collector': collector['candidate_commit']})

    def identified(row):
        return {**row, 'logical_identity': identities[row['unit_attempt_id'], row['partition']]}

    # A harness overhead entry restates one of its group's sampled null engine observations. An observation that did
    # not finish or is not compatible has no samples, and an export from before the pass protocol has no entries.
    overhead = data.get('harness_overhead', [])
    if overhead:
        sampled = {(*attempt_group(row), row['id']): row['samples_ns']
                   for row in data['observations'] if 'samples_ns' in row}
        if any(sampled.get((*attempt_group(row), row['observation'])) != row['samples_ns'] for row in overhead):
            raise ValueError("language capture's harness overhead differs from its observations")
    return {'hosts': hosts, 'observations': [identified(row) for row in data['observations']],
            'comparisons': [identified(row) for row in data['comparisons']],
            'harness_overhead': [identified(row) for row in overhead]}


def validate_language_ledger(ledger, plans):
    """Require the accepted units of one complete language campaign of the imported plans, validated and by their
    directories, none of whose attempts was rejected for its semantics, and return its receipts."""
    fields = unit_session.UNIT_RECEIPT_FIELDS
    receipts = unit_session.read_tsv(ledger, fields, fields)
    campaigns = {receipt['campaign_id'] for receipt in receipts}
    if len(campaigns) != 1:
        raise ValueError(f'language ledger must hold one campaign: {ledger}')
    fleet.validate_unit_campaign(plans, receipts, campaigns.pop())
    unit_session.check_semantic_rejections(ledger.parent)
    return receipts


def archived_tools(pin, collector, destination):
    """Extract into destination, at their paths under the benchmark tools, the baseline files of the collector's
    archive beside its pin: the rows, shards and platforms its campaign measured, the units and protocols it froze,
    the catalogs that describe its rows and its reducer, which later tooling may define or pack otherwise."""
    archive = pin.parent / COLLECTOR_ARCHIVE
    if not archive.is_file() or digest(archive) != collector['archive_sha256']:
        raise ValueError(f'collector archive {archive} is missing or differs from its pin')
    with tarfile.open(archive, 'r:gz') as source:
        for name in ARCHIVED_FILES:
            try:
                data = source.extractfile(f'{ARCHIVED_TOOLS}/{name}').read()
            except (KeyError, AttributeError):
                raise ValueError(f'collector archive {archive} lacks the baseline {Path(name).name}') from None
            (destination / name).parent.mkdir(parents=True, exist_ok=True)
            (destination / name).write_bytes(data)
    return destination


def validate_baseline(baseline, release, engine_tree, collector, tables, shards=None):
    """Require a complete unit campaign of the collector measuring engine_tree, of every shard or the selected
    shards, against the rows, shards, platforms, units and protocols in tables, reduced from exactly its accepted
    unit attempts. Require it to measure release's JAR when given and a candidate build otherwise."""
    from build_capture_data import validate_reduction
    platforms = tables / 'platforms.tsv'
    if digest(platforms) != collector['platform_manifest_sha256']:
        raise ValueError('platform manifest differs from the baseline collector')
    primary = Path(baseline['primary']) / 'accepted-units.tsv'
    confirmation = Path(baseline['confirmation']) / 'accepted-units.tsv' if baseline.get('confirmation') else None
    fields = unit_session.UNIT_RECEIPT_FIELDS
    # The confirmation ledger needs the receipt schema the primary ledger's acceptance requires.
    confirmations = unit_session.read_tsv(confirmation, fields, fields) if confirmation else []
    unit_session.validate_unit_campaign(tables / 'rows.tsv', platforms, tables / 'shards.tsv', primary,
                                        baseline['campaign_id'], selected_shards=shards, confirmations=confirmations,
                                        tables=tables)
    # The reducer refuses a phase whose correctness stage rejected any attempt; checking again here also
    # refuses a rejection recorded after the reduction was made.
    for ledger in (primary, confirmation):
        if ledger:
            unit_session.check_semantic_rejections(ledger.parent)
    receipts = read_rows(primary) + confirmations
    for receipt in receipts:
        if (receipt['engine_tree'] != engine_tree or receipt['candidate_commit'] != collector['candidate_commit'] or
                receipt['candidate_archive_sha256'] != collector['archive_sha256']):
            raise ValueError('baseline receipt changed the measured build or collector')
    reduction = Path(baseline['reduction'])
    validate_reduction(reduction)
    # The reducer owns the proof that each attempt measured the release JAR; its summary's `release_version` names
    # the release it proved and is empty for a candidate build.
    if load(reduction / 'summary.json').get('release_version') != (release['version'] if release is not None else ''):
        raise ValueError('baseline reduction did not prove its attempts measured the release JAR' if release is not None
                         else 'candidate baseline summary requires release_version to be an empty string')
    # An empty release summary does not prove that attempts recorded no release; check their metadata too.
    if release is None and any(row['key'] in RELEASE_METADATA and row['value']
                               for row in read_rows(reduction / 'metadata.tsv')):
        raise ValueError('candidate baseline attempts contain recorded release metadata')
    validate_reduced_attempts(reduction, receipts)


def validate_reduced_attempts(reduction, receipts):
    """Require the reduction's host rows to come from exactly the accepted unit attempt groups that receipts name."""
    fields = ('campaign_id', 'platform', 'unit_id', 'replica_id', 'unit_attempt_id', 'group_id', 'shard_id',
              'instance_id', 'host_epoch', 'candidate_commit', 'engine_tree', 'evidence_manifest_sha256')
    expected = {tuple(row[key] for key in fields) for row in receipts}
    actual = {tuple(row[key] for key in fields) for row in read_rows(reduction / 'host-rows.tsv')}
    if actual != expected:
        raise ValueError('baseline reduction changed the accepted unit attempts')


def validate_inventory(manifests):
    """Require every bulk case and every lifecycle case with every lifecycle operation, so a capture that drops a
    case or find fails."""
    if (sorted((manifest['suite'], len(manifest['cases'])) for manifest in manifests) !=
            [('language-bulk', 238), ('language-lifecycle', 14)] or
            any(tuple(manifest['operations']) != collection.OPERATIONS
                for manifest in manifests if manifest['suite'] == 'language-lifecycle')):
        raise ValueError('release import requires all 238 bulk and 14 lifecycle cases and every lifecycle operation')


def language_receipts(items, plans):
    """Each imported plan's accepted unit attempts: its shard's receipts in the ledger beside its export, once that
    ledger holds one complete campaign of the imported plans sharing it. plans holds each validated plan by its
    directory."""
    def ledger(item):
        return Path(item['export']).resolve().parent / 'accepted-units.tsv'

    ledgers = {}
    for item in items:
        directory = Path(item['plan'])
        ledgers.setdefault(ledger(item), {})[directory] = plans[directory]
    accepted = {path: validate_language_ledger(path, shared) for path, shared in ledgers.items()}
    return [[receipt for receipt in accepted[ledger(item)]
             if receipt['shard_id'] == plans[Path(item['plan'])]['shard_id']] for item in items]


def combine_exports(exports):
    """The campaign that measured each (suite, case, language) comparison, and each export's manifest with only the
    cases it measured, from each language export's campaign, collector, manifest, and measured (case, language)
    pairs. A targeted re-measure may split a suite's comparisons among exports of several campaigns, each pinning
    one collector build under its own campaign's ref, but no comparison may come from two."""
    exports = list(exports)
    owners, builds, manifests = {}, {}, []
    for index, (campaign, collector, manifest, pairs) in enumerate(exports):
        suite = manifest['suite']
        build = {key: value for key, value in collector.items() if key != 'candidate_ref'}
        if builds.setdefault(suite, build) != build:
            raise ValueError(f'the targeted re-measure pins two collectors for {suite}')
        for case, language in pairs:
            other = owners.setdefault((suite, case, language), index)
            if other != index:
                raise ValueError(f'the {suite}/{case} rows of {language} come from two exports, of campaigns '
                                 f'{exports[other][0]} and {campaign}')
        # Another export's definition of a case this one did not measure never replaces this one's.
        measured = {case for case, _ in pairs}
        manifests.append({**manifest, 'cases': [case for case in manifest['cases'] if case['id'] in measured]})
    return {comparison: exports[index][0] for comparison, index in owners.items()}, manifests


def lifecycle_cases(manifests):
    """Every lifecycle export's lifecycle cases, for the Trino-operations baseline rows. A targeted re-measure's
    lifecycle exports may define a case otherwise; baseline_rows refuses a row whose case they define with two
    families or input sizes."""
    return {'cases': [case for manifest in manifests if manifest['suite'] == 'language-lifecycle'
                      for case in manifest['cases']]}


def build(plan_path, targeted=False):
    """Import a campaign of the plan's release JAR, or, when its baseline reduction proved no release, of the
    candidate build its baseline collector names.

    A targeted re-measure measures only its language plans' selections and its baseline's selected shards. Its rows
    are not a report of their own; they replace rows of a complete campaign's report."""
    plan = load(plan_path)
    version = plan['release_version']
    if not isinstance(version, str) or re.fullmatch(RELEASE_VERSION, version) is None:
        raise ValueError('campaign plan release_version is not a release version')
    proven = load(Path(plan['baseline']['reduction']) / 'summary.json').get('release_version')
    if proven:
        if proven != version:
            raise ValueError('baseline reduction measured a different release')
        release = released_artifact.manifest(ROOT, version)
        source_commit, engine_tree = release['source_commit'], release['engine_tree']
    else:
        release = None
        # The 1.0 publication scope requires released-artifact provenance.
        if version == '1.0':
            raise ValueError('release 1.0 publishes only its released-artifact report')
        candidate = load_collector(plan['baseline'], plan, None)
        source_commit, engine_tree = candidate['candidate_commit'], candidate['engine_tree']
    collectors = {}
    combined = {'hosts': [], 'observations': [], 'comparisons': [], 'harness_overhead': []}
    manifests, exports, selection = [], [], []
    # Each export's campaign, collector, manifest, and the comparisons it measured.
    sources = []
    # Each plan's capture ran at the memory budgets its manifest recorded.
    plans = {Path(item['plan']): fleet.validate(Path(item['plan']), recorded_budgets=True) for item in plan['language']}
    for item, receipts in zip(plan['language'], language_receipts(plan['language'], plans)):
        directory = Path(item['plan'])
        frozen = plans[directory]
        data = load(item['export'])
        if data['plan'] != frozen:
            raise ValueError('language export changed the frozen plan')
        manifest = load(directory / 'source/manifest.json')
        collector = load_collector(item, plan, engine_tree)
        suite = manifest['suite']
        if suite in collectors and not targeted:
            raise ValueError('release capture repeats a language suite')
        collectors.setdefault(suite, collector)
        normalized = normalize_language(data, manifest, release, engine_tree, collector, receipts,
                                        work_units.load(directory), targeted)
        pairs = (frozen['selection'] if 'selection' in frozen else
                 [(case['id'], language) for case in manifest['cases'] for language in case['mappings']])
        selection.extend((suite, case, language) for case, language in pairs)
        sources.append((receipts[0]['campaign_id'], collector, manifest, pairs))
        for key in combined:
            combined[key].extend(normalized[key])
        manifests.append(manifest)
        exports.append(digest(item['export']))
    if not targeted:
        validate_inventory(manifests)
    baseline = plan['baseline']
    # A candidate build's measured tree is its baseline collector's own.
    collector = candidate if release is None else load_collector(baseline, plan, engine_tree)
    collectors['baseline'] = collector
    reduction = Path(baseline['reduction'])
    # The campaign's own tables, catalogs and reducer, which the checkout's may have changed or packed into other
    # units since.
    with tempfile.TemporaryDirectory() as directory:
        tools = archived_tools(collector_pin(baseline, plan), collector, Path(directory))
        validate_baseline(baseline, release, engine_tree, collector, tools / 'baseline',
                          baseline.get('shards') if targeted else None)
        # Only Trino-operations baseline rows read the lifecycle cases, and refuse to import without them.
        # The current baseline already includes all LIKE lifecycle shards.
        baseline_report_rows = baseline_rows(reduction, lifecycle_cases(manifests), tools)
        # validate_baseline verified the reduction's checksums, so its summary names the reducer that made it. A
        # reduction from before the reducer recorded itself names none; the reducer its campaign shipped with is the
        # best evidence it gives.
        reducer = load(reduction / 'summary.json').get('reducer_sha256') or digest(tools / REDUCER)
    campaigns, measured = combine_exports(sources)
    rows = language_rows(combined, measured, selection=selection, platforms=CURRENT_PLATFORMS)
    if targeted:
        # A replaced row names the campaign that measured it.
        for row in rows:
            row['measurementSource'] = {
                'campaign_id': campaigns[row['id'].split('/', 1)[0], row['caseId'], row['language']]}
    rows.extend(baseline_report_rows)
    report = {'schemaVersion': 2,
              'sources': {'currentLabel':
                              f"Regulator {version} {'final' if release is not None else 'candidate'} results",
                          'currentCandidate': source_commit, 'engineTree': engine_tree,
                          'jdk': 'Temurin 25.0.4+7', 'releaseVersion': version},
              'languages': LANGUAGES, 'platforms': CURRENT_PLATFORMS, 'memoryModes': MEMORY_MODES, 'rows': rows,
              'methodology': ['Public measurements load the checksummed published release JAR. Collector source is recorded separately.'
                              if release is not None else
                              'Candidate-build measurements use builds of the recorded production tree, made before the release. Collector commits are recorded separately.',
                              'Comparisons use three independent hosts, with same-host ratios and all original samples retained. Baseline confirmations use a fourth host where required.',
                              'Ordinary R-family workers have 2 vCPUs and 16 GiB RAM. Measured JVMs retain an 8 GiB heap; JMH launchers use at most 256 MiB.',
                              'JVM language timings use five forks and ten one-second warmup and measurement iterations. Native RE2 uses five repetitions.',
                              'A few rows run at a memory budget of their own, set in the budget list: a pill means the row\'s whole setup runs at that budget, for every engine with a memory limit. Rows without a pill run each engine at its own default.',
                              'Observed host ranges are not confidence intervals. Incompatibility, reproduced timeouts, and timing variability remain explicit.'],
              'provenance': {'collectors': collectors,
                             'languageExportSha256': exports, 'logicalLanguageJobs': len(combined['hosts']),
                             'baselineReductionChecksumsSha256': digest(reduction / 'output-checksums.tsv'),
                             'baselineReducerSha256': reducer,
                             'campaignId': baseline['campaign_id'],
                             'campaignPlanSha256': digest(plan_path)}}
    if release is not None:
        report['provenance']['releasedArtifact'] = release
    overhead = harness_overhead(combined, CURRENT_PLATFORMS)
    if overhead is not None:
        report['harnessOverhead'] = overhead
    if not targeted:
        validate_report(report)
    return report
