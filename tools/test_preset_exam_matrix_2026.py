"""Offline tests: policy, source generation and verifier. No Docker or API."""
from collections import Counter
from contextlib import redirect_stdout
from copy import deepcopy
from io import StringIO
import json
from pathlib import Path
import unittest
import csv
import tempfile

from generate_preset_exam_sets_2026 import (
    BANK, MATRIX, POLICY, ORIGINAL_SETS_SHA256, load_baseline, canonical_sha256, generate, ordinary_group_counts,
)
from check_preset_exam_sets_2026 import verify, load_audit, QUESTIONS_SQL

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT.parent / "dts-content-builder/data/question-banks/2026/600"
MANIFEST = ROOT / "data/preset-exams/2026/sets.json"


class PresetMatrixTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.questions = json.loads((SOURCE / "questions.json").read_text(encoding="utf-8-sig"))
        cls.rules = json.loads((SOURCE / "critical-by-license.json").read_text(encoding="utf-8-sig"))
        cls.by_id = {q["id"]: q for q in cls.questions}
        critical = cls.rules["criticalQuestionIdsByLicense"]
        # Synthetic question rows based on the source; this does NOT test real DB state.
        cls.rows = [
            dict(id=q["id"], sourceQuestionId=q["id"], chapter=q["chapter_id"],
                 isCritical=q["is_critical"], applicableLicenses=q["applicable_licenses"],
                 criticalLicenses=[lic for lic, ids in critical.items() if q["id"] in ids])
            for q in cls.questions
        ]
        with redirect_stdout(StringIO()):
            cls.generated = generate(SOURCE)

    def test_csv_keeps_only_live_versions(self):
        fields = "db_name exported_at kind record_id source_id chapter is_critical is_active status applicable_licenses critical_licenses".split()
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "audit.csv"
            def write(extra):
                with path.open("w", newline="", encoding="utf-8-sig") as stream:
                    out = csv.writer(stream)
                    out.writerow(fields)
                    for r in self.rows:
                        out.writerow(["dts_practice", "T", "QUESTION", r["id"], r["sourceQuestionId"],
                                      r["chapter"], str(r["isCritical"]).lower(), "true", "PRESENT",
                                      json.dumps(r["applicableLicenses"]), json.dumps(r["criticalLicenses"])])
                    for i, (active, status) in enumerate(extra, 1):
                        out.writerow(["dts_practice", "T", "QUESTION", 9000+i, i, 1, "false",
                                      active, status, "[]", "[]"])
            write([("false", "DELETED"), ("false", "PRESENT"), ("true", "DELETED")])
            rows = load_audit(path)
            self.assertEqual(rows, self.rows)
            self.assertEqual(len(verify(self.generated, self.questions, self.rules, rows)), 300)
            write([("true", "PRESENT")])
            with self.assertRaises(ValueError):
                verify(self.generated, self.questions, self.rules, load_audit(path))

    def test_fail_closed_when_missing_or_duplicate(self):
        for rows in [self.rows[:-1], self.rows[:-1] + [self.rows[0]],
                     self.rows[:-1] + [dict(self.rows[-1], id=self.rows[0]["id"])]]:
            with self.assertRaises(ValueError):
                verify(self.generated, self.questions, self.rules, rows)
        self.assertIn("is_active IS TRUE", QUESTIONS_SQL)
        self.assertIn("deleted_at IS NULL", QUESTIONS_SQL)

    def test_all_15_policy_profiles(self):
        motor = {(1,): 8, (2,): 1, (3, 4): 1, (5,): 8, (6,): 6}
        for lic, passing in (("A1", 21), ("A", 23), ("B1", 23)):
            self.assertEqual(MATRIX[lic], (25, 19, passing, motor))
        for lic, total, minutes, passed, counts in (
            ("B", 30, 20, 27, [8, 1, 1, 1, 9, 9]),
            ("C1", 35, 22, 32, [10, 1, 2, 1, 10, 10]),
            ("C", 40, 24, 36, [10, 1, 2, 1, 14, 11]),
            *((lic, 45, 26, 41, [10, 1, 2, 1, 16, 14])
              for lic in ("D1", "D2", "D", "BE", "C1E", "CE", "D1E", "D2E", "DE")),
        ):
            self.assertEqual(MATRIX[lic], (total, minutes, passed,
                             {(n,): quota for n, quota in enumerate(counts, 1)}))
        self.assertEqual(len(MATRIX), 15)
        self.assertEqual(ordinary_group_counts([3], motor), {(3, 4): 1})
        self.assertEqual(ordinary_group_counts([4], motor), {(3, 4): 1})

    def test_manifest_matches_source_and_policy(self):
        actual = json.loads(MANIFEST.read_text(encoding="utf-8-sig"))
        self.assertEqual(actual, self.generated)
        self.assertEqual(actual["bankVersion"], BANK)
        self.assertEqual(actual["matrixPolicySha256"], canonical_sha256(POLICY))
        self.assertEqual(len(actual["sets"]), 300)
        self.assertEqual(len({x["id"] for x in actual["sets"]}), 300)
        self.assertEqual(Counter(x["licenseClass"] for x in actual["sets"]),
                         Counter({lic: 20 for lic in MATRIX}))
        self.assertEqual(sum(len(x["sourceQuestionIds"]) for x in actual["sets"]), 11700)
        mapped = verify(actual, self.questions, self.rules, self.rows)
        self.assertEqual(len(mapped), 300)

    def test_preserve_original_order_and_critical(self):
        baseline = load_baseline()
        before = deepcopy(self.generated["sets"])
        changes = Counter()
        for old, item in zip(before, self.generated["sets"]):
            lic, code = item["licenseClass"], item["code"]
            prior = baseline[lic][code]
            old["sourceQuestionIds"] = prior
            current = item["sourceQuestionIds"]
            self.assertEqual(len(prior), len(current))
            changed = sum(a != b for a, b in zip(prior, current))
            self.assertEqual(changed, len(set(prior) - set(current)))
            self.assertEqual(changed, 0 if lic in ("A", "A1", "B1") else
                             1 if lic in ("B", "C1", "C") else 3)
            critical = item["criticalSourceQuestionId"]
            self.assertEqual(prior.index(critical), current.index(critical))
            changes[changed] += 1
        # Verifies metadata including logical IDs and titles against the original Git snapshot.
        self.assertEqual(canonical_sha256(before), ORIGINAL_SETS_SHA256)
        self.assertEqual(changes, {0: 60, 1: 60, 3: 180})

    def test_deterministic_replay(self):
        with redirect_stdout(StringIO()):
            self.assertEqual(self.generated, generate(SOURCE))

    def test_verifier_rejects_wrong_group_quota(self):
        manifest = deepcopy(self.generated)
        item = next(x for x in manifest["sets"] if x["licenseClass"] == "B")
        ids = item["sourceQuestionIds"]
        critical = item["criticalSourceQuestionId"]
        old = next(q for q in ids if q != critical and self.by_id[q]["chapter_id"] == 6)
        excluded = set(ids) | set(self.rules["criticalQuestionIdsByLicense"]["B"])
        replacement = next(q["id"] for q in self.questions
                           if q["chapter_id"] == 5 and q["id"] not in excluded
                           and "B" in q["applicable_licenses"])
        ids[ids.index(old)] = replacement
        with self.assertRaisesRegex(ValueError, "sai ma trận chương"):
            verify(manifest, self.questions, self.rules, self.rows)

    def test_verifier_rejects_duplicate_and_bad_policy(self):
        manifest = deepcopy(self.generated)
        ids = manifest["sets"][0]["sourceQuestionIds"]
        ids[0] = ids[1]
        with self.assertRaisesRegex(ValueError, "thiếu hoặc trùng câu"):
            verify(manifest, self.questions, self.rules, self.rows)
        manifest = deepcopy(self.generated)
        manifest["matrixPolicySha256"] = "invalid"
        with self.assertRaisesRegex(ValueError, "sai chính sách"):
            verify(manifest, self.questions, self.rules, self.rows)


if __name__ == "__main__":
    unittest.main()
