"""Build report data from complete verified captures, never from prior HTML. A later candidate's targeted re-measure
may replace some of their rows."""

import argparse
from collections import Counter, defaultdict
import copy
import json
from pathlib import Path
import sys

from baseline_data import read_rows
from language_data import comparison_group, digest, mixed_campaign_comparisons
from publication_data import publication_data, row_key
from report_data import validate_publication_scope, validate_report, validate_targeted_remeasure

# A replaced row brings its own measurements and names the campaign that measured them; its other fields must
# describe the base row's work.
MEASUREMENTS = {'result', 'variantGainWarnings', 'measurementSource'}


def load(path):
    with Path(path).open() as source:
        return json.load(source)


def write_report(report, path):
    validate_report(report)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(
        report, allow_nan=False, ensure_ascii=False, separators=(',', ':')) + '\n')


def campaign_inputs(option, path):
    """The campaign paths file and every evidence path it names."""
    inputs = {option: path}
    if path.exists():
        plan = load(path)
        if plan.get('candidate_provenance'):
            inputs[f'{option} candidate provenance'] = Path(plan['candidate_provenance'])
        for index, item in enumerate(plan.get('language', [])):
            for field in ('plan', 'export', 'candidate_provenance'):
                if item.get(field):
                    inputs[f'{option} language[{index}].{field}'] = Path(item[field])
            if item.get('export'):
                # The campaign's result root holds the export beside its ledgers and accepted unit attempts;
                # a linked export names it by its target.
                inputs[f'{option} language[{index}] result root'] = Path(item['export']).resolve().parent
        baseline = plan.get('baseline', {})
        for field in ('primary', 'confirmation', 'reduction', 'candidate_provenance'):
            if baseline.get(field):
                inputs[f'{option} baseline.{field}'] = Path(baseline[field])
        # The baseline's units, protocols and catalogs come from the collector archive beside its pin, and its
        # reducer identity too when the reduction's summary names none.
        pin = baseline.get('candidate_provenance', plan.get('candidate_provenance'))
        if pin:
            from release_capture import COLLECTOR_ARCHIVE
            inputs[f'{option} baseline collector archive'] = Path(pin).parent / COLLECTOR_ARCHIVE
    return inputs


def validate_campaign_paths(arguments):
    inputs = campaign_inputs('--released-campaign', arguments.released_campaign)
    if arguments.targeted_remeasure is not None:
        inputs |= campaign_inputs('--targeted-remeasure', arguments.targeted_remeasure)
        for option, path in (('--replaced-rows', arguments.replaced_rows), ('--control-rows', arguments.control_rows)):
            if path is not None:
                inputs[option] = path
    outputs = {
        '--output': arguments.output,
        '--complete-output': arguments.complete_output,
    }

    def aliases(first, second):
        first_resolved = first.resolve()
        second_resolved = second.resolve()
        if first_resolved == second_resolved:
            return True
        if second.is_dir() and first_resolved.is_relative_to(second_resolved):
            return True
        return first.exists() and second.exists() and first.samefile(second)

    items = list(outputs.items())
    for index, (name, path) in enumerate(items):
        for other_name, other_path in items[index + 1:] + list(inputs.items()):
            if aliases(path, other_path):
                raise ValueError(f'{name} must differ from {other_name}')


def validate_reduction(directory):
    for row in read_rows(directory / 'output-checksums.tsv'):
        path = directory / row['file']
        if path.stat().st_size != int(row['size_bytes']) or digest(path) != row['sha256']:
            raise ValueError(f'baseline reduction changed: {path}')


def counted(number, noun):
    """A number and its noun, plural unless the number is one."""
    return f'{number} {noun}' if number == 1 else f'{number} {noun}s'


def read_row_keys(path):
    """The rows a TSV names by its id, language, platform and memoryMode columns; other columns are ignored."""
    try:
        keys = [row_key(row) for row in read_rows(path)]
    except KeyError as error:
        raise ValueError(f'{path} lacks the {error.args[0]} column') from None
    if not keys:
        raise ValueError(f'{path} names no rows')
    repeated = sorted(key for key, number in Counter(keys).items() if number > 1)
    if repeated:
        raise ValueError(f'{path} names {counted(len(repeated), "row")} more than once, e.g. {repeated[:3]}')
    return keys


