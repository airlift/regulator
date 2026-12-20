import csv
import hashlib
import json
import os
import shutil
import signal
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest
from pathlib import Path


DIRECTORY = Path(__file__).resolve().parent
sys.path.insert(0, str(DIRECTORY.parent / 'baseline'))
import test_offline  # noqa: E402
import engine_build
from unit_dispatch import UNIT_COMPLETION_FIELDS
UNIT = {name: hashlib.sha256(name.encode()).hexdigest() for name in ('first', 'second', 'third')}
# A host stop time no test reaches: 2100-01-01.
FAR_STOP_BY = 4102444800

# S3 as the aws CLI calls it from a unit worker: exact-key listings, reads, and
# checksummed conditional writes, with every write logged in order. A call whose
# key or prefix is under FAKE_FAILED_CALLS fails, logged as its key or prefix,
# until FAKE_FAILED_CALL_LIMIT calls have failed, if it is set, and a Spot
# notice arrives during the Nth failed call, where FAKE_NOTICE_DURING_FAILED_CALL
# is N. On a virtual FAKE_CLOCK a failed call hangs until the timeout it runs under
# ends it, or for an hour without one, and is also logged with its start and end.
# A call whose key or prefix is under FAKE_STALLED_CALLS stalls on the virtual
# clock until just before its timeout and then succeeds, logged as its operation,
# key, start, and end. A Spot notice arrives as the first such call starts whose
# operation FAKE_NOTICE_DURING_STALLED_CALL names, or whose key or body it is a
# fragment of, logged as a notice at that start. Every PUT must carry the
# checksum options, and every PUT but a heartbeat's, which replaces its lease's
# last one, the conditional-write option. FAKE_RACING_LEASES holds
# leases, by key, that the controller writes just before the worker's own put of
# that key. Any call whose key or prefix is under FAKE_DENIED_CALLS, a write as
# much as a read, is denied, as S3 answers a read of a missing key with
# AccessDenied when the caller may not list it, and an object beside its key
# with the suffix .next replaces it once it is read. Every call is logged to
# calls.log as its operation, key, and virtual time, if any, and every PUT that
# lands to puts.log as its key. Each completion marker that lands logs the
# host's stop time as it lands to stop-by-at-markers.log.
FAKE_AWS = r'''#!/usr/bin/env python3
import base64, fcntl, hashlib, json, os, sys
from pathlib import Path
root = Path(os.environ['FAKE_S3'])
def advance_clock(clock, seconds):
    # Advance the clock under the lock the fake sleep takes, so a running group's sleep loses none of its seconds,
    # and return its start and end. Replace the clock whole, so a concurrent reader never sees it empty.
    with open(clock.with_name(f'{clock.name}.lock'), 'w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        start = float(clock.read_text())
        temporary = clock.with_name(f'{clock.name}.{os.getpid()}')
        temporary.write_text(str(start + seconds))
        os.replace(temporary, clock)
    return start, start + seconds
arguments = sys.argv[1:]
options, positional = {}, []
while arguments:
    argument = arguments.pop(0)
    if argument.startswith('--'):
        options[argument] = arguments.pop(0)
    else:
        positional.append(argument)
service, operation = positional[:2]
path = root / options['--bucket'] / options.get('--key', '')
target = options.get('--key', options.get('--prefix', ''))
notice = Path(os.environ['FAKE_NOTICES']) / 'spot-instance-action'
root.mkdir(parents=True, exist_ok=True)
with (root / 'calls.log').open('a') as calls:
    clock = Path(os.environ['FAKE_CLOCK']).read_text() if os.environ.get('FAKE_CLOCK') else '-'
    calls.write(f'{operation} {target} {clock}\n')
if any(fragment in target for fragment in json.loads(os.environ.get('FAKE_DENIED_CALLS', '[]'))):
    sys.exit(f'An error occurred (AccessDenied) when calling the {operation} operation: Access Denied')
if os.environ.get('FAKE_CLOCK') and any(
        fragment in target for fragment in json.loads(os.environ.get('FAKE_STALLED_CALLS', '[]'))):
    start, end = advance_clock(Path(os.environ['FAKE_CLOCK']), float(os.environ.get('FAKE_TIMEOUT_SECONDS', 3600)) - 1)
    trigger = os.environ.get('FAKE_NOTICE_DURING_STALLED_CALL')
    body = Path(options['--body']).read_bytes() if '--body' in options else b''
    with (root / 'stalled-calls.log').open('a') as log:
        if trigger and not notice.exists() and (trigger == operation or trigger in target or trigger.encode() in body):
            notice.write_text('{"action": "terminate", "time": "2026-10-24T12:02:00Z"}')
            log.write(f'notice {target} {start} {start}\n')
        log.write(f'{operation} {target} {start} {end}\n')
failures = root / 'failed-calls.log'
failing = any(fragment in target for fragment in json.loads(os.environ.get('FAKE_FAILED_CALLS', '[]')))
failure = 1 + (len(failures.read_text().splitlines()) if failing and failures.exists() else 0)
if failing and failure <= int(os.environ.get('FAKE_FAILED_CALL_LIMIT', failure)):
    if os.environ.get('FAKE_NOTICE_DURING_FAILED_CALL') == str(failure):
        notice.write_text('{"action": "terminate", "time": "2026-10-24T12:02:00Z"}')
    line = target
    if os.environ.get('FAKE_CLOCK'):
        start, end = advance_clock(Path(os.environ['FAKE_CLOCK']), float(os.environ.get('FAKE_TIMEOUT_SECONDS', 3600)))
        line += f' {start} {end}'
    with failures.open('a') as log:
        log.write(line + '\n')
    if os.environ.get('FAKE_CLOCK'):
        sys.exit(124)
    sys.exit(f'An error occurred (RequestTimeout) when calling the {operation} operation')
if operation == 'list-objects-v2':
    bucket = root / options['--bucket']
    keys = sorted(str(item.relative_to(bucket)) for item in bucket.rglob('*') if item.is_file())
    print(json.dumps({'Contents': [{'Key': key} for key in keys if key.startswith(options['--prefix'])]}))
elif operation == 'get-object':
    if not path.is_file():
        sys.exit('An error occurred (NoSuchKey) when calling the GetObject operation')
    Path(positional[2]).write_bytes(path.read_bytes())
    if path.with_name(path.name + '.next').is_file():
        os.replace(path.with_name(path.name + '.next'), path)
elif operation == 'put-object':
    body = Path(options['--body']).read_bytes()
    racing = json.loads(os.environ.get('FAKE_RACING_LEASES', '{}')).get(options['--key'])
    if racing is not None and not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(racing)
    if options.get('--checksum-algorithm') != 'SHA256' or '--checksum-sha256' not in options or (
            '/heartbeat/' not in options['--key'] and options.get('--if-none-match') != '*'):
        sys.exit(f'PUT of {options["--key"]} lacks its conditional-write and checksum options')
    if options.get('--if-none-match') == '*' and path.exists():
        sys.exit('An error occurred (PreconditionFailed) when calling the PutObject operation')
    if '--checksum-sha256' in options and \
            base64.b64encode(hashlib.sha256(body).digest()).decode() != options['--checksum-sha256']:
        sys.exit('An error occurred (BadDigest) when calling the PutObject operation')
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(body)
    with (root / 'puts.log').open('a') as log:
        log.write(options['--key'] + '\n')
    if options['--key'].endswith('/completion.json'):
        with (root / 'stop-by-at-markers.log').open('a') as log:
            log.write(Path(os.environ['UNIT_WORKER_STOP_BY_FILE']).read_text())
'''

