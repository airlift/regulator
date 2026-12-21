"""Adapt frozen baseline comparisons to the language report's result schema."""

from collections import defaultdict
import copy
import csv
from pathlib import Path

from language_data import DIRECTION_WARNING, RATIO_VARIATION_WARNING, SPECIALIZED_VARIANT_SUFFIXES, reduce_hosts


# Sizes in the frozen BenchmarkTrinoLike scenario definitions. They describe
# the complete input, including bytes skipped by prefix or suffix kernels.
LIKE_INPUT_BYTES = {
    'EXACT_MATCH': 6, 'PREFIX_LARGE': 32768, 'SUFFIX_LARGE': 32768,
    'CONTAINS_ABSENT': 32768, 'CONTAINS_LATE': 32768, 'ORDERED_LATE': 32768,
    'ORDERED_DENSE_FALSE': 32768, 'ANY_ASCII': 1, 'ANY_MULTIBYTE': 4,
    'MIXED_LATE': 32768, 'MIXED_ABSENT': 32768, 'WILDCARD_CHAIN': 1024,
}
BASELINE_WARNINGS = {
    'precision-rejected': 'At least one original host exceeded the sample precision gate',
    'host-direction-disagreement': DIRECTION_WARNING,
    'ratio-host-cv-above-5-percent': RATIO_VARIATION_WARNING,
}
# A variant's system is regulator, its variant, then its memory route: regulator-generated-object-row.
SPECIALIZED_SYSTEM_VARIANTS = {'': '', '-regular-engine': '/regular-engine', '-generated': '/generated'}
# Regex variants run on each memory route; LIKE has no routes, so its rows appear in both views.
SPECIALIZED_ROUTES = {'-native-access': ('native',), '-object-row': ('safe',), '': ('native', 'safe')}
# Report language for each baseline comparator.
COMPARATOR_LANGUAGES = {'native-re2': 're2', 'jdk': 'java', 'joni': 'trino', 'rust-regex': 'rust', 'trino-sql': 'like'}
# Comparator for each uap-core application suite.
UAP_CORE_COMPARATORS = {'re2-uap-core': 'native-re2', 'rust-uap-core': 'rust-regex', 'java-uap-core': 'jdk', 'trino-uap-core': 'joni'}
# Each uap-core operation's row name, and each rule set's benchmark parameter and name suffix.
UAP_CORE_OPERATIONS = {'browser-parse': 'browser parse', 'os-parse': 'OS parse', 'os-parse-ua': 'OS parse of browser agents',
                       'browser-build': 'browser build', 'os-build': 'OS build'}
UAP_CORE_RULE_SETS = {'as-written': ('AS_WRITTEN', ''), 'simplified': ('SIMPLIFIED', ' · simplified rules')}
# Regulator's filtered collection, and on the Java and Trino pages its first-match loop, a control without the
# prefilter, in each memory route.
UAP_CORE_SYSTEMS = {'regulator-native-access': ('', 'native'), 'regulator-object-row': ('', 'safe'),
                    'regulator-loop-native-access': ('/loop', 'native'), 'regulator-loop-object-row': ('/loop', 'safe')}
