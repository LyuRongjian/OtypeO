#!/usr/bin/env python3
"""Build the compact offline pinyin dictionary used by OtypeO.

Sources (all MIT licensed):
  * mozillazg/pinyin-data            - single character readings
  * mozillazg/phrase-pinyin-data     - phrase readings (polyphonic words)
  * fxsjy/jieba (dict.txt)           - word frequency

Output: app/src/main/assets/dict.txt
Each line is:  <plain pinyin>\t<frequency>\t<word>
Lines are sorted by frequency, descending.

Usage:
  python tools/build_dict.py <raw_dir> <out_file>
where <raw_dir> contains char_pinyin.txt, phrase_pinyin.txt, jieba_dict.txt.
"""
import math
import os
import re
import sys
import unicodedata
from collections import Counter

CJK_RE = re.compile(r'^[\u4e00-\u9fff]+$')
LOWER_RE = re.compile(r'^[a-z]+$')
MAX_WORD_LEN = 4
MIN_WORD_FREQ = 60


def strip_tone(syllable: str) -> str:
    s = syllable.strip()
    s = s.replace('ü', 'v').replace('Ü', 'V').replace('u:', 'v')
    s = unicodedata.normalize('NFD', s)
    s = ''.join(ch for ch in s if unicodedata.category(ch) != 'Mn')
    s = s.lower()
    return s


def valid_syllable(s: str) -> bool:
    return bool(LOWER_RE.match(s))


def parse_chars(path):
    """char -> list of plain readings (first one is the primary reading)."""
    readings = {}
    with open(path, encoding='utf-8') as f:
        for line in f:
            line = line.strip()
            if not line.startswith('U+'):
                continue
            code_part, _, rest = line.partition(':')
            py_part = rest.split('#', 1)[0].strip()
            try:
                ch = chr(int(code_part[2:], 16))
            except ValueError:
                continue
            if not CJK_RE.match(ch):
                continue
            out = []
            for raw in py_part.split(','):
                py = strip_tone(raw)
                if valid_syllable(py) and py not in out:
                    out.append(py)
            if out:
                readings[ch] = out
    return readings


def parse_phrases(path, char_readings):
    """phrase -> pinyin string (no tones, concatenated)."""
    phrases = {}
    with open(path, encoding='utf-8') as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith('#'):
                continue
            word, sep, py = line.partition(':')
            if not sep:
                continue
            word = word.strip()
            if not word or not CJK_RE.match(word):
                continue
            if len(word) > MAX_WORD_LEN:
                continue
            syllables = py.split()
            # Skip entries with erhua/extra latin syllables whose count mismatches
            if len(syllables) != len(word):
                continue
            plain = []
            ok = True
            for s in syllables:
                p = strip_tone(s)
                if not valid_syllable(p):
                    ok = False
                    break
                plain.append(p)
            if ok:
                key = ''.join(plain)
                if key:
                    phrases[word] = key
    return phrases


def compute_phrase_fallback_pinyin(word, char_readings):
    out = []
    for ch in word:
        r = char_readings.get(ch)
        if not r:
            return None
        out.append(r[0])
    return ''.join(out)


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        return 1
    raw_dir, out_file = sys.argv[1], sys.argv[2]
    char_readings = parse_chars(os.path.join(raw_dir, 'char_pinyin.txt'))
    phrases = parse_phrases(os.path.join(raw_dir, 'phrase_pinyin.txt'), char_readings)
    print(f'chars={len(char_readings)} phrases={len(phrases)}')

    entries = {}  # (pinyin, word) -> freq
    with open(os.path.join(raw_dir, 'jieba_dict.txt'), encoding='utf-8') as f:
        for line in f:
            parts = line.rstrip('\n').split(' ')
            if len(parts) < 2:
                continue
            word = parts[0]
            try:
                freq = int(parts[1])
            except ValueError:
                continue
            if freq < MIN_WORD_FREQ:
                continue
            if not CJK_RE.match(word) or len(word) > MAX_WORD_LEN:
                continue
            if len(word) == 1:
                readings = char_readings.get(word)
                if not readings:
                    continue
                for i, py in enumerate(readings):
                    # Secondary readings are valid but ranked below the primary one
                    weight = freq if i == 0 else max(1, int(freq * 0.25))
                    key = (py, word)
                    if weight > entries.get(key, 0):
                        entries[key] = weight
            else:
                py = phrases.get(word) or compute_phrase_fallback_pinyin(word, char_readings)
                if not py or len(py) > 24:
                    continue
                key = (py, word)
                if freq > entries.get(key, 0):
                    entries[key] = freq

    items = sorted(entries.items(), key=lambda kv: (-kv[1], kv[0][1]))
    os.makedirs(os.path.dirname(os.path.abspath(out_file)), exist_ok=True)
    with open(out_file, 'w', encoding='utf-8', newline='\n') as out:
        for (py, word), freq in items:
            out.write(f'{py}\t{freq}\t{word}\n')
    size = os.path.getsize(out_file)
    print(f'entries={len(items)} size={size / 1024:.0f} KiB -> {out_file}')
    return 0


if __name__ == '__main__':
    sys.exit(main())