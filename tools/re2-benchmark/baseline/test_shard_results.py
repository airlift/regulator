#!/usr/bin/env python3

import csv
import importlib.util
import json
import re
import shlex
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace


SOURCE = Path(__file__).with_name("shard_results.py")
MANIFEST = Path(__file__).with_name("rows.tsv")
sys.path.insert(0, str(SOURCE.parent))
SPECIFICATION = importlib.util.spec_from_file_location("shard_results", SOURCE)
SHARD_RESULTS = importlib.util.module_from_spec(SPECIFICATION)
SPECIFICATION.loader.exec_module(SHARD_RESULTS)
import row_protocol as ROW_PROTOCOL  # noqa: E402
import unit_session as UNIT_SESSION  # noqa: E402
import work_units as WORK_UNITS  # noqa: E402
with SOURCE.with_name("shard-dispatch.tsv").open(newline="", encoding="utf-8") as dispatch_file:
    DISPATCH = {row["shard_id"]: row for row in csv.DictReader(dispatch_file, delimiter="\t")}


def shell_function(source, name):
    """Returns one function definition from a shell script's source."""
    start = source.index(f"\n{name}()\n") + 1
    return source[start:source.index("\n}\n", start) + 3]


def run_shard_handler(shard, route, replica, joni_order="forward"):
    """Runs a route's measurement handler with its JMH calls and normalization intercepted.

    Returns each handler JMH call as (runner, filter, parameters, time unit, output), where the
    runner is processes or forks, and each normalization call as its argument list. A native
    comparator's call is (native, its operation as a filter, its parameters, its capture group and
    protocol flags, output), at the frozen qualification protocol of its row; the nth native
    workload of a specialized shard captures group n, and a uap-core row names its rules and texts
    files, relative to the result directory, in place of a group.
    """
    source = SOURCE.with_name("run-shard.sh").read_text(encoding="utf-8")

    def block(marker):
        start = source.index(marker)
        return source[start:source.index("\nfi\n", start) + 4]

    dispatch = DISPATCH[shard]
    route_column = route.replace("-", "_")
    handler = dispatch[f"{route_column}_handler"]
    with tempfile.TemporaryDirectory() as temporary_directory:
        root = Path(temporary_directory)
        for directory in ("raw", "logs", "normalized"):
            (root / directory).mkdir()
        subprocess.run([str(SOURCE), "expected", "--manifest", str(MANIFEST), "--shard", shard, "--systems",
                        dispatch[f"{route_column}_systems"], "--output", str(root / "expected-rows.tsv")], check=True)
        manifest = SHARD_RESULTS.load_manifest(MANIFEST)
        shard_rows = [row for row in manifest if row["shard_id"] == shard]
        expected = SHARD_RESULTS.load_manifest(root / "expected-rows.tsv")
        SHARD_RESULTS.write_tsv(root / "jmh-selectors.tsv", UNIT_SESSION.SELECTOR_FIELDS, UNIT_SESSION.selectors(
            expected, shard_rows, ROW_PROTOCOL.load(MANIFEST.with_name("row-protocol.tsv")), "qualification", {}))
        (root / "native").mkdir()
        native_rows = [row for row in shard_rows if row["system"] in ROW_PROTOCOL.NATIVE_SYSTEMS]
        (root / "native" / "workloads.tsv").write_text("".join(
            f"{row['parameters'].removeprefix('workload=')}\t{row['benchmark']}\t{group}\n"
            for group, row in enumerate(native_rows, 1)))
        # The uap-core inputs list each rule set and operation as UapCoreNativeInputs writes them.
        (root / "generated" / "uap-core").mkdir(parents=True)
        (root / "generated" / "uap-core" / "workloads.tsv").write_text("".join(
            f"{rule_set}\t{operation}\t{rule_set}-{section}.rules\t{texts}\t-\n"
            for rule_set in ("as-written", "simplified")
            for operation, section, texts in UAP_CORE_OPERATIONS))
        functions = [shell_function(source, name) for name in (
            "run_jmh", "run_jmh_per_workload", "run_ordered_comparison", "run_regulator_candidate",
            "run_forked_comparator", "run_regulator_candidates", "run_trino_operations_shard",
            "prepare_specialized_comparator", "window_seconds", "run_native_row", "normalize_native_rows",
            "run_specialized_native", "run_specialized_patterns_shard", "prepare_uap_core_comparator", "run_uap_core_native",
            "run_uap_core_shard", "run_trino_like_system", "run_trino_like_shard")]
        # The comparator's runner and inputs are already in place, and its verifiers pass.
        preparation = []
        if handler == "specialized-patterns" and route == "native-access":
            preparation = ["prepare_specialized_native() { :; }", "prepare_specialized_comparator"]
        elif handler == "uap-core" and route == "native-access":
            preparation = [
                "run_semantic_verifier() { :; }", "prepare_uap_core_native() { :; }", "prepare_pinned_trino() { :; }",
                f"semantic_log={shlex.quote(str(root / 'semantic.log'))}",
                "echo 'Verified 7370 uap-core Joni parses over 2 rule sets against Regulator' > \"${semantic_log}\"",
                "prepare_uap_core_comparator"]
        recorder = (
            "    local runner=$1 filter=$3 output=$4 parameters=() unit=-\n"
            "    shift 4\n"
            "    while (($#)); do\n"
            "        case $1 in\n"
            "            -p) parameters+=(\"$2\"); shift ;;\n"
            "            -tu) unit=$2; shift ;;\n"
            "        esac\n"
            "        shift\n"
            "    done\n"
            "    printf '%s\\t%s\\t%s\\t%s\\t%s\\n' \"${runner}\" \"${filter}\" \"${parameters[*]}\" \"${unit}\" \"${output##*/}\" \\\n"
            "        >> \"${RESULT_DIR}/launches.tsv\"\n")
        # A specialized runner reads <input> <operation> <group>; a uap-core runner <rules> <texts> <operation>.
        native_recorder = (
            "    shift 2\n"
            "    local operation=$4 group=$5\n"
            "    if [[ $2 == --uap ]]; then operation=$5 group=\"${3#\"${RESULT_DIR}\"/} ${4#\"${RESULT_DIR}\"/}\"; fi\n"
            "    shift 5\n"
            "    printf 'native\\t^%s$\\t%s\\t%s\\t%s\\n' \"${operation}\" \"${5#--benchmark_context=parameter.}\" \\\n"
            "        \"group ${group} ${*:1:4}\" \"${7##*/}\" >> \"${RESULT_DIR}/launches.tsv\"\n")
        script = "\n".join([
            "set -euo pipefail",
            f"SHARD_ID={shard} ROUTE={route} CAMPAIGN_REPLICA_ID={replica} RESULT_DIR={shlex.quote(str(root))}",
            f"systems={dispatch[f'{route_column}_systems']} SELECTION_MANIFEST={shlex.quote(str(MANIFEST))}",
            f"RESULT_TOOL={shlex.quote(str(SOURCE))} JONI_COMPARATOR_ORDER={joni_order}",
            "CLASSPATH=regulator SPECIAL_CLASSPATH=special PINNED_TRINO_CLASSPATH=pinned",
            f"UNIT_TOOL={shlex.quote(str(SOURCE.with_name('unit_session.py')))} CPU_LIST=0 handler={handler}",
            f"NATIVE_RUNNER=runner NATIVE_INPUT_DIR={shlex.quote(str(root / 'native'))}",
            "secondary_metric_arguments=() mixed_process_arguments=() forked_process_arguments=()",
            "precision_arguments=() normalized_files=()",
            block("JMH_SUITE_ORDER=forward\n"), block("jmh_invocation_per_workload=false\n"),
            "record_jmh_call() {", recorder, "}",
            "run_jmh_with_classpath() { record_jmh_call processes \"$@\"; }",
            "run_forked_jmh_with_classpath() { record_jmh_call forks \"$@\"; }",
            "taskset() {", native_recorder, "}",
            "set_jmh_input_files() { JMH_INPUT_FILES=(\"$1\"); }",
            "python3() {",
            "    if [[ $2 == normalize-* ]]; then",
            "        printf '%s\\x1f' \"$@\" >> \"${RESULT_DIR}/normalizations.txt\"",
            "        printf '\\n' >> \"${RESULT_DIR}/normalizations.txt\"",
            "    else",
            "        command python3 \"$@\"",
            "    fi",
            "}",
            *functions,
            *preparation,
            f"run_{handler.replace('-', '_')}_shard",
        ])
        subprocess.run(["bash"], input=script, text=True, capture_output=True, check=True)
        launches = [tuple(line.split("\t")) for line in (root / "launches.tsv").read_text().splitlines()]
        normalizations = [line.split("\x1f")[:-1] for line in (root / "normalizations.txt").read_text().splitlines()]
    return launches, normalizations