# Instance metadata: a Spot notice exists once its file does.
FAKE_CURL = r'''#!/usr/bin/env python3
import os, sys
from pathlib import Path
if 'PUT' in sys.argv:
    print('token')
    sys.exit(0)
notice = Path(os.environ['FAKE_NOTICES']) / sys.argv[-1].rsplit('/meta-data/', 1)[1].replace('/', '-')
if not notice.is_file():
    sys.exit(22)
print(notice.read_text())
'''

# A virtual clock: date +%s reads it, sleep advances it, and other dates are real.
FAKE_DATE = r'''#!/usr/bin/env python3
import os, sys
from pathlib import Path
if sys.argv[1:] != ['+%s']:
    os.execv('/bin/date', ['date', *sys.argv[1:]])
print(int(float(Path(os.environ['FAKE_CLOCK']).read_text())))
'''
FAKE_SLEEP = r'''#!/usr/bin/env python3
import fcntl, json, os, sys, time
from pathlib import Path
clock = Path(os.environ['FAKE_CLOCK'])
runs = Path(os.environ['FAKE_RUNS'])


def listed():
    recorded = set()
    for line in runs.read_text().splitlines() if runs.is_file() else []:
        try:
            run = json.loads(line)
        except ValueError:
            continue
        recorded.add((f"lease-{run['sequence']}", f"group-{run['group']}"))
    return all((group.parent.name, group.name) in recorded
               for group in Path(os.environ['FAKE_UNIT_ROOT']).glob('lease-*/group-*'))


# A sleep first waits until every group the worker started has recorded its run, so the worker's next measurement
# finds the output the group wrote as it started; a minute of real time without that ends the wait.
deadline = time.monotonic() + 60
while not listed() and time.monotonic() < deadline:
    time.sleep(0.01)
# With FAKE_SLEEP_AFTER_GROUPS, it then waits until every group that has run is gone or a zombie, so the worker's
# next look finds it exited.
if os.environ.get('FAKE_SLEEP_AFTER_GROUPS') and runs.is_file():
    for line in runs.read_text().splitlines():
        stat = Path(f"/proc/{json.loads(line)['pid']}/stat")
        while True:
            try:
                if stat.read_text().rsplit(')', 1)[-1].split()[0] == 'Z':
                    break
            except (FileNotFoundError, ProcessLookupError):
                break
            time.sleep(0.01)
# A group's sleep and the worker's poll advance the clock at once, so each reads and replaces it under its lock, and
# neither loses the other's seconds. Replace the clock whole, so a concurrent reader never sees it empty.
with open(clock.with_name(f'{clock.name}.lock'), 'w') as lock:
    fcntl.flock(lock, fcntl.LOCK_EX)
    temporary = clock.with_name(f'{clock.name}.{os.getpid()}')
    temporary.write_text(str(float(clock.read_text()) + float(sys.argv[1])))
    os.replace(temporary, clock)
'''
# coreutils timeout on the virtual clock: it tells the command when it would be killed.
FAKE_TIMEOUT = r'''#!/usr/bin/env python3
import os, sys
os.environ['FAKE_TIMEOUT_SECONDS'] = sys.argv[1]
os.execvp(sys.argv[2], sys.argv[2:])
'''

# wc -c as the worker sizes a unit result: FAKE_RESULT_BYTES stands in for a large archive.
FAKE_WC = r'''#!/usr/bin/env python3
import os
print(os.environ['FAKE_RESULT_BYTES'])
'''

