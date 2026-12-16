# NOTICE

OtypeO bundles an offline pinyin dictionary (`app/src/main/assets/dict.txt`) generated from the following MIT-licensed open-source datasets:

## mozillazg/pinyin-data

- Source: https://github.com/mozillazg/pinyin-data
- File used: `char_pinyin.txt` (single character readings)
- License: MIT

## mozillazg/phrase-pinyin-data

- Source: https://github.com/mozillazg/phrase-pinyin-data
- File used: `phrase_pinyin.txt` (phrase readings)
- License: MIT

## fxsjy/jieba

- Source: https://github.com/fxsjy/jieba
- File used: `jieba/dict.txt` (word frequency)
- License: MIT

The generation script is `tools/build_dict.py`; it strips tones, normalizes `ü` to `v`, filters to 1–4 character CJK words with frequency ≥ 60, deduplicates by word rank, and sorts by frequency descending.