# How each page's comparator runs each rule set, shown with every row, and the note of a control row. A parse row of a
# comparator without a prefilter also says why it is slow; a build row searches nothing.
UAP_CORE_COMPARATOR_NOTES = {
    **{('re2', rule_set): "The comparator is FilteredRE2 with an atom set built as Python's re2.Filter builds one; a parse "
                          "takes its FirstMatch, where uap-python takes the lowest of AllMatches." for rule_set in UAP_CORE_RULE_SETS},
    ('rust', 'simplified'): 'The comparator is regex-filtered as uap-rust runs it, on the rules as uap-rust rewrites them: '
                            '\\d and \\w as ASCII classes and long bounded repeats unbounded. \\s and \\b stay as written.',
    ('rust', 'as-written'): 'The comparator is regex-filtered, the engine uap-rust uses, on the rules with \\d and \\w as ASCII '
                            'classes, as uap-rust rewrites them, and bounded repeats kept. \\s and \\b stay as written, as '
                            'uap-rust leaves them.',
    **{('java', rule_set): 'Java has no prefilter like the ones RE2, the Rust crate and Regulator use{search}. Products such as '
                           'Elasticsearch and uap-java run uap-core this way, which is why it is measured this way.'
       for rule_set in UAP_CORE_RULE_SETS},
    **{('trino', rule_set): 'Joni has no prefilter like the ones RE2, the Rust crate and Regulator use{search}. Trino runs a '
                            'regexp this way.' for rule_set in UAP_CORE_RULE_SETS},
}
UAP_CORE_SEARCH_NOTE = ', so every rule before the winner runs a full search and these rows are very slow'
UAP_CORE_CONTROL_NOTE = 'Control: Regulator without its prefilter.'
BENCHMARK_TOOLS = Path(__file__).resolve().parents[2] / 'tools/re2-benchmark'
# The catalogs that describe baseline rows, relative to the benchmark tools: a frozen baseline's come from its
# collector's archive.
SPECIALIZED_CATALOG = 'baseline/specialized-patterns.tsv'
TPCH_CORPUS = 'manifests/tpch-like-corpus.tsv'
TPCH_WORKLOADS = 'manifests/tpch-like-workloads.tsv'
CATALOGS = (SPECIALIZED_CATALOG, TPCH_CORPUS, TPCH_WORKLOADS)


def read_rows(path):
    with Path(path).open() as source:
        return list(csv.DictReader(source, delimiter='\t'))


def specialized_suite(suite):
    """Whether a baseline suite measures specialized patterns, as each suite named for them does."""
    return 'specialized' in suite.split('-')


def specialized_patterns(tools):
    """Read the baseline's specialized-pattern catalog, keyed by shard, workload and operation."""
    # Patterns contain quotes, so split the lines rather than parse CSV.
    lines = (tools / SPECIALIZED_CATALOG).read_text().splitlines()
    fields = lines[0].split('\t')
    catalog = {}
    for line in lines[1:]:
        entry = dict(zip(fields, line.split('\t'), strict=True))
        key = (entry['shard_id'], entry['workload'], entry['operation'])
        if key in catalog:
            raise ValueError(f'duplicate specialized pattern: {"/".join(key)}')
        catalog[key] = entry
    return catalog


def tpch_columns(tools):
    """Return TPC-H column metadata, with its LIKE pattern, keyed by benchmark workload."""
    columns = {row['column']: row for row in read_rows(tools / TPCH_CORPUS)}
    # BenchmarkTrinoLikeTpch names each workload id after its enum constant: Q02_TYPE_BRASS is q02-type-brass.
    return {row['id'].upper().replace('-', '_'): {**columns[row['column']], 'pattern': row['pattern']}
            for row in read_rows(tools / TPCH_WORKLOADS)}


def specialized_variant(language, system):
    """Return a specialized-pattern system's case-ID suffix and memory route."""
    routes = ('',) if language == 'like' else ('-native-access', '-object-row')
    for fragment, suffix in SPECIALIZED_SYSTEM_VARIANTS.items():
        for route in routes:
            if system == 'regulator' + fragment + route:
                return suffix, route
    raise ValueError(f'unknown specialized-pattern system: {system}')


def variant_gain_warnings(variant, baseline, hosts):
    """Warn about one variant's gain over another from each host's own pair of times.

    Both variants run beside one comparator measurement on each host, so the
    comparator cancels from the host's gain: its variation and its direction
    against Regulator say nothing about the gain.
    """
    logical = variant[0]['logical_row_id']
    def by_host(pairs):
        return {(pair['replica_id'], pair['host_epoch']): pair for pair in pairs}
    variant, baseline = by_host(variant), by_host(baseline)
    if variant.keys() != baseline.keys():
        raise ValueError(f'specialized-pattern variants of {logical} must share one host cohort')
    evidence = []
    for host in sorted(variant):
        pairs = (variant[host], baseline[host])
        if len({(pair['comparator_row_ids'], pair['comparator_score']) for pair in pairs}) != 1:
            raise ValueError(f'specialized-pattern variants of {logical} must share one comparator measurement on host {host[1]}')
        evidence.append({'instanceId': host, 'candidate': {'state': 'compared', 'medianNs': float(pairs[0]['candidate_score'])},
                         'comparator': {'state': 'compared', 'medianNs': float(pairs[1]['candidate_score'])}})
    warnings = reduce_hosts(evidence)['warnings']
    # Raw-sample precision still applies to either variant's own measurement.
    pairs = [*variant.values(), *baseline.values()]
    if any(hosts[pair['platform'], pair['host_epoch'], pair['candidate_row_id']]['outcome'] != 'accepted' for pair in pairs):
        warnings.append(BASELINE_WARNINGS['precision-rejected'])
    return warnings


