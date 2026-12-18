# Run benchmarks on AWS

A campaign measures one or more Git commits on Intel R8i and Graviton R9g.
One controller shares a worker budget across all candidates. It runs on a
private control host so you can disconnect while collection continues.

```text
Workstation  →  control host  →  EC2 workers exchanging leases and results via S3

Each candidate
  build per platform
    ├─ baseline smoke → primary → preliminary reduction → confirmation if needed → reduction
    └─ language smoke → primary → exports     (when you supply language plans)
```

A **phase** has its own directory and ledgers. A **unit** groups measurements
that travel together. A **lease** assigns a worker the remaining groups of
one unit replica. A **pool** holds one phase's workers of a given platform
and instance type. Each worker has a **reservation** for capacity, hours and
cost. The **boot window** limits how many can launch before they report.

This guide follows a focused baseline comparison. For publication, follow
[release qualification](../../../docs/benchmarks/QUALIFICATION_PLAN.md) to
select the full inventory. See the [reference](REFERENCE.md) for settings,
commands, files and recovery, and the
[controller design](../baseline/CAMPAIGN_CONTROL.md) for scheduling.

## Account setup

Complete [one-time setup](ACCOUNT_SETUP.md) before launching. The control
host needs a private network in `us-west-2`. Workers need public subnets in
the default VPC of each launch region. Check access to the VPN, the private
archive bucket and each regional transfer bucket.

### Worker profile

