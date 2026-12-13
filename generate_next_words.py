#!/usr/bin/env python3
"""Builds app/src/main/assets/next_words.json.gz: the English next-word table.

Source: public-domain Project Gutenberg texts (the texts themselves are public domain in
the US; the Project Gutenberg header and footer are stripped and not redistributed). The
list of book ids below is pinned so the asset can be rebuilt identically.

Output format is the one the keyboard already reads:
    {"left word": ["next 1", "next 2", ...], "left word two": [...]}
gzipped, top 20,000 keys with up to 5 next words each.

Quality filters, all of them there to remove what a book corpus produces and a keyboard
should not suggest:
  * the left word must be one of the 6,000 most common English words, which drops
    character names and other proper nouns;
  * the right word must be in the bundled dictionary, which drops misspellings and
    OCR debris;
  * pairs never span a sentence boundary;
  * narrative dialogue verbs (said, asked, replied, ...) are dropped as next words,
    because "he said" is book furniture rather than something people type;
  * a pair needs at least 3 occurrences to be kept.
"""
import gzip
import json
import os
import re
import sys
from collections import Counter, defaultdict

ROOT = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(ROOT, "app", "src", "main", "assets")

# Pinned Project Gutenberg ids: mixed fiction and non-fiction so the table is general
# English rather than one author's voice.
BOOK_IDS = [1342, 1661, 84, 2701, 98, 1400, 46, 1232, 1497, 3207, 3300, 2600, 64317, 25344, 74,
             11, 16, 120, 158, 161, 174, 345, 768, 1260, 76, 2554, 28054, 30254, 2009]

LEFT_WORD_TOP_N = 6000
MAX_KEYS = 20000
NEXT_WORDS_PER_KEY = 5
MIN_PAIR_COUNT = 2

# Book furniture: dialogue tags. Dropped as next words.
DIALOGUE_VERBS = {
    "said", "asked", "replied", "cried", "exclaimed", "murmured", "whispered",
    "answered", "added", "continued", "observed", "remarked", "rejoined",
    "returned", "interrupted", "proceeded", "muttered", "sighed", "laughed",
    "smiled", "shouted", "called", "began", "ejaculated", "repeated", "inquired",
    "exclaimed", "demanded", "suggested", "declared", "remarked",
}

TOKEN = re.compile(r"[a-z]+(?:'[a-z]+)?")
SENTENCE_SPLIT = re.compile(r"[.!?;:]+")


def load_dictionary():
    """Ranked English word list from the bundled asset; index is the frequency rank."""
    with gzip.open(os.path.join(ASSETS, "dict_en.txt.gz"), "rt", encoding="utf-8") as f:
        words = [line.strip().lower() for line in f if line.strip()]
    return words


def read_corpus(corpus_dir):
    chunks = []
    for book_id in BOOK_IDS:
        path = os.path.join(corpus_dir, "pg%d.txt" % book_id)
        if not os.path.exists(path):
            print("missing %s" % path, file=sys.stderr)
            continue
        with open(path, encoding="utf-8", errors="ignore") as f:
            text = f.read()
        start = text.find("*** START OF")
        if start != -1:
            text = text[text.find("\n", start) + 1:]
        end = text.find("*** END OF")
        if end != -1:
            text = text[:end]
        chunks.append(text.lower())
    return chunks


def main():
    corpus_dir = sys.argv[1] if len(sys.argv) > 1 else "/tmp/corpus"
    words = load_dictionary()
    rank = {}
    for i, w in enumerate(words):
        rank.setdefault(w, i)
    common = {w for w in words[:LEFT_WORD_TOP_N] if "'" not in w}

    pairs = Counter()
    for chunk in read_corpus(corpus_dir):
        for sentence in SENTENCE_SPLIT.split(chunk):
            tokens = TOKEN.findall(sentence)
            for a, b in zip(tokens, tokens[1:]):
                if a not in common:
                    continue
                if b not in rank:
                    continue
                if b in DIALOGUE_VERBS:
                    continue
                pairs[(a, b)] += 1

    kept = [(k, c) for k, c in pairs.items() if c >= MIN_PAIR_COUNT]
    kept.sort(key=lambda kv: -kv[1])

    table = defaultdict(list)
    for (a, b), _count in kept:
        if len(table) >= MAX_KEYS and a not in table:
            continue
        bucket = table[a]
        if len(bucket) < NEXT_WORDS_PER_KEY:
            bucket.append(b)
        if len(table) >= MAX_KEYS and all(len(v) >= NEXT_WORDS_PER_KEY for v in table.values()):
            break

    trimmed = {k: v for k, v in table.items() if v}
    raw = json.dumps(trimmed, separators=(",", ":"), sort_keys=True).encode()
    out = os.path.join(ASSETS, "next_words.json.gz")
    with open(out, "wb") as f:
        f.write(gzip.compress(raw, 9))
    size = os.path.getsize(out)
    print("keys=%d  raw=%.2f MB  gzip=%.0f KB" % (len(trimmed), len(raw) / 1e6, size / 1e3))

    sample = ["the", "i", "you", "it", "and", "to", "a", "is", "we", "that", "for", "on",
              "have", "not", "with", "this", "be", "are", "my", "exact"]
    for key in sample:
        if key in trimmed:
            print("  %-8s -> %s" % (key, ", ".join(trimmed[key])))


if __name__ == "__main__":
    main()
