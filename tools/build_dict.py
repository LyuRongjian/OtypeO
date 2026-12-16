#!/usr/bin/env python3
"""Build the compact offline pinyin dictionary used by OtypeO.

Sources:
  * mozillazg/pinyin-data          - single character readings (MIT)
  * mozillazg/phrase-pinyin-data   - phrase readings, polyphonic words (MIT)
  * fxsjy/jieba (dict.txt)         - base vocabulary + word frequency (MIT)
  * pwxcoo/chinese-xinhua (ci.json) - extra vocabulary (MIT)
  * thunlp/THUOCL                  - domain words + DF weighting (MIT)

Output: app/src/main/assets/dict.txt
Each line is:  <plain pinyin>\\t<frequency>\\t<word>
Lines are sorted by frequency, descending.

Usage:
  python tools/build_dict.py <raw_dir> <out_file>

<raw_dir> may contain flattened files (char_pinyin.txt, phrase_pinyin.txt,
jieba_dict.txt, xinhua_ci.json, thuocl/THUOCL_*.txt) or extracted
copies of the upstream repositories; common directory layouts are detected
automatically.
"""
import json
import os
import re
import sys
import unicodedata
from collections import Counter
from pathlib import Path

CJK_RE = re.compile(r'^[\u4e00-\u9fff]+$')
LOWER_RE = re.compile(r'^[a-z]+$')
MAX_WORD_LEN = 4

# jieba frequency is a token corpus count; keep words down to a modest cutoff
# so common phrases stay ahead while recall improves.
MIN_JIEBA_FREQ = 20
# chinese-xinhua has no frequency column. Supplement only with low-weight words
# whose reading is either known from phrase-pinyin-data or unambiguous.
XINHUA_BASE_FREQ = 12
# THUOCL DF is a document count from a large news/blog corpus. Scale it down
# and cap it so domain words get a useful boost without drowning everyday words.
THUOCL_MIN_DF = 5
THUOCL_DF_SCALE = 0.02
THUOCL_BOOST_CAP = 40000
THUOCL_NEW_BASE = 30


def strip_tone(syllable: str) -> str:
    s = syllable.strip()
    s = s.replace('ü', 'v').replace('Ü', 'V').replace('u:', 'v')
    s = unicodedata.normalize('NFD', s)
    s = ''.join(ch for ch in s if unicodedata.category(ch) != 'Mn')
    s = s.lower()
    return s


def valid_syllable(s: str) -> bool:
    return bool(LOWER_RE.match(s))


def clean_line(line: str) -> str:
    line = line.strip()
    if not line or line.startswith('#'):
        return ''
    return line.split('#', 1)[0].strip()


def find_file(raw_dir: Path, *relative_candidates: str) -> Path | None:
    for rel in relative_candidates:
        path = raw_dir / rel
        if path.is_file():
            return path
    return None


def parse_chars(path: Path):
    """char -> list of plain readings (first one is the primary reading)."""
    readings = {}
    with path.open(encoding='utf-8') as f:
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


def parse_phrases(path: Path):
    """phrase -> list of plain pinyin strings (no tones, concatenated)."""
    phrases = {}
    with path.open(encoding='utf-8') as f:
        for raw_line in f:
            line = clean_line(raw_line)
            if not line:
                continue
            word, sep, py = line.partition(':')
            if not sep:
                continue
            word = word.strip()
            if not word or not CJK_RE.match(word) or len(word) > MAX_WORD_LEN:
                continue
            syllables = py.strip().split()
            # Skip entries with erhua/extra latin syllables whose count mismatches.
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
                if not key:
                    continue
                out = phrases.setdefault(word, [])
                if key not in out:
                    out.append(key)
    return phrases


def parse_jieba(path: Path) -> dict[str, int]:
    """word -> frequency from jieba dict.txt."""
    words = {}
    with path.open(encoding='utf-8') as f:
        for line in f:
            parts = line.rstrip('\n').split(' ')
            if len(parts) < 2:
                continue
            word = parts[0]
            try:
                freq = int(parts[1])
            except ValueError:
                continue
            if freq < MIN_JIEBA_FREQ:
                continue
            if not CJK_RE.match(word) or len(word) > MAX_WORD_LEN:
                continue
            if freq > words.get(word, 0):
                words[word] = freq
    return words


def parse_xinhua(path: Path) -> set[str]:
    """Unique 2-4 character words from chinese-xinhua data/ci.json."""
    with path.open(encoding='utf-8') as f:
        data = json.load(f)
    words = set()
    for entry in data:
        word = str(entry.get('ci', '')).strip()
        if 2 <= len(word) <= MAX_WORD_LEN and CJK_RE.match(word):
            words.add(word)
    return words


def parse_thuocl(files) -> Counter:
    """word -> total document frequency across THUOCL category files."""
    totals = Counter()
    for path in files:
        with path.open(encoding='utf-8') as f:
            for line in f:
                parts = line.rstrip('\n').split('\t')
                if len(parts) < 2:
                    continue
                word = parts[0].strip()
                try:
                    df = int(float(parts[1]))
                except ValueError:
                    continue
                if len(word) < 2 or len(word) > MAX_WORD_LEN or not CJK_RE.match(word):
                    continue
                if df > 0:
                    totals[word] += df
    return totals


def compute_phrase_fallback_pinyin(word, char_readings):
    out = []
    for ch in word:
        r = char_readings.get(ch)
        if not r:
            return None
        out.append(r[0])
    return ''.join(out)


