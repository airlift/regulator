import contextlib
import hashlib
import io
import json
import os
import re
import shlex
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).parents[1]))
import test_offline  # noqa: E402
import cloud  # noqa: E402
import control_host  # noqa: E402
import telemetry  # noqa: E402
from cloud import CloudError  # noqa: E402
from test_cloud import FakeCloud  # noqa: E402

# A network parameter of made-up identifiers, the CIDR from the documentation range.
NETWORK = {"vpc": "vpc-router", "subnets": ["subnet-b", "subnet-a"], "ingress_cidr": "192.0.2.0/24",
           "zone": "Z-test", "record": "control.test", "security_group": "sg-control",
           "load_balancer_security_group": "sg-balancer", "target_group": "arn:target-group",
           "load_balancer": "arn:balancer", "listener": "arn:listener", "certificate": "arn:certificate"}
SSH_PUBLIC_KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAItest operator@workstation"
# Two ssh host keys, as ssh-keyscan prints them, and the fingerprint ssh-keygen -l prints for each.
HOST_KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIDFBF9zl104NO16Oi8hhaurUGHGUSidcNN7l8xRWsjQq"
HOST_KEY_FINGERPRINT = "SHA256:8Ry9HHJV3IjVlw/07MBlyfNNpAULlvCo3jytFqWhB+w"
OTHER_KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIBqG8Ok8C3tNff9ph7g2xiVIS9qh1c0UCbB3xqPOwXlf"
OTHER_KEY_FINGERPRINT = "SHA256:OaSJXQgSzkGqJaLM1DCBBlHrbYlP1Q0ipS8tJ1gSYWg"
CONTROL_HOST = Path(control_host.__file__).parents[1] / "aws" / "control-host"


def control_host_cloud():
    """An account set up as aws/ACCOUNT_SETUP.md "Private network" describes."""
    aws = FakeCloud()
    aws.parameters[control_host.NETWORK_PARAMETER] = json.dumps(NETWORK)
    aws.subnets.update({"subnet-a": "us-west-2a", "subnet-b": "us-west-2b"})
    aws.security_groups["vpc-router", control_host.SECURITY_GROUP] = (
        "sg-control", {("tcp", 443, 443, NETWORK["ingress_cidr"]), ("tcp", 3000, 3000, "sg-balancer")})
    return aws


def launch_host(aws, campaign, subnet):
    """Launch a control host of campaign in subnet as another control-host command would, returning its id."""
    return aws.run_control_host("us-west-2", control_host.IMAGE, control_host.INSTANCE_TYPE, "/dev/xvda", subnet,
                                "sg-control", control_host.PROFILE, "", control_host.tags(campaign))[0]


def attach_and_termination_refused(aws):
    """The patches under which AWS refuses every attach of a volume, and the termination of i-control-2, the first
    replacement of campaign c's host."""
    terminate = aws.terminate

    def refuse(region, ids):
        if "i-control-2" in ids:
            raise CloudError("RequestLimitExceeded: slow down")
        return terminate(region, ids)
    return {"attach_volume": CloudError("IncorrectState: busy"), "terminate": refuse}


def macos_tar_omits_appledouble():
    """The environment under which macOS's tar, unlike the host's GNU tar, writes no AppleDouble file of each file's
    extended attributes into an archive."""
    return patch.dict(os.environ, {"COPYFILE_DISABLE": "1"})


def user_data_settings(user_data):
    """The settings a control host's user data exports, by name."""
    body = control_host.USER_DATA.read_text().split("\n", 1)[1]
    exports = shlex.split(user_data[user_data.index("\n") + 1:len(user_data) - len(body)])
    return dict(token.split("=", 1) for token in exports if token != "export")


