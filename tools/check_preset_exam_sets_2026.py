"""Read-only comparison of fixed sets with the Practice question bank."""

import argparse
import csv
import json
import subprocess
from pathlib import Path

from generate_preset_exam_sets_2026 import (
    BANK,
    MATRIX,
    POLICY,
    POLICY_ID,
    canonical_sha256,
    generate,
    ordinary_group_counts,
    require,
)


QUESTIONS_SQL = """
SELECT COALESCE(
    json_agg(json_build_object(
        'id', id,
        'sourceQuestionId', source_question_id,
        'chapter', chapter,
        'isCritical', is_critical,
        'applicableLicenses', applicable_licenses,
        'criticalLicenses', critical_licenses
    ) ORDER BY source_question_id),
    '[]'::json
)::text
FROM questions
WHERE bank_version = 'dts-2026-600-v1'
  AND is_active IS TRUE AND deleted_at IS NULL;
"""

COUNTS_SQL = """
SELECT (SELECT COUNT(*) FROM preset_exam_sets) || '|' ||
       (SELECT COUNT(*) FROM preset_exam_set_questions) || '|' ||
       (SELECT COUNT(*) FROM exams
        WHERE preset_exam_set_id IS NOT NULL);
"""


def query(container, sql):
    command = [
        "docker",
        "exec",
        container,
        "psql",
        "-U",
        "postgres",
        "-d",
        "dts_practice",
        "-X",
        "-A",
        "-t",
        "-v",
        "ON_ERROR_STOP=1",
        "-c",
        sql,
    ]

    result = subprocess.run(
        command,
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=False,
    )

    require(
        result.returncode == 0,
        "Không đọc được database Practice: "
        + result.stderr.strip(),
    )

    return result.stdout.strip()


def load_audit(path):
    """Read the single-bank export made by 02-dts_practice.sql, without Docker."""
    required = {"db_name", "exported_at", "kind", "record_id", "source_id",
                "chapter", "is_critical", "is_active", "status",
                "applicable_licenses", "critical_licenses"}
    active, timestamps = [], set()
    with Path(path).open(encoding="utf-8-sig", newline="") as stream:
        reader = csv.DictReader(stream)
        require(required <= set(reader.fieldnames or []), "Sai định dạng CSV 02-dts_practice")
        for row in reader:
            require(row["db_name"] == "dts_practice" and row["exported_at"],
                    "CSV không thuộc dts_practice hoặc thiếu thời điểm")
            timestamps.add(row["exported_at"])
            if row["kind"] != "QUESTION":
                continue
            require(row["status"] in ("PRESENT", "DELETED")
                    and row["is_active"] in ("true", "false"), "Trạng thái câu không hợp lệ")
            if row["status"] != "PRESENT" or row["is_active"] != "true":
                continue
            require(row["is_critical"] in ("true", "false"), "Thiếu nhãn điểm liệt")
            active.append(dict(
                id=int(row["record_id"]), sourceQuestionId=int(row["source_id"]),
                chapter=int(row["chapter"]), isCritical=row["is_critical"] == "true",
                applicableLicenses=json.loads(row["applicable_licenses"] or "[]"),
                criticalLicenses=json.loads(row["critical_licenses"] or "[]"),
            ))
    require(len(timestamps) == 1, "CSV rỗng hoặc ghép nhiều thời điểm")
    return active


