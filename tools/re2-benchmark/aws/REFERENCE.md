# AWS campaign reference

Use the [operator guide](README.md) to run a campaign and
[account setup](ACCOUNT_SETUP.md) to provision shared resources. The
[controller design](../baseline/CAMPAIGN_CONTROL.md) explains the scheduler,
host shares, telemetry and recovery model.

- [Inputs and files](#qualification-inputs) and [phase plans](#run-a-phase)
- [Fleet settings](#shared-fleet-budget) and [placement](#launch-regions-and-purchase)
- [Commands](#steer-a-campaign) and [status fields](#status)
- [Control host](#control-host) and [archive verification](#finish-and-fetch)
- [Build archives](#engine-builds) and [worker launch](#launching-a-worker)
- [Worker protocol](#unit-workers), [dispatch](#unit-dispatch) and [cleanup](#recovery-and-evidence)

## Qualification inputs

The checked-in inputs are:

- `baseline/rows.tsv`: every accepted benchmark row
- `baseline/shards.tsv`: the qualification shards, including focused LIKE lifecycle collection
- `baseline/shard-dispatch.tsv`: route and system ownership
- `baseline/platforms.tsv`: instance, AMI, JDK, and package identities
- `baseline/platform-regions.tsv`: each platform's AMI ID in each launch region
- `baseline/comparators.tsv`: pinned comparator identities
- `baseline/protocol-representatives.tsv`: bounded/full protocol equivalence

`baseline/generate-units.py` derives the rest from them and writes it beside
the baseline tooling:

- `baseline/row-protocol.tsv`: each row's frozen qualification protocol
- `baseline/units.tsv` and `baseline/unit-rows.tsv`: the work units each shard's
  rows are divided into, measured one at a time by `baseline/run-unit.sh`

These tables are not checked in. [Freezing a candidate](README.md#freeze-a-candidate)
generates them with the candidate's own generator and adds them to its
archive, and the controller reads its own copy from the baseline directory,
which must match.

Generate the tables and run the validators before allocating hosts:

```bash
python3 tools/re2-benchmark/baseline/generate-units.py
python3 tools/re2-benchmark/baseline/validate-manifest.py
python3 tools/re2-benchmark/baseline/validate-protocol-representatives.py
```

## Campaign root

Each phase names its candidate with `--candidate NAME=COMMITISH` and keeps its
results under a campaign root, by default
`benchmark-results/pre-review-baseline/<campaign>`:

- `candidates.tsv`: each candidate's name, commit, ref, and archive SHA-256
- `<name>/candidate/`: the candidate's `regulator.tar.gz` and `provenance.tsv`
- `<name>/build`, `<name>/smoke`, `<name>/primary`, and `<name>/confirmation`:
  its phases, run as campaign `<campaign>.<name>`
- `<name>/preliminary-reduction` and `<name>/reduction`: the reduction of its
  primary that picks the confirmation jobs, and the final reduction of its
  primary and confirmation
- `<name>/lang/smoke` and `<name>/lang/primary`: its language plan's phases,
  run as campaign `<campaign>.<name>.lang`

A candidate's campaign ID, `<campaign>.<name>` or `<campaign>.<name>.lang`,
keys its budget reservations, host tags, and host epochs. It is 1-63 letters,
digits, `.`, `_`, and `-`, starting with a letter or digit, and a campaign
refuses candidates whose campaign IDs would collide, such as `a`'s language
phases and `a.lang`'s baseline phases.

The controller freezes the candidate from Git, never from the working
tree. It creates the immutable ref `refs/benchmarks/<campaign>/<name>`,
generates the row protocols and work units with the candidate's own
generator, and writes the deterministic archive of the candidate commit with
those tables, and its provenance. On restart the controller freezes the candidate again,
accepting the existing ref only at the same commit and
refusing an archive, provenance, or `candidates.tsv` row that differs.

Hosts run the candidate archive's copy of the benchmark tooling while the
controller checks their results with its own, so the candidate's
`tools/re2-benchmark` tree and its memory budget list,
`src/test/resources/io/airlift/regulator/benchmark-memory-budgets.tsv`, must be
the controller's committed ones. Freezing
does not build or test the candidate: the build phase compiles it, every route
runs its semantic verifiers, and CI runs the full suite.

The control host mounts its volume at `/regulator`. The controller holds
`controller.lock` in `/regulator/campaign` and writes its PID and start time
to `controller.txt`. Keep the root intact across restarts.

| File under the root | What to check |
|---|---|
| `campaign-options.json` | Campaign, account, shard selection, language plans, smoke protocol, release version, Spot reserve and phase timeout. A restart must agree. |
| `campaign-settings.json`, `campaign-settings-events.tsv` | Live limits, phase states and versioned changes. |
| `fleet-state.json` | Host reservations, hours and spend. |
| `shared-archives.tsv` | Inputs to copy when adding a region. |
| `grafana-url.txt` | Dashboard address. |
| `<phase>/phase-complete.txt` | Completed measurement or build phase. |
| `<reduction>/output-checksums.tsv` | Completed preliminary or final reduction. |
| `campaign-files.sha256` | Files at controller exit. Required by `finish`. |
| `raw-archive.tsv` | Local record written by `finish` for `fetch`. |

## Run a phase

A phase runs only inside its campaign's controller. Given one phase, the
command plans it: it writes the phase's work items to `work-items.tsv` without
allocating AWS resources, and with `--execute` it refuses and names the
`campaign` command to run instead:

```bash
python3 tools/re2-benchmark/baseline/run-campaign.py \
  smoke <campaign> --candidate <name>=<commit> \
  --campaign-root /durable/path/<campaign>
```

| Baseline phase | Plan |
|---|---|
| `build` | One `engine-build` unit per platform. |
| `smoke` | Replica 1 of every selected unit. Use `--smoke-protocol qualification` to check full durations. |
| `primary` | Replicas 1–3 of every selected unit. Execution needs accepted smoke. |
| `confirmation` | Replica 4 of each `platform`, `shard_id`, `unit_id` in `--confirmation-jobs`. Execution needs accepted primary. |

`--engine-builds`, `--smoke-results` and `--primary-results` name prerequisite
roots for individual phases. `campaign` supplies its own prerequisites and
confirmation list and refuses those overrides. See the
[language guide](../language/README.md#aws-dispatch-and-recovery) for the
language smoke subset and primary exports.

## Shared fleet budget

Start with the [settings example](README.md#shared-fleet-budget).
Supply positive integer host and vCPU limits and positive dollar and hour
limits. Include a `purchase` map, even if empty. A missing platform entry
means `spot-then-on-demand`. Phase validation rejects either On-Demand
policy without an allowance in at least one listed region for that platform.

- `max_hosts` and `max_hosts_per_platform` bound the running phases' hosts in
  all and on each platform.
- `max_usd` and `max_machine_hours` bound the campaign's spending and machine
  hours.
- `regions` gives each launch region's shared transfer bucket and Spot
  `max_vcpus` ceiling (counting other workloads in that region too), and
  `platform_regions` lists each platform's launch regions among them; see
  [launch regions](#launch-regions-and-purchase).
- `purchase` names how each platform buys hosts.
- `hourly_rates` gives each worker type's price ceilings: `spot` is the
  maximum Spot bid, `total` includes storage and other hourly costs, and
  `on_demand_total` is that hourly total for an On-Demand host. They apply in
  every region, so set them for the most expensive launch region, and include
  the R9g `.2xlarge` ceilings when running the language lifecycle suite.

Set `total` strictly above `spot`. Include `on_demand_total` on **every**
rate if any region has `on_demand_max_vcpus`, and omit it otherwise.
For example, a region allowing both markets can have this entry.

```json
{"bucket": "<bucket>", "max_vcpus": 32, "on_demand_max_vcpus": 16}
```

The allowance bounds only the fleet's own On-Demand vCPUs in that region.
Other workloads' On-Demand use and a 32-vCPU safety reserve come out of the
region's On-Demand quota, which admission checks the same way as Spot quota.
On-Demand hosts count against the same host, machine-hour, and spending
ceilings, at their `on_demand_total` rate. Regions without an allowance launch
only Spot, and an On-Demand launch takes the first region of its platform's
list that admits it. Each platform whose purchase is not `spot` needs an
allowance in a region of its list.

### Settings changes

`--settings` seeds version 1 in `campaign-settings.json`. On restart the
root's settings win. Defaults include an empty `phases` map, no `stop` or
`spending_stop`, the [boot window](#boot-window-and-deadlines), and
`authorized` with the initial `max_hosts`, `max_usd` and region names.

Under `campaign-settings.lock` a writer stages the next version, appends
the version, timestamp, actor and change to `campaign-settings-events.tsv`,
then installs the file. On recovery the event decides whether to install or
discard a staged file. An unreadable event log blocks that decision. The
controller keeps the last valid settings on reload failure and logs why.
It changes only phase states, boot window size and the spending stop.

### Reservations and renewals

The frozen `--spot-vcpu-reserve` defaults to 32 per region.

Admission counts each region's quota, Spot reserve, and `max_vcpus` against
that region's instances, requests, and reservations in the same market. Each
reservation records its region and market. Hosts, machine hours, and spending
remain fleet-wide. Preflight refuses a region whose `max_vcpus` exceeds its
Spot quota after the reserve. The worker types remain those in
`platforms.tsv`.

`fleet-state.json` tracks reservations under `fleet-budget.lock`, including
launches invisible to EC2. A launch reserves the following time.

| Component | Allowance |
|---|---|
| Boot | 20 minutes |
| First lease | Timeout of the pool's longest queued item |
| Idle stop, uploads, teardown | 10, 15 and 15 minutes respectively |

Sum the estimated times of the lease's unfinished groups and round up to
whole seconds. The timeout is twice the larger of that sum and 15 minutes.
Before issuing more work the controller must cover all outstanding
leases in sequence from now or the end of boot, whichever is later, plus
idle time, uploads and teardown. If refused, an otherwise idle worker gets a
stop lease. Completed hours plus reservations must fit `max_machine_hours`
and their cost must fit `max_usd`. An overdue reservation counts through
the present until verified cleanup settles actual hours. A crash releases
nothing.

Within 35 minutes of a stop the controller can renew a progressing lease.
It budgets the unfinished groups from now, subsequent leases and the same
allowances. Renewal stops after three lease timeouts from observed start
or adoption. The last extension may run beyond that cutoff. See the
[scheduler loop](../baseline/CAMPAIGN_CONTROL.md#the-scheduler-loop) for
progress, stall detection and which lease can renew.

The controller publishes each later stop time to the host's stop-by object
in S3: a renewal's, the one a later lease raises it to, and after adoption,
the recovered reservation's. The host enforces the latest time it has
**read**, even during a measurement or upload.
A lease lost at that time costs an attempt. For a missing renewal check
the following.

- No recent progress, the renewal cutoff, a failed heartbeat read or a
  race between an idle claim and a stop lease.
- A refused extension, spending stop, fault pause or stopped controller.
- Failure to list uploads, publish the stop time or read it on the worker.

### Boot window and deadlines

The boot window caps the number of hosts launched but not yet reporting.
A bad image, region or user-data change therefore costs at most
one window of hosts before it shows. The window starts at the settings'
`boot_window` `initial`, 10 unless the seed names another. Its wave is the
hosts admitted since it last changed; once as many of them as it holds report
within 5 minutes of launch, it doubles, up to its `max`, 50 by default, and
once any is late, or ends before it reported for a reason other than a Spot
reclaim, it halves, down to 5. Each resize is the controller's settings change
of its `size`, so the events record the window's history. A launch it refuses
waits with reason `boot window`. Each loop, a phase's pools in turn first take
up to an even part of the room the window has left, and the pools that need
more then share the rest. A launch that booted nothing, as one AWS refused, is
settled in the loop that launched it, so it holds none of the window from the
phases that launch after it.

Multicore workers, the Spot reserve, unrelated Spot use, and spending
reservations can keep the fleet below `max_hosts`. A phase's derived timeout
uses the settings' host, per-platform, and vCPU limits when it first starts,
plus one retry wave and a capacity allowance; the vCPU limit is the sum of the
launch regions' `max_vcpus`. Every worker type, including each unit pool's
host, must fit the largest `max_vcpus` among the regions of its platform's
list. An explicit `--phase-timeout-seconds` is frozen on first execution and
cannot change on resume. A phase's launch deadline is its timeout, derived or
explicit, past its first start, moved out by each pause.

The five-minute boot target controls the launch rate. The separate
20-minute [boot deadline](#unit-dispatch) determines when to abandon a host.
For share allocation and draining see the
[scheduler loop](../baseline/CAMPAIGN_CONTROL.md#the-scheduler-loop).

## Launch regions and purchase

Each platform has its own ordered list of launch regions and its own purchase
policy, both in the [campaign settings](#shared-fleet-budget); benchmarks do
not depend on the region.

- `platform_regions` names each platform's regions, in the order its ties go,
  from the settings' `regions`. The controller refuses a platform without a
  list.
- `purchase` names how each platform buys hosts. The default,
  `spot-then-on-demand`, buys Spot and turns to On-Demand for interrupted and
  oversized items, the phase tail, and a Spot shortage outlasting its bounded
  wait. `spot` buys only Spot and never falls back. `on-demand` buys only
  On-Demand.

Neither is frozen. The controller reads both every loop. Each phase checks its
platforms' regions when it starts. A running phase checks them again every day,
and whenever the settings' regions or a platform's list of them change, as
[`add-region`](#steer-a-campaign) does, so a campaign whose Spot capacity ran
dry moves to other regions without a restart. A phase launches in a region
only once its check there passed: the bucket's tag and region, the AMI, the
worker type's offerings, the quota, and every archive its hosts read. A check
that fails is logged. It still puts the archives again in each region the
phase launches in, one region at a time, so one region's failure leaves the
others' archives fresh. The phase keeps launching where it did, and the check
runs again at the next change or the next day. Every result records its host's
region and market.

For each Spot launch, the controller asks AWS for the Spot placement score of
the worker type in every region of its platform's list that offers it, for the
campaign's concurrency but at most 50 instances, since AWS refused larger
queries. It caches the answer for five minutes and launches in the best-scored
region with headroom in the shared budget. Equal scores keep the list's order.
When scores are unavailable, the first region of the list with headroom
launches and the session records no score. On-Demand launches take the first
region of the list with headroom. The budget's headroom counts the region's
quota, read again once five minutes old and whenever a phase's regions are
checked, and its instances and Spot requests, described at most once per
dispatch loop. A list of one region asks for no score.
Within the chosen region, each worker starts in a zone its identity picks among
those that offer the worker type, and a launch that finds a zone without
capacity moves on to the region's next zone. The controller cleans up each
worker in its own region, and its unit receipts record the region and the
market the host read from instance metadata.

A worker type's Spot shortage starts when one of its Spot launches finds no
capacity in a region. It ends when one of its Spot workers starts. A
`spot-then-on-demand` pool keeps buying Spot for 15 minutes of shortage, one
region cool-down, so every region of its list is tried again; after that, while
every region cools, its new workers launch On-Demand in the list's order. A `spot` pool waits for Spot however long the shortage lasts.
A restarted controller forgets the shortage.

Check current regional quotas and placement before launch. Each region needs
an entry in `regions` and an AMI for each platform that lists it.

`platforms.tsv` pins each AMI by its ID in `us-west-2`. Preflight resolves that
image's name and requires each launch region's AMI in `platform-regions.tsv`
to have that exact name, Amazon's owner ID, and the platform's architecture.
Hosts record the name. The controller refuses a platform's region with
no row in the table. Amazon deprecates its images after about three months;
deprecated images still launch by ID but are hidden from name searches. To add
a region, find the pinned image's copy there:

```bash
aws ec2 describe-images --region <region> --owners 137112412989 --include-deprecated \
  --filters "Name=name,Values=$(aws ec2 describe-images --region us-west-2 \
  --image-ids <pinned-ami-id> --query 'Images[0].Name' --output text)" \
  --query 'Images[0].ImageId' --output text
```

Hosts read campaign inputs from a shared bucket in their launch region. Name
each launch region's bucket as its `bucket` in the settings' `regions`.
Each shared bucket must carry the `Project=regulator-benchmark` tag, and
preflight checks the tag and the bucket's region. A bucket holds two trees:

- `shared/` holds the content-addressed archives described below, which
  every campaign reuses by key. The `ExpireSharedArchives` rule in
  `bucket-lifecycle.json` expires an object seven days after its upload. A
  phase's region check, which a running phase repeats every day, uploads an
  archive again once it is five days old, and so does `add-region` for the
  region it adds, so an archive outlives any phase that uses it. A check that
  fails still uploads the archives to each region the phase launches in, one
  region at a time, so one region's failure leaves the others' fresh.
- `campaigns/<campaign>/<session>/` holds each worker's leases and results.
  Cleanup removes the session's prefix, and the `ExpireCampaignSessions` rule
  expires what a lost controller leaves one day after it was written.

Both rules also abort incomplete multipart uploads after one day. The
[archive bucket](ACCOUNT_SETUP.md#private-archive-bucket) has a separate policy.

## Steer a campaign

`control` changes a running campaign's settings, which its controller applies
on its next loop. `--campaign <campaign>` is required, and refused unless the
root's controller recorded that campaign in `campaign-options.json` as it
started, so a command meant for one campaign never steers another's root.
Use `--actor dain` for the operator or `--actor monitor` for the monitor.
Every settings event records the chosen actor.

```bash
python3 tools/re2-benchmark/baseline/run-campaign.py control /durable/path/<campaign> --campaign <campaign> \
  --actor dain set-limit max-hosts 300
```

- `add-region <region> --max-vcpus N [--on-demand-max-vcpus N]
  [--platforms <platform>...]` creates the region's shared bucket,
  `regulator-benchmark-<account-id>-<region>`, unless it has one, as
  [account setup](ACCOUNT_SETUP.md#regional-transfer-buckets) does, puts every archive the
  campaign has shared, which `shared-archives.tsv` in the campaign root
  records, in it, each verified by its SHA-256, and then adds the region,
  listed for the platforms named, or for every platform. The running phases
  launch there once their [check](#launch-regions-and-purchase) passes.
  Before creating anything it refuses a platform with no image in the region
  in `platform-regions.tsv` (so the every-platform default fails if any lacks
  one), and a vCPU limit the region's quota cannot hold after its reserve.
- `set-limit max-hosts|max-hosts-per-platform|max-usd|max-machine-hours N`
  and `set-limit region <region> max-vcpus N` change a limit, which must be
  positive and below 2^63 so its gauge exports. A raised region limit is
  refused when the region's Standard quota cannot hold it after its reserve,
  the check each phase's setup makes.
- `set-purchase <platform> spot|spot-then-on-demand|on-demand` changes how a
  platform buys hosts.
- `set-share <phase> N|auto` pins a phase, named by its key in the settings'
  `phases` such as `after/lang/primary`, to N hosts, which it takes before the
  phases sharing by work left; above its pin it gives up hosts as the [scheduler](../baseline/CAMPAIGN_CONTROL.md#the-scheduler-loop) describes,
  whether or not another phase waits. `auto` returns it to its share by work
  left.
- `pause <phase> [--reason TEXT]` leases and launches nothing for a running or
  draining phase: its running leases, and the leases its workers already hold,
  finish, and its workers stop at their idle stop. `drain <phase>` launches
  nothing for it, while its live workers take its queued work until they stop.
  `resume <phase>` runs a paused or draining phase again; a phase paused for a
  fault is set up again once the completions its paused dispatch was gathering
  are gathered. The settings record who paused or drained a phase as its `by`,
  a pause's `reason`, and the seconds its ended pauses lasted as its
  `paused_seconds`. A restart keeps a phase paused or draining. A pause spends
  none of the phase's deadline, even one made and resumed while no controller
  ran; time with no controller and no pause spends it.
- `clear-spending-stop` admits launches and lease extensions again after a
  [spending stop](#recovering-uploads-during-cleanup).
- `stop [--reason TEXT]` stop-leases every worker, each behind the leases it
  holds, waits for every worker's cleanup to be proven, and ends the
  controller with status 0; the phases keep their queued work. A restart of a
  stopped campaign that has not ended only stops the hosts an earlier
  controller left.
- `reopen` lets an ended campaign's controller start again: it clears any stop
  and records its event whether or not there was one, and then, under the
  settings lock the controller writes the list under, deletes
  `campaign-files.sha256`, so `finish` refuses until the next controller
  writes the list again as it ends, and a second reopen is refused, since the
  campaign has not ended. One interrupted before it deletes the list is run
  again. Start the controller again with
  `sudo systemctl restart regulator-campaign@<campaign>` on the host.
- `authorize max-hosts N`, `authorize max-usd N`, and
  `authorize regions <region>...` set the `authorized` envelope. Only the
  operator can change this envelope or `hourly_rates`. Use
  `--actor dain` for both.

The monitor runs only `set-limit`, `add-region` and `resume`; with
`--actor monitor`, `control` refuses every other command. The monitor resumes
only a phase the controller paused for a fault, never one the operator paused or
drained. It raises `max_hosts`, `max_hosts_per_platform`, and `max_usd` only
within `authorized`, and a region's vCPUs only in its regions, where admission
still holds the fleet within the region's quota after its reserve. It never
raises `max_machine_hours`, which the envelope does not name. Any actor may
lower a limit.

### Faults

A setup, recovery or dispatch exception pauses that phase. Inspect its
`reason` and `by`. The fault sweep tracks boots, continues terminations,
tries cleanup again and releases reservations for launches that never
happened. It grants no renewals. Check the journal for `sweep failed`.
Resume after addressing the cause. A broken ledger can prevent even `stop`
from finishing until a resume recovers the reserved hosts.

A reduction exception fails the step. See
[failure scoping](../baseline/CAMPAIGN_CONTROL.md#failure-scoping) for the
effect on other phases.

## Status

See a campaign's progress, or one phase's, without disturbing it:

```bash
python3 tools/re2-benchmark/baseline/run-campaign.py status /durable/path/<campaign>
```

`status` reads ledgers. Give a phase root to restrict it to one phase.
Use [Grafana](README.md#watch-progress) for live leases and groups.

| Field | Source and interpretation |
|---|---|
| Controller, stops, phase states | `controller.txt` and the settings show the process, actor and reason. |
| Units | `work-items.tsv` and `accepted-units.tsv` count the planned and accepted groups. Queued units exclude unresolved work and unsettled leases. |
| Unresolved | While running, read `unit-attempts.tsv` and `semantic-rejections.tsv` for terminal failures. At exit check `unresolved-units.tsv`. |
| Hosts | Fleet reservations, including hosts awaiting cleanup. A host is unreported until the controller sees a start. |
| Spend | Completed host costs plus live hours to date. Reserved cost covers future time. |
| Lost | Lost leases by cause, including stalls and stop times. A host can stop without losing a lease. |
| Finish | Latest projected pool finish at current live capacity. Work remaining excludes unresolved units. Each pool corrects estimates with measured versus estimated seconds of accepted groups. |
| Medians | Startup and upload records in `job-attempts.tsv` and `unit-uploads.tsv`. |

### Results

With `--results`, the command reads each primary phase's accepted groups so
far instead, or the given phase's, from the phase's retained group
directories, and reports every row's Regulator time divided by its
comparator's, so a ratio above 1 means Regulator is slower. Those directories
are raw units, which a root `finish` pulled holds only after `fetch`:

```bash
python3 tools/re2-benchmark/baseline/run-campaign.py status /durable/path/<campaign> --results
```

```text
candidate after lang primary: rows 1180, slower 41, 1.0 wins lost 3, unresolved 1
   ratio  n  host ratios                    1.0  platform row  flags
       -  -                                   -  r8i      5f3a9c0e...d41b replica 2  unresolved: semantic failure: status 44
   1.200  2  r1=1.180 r2=1.220            0.082  r9g      java/native/language-bulk/grep/every-line/execute  slower, 1.0 win now a loss
```

The unit ID, a 64-digit hex digest, is shortened here. In table order, the
columns are the row's ratio; `n`, how many replicas' hosts have landed the
row, timed or not; the ratio on each replica's host; the row's 1.0 ratio; and
the platform, row, and flags. Baseline rows are each comparison's same-host
ratios, as the baseline reduction pairs them, and the row's ratio is their
median; language rows are reduced per language, memory mode, suite, case, and
operation, as the report reduces them, and the row's ratio is the average
Regulator host time divided by the average comparator host time, the report's
mean estimator. The 1.0 ratio is each baseline comparison's median over its
primary hosts in `docs/benchmarks/results-1.0/baseline-tables.tar.gz`, or each
language row's published ratio in the 1.0 report.

Flags mark a row slower past the baseline reduction's material limit, a 1.0
win, faster past that limit, that is now slower, a precision rejection, a row
whose hosts cannot be reduced, a row this checkout's `rows.tsv` does not list,
and a row the comparison does not time, `not-compatible` or `did-not-finish`,
with its reason. Units the phase left unresolved come first, each with its
reason: a semantic verification failure, even where another attempt was
accepted, or attempts spent, or a rejection; once the phase ends, also the
phase's launch limit or no worker left to take it, and every other unit not
accepted, as `not accepted`. A failed lease whose retry was accepted is not listed. While
the phase runs they come from its ledgers, and once it ends from
`unresolved-units.tsv`, as the unresolved count does. A row counting the
accepted groups whose retained directories are missing also comes first. Rows
that cannot be reduced or are not listed come next, then rows by ratio, slowest
first, and rows the comparison does not time last. A phase whose results
cannot be read reports why, and the other phases still report. Add `--tsv` for
one tab-separated table with the columns `candidate`, `phase`, `platform`,
`row`, `ratio`, `replicas`, `host_ratios`, `ratio_1_0`, and `flags`.

## Control host

The On-Demand `m7i.large` in `us-west-2` mounts a separate 200 GiB gp3
volume at `/regulator`. Launch uploads inputs under
`campaigns/<campaign>/control-host/` in the Oregon transfer bucket.
The [network parameter](ACCOUNT_SETUP.md#network-parameter) identifies
the private subnets and shared Grafana target group.

Launch and replacement refuse a live target from another or unknown
campaign. Both check again after registration and request termination on a
conflict or registration error. Simultaneous launches may both back out.
Replacement and teardown also remove stale registered targets.

[User data](control-host/user-data.sh) runs once per instance. If first
boot fails, replacement retries incomplete input installation and checkout.
Reboot alone cannot rerun user data. The systemd service
`regulator-campaign@<campaign>` runs the controller with `--controller`
and local paths. It retries crashes up to five starts in ten minutes.
Systemd leaves an ended campaign stopped, including one with failed phases.
It also skips restart when the controller refuses to start (exit 3).
SIGTERM leaves the leases and reservations for adoption without writing
an end manifest.

Grafana persists on the volume. SSM SecureStrings under
`/regulator-benchmark/campaigns/<campaign>/` hold `grafana-admin-password`
and `grafana-monitor-token`. The latter has Viewer access. See
[telemetry](../baseline/CAMPAIGN_CONTROL.md#telemetry-one-health-path)
for the local OTLP collector and [monitor checks](control-host/MONITOR.md)
for panel thresholds.

### Access and replacement

Follow the [connection steps](README.md#control-host) after launch or
replacement. `control-host known-host` takes a lock and replaces the
address's entries in `~/.ssh/regulator-control-hosts` with keys verified
against console fingerprints. It refuses when none match. Use the matching
private key alone and disable other sources of host keys.

`control-host replace` terminates the old instance and reuses the volume
in its original zone. If attachment fails, it requests termination of the
new host. Check both errors if termination was unconfirmed. Retrying
replacement terminates the remaining host.

### Finish and fetch

A controller that ends, whether every phase completed, some failed, or the
campaign was stopped, lists every file of the campaign root with its SHA-256
in `campaign-files.sha256`; one that SIGTERM stopped lists nothing. A
controller refuses to start on a root that has the list, so a reboot or a
replaced host never runs an ended campaign again, and `control` refuses every
command but reopen on it, so the root stays as listed; `control ... --actor
dain reopen` deletes the list and clears any stop, and the unit's next start
runs the campaign again. `finish` keeps the raw root of an ended campaign in S3
and brings only its summaries to the workstation. Over ssh on port 443 it has the host
run `run-campaign.py archive-root <campaign>`, which checks the root against the
controller's list before writing a new archive, refusing one that differs, and
streams the root through `tar` and `zstd` into the archive bucket from inside
the region as `campaigns/<campaign>/root-<manifest SHA-256>.tar.zst`, with the
manifest beside it as `root-<manifest SHA-256>.sha256`; only `finish` runs it.
Neither object is ever overwritten: a `finish` run again reuses the archive, and
a reopened campaign that ends again gets a new manifest and so a new key.
`finish` refuses the bucket while an enabled lifecycle rule would expire this
archive or move it out of Glacier Instant Retrieval, confirms the archive's
metadata and storage class, and then pulls with rsync, into the results
directory, by default `benchmark-results/pre-review-baseline/<campaign>`, every
file but the raw trees: `jdks/`, each candidate's `candidate/regulator.tar.gz`,
and each phase's `units/`, `unit-results/`, `jobs/` and `language-plans/`. It
checks every pulled file, and that every summary the list names is there,
against that list, and records the archive's bucket, key, SHA-256, size and
manifest SHA-256 in the local root's `raw-archive.tsv`. A first `finish` writes
the list before it pulls, so it may run again if it fails; a later `finish`
replaces the local list and record only once the summaries match the list the
host still holds, so one that fails, as one during a reopen does, keeps the
earlier `finish`'s.

For a campaign launched before `archive-root` was available, finish with
the tooling that launched it. `finish` records the host's keys just as
`control-host known-host` does and trusts no others. It replaces only a
local root pulled by an earlier `finish` and terminates nothing. As with
`-i` in the [connection steps](README.md#control-host), `--ssh-identity`
selects the only private key ssh offers.

```bash
python3 tools/re2-benchmark/baseline/run-campaign.py finish <campaign> --ssh-identity ~/.ssh/id_ed25519
```

`fetch` restores the raw root into a root `finish` pulled, from the archive
its `raw-archive.tsv` names: it checks the download's SHA-256, unpacks only
directories, regular files and hard links that land inside the root, refuses
an archive whose list differs from the one `finish` recorded, and checks the
whole root against that list. Running it again is safe, and a later `finish`
leaves the restored files in place. `status --results` and reducing a phase
again read the raw units, so run it first:

```bash
python3 tools/re2-benchmark/baseline/run-campaign.py fetch <campaign>
```

### Teardown

`teardown <campaign> --confirm` tags the volume, terminates and deregisters
the control hosts, waits for draining, takes one snapshot and removes the
volume and Grafana parameters. A retry uses tags to continue. The shared
network and archive remain. **Teardown does not require an archive.** Check
`finish` before running it.

The teardown tag prevents replacement. A replacement already attaching
the volume can still write during or after a snapshot. Never overlap the
two operations. See [finish and teardown](../baseline/CAMPAIGN_CONTROL.md#finish-and-teardown).

## Engine builds

The `build` phase builds, once per platform, the candidate's classes, the
pinned Trino harness, and the native comparison runners from the candidate's
sources: native RE2 (`language_benchmark`) and the Rust `regex` crate
(`language_rust_benchmark`), their bulk runners for language units, and their
uap-core runners for the application shards (`language_uap_benchmark` and
`language_rust_uap_benchmark`), with generic tuning, each beside its build
receipt. It freezes them in
`classes.tar.zst`, `trino.tar.zst`, and `native.tar.zst` under a manifest,
`engine-build.json`. Each archive is a deterministic tar compressed with zstd
at level 9 on every core; decompression speed does not depend on the level,
and the contents are mostly jars and binaries that compress little further.
The manifest lists each archive's SHA-256 and its inputs: the candidate, the
Trino commit, and the build scripts. A builder fetches the pinned Trino commit
itself, so no host receives a Trino checkout.
The build checks only the harness's identity and provenance; the semantic
verifiers run in every measuring route, where a failure is final rather than
retried.

The classes archive holds `regulator-classes/` with the candidate's `classes/`
and `test-classes/`, its test-scope dependency jars in `lib/`, and
`classpath.txt`, their classpath relative to `regulator-classes/`. Its `lib/`
also holds `junit-platform-console-standalone.jar`, the JUnit console launcher
of the project's JUnit Platform version, which runs a route's semantic tests;
it is not on the classpath. The harness's classpath names the installed
candidate classes and jars rather than the builder's Maven output, so measuring
hosts neither run Maven nor fill a Maven repository.

The build phase's unit, `engine-build`, runs replica 1 on every platform and is
estimated at 900 seconds, so it fits a Spot lease. Its workers install no
prebuilt engines: they install the pinned Cargo and Rust packages and build
their own. The unit is retried and accepted as any work unit is, into the build
root's `accepted-units.tsv`. Its receipt's observed digest is the manifest's
SHA-256, and its protocol and manifest digests cover the build scripts, so the
phase is accepted only when every platform's build came from the checkout's
scripts and one candidate.

Smoke, primary, and confirmation execution require an accepted build root for
every platform: the candidate's build phase, or the root `--engine-builds` names
instead. One build root serves any measuring campaign, baseline or language,
whatever its campaign ID and heap: the root is revalidated under the campaign ID
in its own `campaign-state.tsv`, which must name a build phase, its cleanup must
be verified and it must have no semantic rejection. Against the measuring
checkout, its builds must be of the same candidate and archive, made by the same
build scripts from the pinned Trino commit, on each platform's pinned
architecture and instance type. Each platform's manifest SHA-256 is frozen in
`execution-policy.json`, and primary and confirmation refuse a prerequisite that
used different builds. Baseline and language unit workers run the candidate
classes and native runners of their platform's engine build.

A host installs each archive in one streaming pass: the S3 download feeds
both a SHA-256 digest of the whole archive and `zstd -d`, whose tar stream is
extracted into a staging directory inside the destination. The extraction
refuses absolute, parent-relative, and duplicate entries, and any entry other
than a regular file or directory. Only once the stream ends with the archive's
pinned SHA-256 does the host move the staged tree into place; a mismatch
removes the staging directory and fails the session. A failed download or
extraction is tried again, three attempts in all, and a complete stream that
fails its pin is not.

A host installs only the archives its pool's units run: a baseline unit worker
installs the classes, Trino, and native archives, since its specialized-pattern
shards run native comparators, a language unit worker the classes and native
archives, and a build phase's worker none, since it builds its own. The
candidate classes land in `regulator-classes/`, the harness in `pinned-trino/`,
and the runners in `language-native/` under the shared work directory, and
`engine-build/<archive>.sha256` marks each installed archive. `engine-build.txt`
records the manifest and installed archives beside the host evidence and in
each route.

### Shared inputs

Before it launches any host, the controller puts each archive once in every
region that may launch a host installing it, under
`shared/engine-builds/<sha256>.tar.zst`, and skips an object with that key
whose metadata records the archive's SHA-256 and which is under five days old.
It reads the archives from the build root's retained attempts, which keep them
for that and for the revalidation that rehashes them.
The frozen candidate archive, which every host unpacks first,
travels the same way under `shared/candidates/<sha256>.tar.gz`. A
language plan's bundle, which a language unit worker
installs, travels the same way under
`shared/language-plans/<sha256>.tar.zst`; a worker's user data names
the bundles of its own pool's shards. The candidate provenance their units
measure travels under `shared/candidates/<sha256>.tsv`. The platform's
pinned JDK travels the
same way under `shared/jdks/<sha256>.tar.gz`: the controller downloads
it once per campaign from its pinned URL into the campaign root's `jdks/`,
checks it against the pinned SHA-256, and puts it in each region, so hosts never
fetch it from its publisher.
Each upload is the SDK's managed transfer, in parallel parts once the archive
is large, each part checked by S3 against its own SHA-256; a multipart
object's checksum is not the whole archive's, so the upload keeps the
archive's SHA-256 in the object's `sha256` metadata, and hosts check the
whole archive against its pin after download. A failed upload, such as one
whose part waited 60 seconds for a read, is tried again, three attempts in all.
When all three fail, a starting phase pauses, a running phase's region check
fails as above, and `add-region` fails without adding the region. The
[worker profile](#worker-profile) may read those archive keys, in addition to
each worker's own input prefix. These archives are campaign inputs rather than
worker resources, so worker cleanup leaves them in place for the lifecycle rule
to expire.

## Launching a worker

The controller launches each [unit worker](#unit-workers) itself. It names the
worker's host session `<campaign>-e<host epoch>-<UTC second>`, such as
`baseline.a-e12-20261024T120000Z`, records the session and its prefix in the
worker's `starting` row of `job-attempts.tsv`, and then calls `RunInstances`
in the worker's region with:

- the platform's AMI, the worker type, and a 40 GiB encrypted gp3 root;
- a public subnet of the region's default VPC and its default security group;
- the [worker profile](#worker-profile), IMDSv2 required, and
  `InstanceInitiatedShutdownBehavior=terminate`, so a host that powers off
  terminates;
- Spot as a one-time request whose maximum price is the settings' Spot hourly
  rate, or On-Demand;
- tags naming the campaign, phase, platform, replica, host epoch, and session;
- a client token derived from the session and zone;
- user data that exports the worker's settings, its prefixes, archives, stop
  time, and pinned identities, after the first line of
  `worker-user-data.sh`.

A launch AWS refuses for capacity, or for a subnet with no free address, moves
on to the region's next zone. A refused Spot launch, for capacity, quota, or
price, is `retryable-spot`; an On-Demand one, for capacity or quota, is
`retryable-capacity`; either has detail `launch-capacity:<code>`. Any other
client error but a throttle, such as `UnauthorizedOperation` or
`InvalidAMIID.NotFound`, is a request AWS will never grant: it is not sent
again, and in either market fails as `retryable-infrastructure`. While its pool
has a region it has not cooled in the market, the refusal is that region's,
with detail `launch-region-refused:<code>: <message>`: it cools the region, as
below, and spends none of the slot's replacements. Otherwise its detail is
`launch-infrastructure:<code>: <message>`, so the slot's replacements run out.
A request whose answer never comes, or that AWS throttles or answers with a
server error, is sent again with the same client token, so AWS launches at most
one instance, and the controller then finds the instance by its session's tag.
A refusal for capacity, quota, or price counts whichever request it answers,
since AWS answers a request repeating the token of a launch that succeeded with
its instance; EC2 sends capacity refusals as server errors, which botocore
retries. Any other refusal counts only when it answers the launch's first
request, before any retry, botocore's own included; after one, the request sent
before it may have launched the instance, so the controller looks for it by its
tag too.

`worker-user-data.sh` starts the host's stop-time watcher and startup
timeline, waits for the profile's credentials, downloads and checks the frozen
candidate, and runs `run-host.sh`. On exit it uploads the host evidence to
`<result_prefix>/host.tar.gz` and powers off.

`run-host.sh` runs on the instance. It verifies the AMI, JDK, package,
candidate, comparator, and manifest identities, and runs `run-unit-worker.sh`.
Every host installs the pinned glibc, GNU `time`, and zstd packages. Only a
worker without prebuilt engines, which builds them, installs the build
toolchain: the pinned compiler, CMake, Cargo, and Rust packages with git, make,
and ninja, because it builds the native runners, the pinned `regex` crate, and
the Trino harness. A measuring host records those packages as `not-installed`.

### Worker profile

Every worker runs under one permanent instance profile,
`regulator-benchmark-worker`, whose role may read any campaign's inputs and
shared archives, and write its results and lease claims, in the
`regulator-benchmark-<account-id>-*` buckets; [worker-policy.json](worker-policy.json) is its
policy template. Preflight checks that the profile exists, with one IAM read, and the
controller never writes IAM. The [account setup](ACCOUNT_SETUP.md) creates it.

## Unit workers

A unit worker is a host that measures the work units its controller leases to
it, one at a time. Its planned span is the worker lifetime,
`UNIT_WORKER_LIFETIME_SECONDS` (default 21600), plus 4500 seconds for host setup
and final uploads, plus the time its last unit may take: 900, or the pool's
longest estimated unit when that is longer. Its user data names
`HOST_STOP_BY`, the epoch second its
[fleet reservation](#shared-fleet-budget) covers the host until, and passes
`UNIT_WORKER_IDLE_SECONDS` (default 600) to the worker. The user data keeps the
host's stop time in `/var/tmp/re2-stop-by` and starts its stop-time watcher
before anything else, which logs `Host reached its stop time; shutting down` and
powers the host off once that time passes, whether it is installing, measuring,
or uploading. Only a work lease or a stop time the controller published moves
the stop time, and only later.
The host bootstraps with packages, the JDK, its pool's prebuilt engine archives
unless it is a build phase's worker, and the environment record. A language unit
worker also installs the plan bundle of each of its pool's shards under
`target/language-plans/<shard>`. The engine archives, plan bundles, and JDK
install in the same [streaming pass](#engine-builds), the JDK through gzip. The
candidate archive does not: the host downloads it, checks its SHA-256, and only
then extracts it. The host writes `startup-timeline.tsv` beside its evidence:
one row per startup step, with columns `step`, `started`, and `finished` in
epoch seconds. Its steps are `boot`, from the kernel's boot to the start of user
data, then `credentials`, `candidate`, `packages`, each archive by name,
`environment`, and `worker`, which ends when the worker begins its first unit.
The controller reports the time from boot to that first unit as
`boot_to_first_unit_seconds=` in the detail of the attempt's `job-attempts.tsv`
row. The host runs `run-unit-worker.sh`, which runs `../baseline/run-unit.sh`
for each measured group of each lease. The worker's `starting` row records its
host session (`session`) and its prefix (`prefix`); its input prefix is
`<prefix>/input` and its result prefix `<prefix>/results`, and every key below
is under one of those.

| Key | Writer | Holds |
|---|---|---|
| `<input_prefix>/leases/<seq>.json` | controller | the host's lease `seq`, numbered from 1 |
| `<input_prefix>/stop-by.json` | controller | the latest stop time the controller published for the host |
| `<result_prefix>/heartbeat/<seq>.json` | host | its state as lease `seq` starts, while a group's output grows, as each of its groups completes, or as the host stops while it holds or awaits it |
| `<result_prefix>/units/<seq>/groups/<g>/result.tar.gz` | host | the directory of group `g` of lease `seq` |
| `<result_prefix>/units/<seq>/groups/<g>/completion.json` | host | the group's completion marker, written after its result |
| `<result_prefix>/events/<seq>-interrupted.tar.gz` | host | an interruption record and the running group's log |
| `<result_prefix>/host.tar.gz` | host user data | the host evidence, once the worker exits |

Every upload of `run-unit-worker.sh` is one PUT with its SHA-256 checksum and,
but for a heartbeat, which replaces its lease's last one, `If-None-Match: *`,
so no other key is overwritten. Each request
gives up after 5 seconds connecting or 30 reading, and a failed upload is
retried every 5 seconds while the worker keeps watching for an interruption
notice. An attempt starts only if its worst case of 35 seconds still ends within
`UNIT_WORKER_UPLOAD_SECONDS` (90) of the upload's start, so the whole upload
stays within that budget. A group result's attempts and budget grow by a second
per 4 MiB, such as an engine build's archives, and its budget to at least two
whole attempts; an interruption bundle uploaded meanwhile keeps its own
35-second attempts. Since a request whose connection stays alive can
outlive the CLI's timeouts, every S3 call of the worker, heartbeats and lease
reads too, runs under coreutils `timeout`, which ends it after 35 seconds, or
a group result's stretched attempt time; a call within an upload's budget also
ends when that budget does. The interruption bundle and
the final heartbeat after it share one budget. The user data's upload of the
host evidence, once the worker exits, is a plain `aws s3 cp` outside these
rules. The worker profile allows `s3:ListBucket` only below an input prefix's
`leases/`, so the worker tells a lease not yet written from one it cannot read.

### Leases and heartbeats

A lease is a JSON object:

```json
{"schema_version": 2, "campaign_id": "primary-20261024", "phase": "primary",
 "platform": "r8i", "host_session": "primary-20261024-e12-20261024T120000Z", "sequence": 3,
 "unit_id": "<64 hex digits>", "replica_id": 2, "groups": ["2", "1"],
 "protocol": "qualification", "stop_by": 1793102400}
```

A measuring phase's `unit_id` is 64 hex digits; the build phase's one unit is
`engine-build`, at replica 1. `groups` lists the unit's
[measured groups](../baseline/SHARD_DISPATCH.md#work-units) the lease runs, in
order: those of the replica not yet accepted, in the replica's run order. A
stop lease replaces `phase`, `unit_id`, `replica_id`, `groups`, `protocol`, and
`stop_by` with `"stop": true`. Before an idle stop the host claims its next
lease as its own, a stop lease that adds `"by": "worker"`, with the same
conditional write, so either the claim or the controller's lease lands; when
the controller's landed first, the host reads and runs it. `stop_by` is the host's shutdown time, in epoch
seconds, that the controller's fleet reservation covers once the host holds
this lease; the worker moves the host's stop time to it when that is later.
The host reads lease `seq` only after lease `seq - 1` is done, so the
controller may write one lease ahead. The host requires schema version 2 and
its own sequence, host session, campaign, and platform, and a work lease's
unit ID, replica 1 to 4, phase, distinct group IDs, protocol, and stop time;
any other lease stops it. Each lease read is kept in the host evidence under
`leases/`.

A heartbeat is `{"schema_version": 1, "host_session", "instance_id",
"sequence", "state", "unit_id", "replica_id", "timestamp", "stop_reason"}`,
written as a lease starts, while a group runs, as each of its groups
completes, and as the worker stops or is interrupted. Every
`UNIT_WORKER_PROGRESS_SECONDS` (default 300) a running group's output is
measured, the bytes of every file under its directory, its `worker-unit.log`
and its measurements' own outputs alike, and the group heartbeats if that has
grown since its last heartbeat and it is still running. So a group that keeps
writing output, such as one a loaded host slows to several times its estimate,
is not judged stalled, and a group that falls silent is judged stalled from
its lease's latest progress, as [unit dispatch](#unit-dispatch) describes. As
often while the group runs, and once more after its completion marker lands
and its heartbeat is attempted, the worker reads its stop-by object,
`{"schema_version": 1, "campaign_id", "host_session", "stop_by"}`, which holds
the latest stop time the controller published for the host, and moves the
host's stop time to `stop_by` when that is later. Before the first publication
there is no object; that read, a failed one, and one that names another host
or campaign leave the stop time as it is. A measuring host makes no other S3
calls during a group. `state` is `running`, `stopped`, or `interrupted`; the
unit, replica, and stop reason are `null` when they do not apply.

The host runs each group of a lease into its own directory and uploads the
group's `result.tar.gz`, then its completion marker, before it starts the next
group, so a reclaimed instance loses only the group it was running. A
completion marker is `{"schema_version": 2, "host_session", "sequence",
"campaign_id", "phase", "platform", "unit_id", "replica_id", "group_id",
"unit_attempt_id", "exit_status", "unit_status", "result_sha256",
"result_bytes", "pack_seconds", "upload_seconds", "upload_attempts",
"started_at", "finished_at"}`. `unit_attempt_id` is `<host_session>/<seq>`,
`unit_status` is `complete` or `failed`, and `result_sha256` and
`result_bytes` are the digest and size of `result.tar.gz`. `pack_seconds` and
`upload_seconds` are the wall time, to the millisecond, the host spent packing
the result and uploading it, and `upload_attempts` the PUT attempts its upload
took. A failed group, including one whose representative failed with status 42,
is still uploaded and marked, and it ends the lease: the host runs none of the
lease's later groups and takes its next lease. A lease is done once its last
group's marker lands, or a marker reports a failure. A `result.tar.gz` without
its completion marker is not a finished group.

### Interruptions and exits

The worker polls the instance metadata service (IMDSv2) every 5 seconds and
after each of its S3 calls, so a stalled S3 call delays a notice by at most that
one call, and a stop with a notice already arrived, or arriving during its final
heartbeat, is an interruption. A Spot instance-action notice stops leasing and
kills the running group's process group. The host uploads
`events/<seq>-interrupted.tar.gz`, holding `interruption.json`
(`schema_version` 2, `host_session`, `sequence`, `unit_id`, `replica_id`,
`finished_groups`, the lease's groups whose markers landed, `running_group`,
`notice_time`, `action`, `action_time`) and the running group's
`worker-unit.log`, then exits 43; the finished groups are already uploaded.
Its user data uploads the host evidence if the instance lasts. A group whose
marker had not landed never completes. The controller reads the worker's exit
status from the host evidence and classifies status 43 as `retryable-spot`. A
host EC2 reclaims before it uploads is also `retryable-spot`, one its stop-time
watcher powered off is `stop-time`, as [unit dispatch](#unit-dispatch)
describes, and any other host that ends without uploading is
`retryable-infrastructure`. A rebalance recommendation is only a hint that EC2
may reclaim the instance, so the worker goes on leasing until the notice comes.

The worker stops, with its reason in the final heartbeat and
`worker-session.txt`, on:

| Reason | When | Status |
|---|---|---|
| `stop-lease` | it reads a stop lease | 0 |
| `idle` | its next lease is absent for `UNIT_WORKER_IDLE_SECONDS` (600) and its claim of it lands | 0 |
| `lifetime` | its lifetime has passed; no lease starts after it, a running unit finishes | 0 |
| `interrupted` | a Spot instance-action notice | 43 |
| `invalid-lease`, `lease-unreadable`, `upload-failure` | a malformed lease, 12 failed lease reads in a row, or an upload still failing at its bound | 1 |

The host evidence holds the environment files, `engine-build.txt`,
`host-capacity.txt`, `leases/`, `worker-leases.tsv` (each group's outcome,
status, attempt ID, and the digest of its environment files),
`worker-session.txt`, the shared semantic receipts, and the logs.

Each group result is self-contained: its routes record the host's CPU steal
over their measurements, and [unit acceptance](../baseline/ACCEPTANCE.md)
needs nothing from the host evidence.

The first accepted attempt of a platform, unit, replica, and group wins. A
later completed attempt of the same group, such as one leased again after a
lost heartbeat, is recorded as superseded, not accepted, and does not pause
the phase.

## Unit dispatch

The controller keeps a queue of the phase's work items and a pool of workers
per platform and instance type: a unit runs on the instance type its shard is
allocated on that platform, which is the platform's frozen type for every
baseline shard. Each worker is a job of the controller's ordinary launch path,
so regions, placement scores, Spot launch retries in the next region, the
settings' host limits, and the shared budget apply to it,
and its reservation lasts until its cleanup is verified. `unit-workers.tsv`
freezes each worker before its launch.

A pool launches a worker only when it would start queued work sooner than the
pool's workers would. The controller projects when each worker could take new
work: a booting worker 5 minutes after its launch, and a busy one once its
leases have run their groups' estimates. The running lease's estimate counts
from when that lease began. Taking the items in the order it leases them, the
worker free soonest that may take an item takes it. A new worker would start its
first item 5 minutes from now, so the pool launches one when some item would
start later than that, or no worker may take it. The market, the limits, and the
budget then apply as below. A worker still booting is stopped once it holds no
lease of open work and no queued item is one it could take; work requeued later
launches a worker by the same rule. Its stop lease records it as stopping, so it
keeps its reservation and takes no work until its cleanup is verified.

A worker whose launch found no capacity in any zone of its region, or no quota,
cools that region for its pool's launches in that market for 15 minutes, and
the pool's new workers in that market launch in the list's other regions
meanwhile. Such a refusal spends none of its slot's replacements. A region's
refusal of the request cools it the same way, though it is no capacity
shortage. While every region of the list cools, the pool clears its cool-downs
and may launch in any of them again; a `spot-then-on-demand` pool whose Spot
shortage has lasted its [bounded wait](#launch-regions-and-purchase) launches
On-Demand instead, and Spot resumes in each region once its cool-down ends.
Through a shortage in either market the pool tries one launch a loop in that
market, until one of its workers there starts, so a pool AWS keeps refusing
leaves the boot window to the others. A restarted controller forgets the
cool-downs.

The controller writes a worker's first lease before it launches the host, so
the host finds its work waiting when its setup ends. It also writes the second
lease then, unless the pool's idle workers and the workers it may still launch
could take every queued item, so a burst spreads its first leases across its
hosts. A worker whose first leases S3 did not take is not launched; its launch
fails with detail `launch-infrastructure:first leases not written`, spends none
of its slot's replacements, and its pool waits 30 seconds before it launches
again. One whose launch an error in its loop kept the controller from asking
for fails with detail `launch-infrastructure:launch not attempted`, and also
spends no replacement; an admission whose starting record fails releases its
reservation. Once the worker reports, the controller keeps one lease written ahead
while no idle worker of the pool could take the
item. Eligible items lease by On-Demand priority, then replica, then remaining
work: On-Demand work first, then the item of the lowest replica, and of those
the one with the most estimated work remaining, so the phase has a first
reading of every unit as early as it can. A lease never goes to a unit the host
already leased, nor to an instance a confirmation excludes or that measured any
group of the unit's replicas. A lease runs the item's remaining groups. An item
requeued for On-Demand only goes to an On-Demand host, and On-Demand hosts also
take every other item. When the pool can give a worker nothing more, the worker
gets a stop lease. Each lease, and each outcome it reaches, is a row of
`unit-attempts.tsv`, written before the lease is; its `groups` are the groups
a lease runs, or those whose markers an outcome processed. A unit whose
longest remaining group is estimated past the 15-minute unit budget, such as a
slow language comparison isolated in its own unit, is On-Demand work unless its
platform buys only Spot; it leases first because only the On-Demand hosts
launched for it may take it.

### Acceptance and retries

Each loop lists every live worker's uploads at once, one listing per worker
on a pool of request threads, and writes the loop's leases and launches on the
same threads. The controller processes a lease's markers in its groups' order,
each as it lands. Four acceptance threads gather a group's completion, one
group of a lease at a time: its result must match `result_sha256` and its
lease, and the group then passes the unit gate. A group that still needs its
result has it extracted into the phase's `unit-results/` staging, and the
downloaded archive is deleted once it extracts; an archive that fails its hash
or extraction stays as evidence. A group already accepted elsewhere, or one of a
semantically rejected unit, is gathered from its marker alone. The
controller applies each gathered group on the loop's own thread, normally the
loop after it landed: it retains the group, moving it from staging to `units/`
so the phase root keeps one copy, and appends it to `accepted-units.tsv`, one
row per group, and the marker's upload timings and the seconds between its
`started_at` and `finished_at`, the group's measured seconds, to
`unit-uploads.tsv`. Once its row is durable, the group's marker and result are
deleted from S3, and a settled lease's heartbeat and lease object go too, so a
worker's prefix holds only its current leases, the uploads of groups that were
not accepted, until cleanup, and its stop-by object however long it runs; the
ledgers keep the group finished across a restart. Once the lease's last group
is processed, the lease is `accepted`, or `superseded` when every group was
accepted first elsewhere. Other outcomes:

- An interruption record, or a status-43 exit while a lease ran, records an
  `interruption` event. Once a group of the lease was accepted, the lease is
  `interrupted-progress`: the item keeps its accepted groups, and its
  remaining groups are requeued on either market without spending an attempt.
  Otherwise the lease is `interrupted`, spends an attempt, and requeues the
  item for On-Demand only. A platform that buys only Spot has no On-Demand
  host to fall back to, so there the lease is `interrupted-spot-only` and
  requeues the item on Spot without spending an attempt, for up to 10 such
  interruptions of a replica; each after is `interrupted`, spends an attempt,
  and requeues on Spot while attempts remain. A late notice for a lease the
  controller already judged lost counts as `interrupted-progress` if any of
  its groups was accepted, and otherwise as `interrupted`, which spends
  nothing more. A lost host whose EC2 state reason is a Spot reclaim is an
  interruption. A record that names no unit, from a notice while the host
  waited for its next lease, releases that lease without spending an attempt.
- A lease the controller writes after its host claimed that sequence as its
  idle stop never runs: it is `claimed`, those behind it are released, its item
  is requeued without spending an attempt, and the host gets nothing more.
- A host whose instance is no longer pending or running, or that EC2 still
  lists none of by its boot deadline, is lost. A lease has started if one of
  its groups finished or a heartbeat shows it began; the lost host's started
  lease is requeued, and an unstarted one is released.
- A running host has stalled once its lease's latest progress is older than
  the budget of the groups S3 does not yet list complete: twice their
  estimate, or twice the 15-minute unit budget when that is longer. Its
  progress is the latest of its heartbeat naming its unit, which a running
  group sends again while its output grows, the upload of each group S3 lists
  complete or the controller saw finish, and, for a lease that shows progress
  when a restarted controller adopts it, that adoption; a lease with none, or
  with every group listed complete, is not judged, nor is a lease while one
  before it is open, as the [fleet budget](#shared-fleet-budget) describes. It
  gets a stop lease and is terminated, its lease is `lost` with detail
  `stalled`, and the leases behind it are released. Cleanup still recovers a
  completion that lands from a lost or stalled host, which is accepted if it
  is first and superseded otherwise.
- A host its stop-time watcher powered off at the end of its reservation
  ends as `stop-time` in `job-attempts.tsv`. The lease it ran is `lost` with
  detail `worker exited: classification=stop-time` and spends an attempt, as
  a stall does; the [fleet budget](#shared-fleet-budget) lists why a renewal
  may not reach a host. The controller logs a `stop-time` event naming the
  lease it lost, if any, and counts the host in `regulator_stop_time_hosts`,
  and `status` counts the phase's lost leases by cause.
- A host is a stop-time end when its archived user data log holds the
  watcher's line with a failed exit status, or, with no archive, when this
  controller saw EC2 list it live and found it ended at or after the
  controller's inferred stop time: the latest of its launch's, those of the
  leases the controller infers it read, and the latest stop time the
  controller published for it. It is not one with exit status 0 or 43, a Spot
  termination reason EC2 reported for it while this controller ran, an
  interruption record in its recovered uploads, a final `stopped` or
  `interrupted` heartbeat, a missed boot, or the controller's termination;
  with no archive, nor once the controller asked EC2 to terminate it before it
  found the host ended.
- The classification knows less than the host did. An interruption record only
  the host archive holds is not read; a Spot reason EC2 reported only to an
  earlier controller, or to this one before a fault paused the phase, is not
  kept; and an archived host is judged without any termination request the
  controller recorded for it. The host does not report the stop time it read,
  so a host that powered off before reading the latest stop time the
  controller published, or whose read failed, is judged against that later
  stop time, which its `stop-time` event then names, and with no archive a
  real stop-time end can be classified as another loss. The lease spends an
  attempt either way.
- A failed group requeues the item's remaining groups. A unit replica gets 3
  attempts across failures, interruptions without progress that spend one,
  stalls, stop-time ends, and other lost hosts, then stays unresolved.
- A worker that has not reported by its boot deadline, 20 minutes after its
  launch, is stopped, and the leases it was launched with are released
  without spending an attempt. A restarted controller that finds such a
  release in `unit-attempts.tsv` releases any launch lease its predecessor
  had not yet released, and goes on stopping the host even if the host has
  since booted.
- A worker that fails before its first lease passes its launch slot to a
  replacement. A worker whose uploads include a heartbeat, a completion or an
  interruption bundle has started, even if no heartbeat landed. The host
  evidence its user data uploads on exit, even after a failed bootstrap, does
  not show a start. A slot whose worker has failed 3 times gives up. Once
  the pool has no worker or slot left, its queued work stays unresolved. Each
  worker's `starting` record in `job-attempts.tsv` names its slot (`slot`, the
  host epoch of the slot's first worker) and the failures it inherited
  (`slot_failures`), so a restarted controller resumes every slot's count.
- A status-42 protocol rejection is a failed group: the lease is `failed`
  with detail `numerical protocol rejection: status 42`, spends an attempt,
  and requeues the item, and a `rejected-session` event records it before the
  lease settles. A host's JIT can settle a row's two protocols in different
  states, so another attempt can pass; a replica rejected on each of its
  attempts stays unresolved.
- A status-44 semantic failure, a status-45 language measurement budget
  overrun, a rejected unit capacity, a result that does not match its marker,
  and a failed artifact gate, in any group, leave the unit replica unresolved
  without a retry while other work continues.
- Status 44 means the route's correctness stage failed: a semantic test, the
  DFA probe, a differential verifier or its count of verified cases, or the
  pinned Trino comparator's verification, including a check that could not
  start. The controller records the attempt
  in `semantic-rejections.tsv` (`platform`, `unit_id`, `replica_id`,
  `unit_attempt_id`) before it acts on it. No other attempt of the unit clears
  it, whether it completed before or after; the unit is listed unresolved, and
  the phase prerequisite and the reducer refuse a phase whose ledger lists a
  rejection or is missing.
- Work queued after the phase deadline, including work a lost, failed, or
  interrupted lease hands back, stays unresolved.
- A marker that names another lease and changed frozen inputs pause the
  phase.
- A worker whose cleanup cannot be proven keeps its reservation, and each loop
  tries its cleanup again; the phase does not complete while one remains. A
  leftover, a terminated worker's prefix that will not empty, is logged each
  loop and pauses nothing. A leak, an instance not terminated 15 minutes after
  the controller first asked EC2 to terminate it, is logged and sets the
  campaign's spending stop, as
  [recovering uploads during cleanup](#recovering-uploads-during-cleanup)
  describes.

When a `spot-then-on-demand` pool's remaining estimated work, the groups not yet accepted, falls to
10% of its total, its remaining items become On-Demand work, leased first, and
On-Demand workers launch for them within the budget's On-Demand allowance. Each
Spot worker of the pool gets a stop lease only once an On-Demand worker has been
admitted to replace it; until then it keeps taking the pool's items. While the
budget refuses an On-Demand launch, the pool's Spot launches go on for the items
Spot may run. A `spot` pool never switches, and an `on-demand` pool runs every
item On-Demand. Once every item is accepted or unresolved, the controller waits
for every worker's verified cleanup, lists the unresolved items in
`unresolved-units.tsv`, and otherwise validates the phase's accepted units as
one campaign. Only then does it write `phase-complete.txt` in the result root,
atomically; a later phase, including one consuming an engine build root, refuses
a root without it, such as one whose controller stopped after its ledger was
complete.

## Recovery and evidence

A phase restarts from its ledgers, and only with the tooling that
started it: `tooling-digest.txt` records a digest of the tracked benchmark
tooling when the phase starts, and a restart that finds a different digest, or
none, is refused. The controller adopts each worker its `job-attempts.tsv`
shows launched and not settled, finding its instance by ID or, when the
launch's answer never came, by its session's tag, rewrites its outstanding
leases, which must match what was written, and settles it once its cleanup is
proven, so no accepted group runs again and no unit is leased to two live
hosts. A worker EC2 still lists none of by its boot deadline settles as
`retryable-infrastructure`. For incompatible roots, see
[restart restrictions](../baseline/CAMPAIGN_CONTROL.md#campaign-roots-of-the-old-driver). Each item's remaining
groups are rebuilt from the ledgers. A unit rejected for a
semantic failure stays unresolved across restarts, so measuring it again
means running the whole phase again in a new result root.

Failed jobs record their failure type, as [launching a worker](#launching-a-worker)
and [unit workers](#unit-workers) describe. Frozen inputs that fail their checks
before a launch, such as a candidate archive whose SHA-256 or engine tree
differs, pause the phase, since a retry would fail them again.
[Unit dispatch](#unit-dispatch) retries a failed unit instead.

See:

- [SHARD_DISPATCH.md](../baseline/SHARD_DISPATCH.md) for routes and timing protocol
- [ACCEPTANCE.md](../baseline/ACCEPTANCE.md) for host and campaign receipts
- [REPORTING.md](../baseline/REPORTING.md) for reduction and report generation
- [ARTIFACT_ARCHIVE.md](../baseline/ARTIFACT_ARCHIVE.md) for permanent evidence storage

### Recovering uploads during cleanup

A worker's cleanup is two proofs, in order. First, EC2 lists its instance as
terminated; the controller asks EC2 to terminate one not yet terminated. Then the
controller downloads every object under the worker's result prefix into
`<session>/recovered-uploads/objects/`, by its key below that prefix, deletes
the worker's whole prefix, leases included, and lists it empty. A failed
listing, download, or deletion keeps the prefix and the worker's reservation,
and the next loop tries again. Only once both proofs hold does the controller
release the reservation and settle the worker from its recovered uploads, as
[unit dispatch](#unit-dispatch) describes.

The controller asks EC2 to terminate an instance each loop until EC2 lists it
shutting down, logging each request that fails. Before the first, it records a
`terminating` row in `job-attempts.tsv` with the request's time
(`requested_at`), from which a restarted controller resumes the clock, and for
a host the controller decided to stop, lost or no longer needed, its
classification (`controller-abort`), so a restarted controller goes on
stopping it and settles it as its own stop, never as a boot failure. An
instance still not terminated 15 minutes after that first request, whether or
not it succeeded, is a leak: the controller logs it and sets the campaign settings' `spending_stop`, as its
own settings change naming the reason. While the stop stands, the budget admits
no launch and no lease extension for any phase, refusing each with reason
`spending_stop`, but stops no controller. A host finishes the leases it holds
only within its current reservation: a lease that needs a renewal ends at its
host's stop time, lost to it, and spends an attempt. The stop stands until
the operator clears it, once the instance is gone, with
`control ... --actor dain clear-spending-stop`. An
instance or Spot request AWS lists with no instance type, or whose vCPUs AWS
omits, sets the stop in the same way, since the fleet cannot account for it.

This covers late uploads and results available when a controller aborts.
Measurements still on an interrupted or forcibly terminated host may never
reach S3. After cleanup is proven, a benchmark or artifact rejection leaves
its unit unaccepted while unrelated units finish.