class TestControlHost(unittest.TestCase):

    def test_host_is_launched_onto_its_campaign_volume_and_replaced_onto_the_same_one(self):
        aws = control_host_cloud()
        with tempfile.TemporaryDirectory() as temporary:
            inputs = Path(temporary) / "launch-inputs.tar.gz"
            inputs.write_bytes(b"inputs")
            sha256 = hashlib.sha256(b"inputs").hexdigest()
            printed = io.StringIO()
            with contextlib.redirect_stdout(printed):
                control_host.launch(aws, "c", SSH_PUBLIC_KEY, inputs)
            # The launch inputs travel through the campaign's tree of the Oregon bucket, and the volume names them,
            # in the zone of the network's first subnet.
            uri = "s3://regulator-benchmark-123456789012-us-west-2/campaigns/c/control-host/launch-inputs.tar.gz"
            bucket, key = uri.removeprefix("s3://").split("/", 1)
            self.assertEqual((b"inputs", sha256), (aws.objects[bucket, key][0], aws.objects[bucket, key][2]))
            [volume] = aws.region_volumes["us-west-2"]
            self.assertEqual(("us-west-2b", {**control_host.tags("c"), "LaunchInputs": uri,
                                             "LaunchInputsSha256": sha256}), (volume.zone, volume.tags))
            # The host runs in that subnet under its own profile and group, with the volume attached, and the load
            # balancer forwards Grafana to it.
            [(first, launched)] = aws.control_hosts.items()
            self.assertEqual({"image": control_host.IMAGE, "subnet": "subnet-b", "security_group": "sg-control",
                              "profile": control_host.PROFILE},
                             {name: value for name, value in launched.items() if name != "user_data"})
            self.assertEqual({"CAMPAIGN": "c", "CAMPAIGN_VOLUME": volume.id, "SSH_PUBLIC_KEY": SSH_PUBLIC_KEY,
                              "LAUNCH_INPUTS_URI": uri, "LAUNCH_INPUTS_SHA256": sha256,
                              "CONTROL_HOST_REGION": "us-west-2", "GRAFANA_URL": "https://control.test"},
                             user_data_settings(launched["user_data"]))
            self.assertEqual({volume.id: first}, aws.attachments)
            self.assertEqual({"arn:target-group": {(first, 3000)}}, aws.targets)
            self.assertIn("Grafana: https://control.test", printed.getvalue())
            self.assertRegex(printed.getvalue(), "ssh, once control-host known-host c records its keys: ssh -p 443 "
                                                 "-o StrictHostKeyChecking=yes -o UserKnownHostsFile=.* "
                                                 "-o GlobalKnownHostsFile=/dev/null -o KnownHostsCommand=none "
                                                 "ec2-user@10.0.0.1\n")
            # The volume holds the campaign root, so the campaign launches once.
            with self.assertRaisesRegex(SystemExit, "already has a control host volume"):
                control_host.launch(aws, "c", SSH_PUBLIC_KEY, inputs)
            # Grafana's one name serves one campaign, so another campaign launches nothing while its host serves.
            with self.assertRaisesRegex(SystemExit, f"forwards Grafana to {first} of campaign c; "):
                control_host.launch(aws, "d", SSH_PUBLIC_KEY, inputs)
            self.assertEqual([volume], aws.region_volumes["us-west-2"])

        # A replacement takes the old host's place on the volume, in the volume's zone whatever order the subnets
        # are listed in, and in the target group.
        aws.parameters[control_host.NETWORK_PARAMETER] = json.dumps({**NETWORK, "subnets": ["subnet-a", "subnet-b"]})
        with contextlib.redirect_stdout(io.StringIO()):
            control_host.replace(aws, "c", SSH_PUBLIC_KEY)
        [old, new] = aws.region_instances["us-west-2"]
        self.assertEqual((first, "terminated", "running"), (old.id, old.state, new.state))
        self.assertEqual("subnet-b", aws.control_hosts[new.id]["subnet"])
        self.assertEqual({volume.id: new.id}, aws.attachments)
        self.assertEqual({"arn:target-group": {(new.id, 3000)}}, aws.targets)

        # A host that ended on its own is replaced once it releases the volume, and leaves the target group.
        aws.terminate("us-west-2", [new.id])
        with contextlib.redirect_stdout(io.StringIO()):
            control_host.replace(aws, "c", SSH_PUBLIC_KEY)
        self.assertEqual(["terminated", "terminated", "running"],
                         [host.state for host in aws.region_instances["us-west-2"]])
        self.assertEqual({"arn:target-group": {(aws.region_instances["us-west-2"][2].id, 3000)}}, aws.targets)

    def test_a_replacement_that_fails_partway_backs_out_and_names_what_is_unconfirmed(self):
        # Each replacement of campaign c's first host, i-control-1, launches i-control-2, which backs out of the
        # volume and the load balancer when it cannot attach the volume, look for a teardown of it, or tell it serves
        # Grafana alone, and names each step whose outcome AWS left unconfirmed.
        def refused(step, error):
            # Every call of the step fails with error.
            return lambda aws: {step: error}

        def teardown_look_fails(aws):
            volumes = aws.volumes

            def look(region, tags):
                if "i-control-2" in aws.attachments.values():
                    raise CloudError("ThrottlingException: Rate exceeded")
                return volumes(region, tags)
            return {"volumes": look}

        def answer_lost(aws):
            # AWS answers the registration with an error, though it took effect.
            register = aws.register_target

            def lost(region, target_group, instance, port):
                register(region, target_group, instance, port)
                raise CloudError("RequestTimeout: the answer was lost")
            return {"register_target": lost}

        def look_failed(aws):
            registered_targets = aws.registered_targets

            def look(region, target_group):
                if ("i-control-2", 3000) in aws.targets["arn:target-group"]:
                    raise CloudError("ThrottlingException: Rate exceeded")
                return registered_targets(region, target_group)
            return {"registered_targets": look}

        def registered_beside(aws):
            # Another campaign's launch passes its check of the target group while the replace has deregistered the
            # host it replaces, and registers its own host, i-control-3, as the replacement registers; AWS then
            # refuses to deregister the replacement.
            register, deregister = aws.register_target, aws.deregister_target

            def register_both(region, target_group, instance, port):
                other = launch_host(aws, "d", "subnet-a")
                aws.wait(region, "instance_running", other)
                register(region, target_group, other, port)
                register(region, target_group, instance, port)

            def deregister_refused(region, target_group, instance, port):
                if instance == "i-control-2":
                    raise CloudError("ThrottlingException: Rate exceeded")
                deregister(region, target_group, instance, port)
            return {"register_target": register_both, "deregister_target": deregister_refused}

        for name, patches, refusal, states, targets in (
                ("attach refused", refused("attach_volume", CloudError("IncorrectState: busy")),
                 "cannot attach campaign c's volume vol-1 to its new control host i-control-2: IncorrectState: busy; "
                 "that host has its termination requested; run control-host replace c again",
                 ["terminated", "terminated"], set()),
                ("teardown look failed", teardown_look_fails,
                 "cannot check that no teardown has begun on campaign c's volume vol-1: ThrottlingException: Rate "
                 "exceeded; its new control host i-control-2 has its termination requested; run control-host replace "
                 "c again",
                 ["terminated", "terminated"], set()),
                # One whose termination then fails is left running for the next replace.
                ("termination refused", attach_and_termination_refused,
                 "control host i-control-2: IncorrectState: busy; that host has its termination unconfirmed: "
                 "RequestLimitExceeded: slow down; run control-host replace c again",
                 ["terminated", "running"], set()),
                ("registration answer lost", answer_lost,
                 "cannot register campaign c's new control host i-control-2 .*: RequestTimeout: the answer was lost; "
                 "that host has its deregistration and termination requested; run control-host replace c again",
                 ["terminated", "terminated"], set()),
                ("target group look failed", look_failed,
                 "cannot register campaign c's new control host i-control-2 .*: ThrottlingException: Rate exceeded; "
                 "that host has its deregistration and termination requested; run control-host replace c again",
                 ["terminated", "terminated"], set()),
                ("another campaign registered", registered_beside,
                 "also forwards Grafana to i-control-3 of campaign d, .* so that host has its termination requested, "
                 "but its deregistration unconfirmed: ThrottlingException: Rate exceeded; once",
                 ["terminated", "terminated", "running"], {("i-control-2", 3000), ("i-control-3", 3000)})):
            with self.subTest(name), tempfile.TemporaryDirectory() as temporary:
                aws = control_host_cloud()
                inputs = Path(temporary) / "launch-inputs.tar.gz"
                inputs.write_bytes(b"inputs")
                with contextlib.redirect_stdout(io.StringIO()):
                    control_host.launch(aws, "c", SSH_PUBLIC_KEY, inputs)
                with contextlib.ExitStack() as stack, contextlib.redirect_stdout(io.StringIO()) as printed, \
                        self.assertRaisesRegex(SystemExit, refusal):
                    for step, failure in patches(aws).items():
                        stack.enter_context(patch.object(aws, step, side_effect=failure))
                    control_host.replace(aws, "c", SSH_PUBLIC_KEY)
                self.assertEqual("", printed.getvalue())
                self.assertEqual(states, [host.state for host in aws.region_instances["us-west-2"]])
                self.assertEqual({"arn:target-group": targets}, aws.targets)

    def test_the_next_replace_terminates_a_replacement_left_running(self):
        # A replacement the volume cannot attach to, and whose termination AWS refuses, is left running. The next
        # replace terminates it, though the target group never held it, and its own host i-control-3 alone holds the
        # volume and serves Grafana.
        with tempfile.TemporaryDirectory() as temporary:
            aws = control_host_cloud()
            inputs = Path(temporary) / "launch-inputs.tar.gz"
            inputs.write_bytes(b"inputs")
            with contextlib.redirect_stdout(io.StringIO()):
                control_host.launch(aws, "c", SSH_PUBLIC_KEY, inputs)
            with contextlib.ExitStack() as stack, contextlib.redirect_stdout(io.StringIO()), \
                    self.assertRaisesRegex(SystemExit, "i-control-2: .* has its termination unconfirmed"):
                for step, failure in attach_and_termination_refused(aws).items():
                    stack.enter_context(patch.object(aws, step, side_effect=failure))
                control_host.replace(aws, "c", SSH_PUBLIC_KEY)
            with contextlib.redirect_stdout(io.StringIO()):
                control_host.replace(aws, "c", SSH_PUBLIC_KEY)
        self.assertEqual(["terminated", "terminated", "running"],
                         [host.state for host in aws.region_instances["us-west-2"]])
        self.assertEqual(["i-control-3"], list(aws.attachments.values()))
        self.assertEqual({"arn:target-group": {("i-control-3", 3000)}}, aws.targets)

    def test_teardown_keeps_only_a_snapshot_of_the_campaign_volume(self):
        aws = control_host_cloud()
        with tempfile.TemporaryDirectory() as temporary, contextlib.redirect_stdout(io.StringIO()):
            inputs = Path(temporary) / "launch-inputs.tar.gz"
            inputs.write_bytes(b"inputs")
            control_host.launch(aws, "c", SSH_PUBLIC_KEY, inputs)
            aws.parameters.update(dict.fromkeys(control_host.grafana_parameters("c"), "secret"))
            [volume] = aws.region_volumes["us-west-2"]
            # The host ended on its own, so only its registration is left of it.
            aws.terminate("us-west-2", [aws.region_instances["us-west-2"][0].id])
            # Only the operator tears a host down, and says so.
            calls = len(aws.calls)
            with self.assertRaisesRegex(SystemExit, "only the operator runs it, with --confirm"):
                control_host.teardown(aws, "c", confirm=False)
            self.assertEqual(calls, len(aws.calls))
            # A teardown interrupted before its snapshot, again while its snapshot completes, and again as it deletes
            # the credentials, finishes when run again, taking no second snapshot.
            wait = aws.wait

            def snapshot_never_completes(region, condition, resource):
                if condition == "snapshot_completed":
                    raise CloudError("Waiter SnapshotCompleted failed: Max attempts exceeded")
                wait(region, condition, resource)

            for step, failure in (("create_snapshot", CloudError("SnapshotCreationPerVolumeRateExceeded: slow down")),
                                  ("wait", snapshot_never_completes),
                                  ("delete_parameters", CloudError("ThrottlingException: Rate exceeded"))):
                with self.subTest(step=step), patch.object(aws, step, side_effect=failure), \
                        self.assertRaises(CloudError):
                    control_host.teardown(aws, "c", confirm=True)
                if step == "create_snapshot":
                    # Its snapshot is to be the root's last copy on EBS, so once it has begun no host is replaced onto
                    # the volume to write it again.
                    calls = len(aws.calls)
                    with self.assertRaisesRegex(SystemExit, "teardown has begun .* finish the teardown"):
                        control_host.replace(aws, "c", SSH_PUBLIC_KEY)
                    self.assertNotIn("run_control_host", [call[0] for call in aws.calls[calls:]])
            control_host.teardown(aws, "c", confirm=True)
        self.assertEqual("terminated", aws.region_instances["us-west-2"][0].state)
        self.assertEqual([cloud.Snapshot("snap-1", volume.id, "completed", control_host.tags("c"))],
                         aws.region_snapshots["us-west-2"])
        # The load balancer has forgotten every host of the campaign, and the account setup's own resources stay.
        self.assertEqual(([], []), (aws.registered_targets("us-west-2", "arn:target-group"),
                                    aws.region_volumes["us-west-2"]))
        self.assertEqual([control_host.NETWORK_PARAMETER], list(aws.parameters))

    def test_a_replace_beside_a_teardown_writes_nothing_after_its_snapshot(self):
        aws = control_host_cloud()
        with tempfile.TemporaryDirectory() as temporary, contextlib.redirect_stdout(io.StringIO()):
            inputs = Path(temporary) / "launch-inputs.tar.gz"
            inputs.write_bytes(b"inputs")
            control_host.launch(aws, "c", SSH_PUBLIC_KEY, inputs)
            # A replace that checked the volume before the teardown began launches its host as the teardown
            # terminates the hosts it found; the teardown terminates that host too, and snapshots only once it is gone.
            terminate = aws.terminate
            late = []

            def launch_beside(region, ids):
                terminate(region, ids)
                if not late:
                    late.append(launch_host(aws, "c", "subnet-b"))

            with patch.object(aws, "terminate", side_effect=launch_beside):
                control_host.teardown(aws, "c", confirm=True)
            self.assertEqual(["terminated", "terminated"], [host.state for host in aws.region_instances["us-west-2"]])
            self.assertLess(aws.calls.index(("wait", "us-west-2", "instance_terminated", late[0])),
                            aws.calls.index(("create_snapshot", "us-west-2", "vol-1")))

            # A replace whose check passed, but whose teardown runs once it has attached the volume, terminates its
            # host before the controller starts.
            control_host.launch(aws, "d", SSH_PUBLIC_KEY, inputs)
            attach = aws.attach_volume

            def teardown_after_attach(*arguments):
                attach(*arguments)
                control_host.teardown(aws, "d", confirm=True)

            with patch.object(aws, "attach_volume", side_effect=teardown_after_attach), \
                    self.assertRaisesRegex(SystemExit, "campaign d's teardown has begun .*; its new control host "
                                                       "i-control-4 has its termination requested"):
                control_host.replace(aws, "d", SSH_PUBLIC_KEY)
        self.assertEqual(["terminated"] * 4, [host.state for host in aws.region_instances["us-west-2"]])
        self.assertEqual(([], [], 2), (aws.registered_targets("us-west-2", "arn:target-group"),
                                       aws.region_volumes["us-west-2"], len(aws.region_snapshots["us-west-2"])))

    def test_network_and_security_group_are_checked_before_anything_is_created(self):
        cidr = NETWORK["ingress_cidr"]
        for change, refusal in (
                (lambda aws: aws.parameters.clear(), "has no /regulator-benchmark/control-host-network parameter"),
                (lambda aws: aws.parameters.update({control_host.NETWORK_PARAMETER: json.dumps(
                    {**NETWORK, "subnets": []})}), "is not a JSON object of vpc, subnets"),
                (lambda aws: aws.security_groups.clear(), "no regulator-benchmark-control-host security group"),
                # A group admitting anything beyond ssh from the router and Grafana from the load balancer is
                # refused.
                (lambda aws: aws.security_groups.update({("vpc-router", control_host.SECURITY_GROUP): (
                    "sg-control", {("tcp", 443, 443, cidr), ("tcp", 3000, 3000, "sg-balancer"),
                                   ("tcp", 3000, 3000, cidr)})}),
                 "admitting only tcp 443 from its ingress CIDR and tcp 3000 from its load balancer's")):
            with self.subTest(refusal=refusal), tempfile.TemporaryDirectory() as temporary:
                aws = control_host_cloud()
                change(aws)
                with self.assertRaisesRegex(SystemExit, refusal):
                    control_host.launch(aws, "c", SSH_PUBLIC_KEY, Path(temporary) / "launch-inputs.tar.gz")
                self.assertLessEqual({call[0] for call in aws.calls}, {"parameter", "security_group"})

    def test_finish_archives_the_raw_root_pulls_its_summaries_and_fetch_restores_it(self):
        aws = control_host_cloud()
        aws.region_instances["us-west-2"] = [cloud.Instance("i-host", "m7i.large", "on-demand", "running", "",
                                                            control_host.tags("c"), 0, "10.0.0.1")]
        bucket = "regulator-benchmark-archive-123456789012-us-west-2"
        with tempfile.TemporaryDirectory() as temporary:
            host, local = Path(temporary) / "host", Path(temporary) / "local"
            known_hosts = Path(temporary) / "ssh" / "regulator-control-hosts"
            summaries = ["a/candidate/provenance.tsv", "a/primary/accepted-units.tsv", "candidates.tsv"]
            raw = ["a/candidate/regulator.tar.gz", "a/lang/primary/units/r8i/u1/unit-receipt.tsv",
                   "a/primary/unit-results/s1/heartbeat-1.json", "jdks/jdk.tar.gz"]
            for name in summaries + raw:
                (host / name).parent.mkdir(parents=True, exist_ok=True)
                (host / name).write_text(f"{name}\n")
            # An interrupted write leaves its temporary file linked to the file it wrote.
            raw.append("a/lang/primary/units/r8i/u1/unit-receipt.tsv.1.new")
            os.link(host / raw[1], host / raw[-1])
            damaged = []
            reachable = [False]
            reopened = [False]
            predates = [False]
            ssh = ("ssh -p 443 -o StrictHostKeyChecking=yes "
                   f"-o UserKnownHostsFile={known_hosts} -o GlobalKnownHostsFile=/dev/null "
                   "-o KnownHostsCommand=none -i /keys/control-host -o IdentitiesOnly=yes").split()
            rsync = subprocess.run

            def run(command, check=False, **options):
                """Fake the commands finish runs: ssh-keyscan of the host, which serves HOST_KEY; ssh to the host,
                which fails as ssh does until it is reachable, and runs its archive step, which exits 2 as argparse
                does while predates says the host's tooling predates it, after which the campaign is reopened while
                reopened says so; and rsync, which copies the host's root over the local one with its filter and
                damages each file that damaged names."""
                if command[0] == "ssh-keyscan":
                    self.assertEqual(["ssh-keyscan", "-p", "443", "-T", "15", "10.0.0.1"], command)
                    return subprocess.CompletedProcess(command, 0, f"# 10.0.0.1:443 SSH-2.0-OpenSSH_9.8\n"
                                                                   f"[10.0.0.1]:443 {HOST_KEY}\n", "")
                if command[0] == "ssh":
                    # ssh trusts only the host keys its console lists, and offers only the key it was launched with.
                    self.assertEqual([*ssh, "ec2-user@10.0.0.1"], command[:len(ssh) + 1])
                    remote = command[len(ssh) + 1:]
                    if not reachable[0]:
                        return subprocess.CompletedProcess(command, 255)
                    if remote[0] == "cat":
                        self.assertEqual(["cat", "/regulator/campaign/campaign-files.sha256"], remote)
                        manifest = host / control_host.MANIFEST
                        return subprocess.CompletedProcess(command, *((0, manifest.read_bytes()) if manifest.is_file()
                                                                      else (1, b"")))
                    # The host archives its root with the controller's own checkout and venv.
                    self.assertEqual(["/opt/regulator/venv/bin/python", "/regulator/control-host/checkout/tools/"
                                      "re2-benchmark/baseline/run-campaign.py", "archive-root", "c"], remote)
                    if predates[0]:
                        return subprocess.CompletedProcess(command, 2)
                    with patch.object(control_host, "CAMPAIGN_ROOT", str(host)):
                        control_host.archive_root(aws, "c")
                    if reopened[0]:
                        (host / control_host.MANIFEST).unlink()
                    return subprocess.CompletedProcess(command, 0)
                self.assertEqual(["rsync", "-a", "--delete"], command[:3])
                self.assertEqual(["-e", shlex.join(ssh), "ec2-user@10.0.0.1:/regulator/campaign/", f"{local}/"],
                                 command[-4:])
                rsync([*command[:-4], f"{host}/", f"{local}/"], check=True)
                for name in damaged:
                    (local / name).write_text("damaged\n")
                return subprocess.CompletedProcess(command, 0)

            with patch.object(control_host.subprocess, "run", side_effect=run), \
                    patch.object(control_host, "KNOWN_HOSTS", known_hosts), macos_tar_omits_appledouble(), \
                    contextlib.redirect_stdout(io.StringIO()) as printed:
                # A host that has not yet listed its keys on its console, or serves a key other than the ones listed,
                # is not trusted.
                with self.assertRaisesRegex(SystemExit, "has not yet listed its ssh host keys"):
                    control_host.finish(aws, "c", local, Path("/keys/control-host"))
                aws.consoles["i-host"] = ("ec2: -----BEGIN SSH HOST KEY FINGERPRINTS-----\n"
                                          f"ec2: 256 {OTHER_KEY_FINGERPRINT} no comment (ED25519)\n"
                                          "ec2: -----END SSH HOST KEY FINGERPRINTS-----\n")
                with self.assertRaisesRegex(SystemExit, "no ssh host key .* matches a fingerprint its console"):
                    control_host.finish(aws, "c", local, Path("/keys/control-host"))
                self.assertFalse(known_hosts.exists())
                # A key the console lists replaces any an earlier host at the address had.
                aws.consoles["i-host"] = aws.consoles["i-host"].replace(OTHER_KEY_FINGERPRINT, HOST_KEY_FINGERPRINT)
                known_hosts.parent.mkdir()
                known_hosts.write_text(f"[10.0.0.1]:443 {OTHER_KEY}\n[10.0.0.2]:443 {OTHER_KEY}\n")
                # A host ssh cannot reach is named as such, not as a controller still running.
                with self.assertRaisesRegex(SystemExit, "cannot reach campaign c's control host at "
                                                        "ec2-user@10.0.0.1 over ssh"):
                    control_host.finish(aws, "c", local, Path("/keys/control-host"))
                self.assertEqual(f"[10.0.0.2]:443 {OTHER_KEY}\n[10.0.0.1]:443 {HOST_KEY}\n", known_hosts.read_text())
                reachable[0] = True
                # A root whose controller has not ended has no manifest, and nothing is archived or pulled.
                with self.assertRaisesRegex(SystemExit, "has no readable campaign-files.sha256; its controller may "
                                                        "not have ended"):
                    control_host.finish(aws, "c", local, Path("/keys/control-host"))
                self.assertFalse(local.exists())
                # The manifest marks the campaign ended, so it and its name are durable once written.
                with patch.object(control_host.os, "fsync", wraps=os.fsync) as synced, \
                        patch.object(control_host, "fsync_directory") as directory_synced:
                    control_host.write_manifest(host)
                synced.assert_called_once()
                directory_synced.assert_called_once_with(host)
                # A raw root is kept for good, so an archive bucket whose lifecycle would expire it or move it out of
                # Glacier Instant Retrieval is refused.
                for action in ({"Expiration": {"Days": 30}},
                               {"Transitions": [{"Days": 30, "StorageClass": "DEEP_ARCHIVE"}]}):
                    aws.lifecycles[bucket] = {"Rules": [{"ID": "move", "Status": "Enabled",
                                                         "Filter": {"Prefix": "campaigns/"}, **action}]}
                    with self.assertRaisesRegex(SystemExit, "has the lifecycle rule 'move', which would expire or "
                                                            "move"):
                        control_host.finish(aws, "c", local, Path("/keys/control-host"))
                self.assertEqual([], list(aws.objects))
                # A rule that is disabled, keeps the archive's storage class, selects by a tag the archive lacks, or
                # covers another prefix cannot touch it.
                expire = {"Expiration": {"Days": 30}}
                aws.lifecycles[bucket] = {"Rules": [
                    {"Status": "Disabled", "Filter": {"Prefix": "campaigns/"}, **expire},
                    {"Status": "Enabled", "Filter": {"Prefix": "campaigns/"},
                     "Transitions": [{"Days": 0, "StorageClass": "GLACIER_IR"}]},
                    {"Status": "Enabled", "Filter": {"Tag": {"Key": "scratch", "Value": "yes"}}, **expire},
                    {"Status": "Enabled", "Filter": {"Prefix": "shared/"}, **expire}]}
                # A host whose tooling predates archive-root is named as such.
                predates[0] = True
                with self.assertRaisesRegex(SystemExit, "could not run archive-root; its tooling may predate "
                                                        "archive-root"):
                    control_host.finish(aws, "c", local, Path("/keys/control-host"))
                predates[0] = False
                # The raw root stays in the archive, and only the summaries come here, each as the manifest lists it.
                control_host.finish(aws, "c", local, Path("/keys/control-host"))
                self.assertEqual(summaries, control_host.root_files(local))
                key = f"campaigns/c/root-{hashlib.sha256((host / control_host.MANIFEST).read_bytes()).hexdigest()}"
                archive = aws.objects[bucket, f"{key}.tar.zst"][0]
                self.assertEqual([control_host.RAW_ARCHIVE_FIELDS, (
                    bucket, f"{key}.tar.zst", hashlib.sha256(archive).hexdigest(), str(len(archive)),
                    key.rsplit("-", 1)[1])], [tuple(line.split("\t")) for line in
                                              (local / control_host.RAW_ARCHIVE).read_text().splitlines()])
                self.assertIn(f"archived as s3://{bucket}/{key}.tar.zst; its 3 summaries in {local} match",
                              printed.getvalue())
                # The campaign was reopened and ended again with another summary, so the host's manifest differs from
                # the one the earlier finish wrote. A summary that differs from it is named, and a reopen while finish
                # runs is refused; each leaves the manifest and the archive's record as the earlier finish wrote them.
                manifest = (local / control_host.MANIFEST).read_bytes()
                record = (local / control_host.RAW_ARCHIVE).read_text()
                summaries.append("reopened.tsv")
                (host / "reopened.tsv").write_text("reopened\n")
                control_host.write_manifest(host)
                damaged.append("a/primary/accepted-units.tsv")
                with self.assertRaisesRegex(SystemExit, "differs from its controller's campaign-files.sha256: "
                                                        "changed a/primary/accepted-units.tsv$"):
                    control_host.finish(aws, "c", local, Path("/keys/control-host"))
                damaged.clear()
                self.assertEqual((manifest, record), ((local / control_host.MANIFEST).read_bytes(),
                                                      (local / control_host.RAW_ARCHIVE).read_text()))
                reopened[0] = True
                with self.assertRaisesRegex(SystemExit, "campaign-files.sha256 went missing or changed while finish "
                                                        "ran, as a reopen does; run finish again once its controller "
                                                        "ends"):
                    control_host.finish(aws, "c", local, Path("/keys/control-host"))
                self.assertEqual((manifest, record), ((local / control_host.MANIFEST).read_bytes(),
                                                      (local / control_host.RAW_ARCHIVE).read_text()))
                # Once the controller ends again, a finish pulls the summaries the new manifest lists, reusing the
                # root's archive under it.
                reopened[0] = False
                control_host.write_manifest(host)
                control_host.finish(aws, "c", local, Path("/keys/control-host"))
                self.assertEqual(sorted(summaries), control_host.root_files(local))
                self.assertEqual(4, [call[0] for call in aws.calls].count("upload_stream"))
                manifest = (local / control_host.MANIFEST).read_bytes()
                record = (local / control_host.RAW_ARCHIVE).read_text()
                key = f"campaigns/c/root-{hashlib.sha256(manifest).hexdigest()}"
                archive = aws.objects[bucket, f"{key}.tar.zst"][0]

                # fetch restores the raw root beside the summaries, and the whole root then matches its manifest, as
                # it does when run again.
                for _ in range(2):
                    control_host.fetch(aws, "c", local)
                    self.assertEqual(sorted(summaries + raw), control_host.root_files(local))
                self.assertIn(f"restored campaign c's raw root from s3://{bucket}/{key}.tar.zst into {local}: 9 files",
                              printed.getvalue())
                # A finish again leaves the restored files in place.
                control_host.finish(aws, "c", local, Path("/keys/control-host"))
                self.assertEqual(sorted(summaries + raw), control_host.root_files(local))
                # A download that differs from the archive finish recorded is refused, and so is an archive holding
                # a member that would land outside the root or a manifest other than the one finish recorded, under
                # any name that reaches it.
                aws.objects[bucket, f"{key}.tar.zst"] = (archive[:-1], 0.0, None)
                with self.assertRaisesRegex(SystemExit, "differs from the archive raw-archive.tsv records"):
                    control_host.fetch(aws, "c", local)
                other_manifest = "holds a campaign-files.sha256 other than the one raw-archive.tsv records"
                for names, refusal in ((["../outside"], "cannot unpack .*'../outside' would be extracted"),
                                       (["./campaign-files.sha256"], other_manifest),
                                       (["/campaign-files.sha256"], other_manifest),
                                       ([("alias", control_host.MANIFEST), "alias"], other_manifest)):
                    crafted = Path(temporary) / "crafted.tar.zst"
                    with tarfile.open(crafted, "w:zst") as output:
                        for name in names:
                            if isinstance(name, tuple):
                                member = tarfile.TarInfo(name[0])
                                member.type, member.linkname = tarfile.LNKTYPE, name[1]
                                output.addfile(member)
                                continue
                            # tarfile's add strips a leading slash, so the member is named by hand.
                            member = output.gettarinfo(host / "candidates.tsv")
                            member.name = name
                            with (host / "candidates.tsv").open("rb") as source:
                                output.addfile(member, source)
                    aws.objects[bucket, f"{key}.tar.zst"] = (crafted.read_bytes(), 0.0, None)
                    (local / control_host.RAW_ARCHIVE).write_text(record.replace(hashlib.sha256(archive).hexdigest(),
                                                                                 control_host.sha256_file(crafted)))
                    with self.assertRaisesRegex(SystemExit, refusal):
                        control_host.fetch(aws, "c", local)
                self.assertFalse((Path(temporary) / "outside").exists())
                self.assertEqual(manifest, (local / control_host.MANIFEST).read_bytes())
                # A local root that no finish pulled is left alone, and fetch needs finish's record.
                (local / control_host.MANIFEST).unlink()
                with self.assertRaisesRegex(SystemExit, "holds files but no campaign-files.sha256"):
                    control_host.finish(aws, "c", local, Path("/keys/control-host"))
                with self.assertRaisesRegex(SystemExit, "has no raw-archive.tsv; run finish c into it first"):
                    control_host.fetch(aws, "c", Path(temporary) / "elsewhere")

    def test_the_host_archives_its_root_once_under_its_manifest(self):
        aws = FakeCloud()
        bucket = "regulator-benchmark-archive-123456789012-us-west-2"
        with tempfile.TemporaryDirectory() as temporary, \
                patch.object(control_host, "CAMPAIGN_ROOT", f"{temporary}/campaign"), macos_tar_omits_appledouble(), \
                contextlib.redirect_stdout(io.StringIO()):
            root = Path(temporary) / "campaign"
            (root / "a" / "primary").mkdir(parents=True)
            (root / "a" / "primary" / "accepted-units.tsv").write_text("unit\n")
            (root / "candidates.tsv").write_text("a\n")
            control_host.write_manifest(root)
            manifest = (root / control_host.MANIFEST).read_bytes()
            key = f"campaigns/c/root-{hashlib.sha256(manifest).hexdigest()}"
            # A root that differs from its manifest is never archived, nor is one tar cannot read whole, which the root
            # user always can.
            (root / "candidates.tsv").write_text("b\n")
            with self.assertRaisesRegex(SystemExit, "differs from its controller's campaign-files.sha256: changed "
                                                    "candidates.tsv$"):
                control_host.archive_root(aws, "c")
            (root / "candidates.tsv").write_text("a\n")
            if os.geteuid() != 0:
                (root / "unreadable").mkdir(mode=0)
                with self.assertRaisesRegex(SystemExit, "cannot archive campaign c's root to S3: .*'tar'"):
                    control_host.archive_root(aws, "c")
                (root / "unreadable").rmdir()
            self.assertEqual([], list(aws.objects))
            aws.calls.clear()
            control_host.archive_root(aws, "c")
            # The archive is the root through zstd, kept in Glacier Instant Retrieval with the manifest's SHA-256
            # and file count, and the manifest beside it records the archive's SHA-256 and size.
            archive = aws.objects[bucket, f"{key}.tar.zst"][0]
            self.assertEqual(({"manifest-sha256": key.rsplit("-", 1)[1], "file-count": "2"}, "GLACIER_IR"),
                             aws.streamed[bucket, f"{key}.tar.zst"])
            self.assertEqual(manifest, aws.objects[bucket, f"{key}.sha256"][0])
            recorded = ({"archive-sha256": hashlib.sha256(archive).hexdigest(), "archive-bytes": str(len(archive))},
                        "GLACIER_IR")
            self.assertEqual(recorded, aws.streamed[bucket, f"{key}.sha256"])
            with tarfile.open(fileobj=io.BytesIO(archive), mode="r:zst") as members:
                self.assertIn("./a/primary/accepted-units.tsv", members.getnames())
            # An archive already there is reused, and one whose manifest beside it was lost is read back as a stream
            # to record it again.
            control_host.archive_root(aws, "c")
            aws.delete("us-west-2", bucket, [f"{key}.sha256"])
            control_host.archive_root(aws, "c")
            self.assertEqual(recorded, aws.streamed[bucket, f"{key}.sha256"])
            self.assertEqual([f"{key}.tar.zst", f"{key}.sha256", f"{key}.sha256"],
                             [call[3] for call in aws.calls if call[0] == "upload_stream"])
            # An object at the key that is not this root's archive is refused, never overwritten.
            aws.streamed[bucket, f"{key}.tar.zst"] = ({"manifest-sha256": "0" * 64, "file-count": "2"}, "GLACIER_IR")
            with self.assertRaisesRegex(SystemExit, f"s3://{bucket}/{key}.tar.zst is not campaign c's root as its "
                                                    "campaign-files.sha256 lists it: .* is never overwritten"):
                control_host.archive_root(aws, "c")

    def test_user_data_and_units_agree_on_the_host_layout(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "user-data.sh"
            path.write_text(control_host.user_data("c", "vol-1", SSH_PUBLIC_KEY, "s3://bucket/inputs", "0" * 64,
                                                   "https://control.test"))
            subprocess.run(["bash", "-n", str(path)], check=True)
        user_data = control_host.USER_DATA.read_text()
        campaign = (CONTROL_HOST / "regulator-campaign@.service").read_text()
        lgtm = (CONTROL_HOST / "regulator-lgtm.service").read_text()
        # A first boot may be interrupted while unpacking the launch inputs or while git writes the checkout. The
        # next host on the volume then finishes them: git's stale locks and its index, which may be cut short, go; a
        # checkout git cannot read is made again; and the commit is checked out over whatever part of it was.
        self.assertIn('-C "${INPUTS}.new"\n    mv -T "${INPUTS}.new" "${INPUTS}"\n', user_data)
        self.assertIn('rm -f "${CHECKOUT}"/.git/*.lock "${CHECKOUT}/.git/index"\n'
                      'if ! sudo -u ec2-user git -C "${CHECKOUT}" rev-parse --git-dir > /dev/null 2>&1; then\n'
                      '    rm -rf "${CHECKOUT}"\n', user_data)
        self.assertIn('git -C "${CHECKOUT}" remote get-url origin', user_data)
        self.assertIn('git -C "${CHECKOUT}" checkout -q -f --detach', user_data)
        # The controller unit runs the recorded command from the volume, with the environment user data built, and
        # leaves a campaign that ended with failed phases ended.
        venv = re.search(r"^VENV=(\S+)$", user_data, re.MULTILINE)[1]
        self.assertIn(f"\nExecStart={venv}/bin/python tools/re2-benchmark/baseline/run-campaign.py "
                      "$CONTROLLER_ARGUMENTS\n", campaign)
        self.assertIn(f"\nEnvironmentFile={control_host.INPUTS}/controller.env\n", campaign)
        self.assertIn(f"\nWorkingDirectory={control_host.INPUTS}/checkout\n", campaign)
        # finish runs its step on the host the same way.
        self.assertEqual((f"{venv}/bin/python", f"{control_host.INPUTS}/checkout/tools/re2-benchmark/baseline/"
                                                "run-campaign.py"),
                         (control_host.HOST_PYTHON, control_host.HOST_RUN_CAMPAIGN))
        self.assertIn(f"\nRestartPreventExitStatus={control_host.ENDED_EXIT}\n", campaign)
        # The controller exports to the collector's OTLP/HTTP port, which answers only the host itself.
        self.assertIn("\nEnvironment=OTEL_EXPORTER_OTLP_ENDPOINT=http://127.0.0.1:4318\n", campaign)
        self.assertIn('systemctl enable --now "regulator-campaign@${CAMPAIGN}.service"', user_data)
        # sshd listens on the one port the subnet router forwards, and the console lists its keys' fingerprints for
        # the workstation to trust them by, before the slow installs.
        self.assertLess(user_data.index("Port 443"), user_data.index("dnf install -y docker"))
        self.assertLess(user_data.index("END SSH HOST KEY FINGERPRINTS"), user_data.index("dnf install -y docker"))
        # The host keeps Pacific time, which the controller's events and status over ssh print.
        self.assertIn("\ntimedatectl set-timezone America/Los_Angeles\n", user_data)
        # The campaign root records Grafana's URL for the status command.
        self.assertIn(f'> "${{MOUNT}}/campaign/{control_host.GRAFANA_URL_FILE}"', user_data)
        # Grafana answers the load balancer on port 3000 with anonymous access off and builds its links from the
        # load balancer's URL, OTLP answers only the host itself, the image is pinned, and the dashboards' provider
        # reads where the unit mounts them.
        self.assertEqual(["-p 3000:3000", "-p 127.0.0.1:4317:4317", "-p 127.0.0.1:4318:4318"],
                         re.findall(r"-p \S+", lgtm))
        self.assertIn("-e GF_AUTH_ANONYMOUS_ENABLED=false", lgtm)
        self.assertIn("-e GF_SERVER_ROOT_URL", lgtm)
        self.assertIn('GF_SERVER_ROOT_URL=%s\\n\' "${password}" "${GRAFANA_URL}"', user_data)
        self.assertRegex(lgtm, r"grafana/otel-lgtm@sha256:[0-9a-f]{64}\n")
        provider = re.search(r"^      path: (\S+)$", (CONTROL_HOST / "grafana" / "dashboards.yaml").read_text(),
                             re.MULTILINE)[1]
        self.assertIn(f"/aws/control-host/grafana:{provider}:ro", lgtm)

    def test_dashboards_query_only_what_the_controller_exports(self):
        # Prometheus names each counter with _total.
        exported = set(telemetry.GAUGES) | {f"{name}_total" for name in telemetry.COUNTERS}
        paths = sorted((CONTROL_HOST / "grafana").glob("*.json"))
        self.assertEqual(["fleet.json", "health.json", "spend.json"], [path.name for path in paths])
        for path in paths:
            with self.subTest(dashboard=path.name):
                panels = json.loads(path.read_text())["panels"]
                # The monitor's runbook finds each panel by its title.
                titles = [panel["title"] for panel in panels]
                self.assertEqual(sorted(set(titles)), sorted(titles))
                for panel in panels:
                    for target in panel["targets"]:
                        # Each query reads a datasource otel-lgtm provisions, and each metric one the controller
                        # exports.
                        self.assertIn(target["datasource"]["uid"], ("prometheus", "loki", "tempo"))
                        self.assertLessEqual(set(re.findall(r"\bregulator_[a-z_]+", target.get("expr", ""))),
                                             exported, panel["title"])


if __name__ == "__main__":
    unittest.main()
