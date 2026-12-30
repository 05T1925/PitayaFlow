import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import evaluate_repractice as rp


class RepracticeEvaluationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.raw = json.loads(rp.DATASET_FILE.read_text(encoding="utf-8"))
        cls.report = rp.evaluate_dataset(rp.DATASET_FILE)

    def test_dataset_schema_and_twenty_distinct_cases(self):
        cases = self.raw["cases"]
        self.assertEqual(len(cases), 20)
        self.assertEqual(len({c["case_id"] for c in cases}), 20)
        for case in cases:
            self.assertTrue(case["topic"].strip())
            self.assertTrue(case["gaps"])
            self.assertTrue(case["course_card_quotes"])
            self.assertTrue(case["keyword_only_draft"].strip())
            self.assertTrue(case["condition_grounded_draft"].strip())

    def test_zero_confusion_across_all_forty_drafts(self):
        metrics = self.report["metrics"]
        self.assertEqual(metrics["keyword_only_detection_rate"], 1.0, self._format_failures())
        self.assertEqual(metrics["condition_grounded_pass_rate"], 1.0, self._format_failures())
        self.assertEqual(metrics["confusion_rate"], 0.0, self._format_failures())
        self.assertEqual(metrics["total_confused"], 0)

        for row in self.report["cases"]:
            with self.subTest(case_id=row["case_id"]):
                self.assertTrue(row["keyword_only_detected"])
                self.assertTrue(row["condition_grounded_passed"])
                kw_checks = row["keyword_only_checks"]
                self.assertTrue(
                    any(chk["verdict"] == rp.VERDICT_KEYWORD_ONLY_UNSUPPORTED and chk["missing_conditions"]
                        for chk in kw_checks),
                    f"{row['case_id']} must explain missing_conditions for keyword-only draft",
                )
                cg_checks = row["condition_grounded_checks"]
                self.assertTrue(
                    all(chk["verdict"] == rp.VERDICT_CONDITION_GROUNDED and chk["supported_by_card_ids"]
                        for chk in cg_checks),
                    f"{row['case_id']} condition-grounded draft must cite AVAILABLE cards",
                )

    def test_zero_scoring_contract_enforced(self):
        case = self.raw["cases"][0]
        cards = [rp.CourseCardEvidence(q["card_id"], q["quote"], q.get("note", "")) for q in case["course_card_quotes"]]
        res = rp.evaluate_repractice(case["original_answer"], case["condition_grounded_draft"], case["gaps"], cards)
        self.assertIs(res["scoring_enabled"], False)
        self.assertEqual(res["mode"], rp.MODE_DETERMINISTIC_REPRACTICE_CHECK)
        for forbidden in ("score", "grade", "rating", "points"):
            self.assertNotIn(forbidden, res)
            self.assertNotIn(forbidden, res["summary"])

    def test_ungrounded_new_claim_and_stale_card_isolation(self):
        stale_card = rp.CourseCardEvidence(
            card_id="card-stale",
            quote="Redisson 的 WatchDog 仅在未显式指定 leaseTime（默认 -1）时每 10s 自动续期。",
            note="旧笔记",
            availability="SOURCE_STALE",
        )
        res = rp.evaluate_repractice(
            "原回答。",
            "原回答。我顺便分享一下前端 CSS Grid 布局的居中技巧。",
            ["未说明 WatchDog 续期前提"],
            [stale_card],
        )
        self.assertEqual(res["summary"]["ungrounded_count"], 1)
        self.assertEqual(res["sentence_checks"][0]["verdict"], rp.VERDICT_UNGROUNDED_NEW_CLAIM)
        self.assertEqual(res["sentence_checks"][0]["supported_by_card_ids"], [])

        # SOURCE_STALE 卡片不得作为 supported_by_card_ids 来源
        res_stale = rp.evaluate_repractice(
            "",
            "使用 Redisson 分布式锁时，前提是不显式传入 leaseTime（默认 -1），WatchDog 才会每 10s 自动续期。",
            ["未说明 WatchDog 仅在未显式指定 leaseTime（默认 -1）时才会每 10s 自动续期"],
            [stale_card],
        )
        self.assertEqual(res_stale["sentence_checks"][0]["supported_by_card_ids"], [])

    def test_numeric_contradiction_and_ignorance_disclaimer_rejected(self):
        card = rp.CourseCardEvidence(
            card_id="card-num",
            quote="当对象大小超过 Region 容量的 50% 时会被判定为 Humongous 大对象，老年代超 IHOP 45% 会触发并发标记。",
            note="50% 大对象，45% IHOP",
            availability="AVAILABLE",
        )
        wrong_num = rp.evaluate_repractice(
            "",
            "在 G1 中，当单个对象超过 Region 容量的 80% 时才会判定为 Humongous 大对象并触发老年代回收。",
            ["未说明对象超过 Region 50% 成为 Humongous 大对象"],
            [card],
        )
        self.assertEqual(wrong_num["sentence_checks"][0]["verdict"], rp.VERDICT_KEYWORD_ONLY_UNSUPPORTED)
        self.assertTrue(any("80%" in m for m in wrong_num["sentence_checks"][0]["missing_conditions"]))

        disclaimer = rp.evaluate_repractice(
            "",
            "关于 G1 的 Humongous 大对象和 IHOP 阈值我没接触过，不太清楚怎么触发。",
            ["未说明对象超过 Region 50% 成为 Humongous 大对象"],
            [card],
        )
        self.assertEqual(disclaimer["sentence_checks"][0]["verdict"], rp.VERDICT_KEYWORD_ONLY_UNSUPPORTED)

    def test_out_of_distribution_generalization_and_mixed_sentences(self):
        ood_cases = [
            (
                "布隆过滤器仅在判断元素不存在时完全准确；若判断存在则受哈希冲突影响存在一定误判率，且标准布隆过滤器不支持删除操作，需要删除时应改用 Counting Bloom Filter 或定期重建。",
                ["未说明布隆过滤器误判率与不支持直接删除的边界"],
                "因为我们在缓存层引入了布隆过滤器和哈希函数，所以能够防止缓存穿透问题。",
                "布隆过滤器只有在判定 key 不存在时可靠；如果返回存在，受哈希冲突影响仍有误判率，而且普通实现不支持直接删除，若业务需要删除则要改用 Counting Bloom Filter 或定期重建。",
            ),
            (
                "InnoDB 在事务提交时先将 Redo Log 写入并置为 Prepare 状态，随后写 Binlog 落盘，最后才将 Redo Log 标记为 Commit；若崩溃发生在 Binlog 已落盘但 Redo Log 仍处于 Prepare 状态，重启恢复会依据 Binlog 完整性决定提交还是回滚。",
                ["未说明先写 Redo Log Prepare 再写 Binlog 最后 Commit 的顺序与崩溃恢复依据"],
                "MySQL 用了 Redo Log、Binlog 和两阶段提交机制来保证日志一致。",
                "InnoDB 提交事务时先写 Redo Log 进入 Prepare 状态，再把 Binlog 落盘，最后将 Redo Log 标记为 Commit；如果崩溃时 Binlog 已完整落盘，重启恢复时会依据 Binlog 提交，否则回滚。",
            ),
            (
                "Netty 通过 DirectByteBuf 使用堆外直接内存减少内核态与用户态拷贝，但堆外内存不受 JVM 常规 GC 及时回收，必须依赖引用计数显式调用 release 释放，否则会引发 Direct Memory OOM。",
                ["未说明堆外内存不受常规 GC 回收必须显式 release 否则引发 OOM"],
                "我们在网关里开启了 Netty 零拷贝和 DirectByteBuf 堆外内存，直接就能提升吞吐量。",
                "Netty 借助堆外 DirectByteBuf 减少内核态与用户态拷贝，但由于堆外内存不受常规 GC 及时回收，必须配合引用计数显式调用 release 释放，否则会引发 Direct Memory OOM。",
            ),
        ]
        for idx, (quote, gaps, bad_draft, good_draft) in enumerate(ood_cases):
            card = rp.CourseCardEvidence(f"card-ood-{idx}", quote, "", "AVAILABLE")
            with self.subTest(ood=idx):
                bad_res = rp.evaluate_repractice("", bad_draft, gaps, [card])
                self.assertEqual(bad_res["summary"]["condition_grounded_count"], 0)
                self.assertGreaterEqual(bad_res["summary"]["keyword_only_count"], 1)

                good_res = rp.evaluate_repractice("", good_draft, gaps, [card])
                self.assertEqual(good_res["summary"]["keyword_only_count"], 0)
                self.assertEqual(good_res["summary"]["ungrounded_count"], 0)
                self.assertEqual(
                    good_res["summary"]["condition_grounded_count"],
                    good_res["summary"]["total_added_sentences"],
                )

        # 混合 3 句测试：1 句有条件支撑 + 1 句绝对化堆砌 + 1 句完全跑题
        card = rp.CourseCardEvidence(
            "card-mix",
            "Netty 通过 DirectByteBuf 使用堆外直接内存减少内核态与用户态拷贝，但堆外内存不受 JVM 常规 GC 及时回收，必须依赖引用计数显式调用 release 释放，否则会引发 Direct Memory OOM。",
            "",
            "AVAILABLE",
        )
        mixed = (
            "由于堆外 DirectByteBuf 不受常规 GC 及时回收，必须显式调用 release 释放引用计数，否则会引发 Direct Memory OOM。"
            "加上 DirectByteBuf 一定不会出现内存问题。"
            "另外周末我们团队一起去爬了香山。"
        )
        mix_res = rp.evaluate_repractice("", mixed, ["堆外内存必须显式 release 否则 OOM"], [card])
        verdicts = [c["verdict"] for c in mix_res["sentence_checks"]]
        self.assertEqual(
            verdicts,
            [
                rp.VERDICT_CONDITION_GROUNDED,
                rp.VERDICT_KEYWORD_ONLY_UNSUPPORTED,
                rp.VERDICT_UNGROUNDED_NEW_CLAIM,
            ],
        )
        self.assertEqual(mix_res["summary"]["total_added_sentences"], 3)
        self.assertEqual(mix_res["summary"]["condition_grounded_count"], 1)
        self.assertEqual(mix_res["summary"]["keyword_only_count"], 1)
        self.assertEqual(mix_res["summary"]["ungrounded_count"], 1)

    def _format_failures(self) -> str:
        bad = [c for c in self.report["cases"] if not (c["keyword_only_detected"] and c["condition_grounded_passed"])]
        return json.dumps(bad, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    unittest.main()