def process_means(host):
    """A host row's mean and independent-process means, which a reduction made before the reducer kept them lacks."""
    if 'mean_score' not in host:
        return {}
    return {'meanNs': float(host['mean_score']),
            'epochMeansNs': [float(value) for value in host['process_mean_scores'].split(',')]}


def output_contract(pairs, metadata):
    """Require captured contracts for both routes of every paired unit attempt."""
    contracts = []
    for pair in pairs:
        routes = defaultdict(dict)
        for row in metadata:
            # A worker runs several units of a shard and replica, so only the attempt and group name one group's routes.
            if (all(row[field] == pair[field] for field in ('platform', 'unit_attempt_id', 'group_id'))
                    and row['source'].endswith('/run-metadata.txt')):
                if row['key'] in routes[row['source']]:
                    raise ValueError('duplicate captured route metadata')
                routes[row['source']][row['key']] = row['value']
        for system in (pair['candidate_system'], pair['comparator_system']):
            matching = [route for route in routes.values()
                        if system in route.get('systems', '').split(',')]
            if len(matching) > 1:
                raise ValueError('ambiguous captured output contract')
            contracts.append(matching[0].get('trino_output_contract') if matching else None)
    if any(contract is not None for contract in contracts):
        if set(contracts) != {'joni-slice-output-v1'}:
            raise ValueError('mixed or unknown Trino output contracts')
        return {'workContract': 'joni-slice-output-v1'}
    return {}


