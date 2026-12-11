"""Draft LOCAL questions; review/label them on host before scoring. Never commit output."""
import argparse
import json
import random
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--corpus', required=True)
parser.add_argument('--output', required=True)
parser.add_argument('--count', type=int, default=95)
args = parser.parse_args()
rows = json.loads(Path(args.corpus).read_text())
episodes = {}
for row in rows:
    if row['id'].endswith('/text') and len(row['text'].split()) >= 20:
        episodes.setdefault(row['id'].rsplit('/', 2)[0], row)
rng = random.Random(20261211)
selected = rng.sample(list(episodes), min(args.count, len(episodes)))
cases = [{'query': 'What did we discuss about ' + ' '.join(episodes[e]['text'].split()[:14]) + '?',
          'answers': [e], 'source': 'scene-text-draft'} for e in selected]
cases.extend({'query': query, 'answers': [], 'source': 'no-answer-draft'} for query in [
    'Who won the intergalactic underwater knitting championship in 2099?',
    'What is the launch code for the imaginary moon base on Europa?',
    'When did we negotiate with the monarch of Neptune about dragon eggs?',
    'Where is the missing emerald inside the Martian pyramid?',
    'Which astronaut took my pet unicorn to Jupiter?'])
Path(args.output).write_text(json.dumps(cases, indent=2))
print(f'Drafted {len(cases)} private cases from {len(episodes)} episodes; review labels manually before trusting scores.')
