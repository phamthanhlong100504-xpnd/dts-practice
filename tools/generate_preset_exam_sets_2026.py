"""Repair fixed 2026 exam sets in place from their frozen pre-2262 order.

Default: dry run. --write creates a manifest; neither mode writes database.
"""

import argparse
import hashlib
import json
import uuid
from collections import Counter
from pathlib import Path

BANK = "dts-2026-600-v1"
SET_COUNT = 20

POLICY_PATH = Path(__file__).resolve().parent.parent / "src/main/resources/exam-matrix-policy.json"
POLICY_ID = "CSGT_2262_2025_600_V1"
EXPECTED_CLASSES = {
    "A1", "A", "B1", "B", "C1", "C", "D1", "D2", "D",
    "BE", "C1E", "CE", "D1E", "D2E", "DE",
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def load_matrix(policy):
    require(policy.get("id") == POLICY_ID and policy.get("bankVersion") == BANK,
            "Sai chính sách ma trận hoặc ngân hàng câu hỏi")
    matrix = {}
    for profile in policy["profiles"]:
        total = profile["totalQuestions"]
        minutes = profile["durationMinutes"]
        passing = profile["passingCorrectAnswers"]
        require(profile["criticalQuestionCount"] == 1, "Mỗi đề cần đúng một câu điểm liệt")
        require(type(total) is int and type(minutes) is int and type(passing) is int
                and 0 < passing <= total and minutes > 0, "Thông số thi không hợp lệ")
        quotas = {}
        seen = set()
        for topic in profile["topics"]:
            group = tuple(topic["sourceChapterIds"])
            count = topic["questionCount"]
            require(bool(group) and all(type(ch) is int and 1 <= ch <= 6 for ch in group)
                    and len(set(group)) == len(group) and not seen.intersection(group)
                    and type(count) is int and count > 0, "Nhóm chương không hợp lệ")
            quotas[group] = count
            seen.update(group)
        require(1 + sum(quotas.values()) == total, "Tổng quota không khớp")
        for license_class in profile["licenseClasses"]:
            require(license_class not in matrix, f"Trùng hạng {license_class}")
            matrix[license_class] = (total, minutes, passing, quotas.copy())
    require(set(matrix) == EXPECTED_CLASSES, "Chính sách phải đủ 15 hạng")
    return matrix


POLICY = json.loads(POLICY_PATH.read_text(encoding="utf-8-sig"))
MATRIX = load_matrix(POLICY)


def ordinary_group_counts(chapters, quotas):
    groups = {chapter: group for group in quotas for chapter in group}
    counts = Counter()
    for chapter in chapters:
        require(chapter in groups, f"Chương {chapter} ngoài ma trận")
        counts[groups[chapter]] += 1
    return dict(counts)


def canonical_sha256(value):
    content = json.dumps(
        value,
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    )
    return hashlib.sha256(content.encode("utf-8")).hexdigest()


def rank(*parts):
    content = "|".join(
        str(part) for part in (BANK, *parts)
    )
    return hashlib.sha256(content.encode("utf-8")).hexdigest()


def choose(pool, count, usage, *seed):
    require(
        len(pool) >= count,
        f"Không đủ câu cho {seed}: cần {count}, có {len(pool)}",
    )

    selected = sorted(
        pool,
        key=lambda question_id: (
            usage[question_id],
            rank(*seed, question_id),
        ),
    )[:count]

    for question_id in selected:
        usage[question_id] += 1

    return selected


# The immutable baseline contains ordered source IDs only, keyed by class and code.
# It is not a publication file. Never feed the output of a previous run back as input.
BASELINE_FILE = Path(__file__).with_name("preset_order_before_2262.json")
BASELINE_SHA256 = "e1e104e9b6119ea241924a2908b335f8a9f53c6acbd9eb2a96236a1e061a7b15"
ORIGINAL_SETS_SHA256 = "2a88c2f55293b5aa3d89fccae190fa847ae8b5be608c6fa6552b0ef7ef18e430"


def load_baseline():
    baseline = json.loads(BASELINE_FILE.read_text(encoding="utf-8-sig"))
    require(canonical_sha256(baseline) == BASELINE_SHA256,
            "Danh sách gốc trước 2262 đã thay đổi")
    return baseline


def rebalance(original, ordinary, quotas, critical_id, by_id, usage, license_class, code):
    """Keep each retained question in place. Only surplus slots may be replaced."""
    result = list(original)
    slots, additions = [], []
    for group, quota in quotas.items():
        indices = [i for i, q in enumerate(original)
                   if q != critical_id and by_id[q]["chapter_id"] in group]
        excess = len(indices) - quota
        if excess > 0:
            # Retain rare questions. Break ties deterministically within the set.
            indices.sort(key=lambda i: (-usage[original[i]],
                                        rank(license_class, code, "remove", original[i])))
            for i in indices[:excess]:
                slots.append(i)
                usage[original[i]] -= 1
        elif excess < 0:
            pool = [q for q in ordinary[group] if q not in original]
            additions.extend(choose(pool, -excess, usage, license_class, code, "add", group[0]))
    require(len(slots) == len(additions), f"{license_class}-{code}: sai số vị trí cần thay")
    for index, question_id in zip(sorted(slots), additions):
        result[index] = question_id
    return result


def generate(source_dir):
    questions = json.loads(
        (source_dir / "questions.json").read_text(
            encoding="utf-8-sig"
        )
    )
    rules = json.loads(
        (source_dir / "critical-by-license.json").read_text(
            encoding="utf-8-sig"
        )
    )
    critical_by_license = rules["criticalQuestionIdsByLicense"]

    require(
        rules.get("bankVersion") == BANK,
        "Sai phiên bản nhãn điểm liệt",
    )
    require(
        isinstance(questions, list) and len(questions) == 600,
        "Cần đúng 600 câu",
    )

    by_id = {
        question["id"]: question
        for question in questions
    }

    require(
        len(by_id) == 600
        and set(by_id) == set(range(1, 601)),
        "ID nguồn phải đủ 1–600",
    )
    require(
        sum(
            question["is_critical"] is True
            for question in questions
        ) == 60,
        "Bộ nguồn phải có đúng 60 câu điểm liệt",
    )
    require(
        set(critical_by_license) == set(MATRIX),
        "Danh sách 15 hạng không khớp",
    )

    expected_total = {
        "A1": 250,
        "A": 250,
        "B1": 300,
    }
    expected_critical = {
        "A1": 20,
        "A": 20,
        "B1": 30,
    }

    baseline = load_baseline()
    all_sets = []

    for license_class, (
        total,
        minutes,
        required_correct,
        quotas,
    ) in MATRIX.items():
        require(
            1 + sum(quotas.values()) == total,
            f"Ma trận {license_class} không đủ {total} câu",
        )

        eligible = {
            question_id
            for question_id, question in by_id.items()
            if license_class in question["applicable_licenses"]
        }

        require(
            len(eligible)
            == expected_total.get(license_class, 600),
            f"Tổng câu hạng {license_class} không đúng",
        )

        critical_list = critical_by_license[license_class]
        critical = set(critical_list)

        require(
            len(critical_list)
            == len(critical)
            == expected_critical.get(license_class, 60),
            f"Số câu điểm liệt hạng {license_class} không đúng",
        )
        require(
            critical <= eligible
            and all(
                by_id[question_id]["is_critical"] is True
                for question_id in critical
            ),
            f"Nhãn điểm liệt hạng {license_class} không khớp",
        )

        ordinary = {
            group: sorted(
                question_id
                for question_id in eligible - critical
                if by_id[question_id]["chapter_id"] in group
            )
            for group in quotas
        }

        for group, quota in quotas.items():
            require(
                len(ordinary[group]) >= quota,
                f"Hạng {license_class}, nhóm chương {group} "
                "thiếu câu thường",
            )

        prior = baseline[license_class]
        require(set(prior) == {f"{n:02d}" for n in range(1, SET_COUNT + 1)},
                f"Hạng {license_class} thiếu mã đề gốc")
        usage = Counter(q for ids in prior.values() for q in ids)
        class_sets = []

        for number in range(1, SET_COUNT + 1):
            code = f"{number:02d}"
            original = prior[code]
            require(len(original) == len(set(original)) == total
                    and set(original) <= eligible and len(set(original) & critical) == 1,
                    f"{license_class}-{code}: đề gốc không hợp lệ với ngân hàng này")
            critical_id, = set(original) & critical
            chosen = rebalance(original, ordinary, quotas, critical_id, by_id, usage,
                               license_class, code)
            changed = sum(a != b for a, b in zip(original, chosen))
            expected = {25: 0, 30: 1, 35: 1, 40: 1, 45: 3}[total]
            require(changed == expected and len(set(chosen)) == total
                    and set(chosen) <= eligible and set(chosen) & critical == {critical_id}
                    and chosen.index(critical_id) == original.index(critical_id),
                    f"{license_class}-{code}: thay đổi vượt phạm vi 2262")

            ordinary_count = ordinary_group_counts(
                (by_id[question_id]["chapter_id"] for question_id in chosen
                 if question_id != critical_id),
                quotas,
            )

            require(
                dict(ordinary_count) == quotas,
                f"Đề {license_class}-{number:02d} "
                "sai ma trận chương",
            )

            class_sets.append({
                "id": str(
                    uuid.uuid5(
                        uuid.NAMESPACE_URL,
                        f"dts:preset:{BANK}:"
                        f"{license_class}:{number:02d}",
                    )
                ),
                "code": f"{number:02d}",
                "title": (
                    "Đề thi thử lý thuyết GPLX "
                    f"{license_class} - Đề {number:02d}"
                ),
                "licenseClass": license_class,
                "bankVersion": BANK,
                "totalQuestions": total,
                "durationMinutes": minutes,
                "requiredCorrect": required_correct,
                "displayOrder": number,
                "criticalSourceQuestionId": critical_id,
                "sourceQuestionIds": chosen,
            })

        require(
            len({
                tuple(item["sourceQuestionIds"])
                for item in class_sets
            }) == SET_COUNT,
            f"Hạng {license_class} có đề bị trùng hoàn toàn",
        )

        all_sets.extend(class_sets)

        distinct_critical = len({
            item["criticalSourceQuestionId"]
            for item in class_sets
        })

        print(
            f"{license_class:4} | {SET_COUNT} đề | "
            f"{total} câu/đề | {minutes} phút | "
            f"{distinct_critical} câu điểm liệt khác nhau"
        )

    require(
        len(all_sets) == 15 * SET_COUNT,
        "Tổng bộ đề không đúng 300",
    )

    return {
        "schemaVersion": 1,
        "bankVersion": BANK,
        "generationMethod": "preserve-order-2262-v1",
        "matrixPolicyVersion": POLICY_ID,
        "matrixPolicySha256": canonical_sha256(POLICY),
        "questionsSha256": canonical_sha256(questions),
        "criticalRulesSha256": canonical_sha256(rules),
        "sets": all_sets,
    }


def main():
    repo = Path(__file__).resolve().parent.parent

    parser = argparse.ArgumentParser(
        description=__doc__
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
    parser.add_argument(
        "--output",
        type=Path,
        default=(
            repo
            / "data/preset-exams/2026/sets.json"
        ),
    )

    action = parser.add_mutually_exclusive_group()
    action.add_argument(
        "--dry-run",
        action="store_true",
    )
    action.add_argument(
        "--write",
        action="store_true",
    )

    args = parser.parse_args()
    manifest = generate(args.source_dir)

    content = (
        json.dumps(
            manifest,
            ensure_ascii=False,
            indent=2,
        ) + "\n"
    ).encode("utf-8")

    digest = hashlib.sha256(content).hexdigest()
    question_placements = sum(
        len(item["sourceQuestionIds"])
        for item in manifest["sets"]
    )

    print(
        f"OK: {len(manifest['sets'])} bộ đề, "
        f"{question_placements} lượt câu; SHA256={digest}"
    )
    print(
        "Mẫu A1-01:",
        manifest["sets"][0]["sourceQuestionIds"],
    )

    if not args.write:
        print("DRY RUN: chưa ghi file, chưa ghi database")
        return

    args.output.parent.mkdir(
        parents=True,
        exist_ok=True,
    )

    if args.output.exists():
        require(
            args.output.read_bytes() == content,
            f"File {args.output} đã tồn tại nhưng nội dung khác; "
            "không ghi đè",
        )
        print(f"File đã khớp: {args.output}")
        return

    args.output.write_bytes(content)
    print(
        f"Đã ghi: {args.output}; chưa ghi database"
    )


if __name__ == "__main__":
    main()