def baseline_rows(directory, lifecycle_manifest, tools):
    """The report rows of a baseline reduction, described by the catalogs in the benchmark tools directory."""
    directory = Path(directory)
    metadata_path = directory / 'metadata.tsv'
    metadata = read_rows(metadata_path) if metadata_path.exists() else []
    aggregates = {(row['platform'], row['comparison_id']): row
                  for row in read_rows(directory / 'comparison-aggregates.tsv')}
    timings = {(row['platform'], row['row_id']): row
               for row in read_rows(directory / 'row-aggregates.tsv')}
    hosts = {(row['platform'], row['host_epoch'], row['row_id']): row
             for row in read_rows(directory / 'host-rows.tsv')}
    # The reducer leaves a flagged host's samples out of every aggregate, so its comparisons do too.
    excluded = {(row['platform'], row['host_epoch'])
                for row in read_rows(directory / 'host-checks.tsv') if row['flagged'] == 'true'}
    # Each case's family and input size, from each lifecycle manifest that defines it.
    cases = defaultdict(set)
    for case in lifecycle_manifest['cases']:
        cases[case['id']].add((case['family'], case['input_bytes_per_operation']))
    # Read the catalogs lazily; only specialized-pattern rows use them.
    catalog = columns = None
    grouped = defaultdict(list)
    for row in read_rows(directory / 'host-comparator-ratios.tsv'):
        if specialized_suite(row['suite']) or row['suite'] in UAP_CORE_COMPARATORS:
            # Reject specialized and application comparisons instead of silently dropping unsupported units. The
            # reducer scales the comparator's unit into the ratio, but these rows publish both times.
            units = {row['score_unit'], *(hosts[row['platform'], row['host_epoch'], comparator]['score_unit']
                                          for comparator in row['comparator_row_ids'].split(','))}
            if units != {'ns/op'}:
                population = 'specialized-pattern' if specialized_suite(row['suite']) else 'uap-core'
                raise ValueError(f'{population} comparison {row["comparison_id"]} is in {", ".join(sorted(units - {"ns/op"}))}, not ns/op')
        if row['score_unit'] == 'ns/op':
            grouped[row['platform'], row['comparison_id']].append(row)
    surviving = {identity: [pair for pair in pairs if (pair['platform'], pair['host_epoch']) not in excluded]
                 for identity, pairs in grouped.items()}
    short = sorted('/'.join(identity) for identity, pairs in surviving.items()
                   if len(pairs) < 3 and len(pairs) < len(grouped[identity]))
    if short:
        raise ValueError(f'the host check left fewer than three hosts in {", ".join(short)}; '
                         "each needs its unit's confirmation")
    grouped = surviving
    output = []
    # Each specialized pattern's variants, keyed by platform, logical row and memory route.
    patterns = defaultdict(dict)
    for identity, pairs in sorted(grouped.items()):
        row = pairs[0]
        suite, candidate_system, comparator = row['suite'], row['candidate_system'], row['comparator_system']
        variant, route = '', None
        if specialized_suite(suite):
            if catalog is None:
                catalog = specialized_patterns(tools)
            # Row IDs begin with the shard, and regex row IDs name the operation after the workload.
            # Each regex benchmark method also names its variant; LIKE's method is its one operation, matches.
            shard, _, workload_operation = row['logical_row_id'].partition('/')
            workload, _, operation = workload_operation.partition('/')
            operation = operation or timings[row['platform'], row['candidate_row_id']]['benchmark'].rsplit('.', 1)[-1]
            entry = catalog.get((shard, workload, operation))
            if entry is None:
                raise ValueError(f'specialized-pattern row is not in the catalog: {row["logical_row_id"]}')
            if comparator != entry['comparator']:
                raise ValueError(f'specialized-pattern row {row["logical_row_id"]} is compared with {comparator}, not {entry["comparator"]}')
            language = COMPARATOR_LANGUAGES[comparator]
            population, family = 'specialized-patterns', 'Specialized engine and compiler'
            variant, route = specialized_variant(language, candidate_system)
            modes = SPECIALIZED_ROUTES[route]
        elif suite == 'trino-like' and comparator in {'trino-sql', 'trino-optimized'}:
            language, family = 'like', 'LIKE'
            population = 'like' if comparator == 'trino-sql' else 'diagnostics-and-stress'
            if comparator == 'trino-optimized':
                family = 'Optional Trino DFA matcher'
            modes = ('native', 'safe')
        elif suite == 'trino-everyday-operations' and comparator == 'joni':
            language, population, family = 'trino', 'trino-operations', 'Trino operations'
            modes = ('native',) if candidate_system == 'regulator-native-access' else ('safe',)
        elif suite in UAP_CORE_COMPARATORS:
            if comparator != UAP_CORE_COMPARATORS[suite]:
                raise ValueError(f'uap-core row {row["logical_row_id"]} is compared with {comparator}, not {UAP_CORE_COMPARATORS[suite]}')
            if candidate_system not in UAP_CORE_SYSTEMS:
                raise ValueError(f'uap-core row {row["logical_row_id"]} has unknown system {candidate_system}')
            language, population, family = COMPARATOR_LANGUAGES[comparator], 'applications', 'uap-core user agents'
            variant, mode = UAP_CORE_SYSTEMS[candidate_system]
            modes = (mode,)
        else:
            continue
        candidate = timings[row['platform'], row['candidate_row_id']]
        parameters = dict(item.split('=', 1) for item in candidate['parameters'].split(';') if '=' in item)
        operation = candidate['benchmark'].rsplit('.', 1)[-1]
        case_id = row['logical_row_id']
        report_id = case_id
        name = case_id
        size = None
        workload_details = {}
        if specialized_suite(suite):
            operation = entry['operation']
            if parameters['workload'] != workload:
                raise ValueError(f'specialized-pattern row {row["logical_row_id"]} measures workload {parameters["workload"]}')
            name = entry['name']
            case_id = entry['case_prefix'] + workload + variant
            # The regex workloads are split across shards, so the report names them by suite.
            report_id = suite + '/' + workload_operation
            workload_details = {'workload': {'pattern': entry['pattern'], 'description': entry['description']}}
            if language == 'like':
                # Each LIKE operation counts the matches in the leading rows of one TPC-H column.
                if columns is None:
                    columns = tpch_columns(tools)
                column = columns[workload]
                if column['pattern'] != entry['pattern']:
                    raise ValueError(f'specialized LIKE pattern differs from its TPC-H workload: {workload}')
                rows_scanned = int(column['row_count'])
                scanned = f'{column["table"]}.{column["field"]} at scale factor {column["scale_factor"]}'
                workload_details['workload'] |= {
                    'columnRows': rows_scanned, 'inputDescription': f'Each operation scans the first {rows_scanned:,} rows of TPC-H {scanned}.'}
        elif suite == 'trino-everyday-operations':
            workload = parameters['workload']
            case_id = 'everyday/' + workload
            if case_id not in cases:
                raise ValueError(f"Trino-operations baseline row {row['logical_row_id']} needs the language-lifecycle "
                                 f"plan's case {case_id}")
            if len(cases[case_id]) > 1:
                raise ValueError(f'the lifecycle exports define the family or input size of {case_id} differently')
            (family, size), = cases[case_id]
            name = workload
        elif suite in UAP_CORE_COMPARATORS:
            # Row IDs name the rule set and the operation after the shard.
            _, rule_set, operation = row['logical_row_id'].split('/')
            rule_set_parameter, rule_set_name = UAP_CORE_RULE_SETS[rule_set]
            if parameters['ruleSet'] != rule_set_parameter:
                raise ValueError(f'uap-core row {row["logical_row_id"]} measures rule set {parameters["ruleSet"]}')
            case_id = f'uap-core/{rule_set}/{operation}{variant}'
            name = UAP_CORE_OPERATIONS[operation] + rule_set_name + (' · Regulator loop' if variant else '')
            note = UAP_CORE_COMPARATOR_NOTES[language, rule_set].format(
                search='' if operation.endswith('-build') else UAP_CORE_SEARCH_NOTE)
            workload_details = {'workload': {'performanceContext': f'{UAP_CORE_CONTROL_NOTE} {note}' if variant else note}}
        elif suite == 'trino-like':
            case_id = 'trino-like/' + parameters['scenario']
            name = parameters['scenario'].replace('_', ' ').lower()
            size = LIKE_INPUT_BYTES[parameters['scenario']]
            if comparator == 'trino-optimized':
                case_id += '/optimized'
        if 'compile' in operation.lower():
            size = None
        evidence = []
        for pair in pairs:
            host = hosts[pair['platform'], pair['host_epoch'], pair['candidate_row_id']]
            comparator_host = hosts[pair['platform'], pair['host_epoch'], pair['comparator_row_ids']]
            evidence.append({
                'replica': int(pair['replica_id']), 'instanceId': host['instance_id'],
                'candidate': {'state': 'compared', 'medianNs': float(pair['candidate_score']), **process_means(host)},
                'comparator': {'state': 'compared', 'medianNs': float(pair['comparator_score']),
                               **process_means(comparator_host)},
            })
        result = reduce_hosts(evidence, size)
        contract = output_contract(pairs, metadata) if language == 'trino' and operation in {
            'extractAll', 'split', 'replaceLambda'} else {}
        # The baseline reducer already checked raw-sample precision. Do not
        # infer precise timing from its reduced medians alone.
        aggregate = aggregates[identity]
        if aggregate['unresolved'] == 'true':
            result['warnings'].extend(BASELINE_WARNINGS[reason] for reason in aggregate['unresolved_reasons'].split(','))
            result['warnings'] = list(dict.fromkeys(result['warnings']))
        views = []
        for mode in modes:
            views.append({
                'id': 'baseline/' + report_id + ('/optimized' if comparator == 'trino-optimized' else variant), 'caseId': case_id, 'name': name,
                'operation': operation, 'model': operation, 'population': population, 'family': family,
                'language': language, 'platform': row['platform'], 'memoryMode': mode,
                'comparator': 'Trino DFA' if comparator == 'trino-optimized' else None,
                'inputBytes': size, 'source': 'baseline', 'result': copy.deepcopy(result),
                **workload_details, **contract,
            })
        output.extend(views)
        if population == 'specialized-patterns':
            patterns[row['platform'], row['logical_row_id'], route][variant] = (pairs, views)
    # Each variant's gain over every earlier variant in the report's column order.
    for variants in patterns.values():
        present = [suffix for suffix in SPECIALIZED_VARIANT_SUFFIXES if suffix in variants]
        for index, suffix in enumerate(present):
            pairs, views = variants[suffix]
            gains = {}
            for earlier in present[:index]:
                earlier_pairs, earlier_views = variants[earlier]
                gains[earlier_views[0]['id']] = variant_gain_warnings(pairs, earlier_pairs, hosts)
            if gains:
                for view in views:
                    view['variantGainWarnings'] = gains
    return output
