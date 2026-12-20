import copy
from itertools import product
import json
import os
from pathlib import Path
from types import SimpleNamespace
import tempfile
import unittest

from build_capture_data import read_row_keys, replace_remeasured_rows, validate_campaign_paths, validate_remeasured_cases
from language_data import CURRENT_PLATFORMS, LANGUAGES
from publication_data import publication_data, row_key
import report_data
from test_language_data import report_fixture
from test_report_data import prepare_publication


def candidate_campaign(commit, engine_tree, campaign_id):
    """A candidate-build campaign of the current platforms and languages, measured on its own hosts."""
    report = prepare_publication(report_fixture(CURRENT_PLATFORMS, LANGUAGES), CURRENT_PLATFORMS)
    for row in report['rows']:
        # A release campaign measures the whole LIKE lifecycle in its baseline.
        if row['source'] == 'like-supplement':
            row['source'] = 'baseline'
        for host in row['result']['hosts']:
            host['instanceId'] = f"{campaign_id}-{host['instanceId']}"
    report['sources'].update(currentLabel='Regulator 2.2 candidate results', currentCandidate=commit,
                             engineTree=engine_tree, releaseVersion='2.2')
    report['provenance'] = {'campaignId': campaign_id,
                            'collectors': {'baseline': {'candidate_commit': commit, 'engine_tree': engine_tree}}}
    return report