# A unit's measured group as run-unit.sh measures it on a worker: it exits with
# the status scripted for its lease, or for its lease and group as "<seq>/<group>".
# A group scripted with a child starts one that outlives it unless its process
# group is stopped. A group scripted as quiet writes nothing to its log. One
# scripted until [operation, fragment, count] runs until the fake S3 has logged
# that many calls of the operation whose key holds the fragment, taking no
# virtual time, and fails once a minute of real time passes without them or its
# worker is gone, so a failed test leaves it running no longer. A group
# scripted with once writes a measurement to a file of its own, beside its log,
# as it starts. With grow, it keeps appending while it runs. A group writes its
# log line and first measurement before it records its run, so a worker that
# finds the run recorded finds that output.
FAKE_RUN_UNIT = r'''#!/usr/bin/env python3
import json, os, subprocess, sys, time
from pathlib import Path
unit_id, protocol, replica, group, directory = sys.argv[1:]
sequence = os.environ['RE2_CAMPAIGN_LEASE_SEQUENCE']
units = json.loads(os.environ['FAKE_UNITS'])
behavior = units.get(f'{sequence}/{group}', units.get(sequence, {}))
notices = Path(os.environ['FAKE_NOTICES'])
child = subprocess.Popen(['sleep', '600']).pid if behavior.get('child') else None
if not behavior.get('quiet'):
    print(f'measuring lease {sequence} group {group}', flush=True)
if behavior.get('once') or behavior.get('grow'):
    with open(Path(directory) / 'measurements.out', 'a') as measurements:
        measurements.write('measured a row\n')
with open(os.environ['FAKE_RUNS'], 'a') as runs:
    runs.write(json.dumps({
        'sequence': int(sequence), 'unit_id': unit_id, 'protocol': protocol, 'replica': replica, 'group': group,
        'replica_environment': os.environ['RE2_CAMPAIGN_REPLICA_ID'], 'pid': os.getpid(), 'child': child,
        'order': os.environ.get('JONI_COMPARATOR_ORDER'),
    }) + '\n')
if behavior.get('notice'):
    (notices / 'spot-instance-action').write_text('{"action": "terminate", "time": "2026-10-24T12:02:00Z"}')
    time.sleep(60)
if behavior.get('rebalance'):
    (notices / 'events-recommendations-rebalance').write_text('{"noticeTime": "2026-10-24T12:00:00Z"}')
if behavior.get('until'):
    operation, fragment, count = behavior['until']
    calls = Path(os.environ['FAKE_S3']) / 'calls.log'
    deadline, worker = time.monotonic() + 60, os.getppid()
    while sum(call[0] == operation and fragment in call[1] for call in map(
            str.split, calls.read_text().splitlines() if calls.is_file() else [])) < count:
        if time.monotonic() > deadline or os.getppid() != worker:
            sys.exit(f'the fake S3 never logged {count} {operation} calls of {fragment}')
        time.sleep(0.01)
        if behavior.get('grow'):
            with open(Path(directory) / 'measurements.out', 'a') as measurements:
                measurements.write('measured a row\n')
# The sleep on PATH, so a unit on the virtual clock takes virtual time; none for a group that takes none, since
# with FAKE_SLEEP_AFTER_GROUPS a sleep would wait for this group to exit.
if behavior.get('seconds'):
    subprocess.run(['sleep', str(behavior['seconds'])], check=True)
sys.exit(behavior.get('status', 0))
'''


def lease(sequence, unit=None, replica=1, groups=('1',), **fields):
    work = {'unit_id': UNIT[unit], 'replica_id': replica, 'phase': 'primary', 'protocol': 'smoke'} if unit else {}
    if unit or 'unit_id' in fields:
        work.update(groups=list(groups), stop_by=FAR_STOP_BY)
    return {'schema_version': 2, 'campaign_id': 'campaign', 'platform': 'r8i', 'host_session': 'host-1',
            'sequence': sequence, **work, **fields}


