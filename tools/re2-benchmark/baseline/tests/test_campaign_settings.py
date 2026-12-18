import copy
import csv
from pathlib import Path
import tempfile
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).parents[1]))
import test_offline  # noqa: E402
import campaign_settings
from campaign_settings import CampaignSettings, SettingsError
from test_fleet_budget import SETTINGS, seed_settings


class TestCampaignSettings(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)

    def events(self):
        with (self.root / campaign_settings.EVENTS).open(newline="") as input_file:
            return [(row["version"], row["actor"], row["change"])
                    for row in csv.DictReader(input_file, delimiter="\t")]

    def test_each_change_takes_the_next_version_and_records_its_actor(self):
        settings = seed_settings(self.root)
        self.assertEqual((1, None, None, {"initial": 10, "max": 50, "size": 10}),
                         (settings.current["version"], settings.current["spending_stop"], settings.current["stop"],
                          settings.current["boot_window"]))
        self.assertEqual({"max_hosts": 368, "max_usd": 150, "regions": ["us-west-2"]}, settings.current["authorized"])
        # A restart seeds nothing: the campaign keeps the settings it runs under.
        CampaignSettings.seed(self.root, {**SETTINGS, "max_hosts": 1})
        other = CampaignSettings(self.root)
        other.change("monitor", "max_hosts 368 to 200", lambda current: current.update(max_hosts=200))
        # A change that changes nothing records nothing.
        other.change("monitor", "max_hosts 200 to 200", lambda current: current.update(max_hosts=200))
        self.assertEqual((2, 200), (settings.reload()["version"], settings.current["max_hosts"]))
        # A change the settings could not run under is refused whole, as is one naming no actor.
        for change, update, refusal in (
                ("max_usd to nothing", lambda current: current.update(max_usd=0, max_hosts=1), "max_usd"),
                ("phases to a list", lambda current: current.update(phases=[]), "phases"),
                ("a/primary to nothing", lambda current: current["phases"].update({"a/primary": None}), "a/primary")):
            with self.subTest(change=change), \
                    self.assertRaisesRegex(SettingsError, f"invalid campaign settings: {refusal}"):
                other.change("dain", change, update)
        with self.assertRaisesRegex(SettingsError, "actor"):
            other.change("someone", "max_hosts 200 to 1", lambda current: current.update(max_hosts=1))
        self.assertEqual((2, 200), (settings.reload()["version"], settings.current["max_hosts"]))
        self.assertEqual([("1", "dain", "seed"), ("2", "monitor", "max_hosts 368 to 200")], self.events())

    def test_a_change_takes_effect_only_with_its_event(self):
        settings = seed_settings(self.root)
        change = ("monitor", "max_hosts 368 to 200", lambda current: current.update(max_hosts=200))
        # A change whose event could not be recorded never took effect, and its retry records it. Its staged file's
        # name was durable before its event was recorded.
        with patch.object(campaign_settings, "append_ledger", side_effect=OSError("disk full")), \
                patch.object(campaign_settings, "fsync_directory") as synced, self.assertRaises(OSError):
            settings.change(*change)
        synced.assert_called_once_with(self.root)
        self.assertEqual(368, settings.reload()["max_hosts"])
        settings.change(*change)
        self.assertEqual((2, 200), (settings.reload()["version"], settings.current["max_hosts"]))
        # A change interrupted once its event was recorded takes effect at the next reload, and its retry changes
        # nothing more. While its events cannot be read, it stays staged and no other change is made, since another
        # would take its version.
        with patch.object(campaign_settings.os, "replace", side_effect=OSError("interrupted")), \
                self.assertRaises(OSError):
            settings.change("monitor", "max_hosts 200 to 100", lambda current: current.update(max_hosts=100))
        with patch.object(campaign_settings, "ledger_rows", side_effect=OSError("I/O error")):
            for attempt in (settings.reload, lambda: settings.change(
                    "dain", "max_usd to 100", lambda current: current.update(max_usd=100))):
                with self.assertRaisesRegex(SettingsError, "cannot finish the campaign settings change staged"):
                    attempt()
        self.assertEqual((3, 100), (settings.reload()["version"], settings.current["max_hosts"]))
        settings.change("monitor", "max_hosts 200 to 100", lambda current: current.update(max_hosts=100))
        self.assertEqual((3, 100), (settings.reload()["version"], settings.current["max_hosts"]))
        self.assertEqual([("1", "dain", "seed"), ("2", "monitor", "max_hosts 368 to 200"),
                          ("3", "monitor", "max_hosts 200 to 100")], self.events())

    def test_the_monitor_stays_within_its_authority(self):
        settings = seed_settings(self.root, max_hosts=100, max_hosts_per_platform=50, max_usd=60)
        settings.change("dain", "authorize", lambda current: current["authorized"].update(
            max_hosts=200, max_usd=100, regions=["us-west-2", "us-east-2"]))
        settings.change("controller", "a/primary paused: bad marker", lambda current: current["phases"].update(
            {"a/primary": {"state": "paused", "share": "auto", "by": "controller", "reason": "bad marker"}}))
        east = {"bucket": "east", "max_vcpus": 64}
        for update, refusal in (
                (lambda current: current.update(max_hosts=201), "max_hosts only within"),
                (lambda current: current.update(max_hosts_per_platform=201), "max_hosts_per_platform only within"),
                (lambda current: current.update(max_usd=101), "max_usd only within"),
                (lambda current: current.update(max_machine_hours=1501), "max_machine_hours only within"),
                (lambda current: current["regions"].update({"eu-west-1": east}), "not eu-west-1"),
                (lambda current: current["authorized"].update(max_usd=1), "only dain changes the authorized"),
                (lambda current: current["hourly_rates"]["r8i.large"].update(spot=0.07),
                 "only dain changes the hourly rates"),
                # The monitor resumes a phase the controller paused only to running; it never ends or drains one.
                (lambda current: current["phases"].update({"a/primary": {"state": "complete", "share": "auto"}}),
                 "only resumes a/primary to running, not to complete")):
            with self.subTest(refusal=refusal), self.assertRaisesRegex(SettingsError, refusal):
                settings.change("monitor", refusal, update)
        # Within the envelope the monitor raises hosts, spending, and an authorized region's vCPUs, and adds one;
        # it may lower any limit, and only the operator changes the envelope itself.
        settings.change("monitor", "raise", lambda current: (
            current.update(max_hosts=200, max_hosts_per_platform=200, max_usd=100, max_machine_hours=1000),
            current["regions"].update({"us-east-2": east}), current["regions"]["us-west-2"].update(max_vcpus=900)))
        with self.assertRaisesRegex(SettingsError, "only dain"):
            settings.change("controller", "authorize", lambda current: current["authorized"].update(max_hosts=1))
        self.assertEqual(["dain", "dain", "controller", "monitor"], [actor for _, actor, _ in self.events()])

    def test_settings_the_controller_could_not_run_under_are_refused(self):
        on_demand = copy.deepcopy(SETTINGS)
        on_demand["regions"]["us-west-2"]["on_demand_max_vcpus"] = 8
        for rates in on_demand["hourly_rates"].values():
            rates["on_demand_total"] = 2 * rates["total"]
        campaign_settings.seeded(on_demand)
        region = SETTINGS["regions"]["us-west-2"]
        # OpenTelemetry exports an integer setting as a signed 64-bit number, so 2 ** 63 is one past the largest.
        invalid = {"max_hosts": [0, True, 1.5, None, 2 ** 63],
                   "max_hosts_per_platform": [0, -1],
                   "max_machine_hours": [0, -1, True, float("inf"), float("nan")],
                   "max_usd": [0, -1, True, float("inf"), float("nan"), 10 ** 19, 10 ** 400],
                   "regions": [[], {}, {"bad region": region}, {"us-west-2": {**region, "max_vcpus": 0}},
                               {"us-west-2": {"max_vcpus": 8}}, {"us-west-2": {**region, "on_demand_max_vcpus": 0}},
                               {"us-west-2": {**region, "vcpus": 8}}],
                   "platform_regions": [{"r8i": []}, {"r8i": ["eu-west-1"]}, {"r8i": ["us-west-2", "us-west-2"]},
                                        {"r8i": [["us-west-2"]]}],
                   "purchase": [{"r8i": "cheapest"}, {"r8i": ["spot"]}],
                   "hourly_rates": [{}, {"r8i.huge": {"spot": 0.1, "total": 0.2}},
                                    {"r8i.large": {"spot": 0.2, "total": 0.1}}],
                   "phases": [{"a/primary": {"state": "sleeping", "share": "auto"}},
                              {"a/primary": {"state": "running", "share": 0}},
                              {"a/primary": {"state": "paused", "share": "auto", "reason": "bad AMI"}},
                              {"a/primary": {"state": "draining", "share": "auto", "by": "someone"}},
                              {"a/primary": {"state": "running", "share": "auto", "since": 0}},
                              {"a/primary": {"state": "running", "share": "auto", "since": "now"}},
                              {"a/primary": {"state": "running", "share": "auto", "paused_seconds": -1}},
                              {"a/primary": {"state": "running", "share": "auto", "paused_seconds": True}}],
                   "boot_window": [{"initial": 4, "max": 50}, {"initial": 20, "max": 10}],
                   "spending_stop": [{"by": "someone", "at": 1, "reason": "leak"}, {"by": "dain", "at": 1}],
                   "authorized": [{"max_hosts": 1, "max_usd": 1}],
                   "launch_interval": [0]}
        for name, values in invalid.items():
            for value in values:
                with self.subTest(name=name, value=value), self.assertRaises(SettingsError):
                    campaign_settings.seeded({**SETTINGS, name: value})
        # Settings allowing On-Demand anywhere price every worker type's On-Demand hour.
        del on_demand["hourly_rates"]["r8i.large"]["on_demand_total"]
        with self.assertRaisesRegex(SettingsError, "r8i.large hourly price"):
            campaign_settings.seeded(on_demand)


if __name__ == "__main__":
    unittest.main()
