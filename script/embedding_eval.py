"""Offline episode embedding benchmark. Private inputs/outputs belong OUTSIDE git.

Usage: python3 script/embedding_eval.py --corpus ~/.isaac/embedding-eval/sample.json \
  --cases ~/.isaac/embedding-eval/cases.json --model nomic-embed-text
Requires numpy (install in a host-local venv); baseline uses existing corpus vectors;
local models use Ollama's /api/embed. The input text is private: do not commit it.
"""
import argparse
import json
import math
import time
import urllib.request
from collections import defaultdict
from pathlib import Path

import numpy as np


def prefix(model, kind, text):
    if model.startswith('nomic-embed-text'):
        return ('search_query: ' if kind == 'query' else 'search_document: ') + text
    if model.startswith('mxbai-embed-large') and kind == 'query':
        return 'Represent this sentence for searching relevant passages: ' + text
    if model.startswith('qwen3-embedding') and kind == 'query':
        return 'Instruct: Retrieve relevant episodes from a personal conversation history.\nQuery: ' + text
    if model.startswith('snowflake-arctic-embed2') and kind == 'query':
        return 'Represent this sentence for searching relevant passages: ' + text
    return text


def embed(model, inputs, url='http://localhost:11434'):
    request = urllib.request.Request(url + '/api/embed',
                                     json.dumps({'model': model, 'input': inputs, 'truncate': True,
                                                 'keep_alive': '5m'}).encode(),
                                     {'Content-Type': 'application/json'})
    with urllib.request.urlopen(request, timeout=300) as response:
        vectors = json.load(response)['embeddings']
    if len(vectors) != len(inputs):
        raise ValueError('Embedding response length does not match input length')
    return vectors


def cosine(a, b):
    if len(a) != len(b):
        raise ValueError('Mixed embedding dimensions')
    dot = sum(x*y for x, y in zip(a, b))
    norm = math.sqrt(sum(x*x for x in a)*sum(y*y for y in b))
    return dot/norm if norm else 0.


def rank(query_vector, corpus):
    episodes = defaultdict(lambda: -1.)
    for row in corpus:
        episode = row['id'].rsplit('/', 2)[0]
        episodes[episode] = max(episodes[episode], cosine(query_vector, row['vector']))
    return sorted(episodes.items(), key=lambda entry: (-entry[1], entry[0]))


def metrics(cases, ranked):
    answerable = [(set(case['answers']), [x if isinstance(x, str) else x[0] for x in ranks])
                  for case, ranks in zip(cases, ranked) if case['answers']]
    n = len(answerable)
    if not n:
        return {'recall@1': None, 'recall@5': None, 'mrr': None}
    positions = [next((i + 1 for i, episode in enumerate(ranks) if episode in answers), None)
                 for answers, ranks in answerable]
    return {'recall@1': sum(p == 1 for p in positions)/n,
            'recall@5': sum(p is not None and p <= 5 for p in positions)/n,
            'mrr': sum(1/p for p in positions if p)/n}


def floor_errors(cases, ranked, floor):
    false_positive = false_negative = 0
    for case, ranks in zip(cases, ranked):
        accepted = bool(ranks and ranks[0][1] >= floor)
        false_positive += int(accepted and not case['answers'])
        false_negative += int(not accepted and bool(case['answers']))
    return {'false_negative': false_negative, 'false_positive': false_positive}


def run(corpus_path, cases_path, model, url):
    corpus = json.loads(Path(corpus_path).read_text())
    cases = json.loads(Path(cases_path).read_text())
    if not corpus or not cases:
        raise ValueError('Corpus and labeled cases must both be nonempty')
    if any(not case.get('query') or 'answers' not in case for case in cases):
        raise ValueError('Each case needs query and answers (empty list for no-answer)')
    start = time.monotonic()
    if model == 'text-embedding-3-small':
        if any('baseline' not in row for row in corpus):
            raise ValueError('Baseline vectors missing from corpus')
        vectors = [row['baseline'] for row in corpus]
        document_seconds = 0.  # Already embedded; never send private text to an outside service.
    else:
        vectors = []
        for start_index in range(0, len(corpus), 16):
            batch = corpus[start_index:start_index+16]
            vectors.extend(embed(model, [prefix(model, 'document', row['text']) for row in batch], url))
        document_seconds = time.monotonic() - start
    if len(vectors) != len(corpus):
        raise ValueError('Document vectors missing')
    rows = [{'id': row['id'], 'vector': vector} for row, vector in zip(corpus, vectors)]
    query_times = []
    ranked = []
    matrix = np.asarray(vectors, dtype=np.float32)
    matrix /= np.maximum(np.linalg.norm(matrix, axis=1, keepdims=True), 1e-12)
    episode_ids = [row['id'].rsplit('/', 2)[0] for row in rows]
    for case in cases:
        if model == 'text-embedding-3-small':
            if 'baseline' not in case:
                raise ValueError('Baseline query vector missing; supply one from existing OpenAI configuration')
            vector = case['baseline']
        else:
            start = time.monotonic()
            vector = embed(model, [prefix(model, 'query', case['query'])], url)[0]
            query_times.append(time.monotonic() - start)
        scores = matrix @ (np.asarray(vector, dtype=np.float32) / max(np.linalg.norm(vector), 1e-12))
        episodes = defaultdict(lambda: -1.)
        for episode, score in zip(episode_ids, scores):
            episodes[episode] = max(episodes[episode], float(score))
        ranked.append(sorted(episodes.items(), key=lambda entry: (-entry[1], entry[0])))
    return {'model': model, 'rows': len(rows), 'episodes': len({r['id'].rsplit('/', 2)[0] for r in rows}),
            'queries': len(cases), 'answerable': sum(bool(c['answers']) for c in cases),
            'dims': len(vectors[0]), 'int8_vector_bytes': len(rows)*len(vectors[0]),
            'document_seconds': document_seconds,
            'query_seconds_mean': sum(query_times)/len(query_times) if query_times else None,
            'ranking': metrics(cases, ranked),
            'floor_0.47': floor_errors(cases, ranked, .47),
            'floor_sweep': {str(round(i/100, 2)): floor_errors(cases, ranked, i/100)
                            for i in range(20, 81, 5)}}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--corpus', required=True)
    parser.add_argument('--cases', required=True)
    parser.add_argument('--model', required=True)
    parser.add_argument('--url', default='http://localhost:11434')
    args = parser.parse_args()
    print(json.dumps(run(args.corpus, args.cases, args.model, args.url), indent=2))