def verify(manifest, source, rules, rows):
    require(
        manifest.get("bankVersion") == BANK,
        "Manifest sai phiên bản",
    )
    require(
        manifest.get("matrixPolicyVersion") == POLICY_ID
        and manifest.get("matrixPolicySha256") == canonical_sha256(POLICY),
        "Manifest sai chính sách ma trận",
    )
    require(
        manifest.get("questionsSha256") == canonical_sha256(source)
        and manifest.get("criticalRulesSha256") == canonical_sha256(rules),
        "Manifest sai digest nguồn",
    )
    require(
        isinstance(rows, list) and len(rows) == 600,
        f"Practice cần đúng 600 câu {BANK}, "
        f"hiện có {len(rows)}",
    )

    db = {
        row["sourceQuestionId"]: row
        for row in rows
    }

    require(
        len(db) == 600
        and set(db) == set(range(1, 601)),
        "Practice bị thiếu hoặc trùng source_question_id",
    )
    require(
        len({row["id"] for row in rows}) == 600,
        "Practice bị trùng ID bản ghi câu hỏi",
    )

    critical_by_license = rules[
        "criticalQuestionIdsByLicense"
    ]

    for question in source:
        source_id = question["id"]
        row = db[source_id]

        expected_critical = {
            license_class
            for license_class in MATRIX
            if source_id in critical_by_license[
                license_class
            ]
        }

        require(
            row["chapter"] == question["chapter_id"],
            f"Câu nguồn {source_id}: chương không khớp",
        )
        require(
            row["isCritical"] is question["is_critical"],
            f"Câu nguồn {source_id}: is_critical không khớp",
        )
        require(
            set(row["applicableLicenses"] or [])
            == set(question["applicable_licenses"]),
            f"Câu nguồn {source_id}: hạng áp dụng không khớp",
        )
        require(
            set(row["criticalLicenses"] or [])
            == expected_critical,
            f"Câu nguồn {source_id}: nhãn điểm liệt không khớp",
        )

    require(
        len(manifest["sets"]) == 300,
        "Manifest cần đúng 300 đề",
    )

    for item in manifest["sets"]:
        license_class = item["licenseClass"]
        total, minutes, required, quotas = MATRIX[
            license_class
        ]
        source_ids = item["sourceQuestionIds"]
        label = f"{license_class}-{item['code']}"

        require(
            len(source_ids)
            == len(set(source_ids))
            == total,
            f"Đề {label}: thiếu hoặc trùng câu",
        )
        require(
            item["totalQuestions"] == total
            and item["durationMinutes"] == minutes
            and item["requiredCorrect"] == required,
            f"Đề {label}: sai thời gian hoặc điểm đạt",
        )

        critical_ids = set(
            critical_by_license[license_class]
        )

        require(
            set(source_ids) & critical_ids
            == {item["criticalSourceQuestionId"]},
            f"Đề {label}: sai câu điểm liệt",
        )

        ordinary_chapters = []

        for source_id in source_ids:
            row = db[source_id]

            require(
                license_class
                in row["applicableLicenses"],
                f"Đề {label}: câu {source_id} sai hạng",
            )

            if source_id not in critical_ids:
                ordinary_chapters.append(row["chapter"])

        require(
            ordinary_group_counts(ordinary_chapters, quotas) == quotas,
            f"Đề {label}: sai ma trận chương",
        )

    return {
        item["id"]: [
            db[source_id]["id"]
            for source_id in item["sourceQuestionIds"]
        ]
        for item in manifest["sets"]
    }


def main():
    repo = Path(__file__).resolve().parent.parent

    parser = argparse.ArgumentParser(
        description=__doc__
    )
    parser.add_argument(
        "--manifest",
        type=Path,
        default=(
            repo
            / "data/preset-exams/2026/sets.json"
        ),
    )
    parser.add_argument(
        "--source-dir",
        type=Path,
        default=(
            repo.parent
            / "dts-content-builder"
            / "data/question-banks/2026/600"
        ),
    )
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument("--csv", type=Path, help="CSV from 02-dts_practice.sql (v1)")
    inputs.add_argument("--container", help="Explicit Docker container for isolated tests only")

    args = parser.parse_args()

    source = json.loads(
        (args.source_dir / "questions.json").read_text(
            encoding="utf-8-sig"
        )
    )
    rules = json.loads(
        (
            args.source_dir
            / "critical-by-license.json"
        ).read_text(encoding="utf-8-sig")
    )
    manifest = json.loads(
        args.manifest.read_text(
            encoding="utf-8-sig"
        )
    )

    require(
        manifest == generate(args.source_dir),
        "Manifest khác nguồn hoặc thuật toán; "
        "dừng để kiểm tra",
    )

    rows = (load_audit(args.csv) if args.csv is not None
            else json.loads(query(args.container, QUESTIONS_SQL)))
    mapped = verify(
        manifest,
        source,
        rules,
        rows,
    )
    counts = query(args.container, COUNTS_SQL) if args.container else None

    require(
        len(mapped) == 300,
        "Thiếu ánh xạ đề",
    )
    require(
        sum(map(len, mapped.values())) == 11700,
        "Thiếu ánh xạ câu",
    )

    first_id = manifest["sets"][0]["id"]
    source_48_id = next(
        row["id"]
        for row in rows
        if row["sourceQuestionId"] == 48
    )

    print(
        "CHECK OK: metadata của 600 câu Practice "
        "khớp JSON nguồn"
    )
    print(
        "300 bộ đề / 11700 vị trí câu "
        "ánh xạ được vào Practice"
    )
    print(
        "A1-01: nguồn 48 -> Practice ID",
        source_48_id,
        "; số câu:",
        len(mapped[first_id]),
    )
    if counts is not None:
        print("preset_sets|preset_questions|attempts =", counts)
    else:
        print("CSV overlay only: kiểm tra ánh xạ đề đích, chưa xác nhận đã phát hành.")
    print("CHECK PASS | 600 active | 300 presets | 11700 items | writes=0")


if __name__ == "__main__":
    main()