class Worker:
    """A unit worker on a host whose S3, metadata service, and units are fakes, optionally on a virtual clock."""

    def __init__(self, root, clock=False, result_bytes=None):
        self.root = root
        tools = root / 'tools'
        (tools / 'aws').mkdir(parents=True)
        (tools / 'baseline').mkdir()
        shutil.copy(DIRECTORY / 'run-unit-worker.sh', tools / 'aws' / 'run-unit-worker.sh')
        # The worker's environment digest is acceptance's own, from the real baseline modules.
        (tools / 'baseline' / 'unit_session.py').symlink_to(DIRECTORY.parent / 'baseline' / 'unit_session.py')
        self.script = tools / 'aws' / 'run-unit-worker.sh'
        binary = root / 'bin'
        binary.mkdir()
        fakes = [(binary / 'aws', FAKE_AWS), (binary / 'curl', FAKE_CURL),
                 (tools / 'baseline' / 'run-unit.sh', FAKE_RUN_UNIT)]
        if clock:
            fakes += [(binary / 'date', FAKE_DATE), (binary / 'sleep', FAKE_SLEEP),
                      (binary / 'timeout', FAKE_TIMEOUT)]
        if result_bytes is not None:
            fakes.append((binary / 'wc', FAKE_WC))
        for path, source in fakes:
            path.write_text(source)
            path.chmod(0o755)
        self.host = root / 'host'
        self.host.mkdir()
        (self.host / 'environment-manifest.txt').write_text('instance_id=i-1\n')
        (self.host / 'environment.txt').write_text('instance_id=i-1\n')
        self.s3 = root / 's3'
        self.bucket = self.s3 / 'bucket'
        self.notices = root / 'notices'
        self.notices.mkdir()
        # The host's stop time as its user data records it, and as leases move it.
        self.stop_by = root / 'stop-by'
        self.stop_by.write_text(f'{FAR_STOP_BY}\n')
        self.runs_log = root / 'runs.jsonl'
        self.units = root / 'units'
        self.environment = {
            **os.environ,
            'PATH': f'{binary}{os.pathsep}{os.environ["PATH"]}',
            'FAKE_S3': str(self.s3), 'FAKE_NOTICES': str(self.notices), 'FAKE_RUNS': str(self.runs_log),
            'FAKE_UNITS': '{}', 'FAKE_UNIT_ROOT': str(self.units),
            'RE2_CAMPAIGN_ID': 'campaign', 'RE2_CAMPAIGN_PLATFORM': 'r8i', 'RE2_CAMPAIGN_HOST_SESSION': 'host-1',
            'BASELINE_PROTOCOL': 'smoke', 'BASELINE_REGION': 'us-west-2',
            'UNIT_WORKER_BUCKET': 'bucket', 'UNIT_WORKER_LEASE_PREFIX': 'input/leases',
            'UNIT_WORKER_RESULT_PREFIX': 'results', 'UNIT_WORKER_POLL_SECONDS': '0.05',
            'UNIT_WORKER_STOP_BY_FILE': str(self.stop_by), 'UNIT_WORKER_STOP_BY_KEY': 'input/stop-by.json',
            'JONI_COMPARATOR_ORDER': 'forward',
            # macOS tar would add AppleDouble files to the bundles a Linux worker writes.
            'COPYFILE_DISABLE': '1',
        }
        if clock:
            # A virtual second costs no real time, so the worker polls each one.
            self.environment.update({'FAKE_CLOCK': str(root / 'clock'), 'UNIT_WORKER_POLL_SECONDS': '1'})
            (root / 'clock').write_text(str(time.time()))
        if result_bytes is not None:
            self.environment['FAKE_RESULT_BYTES'] = str(result_bytes)

    def write_lease(self, document):
        path = self.bucket / 'input' / 'leases' / f'{document["sequence"]}.json'
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(document))

    def run(self, units=None, controller=lambda worker: None, **environment):
        """units scripts each lease, by sequence, or each group, by "<sequence>/<group>"."""
        self.environment['FAKE_UNITS'] = json.dumps({str(key): value for key, value in (units or {}).items()})
        self.environment.update({f'UNIT_WORKER_{name.upper()}': str(value) for name, value in environment.items()})
        process = subprocess.Popen(
            ['bash', str(self.script), str(self.host), str(self.units)], env=self.environment,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, start_new_session=True)
        try:
            deadline = time.monotonic() + 60
            while process.poll() is None and time.monotonic() < deadline:
                controller(self)
                time.sleep(0.05)
            output = process.communicate(timeout=10)[0]
        finally:
            # A worker that outlived its deadline, or a failed controller callback, leaves nothing running.
            if process.poll() is None:
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                process.communicate()
        return process.returncode, output

    def runs(self):
        if not self.runs_log.exists():
            return []
        return [json.loads(line) for line in self.runs_log.read_text().splitlines()]

    def object(self, key):
        return self.bucket / 'results' / key

    def json(self, key):
        return json.loads(self.object(key).read_text())

    def puts(self):
        return (self.s3 / 'puts.log').read_text().splitlines()

    def stop_reason(self):
        return dict(line.split('=', 1) for line in (self.host / 'worker-session.txt').read_text().splitlines())[
            'stop_reason']


