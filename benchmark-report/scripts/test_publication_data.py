import copy
import unittest

import publication_data


def rows(identifier, family, languages=('re2', 'java', 'trino', 'rust'), population='bulk-text'):
    case = identifier.split('/', 1)[1].removesuffix('/execute')
    return [{'id': identifier, 'caseId': case, 'name': case, 'operation': 'execute', 'language': language,
             'platform': platform, 'memoryMode': mode, 'model': 'count', 'population': population,
             'family': family, 'workload': {'pattern': case, 'inputs': [{'bytes': 1}]},
             'mapping': {'status': 'translated', 'patternBytes': len(case)}, 'result': {'state': 'compared'}}
            for language in languages for platform in ('r9g', 'r8i') for mode in ('native', 'safe')]


class TestPublicationData(unittest.TestCase):
    def setUp(self):
        public = [
            *rows('language-bulk/sherlock/execute', 'classic-text'),
            # The ReDoS-shaped synthetic case stays public.
            *rows('language-bulk/imported/rsc/no-exponential/execute', 'synthetic-scaling'),
            *rows('baseline/trino-specialized/extract', 'extract', ('trino',), 'specialized-patterns'),
            *rows('baseline/trino-like/ANY_ASCII/optimized', 'LIKE', ('like',), 'like'),
            *rows('baseline/trino-like/ANY_MULTIBYTE/optimized', 'LIKE', ('like',), 'like'),
            *rows('baseline/like-single-use/ANY_ASCII', 'LIKE', ('like',), 'like'),
            *rows('baseline/like-dfa-single-use/ANY_ASCII/optimized', 'LIKE', ('like',), 'like'),
        ]
        hidden = [
            *rows('language-bulk/opt/literal-prefix/execute', 'optimizer-probe'),
            *rows('language-bulk/imported/rsc/quadratic/execute', 'synthetic-scaling'),
            *rows('language-bulk/engine/onepass/execute', 'engine-probe', ('re2',)),
            *rows('baseline/trino-like/CONTAINS_LATE/optimized', 'LIKE', ('like',), 'like'),
            *rows('baseline/like-dfa-single-use/ANY_ASCII', 'LIKE', ('like',), 'like'),
        ]
        self.public = public
        self.campaign = {
            'sources': {'currentLabel': 'Complete campaign', 'currentCandidate': '0123456789abcdef' * 2 + 'a' * 8,
                        'releaseVersion': '2.0'},
            'methodology': ['Fixture only'], 'provenance': {'collectors': {}},
            # Hidden rows interleave with public ones.
            'rows': [row for pair in zip(public, hidden) for row in pair] + public[len(hidden):],
        }

    def test_publication_keeps_every_row_except_hidden_ones(self):
        campaign = copy.deepcopy(self.campaign)
        result = publication_data.publication_data(campaign)
        self.assertEqual(self.public, result['rows'])
        self.assertEqual(campaign, self.campaign)
        self.assertEqual({
            'policy': 'user-facing-release-v2', 'completeCampaignRows': len(self.campaign['rows']),
            'publishedRows': len(self.public), 'excludedCampaignRows': len(self.campaign['rows']) - len(self.public),
            'internalEvidence': 'docs/benchmarks/results-2.0/raw-archives.json',
        }, result['publicationScope'])

    def test_publication_requires_a_release_version_and_labels_final_and_preliminary_results(self):
        preliminary = publication_data.publication_data(self.campaign)
        self.assertEqual('Regulator 2.0 preliminary results', preliminary['sources']['currentLabel'])
        self.assertEqual({'status': 'preliminary', 'sourcePolicy': 'candidate-build',
                          'note': 'Preliminary results from candidate build 0123456789ab, '
                                  'measured before the 2.0 release.'}, preliminary['publication'])
        # A later candidate's targeted re-measure replaced a public row and a hidden one.
        mixed = copy.deepcopy(self.campaign)
        replaced = [self.public[0], next(row for row in self.campaign['rows'] if publication_data.hidden(row))]
        mixed['provenance']['targetedRemeasure'] = {
            'campaignId': 'remeasure.main', 'candidateCommit': 'c' * 40,
            'replacedRowKeys': [list(publication_data.row_key(row)) for row in replaced]}
        result = publication_data.publication_data(mixed)
        self.assertEqual({'status': 'preliminary', 'sourcePolicy': 'mixed-development-revisions',
                          'note': 'Preliminary results from candidate build 0123456789ab, measured before the 2.0 '
                                  'release. 1 row was re-measured on candidate cccccccccccc after later fixes; each '
                                  'names its source in the download.'}, result['publication'])
        self.assertEqual([list(publication_data.row_key(replaced[0]))],
                         result['provenance']['targetedRemeasure']['replacedRowKeys'])
        self.assertEqual(['Fixture only', 'Rows re-measured in the targeted campaign remeasure.main on candidate '
                          "cccccccccccc, comparators included, replace the base campaign's rows; each keeps the base "
                          'result as its original result.'], result['methodology'])
        # A re-measure that replaced only hidden rows publishes the base candidate build's results alone.
        mixed['provenance']['targetedRemeasure']['replacedRowKeys'] = [list(publication_data.row_key(replaced[1]))]
        hidden_only = publication_data.publication_data(mixed)
        self.assertEqual(preliminary['publication'], hidden_only['publication'])
        self.assertEqual(self.campaign['provenance'], hidden_only['provenance'])
        self.assertEqual(self.campaign['methodology'], hidden_only['methodology'])
        released = copy.deepcopy(self.campaign)
        released['provenance']['releasedArtifact'] = {'version': '2.0'}
        final = publication_data.publication_data(released)
        self.assertEqual('Regulator 2.0 results', final['sources']['currentLabel'])
        self.assertNotIn('publication', final)
        for version in (None, '', '2.0-rc1'):
            changed = copy.deepcopy(self.campaign)
            changed['sources']['releaseVersion'] = version
            with self.subTest(version=version), self.assertRaisesRegex(ValueError, 'release version'):
                publication_data.publication_data(changed)


if __name__ == '__main__':
    unittest.main()
