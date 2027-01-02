#!/usr/bin/env python3
"""Exercise object attribution, ordering and report validation without a native executable."""
import io
from pathlib import Path
import runpy
import unittest
from unittest.mock import Mock


planner = runpy.run_path(str(Path(__file__).with_name("heap-layout.py")))


prefault = runpy.run_path(str(Path(__file__).with_name("heap-prefault.py")))


def source(text):
    result = Mock()
    result.open.side_effect = lambda: io.StringIO(text)
    return result


class Output(io.StringIO):
    def open(self, mode):
        assert mode == "w"
        return self

    def __exit__(self, *args):
        pass


class LayoutTest(unittest.TestCase):
    report = ("offset\tsize\tpartition\tlayout\tid\n"
              "16\t16\tp\tabc\t1\n"
              "0\t8\tp\tabc\t0\n"
              "32\t8\tp\tabc\t2\n")

    def test_crossing_and_overlap(self):
        # A single access covers two objects and a gap. A second one overlaps the first.
        trace = source("4 16 1 0 2 2\n16 2 1 1 1 3\n")
        evidence = Output()
        plan = Output()
        planner["compile_plan"](source(self.report), [trace], plan, evidence)
        self.assertEqual(evidence.getvalue().splitlines()[1:], [
            "p\t0\t0\t1\t0\t2\t2\t4\t8",
            "p\t1\t0\t2\t1\t1\t3\t4\t16",
        ])
        self.assertEqual(plan.getvalue().splitlines()[1:], ["p\tabc\t0\t0", "p\tabc\t1\t1"])

    def test_group_ordinals_use_id_order(self):
        report = "offset\tsize\tpartition\tlayout\tid\tdomain\n0\t8\tp\ta\t2\tb\n8\t8\tp\ta\t0\tb\n16\t8\tp\ta\t1\tc\n"
        plan = Output()
        planner["compile_plan"](source(report), [source("0 1 1 0 1 1")], plan, None, grouped=True)
        self.assertEqual(plan.getvalue().splitlines()[1], "p\ta\t2\t0\tb\t2\t1\t9ea9102de9b03981\t1\t0")
        with self.assertRaises(ValueError):
            planner["compile_plan"](source(self.report), [source("0 1 1 0 1 1")], Output(), None, grouped=True)

    def test_shared_first(self):
        traces = [source("0 8 100 0 1 10\n32 1 1 0 11 11"), source("32 1 1 0 1 1")]
        plan = Output()
        planner["compile_plan"](source(self.report), traces, plan, None)
        self.assertEqual(plan.getvalue().splitlines()[1:], ["p\tabc\t2\t0", "p\tabc\t0\t1"])

    def test_reuse_and_relocation(self):
        report = "offset\tsize\tpartition\tlayout\tid\tdomain\n0\t128\tp\ta\t0\tb\n128\t16\tp\ta\t1\tc\n"
        plan, hints = Output(), Output()
        traces = [source("0 128 8 0 0 0\n128 1 6 0 1 100"), source("0 1 1 0 0 0\n128 1 6 0 1 100")]
        planner["compile_plan"](source(report), traces, plan, None, grouped=True, cache_aware=True, hints=hints)
        self.assertEqual(plan.getvalue().splitlines()[1].split()[:4], ["p", "a", "1", "0"])
        final = "priority\toffset\tsize\tpartition\tdomain\n0\t65536\t16\tp\tc\n-1\t0\t128\tp\tb\n"
        objects, limit = prefault["read_layout"](source(final))
        self.assertEqual(limit, 65552)
        self.assertEqual(prefault["select_windows"](objects, io.StringIO(hints.getvalue()), set(), 1), [65536])
        for bad in [{0: (0, 16, "p", "b")}, {}, {2: (0, 16, "p", "c")}]:
            with self.assertRaises(ValueError):
                prefault["select_windows"](bad, io.StringIO(hints.getvalue()), set(), 1)

    def test_sparse_window_budget(self):
        self.assertEqual(list(planner["ranges"](0b11000101)), [(0, 1), (2, 3), (6, 8)])
        header = "priority partition domain size workload first duration start end\n"
        hints = (header + "0 p b 131072 0 8 10 65535 65537\n0 p b 131072 1 3 10 65536 65537\n"
                 "1 p c 8 0 1 10 0 1\n1 p c 8 1 1 10 0 1\n").replace(" ", "\t")
        objects = {0: (0, 131072, "p", "b"), 1: (131072, 8, "p", "c")}
        select = prefault["select_windows"]
        self.assertEqual(select(objects, io.StringIO(hints), set(), 1), [131072])
        self.assertEqual(select(objects, io.StringIO(hints), set(), 3), [65536, 131072])
        self.assertEqual(select(objects, io.StringIO(hints), {0}, 3), [0, 65536, 131072])
        with self.assertRaises(ValueError):
            select(objects, io.StringIO(hints), {2}, 3)

    def test_calibration_preserves_budget_and_requires_shared_reads(self):
        traces = [source("65535 2 1 0 4 8\n131072 1 1 0 1 8\n196608 1 0 1 0 1"),
                  source("65536 1 1 0 0 2\n131072 1 1 0 1 8\n196608 1 1 0 1 8")]
        calibrate = prefault["calibrate"]
        self.assertEqual(calibrate([262144], traces, 2, 300000), [131072, 262144])
        self.assertEqual(calibrate([262144], traces, 5, 300000), [65536, 131072, 262144])
        for bad in ("", "0 1 0 1 0 0", "8 2 1 0 0 0", "0 1 1 0 2 1"):
            with self.assertRaises(ValueError):
                calibrate([], [source(bad)], 1, 9)

    def test_replay_format(self):
        original = "elide-prefault 2 100\nt 1000\nr 2000\nw 3000\n"
        self.assertEqual(prefault["render"](100, [65536], io.StringIO(original)),
                         "elide-prefault 2 100\nt 1000\nr 10000\n")
        with self.assertRaises(ValueError):
            prefault["render"](101, [], io.StringIO(original))

    def test_ties_do_not_follow_offsets_or_trace_line_order(self):
        report = "offset\tsize\tpartition\tlayout\tid\n8\t8\ta\t1\t0\n0\t8\tb\t2\t0\n"
        for trace in ("0 1 1 0 0 0\n8 1 1 0 0 0", "8 1 1 0 0 0\n0 1 1 0 0 0"):
            plan = Output()
            planner["compile_plan"](source(report), [source(trace)], plan, None, cache_aware=True)
            self.assertEqual(plan.getvalue().splitlines()[1:], ["a\t1\t0\t0", "b\t2\t0\t1"])

    def test_bad_inputs(self):
        for extra in ("40 8 p abc 0", "40 8 p def 4", "4 8 p abc 3"):
            with self.assertRaises(ValueError):
                planner["read_report"](source(self.report + extra.replace(" ", "\t")))
        for trace in ("8 8 1 0 1 1", "0 1 -1 0 1 1", "0 1 1 0 2 1"):
            with self.assertRaises(ValueError):
                planner["compile_plan"](source(self.report), [source(trace)], Output(), None)


if __name__ == "__main__":
    unittest.main()
