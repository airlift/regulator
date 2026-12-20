import copy
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


BASELINE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BASELINE))
import row_protocol  # noqa: E402
import work_units  # noqa: E402

ISO_DATE_COUNT = "trino-operations/everyday/isoDate/count/"


def holding(units, row_id):
    return next(unit for unit in units if row_id in unit["owned"])


class TestWorkUnits(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.units = work_units.generate_from(BASELINE)
        cls.manifest_rows = row_protocol.read_tsv(BASELINE / "rows.tsv")
        cls.protocols = row_protocol.load(BASELINE / "row-protocol.tsv")

    def test_generator_writes_the_tables_and_summarizes_each_shard(self):
        with tempfile.TemporaryDirectory() as temporary:
            result = subprocess.run(
                [sys.executable, BASELINE / "generate-units.py", "--output-directory", temporary],
                check=True, capture_output=True, text=True)
            self.assertEqual(sorted(work_units.TABLES), sorted(path.name for path in Path(temporary).iterdir()))
        # Each shard's unit minutes, by their smallest, median and largest unit, and its measured groups.
        self.assertIn("like-dfa-single-use\t1\t13.0\t13.0\t13.0\t13.0\t1\n", result.stdout)
        self.assertIn("trino-operations\t8\t12.3\t12.4\t13.3\t99.9\t8\n", result.stdout)

    def test_groups_partition_each_unit_and_keep_what_is_measured_together(self):
        by_id = {row["row_id"]: row for row in self.manifest_rows}
        group_of = {}
        for unit in self.units:
            self.assertEqual(sorted(unit["owned"]),
                             sorted(row_id for group in unit["groups"] for row_id in group["owned"]))
            for group in unit["groups"]:
                group_of.update(dict.fromkeys(group["owned"], (unit["unit_id"], group["group_id"])))
                # A group fills the minimum unless it is its unit's only one.
                self.assertTrue(len(unit["groups"]) == 1 or group["estimated_seconds"] >= work_units.GROUP_SECONDS)
        together = [[candidate["row_id"], *(row["row_id"] for row in comparators)]
                    for _, candidate, _, comparators in row_protocol.comparison_specs(self.manifest_rows)]
        together += [[row["row_id"] for row, _ in points]
                     for _, points in row_protocol.identify_scaling_groups(self.manifest_rows).values()]
        logical = {}
        for row in self.manifest_rows:
            logical.setdefault(row_protocol.logical_row_id(row), []).append(row["row_id"])
        together += logical.values()
        for unit in self.units:
            together += [[row["row_id"] for _, rows in methods for row in rows]
                         for _, methods in work_units.launches([by_id[row_id] for row_id in unit["owned"]],
                                                               self.protocols)]
        for row_ids in together:
            self.assertEqual(1, len({group_of[row_id] for row_id in row_ids}), row_ids[0])

    def test_packer_charges_each_group_its_setup(self):
        # Two independent groups that measure for 350 seconds fit a unit's budget with one setup charge, but each
        # group repeats its setup, so they run as two units.
        atoms = [work_units.Atom(["a"]), work_units.Atom(["b"])]
        self.assertLessEqual(2 * 350 + work_units.unit_cost.GROUP_OVERHEAD_SECONDS, work_units.UNIT_SECONDS)
        with patch.object(work_units.unit_cost, "estimate", lambda rows, protocols, representative_count: 350), \
                patch.object(work_units, "launches", lambda rows, protocols: []):
            packed = work_units.pack(atoms, lambda unit: work_units.unit_seconds(
                unit, atoms, {"a": {}, "b": {}}, {}, {}))
        self.assertEqual([["a"], ["b"]], [unit.owned for unit, _ in packed])

    def test_a_method_holding_a_value_jmh_cannot_select_is_never_split(self):
        rows = [{"parameters": f"pattern={pattern};size={size}"} for pattern in ("a,b", "c") for size in ("1", "2")]
        self.assertIsNone(work_units.split_axis(rows, set()))

    def test_check_rejects_a_comparison_split_across_units(self):
        units = copy.deepcopy(self.units)
        source = holding(units, ISO_DATE_COUNT + "joni")
        target = next(unit for unit in units if unit["shard_id"] == "trino-operations" and unit is not source)
        for rows in (source["owned"], source["groups"][0]["owned"]):
            rows.remove(ISO_DATE_COUNT + "joni")
        for rows in (target["owned"], target["groups"][0]["owned"]):
            rows.append(ISO_DATE_COUNT + "joni")
        with self.assertRaisesRegex(ValueError, "not measured beside its joni comparator"):
            work_units.check(units, self.manifest_rows, self.protocols)

    def test_check_rejects_malformed_groups(self):
        # Baseline units hold one group each, so the comparison's unit becomes two groups that each measure for the
        # minimum beside their setup: the comparison's own rows, then the rest.
        units = copy.deepcopy(self.units)
        unit = holding(units, ISO_DATE_COUNT + "joni")
        first = [row_id for row_id in unit["owned"] if row_id.startswith(ISO_DATE_COUNT)]
        seconds = work_units.GROUP_SECONDS + work_units.unit_cost.GROUP_OVERHEAD_SECONDS
        unit["groups"] = [work_units.measured_group(group_id, rows, unit["representatives"], seconds)
                          for group_id, rows in enumerate(
                              (first, [row_id for row_id in unit["owned"] if row_id not in first]), 1)]
        work_units.check(units, self.manifest_rows, self.protocols)

        def drop_row(groups):
            groups[0]["owned"].remove(ISO_DATE_COUNT + "joni")

        def shorten(groups):
            # Setup is not measurement, so a group that measures for a second less is short beside it.
            groups[1]["estimated_seconds"] = seconds - 1

        def split_comparison(groups):
            drop_row(groups)
            groups[1]["owned"].append(ISO_DATE_COUNT + "joni")

        for change, message in ((drop_row, "groups do not partition its rows"),
                                (shorten, f"group 2 is under {work_units.GROUP_SECONDS} seconds"),
                                (split_comparison, "not measured beside its joni comparator")):
            changed = copy.deepcopy(units)
            change(holding(changed, ISO_DATE_COUNT + "joni")["groups"])
            with self.subTest(change.__name__), self.assertRaisesRegex(ValueError, message):
                work_units.check(changed, self.manifest_rows, self.protocols)

if __name__ == "__main__":
    unittest.main()