# Each uap-core operation, its section's rules file, and its texts file, as UapCoreNativeInputs lists them.
UAP_CORE_OPERATIONS = (
    ("browser-parse", "browser", "test-ua.texts"), ("os-parse", "os", "test-os.texts"),
    ("os-parse-ua", "os", "test-ua.texts"), ("browser-build", "browser", "-"), ("os-build", "os", "-"))


def argument_values(arguments, name):
    """Returns the values following one argument of a recorded command line."""
    start = arguments.index(name) + 1
    end = next((index for index in range(start, len(arguments)) if arguments[index].startswith("--")), len(arguments))
    return arguments[start:end]


class TestShardResults(unittest.TestCase):
    def assertEachWorkloadLaunches(self, expected, launches, normalizations):
        """Checks the launches against expected (system, launch) pairs, and that each system's
        normalization reads exactly its own launches' results."""
        self.assertEqual([launch for _, launch in expected], [launch[:4] for launch in launches])
        self.assertEqual(len(launches), len({launch[4] for launch in launches}))
        outputs = {}
        for (system, _), launch in zip(expected, launches):
            outputs.setdefault(system, []).append(launch[4])
        self.assertEqual(list(outputs), [argument_values(arguments, "--system")[0] for arguments in normalizations])
        for arguments in normalizations:
            system = argument_values(arguments, "--system")[0]
            self.assertEqual(sorted(outputs[system]), sorted(Path(path).name for path in argument_values(arguments, "--input")))

    def testSpecializedPatternsRunEachWorkloadInItsOwnInvocation(self):
        candidates = ("regulator-native-access", "regulator-regular-engine-native-access", "regulator-generated-native-access")
        manifest = SHARD_RESULTS.load_manifest(MANIFEST)

        def launches_of(shard, system, reverse):
            rows = [row for row in manifest if row["shard_id"] == shard and row["system"] == system]
            if system in ROW_PROTOCOL.NATIVE_SYSTEMS:
                # A native comparator runs each workload with its capture group and asks for a ten-second
                # minimum warmup, a one-second minimum time, and ten repetitions, never as a dry run.
                runner = "native"
                units = [f"group {group} --benchmark_min_warmup_time=10 --benchmark_min_time=1s "
                         "--benchmark_repetitions=10 --benchmark_dry_run=false" for group in range(1, len(rows) + 1)]
            else:
                runner = "forks" if system in ROW_PROTOCOL.FORKED_SYSTEMS else "processes"
                units = ["-"] * len(rows)
            launches = [
                (system, (runner, "^" + row["benchmark"].replace(".", "\\.") + "$",
                          row["parameters"].replace(";", " "), unit))
                for row, unit in zip(rows, units)]
            return launches[::-1] if reverse else launches

        # Even replicas reverse the Regulator variants and their workloads. The comparator keeps its
        # workload order, and JONI_COMPARATOR_ORDER places it after or before every variant.
        shards = [shard for shard in DISPATCH if "-specialized-patterns-" in shard]
        self.assertIn("java-specialized-patterns-a", shards)
        for shard in shards:
            comparator = next(row["comparator"] for row in manifest if row["shard_id"] == shard)
            for replica, joni_order in ((1, "forward"), (2, "forward"), (1, "reverse")):
                with self.subTest(shard=shard, replica=replica, joni_order=joni_order):
                    launches, normalizations = run_shard_handler(shard, "native-access", replica, joni_order)

                    reverse = replica % 2 == 0
                    variants = [
                        launch for system in (candidates[::-1] if reverse else candidates)
                        for launch in launches_of(shard, system, reverse)]
                    comparison = launches_of(shard, comparator, False)
                    expected = comparison + variants if joni_order == "reverse" else variants + comparison
                    self.assertEachWorkloadLaunches(expected, launches, normalizations)
                    for arguments in normalizations:
                        if arguments[1] == "normalize-native":
                            self.assertEqual(["10"], argument_values(arguments, "--expected-repetitions"))

    def testUapCoreRunsEachRowInItsOwnInvocation(self):
        manifest = SHARD_RESULTS.load_manifest(MANIFEST)
        inputs = {operation: (section, texts) for operation, section, texts in UAP_CORE_OPERATIONS}

        def native_inputs(row):
            rule_set = row["row_id"].split("/")[1]
            section, texts = inputs[row["benchmark"]]
            return (f"generated/uap-core/{rule_set}-{section}.rules "
                    + ("-" if texts == "-" else f"generated/uap-core/{texts}"))

        def launches_of(shard, system, reverse):
            rows = [row for row in manifest if row["shard_id"] == shard and row["system"] == system]
            if system in ROW_PROTOCOL.NATIVE_SYSTEMS:
                # A native comparator runs each row over its rule set's rules and its operation's texts at the
                # frozen protocol, never as a dry run.
                launches = [(system, ("native", f"^{row['benchmark']}$", row["parameters"],
                                      f"group {native_inputs(row)} --benchmark_min_warmup_time=10 "
                                      "--benchmark_min_time=1s --benchmark_repetitions=10 --benchmark_dry_run=false"))
                            for row in rows]
            else:
                runner = "forks" if system in ROW_PROTOCOL.FORKED_SYSTEMS else "processes"
                launches = [(system, (runner, "^" + row["benchmark"].replace(".", "\\.") + "$", row["parameters"], "-"))
                            for row in rows]
            return launches[::-1] if reverse else launches

        shards = [shard for shard, row in DISPATCH.items() if row["native_access_handler"] == "uap-core"]
        self.assertEqual({"re2-uap-core", "rust-uap-core", "java-uap-core", "trino-uap-core"}, set(shards))
        for shard in shards:
            comparator = next(row["comparator"] for row in manifest if row["shard_id"] == shard)
            for route in ("native-access", "object-row"):
                candidates = [system for system in DISPATCH[shard][f"{route.replace('-', '_')}_systems"].split(",")
                              if system.startswith("regulator")]
                for replica, joni_order in ((1, "forward"), (2, "forward"), (1, "reverse")):
                    with self.subTest(shard=shard, route=route, replica=replica, joni_order=joni_order):
                        launches, normalizations = run_shard_handler(shard, route, replica, joni_order)

                        # Even replicas reverse the Regulator systems and their rows; only the native-access route
                        # measures the comparator, in its forward row order.
                        reverse = replica % 2 == 0
                        expected = [launch for system in (candidates[::-1] if reverse else candidates)
                                    for launch in launches_of(shard, system, reverse)]
                        if route == "native-access":
                            comparison = launches_of(shard, comparator, False)
                            expected = comparison + expected if joni_order == "reverse" else expected + comparison
                        self.assertEachWorkloadLaunches(expected, launches, normalizations)
                        for arguments in normalizations:
                            if arguments[1] == "normalize-native":
                                self.assertEqual(["10"], argument_values(arguments, "--expected-repetitions"))

    def testTrinoOperationsKeepsOneInvocationPerSystemOnEveryReplica(self):
        for replica in (1, 2):
            with self.subTest(replica=replica):
                launches, normalizations = run_shard_handler("trino-operations", "native-access", replica)

                self.assertEqual(
                    ["trino-operations-regulator-native-access.json", "trino-operations-joni.json"],
                    [launch[4] for launch in launches])
                self.assertEqual({""}, {launch[2] for launch in launches})
                self.assertEqual(
                    ["regulator-native-access", "joni"],
                    [argument_values(arguments, "--system")[0] for arguments in normalizations])

    def testEveryLikeShardNormalizesItsOwnManifestRows(self):
        manifest = SHARD_RESULTS.load_manifest(MANIFEST)
        shards = [shard for shard, row in DISPATCH.items() if row["native_access_handler"] == "trino-like"]
        self.assertIn("trino-like-specialized", shards)
        for shard in shards:
            with self.subTest(shard=shard):
                _, normalizations = run_shard_handler(shard, "native-access", 1)

                self.assertEqual(
                    {(row["system"], row["suite"]) for row in manifest if row["shard_id"] == shard},
                    {(argument_values(arguments, "--system")[0], argument_values(arguments, "--suite")[0])
                     for arguments in normalizations})
                benchmark_class = (
                    "io.airlift.regulator.BenchmarkTrinoLikeTpch" if shard == "trino-like-specialized"
                    else "io.airlift.regulator.benchmark.BenchmarkTrinoLike")
                for arguments in normalizations:
                    self.assertEqual([shard], argument_values(arguments, "--shard"))
                    self.assertEqual([benchmark_class], argument_values(arguments, "--benchmark-class"))

    def testSpecializedLikeRunsEachWorkloadInItsOwnJvms(self):
        manifest = [row for row in SHARD_RESULTS.load_manifest(MANIFEST) if row["shard_id"] == "trino-like-specialized"]
        methods = {"regulator": "candidate", "regulator-generated": "candidateGenerated", "trino-sql": "trinoSql"}
        self.assertEqual(set(methods), {row["system"] for row in manifest})
        # The TPC-H benchmark declares microseconds, so every launch requests nanoseconds.
        forward = [
            (system, ("processes", f"^io\\.airlift\\.regulator\\.BenchmarkTrinoLikeTpch\\.{method}$",
                      row["parameters"], "ns"))
            for system, method in methods.items()
            for row in manifest if row["system"] == system]

        # Even replicas reverse the whole sequence, Trino SQL included.
        for replica, expected in ((1, forward), (2, forward[::-1])):
            with self.subTest(replica=replica):
                launches, normalizations = run_shard_handler("trino-like-specialized", "native-access", replica)

                self.assertEachWorkloadLaunches(expected, launches, normalizations)
                for arguments in normalizations:
                    self.assertEqual(["trino-like-specialized"], argument_values(arguments, "--shard"))
                    self.assertEqual(
                        ["io.airlift.regulator.BenchmarkTrinoLikeTpch"], argument_values(arguments, "--benchmark-class"))

    def testEveryUnitSelectorMatchesItsHandlersJmhFilters(self):
        protocols = ROW_PROTOCOL.load(MANIFEST.with_name("row-protocol.tsv"))
        manifest = SHARD_RESULTS.load_manifest(MANIFEST)
        units = WORK_UNITS.load(MANIFEST.parent)
        filters = {}
        handlers = set()
        for unit in units.values():
            shard_rows = [row for row in manifest if row["shard_id"] == unit["shard_id"]]
            for route, handler, _, share in UNIT_SESSION.plan_routes(MANIFEST.parent, unit, "1"):
                route_selectors = UNIT_SESSION.selectors(share, shard_rows, protocols, "qualification", {})
                if not route_selectors:
                    continue
                handlers.add(handler)
                key = (unit["shard_id"], route)
                if key not in filters:
                    launches, _ = run_shard_handler(*key, 1)
                    filters[key] = [re.compile(launch[1]) for launch in launches]
                for selector in route_selectors:
                    for benchmark in selector["benchmarks"].split(","):
                        with self.subTest(unit=unit["unit_id"], route=route, benchmark=benchmark):
                            self.assertTrue(any(pattern.search(benchmark) for pattern in filters[key]))
        self.assertEqual({"specialized-patterns", "trino-like", "trino-operations", "uap-core"}, handlers)

    def testUnitHandlerCallRunsEachSelectorAtItsProtocol(self):
        source = SOURCE.with_name("run-shard.sh").read_text(encoding="utf-8")
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            (root / "jmh-selectors.tsv").write_text(
                "\t".join(UNIT_SESSION.SELECTOR_FIELDS) + "\n"
                "1\tregulator\tjmh-processes\tprocesses\t2\t3\t300ms\t4\t50ms\t"
                'example.A.first,example.A.second\t{"size":["1","2"]}\t4\n'
                "2\tregulator\tjmh-processes\tprocesses\t1\t1\t1s\t1\t1s\texample.B.whole\troute\t3\n"
                "3\tjoni\tjmh-forks\tforks\t5\t10\t1s\t10\t1s\texample.A.joni\t{}\t1\n"
                '4\tregulator\tjmh-processes\tprocesses\t1\t1\t1s\t1\t1s\texample.C.each\t{"workload":["a"]}\t1\n'
                '5\tregulator\tjmh-processes\tprocesses\t1\t1\t1s\t1\t1s\texample.C.each\t{"workload":["b"]}\t1\n',
                encoding="utf-8")
            output = root / "call.json"
            workload_output = root / "workload.json"
            script = (
                "set -euo pipefail\n"
                "PROTOCOL=qualification\n"
                f"UNIT_DIRECTORY={shlex.quote(str(root))}\n"
                f"RESULT_DIR={shlex.quote(str(root))}\n"
                f"UNIT_TOOL={shlex.quote(str(SOURCE.with_name('unit_session.py')))}\n"
                "JMH_PROCESS_TIME=20ms\nJMH_FORK_TIME=20ms\nCPU_LIST=0\n"
                "jmh_process_jvm_arguments=()\njmh_launcher_jvm_arguments=()\njmh_fork_arguments=-Xmx1g\n"
                "prepare_jmh_host_compiler_arguments() { jmh_host_compiler_arguments=(); }\n"
                "taskset() { shift 2; \"$@\"; }\n"
                "java() { printf '%s\\n' \"$*\"; }\n"
                + "".join(shell_function(source, name) for name in (
                    "run_jmh_with_classpath", "run_forked_jmh_with_classpath", "run_unit_jmh_selectors",
                    "set_jmh_input_files"))
                + f"run_jmh_with_classpath cp '^example\\.(A\\.(first|joni)|B\\..*)$' {shlex.quote(str(output))} "
                "-p scenario=x,y\n"
                f"set_jmh_input_files {shlex.quote(str(output))}\n"
                "printf 'input %s\\n' \"${JMH_INPUT_FILES[@]}\"\n"
                # A per-workload call's -p value narrows its selectors; its other arguments pass through.
                f"run_jmh_with_classpath cp '^example\\.C\\.each$' {shlex.quote(str(workload_output))} "
                "-p workload=b -tu ns\n"
                f"set_jmh_input_files {shlex.quote(str(workload_output))}\n"
                "printf 'input %s\\n' \"${JMH_INPUT_FILES[@]}\"\n")

            completed = subprocess.run(["bash"], input=script, text=True, capture_output=True, check=True)

            base = output.with_suffix("")
            lines = completed.stdout.splitlines()
            self.assertEqual(5, sum(" -f " in line for line in lines))
            self.assertEqual(
                f"-cp cp org.openjdk.jmh.Main ^(example\\.A\\.first)$ -f 0 -wi 3 -i 4 -w 300ms -r 50ms -foe true "
                f"-prof gc -rf json -rff {base}-selector-1-process-1.json -p size=1,2",
                lines[0])
            self.assertTrue(lines[1].endswith(f"-rff {base}-selector-1-process-2.json -p size=1,2"))
            self.assertIn("^(example\\.B\\.whole)$ -f 0 -wi 1 -i 1 -w 1s -r 1s", lines[2])
            self.assertTrue(lines[2].endswith("-p scenario=x,y"))
            self.assertIn("^(example\\.A\\.joni)$ -f 5 -wi 10 -i 10 -w 1s -r 1s", lines[3])
            self.assertTrue(lines[3].endswith(f"-rff {base}-selector-3.json"))
            self.assertEqual(
                [f"input {base}-selector-1-process-1.json", f"input {base}-selector-1-process-2.json",
                 f"input {base}-selector-2-process-1.json", f"input {base}-selector-3.json"],
                lines[4:8])
            workload_base = workload_output.with_suffix("")
            self.assertTrue(lines[8].endswith(f"-rff {workload_base}-selector-5-process-1.json -p workload=b -tu ns"))
            self.assertEqual([f"input {workload_base}-selector-5-process-1.json"], lines[9:])

    def testNativeComparatorMustReturnRegulatorsValuesBeforeTiming(self):
        source = SOURCE.with_name("run-shard.sh").read_text(encoding="utf-8")
        catalog = SOURCE.with_name("specialized-patterns.tsv")
        with catalog.open(newline="", encoding="utf-8") as catalog_file:
            workloads = [(row["workload"], row["operation"]) for row in csv.DictReader(catalog_file, delimiter="\t")
                         if row["comparator"] == "native-re2"]
        semantic_functions = source[source.index("SEMANTIC_FAILURE_STATUS="):source.index(
            "\n}\n", source.index("run_semantic_verifier()")) + 3]
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            (root / "logs").mkdir()
            (root / "shared/engine-build").mkdir(parents=True)
            (root / "shared/engine-build/native.sha256").write_text("a" * 64)
            # The prebuilt runner prints the values in its input, unless the case makes it fail or differ.
            runner = root / "shared/language-native/language_benchmark"
            runner.parent.mkdir()
            runner.write_text(
                '#!/bin/bash\n[[ ${FAIL} != runner ]] || exit 3\n[[ ${FAIL} != values ]] || echo other\ncat "$2"\n')
            runner.chmod(0o755)
            # Regulator's inputs for each listed workload hold its values, which are also the expected values.
            java = (
                "java() {\n"
                "    local directory=${*: -1} workload operation\n"
                "    mkdir -p \"${directory}\"\n"
                "    : > \"${directory}/workloads.tsv\"\n"
                "    while read -r workload operation; do\n"
                "        printf '%s\\t%s\\t1\\n' \"${workload}\" \"${operation}\" >> \"${directory}/workloads.tsv\"\n"
                "        printf '%s\\n' \"${workload}\" |\n"
                "            tee \"${directory}/${workload}.input\" > \"${directory}/${workload}.expected\"\n"
                "    done <<<\"${LISTED}\"\n"
                "}\n")
            # A failed check is a semantic failure, which a unit controller rejects rather than retries.
            semantic_failure = 44
            first, operation = workloads[0]
            for failure, listed, status, message in (
                    ("none", workloads, 0, f"Verified {len(workloads)} native-re2 specialized workloads"),
                    ("none", workloads[1:], semantic_failure, "not the catalog's"),
                    ("runner", workloads, semantic_failure, f"native-re2 could not verify {first}"),
                    ("values", workloads, semantic_failure,
                     f"native-re2 {operation} values differ from Regulator's for {first}")):
                with self.subTest(failure=failure, listed=len(listed)):
                    listing = "\n".join(f"{name} {kind}" for name, kind in listed)
                    script = "\n".join([
                        "set -euo pipefail",
                        f"RESULT_DIR={shlex.quote(str(root))} ROOT={shlex.quote(str(root))}",
                        f"SHARED_WORK_DIR={shlex.quote(str(root / 'shared'))} CLASSPATH=regulator",
                        f"SPECIALIZED_CATALOG={shlex.quote(str(catalog))} specialized_comparator=native-re2",
                        "route_jvm_arguments=()",
                        semantic_functions, shell_function(source, "prebuilt_engine"),
                        shell_function(source, "prepare_specialized_native"), java,
                        f"FAIL={failure} LISTED={shlex.quote(listing)} prepare_specialized_native"])
                    result = subprocess.run(["bash"], input=script, text=True, capture_output=True, check=False)
                    self.assertEqual(status, result.returncode, result.stderr)
                    self.assertIn(message, result.stdout + result.stderr)

    def testUapCoreNativeComparatorMustParseAsRegulatorBeforeTiming(self):
        source = SOURCE.with_name("run-shard.sh").read_text(encoding="utf-8")
        semantic_functions = source[source.index("SEMANTIC_FAILURE_STATUS="):source.index(
            "\n}\n", source.index("run_semantic_verifier()")) + 3]
        workloads = [(rule_set, operation, section, texts) for rule_set in ("as-written", "simplified")
                     for operation, section, texts in UAP_CORE_OPERATIONS]
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            (root / "logs").mkdir()
            (root / "shared/engine-build").mkdir(parents=True)
            (root / "shared/engine-build/native.sha256").write_text("a" * 64)
            # The prebuilt runner prints a parse's expected lines and a build's one line, unless the case makes it
            # fail, parse differently, or not build.
            runner = root / "shared/language-native/language_uap_benchmark"
            runner.parent.mkdir()
            runner.write_text(
                '#!/bin/bash\n[[ ${FAIL} != runner ]] || exit 3\n'
                'rules=$(basename "$2"); rule_set=${rules%-*}\n'
                'if [[ $4 == *-build ]]; then [[ ${FAIL} == build ]] || echo built; exit 0; fi\n'
                '[[ ${FAIL} != values ]] || echo other\ncat "$(dirname "$2")/${rule_set}-$4.expected"\n')
            runner.chmod(0o755)
            inputs = root / "generated/uap-core"
            inputs.mkdir(parents=True)
            manifest = root / "rows.tsv"
            semantic_failure = 44
            for failure, listed, status, message in (
                    ("none", workloads, 0, "Verified 10 native-re2 uap-core workloads"),
                    ("none", workloads[1:], semantic_failure, "not the manifest's"),
                    ("runner", workloads, semantic_failure, "native-re2 could not verify as-written browser-parse"),
                    ("values", workloads, semantic_failure,
                     "native-re2 as-written browser-parse parses differ from Regulator's"),
                    ("build", workloads, semantic_failure, "native-re2 did not build as-written browser-build")):
                with self.subTest(failure=failure, listed=len(listed)):
                    # UapCoreNativeInputs lists the workloads, each parse with its expected lines.
                    (inputs / "workloads.tsv").write_text("".join(
                        f"{rule_set}\t{operation}\t{rule_set}-{section}.rules\t{texts}\t"
                        f"{'-' if texts == '-' else f'{rule_set}-{operation}.expected'}\n"
                        for rule_set, operation, section, texts in listed))
                    for rule_set, operation, _, texts in listed:
                        if texts != "-":
                            (inputs / f"{rule_set}-{operation}.expected").write_text(f"{rule_set} {operation}\n")
                    manifest.write_text("row_id\tshard_id\tsuite\tsystem\n" + "".join(
                        f"re2-uap-core/{rule_set}/{operation}/{system}\tre2-uap-core\tre2-uap-core\t{system}\n"
                        for rule_set, operation, _, _ in workloads for system in ("native-re2", "regulator-native-access")))
                    script = "\n".join([
                        "set -euo pipefail",
                        f"RESULT_DIR={shlex.quote(str(root))} MANIFEST={shlex.quote(str(manifest))} SHARD_ID=re2-uap-core",
                        f"SHARED_WORK_DIR={shlex.quote(str(root / 'shared'))} UAP_CORE_INPUT_DIR={shlex.quote(str(inputs))}",
                        f"semantic_log={shlex.quote(str(root / 'logs/semantic.log'))} uap_core_comparator=native-re2",
                        semantic_functions, shell_function(source, "prebuilt_engine"),
                        shell_function(source, "prepare_uap_core_native"),
                        f"FAIL={failure} prepare_uap_core_native"])
                    result = subprocess.run(["bash"], input=script, text=True, capture_output=True, check=False)
                    self.assertEqual(status, result.returncode, result.stderr)
                    self.assertIn(message, result.stdout + result.stderr)

    def testReverseSuiteOrderingUsesPortableAwkVariable(self):
        script = SOURCE.with_name("run-shard.sh").read_text(encoding="utf-8")

        self.assertNotIn("for (index=count", script)
        completed = subprocess.run(
            ["awk", "NR > 1 {rows[++count]=$0} END {for (row_number=count; row_number >= 1; row_number--) print rows[row_number]}"],
            input="header\nfirst\nsecond\n",
            text=True,
            capture_output=True,
            check=True)
        self.assertEqual("second\nfirst\n", completed.stdout)

    def testResultChecksumIgnoresRawTimingButBindsSemanticContract(self):
        expected = {field: field for field in SHARD_RESULTS.MANIFEST_FIELDS}
        first = SHARD_RESULTS.result_checksum(expected)
        self.assertEqual(first, SHARD_RESULTS.result_checksum({**expected, "score": "different timing"}))
        for field in SHARD_RESULTS.MANIFEST_FIELDS:
            with self.subTest(field=field):
                self.assertNotEqual(first, SHARD_RESULTS.result_checksum({**expected, field: "different"}))

    def testBoundedProtocolRetainsImpreciseExactRowAsRejected(self):
        expected = {
            **{field: field for field in SHARD_RESULTS.MANIFEST_FIELDS},
            "row_id": "shard/benchmark/system",
            "shard_id": "shard",
            "system": "regulator-native-access",
            "allocation_contract": "recorded",
            "expected_result": "benchmark-self-check",
            "workload_checksum": "candidate-source",
        }
        result = {
            "primaryMetric": {
                "score": 10,
                "scoreUnit": "ns/op",
                "rawData": [[1, 20, 1, 20, 1]],
            },
            "secondaryMetrics": {
                "gc.alloc.rate.norm": {"score": 0, "scoreUnit": "B/op"},
            },
        }

        row = SHARD_RESULTS.observed_jmh_row(expected, result, 0.05)

        self.assertEqual("precision-rejected", row["outcome"])

    def testJmhResultsCanMergeOneProfiledProcess(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            profiled = root / "profiled.json"
            unprofiled = root / "unprofiled.json"
            common = {
                "benchmark": "benchmark",
                "primaryMetric": {"score": 1, "scoreUnit": "ns/op", "rawData": [[1]]},
            }
            profiled.write_text(json.dumps([{
                **common,
                "secondaryMetrics": {
                    "gc.alloc.rate.norm": {
                        "score": 2,
                        "scoreUnit": "B/op",
                        "rawData": [[2]],
                    },
                },
            }]))
            unprofiled.write_text(json.dumps([common]))

            with self.assertRaisesRegex(ValueError, "secondary metrics differ"):
                SHARD_RESULTS.jmh_results([profiled, unprofiled])

            result = SHARD_RESULTS.jmh_results(
                [profiled, unprofiled], allow_missing_secondary_metrics=True)

            self.assertEqual([[1], [1]], result[("benchmark", "-")]["primaryMetric"]["rawData"])
            self.assertEqual(
                [[2]],
                result[("benchmark", "-")]["secondaryMetrics"]["gc.alloc.rate.norm"]["rawData"])

    def testJmhResultsCanMergeDisjointProcessSets(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)

            def write(path, benchmark, raw_data):
                path.write_text(json.dumps([{
                    "benchmark": benchmark,
                    "primaryMetric": {"score": 1, "scoreUnit": "ns/op", "rawData": raw_data},
                }]))
                return path

            paths = [
                write(root / "bounded-1.json", "bounded", [[1]]),
                write(root / "bounded-2.json", "bounded", [[2]]),
                write(root / "full.json", "full", [[3], [4]]),
            ]

            results = SHARD_RESULTS.jmh_results(
                paths,
                require_one_process_group_per_file=False,
                allow_disjoint_process_sets=True,
                expected_process_groups=2)

            self.assertEqual({("bounded", "-"), ("full", "-")}, set(results))
            self.assertEqual([[1], [2]], results[("bounded", "-")]["primaryMetric"]["rawData"])
            self.assertEqual([[3], [4]], results[("full", "-")]["primaryMetric"]["rawData"])

            with self.assertRaisesRegex(ValueError, "expected 3"):
                SHARD_RESULTS.jmh_results(
                    paths,
                    require_one_process_group_per_file=False,
                    allow_disjoint_process_sets=True,
                    expected_process_groups=3)

    def testRouteProcessesKeepEachProcessesMeasurementIterations(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            route = Path(temporary_directory)
            (route / "raw").mkdir()
            selectors = [{"selector": "1", "kind": "jmh", "system": "regulator", "measurement_iterations": "2"},
                         {"selector": "2", "kind": "native", "system": "native", "measurement_iterations": "2"}]

            def processes(primary_metric, repetitions=(1, 3)):
                (route / "raw" / "route-selector-1.json").write_text(json.dumps([{
                    "benchmark": "benchmark", "primaryMetric": {"score": 2, "scoreUnit": "ns/op", **primary_metric}}]))
                (route / "raw" / "route-selector-2.json").write_text(json.dumps({"context": {}, "benchmarks": [{
                    "name": "operation", "run_name": "operation", "run_type": "iteration",
                    "repetitions": 2, "repetition_index": index, "iterations": 1, "time_unit": "ns",
                    "real_time": time, "inputs_per_iteration": 1} for index, time in enumerate(repetitions)]}))
                return SHARD_RESULTS.route_processes(route, selectors)

            self.assertEqual({("regulator", "benchmark", "-"): [[1.0, 3.0], [2.0, 2.0]],
                              ("native", "operation", "-"): [[1.0, 3.0]]},
                             processes({"rawData": [[1, 3], [2, 2]]}))
            # Only every process's every measurement iteration states its mean; an aggregate-only result, or a
            # process cut short, can still reproduce the median.
            for primary_metric, repetitions, message in (
                    ({}, (1, 3), "does not keep 2 raw samples"),
                    ({"rawData": []}, (1, 3), "does not keep 2 raw samples"),
                    ({"rawData": [[1, 3], [2]]}, (1, 3), "does not keep 2 raw samples"),
                    ({"rawData": [[1, 3], [2, 2]]}, (2,), "has 1 of 2 repetitions")):
                with self.subTest(primary_metric=primary_metric, repetitions=repetitions), \
                        self.assertRaisesRegex(ValueError, message):
                    processes(primary_metric, repetitions)

    def testMappedJmhAcceptsDisjointFullProtocolProcessSets(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            manifest = root / "manifest.tsv"
            semantic_receipt = root / "semantic.tsv"
            output = root / "observed.tsv"
            inputs = [root / "first.json", root / "second.json"]

            common = {
                "shard_id": "mapped",
                "suite": "mapped-suite",
                "system": "candidate",
                "benchmark": "logical",
                "comparator": "absolute",
                "expected_result": "self-check",
                "allocation_contract": "not-measured",
                "workload_checksum": "test",
            }
            SHARD_RESULTS.write_tsv(manifest, SHARD_RESULTS.MANIFEST_FIELDS, [
                {**common, "row_id": "row/first", "parameters": "value=first"},
                {**common, "row_id": "row/second", "parameters": "value=second"},
            ])
            SHARD_RESULTS.write_tsv(semantic_receipt, SHARD_RESULTS.SEMANTIC_FIELDS, [{
                "route": "native-access",
                "tests": "test",
                "outcome": "accepted",
                "semantic_result_digest": "0" * 64,
            }])
            for path, value in zip(inputs, ("first", "second"), strict=True):
                path.write_text(json.dumps([{
                    "benchmark": "example.Benchmark.actual",
                    "params": {"value": value},
                    "primaryMetric": {
                        "score": 1,
                        "scoreUnit": "ns/op",
                        "rawData": [[1]],
                    },
                    "secondaryMetrics": {},
                }]))

            SHARD_RESULTS.normalize_mapped_jmh(SimpleNamespace(
                manifest=manifest,
                shard="mapped",
                suite="mapped-suite",
                system="candidate",
                input=inputs,
                output=output,
                semantic_receipt=semantic_receipt,
                benchmark_class="example.Benchmark",
                method_map=["actual=logical"],
                allow_missing_secondary_metrics=False,
                allow_mixed_process_sets=True,
                expected_process_groups=1,
                maximum_relative_standard_error=None))

            self.assertEqual(
                ["row/first", "row/second"],
                [row["row_id"] for row in SHARD_RESULTS.load_observed(output)])

    def testNormalizeJmhChecksumIsStableAcrossTimingFiles(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            manifest = root / "rows.tsv"
            expected = {
                "row_id": "shard/benchmark/system",
                "shard_id": "shard",
                "suite": "suite",
                "system": "regulator-native-access",
                "benchmark": "io.airlift.regulator.BenchmarkExample.run",
                "parameters": "-",
                "comparator": "absolute",
                "expected_result": "benchmark-self-check",
                "allocation_contract": "recorded",
                "workload_checksum": "candidate-source",
            }
            SHARD_RESULTS.write_tsv(manifest, SHARD_RESULTS.MANIFEST_FIELDS, [expected])
            semantic_receipt = root / "semantic.tsv"
            SHARD_RESULTS.write_tsv(semantic_receipt, SHARD_RESULTS.SEMANTIC_FIELDS, [{
                "route": "native-access",
                "tests": "TestExample",
                "outcome": "accepted",
                "semantic_result_digest": "3" * 64,
            }])

            checksums = []
            for index, score in enumerate((10, 20)):
                result = root / f"result-{index}.json"
                result.write_text(json.dumps([{
                    "benchmark": expected["benchmark"],
                    "primaryMetric": {"score": score, "scoreUnit": "ns/op", "rawData": [[score]]},
                    "secondaryMetrics": {
                        "gc.alloc.rate.norm": {"score": index, "scoreUnit": "B/op"},
                    },
                }]))
                output = root / f"observed-{index}.tsv"
                arguments = type("Arguments", (), {
                    "manifest": manifest,
                    "shard": "shard",
                    "suite": "suite",
                    "system": "regulator-native-access",
                    "input": [result],
                    "output": output,
                    "semantic_receipt": semantic_receipt,
                    })()
                SHARD_RESULTS.normalize_jmh(arguments)
                with output.open(newline="", encoding="utf-8") as input_file:
                    checksums.append(next(csv.DictReader(input_file, delimiter="\t"))["result_checksum"])

            self.assertEqual(checksums[0], checksums[1])

    def testNormalizeJmhRequiresAllocationMetricForRecordedContract(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            manifest = root / "rows.tsv"
            expected = {
                "row_id": "row",
                "shard_id": "shard",
                "suite": "suite",
                "system": "regulator-native-access",
                "benchmark": "benchmark",
                "parameters": "-",
                "comparator": "absolute",
                "expected_result": "result",
                "allocation_contract": "recorded",
                "workload_checksum": "workload",
            }
            SHARD_RESULTS.write_tsv(manifest, SHARD_RESULTS.MANIFEST_FIELDS, [expected])
            result = root / "result.json"
            result.write_text(json.dumps([{
                "benchmark": "benchmark",
                "primaryMetric": {"score": 1, "scoreUnit": "ns/op", "rawData": [[1]]},
            }]))
            semantic_receipt = root / "semantic.tsv"
            SHARD_RESULTS.write_tsv(semantic_receipt, SHARD_RESULTS.SEMANTIC_FIELDS, [{
                "route": "native-access",
                "tests": "TestExample",
                "outcome": "accepted",
                "semantic_result_digest": "4" * 64,
            }])
            arguments = type("Arguments", (), {
                "manifest": manifest,
                "shard": "shard",
                "suite": "suite",
                "system": "regulator-native-access",
                "input": [result],
                "output": root / "observed.tsv",
                "semantic_receipt": semantic_receipt,
            })()

            with self.assertRaisesRegex(ValueError, "missing gc.alloc.rate.norm"):
                SHARD_RESULTS.normalize_jmh(arguments)

    def testNormalizeJmhCombinesFiveIndependentProcessFiles(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            manifest = root / "rows.tsv"
            expected = {
                "row_id": "row",
                "shard_id": "shard",
                "suite": "suite",
                "system": "regulator-native-access",
                "benchmark": "benchmark",
                "parameters": "size=8",
                "comparator": "absolute",
                "expected_result": "result",
                "allocation_contract": "recorded",
                "workload_checksum": "workload",
            }
            SHARD_RESULTS.write_tsv(manifest, SHARD_RESULTS.MANIFEST_FIELDS, [expected])
            semantic_receipt = root / "semantic.tsv"
            SHARD_RESULTS.write_tsv(semantic_receipt, SHARD_RESULTS.SEMANTIC_FIELDS, [{
                "route": "native-access",
                "tests": "TestExample",
                "outcome": "accepted",
                "semantic_result_digest": "5" * 64,
            }])
            inputs = []
            for process in range(1, 6):
                path = root / f"process-{process}.json"
                path.write_text(json.dumps([{
                    "benchmark": "benchmark",
                    "params": {"size": "8"},
                    "primaryMetric": {
                        "score": process,
                        "scoreUnit": "ns/op",
                        "rawData": [[process]],
                    },
                    "secondaryMetrics": {
                        "gc.alloc.rate.norm": {
                            "score": process * 10,
                            "scoreUnit": "B/op",
                            "rawData": [[process * 10]],
                        },
                    },
                }]))
                inputs.append(path)
            output = root / "observed.tsv"
            arguments = type("Arguments", (), {
                "manifest": manifest,
                "shard": "shard",
                "suite": "suite",
                "system": "regulator-native-access",
                "input": inputs,
                "output": output,
                "semantic_receipt": semantic_receipt,
            })()

            SHARD_RESULTS.normalize_jmh(arguments)

            with output.open(newline="", encoding="utf-8") as input_file:
                row = next(csv.DictReader(input_file, delimiter="\t"))
            self.assertEqual("3", row["score"])
            self.assertEqual("30", row["allocation_bytes"])

    def testNormalizeJmhRejectsMultipleProcessGroupsInOneFile(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            result = Path(temporary_directory) / "result.json"
            result.write_text(json.dumps([{
                "benchmark": "benchmark",
                "primaryMetric": {
                    "score": 3,
                    "scoreUnit": "ns/op",
                    "rawData": [[1], [2], [3], [4], [5]],
                },
            }]))

            with self.assertRaisesRegex(ValueError, "expected one"):
                SHARD_RESULTS.jmh_results([result])

    def testNormalizeMappedJmhAcceptsFiveProperForkGroupsInOneFile(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            manifest = root / "rows.tsv"
            expected = {
                "row_id": "row",
                "shard_id": "shard",
                "suite": "suite",
                "system": "joni",
                "benchmark": "contains",
                "parameters": "size=8",
                "comparator": "regulator",
                "expected_result": "result",
                "allocation_contract": "recorded",
                "workload_checksum": "workload",
            }
            SHARD_RESULTS.write_tsv(manifest, SHARD_RESULTS.MANIFEST_FIELDS, [expected])
            result = root / "result.json"
            result.write_text(json.dumps([{
                "benchmark": "example.Benchmark.containsJoni",
                "params": {"size": "8"},
                "primaryMetric": {
                    "score": 3,
                    "scoreUnit": "ns/op",
                    "rawData": [[1], [2], [3], [4], [5]],
                },
                "secondaryMetrics": {
                    "gc.alloc.rate.norm": {
                        "score": 30,
                        "scoreUnit": "B/op",
                        "rawData": [[10], [20], [30], [40], [50]],
                    },
                },
            }]))
            semantic_receipt = root / "semantic.tsv"
            SHARD_RESULTS.write_tsv(semantic_receipt, SHARD_RESULTS.SEMANTIC_FIELDS, [{
                "route": "native-access",
                "tests": "TestExample",
                "outcome": "accepted",
                "semantic_result_digest": "6" * 64,
            }])
            output = root / "observed.tsv"
            arguments = type("Arguments", (), {
                "manifest": manifest,
                "shard": "shard",
                "suite": "suite",
                "system": "joni",
                "input": [result],
                "output": output,
                "semantic_receipt": semantic_receipt,
                "benchmark_class": "example.Benchmark",
                "method_map": ["containsJoni=contains"],
                "allow_missing_secondary_metrics": False,
                "allow_mixed_process_sets": True,
                "expected_process_groups": 5,
            })()

            SHARD_RESULTS.normalize_mapped_jmh(arguments)

            with output.open(newline="", encoding="utf-8") as input_file:
                row = next(csv.DictReader(input_file, delimiter="\t"))
            self.assertEqual("3", row["score"])
            self.assertEqual("30", row["allocation_bytes"])

    def testPrecisionFailureRejectsOnlyTheMeasuredRow(self):
        expected = {
            **{field: field for field in SHARD_RESULTS.MANIFEST_FIELDS},
            "row_id": "row",
            "shard_id": "shard",
            "system": "joni",
            "allocation_contract": "not-measured",
            "expected_result": "result",
            "workload_checksum": "workload",
        }
        result = {
            "primaryMetric": {
                "score": 100,
                "scoreUnit": "ns/op",
                "rawData": [[50], [150]],
            },
        }

        row = SHARD_RESULTS.observed_jmh_row(expected, result, 0.05)

        self.assertEqual("precision-rejected", row["outcome"])
        self.assertEqual("100", row["score"])

    def testStatisticsMatchTheHostPythonExactly(self):
        # Samples from an Arm host; Python 3.9 there recorded this coefficient of variation,
        # which later Pythons' statistics.stdev misses in the last bit.
        metric = {"rawData": [[68.47069138523524], [68.7279953499649], [68.34972041129137]]}

        _, _, coefficient_of_variation = SHARD_RESULTS.metric_statistics(metric)

        self.assertEqual("0.0028196087686909693", SHARD_RESULTS.format_number(coefficient_of_variation))

    def testCurrentManifestUsesExactRegexSystemSets(self):
        rows = SHARD_RESULTS.load_manifest(MANIFEST)
        counts = {}
        for row in rows:
            if DISPATCH[row["shard_id"]]["native_access_handler"] != "trino-like":
                key = (row["suite"], row["system"])
                counts[key] = counts.get(key, 0) + 1

        # Each language's specialized suite measures the three variants on both routes beside its comparator.
        variants = (
            "regulator-generated-native-access",
            "regulator-generated-object-row",
            "regulator-native-access",
            "regulator-object-row",
            "regulator-regular-engine-native-access",
            "regulator-regular-engine-object-row")
        self.assertEqual({
            ("trino-everyday-operations", "joni"): 112,
            ("trino-everyday-operations", "regulator-native-access"): 112,
            ("trino-everyday-operations", "regulator-object-row"): 112,
            **{(suite, system): 5
               for suite, comparator in (("trino-specialized-patterns", "joni"), ("re2-specialized-patterns", "native-re2"),
                                         ("java-specialized-patterns", "jdk"), ("rust-specialized-patterns", "rust-regex"))
               for system in (comparator, *variants)},
            # Each uap-core suite measures five operations over two rule sets with the filtered collection on both
            # routes beside its comparator, and on the Java and Trino pages the first-match loop too.
            **{(suite, system): 10
               for suite, comparator, loop in (("re2-uap-core", "native-re2", ()), ("rust-uap-core", "rust-regex", ()),
                                               ("java-uap-core", "jdk", ("regulator-loop",)),
                                               ("trino-uap-core", "joni", ("regulator-loop",)))
               for system in (comparator, *(f"{variant}-{route}" for variant in ("regulator", *loop)
                                            for route in ("native-access", "object-row")))},
        }, counts)

    def testCurrentManifestUsesAccurateAllocationContracts(self):
        rows = SHARD_RESULTS.load_manifest(MANIFEST)

        measured_regulator_rows = [row for row in rows if row["system"].startswith("regulator")]
        self.assertTrue(measured_regulator_rows)
        self.assertNotIn(
            "not-measured",
            {row["allocation_contract"] for row in measured_regulator_rows})
        # A native runner records no allocation.
        self.assertEqual({"not-measured"}, {row["allocation_contract"] for row in rows
                                            if row["system"] in ROW_PROTOCOL.NATIVE_SYSTEMS})

    def testNormalizeJmhUsesManifestIdentifier(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            manifest = root / "rows.tsv"
            expected = {
                "row_id": "shard/BenchmarkExample.run/size-8/regulator-native-access",
                "shard_id": "shard",
                "suite": "suite",
                "system": "regulator-native-access",
                "benchmark": "io.airlift.regulator.BenchmarkExample.run",
                "parameters": "size=8",
                "comparator": "absolute",
                "expected_result": "benchmark-self-check",
                "allocation_contract": "allocation-free",
                "workload_checksum": "candidate-source",
            }
            SHARD_RESULTS.write_tsv(manifest, SHARD_RESULTS.MANIFEST_FIELDS, [expected])
            result = root / "result.json"
            result.write_text(json.dumps([{
                "benchmark": expected["benchmark"],
                "params": {"size": "8"},
                "primaryMetric": {
                    "score": 12.5,
                    "scoreError": 0.5,
                    "scoreUnit": "ns/op",
                    "rawData": [[12.0, 13.0]],
                },
                "secondaryMetrics": {
                    "gc.alloc.rate.norm": {"score": 0.0, "scoreUnit": "B/op"},
                },
            }]))
            output = root / "observed.tsv"
            semantic_receipt = root / "semantic.tsv"
            SHARD_RESULTS.write_tsv(semantic_receipt, SHARD_RESULTS.SEMANTIC_FIELDS, [{
                "route": "native-access",
                "tests": "TestExample",
                "outcome": "accepted",
                "semantic_result_digest": "0" * 64,
            }])
            arguments = type("Arguments", (), {
                "manifest": manifest,
                "shard": "shard",
                "suite": "suite",
                "system": "regulator-native-access",
                "input": [result],
                "output": output,
                "semantic_receipt": semantic_receipt,
            })()

            SHARD_RESULTS.normalize_jmh(arguments)

            with output.open(newline="", encoding="utf-8") as input_file:
                rows = list(csv.DictReader(input_file, delimiter="\t"))
            self.assertEqual([expected["row_id"]], [row["row_id"] for row in rows])
            self.assertEqual("12.5", rows[0]["score"])
            self.assertEqual("0", rows[0]["allocation_bytes"])
            self.assertEqual("accepted", rows[0]["outcome"])
            self.assertRegex(rows[0]["result_checksum"], "^[0-9a-f]{64}$")

    def testNormalizeJmhRejectsUnexpectedRows(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            manifest = root / "rows.tsv"
            SHARD_RESULTS.write_tsv(manifest, SHARD_RESULTS.MANIFEST_FIELDS, [{
                "row_id": "expected",
                "shard_id": "shard",
                "suite": "suite",
                "system": "regulator-native-access",
                "benchmark": "io.airlift.regulator.BenchmarkExample.run",
                "parameters": "-",
                "comparator": "absolute",
                "expected_result": "benchmark-self-check",
                "allocation_contract": "recorded",
                "workload_checksum": "candidate-source",
            }])
            result = root / "result.json"
            result.write_text(json.dumps([{
                "benchmark": "io.airlift.regulator.BenchmarkExample.unexpected",
                "primaryMetric": {"score": 1, "scoreUnit": "ns/op", "rawData": [[1]]},
            }]))
            output = root / "observed.tsv"
            semantic_receipt = root / "semantic.tsv"
            SHARD_RESULTS.write_tsv(semantic_receipt, SHARD_RESULTS.SEMANTIC_FIELDS, [{
                "route": "native-access",
                "tests": "TestExample",
                "outcome": "accepted",
                "semantic_result_digest": "0" * 64,
            }])
            arguments = type("Arguments", (), {
                "manifest": manifest,
                "shard": "shard",
                "suite": "suite",
                "system": "regulator-native-access",
                "input": [result],
                "output": output,
                "semantic_receipt": semantic_receipt,
            })()

            with self.assertRaisesRegex(ValueError, "differ from the manifest"):
                SHARD_RESULTS.normalize_jmh(arguments)

    def testNormalizeNativeTakesEachWorkloadsMedianRepetition(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            manifest = root / "rows.tsv"
            expected = [{
                "row_id": f"shard/{workload}/extract/native-re2",
                "shard_id": "shard",
                "suite": "re2-specialized-patterns",
                "system": "native-re2",
                "benchmark": "extract",
                "parameters": f"workload={workload}",
                "comparator": "native-re2",
                "expected_result": "native-re2-differential",
                "allocation_contract": "not-measured",
                "workload_checksum": "specialized=0",
            } for workload in ("keyValue", "quotedField")]
            SHARD_RESULTS.write_tsv(manifest, SHARD_RESULTS.MANIFEST_FIELDS, expected)
            semantic_receipt = root / "semantic.tsv"
            SHARD_RESULTS.write_tsv(semantic_receipt, SHARD_RESULTS.SEMANTIC_FIELDS, [{
                "route": "native-access", "tests": "TestExample", "outcome": "accepted",
                "semantic_result_digest": "0" * 64}])

            def result(workload, times, repetitions=3, indices=None, context=(), error=False, inputs=8):
                """A result whose iterations each pass over inputs inputs, at times nanoseconds per input."""
                path = root / f"{workload}.json"
                failure = {"error_occurred": True, "error_message": "runner failed"} if error else {}
                counter = {} if inputs is None else {"inputs_per_iteration": float(inputs)}
                # The score is the median wall time, so the CPU time differs from it.
                path.write_text(json.dumps({
                    "context": {"host_name": "host", "parameter.workload": workload, **dict(context)},
                    "benchmarks": [
                        *({"name": "extract", "run_name": "extract", "run_type": "iteration",
                           "repetitions": repetitions, "repetition_index": index, "iterations": 1000,
                           "real_time": time * (inputs or 1), "cpu_time": time * 2, "time_unit": "ns", **counter,
                           **failure}
                          for index, time in zip(indices or range(len(times)), times)),
                        {"name": "extract_median", "run_name": "extract", "run_type": "aggregate",
                         "aggregate_name": "median", "repetitions": repetitions, "real_time": 1,
                         "time_unit": "ns"}]}))
                return path

            output = root / "observed.tsv"
            arguments = SimpleNamespace(manifest=manifest, shard="shard", system="native-re2", output=output,
                                        semantic_receipt=semantic_receipt, expected_repetitions=3,
                                        input=[result("keyValue", (300, 10, 20)), result("quotedField", (5, 7, 6))])
            SHARD_RESULTS.normalize_native(arguments)
            rows = SHARD_RESULTS.load_observed(output)
            self.assertEqual([(row["row_id"], row["score"], row["score_unit"], row["allocation_bytes"])
                              for row in rows], [
                (expected[0]["row_id"], "20", "ns/op", "not-measured"),
                (expected[1]["row_id"], "6", "ns/op", "not-measured")])
            # An iteration's time covers a pass over every input, so a result that does not say how many is refused.
            arguments.input = [result("keyValue", (300, 10, 20), inputs=None), result("quotedField", (5, 7, 6))]
            with self.assertRaisesRegex(ValueError, "does not report the inputs"):
                SHARD_RESULTS.normalize_native(arguments)
            # A run that stopped early has fewer repetitions than it planned.
            arguments.input = [result("keyValue", (30, 10)), result("quotedField", (5, 7, 6))]
            with self.assertRaisesRegex(ValueError, "has 2 of 3 repetitions"):
                SHARD_RESULTS.normalize_native(arguments)
            # Setting BENCHMARK_DRY_RUN in the environment makes a dry run, which times one repetition.
            arguments.input = [result("keyValue", (30,), repetitions=1, context={"dry_run": "true"}),
                               result("quotedField", (5, 7, 6))]
            with self.assertRaisesRegex(ValueError, "is a dry run"):
                SHARD_RESULTS.normalize_native(arguments)
            arguments.input = [result("keyValue", (30, 10, 20), indices=(0, 0, 1)), result("quotedField", (5, 7, 6))]
            with self.assertRaisesRegex(ValueError, "repetition indices"):
                SHARD_RESULTS.normalize_native(arguments)
            arguments.input = [result("keyValue", (30, 10, 20), error=True), result("quotedField", (5, 7, 6))]
            with self.assertRaisesRegex(ValueError, "failed or was skipped"):
                SHARD_RESULTS.normalize_native(arguments)
            arguments.input = arguments.input[1:]
            with self.assertRaisesRegex(ValueError, "differ from the manifest"):
                SHARD_RESULTS.normalize_native(arguments)

    def testCombineRequiresExactRowSet(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            expected = root / "expected.tsv"
            row = {
                "row_id": "row",
                "shard_id": "shard",
                "suite": "suite",
                "system": "regulator-native-access",
                "benchmark": "benchmark",
                "parameters": "-",
                "comparator": "absolute",
                "expected_result": "benchmark-self-check",
                "allocation_contract": "recorded",
                "workload_checksum": "candidate-source",
            }
            SHARD_RESULTS.write_tsv(expected, SHARD_RESULTS.MANIFEST_FIELDS, [row])
            fragment = root / "fragment.tsv"
            observed_row = {
                "row_id": row["row_id"],
                "shard_id": row["shard_id"],
                "system": row["system"],
                "score": "1",
                "score_unit": "ns/op",
                "allocation_bytes": "0",
                "result_checksum": "0" * 64,
                "outcome": "accepted",
            }
            SHARD_RESULTS.write_tsv(fragment, SHARD_RESULTS.OBSERVED_FIELDS, [observed_row])
            output = root / "output.tsv"
            arguments = type("Arguments", (), {
                "expected": expected,
                "inputs": [fragment],
                "output": output,
            })()

            SHARD_RESULTS.combine(arguments)

            self.assertTrue(output.is_file())
            self.assertTrue(output.with_suffix(".tsv.sha256").is_file())



if __name__ == "__main__":
    unittest.main()