class TestUnitWorker(unittest.TestCase):
    def test_worker_runs_leases_and_their_groups_in_order(self):
        def write_stop_lease_once_awaited(worker):
            if (worker.object('units/3/groups/1/completion.json').exists() and
                    not (worker.bucket / 'input/leases/4.json').exists()):
                worker.write_lease(lease(4, stop=True))

        with tempfile.TemporaryDirectory() as temporary:
            worker = Worker(Path(temporary))
            worker.write_lease(lease(1, 'first', 1))
            # A mirrored replica runs its unit's groups in reverse.
            worker.write_lease(lease(2, 'second', 2, groups=('2', '1')))
            worker.write_lease(lease(3, 'third', 3))
            # The controller writes the stop lease only once the host waits for it.
            status, output = worker.run({}, write_stop_lease_once_awaited, idle_seconds=30)

            self.assertEqual(0, status, output)
            runs = worker.runs()
            groups = [(1, '1'), (2, '2'), (2, '1'), (3, '1')]
            self.assertEqual(
                [(1, UNIT['first'], '1', '1'), (2, UNIT['second'], '2', '2'), (2, UNIT['second'], '2', '1'),
                 (3, UNIT['third'], '3', '1')],
                [(run['sequence'], run['unit_id'], run['replica'], run['group']) for run in runs])
            self.assertTrue(all(run['replica_environment'] == run['replica'] and run['order'] is None
                                for run in runs))
            for sequence, group in groups:
                prefix = f'units/{sequence}/groups/{group}'
                completion = worker.json(f'{prefix}/completion.json')
                self.assertLessEqual(set(UNIT_COMPLETION_FIELDS), set(completion))
                result = worker.object(f'{prefix}/result.tar.gz').read_bytes()
                self.assertEqual(
                    ('complete', f'host-1/{sequence}', group, hashlib.sha256(result).hexdigest(), len(result), 1),
                    (completion['unit_status'], completion['unit_attempt_id'], completion['group_id'],
                     completion['result_sha256'], completion['result_bytes'], completion['upload_attempts']))
                # The marker reports how long the group's result took to pack and upload.
                self.assertTrue(all(type(completion[field]) is float and completion[field] >= 0
                                    for field in ('pack_seconds', 'upload_seconds')), completion)
            with (worker.host / 'worker-leases.tsv').open() as ledger:
                leases = list(csv.DictReader(ledger, delimiter='\t'))
            self.assertEqual([(f'host-1/{sequence}', group) for sequence, group in groups],
                             [(row['unit_attempt_id'], row['group_id']) for row in leases])
            self.assertEqual(['complete'] * 4, [row['outcome'] for row in leases])
            # Each group's result and marker land as soon as the group finishes. Groups this short heartbeat only as
            # each lease starts, as each group completes, and as the worker stops.
            expected = []
            for sequence in (1, 2, 3):
                expected.append(f'results/heartbeat/{sequence}.json')
                for group in (group for leased, group in groups if leased == sequence):
                    expected += [f'results/units/{sequence}/groups/{group}/result.tar.gz',
                                 f'results/units/{sequence}/groups/{group}/completion.json',
                                 f'results/heartbeat/{sequence}.json']
            self.assertEqual([*expected, 'results/heartbeat/4.json'], worker.puts())
            self.assertEqual(('stopped', 'stop-lease'),
                             (worker.json('heartbeat/4.json')['state'], worker.json('heartbeat/4.json')['stop_reason']))
            self.assertEqual('stop-lease', worker.stop_reason())
            # The host's startup timeline ends once, when the worker begins its first unit.
            steps = [line.split('\t') for line in (worker.host / 'startup-timeline.tsv').read_text().splitlines()]
            self.assertEqual(['worker'], [step[0] for step in steps])
            self.assertLessEqual(float(steps[0][1]), float(steps[0][2]))

    def test_worker_stops_when_idle_or_out_of_lifetime(self):
        cases = (
            ('idle', (), ('1',), {}, {'idle_seconds': 1}, []),
            # A failed group is recorded with its status and ends its lease, and the worker goes on.
            ('idle', ('first',), ('1', '2'), {'1/1': {'status': 3}}, {'idle_seconds': 1}, [1]),
            # A unit in flight finishes; no lease starts after the lifetime.
            ('lifetime', ('first', 'second'), ('1',), {1: {'seconds': 2.5}}, {'lifetime_seconds': 2}, [1]),
            # A rebalance recommendation is only a hint; leasing goes on until an instance-action notice.
            ('idle', ('first', 'second'), ('1',), {1: {'rebalance': True}}, {'idle_seconds': 1}, [1, 2]),
        )
        for reason, units, groups, behavior, environment, completed in cases:
            with self.subTest(reason=reason, behavior=behavior), tempfile.TemporaryDirectory() as temporary:
                worker = Worker(Path(temporary), clock=True)
                for sequence, unit in enumerate(units, 1):
                    worker.write_lease(lease(sequence, unit, groups=groups))
                status, output = worker.run(behavior, **environment)

                self.assertEqual(0, status, output)
                self.assertEqual(reason, worker.stop_reason())
                self.assertEqual(completed, [run['sequence'] for run in worker.runs()])
                for sequence in completed:
                    unit_status = behavior.get(sequence, behavior.get(f'{sequence}/1', {})).get('status', 0)
                    completion = worker.json(f'units/{sequence}/groups/1/completion.json')
                    self.assertEqual((unit_status, 'failed' if unit_status else 'complete'),
                                     (completion['exit_status'], completion['unit_status']))
                heartbeat = worker.json(f'heartbeat/{len(completed) + 1}.json')
                self.assertEqual(('stopped', reason), (heartbeat['state'], heartbeat['stop_reason']))
                if reason == 'idle':
                    # Before it stops idle, the worker claims its next lease as its own stop.
                    claim = worker.bucket / 'input' / 'leases' / f'{len(units) + 1}.json'
                    self.assertEqual(lease(len(units) + 1, stop=True, by='worker'), json.loads(claim.read_text()))

    def test_idle_claim_that_loses_to_the_controllers_lease_runs_that_lease(self):
        # The controller writes lease 1 just as the idle worker claims it, so the claim loses, and the worker runs
        # the lease; its claim of lease 2 then wins.
        with tempfile.TemporaryDirectory() as temporary:
            worker = Worker(Path(temporary), clock=True)
            worker.environment['FAKE_RACING_LEASES'] = json.dumps(
                {'input/leases/1.json': json.dumps(lease(1, 'first'))})
            status, output = worker.run(idle_seconds=1)

            self.assertEqual(0, status, output)
            self.assertEqual(('idle', [(1, UNIT['first'])]),
                             (worker.stop_reason(), [(run['sequence'], run['unit_id']) for run in worker.runs()]))
            self.assertEqual(lease(2, stop=True, by='worker'),
                             json.loads((worker.bucket / 'input' / 'leases' / '2.json').read_text()))

    def test_leases_move_the_hosts_stop_time_only_later(self):
        # The host powers off at its stop time, so a lease that names an earlier stop time leaves it unchanged.
        with tempfile.TemporaryDirectory() as temporary:
            worker = Worker(Path(temporary), clock=True)
            start = int(float((worker.root / 'clock').read_text()))
            worker.stop_by.write_text(f'{start + 30}\n')
            worker.write_lease(lease(1, 'first', stop_by=start + 300))
            worker.write_lease(lease(2, 'second', stop_by=start + 200))
            status, output = worker.run({1: {'seconds': 20}, 2: {'seconds': 20}}, idle_seconds=10)

            self.assertEqual(0, status, output)
            self.assertEqual(('idle', [1, 2]), (worker.stop_reason(), [run['sequence'] for run in worker.runs()]))
            self.assertEqual(f'{start + 300}\n', worker.stop_by.read_text())

    def test_renewals_move_the_hosts_stop_time_only_later(self):
        # The controller renews a progressing host's reservation in its stop-by object, which the worker reads each
        # progress interval while a group runs, here twice on the virtual clock, and once more as the group's result
        # lands. A renewal to a later time moves the host's power-off, and one replaced between reads moves it again;
        # an earlier one, one for another host or campaign, none, or a read S3 denies, as it does before the first
        # renewal for a host that may not list the key, leaves the lease's. A group that exits before its first
        # interval still moves the power-off to the renewal published while it ran.
        stop_by = 2000000000
        renewal = {'schema_version': 1, 'campaign_id': 'campaign', 'host_session': 'host-1'}
        later, latest = {**renewal, 'stop_by': stop_by + 600}, {**renewal, 'stop_by': stop_by + 1200}
        running = {'quiet': True, 'until': ['get-object', 'stop-by.json', 2]}
        for documents, denied, group, expected in (([later], False, running, stop_by + 600),
                                                   ([later, latest], False, running, stop_by + 1200),
                                                   ([{**renewal, 'stop_by': stop_by - 600}], False, running, stop_by),
                                                   ([{**later, 'host_session': 'host-0'}], False, running, stop_by),
                                                   ([{**later, 'campaign_id': 'other'}], False, running, stop_by),
                                                   ([], False, running, stop_by),
                                                   ([], True, running, stop_by),
                                                   ([later], False, {'quiet': True}, stop_by + 600)):
            with self.subTest(documents=documents, denied=denied, group=group), \
                    tempfile.TemporaryDirectory() as temporary:
                worker = Worker(Path(temporary), clock=True)
                worker.stop_by.write_text(f'{stop_by - 600}\n')
                worker.write_lease(lease(1, 'first', stop_by=stop_by))
                worker.write_lease(lease(2, stop=True))
                key = worker.bucket / 'input' / 'stop-by.json'
                for document, path in zip(documents, (key, key.with_name('stop-by.json.next'))):
                    path.write_text(json.dumps(document))
                if 'until' not in group:
                    worker.environment['FAKE_SLEEP_AFTER_GROUPS'] = '1'
                if denied:
                    worker.environment['FAKE_DENIED_CALLS'] = json.dumps(['stop-by.json'])
                status, output = worker.run({1: group}, progress_seconds=5)

                self.assertEqual(0, status, output)
                self.assertEqual(0, worker.json('units/1/groups/1/completion.json')['exit_status'])
                self.assertEqual(f'{expected}\n', worker.stop_by.read_text())
                # A running group's reads moved it before its marker; the read after the marker moves it once more.
                self.assertEqual(f'{expected if "until" in group else stop_by}\n',
                                 (worker.s3 / 'stop-by-at-markers.log').read_text())
                self.assertNotIn('AccessDenied', output)
                self.assertNotIn('NoSuchKey', output)

    def test_worker_runs_the_build_phases_engine_build_lease(self):
        # The controller leases a platform's engine build as the build phase's one unit, named rather than hashed.
        with tempfile.TemporaryDirectory() as temporary:
            worker = Worker(Path(temporary))
            worker.environment['BASELINE_PROTOCOL'] = 'qualification'
            worker.write_lease(lease(1, unit_id=engine_build.UNIT_ID, replica_id=1, phase='build',
                                     protocol='qualification'))
            status, output = worker.run(idle_seconds=1)

            self.assertEqual(0, status, output)
            self.assertEqual([(engine_build.UNIT_ID, '1')], [(run['unit_id'], run['replica']) for run in worker.runs()])
            completion = worker.json('units/1/groups/1/completion.json')
            self.assertEqual(('build', engine_build.UNIT_ID, 'complete'),
                             (completion['phase'], completion['unit_id'], completion['unit_status']))

    def test_worker_refuses_a_lease_that_is_not_its_next(self):
        for name, body in (
                ('malformed', '{not json'),
                ('another host', json.dumps(lease(1, 'first', host_session='host-2'))),
                ('another campaign', json.dumps(lease(1, 'first', campaign_id='other'))),
                ('another sequence', json.dumps(lease(2, 'first'))),
                ('no unit', json.dumps(lease(1))),
                ('no stop time', json.dumps(lease(1, 'first', stop_by=None))),
                ('repeated group', json.dumps(lease(1, 'first', groups=('1', '1')))),
                ('two groups in one name', json.dumps(lease(1, 'first', groups=('1,2',)))),
                ('measuring engine build', json.dumps(lease(1, 'first', unit_id=engine_build.UNIT_ID))),
                ('build of a measuring unit', json.dumps(lease(1, 'first', phase='build'))),
                ('engine build at replica 2',
                 json.dumps(lease(1, unit_id=engine_build.UNIT_ID, replica_id=2, phase='build', protocol='smoke')))):
            with self.subTest(lease=name), tempfile.TemporaryDirectory() as temporary:
                worker = Worker(Path(temporary))
                path = worker.bucket / 'input' / 'leases' / '1.json'
                path.parent.mkdir(parents=True)
                path.write_text(body)
                status, output = worker.run()

                self.assertEqual(1, status, output)
                self.assertEqual('invalid-lease', worker.stop_reason())
                self.assertEqual([], worker.runs())

    def test_interruption_keeps_finished_groups_and_bundles_only_the_running_one(self):
        with tempfile.TemporaryDirectory() as temporary:
            worker = Worker(Path(temporary))
            worker.write_lease(lease(1, 'first', 2, groups=('1', '2', '3')))
            worker.write_lease(lease(2, 'second'))
            status, output = worker.run({'1/2': {'notice': True, 'child': True}})

            self.assertEqual(43, status, output)
            finished, run = worker.runs()
            self.assertEqual(('1', '2'), (finished['group'], run['group']))
            with self.assertRaises(ProcessLookupError):
                os.kill(run['pid'], 0)
            # The unit's whole process group stops; its orphaned child is reaped soon after.
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                try:
                    os.kill(run['child'], 0)
                except ProcessLookupError:
                    break
                time.sleep(0.05)
            else:
                os.kill(run['child'], signal.SIGKILL)
                self.fail('the unit\'s child outlived the interruption')
            self.assertEqual(['units/1/groups/1/result.tar.gz', 'units/1/groups/1/completion.json'],
                             [key.removeprefix('results/') for key in worker.puts() if '/units/' in key])
            with tarfile.open(worker.object('events/1-interrupted.tar.gz')) as bundle:
                members = [member.name for member in bundle.getmembers() if member.isfile()]
                interruption = json.load(bundle.extractfile('interruption.json'))
                log = bundle.extractfile('lease-1/group-2/worker-unit.log').read().decode()
            # The finished group is already uploaded; the bundle carries only the running group's log.
            self.assertEqual(['interruption.json', 'lease-1/group-2/worker-unit.log'], members)
            self.assertEqual(
                (1, UNIT['first'], 2, ['1'], '2', 'terminate', '2026-10-24T12:02:00Z'),
                (interruption['sequence'], interruption['unit_id'], interruption['replica_id'],
                 interruption['finished_groups'], interruption['running_group'], interruption['action'],
                 interruption['action_time']))
            self.assertIn('measuring lease 1 group 2', log)
            self.assertEqual('interrupted', worker.json('heartbeat/1.json')['state'])
            self.assertEqual('interrupted', worker.stop_reason())

    def test_failed_result_upload_or_lease_read_leaves_the_unit_incomplete(self):
        # A failing upload gives up within its 90 seconds, each attempt hanging until its timeout on a virtual
        # clock; a Spot notice during its last attempt interrupts the host, as does one during the twelfth failed
        # lease read in a row, on which the worker gives up.
        for failing, notice, expected_status, expected_reason in (
                ('results/units/', 0, 1, 'upload-failure'),
                ('results/units/', 2, 43, 'interrupted'),
                ('input/leases/', 0, 1, 'lease-unreadable'),
                ('input/leases/', 12, 43, 'interrupted')):
            with self.subTest(failing=failing, notice=notice), tempfile.TemporaryDirectory() as temporary:
                worker = Worker(Path(temporary), clock=True)
                worker.write_lease(lease(1, 'first'))
                worker.environment.update({'FAKE_FAILED_CALLS': json.dumps([failing]),
                                           'FAKE_NOTICE_DURING_FAILED_CALL': str(notice)})
                status, output = worker.run(upload_seconds=90)

                self.assertEqual(expected_status, status, output)
                self.assertEqual(expected_reason, worker.stop_reason())
                self.assertFalse(worker.object('units/1/groups/1/completion.json').exists())
                self.assertEqual(bool(notice), worker.object('events/1-interrupted.tar.gz').exists())
                attempts = [[float(value) for value in line.split()[1:]]
                            for line in (worker.s3 / 'failed-calls.log').read_text().splitlines()]
                if expected_reason == 'upload-failure':
                    self.assertEqual(2, len(attempts))
                    self.assertLessEqual(attempts[-1][1] - attempts[0][0], 90)
                elif expected_reason == 'lease-unreadable':
                    self.assertEqual(12, len(attempts))

    def test_running_group_heartbeats_at_most_once_an_interval_while_its_output_grows(self):
        # On the virtual clock, with a 5-second progress interval. A group whose output keeps growing, in any file
        # it writes, heartbeats at each interval, so the controller does not judge a slow host's group stalled. One
        # that writes only its log, once, and falls silent heartbeats once, at the first of three intervals, and one
        # that writes nothing heartbeats only as its lease starts. One whose output grew but that exited before its
        # worker measured it, a 1-second interval in, sends none.
        for behavior, progress, heartbeats in (
                ({'grow': True, 'quiet': True, 'until': ['put-object', 'heartbeat/1.json', 4]}, 5, 3),
                ({'until': ['get-object', 'stop-by.json', 3]}, 5, 1),
                ({'quiet': True, 'until': ['get-object', 'stop-by.json', 3]}, 5, 0),
                ({'once': True, 'quiet': True}, 1, 0)):
            with self.subTest(behavior=behavior), tempfile.TemporaryDirectory() as temporary:
                worker = Worker(Path(temporary), clock=True)
                worker.write_lease(lease(1, 'first'))
                worker.write_lease(lease(2, stop=True))
                if 'until' not in behavior:
                    worker.environment['FAKE_SLEEP_AFTER_GROUPS'] = '1'
                status, output = worker.run({1: behavior}, progress_seconds=progress)

                self.assertEqual(0, status, output)
                self.assertEqual(0, worker.json('units/1/groups/1/completion.json')['exit_status'])
                calls = [call.split() for call in (worker.s3 / 'calls.log').read_text().splitlines()]
                result = next(index for index, call in enumerate(calls)
                              if call[:2] == ['put-object', 'results/units/1/groups/1/result.tar.gz'])
                running = [float(call[2]) for call in calls[:result] if call[0] == 'put-object']
                # Every upload before the group's result is a heartbeat, and each lands.
                puts = worker.puts()
                self.assertEqual(['results/heartbeat/1.json'] * len(running),
                                 puts[:puts.index('results/units/1/groups/1/result.tar.gz')])
                # The heartbeats beyond the one that started the lease, each an interval after the one before.
                self.assertEqual([progress] * heartbeats,
                                 [later - earlier for earlier, later in zip(running, running[1:])])

    def test_failed_heartbeat_is_retried(self):
        # The heartbeat as the lease starts fails once, hanging until its timeout on a virtual clock, and its retry
        # lands before the group's result.
        with tempfile.TemporaryDirectory() as temporary:
            worker = Worker(Path(temporary), clock=True)
            worker.write_lease(lease(1, 'first'))
            worker.write_lease(lease(2, stop=True))
            worker.environment.update({'FAKE_FAILED_CALLS': json.dumps(['results/heartbeat/']),
                                       'FAKE_FAILED_CALL_LIMIT': '1'})
            status, output = worker.run()

            self.assertEqual(0, status, output)
            self.assertEqual(1, len((worker.s3 / 'failed-calls.log').read_text().splitlines()))
            self.assertEqual(['results/heartbeat/1.json', 'results/units/1/groups/1/result.tar.gz'], worker.puts()[:2])

    def test_spot_notice_during_lease_acquisition_or_upload_is_bundled_within_two_minutes(self):
        # Every S3 call stalls until just before its timeout. A notice during the lease's listing or download
        # interrupts the host before its unit starts; one during the unit's result or completion upload
        # interrupts it with that unit's group running; one during the read of its stop-by object after the group
        # finished interrupts it with no group running, the group's ledger row already written; and one during a
        # stop's heartbeat makes the stop an interruption.
        for trigger, unit, running, finished, environment in (
                ('list-objects-v2', None, None, [], {}),
                ('get-object', None, None, [], {}),
                ('result.tar.gz', UNIT['first'], '1', [], {}),
                ('completion.json', UNIT['first'], '1', [], {}),
                ('stop-by.json', UNIT['first'], None, ['1'], {}),
                ('"state": "stopped"', None, None, [], {'lifetime_seconds': 1})):
            with self.subTest(trigger=trigger), tempfile.TemporaryDirectory() as temporary:
                worker = Worker(Path(temporary), clock=True)
                worker.write_lease(lease(1, 'first'))
                worker.environment.update({
                    'FAKE_STALLED_CALLS': json.dumps(['input/leases/', 'input/stop-by.json', 'results/']),
                    'FAKE_NOTICE_DURING_STALLED_CALL': trigger})
                status, output = worker.run(**environment)

                self.assertEqual(43, status, output)
                self.assertEqual('interrupted', worker.stop_reason())
                self.assertEqual([unit] if unit else [], [run['unit_id'] for run in worker.runs()])
                calls = [line.split() for line in (worker.s3 / 'stalled-calls.log').read_text().splitlines()]
                notice = next(float(start) for called, _, start, _ in calls if called == 'notice')
                uploaded = next(float(end) for _, key, _, end in calls if key == 'results/events/1-interrupted.tar.gz')
                self.assertLessEqual(uploaded - notice, 120)
                with tarfile.open(worker.object('events/1-interrupted.tar.gz')) as bundle:
                    record = json.load(bundle.extractfile('interruption.json'))
                self.assertEqual((unit, running, finished),
                                 (record['unit_id'], record['running_group'], record['finished_groups']))
                with (worker.host / 'worker-leases.tsv').open() as ledger:
                    self.assertEqual(finished, [row['group_id'] for row in csv.DictReader(ledger, delimiter='\t')])

    def test_spot_notice_during_a_large_result_upload_still_uploads_the_interruption_bundle(self):
        # A 224 MiB result stretches its upload attempts past the whole interruption budget; the notice that
        # arrives during it is acted on when the attempt ends, and the bundle gets attempts of its own.
        with tempfile.TemporaryDirectory() as temporary:
            worker = Worker(Path(temporary), clock=True, result_bytes=224 * 1024 * 1024)
            worker.write_lease(lease(1, 'first'))
            worker.environment.update({'FAKE_STALLED_CALLS': json.dumps(['results/']),
                                       'FAKE_NOTICE_DURING_STALLED_CALL': 'result.tar.gz'})
            status, output = worker.run()

            self.assertEqual(43, status, output)
            self.assertEqual('interrupted', worker.stop_reason())
            self.assertTrue(worker.object('units/1/groups/1/result.tar.gz').exists())
            self.assertFalse(worker.object('units/1/groups/1/completion.json').exists())
            with tarfile.open(worker.object('events/1-interrupted.tar.gz')) as bundle:
                self.assertEqual(UNIT['first'], json.load(bundle.extractfile('interruption.json'))['unit_id'])
            # The result's attempt ran past an unstretched one; the interruption bundle's did not.
            calls = [line.split() for line in (worker.s3 / 'stalled-calls.log').read_text().splitlines()]
            seconds = {key: float(end) - float(start) for called, key, start, end in calls if called != 'notice'}
            unstretched = 5 + 30
            self.assertGreater(seconds['results/units/1/groups/1/result.tar.gz'], unstretched)
            self.assertLess(seconds['results/events/1-interrupted.tar.gz'], unstretched)


if __name__ == '__main__':
    unittest.main()
