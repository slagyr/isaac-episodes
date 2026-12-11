import importlib.util
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location('embedding_eval', Path(__file__).with_name('embedding_eval.py'))
eval = importlib.util.module_from_spec(spec)
spec.loader.exec_module(eval)


class EvaluationTests(unittest.TestCase):
    def test_rank_groups_scene_rows_by_episode(self):
        corpus = [{'id': 'crew/a/s1/text', 'vector': [1, 0]},
                  {'id': 'crew/a/s2/text', 'vector': [0, 1]},
                  {'id': 'crew/b/s3/text', 'vector': [0.8, 0.6]}]
        ranks = eval.rank([1, 0], corpus)
        self.assertEqual(['crew/a', 'crew/b'], [x[0] for x in ranks])
        self.assertAlmostEqual(1., ranks[0][1])

    def test_metrics_recall_and_reciprocal_rank(self):
        ranked = [['a', 'b'], ['c', 'b'], ['b', 'a']]
        cases = [{'answers': ['a']}, {'answers': ['b']}, {'answers': ['z']}]
        self.assertEqual({'recall@1': 1/3, 'recall@5': 2/3, 'mrr': .5},
                         eval.metrics(cases, ranked))

    def test_floor_reports_false_positives_and_false_negatives(self):
        cases = [{'answers': ['a']}, {'answers': []}]
        ranked = [[('a', .46)], [('b', .48)]]
        self.assertEqual({'false_negative': 1, 'false_positive': 1},
                         eval.floor_errors(cases, ranked, .47))

    def test_qwen_document_and_query_use_different_prefixes(self):
        self.assertNotEqual(eval.prefix('qwen3-embedding:4b', 'query', 'hello'),
                            eval.prefix('qwen3-embedding:4b', 'document', 'hello'))
        self.assertEqual('search_document: hello', eval.prefix('nomic-embed-text', 'document', 'hello'))


if __name__ == '__main__':
    unittest.main()
