#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""音频 → 谱面草稿（scores/<id>.json）。

思路 = 用户排谱法的自动化：**每个「说话/乐器」的音节（起音）当一个键或一根长音**。
  ogg --ffmpeg--> PCM --STFT--> 谱通量（起音强度）
    --峰挑--> 起音表 --频段分层--> 主键(旋律/人声) + 伴奏白键(鼓/贝斯)
    --持续段--> 长音表
    --自相关--> BPM / 拍网格

用法:
  python scores/analyze_audio.py <audio.ogg> scores/<id>.json --id <id> [--title "..."]

产出的是**草稿**：拍点吸附是算法给的，人耳校对比什么都强。生成前先人工过一遍。
"""
import argparse
import json
import os
import subprocess
import sys

import numpy as np

sys.stdout.reconfigure(encoding='utf-8', errors='replace')

SR = 22050
N_FFT = 2048
HOP = 256
TICKS_PER_SEC = 20
MIN_GAP_TICKS = 2          # 同层最短键距（=用户规则：一个键 100ms 已是最快十六分）
HOLD_MIN_SEC = 0.5         # 持续多久算长音
BASS_HZ = 160              # 低于它算鼓/贝斯层
MELODY_LO_HZ = 250
MELODY_HI_HZ = 5000


def decode(path):
    raw = subprocess.run(
        ['ffmpeg', '-v', 'error', '-i', path, '-ac', '1', '-ar', str(SR), '-f', 'f32le', '-'],
        capture_output=True, check=True).stdout
    return np.frombuffer(raw, dtype=np.float32)


def stft_mag(x):
    n = (len(x) - N_FFT) // HOP
    win = np.hanning(N_FFT).astype(np.float32)
    frames = np.lib.stride_tricks.as_strided(
        x, shape=(n, N_FFT), strides=(x.strides[0] * HOP, x.strides[0])).copy()
    spec = np.abs(np.fft.rfft(frames * win, axis=1))
    times = (np.arange(n) * HOP + N_FFT / 2) / SR
    return spec, times


def band_slice(spec, lo_hz, hi_hz):
    return spec[:, int(lo_hz * N_FFT / SR):int(hi_hz * N_FFT / SR)].sum(axis=1)


def spectral_flux(spec):
    log = np.log1p(spec)
    diff = np.diff(log, axis=0)
    flux = np.maximum(diff, 0).sum(axis=1)
    flux = np.concatenate([[0.0], flux])
    # 平滑 ~90ms
    k = max(3, int(0.09 * SR / HOP) | 1)
    kernel = np.ones(k) / k
    return np.convolve(flux, kernel, mode='same')


def pick_peaks(flux, times):
    """自适应峰挑：局部极大 + 滑窗中位数/绝对偏差阈值。"""
    peaks = []
    half = int(0.12 * SR / HOP)
    win = int(2.0 * SR / HOP)
    med = np.convolve(flux, np.ones(win) / win, mode='same')
    mad = np.convolve(np.abs(flux - med), np.ones(win) / win, mode='same')
    for i in range(half, len(flux) - half):
        if flux[i] < med[i] + 1.6 * mad[i] + 1e-4:
            continue
        if flux[i] < flux[i - half:i + half + 1].max():
            continue
        peaks.append(i)
    return peaks


def estimate_bpm(flux):
    """自相关峰 + 倍速偏好：强峰的一半滞后若也有 ≥0.8× 的峰，取更快的那档
    （战斗曲的「感觉速度」几乎总是快的那层）。"""
    seg = flux - flux.mean()
    ac = np.correlate(seg, seg, mode='full')[len(seg) - 1:]
    sps = SR / HOP
    lo_lag = int(0.30 * sps)   # 200 BPM
    hi_lag = int(1.00 * sps)   # 60 BPM
    peaks = []
    for lag in range(lo_lag, hi_lag):
        if ac[lag] >= ac[lag - 1] and ac[lag] >= ac[lag + 1]:
            peaks.append((ac[lag], lag))
    if not peaks:
        lag = lo_lag + int(np.argmax(ac[lo_lag:hi_lag]))
        return 60.0 * sps / lag
    peaks.sort(reverse=True)
    best_v, best_lag = peaks[0]
    for v, lag in peaks[1:]:
        if abs(lag - best_lag / 2) <= max(2, int(0.02 * sps)) and v >= 0.8 * best_v:
            best_v, best_lag = v, lag
            break
    return 60.0 * sps / best_lag


def fit_beat_phase(flux, beat_lag_frames):
    """拍网格相位：让网格点上的通量总量最大。"""
    best_phase, best_sum = 0, -1.0
    for phase in range(0, beat_lag_frames):
        idx = np.arange(phase, len(flux), beat_lag_frames)
        s = flux[idx].sum()
        if s > best_sum:
            best_sum, best_phase = s, phase
    return best_phase / (SR / HOP)


def beat_grid_bonus(first_tick, last_tick, beat_ticks, beat_origin_tick, main_ticks):
    """伴奏白键 = 每个拍网格点，贴主键 ±3 刻内的让位（伴奏层是卡点，不是旋律）。"""
    bonus = []
    main_sorted = main_ticks
    import bisect
    tick = beat_origin_tick
    while tick <= last_tick:
        i = bisect.bisect_left(main_sorted, tick - 3)
        if i >= len(main_sorted) or main_sorted[i] > tick + 3:
            bonus.append(tick)
        tick += beat_ticks
    return bonus


def dedupe(entries, gap):
    """entries: [(tick, strength, layer)] 按 tick 稳定排序；同层内保持最短间距。"""
    entries.sort(key=lambda e: (e[0], -e[1]))
    out = []
    last = {'main': -10 ** 9, 'bonus': -10 ** 9}
    for tick, strength, layer in entries:
        if tick - last[layer] < gap:
            # 挤在一起的起音只留最强的那个
            if out and out[-1][0] >= tick - 1 and out[-1][2] == layer and out[-1][1] < strength:
                out.pop()
            else:
                continue
        out.append((tick, strength, layer))
        last[layer] = tick
    return out


def find_holds(times, melody_energy, main_ticks):
    """旋律段能量持续高于自身邻域 → 长音 {start_tick, end_tick}。"""
    med = np.convolve(melody_energy, np.ones(int(1.5 * SR / HOP)) / (1.5 * SR / HOP), mode='same')
    hot = melody_energy > med * 1.15
    holds = []
    start = None
    for i, flag in enumerate(hot):
        if flag and start is None:
            start = i
        elif not flag and start is not None:
            dur = times[i] - times[start]
            if dur >= HOLD_MIN_SEC:
                holds.append((times[start], times[i]))
            start = None
    if start is not None and times[-1] - times[start] >= HOLD_MIN_SEC:
        holds.append((times[start], times[-1]))
    out = []
    for s_sec, e_sec in holds:
        s_tick = int(round(s_sec * TICKS_PER_SEC))
        e_tick = int(round(e_sec * TICKS_PER_SEC))
        # 长音起点吸附到最近的主键（用户规则：长音头也是一个键）
        if main_ticks:
            near = min(main_ticks, key=lambda t: abs(t - s_tick))
            if abs(near - s_tick) <= 4:
                s_tick = near
        if e_tick - s_tick >= HOLD_MIN_SEC * TICKS_PER_SEC:
            out.append([s_tick, e_tick])
    # 合并缝 ≤1 刻的相邻长音
    merged = []
    for pair in out:
        if merged and pair[0] - merged[-1][1] <= 1:
            merged[-1][1] = pair[1]
        else:
            merged.append(pair)
    return merged


def analyze(audio_path):
    x = decode(audio_path)
    print('decoded %.1f s @ %d Hz' % (len(x) / SR, SR))
    spec, times = stft_mag(x)
    flux = spectral_flux(spec)
    peaks = pick_peaks(flux, times)
    bpm = estimate_bpm(flux)
    beat_sec = 60.0 / bpm
    beat_lag = int(round(beat_sec * SR / HOP))
    phase_sec = fit_beat_phase(flux, beat_lag)
    print('onset peaks: %d, tempo ≈ %.1f BPM (%.3f s/拍), 拍相位 %.2f s'
          % (len(peaks), bpm, beat_sec, phase_sec))
    melody = band_slice(spec, MELODY_LO_HZ, MELODY_HI_HZ)
    # 全部起音都是主键（音节=键）；伴奏白键改从节拍网格出
    entries = dedupe([(int(round(times[i] * TICKS_PER_SEC)), float(flux[i]), 'main')
                      for i in peaks], MIN_GAP_TICKS)
    main_ticks = [e[0] for e in entries]
    beat_ticks = beat_sec * TICKS_PER_SEC
    origin_tick = int(round(phase_sec * TICKS_PER_SEC)) % max(1, int(round(beat_ticks)))
    first = main_ticks[0] if main_ticks else 0
    last = main_ticks[-1] if main_ticks else int(len(x) / SR * TICKS_PER_SEC)
    origin = first + ((origin_tick - first) % max(1, int(round(beat_ticks))))
    bonus_ticks = beat_grid_bonus(first, last, int(round(beat_ticks)), origin, main_ticks)
    holds = find_holds(times, melody, main_ticks)
    print('主键 %d（前 %d 刻起）, 伴奏白键 %d（拍距 %.1f 刻）, 长音 %d 根'
          % (len(main_ticks), first, len(bonus_ticks), beat_ticks, len(holds)))
    return {
        'bpm': bpm,
        'beat_ticks': beat_ticks,
        'duration_ticks': int(round(len(x) / SR * TICKS_PER_SEC)),
        'main_ticks': main_ticks,
        'bonus_ticks': bonus_ticks,
        'holds': holds,
    }


def build_score(audio_path, out_path, score_id, title):
    r = analyze(audio_path)
    last_tick = r['main_ticks'][-1] if r['main_ticks'] else r['duration_ticks']
    beat_ticks = round(r['beat_ticks'], 4)
    score = {
        'id': score_id,
        'title_beats': title,
        'title_lyrics': title,
        'beats': {
            'intro_end': 0,
            'beat_ticks': beat_ticks,
            'beat_origin_rel': r['main_ticks'][0] if r['main_ticks'] else 0,
            'score_start_rel': r['main_ticks'][0] if r['main_ticks'] else 0,
            'score_to_rel': last_tick,
            'final_dark_rel': last_tick + 20,
            'lead_hold_start_rel': r['holds'][0][0] if r['holds'] else 0,
            'hud_fade_ticks': 60,
            'countdown_lead_beats': 4,
            'demo_beats': 2,
            'max_window': 6, 'min_window': 3, 'late_grace': 3,
            'beam_edge_ticks': 10, 'beam_scroll': 1.8,
            'bonus_per_dodge': 10,
            'speech_first_rel': -1, 'speech_second_rel': -1,
            'speech_step': 9, 'speech_words': [], 'speech_window': 0, 'speech_tail': 0,
            'beams_rel': [],
            'ticks': r['main_ticks'],
            'chart_vocal': list(r['main_ticks']),
            'holds': r['holds'],
            'demo': [],
            'demo_holds': [],
            'bonus': r['bonus_ticks'],
        },
        'lyrics': {
            'lrc_offset_ticks': 0,
            'cue_bias': 64,
            'max_line_ticks': 90,
            'lines': [],
        },
    }
    io_note = ('草稿：拍点/分层来自音频分析（起音检测+频段分层），尚未人工校对；'
               '器乐谱无歌词，lines 为空。')
    score['title_beats'] = title + '（' + io_note + '）'
    with open(out_path, 'w', encoding='utf-8', newline='\n') as f:
        json.dump(score, f, ensure_ascii=False, indent=1)
    print('draft ->', out_path)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('audio')
    ap.add_argument('out')
    ap.add_argument('--id', default='imported_audio')
    ap.add_argument('--title', default='（未命名谱面）')
    args = ap.parse_args()
    build_score(args.audio, args.out, args.id, args.title)


if __name__ == '__main__':
    main()