[Create the worker profile](ACCOUNT_SETUP.md#worker-profile) and the
[control host profile](ACCOUNT_SETUP.md#control-host-profile) separately.
The controller checks the worker profile and never provisions IAM roles.

## Qualification inputs

Run the examples from the repository root in Bash. Use Python 3.14 or newer
with the [pinned packages](../requirements.txt), Git, zstd, curl, AWS CLI,
OpenSSH and rsync. Select your profile with `AWS_PROFILE` or use the
standard credential chain. Verify the account before allocating resources.

```bash
aws sts get-caller-identity
python3 tools/re2-benchmark/validate-tooling.py
runner=tools/re2-benchmark/baseline/run-campaign.py
campaign=focused-scan
key="$HOME/.ssh/id_ed25519"
settings="$HOME/$campaign-settings.json"
```

The offline gate generates row protocols and work units and checks the
manifests. Keep plans, settings and results outside Maven's `target`.
Collect performance evidence only on the pinned hosts.

## Machine-hours and cost

One machine-hour is one whole instance running for an hour. Estimate hours
by worker type and market from comparable runs, including startup, retries,
uploads and cleanup. Multiply by current regional rates. Allow separately
for the control host, storage, IP addresses and transfer. More parallelism
can shorten the wait without reducing total hours.

Set a dollar and machine-hour limit before launch. The controller checks
both when reserving workers and extending leases. It uses the hourly rates
you supply. These limits govern worker admission and cannot cap the AWS bill.
Check regional quotas, other workloads and the 32-vCPU safety reserves
(configurable for Spot, fixed for On-Demand). Keep one owner for each
mutable capacity limit. Transfer fleet reservations only when cleanup or a
bound on all remaining work proves them free.

| `purchase` entry for a platform | What the controller buys |
|---|---|
| `spot` | Spot only. The pool waits through shortages. |
| `spot-then-on-demand` (default for an omitted entry) | Spot first. Allow for On-Demand on long groups, interruptions without progress, sustained shortages and the last 10% of estimated pool work. |
| `on-demand` | On-Demand only. |

### Launch regions and purchase

**Without an On-Demand allowance, set both entries to `spot`.** The default
requires `on_demand_max_vcpus` in at least one of the platform's regions.
If any region allows On-Demand, add `on_demand_total` to every hourly rate.
When a pool switches to On-Demand for the last 10%, its Spot workers
keep taking eligible work until the controller admits their replacements.
See [placement and fallback](REFERENCE.md#launch-regions-and-purchase).

### Shared fleet budget

Save settings like these in `$settings`. Replace `<bucket>` and the example
limits and rates with your own. This example covers ordinary workers only.

```json
{
  "max_hosts": 16,
  "max_hosts_per_platform": 16,
  "max_usd": 20,
  "max_machine_hours": 100,
  "regions": {"us-west-2": {"bucket": "<bucket>", "max_vcpus": 32}},
  "platform_regions": {"r8i": ["us-west-2"], "r9g": ["us-west-2"]},
  "purchase": {"r8i": "spot", "r9g": "spot"},
  "hourly_rates": {
    "r8i.large": {"spot": 0.08, "total": 0.10},
    "r9g.large": {"spot": 0.08, "total": 0.10}
  }
}
```

| Field | Choose it from |
|---|---|
| `max_hosts`, `max_hosts_per_platform` | Concurrent workers across the campaign and on either platform. |
| `max_usd`, `max_machine_hours` | Approved worker spend and hours across all candidates and phases. |
| `regions` | Each bucket, regional Spot `max_vcpus` (including other workloads) and optional fleet On-Demand allowance. |
| `platform_regions` | Ordered regions with [pinned images](../baseline/platform-regions.tsv) for each platform. |
| `purchase` | One policy per platform, as above. |
| `hourly_rates` | Maximum Spot bid and a higher hourly total including overhead, valid in every region. |

Ordinary workers have two vCPUs. The R9g language lifecycle pool needs an
eight-vCPU `r9g.2xlarge` and its own rate. Check the
[plan allocations](../language/README.md#aws-dispatch-and-recovery) and
[fleet budget](REFERENCE.md#shared-fleet-budget) before adding plans.

## Freeze a candidate

Choose a fresh campaign ID and a name for each commit. The control host
fetches the commits from GitHub, so verify they are available there.
Uncommitted edits are excluded. Every candidate must share the controller's
committed `tools/re2-benchmark` tree and `benchmark-memory-budgets.tsv`.
Use `main` as the control below only if both match `HEAD`.

```bash
before=$(git rev-parse main)
after=$(git rev-parse HEAD)
candidates=(--candidate "before=$before" --candidate "after=$after")
selection=(--shard trino-operations --shard trino-like)
```

Execution pins each commit at `refs/benchmarks/<campaign>/<name>` on the
controller and records its archive and provenance. Changing a commit,
selection, smoke protocol, release version or language plan requires a
fresh campaign ID.
See [campaign files and naming limits](REFERENCE.md#campaign-root).

For a released JAR add `--release-version VERSION` with the committed
[release manifest](../../../docs/MAINTAINING_REGULATOR.md#final-qualification).
To remeasure 1.0, use `--release-version 1.0` with the collector at
[commit `32406d25`](https://github.com/airlift/regulator/tree/32406d25a6032b15d366cddb414ade57c972d0ee).
For a candidate build omit the option. Results from that build are preliminary.

## Run a phase

Plan one candidate's smoke to inspect `work-items.tsv` before launch.
A single phase only plans. It refuses `--execute`. The default baseline
smoke shortens timings. Use `--smoke-protocol qualification` for full
durations, and keep it on the campaign command too.

```bash
python3 "$runner" smoke "$campaign" --candidate "after=$after" \
  "${selection[@]}" --campaign-root "$HOME/$campaign-plan"
```

Inspect the units and controls for both platforms. Repeat `--shard` to
select baseline shards or omit it for all of them. To add language work,
pass one `--language-plan DIRECTORY` per distinct
[prepared plan](../language/README.md#plan-preparation) to `campaign`.
To plan language smoke separately, repeat the `smoke` command above with
`--language-plan DIRECTORY` in place of `"${selection[@]}"`. Omit `--shard`.

## Run a campaign

Check the resolved candidates and plans first. The first command neither
allocates hosts nor checks the live account or the settings against the work.
The second **starts paid resources**. Launch only one campaign at a time
behind the shared Grafana address.

```bash
run=(python3 "$runner" campaign "$campaign" "${candidates[@]}" "${selection[@]}")
"${run[@]}"
"${run[@]}" --execute --settings "$settings" --ssh-public-key "$key.pub"
```

The controller runs each candidate's phases when its prerequisites pass.
A failed phase blocks dependent work. A fault during setup or dispatch can
pause one phase while others continue. The controller reads the seed settings
once. Use `control` for subsequent changes.

### Engine builds

Each platform builds once per candidate. Check the [build receipts and
archives](REFERENCE.md#engine-builds) shared by baseline and language workers.

## Control host

Verify the host key against the EC2 console before connecting. If the
fingerprints have yet to appear, wait and retry `known-host`. Repeat this
block whenever you replace the host.

```bash
address=$(python3 "$runner" control-host known-host "$campaign")
connect=(ssh -p 443 -i "$key" -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes
  -o "UserKnownHostsFile=$HOME/.ssh/regulator-control-hosts"
  -o GlobalKnownHostsFile=/dev/null -o KnownHostsCommand=none "ec2-user@$address")
remote=("${connect[@]}" /opt/regulator/venv/bin/python "/regulator/control-host/checkout/$runner")
"${remote[@]}" status /regulator/campaign
"${remote[@]}" status /regulator/campaign --results
```

### Watch progress

A larger campaign using both markets might show these lines.

```text
  primary           running as process 4242
    units     212/449 accepted (530/1104 groups), 1 unresolved, 180 queued
    hosts     27 live, 2 not yet reporting
              r8i.large us-east-2 spot: 16 live, 2 not yet reporting
              r9g.large us-west-2 on-demand: 11 live
    spend     $3.12 so far, $1.80 reserved
    finish    about 6:40 p.m. PDT
    medians   boot to ready 68s, boot to first unit 172s, upload 4s
```

`accepted` counts units and groups. Check unresolved work first. Hosts
include reservations awaiting cleanup. Spend so far and the additional
reservation are separate. The finish estimate needs a live host in every
pool with work left. It changes as accepted groups correct the estimates.

`--results` reads accepted groups so far. A ratio above 1 means Regulator
took longer than its comparator. Check the replica count before interpreting
it. Add `--tsv` for a table. See [status fields and flags](REFERENCE.md#status).

Use Grafana's fleet, health and spend dashboards for live worker and lease
detail. The URL comes from `status`. Grafana has no alerts configured.
Follow the [monitor runbook](control-host/MONITOR.md) for periodic checks,
including how to reach the host through Systems Manager if the VPN fails.

## Steer a campaign

Use the recorded campaign ID. At the prompt, enter the operator's `--actor`
value from the [command reference](REFERENCE.md#steer-a-campaign). Choose a
host limit within the authorized budget.

```bash
read -r -p "Operator actor value: " actor
control=("${remote[@]}" control /regulator/campaign --campaign "$campaign" --actor "$actor")
"${control[@]}" set-limit max-hosts 20
```

Check the per-platform and vCPU limits too. Raising the host count alone
cannot extend the phase deadline. The controller applies changes on its
next loop and records them in `campaign-settings-events.tsv`.

| Command | Effect |
|---|---|
| `set-limit` | Change a host, dollar, machine-hour or regional Spot vCPU limit. |
| `add-region` | Check the images and quota, prepare the bucket and copy inputs. |
| `set-purchase` | Change a platform's purchase policy. Check allowances first. |
| `set-share` | Pin a phase's host count or return it to `auto`. |
| `pause` | Suspend launches, new leases and the phase deadline. |
| `drain` | Stop launches while current workers keep taking queued work. |
| `resume` | Restart a paused or draining phase. |
| `stop` | Stop after outstanding leases and cleanup. Keep queued work. |
| `reopen` | Unseal an ended root and clear a stop before restarting the service. |
| `clear-spending-stop` | Allow launches and extensions after accounting is restored. |
| `authorize` | Set the monitor's host, spending or region limits. |

The monitor may only use `set-limit`, `add-region` and `resume` within its
[authority](control-host/MONITOR.md#authority). It cannot increase machine
hours or undo an operator pause or drain.

## Unit workers

Use the [worker reference](REFERENCE.md#unit-workers) to interpret S3 keys,
lease and heartbeat schemas, exit statuses and stop rules.

### Launching a worker

Check the [launch request and startup sequence](REFERENCE.md#launching-a-worker)
when a worker never reports.

### Unit dispatch

Follow [dispatch and retries](REFERENCE.md#unit-dispatch) to trace a replica
from its first lease through accepted groups, retries and confirmation.

## Recovery and evidence

See [recovery requirements](REFERENCE.md#recovery-and-evidence) before
restarting. Keep the root, settings and ledgers together.

| Symptom | What to do |
|---|---|
| Phase paused | Read the reason. Correct the fault and resume with the original inputs. A fault pause grants no lease renewals. |
| Spending stop | Check for an unaccounted instance or request. Resolve it and verify cleanup before clearing the stop. |
| Shrinking boot window | Inspect startup evidence and region health. A late boot halves the window. At the separate boot deadline, the controller releases the initial leases and keeps stopping the host even after a restart. |
| Spot reclaim | Check which groups were accepted. The controller requeues outstanding work under the [retry rules](REFERENCE.md#unit-dispatch). |
| Stuck lease | Check heartbeats, uploads, timeouts and the worker's stop time. Preserve ledgers and reservations until [cleanup](REFERENCE.md#recovering-uploads-during-cleanup) succeeds. |
| Controller down | Inspect the service journal and `campaign-files.sha256`. Restart an interrupted service on the same root. An ended root requires `reopen` first. |

On a healthy control host, inspect or restart the service over SSH.

```bash
"${connect[@]}" sudo journalctl -u "regulator-campaign@$campaign" -n 100
"${connect[@]}" sudo systemctl restart "regulator-campaign@$campaign"
```

If the host failed, replace it on the same volume and repeat the
[connection steps](#control-host). Replacement terminates the old host.
Never run it concurrently with teardown.

```bash
python3 "$runner" control-host replace "$campaign" --ssh-public-key "$key.pub"
```

### Recovering uploads during cleanup

Check [EC2 termination and S3 recovery](REFERENCE.md#recovering-uploads-during-cleanup)
before releasing capacity. An interrupted worker may leave data that never
reached S3.

## Finish and clean up

1. Check every required phase and reduction. A stopped or failed run can
   also have an end manifest (`campaign-files.sha256`). Verify worker cleanup
   and investigate unresolved units before treating a run as complete.
2. Archive the ended root and pull verified summaries. Restore the raw files
   before reducing again or running `status --results` locally.

```bash
python3 "$runner" finish "$campaign" --ssh-identity "$key"
python3 "$runner" fetch "$campaign"
```

3. Keep `raw-archive.tsv` and `campaign-files.sha256`. For a release, use the
   baseline reduction and language exports to [build and publish the
   report](../../../benchmark-report/README.md). Keep the full archive private.
4. Once the archive is verified and Grafana is no longer needed, the operator
   can remove the control host. **It keeps running after `finish`.**

```bash
python3 "$runner" teardown "$campaign" --confirm
```

Teardown snapshots and deletes the campaign volume, removes the host and
Grafana parameters and leaves the shared network, snapshot and archive.
Verify cleanup and account for retained storage. See
[finish and fetch](REFERENCE.md#finish-and-fetch) for retry checks.