class TestBuildCaptureData(unittest.TestCase):
    def arguments(self, root):
        names = ('released_campaign', 'targeted_remeasure', 'replaced_rows', 'control_rows', 'output',
                 'complete_output')
        return SimpleNamespace(**{name: root / name for name in names})

    def test_campaign_outputs_are_isolated_from_every_input_and_output(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            arguments = self.arguments(root)
            validate_campaign_paths(arguments)
            outputs = ('output', 'complete_output')
            inputs = ('released_campaign', 'targeted_remeasure', 'replaced_rows', 'control_rows')
            for output in outputs:
                for other in (*outputs, *inputs):
                    if output == other:
                        continue
                    changed = self.arguments(root)
                    setattr(changed, output, getattr(changed, other))
                    with self.subTest(output=output, other=other), self.assertRaisesRegex(
                            ValueError, 'must differ'):
                        validate_campaign_paths(changed)

    def test_campaign_outputs_reject_symlink_and_hardlink_aliases(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for alias in ('symlink', 'hardlink'):
                arguments = self.arguments(root)
                arguments.released_campaign.write_text('{}')
                path = root / alias
                if alias == 'symlink':
                    path.symlink_to(arguments.released_campaign)
                else:
                    os.link(arguments.released_campaign, path)
                arguments.output = path
                with self.subTest(alias=alias), self.assertRaisesRegex(ValueError, 'must differ'):
                    validate_campaign_paths(arguments)

    def test_campaign_outputs_reject_referenced_evidence_paths(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            arguments = self.arguments(root)
            evidence = root / 'evidence'
            (evidence / 'language').mkdir(parents=True)
            (evidence / 'plan').mkdir()
            (evidence / 'primary').mkdir()
            export = evidence / 'language/export.json'
            export.write_text('raw export')
            candidate = evidence / 'candidate.tsv'
            candidate.write_text('collector')
            # The campaign may name its export through a link outside the result root.
            link = root / 'links/export.json'
            link.parent.mkdir()
            link.symlink_to(export)

            for paths, reference in product(('released_campaign', 'targeted_remeasure'), (export, link)):
                # Only the campaign under test names the evidence.
                arguments.released_campaign.write_text('{}')
                arguments.targeted_remeasure.write_text('{}')
                getattr(arguments, paths).write_text(json.dumps({
                    'candidate_provenance': str(candidate),
                    'language': [{'plan': str(evidence / 'plan'), 'export': str(reference)}],
                    'baseline': {'primary': str(evidence / 'primary'),
                                 'reduction': str(evidence / 'reduction')},
                }))
                # The language result root's ledgers and unit attempts, beside its export.
                for output in (export, evidence / 'language/semantic-rejections.tsv',
                               evidence / 'language/units/r8i/unit/replica-1/host/lease-1/unit-receipt.tsv',
                               evidence / 'primary/accepted-units.tsv', evidence / 'regulator.tar.gz'):
                    changed = self.arguments(root)
                    changed.output = output
                    with self.subTest(paths=paths, export=reference, output=output), \
                            self.assertRaisesRegex(ValueError, 'must differ'):
                        validate_campaign_paths(changed)
            self.assertEqual('raw export', export.read_text())
            self.assertEqual('collector', candidate.read_text())

    def test_targeted_remeasure_replaces_listed_rows_and_keeps_their_base_results(self):
        base = candidate_campaign('a' * 40, 'b' * 40, 'base.main')
        remeasure = candidate_campaign('c' * 40, 'd' * 40, 'remeasure.main')
        # The re-measure measured the replaced rows and one stability control.
        replaced = [row_key(row) for row in remeasure['rows'] if row_key(row)[:2] == ('fixture/execute', 'trino')]
        control = ('fixture/execute', 'java', 'r9g', 'native')
        single_use = [row for row in remeasure['rows'] if row_key(row)[:2] == ('fixture/singleUseCount', 'trino')]
        remeasure['rows'] = [row for row in remeasure['rows'] if row_key(row) in {*replaced, control}]

        merged = replace_remeasured_rows(base, remeasure, replaced, [control])
        measured = {row_key(row): row for row in remeasure['rows']}
        originals = {row_key(row): row for row in base['rows']}
        for row in merged['rows']:
            key = row_key(row)
            with self.subTest(row=key):
                if key in replaced:
                    self.assertEqual(measured[key]['result'], row['result'])
                    self.assertEqual(originals[key]['result'], row['originalResult'])
                    self.assertEqual({'campaign_id': 'remeasure.main', 'candidate_commit': 'c' * 40,
                                      'engine_tree': 'd' * 40}, row['measurementSource'])
                else:
                    # The control keeps its base row, as every other row does.
                    self.assertEqual(originals[key], row)
        publication = publication_data(merged)
        self.assertEqual('mixed-development-revisions', publication['publication']['sourcePolicy'])
        self.assertEqual(sorted(map(list, replaced)), publication['provenance']['targetedRemeasure']['replacedRowKeys'])
        report_data.validate_report(publication)
        report_data.validate_publication_scope(publication, [])
        # A second language export of the suite, from a campaign of its own, measured Rust's rows: each replaced row
        # names the campaign that measured it.
        rust = [{**row, 'measurementSource': {'campaign_id': 'remeasure.rust'}}
                for row in candidate_campaign('c' * 40, 'd' * 40, 'remeasure.main')['rows']
                if row_key(row)[:2] == ('fixture/execute', 'rust')]
        exports = replace_remeasured_rows(base, {**remeasure, 'rows': remeasure['rows'] + rust},
                                          [*replaced, *map(row_key, rust)], [control])
        self.assertEqual({row_key(row): 'remeasure.rust' if row['language'] == 'rust' else 'remeasure.main'
                          for row in [*remeasure['rows'], *rust] if row_key(row) != control},
                         {row_key(row): row['measurementSource']['campaign_id']
                          for row in exports['rows'] if 'measurementSource' in row})
        publication = publication_data(exports)
        self.assertEqual(['remeasure.main', 'remeasure.rust'], publication['provenance']['targetedRemeasure']['campaignIds'])
        report_data.validate_report(publication)

        def without(campaign, key):
            return {**campaign, 'rows': [row for row in campaign['rows'] if row_key(row) != key]}

        def released_artifact(campaign):
            return {**campaign, 'provenance': {**campaign['provenance'], 'releasedArtifact': {'version': '2.2'}}}

        changed = copy.deepcopy(remeasure)
        next(row for row in changed['rows'] if row_key(row) == replaced[0])['name'] = 'Changed'
        # The replaced rows measure a specialized pattern whose generated variant stays in the base campaign.
        specialized = copy.deepcopy(base), copy.deepcopy(remeasure)
        for campaign in specialized:
            for row in campaign['rows']:
                if row_key(row) in replaced:
                    row['population'] = 'specialized-patterns'
        specialized[0]['rows'] += [{**row, 'id': row['id'] + '/generated', 'caseId': row['caseId'] + '/generated'}
                                   for row in specialized[0]['rows'] if row_key(row) in replaced]
        # Both variants are replaced, each measured by another campaign.
        variants = copy.deepcopy(specialized)
        generated = [{**row, 'measurementSource': {'campaign_id': 'remeasure.generated'}}
                     for row in variants[0]['rows'] if row['id'].endswith('/generated')]
        variants[1]['rows'] += generated
        # The replaced rows measure a literal probe's uniform distribution, whose tuned one stays in the base campaign.
        probe = copy.deepcopy(base), copy.deepcopy(remeasure)
        for campaign in probe:
            for row in campaign['rows']:
                if row_key(row) in replaced:
                    row['population'] = 'literal-probe'
        probe[0]['rows'] += [{**row, 'id': row['id'] + '/tuned', 'caseId': row['caseId'] + '/tuned'}
                             for row in probe[0]['rows'] if row_key(row) in replaced]
        # The replaced rows measure an application's filtered collection, whose loop control stays in the base
        # campaign, or the loop control, whose filtered collection stays.
        def application(campaign, loop):
            campaign = copy.deepcopy(campaign)
            for row in campaign['rows']:
                if row_key(row) in replaced:
                    row['population'] = 'applications'
                    if loop:
                        row.update(id=row['id'] + '/loop', caseId=row['caseId'] + '/loop')
            return campaign

        filtered = application(base, False), application(remeasure, False)
        filtered[0]['rows'] += [{**row, 'id': row['id'] + '/loop', 'caseId': row['caseId'] + '/loop'}
                                for row in filtered[0]['rows'] if row_key(row) in replaced]
        loop = application(base, True), application(remeasure, True)
        loop_replaced = [(identifier + '/loop', *rest) for identifier, *rest in replaced]
        loop[0]['rows'] += [{**row, 'population': 'applications'} for row in base['rows'] if row_key(row) in replaced]
        # A replaced single-use count whose reused count stays in the base campaign.
        lifecycle = {**remeasure, 'rows': remeasure['rows'] + single_use}
        release = copy.deepcopy(remeasure)
        release['sources']['releaseVersion'] = '2.3'
        cases = (
            ('replaced row the base lacks', without(base, replaced[0]), remeasure, replaced, [control],
             'the base campaign lacks 1 replaced row,'),
            ('replaced row not re-measured', base, without(remeasure, replaced[0]), replaced, [control],
             'the targeted re-measure lacks 1 replaced row,'),
            ('control dropped silently', base, remeasure, replaced, [],
             'has 1 row neither replaced nor named as a control'),
            ('control not re-measured', base, without(remeasure, control), replaced, [control],
             'the targeted re-measure lacks 1 control row,'),
            ('control also replaced', base, remeasure, replaced, [control, replaced[0]],
             'the replaced rows include 1 control row,'),
            ('replaced row describes other work', base, changed, replaced, [control], 'changed the name of row'),
            ('released-artifact base', released_artifact(base), remeasure, replaced, [control],
             "another candidate build's"),
            ('released-artifact re-measure', base, released_artifact(remeasure), replaced, [control],
             "another candidate build's"),
            ('specialized variant split', *specialized, replaced, [control], 'leave 4 base rows the report compares'),
            ('specialized variants from two campaigns', *variants, [*replaced, *map(row_key, generated)], [control],
             'take 4 comparisons from two campaigns'),
            ('literal-probe pair split', *probe, replaced, [control], 'leave 4 base rows the report compares'),
            ('application control split', *filtered, replaced, [control], 'leave 4 base rows the report compares'),
            ('application filtered split', *loop, loop_replaced, [control], 'leave 4 base rows the report compares'),
            ('lifecycle pair split', base, lifecycle, [*replaced, *map(row_key, single_use)], [control],
             'leave 4 base rows the report compares'),
            ('another release', base, release, replaced, [control],
             'release 2.3 cannot replace rows of release 2.2'),
        )
        for name, base_campaign, remeasure_campaign, rows, controls, message in cases:
            with self.subTest(name), self.assertRaisesRegex(ValueError, message):
                replace_remeasured_rows(base_campaign, remeasure_campaign, rows, controls)

    def test_targeted_remeasure_measures_the_base_campaign_case_definitions(self):
        def campaign(root, name, sources):
            """A campaign paths file whose bulk plan measured only the delimiter case."""
            plan = root / name / 'plan'
            (plan / 'source').mkdir(parents=True)
            cases = [{'id': case, 'pattern_bytes': 3, 'source_sha256': source} for case, source in sources.items()]
            (plan / 'source/manifest.json').write_text(json.dumps({'suite': 'language-bulk', 'cases': cases}))
            (plan / 'plan.json').write_text(json.dumps({'partitions': [{'case': 'delimiter', 'language': 'trino'}]}))
            paths = root / name / 'campaign-paths.json'
            paths.write_text(json.dumps({'language': [{'plan': str(plan)}]}))
            return paths

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            base = campaign(root, 'base', {'delimiter': 'a' * 64, 'logLevel': 'b' * 64})
            # A case the re-measure did not measure may change.
            validate_remeasured_cases(base, campaign(root, 'same', {'delimiter': 'a' * 64, 'logLevel': 'c' * 64}))
            # The same pattern and input size over different input bytes is different work.
            changed = campaign(root, 'changed', {'delimiter': 'c' * 64, 'logLevel': 'b' * 64})
            with self.assertRaisesRegex(ValueError, r"language-bulk manifest defines 1 measured case differently "
                                                    r"from the base campaign's, e\.g\. \['delimiter'\]"):
                validate_remeasured_cases(base, changed)

    def test_row_lists_name_each_row_once_by_its_key_columns(self):
        header, row = 'id\tlanguage\tplatform\tmemoryMode\n', 'fixture/execute\ttrino\tr9g\tnative\n'
        cases = (
            ('empty', header, 'rows.tsv names no rows'),
            ('duplicate', header + row + row, 'rows.tsv names 1 row more than once'),
            ('missing column', 'id\tlanguage\tplatform\nfixture/execute\ttrino\tr9g\n',
             'rows.tsv lacks the memoryMode column'),
        )
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'rows.tsv'
            path.write_text(header + row)
            self.assertEqual([('fixture/execute', 'trino', 'r9g', 'native')], read_row_keys(path))
            for name, text, message in cases:
                path.write_text(text)
                with self.subTest(name), self.assertRaisesRegex(ValueError, message):
                    read_row_keys(path)


if __name__ == '__main__':
    unittest.main()
