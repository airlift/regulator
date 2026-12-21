from collections import Counter
from copy import deepcopy
import csv
from pathlib import Path
import sys
import tempfile
import unittest

import baseline_data
from baseline_data import BENCHMARK_TOOLS, baseline_rows, output_contract, read_rows, specialized_patterns, specialized_suite
from language_data import SPECIALIZED_VARIANT_SUFFIXES

sys.path.insert(0, str(BENCHMARK_TOOLS / 'baseline'))
import aggregate_results


class TestOutputContract(unittest.TestCase):
    def setUp(self):
        self.pairs = [dict(platform='c9g', shard_id='operations', replica_id=str(replica),
                           host_epoch=f'host-{replica}', unit_id='unit', unit_attempt_id=f'host-{replica}/1', group_id='1',
                           candidate_system='regulator-native-access', comparator_system='joni')
                      for replica in range(1, 4)]
        self.metadata = []
        for pair in self.pairs:
            for route, systems in [('native', 'regulator-native-access'), ('safe', 'regulator,joni')]:
                for key, value in [('systems', systems), ('trino_output_contract', 'joni-slice-output-v1')]:
                    self.metadata.append({**pair, 'source': f'routes/{route}/run-metadata.txt',
                                          'key': key, 'value': value})

    def test_every_paired_route_must_record_the_new_contract(self):
        self.assertEqual(output_contract(self.pairs, self.metadata), {'workContract': 'joni-slice-output-v1'})

    def test_historical_evidence_is_never_restamped(self):
        self.assertEqual(output_contract(self.pairs, []), {})
        self.assertEqual(output_contract(self.pairs, [row for row in self.metadata if row['key'] == 'systems']), {})

    def test_mixed_missing_or_unknown_contracts_fail(self):
        for index, row in enumerate(self.metadata):
            if row['key'] != 'trino_output_contract':
                continue
            with self.subTest(index=index), self.assertRaisesRegex(ValueError, 'mixed or unknown'):
                output_contract(self.pairs, self.metadata[:index] + self.metadata[index + 1:])
        changed = deepcopy(self.metadata)
        next(row for row in changed if row['key'] == 'trino_output_contract')['value'] = 'future-contract'
        with self.assertRaisesRegex(ValueError, 'mixed or unknown'):
            output_contract(self.pairs, changed)

    def test_other_attempt_metadata_cannot_supply_missing_evidence(self):
        # The host's next lease measured another unit of the same shard and replica, or the lease measured another
        # group of the unit.
        for field, value in [('unit_attempt_id', lambda row: row['unit_attempt_id'].replace('/1', '/2')),
                             ('group_id', lambda row: '2')]:
            changed = deepcopy(self.metadata)
            for row in changed:
                row[field] = value(row)
            with self.subTest(field=field):
                self.assertEqual(output_contract(self.pairs, changed), {})

    def test_duplicate_metadata_fails(self):
        with self.assertRaisesRegex(ValueError, 'duplicate'):
            output_contract(self.pairs, self.metadata + self.metadata[:1])


