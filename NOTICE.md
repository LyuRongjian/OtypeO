# NOTICE

OtypeO bundles an offline pinyin dictionary (`app/src/main/assets/dict.txt`) generated from the following open-source datasets:

## mozillazg/pinyin-data

- Source: https://github.com/mozillazg/pinyin-data
- File used: `pinyin.txt` (single character readings)
- License: MIT

## mozillazg/phrase-pinyin-data

- Source: https://github.com/mozillazg/phrase-pinyin-data
- File used: `pinyin.txt` (phrase readings)
- License: MIT

## fxsjy/jieba

- Source: https://github.com/fxsjy/jieba
- File used: `jieba/dict.txt` (base vocabulary and word frequency)
- License: MIT

## pwxcoo/chinese-xinhua

- Source: https://github.com/pwxcoo/chinese-xinhua
- File used: `data/ci.json` (supplemental vocabulary)
- License: MIT
- Note: only words whose pronunciation is covered by `phrase-pinyin-data` or is unambiguous from `pinyin-data` are added, at low frequency.

## thunlp/THUOCL

- Source: https://github.com/thunlp/THUOCL
- Files used: `data/THUOCL_*.txt` (domain vocabulary and DF weights)
- License: MIT
- Citation required by the upstream project:
  - 韩世依, 张钰晖, 马云山, 涂存超, 郭志芃, 刘知远, 孙茂松. THUOCL：清华大学开放中文词库. 2016.
  - Shiyi Han, Yuhui Zhang, Yunshan Ma, Cunchao Tu, Zhipeng Guo, Zhiyuan Liu, Maosong Sun. THUOCL: Tsinghua Open Chinese Lexicon. 2016.

The generation script is `tools/build_dict.py`; it strips tones, normalizes `ü` to `v`, filters to 1–4 character CJK words, merges duplicates, applies jieba frequencies with THUOCL domain weighting and low-weight chinese-xinhua supplements, and sorts by frequency descending. Each bundled dataset remains under its own license; see the upstream repositories for the full license texts.