def has_unambiguous_chars(word, char_readings) -> bool:
    return all(len(char_readings.get(ch, ())) == 1 for ch in word)


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        return 1
    raw_dir, out_file = Path(sys.argv[1]), sys.argv[2]

    char_path = find_file(
        raw_dir,
        'char_pinyin.txt',
        'pinyin-data-master/pinyin.txt',
        'pinyin-data/pinyin.txt',
        'pinyin-data/pinyin-data-master/pinyin.txt',
    )
    phrase_path = find_file(
        raw_dir,
        'phrase_pinyin.txt',
        'phrase-pinyin-data-master/pinyin.txt',
        'phrase-pinyin-data/pinyin.txt',
        'phrase-pinyin-data/phrase-pinyin-data-master/pinyin.txt',
    )
    jieba_path = find_file(
        raw_dir,
        'jieba_dict.txt',
        'jieba-master/jieba/dict.txt',
        'jieba/jieba/dict.txt',
        'jieba/jieba-master/jieba/dict.txt',
    )
    if not char_path or not phrase_path or not jieba_path:
        raise SystemExit('missing pinyin-data / phrase-pinyin-data / jieba files in ' + str(raw_dir))

    xinhua_path = find_file(
        raw_dir,
        'xinhua_ci.json',
        'chinese-xinhua-master/data/ci.json',
        'chinese-xinhua/data/ci.json',
        'chinese-xinhua/chinese-xinhua-master/data/ci.json',
    )
    thuocl_files = []
    for pattern in (
        'THUOCL-master/data/THUOCL_*.txt',
        'thuocl/THUOCL_*.txt',
        'THUOCL/THUOCL-master/data/THUOCL_*.txt',
        'THUOCL_*.txt',
    ):
        thuocl_files = sorted(raw_dir.glob(pattern))
        if thuocl_files:
            break
    if not thuocl_files:
        thuocl_files = sorted(p for p in raw_dir.rglob('THUOCL_IT.txt') if p.is_file())
        if thuocl_files:
            thuocl_dir = thuocl_files[0].parent
            thuocl_files = sorted(thuocl_dir.glob('THUOCL_*.txt'))

    char_readings = parse_chars(char_path)
    phrases = parse_phrases(phrase_path)
    jieba_words = parse_jieba(jieba_path)
    print(f'chars={len(char_readings)} phrases={len(phrases)} jieba_words={len(jieba_words)}')

    # Base word scores from jieba (frequency) and chinese-xinhua (low fallback).
    word_scores = dict(jieba_words)
    if xinhua_path:
        xinhua_words = parse_xinhua(xinhua_path)
        added_xinhua = 0
        for word in xinhua_words:
            if word in word_scores:
                continue
            if word not in phrases and not has_unambiguous_chars(word, char_readings):
                continue
            word_scores[word] = XINHUA_BASE_FREQ
            added_xinhua += 1
        print(f'xinhua_words={len(xinhua_words)} added_xinhua={added_xinhua}')
    else:
        print('xinhua source not found, skipping supplemental words')

    # THUOCL: boost existing words and add curated domain words.
    if thuocl_files:
        thuocl = parse_thuocl(thuocl_files)
        boosted = added_thuocl = 0
        for word, total_df in thuocl.items():
            bonus = min(THUOCL_BOOST_CAP, int(total_df * THUOCL_DF_SCALE))
            domain_score = THUOCL_NEW_BASE + bonus
            if word in word_scores:
                new_score = max(word_scores[word] + bonus, domain_score)
                if new_score != word_scores[word]:
                    word_scores[word] = new_score
                    boosted += 1
            elif total_df >= THUOCL_MIN_DF:
                word_scores[word] = domain_score
                added_thuocl += 1
        print(
            f'thuocl_files={len(thuocl_files)} thuocl_words={len(thuocl)} '
            f'boosted={boosted} added_thuocl={added_thuocl}'
        )
    else:
        print('THUOCL source not found, skipping domain weighting')

    entries = {}  # (pinyin, word) -> freq
    for word, score in word_scores.items():
        if len(word) == 1:
            readings = char_readings.get(word)
            if not readings:
                continue
            for i, py in enumerate(readings):
                # Secondary readings are valid but ranked below the primary one.
                weight = score if i == 0 else max(1, int(score * 0.25))
                key = (py, word)
                if weight > entries.get(key, 0):
                    entries[key] = weight
            continue

        pinyins = phrases.get(word)
        if not pinyins:
            fallback = compute_phrase_fallback_pinyin(word, char_readings)
            if not fallback:
                continue
            pinyins = [fallback]
        for py in pinyins:
            if len(py) > 24:
                continue
            key = (py, word)
            if score > entries.get(key, 0):
                entries[key] = score

    items = sorted(entries.items(), key=lambda kv: (-kv[1], kv[0][1], kv[0][0]))
    os.makedirs(os.path.dirname(os.path.abspath(out_file)), exist_ok=True)
    with open(out_file, 'w', encoding='utf-8', newline='\n') as out:
        for (py, word), freq in items:
            out.write(f'{py}\t{freq}\t{word}\n')
    size = os.path.getsize(out_file)
    print(f'entries={len(items)} words={len(word_scores)} size={size / 1024:.0f} KiB -> {out_file}')
    return 0


if __name__ == '__main__':
    sys.exit(main())