def plan_cases(paths):
    """Each language plan of a campaign: its suite, its frozen manifest's case definitions by case ID, and the IDs
    of the cases it measured."""
    for item in load(paths)['language']:
        directory = Path(item['plan'])
        manifest = load(directory / 'source/manifest.json')
        yield (manifest['suite'], {case['id']: case for case in manifest['cases']},
               {part['case'] for part in load(directory / 'plan.json')['partitions']})


def validate_remeasured_cases(base_paths, remeasure_paths):
    """Require each of the targeted re-measure's language manifests to define each case its plan measured as the
    base campaign's do. A report row keeps only a pattern preview and the mean input size, which cannot show the
    same inputs."""
    base = {suite: cases for suite, cases, _ in plan_cases(base_paths)}
    changed = defaultdict(list)
    for suite, cases, measured in plan_cases(remeasure_paths):
        for case in sorted(measured):
            if cases[case] != base.get(suite, {}).get(case):
                changed[suite].append(case)
    if changed:
        suite, cases = min(changed.items())
        raise ValueError(f"the targeted re-measure's {suite} manifest defines {counted(len(cases), 'measured case')} "
                         f"differently from the base campaign's, e.g. {cases[:3]}")


def replace_remeasured_rows(base, remeasure, replaced, controls):
    """Replace a candidate-build campaign's rows with a later candidate's targeted re-measure of them.

    Each replaced row keeps the base result as its original result and names the re-measure's build and the campaign
    that measured it: its language export's, or the re-measure's own for a baseline row. Every row the re-measure
    measured is either replaced or a named control, a stability check that keeps its base row. Rows the
    report compares with each other are replaced together, so no comparison spans two campaigns."""
    if 'releasedArtifact' in base['provenance'] or 'releasedArtifact' in remeasure['provenance']:
        raise ValueError("a targeted re-measure replaces a candidate build's rows with another candidate build's")
    base_version, remeasure_version = base['sources'].get('releaseVersion'), remeasure['sources'].get('releaseVersion')
    if base_version != remeasure_version:
        raise ValueError(f'the targeted re-measure of release {remeasure_version} cannot replace rows of release '
                         f'{base_version}')
    measured = {row_key(row): row for row in remeasure['rows']}
    replaced, controls = set(replaced), set(controls)
    campaigns = (('base campaign', {row_key(row) for row in base['rows']}), ('targeted re-measure', measured.keys()))
    for name, keys in campaigns:
        missing = sorted(replaced - keys)
        if missing:
            raise ValueError(f'the {name} lacks {counted(len(missing), "replaced row")}, e.g. {missing[:3]}')
    unmeasured = sorted(controls - measured.keys())
    if unmeasured:
        raise ValueError(f'the targeted re-measure lacks {counted(len(unmeasured), "control row")}, '
                         f'e.g. {unmeasured[:3]}')
    both = sorted(replaced & controls)
    if both:
        raise ValueError(f'the replaced rows include {counted(len(both), "control row")}, e.g. {both[:3]}')
    unlisted = sorted(measured.keys() - replaced - controls)
    if unlisted:
        raise ValueError(f'the targeted re-measure has {counted(len(unlisted), "row")} neither replaced nor named as '
                         f'a control, e.g. {unlisted[:3]}')
    groups = defaultdict(set)
    for row in base['rows']:
        group = comparison_group(row)
        if group is not None:
            groups[group].add(row_key(row))
    split = sorted(key for group in groups.values() if group & replaced for key in group - replaced)
    if split:
        raise ValueError(f'the replaced rows leave {counted(len(split), "base row")} the report compares with them, '
                         f'e.g. {split[:3]}')
    sources, provenance = remeasure['sources'], remeasure['provenance']
    campaigns = {key: measured[key].get('measurementSource', {}).get('campaign_id', provenance['campaignId'])
                 for key in replaced}
    mixed = mixed_campaign_comparisons([measured[key] for key in replaced], lambda row: campaigns[row_key(row)])
    if mixed:
        raise ValueError(f'the replaced rows take {counted(len(mixed), "comparison")} from two campaigns, '
                         f'e.g. {mixed[:3]}')
    build = {'campaign_id': provenance['campaignId'], 'candidate_commit': sources['currentCandidate'],
             'engine_tree': sources['engineTree']}
    label = f"{base['provenance']['campaignId']} on candidate {base['sources']['currentCandidate'][:12]}"
    merged = copy.deepcopy(base)
    for index, row in enumerate(merged['rows']):
        key = row_key(row)
        if key not in replaced:
            continue
        new = measured[key]
        changed = sorted(field for field in (row.keys() | new.keys()) - MEASUREMENTS
                         if row.get(field) != new.get(field))
        if changed:
            raise ValueError(f"the targeted re-measure changed the {', '.join(changed)} of row {key}")
        merged['rows'][index] = {**copy.deepcopy(new), 'originalResult': row['result'], 'originalResultLabel': label,
                                 'measurementSource': {**build, 'campaign_id': campaigns[key]}}
    merged['provenance']['targetedRemeasure'] = {
        **copy.deepcopy(provenance), 'candidateCommit': build['candidate_commit'], 'engineTree': build['engine_tree'],
        'campaignIds': sorted({row['measurementSource']['campaign_id'] for row in merged['rows']
                               if row_key(row) in replaced}),
        'replacedRowKeys': [list(key) for key in sorted(replaced)]}
    validate_targeted_remeasure(merged)
    return merged


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--released-campaign', type=Path, required=True,
                        help='complete campaign paths and release version, of the released artifact or a '
                             'candidate build')
    parser.add_argument('--complete-output', type=Path, required=True,
                        help='complete campaign capture for the private evidence archive')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--targeted-remeasure', type=Path,
                        help="campaign paths of a later candidate build's targeted re-measure, whose rows replace the "
                             "candidate-build campaign's")
    parser.add_argument('--replaced-rows', type=Path,
                        help='TSV naming, by id, language, platform and memoryMode, the rows the re-measure replaces')
    parser.add_argument('--control-rows', type=Path,
                        help='TSV naming the re-measured stability controls, which keep the base rows')
    arguments = parser.parse_args()
    if ((arguments.targeted_remeasure is None) != (arguments.replaced_rows is None)
            or (arguments.control_rows is not None and arguments.targeted_remeasure is None)):
        parser.error('--targeted-remeasure and --replaced-rows go together, '
                     'and --control-rows requires --targeted-remeasure')
    try:
        validate_campaign_paths(arguments)
    except ValueError as error:
        parser.error(str(error))
    from release_capture import build as build_release
    # The statistical analysis needs NumPy, which only this step, not the report build, requires.
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'analysis'))
    from estimates import estimate_comparisons
    try:
        complete = build_release(arguments.released_campaign)
        estimate_comparisons(complete)
        if arguments.targeted_remeasure is not None:
            remeasure = build_release(arguments.targeted_remeasure, targeted=True)
            estimate_comparisons(remeasure)
            validate_remeasured_cases(arguments.released_campaign, arguments.targeted_remeasure)
            complete = replace_remeasured_rows(
                complete, remeasure, read_row_keys(arguments.replaced_rows),
                read_row_keys(arguments.control_rows) if arguments.control_rows else [])
        report = publication_data(complete)
        # Validate the complete capture and publication before writing either output.
        validate_report(complete)
        validate_report(report)
        validate_publication_scope(report, [])
    except ValueError as error:
        parser.error(str(error))
    write_report(complete, arguments.complete_output)
    write_report(report, arguments.output)
    print(f"Built {len(report['rows'])} report rows from verified captures: {arguments.output}")


if __name__ == '__main__':
    main()
