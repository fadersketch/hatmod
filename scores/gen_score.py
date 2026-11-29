#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""谱面生成器：scores/<id>.json → 双树 BrainrotBeats.java / BrainrotLyrics.java。

一张谱 = 一个 json（数据）+ 一对模板（代码骨架），本模块三种用法：

  import    从**旧版手写** Java 里抽出数据，产出 json 草稿（只用于一次性迁移）
  generate  读 json，重生成双树的 BrainrotBeats / BrainrotLyrics（覆盖，勿手改）
  check     把双树里的数据抽回来和 json 逐项比对（生成后必跑）

json 里存「正片相对刻」（代码里 main(x) 的那个 x），表数据（拍点/长音/白键）
存绝对刻 —— 和旧版 Java 的语义一一对应。
"""
import argparse
import io
import json
import os
import re
import sys

sys.stdout.reconfigure(encoding='utf-8', errors='replace')

HERE = os.path.dirname(os.path.abspath(__file__))
WORKSPACE = os.path.dirname(HERE)
DEFAULT_TREES = ['hatmod-forge-1.20.1', 'hatmod-neoforge-1.21.1']
PKG = os.path.join('src', 'main', 'java', 'com', 'hatmod')
BEATS_TMPL = os.path.join(HERE, 'templates', 'BrainrotBeats.java.tmpl')
LYRICS_TMPL = os.path.join(HERE, 'templates', 'BrainrotLyrics.java.tmpl')

INT_TABLES_BEATS = ('TICKS', 'CHART_VOCAL', 'DEMO', 'BONUS')
PAIR_TABLES_BEATS = ('HOLDS', 'DEMO_HOLDS')

# ---------------------------------------------------------------- 解析（import / check 共用）

TABLE_RE = {
    'TICKS': r'private static final int\[\] TICKS = \{\n(.*?)\n    \};',
    'CHART_VOCAL': r'private static final int\[\] CHART_VOCAL = \{\n(.*?)\n    \};',
    'DEMO': r'private static final int\[\] DEMO = \{\n(.*?)\n    \};',
    'BONUS': r'private static final int\[\] BONUS = \{\n(.*?)\n    \};',
    'HOLDS': r'private static final int\[\]\[\] HOLDS = \{\n(.*?)\n    \};',
    'DEMO_HOLDS': r'private static final int\[\]\[\] DEMO_HOLDS = \{\n(.*?)\n    \};',
    'RAW': r'private static final Line\[\] RAW = \{\n(.*?)\n    \};',
    'CUE': r'private static final int\[\]\[\] CUE = \{\n(.*?)\n    \};',
    'BEAMS': r'private static final int\[\]\[\] BEAMS = \{\n(.*?)\n    \};',
}


def ints_from(body):
    return [int(v) for v in re.findall(r'-?\d+', body)]


def pairs_from(body):
    return [[int(a), int(b)] for a, b in re.findall(r'\{(-?\d+),\s*(-?\d+)\}', body)]


def const(source, name, cast=int):
    m = re.search(name + r' = (-?[\d.]+)' + (';' if cast is int else r'[DF];'), source)
    return cast(m.group(1)) if m else None


def const_main(source, name):
    m = re.search(name + r' = main\((-?\d+)\);', source)
    return int(m.group(1)) if m else None


def parse_beats(text):
    """Java → beats dict。兼容旧版（BEAM_START 四常量）与新版（BEAMS 表）。"""
    m = re.search(r'BEAT_ORIGIN = (-?[\d.]+)D \+ INTRO_END;', text)
    origin = float(m.group(1)) if m else None
    data = {
        'intro_end': const(text, 'INTRO_END'),
        'speech_first_rel': const_main(text, 'NO_TOO_LATE_FIRST'),
        'speech_second_rel': const_main(text, 'NO_TOO_LATE_SECOND'),
        'speech_step': const(text, 'SPEECH_STEP'),
        'speech_window': const(text, 'SPEECH_WINDOW'),
        'speech_tail': const(text, 'SPEECH_TAIL'),
        'beat_ticks': const(text, 'BEAT_TICKS', float),
        'beat_origin_rel': origin,
        'score_start_rel': const_main(text, 'SCORE_START_TICK'),
        'score_to_rel': const_main(text, 'SCORE_TO'),
        'final_dark_rel': const_main(text, 'FINAL_DARK'),
        'lead_hold_start_rel': const_main(text, 'LEAD_HOLD_START'),
        'hud_fade_ticks': const(text, 'HUD_FADE_TICKS'),
        'countdown_lead_beats': const(text, 'COUNTDOWN_LEAD_BEATS'),
        'demo_beats': const(text, 'DEMO_BEATS'),
        'max_window': const(text, 'MAX_WINDOW'),
        'min_window': const(text, 'MIN_WINDOW'),
        'late_grace': const(text, 'LATE_GRACE'),
        'beam_edge_ticks': const(text, 'BEAM_EDGE_TICKS'),
        'beam_scroll': const(text, 'BEAM_SCROLL', float),
        'bonus_per_dodge': const(text, 'BONUS_PER_DODGE'),
    }
    m = re.search(r'SPEECH_WORDS = \{(.+?)\};', text)
    data['speech_words'] = re.findall(r'"([^"]*)"', m.group(1))
    for name in INT_TABLES_BEATS:
        data[name.lower()] = ints_from(re.search(TABLE_RE[name], text, re.S).group(1))
    for name in PAIR_TABLES_BEATS:
        data[name.lower()] = pairs_from(re.search(TABLE_RE[name], text, re.S).group(1))
    beams_body = re.search(TABLE_RE['BEAMS'], text, re.S)
    if beams_body:
        data['beams_rel'] = [[int(a), int(b)] for a, b in re.findall(
            r'main\((-?\d+)\),\s*main\((-?\d+)\)', beams_body.group(1))]
    else:
        # 旧版：四个独立常量
        data['beams_rel'] = [[const_main(text, 'BEAM_START'), const_main(text, 'BEAM_END')],
                             [const_main(text, 'BEAM2_START'), const_main(text, 'BEAM2_END')]]
    return data


def parse_lyrics(text):
    m = re.search(r'LRC_OFFSET_TICKS = (-?\d+);', text)
    offset = int(m.group(1))
    bias = const(text, 'CUE_BIAS')
    mlt = const(text, 'MAX_LINE_TICKS')
    raw_body = re.search(TABLE_RE['RAW'], text, re.S).group(1)
    lines = []
    for tick, java_text in re.findall(r'new Line\((-?\d+), "(.*?)"\)', raw_body):
        txt = java_text.replace('\\"', '"').replace('\\\\', '\\')
        lines.append({'tick': int(tick), 'text': txt, 'cue': []})
    cue_body = re.search(TABLE_RE['CUE'], text, re.S).group(1)
    rows = [ints_from(row) for row in re.findall(r'\{([\d, ]+)\}', cue_body)]
    if len(rows) == len(lines):
        for line, cue in zip(lines, rows):
            line['cue'] = cue
    return {'lrc_offset_ticks': offset, 'cue_bias': bias, 'max_line_ticks': mlt, 'lines': lines}


# ---------------------------------------------------------------- 校验

def validate(score):
    beats = score['beats']
    problems = []
    ticks = beats['ticks']
    for i in range(1, len(ticks)):
        if ticks[i] <= ticks[i - 1]:
            problems.append(f'ticks[{i}]={ticks[i]} 未严格递增')
    vocal = set(beats['chart_vocal'])
    stray = vocal - set(ticks)
    if stray:
        problems.append(f'chart_vocal 里有 {len(stray)} 个键不在 ticks 里: {sorted(stray)[:5]}')
    for key in ('holds', 'demo_holds', 'beams_rel'):
        for pair in beats[key]:
            if not (0 <= pair[0] < pair[1]):
                problems.append(f'{key} 区间非法: {pair}')
    for key in ('bonus',):
        vals = beats[key]
        for i in range(1, len(vals)):
            if vals[i] <= vals[i - 1]:
                problems.append(f'{key}[{i}] 未递增')
    n = len(beats['speech_words'])
    if not (1 <= n <= 4):
        problems.append(f'speech_words 数量 {n} 超出命中位支持（1~4）')
    for i, line in enumerate(score['lyrics']['lines']):
        if len(line['cue']) != len(line['text']):
            problems.append(f'lyrics.lines[{i}] cue 长度 {len(line["cue"])} != 文本长度 {len(line["text"])}'
                            '（逐字表必须与文本一一对应）')
        for packed in line['cue']:
            if not (0 <= packed < (1 << 24)) or (packed & 0xFF) == 0:
                problems.append(f'lyrics.lines[{i}] 打包值非法: {packed}')
    return problems


# ---------------------------------------------------------------- 生成

def fmt_ints(values, per_row, indent='            '):
    rows = []
    for i in range(0, len(values), per_row):
        rows.append(indent + ', '.join(str(v) for v in values[i:i + per_row]) + ',')
    return '\n'.join(rows)


def fmt_pairs(pairs, per_row, indent='            '):
    rows = []
    cells = ['{' + f'{a}, {b}' + '}' for a, b in pairs]
    for i in range(0, len(cells), per_row):
        rows.append(indent + ', '.join(cells[i:i + per_row]) + ',')
    return '\n'.join(rows)


def fmt_beams(beams_rel, indent='            '):
    return '\n'.join(indent + '{main(%d), main(%d)},' % (a, b) for a, b in beams_rel)


def fmt_words(words):
    return '{' + ', '.join('"%s"' % w for w in words) + '}'


def java_escape(text):
    return text.replace('\\', '\\\\').replace('"', '\\"')


def fill_beats(template, score):
    beats = score['beats']
    out = template
    simple = {
        'SCORE_ID': score['id'], 'TITLE': score['title_beats'],
        'INTRO_END': beats['intro_end'],
        'SPEECH_FIRST_REL': beats['speech_first_rel'],
        'SPEECH_SECOND_REL': beats['speech_second_rel'],
        'SPEECH_STEP': beats['speech_step'],
        'SPEECH_WORDS': fmt_words(beats['speech_words']),
        'SPEECH_WINDOW': beats['speech_window'], 'SPEECH_TAIL': beats['speech_tail'],
        'BEAT_TICKS': beats['beat_ticks'], 'BEAT_ORIGIN_REL': beats['beat_origin_rel'],
        'SCORE_START_REL': beats['score_start_rel'], 'SCORE_TO_REL': beats['score_to_rel'],
        'FINAL_DARK_REL': beats['final_dark_rel'],
        'LEAD_HOLD_START_REL': beats['lead_hold_start_rel'],
        'HUD_FADE_TICKS': beats['hud_fade_ticks'],
        'COUNTDOWN_LEAD_BEATS': beats['countdown_lead_beats'],
        'DEMO_BEATS': beats['demo_beats'],
        'MAX_WINDOW': beats['max_window'], 'MIN_WINDOW': beats['min_window'],
        'LATE_GRACE': beats['late_grace'],
        'BEAM_EDGE_TICKS': beats['beam_edge_ticks'],
        'BEAM_SCROLL': beats['beam_scroll'], 'BONUS_PER_DODGE': beats['bonus_per_dodge'],
    }
    for key, value in simple.items():
        out = out.replace('@@%s@@' % key, str(value))
    out = out.replace('@@BEAMS@@', fmt_beams(beats['beams_rel']))
    out = out.replace('@@HOLDS@@', fmt_pairs(beats['holds'], 4))
    out = out.replace('@@DEMO_HOLDS@@', fmt_pairs(beats['demo_holds'], 4))
    out = out.replace('@@TICKS@@', fmt_ints(beats['ticks'], 12))
    out = out.replace('@@CHART_VOCAL@@', fmt_ints(beats['chart_vocal'], 12))
    out = out.replace('@@DEMO@@', fmt_ints(beats['demo'], 12))
    out = out.replace('@@BONUS@@', fmt_ints(beats['bonus'], 12))
    assert '@@' not in out, 'Beats 模板有未填充占位符: ' + out[out.find('@@'):out.find('@@') + 40]
    return out


def fill_lyrics(template, score):
    lyr = score['lyrics']
    out = template.replace('@@SCORE_ID@@', score['id'])
    out = out.replace('@@TITLE@@', score['title_lyrics'])
    out = out.replace('@@LRC_OFFSET_TICKS@@', str(lyr['lrc_offset_ticks']))
    out = out.replace('@@CUE_BIAS@@', str(lyr['cue_bias']))
    out = out.replace('@@MAX_LINE_TICKS@@', str(lyr['max_line_ticks']))
    rows = []
    for line in lyr['lines']:
        rows.append('            new Line(%d, "%s"),' % (line['tick'], java_escape(line['text'])))
    out = out.replace('@@RAW_LINES@@', '\n'.join(rows))
    rows = []
    for line in lyr['lines']:
        rows.append('            // ' + line['text'])
        rows.append('            {' + ', '.join(str(v) for v in line['cue']) + '},')
    out = out.replace('@@CUE@@', '\n'.join(rows))
    assert '@@' not in out, 'Lyrics 模板有未填充占位符'
    return out


def tree_paths(trees):
    out = []
    for tree in trees:
        base = tree if os.path.isabs(tree) else os.path.join(WORKSPACE, tree)
        out.append(os.path.join(base, PKG))
    return out


def cmd_import(args):
    beats_text = io.open(args.beats_java, encoding='utf-8').read()
    lyrics_text = io.open(args.lyrics_java, encoding='utf-8').read()
    score = {
        'id': args.id,
        'title_beats': '（谱名待填）',
        'title_lyrics': '（歌词表标题待填）',
        'beats': parse_beats(beats_text),
        'lyrics': parse_lyrics(lyrics_text),
    }
    problems = validate(score)
    for p in problems:
        print('[WARN]', p)
    io.open(args.out, 'w', encoding='utf-8', newline='\n').write(
        json.dumps(score, ensure_ascii=False, indent=1))
    print('imported ->', args.out,
          '| ticks', len(score['beats']['ticks']),
          '| holds', len(score['beats']['holds']),
          '| bonus', len(score['beats']['bonus']),
          '| lines', len(score['lyrics']['lines']))


def cmd_generate(args):
    score = json.load(io.open(args.score, encoding='utf-8'))
    problems = validate(score)
    if problems:
        for p in problems:
            print('[FAIL]', p)
        sys.exit(1)
    beats_java = fill_beats(io.open(BEATS_TMPL, encoding='utf-8').read(), score)
    lyrics_java = fill_lyrics(io.open(LYRICS_TMPL, encoding='utf-8').read(), score)
    targets = tree_paths(args.trees)
    if not args.dry:
        for pkg in targets:
            io.open(os.path.join(pkg, 'BrainrotBeats.java'), 'w', encoding='utf-8',
                    newline='').write(beats_java)
            io.open(os.path.join(pkg, 'BrainrotLyrics.java'), 'w', encoding='utf-8',
                    newline='').write(lyrics_java)
    for pkg in targets:
        print('generated ->', pkg)
    if args.dry:
        print('(dry run：未写入)')


def data_from_score(score):
    return (score['beats'], score['lyrics'])


def cmd_check(args):
    score = json.load(io.open(args.score, encoding='utf-8'))
    beats_ref, lyrics_ref = data_from_score(score)
    ok = True
    for tree, pkg in zip(args.trees, tree_paths(args.trees)):
        name = os.path.basename(os.path.abspath(tree))
        beats = parse_beats(io.open(os.path.join(pkg, 'BrainrotBeats.java'), encoding='utf-8').read())
        lyrics = parse_lyrics(io.open(os.path.join(pkg, 'BrainrotLyrics.java'), encoding='utf-8').read())
        for name in ('ticks', 'chart_vocal', 'demo', 'bonus'):
            same = beats[name] == beats_ref[name]
            ok &= same
            print(('[OK]  ' if same else '[FAIL]') + ' %s %s.%s (%d)' % (
                name, 'beats', name, len(beats[name])))
        for name in ('holds', 'demo_holds', 'beams_rel'):
            same = beats[name] == beats_ref[name]
            ok &= same
            print(('[OK]  ' if same else '[FAIL]') + ' %s %s.%s (%d)' % (
                name, 'beats', name, len(beats[name])))
        for name, want in (('intro_end', beats_ref['intro_end']),):
            same = beats[name] == want
            ok &= same
            print(('[OK]  ' if same else '[FAIL]') + ' %s beats.%s = %s' % (
                name, name, want))
        same = lyrics == lyrics_ref
        ok &= same
        print(('[OK]  ' if same else '[FAIL]') + ' %s lyrics (%d 行)' % (
            name, len(lyrics['lines'])))
    print('CHECK', 'PASS' if ok else 'FAIL')
    sys.exit(0 if ok else 1)


def main():
    ap = argparse.ArgumentParser(description='谱面 json ↔ 双树 Java 生成器')
    ap.add_argument('--trees', default=','.join(DEFAULT_TREES),
                    help='逗号分隔的树根目录（默认 forge + neo）')
    sub = ap.add_subparsers(dest='cmd', required=True)
    p_imp = sub.add_parser('import', help='旧 Java → json（一次性迁移）')
    p_imp.add_argument('beats_java')
    p_imp.add_argument('lyrics_java')
    p_imp.add_argument('out')
    p_imp.add_argument('--id', default='imported')
    p_gen = sub.add_parser('generate', help='json → 双树 Java')
    p_gen.add_argument('score')
    p_gen.add_argument('--dry', action='store_true')
    p_chk = sub.add_parser('check', help='双树数据 ↔ json 比对')
    p_chk.add_argument('score')
    args = ap.parse_args()
    args.trees = args.trees.split(',')
    {'import': cmd_import, 'generate': cmd_generate, 'check': cmd_check}[args.cmd](args)


if __name__ == '__main__':
    main()