class TestSpecializedPatternRows(unittest.TestCase):
    MANIFEST = [row for row in read_rows(BENCHMARK_TOOLS / 'baseline/rows.tsv') if specialized_suite(row['suite'])]
    CATALOG = (BENCHMARK_TOOLS / baseline_data.SPECIALIZED_CATALOG).read_text().splitlines()
    WORKLOADS = (BENCHMARK_TOOLS / baseline_data.TPCH_WORKLOADS).read_text().splitlines()
    GENERATED = 'trino-specialized-patterns-a/clickbenchHost/replace/regulator-generated-native-access'
    # The language page of each case prefix, stated apart from the report's comparator mapping.
    PAGES = {'trino-specialized/': 'trino', 're2-specialized/': 're2', 'java-specialized/': 'java',
             'rust-specialized/': 'rust', 'trino-like-specialized/': 'like'}
    # A workload of a hypothetical third shard that the catalog does not list.
    UNCATALOGUED = [{'row_id': f'trino-specialized-patterns-c/literalPrefix/contains/{system}', 'shard_id': 'trino-specialized-patterns-c',
                     'suite': 'trino-specialized-patterns', 'system': system, 'benchmark': 'io.airlift.regulator.BenchmarkSpecializedTrinoRegexp.contains',
                     'parameters': 'workload=literalPrefix', 'comparator': 'joni'}
                    for system in ('regulator-native-access', 'regulator-object-row', 'joni')]

    def rows(self, manifest=MANIFEST, score=lambda row, replica: 10, hosts=lambda rows: rows, comparisons=lambda rows: rows, flagged=(),
             tools=BENCHMARK_TOOLS):
        # The baseline reducer pairs every Regulator variant in a unit attempt with that attempt's one comparator run.
        # Regulator variants take score(row, replica) ns and comparators always take 100 ns.
        tables = {'row-aggregates': [], 'host-rows': []}
        for row in manifest:
            tables['row-aggregates'].append({'platform': 'c9g', 'row_id': row['row_id'], 'benchmark': row['benchmark'], 'parameters': row['parameters']})
            for replica in (1, 2, 3):
                tables['host-rows'].append({
                    'platform': 'c9g', 'shard_id': row['shard_id'], 'suite': row['suite'], 'replica_id': str(replica),
                    'host_epoch': f'epoch-{replica}', 'unit_id': 'unit', 'unit_attempt_id': f'session-{replica}/1', 'group_id': '1',
                    'confirmation': 'false', 'row_id': row['row_id'], 'instance_id': f'i-{replica}',
                    'score': str(score(row, replica) if row['system'].startswith('regulator') else 100), 'score_unit': 'ns/op',
                    'outcome': 'accepted'})
        tables['host-rows'] = hosts(tables['host-rows'])
        _, ratios = aggregate_results.build_comparisons(tables['host-rows'], manifest)
        tables['comparison-aggregates'] = [{'platform': 'c9g', 'comparison_id': comparison, 'unresolved': 'false', 'unresolved_reasons': ''}
                                           for comparison in sorted({row['comparison_id'] for row in ratios})]
        tables['host-comparator-ratios'] = comparisons(ratios)
        tables['host-checks'] = [{'platform': 'c9g', 'host_epoch': f'epoch-{replica}', 'flagged': str(replica in flagged).lower()}
                                 for replica in (1, 2, 3)]
        with tempfile.TemporaryDirectory() as directory:
            for name, rows in tables.items():
                with (Path(directory) / f'{name}.tsv').open('w', newline='') as output:
                    writer = csv.DictWriter(output, fieldnames=list(rows[0]), delimiter='\t')
                    writer.writeheader()
                    writer.writerows(rows)
            return baseline_rows(directory, {'cases': []}, tools)

    def tools(self, catalog=None, workloads=None):
        """Benchmark tools holding the checkout's catalogs, but these specialized-pattern catalog or TPC-H workload
        lines when given, as a collector's archive may."""
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        tools = Path(directory.name)
        for name in baseline_data.CATALOGS:
            (tools / name).parent.mkdir(parents=True, exist_ok=True)
            (tools / name).write_bytes((BENCHMARK_TOOLS / name).read_bytes())
        for name, lines in ((baseline_data.SPECIALIZED_CATALOG, catalog), (baseline_data.TPCH_WORKLOADS, workloads)):
            if lines is not None:
                (tools / name).write_text('\n'.join(lines) + '\n')
        return tools

    def test_every_variant_pairs_with_its_specialized_engine_row_and_earlier_variants(self):
        rows = self.rows()
        # Every regex language measures the same workloads, so its case prefix tells them apart.
        catalog = {(entry['case_prefix'], workload, operation): entry for (_, workload, operation), entry in specialized_patterns(BENCHMARK_TOOLS).items()}
        self.assertEqual({row['population'] for row in rows}, {'specialized-patterns'})
        self.assertEqual({row['comparator'] for row in rows}, {None})
        views = {}
        for row in rows:
            views.setdefault((row['language'], row['memoryMode']), []).append(row)
        # LIKE has no memory routes, so its rows appear in both views. LIKE has no regular-engine variant.
        variants = {language: {'', '/generated'} if language == 'like' else {'/regular-engine', '', '/generated'}
                    for language in self.PAGES.values()}
        patterns = Counter(self.PAGES[entry['case_prefix']] for entry in catalog.values())
        self.assertEqual({view: len(view_rows) for view, view_rows in views.items()},
                         {(language, mode): count * len(variants[language]) for language, count in patterns.items() for mode in ('native', 'safe')})
        for view_rows in views.values():
            self.assertEqual(len({row['id'] for row in view_rows}), len(view_rows))
            anchors = {}
            for row in view_rows:
                prefix, workload = row['caseId'].split('/')[:2]
                self.assertEqual(row['language'], self.PAGES[prefix + '/'], row['caseId'])
                expected = catalog[prefix + '/', workload, row['operation']]
                self.assertEqual((row['name'], row['workload']['pattern'], row['workload']['description']),
                                 (expected['name'], expected['pattern'], expected['description']))
                anchor = expected['case_prefix'] + expected['workload']
                variant = row['caseId'].removeprefix(anchor)
                anchors.setdefault((anchor, row['operation']), {})[variant] = row
            for anchor in anchors.values():
                self.assertEqual(set(anchor), variants[view_rows[0]['language']])
                # Each variant carries gain warnings over every earlier variant in column order.
                earlier = set()
                for suffix in [suffix for suffix in SPECIALIZED_VARIANT_SUFFIXES if suffix in anchor]:
                    self.assertEqual(set(anchor[suffix].get('variantGainWarnings', {})), earlier)
                    earlier.add(anchor[suffix]['id'])

        regular = next(row for row in rows if row['caseId'] == 'trino-specialized/clickbenchHost/regular-engine' and row['memoryMode'] == 'safe')
        self.assertEqual(regular['id'], 'baseline/trino-specialized-patterns/clickbenchHost/replace/regular-engine')
        generated = next(row for row in rows if row['caseId'] == 'trino-like-specialized/Q14_TYPE_PROMO/generated')
        self.assertEqual(generated['id'], 'baseline/trino-like-specialized/Q14_TYPE_PROMO/generated')
        # Each LIKE time scans many TPC-H column rows rather than matching one input.
        self.assertEqual(generated['workload']['columnRows'], 16384)
        self.assertEqual(generated['workload']['inputDescription'], 'Each operation scans the first 16,384 rows of TPC-H part.type at scale factor 1.')
        self.assertIsNone(generated['inputBytes'])

    def test_variant_gain_warnings_pair_each_host_with_itself(self):
        # Against Joni the regular engine is 0.8, 1.0 and 1.2 and generated code 0.1, 0.125 and 0.15:
        # the hosts disagree about Joni, but generated code is 0.125 of the regular engine on every host.
        # The specialized engine's constant 50 ns makes generated code vary against it instead.
        times = {'regular-engine': (80, 100, 120), 'generated': (10, 12.5, 15)}
        def score(row, replica):
            variant = next((name for name in times if f'-{name}-' in row['system']), None)
            return times[variant][replica - 1] if variant else 50
        def gains(hosts=lambda rows: rows, comparisons=lambda rows: rows):
            rows = {row['caseId']: row for row in self.rows(score=score, hosts=hosts, comparisons=comparisons)
                    if row['memoryMode'] == 'native' and row['caseId'].startswith('trino-specialized/clickbenchHost')}
            return rows, rows['trino-specialized/clickbenchHost/generated']['variantGainWarnings']
        rows, warnings = gains()
        regular = rows['trino-specialized/clickbenchHost/regular-engine']
        self.assertIn('Hosts disagree about which engine is faster', regular['result']['warnings'])
        self.assertNotIn('variantGainWarnings', regular)
        self.assertEqual(warnings, {regular['id']: [], rows['trino-specialized/clickbenchHost']['id']: ['Host ratio variation exceeds 5%']})

        def reordered(rows):
            return [row for row in rows if row['candidate_row_id'] != self.GENERATED] + [
                row for row in reversed(rows) if row['candidate_row_id'] == self.GENERATED]
        self.assertEqual(gains(comparisons=reordered)[1], warnings)
        # Raw-sample precision still applies to each variant's own measurement.
        def rejected(rows):
            return [{**row, 'outcome': 'precision-rejected'} if (row['row_id'], row['replica_id']) == (self.GENERATED, '3') else row for row in rows]
        self.assertEqual(gains(hosts=rejected)[1][regular['id']], ['At least one original host exceeded the sample precision gate'])

    def test_two_operations_on_one_workload_remain_two_rows(self):
        extract = [row for row in self.MANIFEST if row['row_id'].startswith('trino-specialized-patterns-a/urlHostPort/extract/')]
        replace = [{**row, 'row_id': row['row_id'].replace('/extract/', '/replace/'), 'benchmark': row['benchmark'].replace('.extract', '.replace')}
                   for row in extract]
        url = next(line for line in self.CATALOG if line.startswith('trino-specialized-patterns-a\turlHostPort\textract\t'))
        tools = self.tools([*self.CATALOG, url.replace('\textract\t', '\treplace\t')])
        rows = [row for row in self.rows(self.MANIFEST + replace, tools=tools)
                if row['caseId'] == 'trino-specialized/urlHostPort' and row['memoryMode'] == 'native']
        self.assertEqual({(row['id'], row['operation']) for row in rows},
                         {('baseline/trino-specialized-patterns/urlHostPort/extract', 'extract'),
                          ('baseline/trino-specialized-patterns/urlHostPort/replace', 'replace')})

    def test_trino_operations_rows_need_the_lifecycle_cases(self):
        # Trino-operations rows read their input size from the lifecycle plan's cases, which this capture lacks.
        operations = [row for row in read_rows(BENCHMARK_TOOLS / 'baseline/rows.tsv')
                      if row['row_id'].startswith('trino-operations/everyday/delimiter/contains/')]
        with self.assertRaisesRegex(ValueError, "needs the language-lifecycle plan's case everyday/delimiter"):
            self.rows(operations)

    def test_uap_core_rows_are_applications_with_their_comparator_notes(self):
        manifest = [row for row in read_rows(BENCHMARK_TOOLS / 'baseline/rows.tsv') if row['suite'].endswith('-uap-core')]
        rows = self.rows(manifest)
        self.assertEqual({row['population'] for row in rows}, {'applications'})
        # Five operations over two rule sets, with Regulator's loop as a control on the Java and Trino pages.
        views = Counter((row['language'], row['memoryMode']) for row in rows)
        self.assertEqual(views, {(language, mode): 20 if language in ('java', 'trino') else 10
                                 for language in ('re2', 'rust', 'java', 'trino') for mode in ('native', 'safe')})
        by_id = {(row['id'], row['memoryMode']): row for row in rows}
        self.assertEqual(len(by_id), len(rows))
        loop = by_id['baseline/java-uap-core/simplified/os-parse-ua/loop', 'safe']
        self.assertEqual((loop['caseId'], loop['name'], loop['operation'], loop['workload']),
                         ('uap-core/simplified/os-parse-ua/loop', 'OS parse of browser agents · simplified rules · Regulator loop',
                          'os-parse-ua', {'performanceContext': 'Control: Regulator without its prefilter. Java has no prefilter '
                                                                'like the ones RE2, the Rust crate and Regulator use, so every '
                                                                'rule before the winner runs a full search and these rows are '
                                                                'very slow. Products such as Elasticsearch and uap-java run '
                                                                'uap-core this way, which is why it is measured this way.'}))
        # A build searches nothing, so its note gives no search as the reason Joni is slow.
        self.assertEqual(by_id['baseline/trino-uap-core/as-written/os-build', 'native']['workload']['performanceContext'],
                         'Joni has no prefilter like the ones RE2, the Rust crate and Regulator use. Trino runs a regexp '
                         'this way.')
        # The Rust comparator runs as uap-rust does only on uap-rust's whole rewrite of the rules; the rules as written
        # keep their bounded repeats.
        filtered = by_id['baseline/rust-uap-core/as-written/browser-build', 'native']
        self.assertEqual((filtered['caseId'], filtered['name'], filtered['workload']['performanceContext']),
                         ('uap-core/as-written/browser-build', 'browser build',
                          'The comparator is regex-filtered, the engine uap-rust uses, on the rules with \\d and \\w as '
                          'ASCII classes, as uap-rust rewrites them, and bounded repeats kept. \\s and \\b stay as '
                          'written, as uap-rust leaves them.'))
        self.assertEqual(by_id['baseline/rust-uap-core/simplified/browser-build', 'native']['workload']['performanceContext'],
                         'The comparator is regex-filtered as uap-rust runs it, on the rules as uap-rust rewrites them: '
                         '\\d and \\w as ASCII classes and long bounded repeats unbounded. \\s and \\b stay as written.')

        def changed(row_id, **changes):
            return [{**row, **changes} if row['row_id'] == row_id else row for row in manifest]
        def unit(system):
            return lambda rows: [{**row, 'score_unit': 'us/op'} if row['row_id'].endswith('/' + system) else row for row in rows]
        unknown = [{**row, 'row_id': row['row_id'].replace('/regulator-loop-', '/regulator-other-'),
                    'system': row['system'].replace('regulator-loop-', 'regulator-other-')}
                   for row in manifest if row['system'].startswith('regulator-loop-')]
        for fixture, error in (
                ({'manifest': manifest + unknown},
                 'uap-core row java-uap-core/as-written/browser-build has unknown system regulator-other-native-access'),
                ({'manifest': changed('re2-uap-core/simplified/os-parse/regulator-native-access', parameters='ruleSet=AS_WRITTEN')},
                 'measures rule set AS_WRITTEN'),
                # JMH and the native runners must both report nanoseconds; the report would drop any other unit.
                ({'hosts': unit('regulator-object-row')}, 'uap-core comparison .* is in us/op, not ns/op'),
                ({'hosts': unit('jdk')}, 'uap-core comparison .* is in us/op, not ns/op'),
                ({'comparisons': lambda ratios: [{**ratio, 'comparator_system': 'joni'} if ratio['suite'] == 'java-uap-core' else ratio
                                                 for ratio in ratios]}, 'is compared with joni, not jdk')):
            with self.subTest(error=error), self.assertRaisesRegex(ValueError, error):
                self.rows(**{'manifest': manifest, **fixture})

    def test_duplicate_catalog_entries_fail(self):
        with self.assertRaisesRegex(ValueError, 'duplicate specialized pattern'):
            specialized_patterns(self.tools([*self.CATALOG, self.CATALOG[1]]))

    def test_rejects_rows_that_differ_from_the_catalog_or_their_pairing(self):
        experimental = [{**row, 'row_id': row['row_id'].replace('/regulator-generated-', '/regulator-experimental-'),
                         'system': row['system'].replace('regulator-generated-', 'regulator-experimental-')}
                        for row in self.MANIFEST if row['system'].startswith('regulator-generated-')]
        mislabelled = [{**row, 'parameters': 'workload=keyValue'} if row['row_id'] == self.GENERATED else row for row in self.MANIFEST]
        def like(system, **changes):
            return lambda rows: [{**row, **changes} if row['row_id'].startswith('trino-like-specialized/') and row['row_id'].endswith('/' + system)
                                 else row for row in rows]
        def like_comparisons(**changes):
            return lambda rows: [{**row, **changes} if row['suite'] == 'trino-like-specialized' else row for row in rows]
        def third(**changes):
            return lambda rows: [{**row, **changes} if (row['candidate_row_id'], row['replica_id']) == (self.GENERATED, '3') else row for row in rows]
        def missing(rows):
            return [row for row in rows if (row['candidate_row_id'], row['replica_id']) != (self.GENERATED, '3')]
        cases = {
            # The reducer pairs every Regulator system with Joni, so an unknown regex variant reaches import.
            'unknown variant': ({'manifest': self.MANIFEST + experimental}, 'unknown specialized-pattern system: regulator-experimental-native-access'),
            'uncatalogued workload': ({'manifest': self.MANIFEST + self.UNCATALOGUED}, 'not in the catalog: trino-specialized-patterns-c/literalPrefix/contains'),
            'mislabelled workload': ({'manifest': mislabelled}, 'measures workload keyValue'),
            'candidate unit': ({'hosts': like('regulator', score_unit='us/op')}, 'is in us/op, not ns/op'),
            # The reducer scales a 0.1 us comparator into the ratio, but import would publish 0.1 ns.
            'comparator unit': ({'hosts': like('trino-sql', score='0.1', score_unit='us/op')}, 'is in us/op, not ns/op'),
            'unexpected comparator': ({'comparisons': like_comparisons(comparator_system='trino-optimized')},
                                      'compared with trino-optimized, not trino-sql'),
            'missing host': ({'comparisons': missing}, 'must share one host cohort'),
            # A comparison the host check leaves with no hosts is refused, not dropped.
            'every host flagged': ({'flagged': (1, 2, 3)}, "fewer than three hosts in c9g/.*; each needs its unit's confirmation"),
            'comparator score': ({'comparisons': third(comparator_score='101')}, 'one comparator measurement on host epoch-3'),
            'comparator row': ({'comparisons': third(comparator_row_ids='trino-specialized-patterns-a/urlHostPort/extract/joni')},
                               'one comparator measurement on host epoch-3'),
        }
        for case, (fixture, error) in cases.items():
            with self.subTest(case=case), self.assertRaisesRegex(ValueError, error):
                self.rows(**fixture)
        changed = [line.replace('\t%BRASS\t', '\t%COPPER\t') for line in self.CATALOG]
        with self.assertRaisesRegex(ValueError, 'differs from its TPC-H workload: Q02_TYPE_BRASS'):
            self.rows(tools=self.tools(changed))

    def test_rows_take_their_catalogs_from_the_given_tools(self):
        # A frozen baseline's collector may have catalogued a pattern otherwise than the checkout does.
        catalog = [line.replace('\t%BRASS\t', '\t%COPPER\t') for line in self.CATALOG]
        workloads = [line.replace('\t%BRASS\t', '\t%COPPER\t') for line in self.WORKLOADS]
        rows = self.rows(tools=self.tools(catalog, workloads))
        self.assertEqual({row['workload']['pattern'] for row in rows if row['caseId'].split('/')[1] == 'Q02_TYPE_BRASS'},
                         {'%COPPER'})
