# 谱面工具（scores/）

一张谱 = 一个 json + 一对模板。`gen_score.py` 负责把 json 变成双树的
`BrainrotBeats.java` / `BrainrotLyrics.java`——**这两个 Java 文件是生成产物，
手改会被下一次生成覆盖**，要改数据去 json。

## 可视化编辑器（editor.html）

双击 `scores/editor.html` 用浏览器打开（Chrome / Edge 都行，零安装）：

- 拖入 **音频（ogg/mp3）** 和 **谱面 json**，或点「载入示例」先看看；
- 时间轴四轨：主键/长音（红=人声、灰=伴奏、绿=长音）、伴奏白键、示范键、示范长音；
- 编辑：点空白加键 · 拖动移动 · `Del` 删除 · `Alt+点击` 切人声染色 · 右键删/染色 ·
  长音拖两端改长度 · `Ctrl+Z`/`Ctrl+Y` 撤销重做 · `Ctrl+滚轮` 缩放 · 空格播放；
- 右侧面板改谱面参数（BPM 网格、前奏分界、判定窗、口白词、光束段、歌词 JSON）；
- 「导出 JSON」下载的就是 `scores/` 格式，拿去 `generate` 即可。

## 日常操作

```bat
:: 生成（改完 json 后跑；会校验数据，不合法直接拒绝写入）
python scores\gen_score.py generate scores\brainrot.json

:: 校验（把双树里的数据抽回来和 json 逐项比对；生成后必跑）
python scores\gen_score.py check scores\brainrot.json

:: 只看不写
python scores\gen_score.py generate scores\brainrot.json --dry

:: 指定别的树（默认 forge + neo）
python scores\gen_score.py --trees hatmod-forge-1.20.1 generate scores\brainrot.json
```

## json 格式（`scores/<id>.json`）

```jsonc
{
  "id": "brainrot",                    // 谱面 id（写进生成文件的注释）
  "title_beats": "...",                // BrainrotBeats 类注释第一行
  "title_lyrics": "...",               // BrainrotLyrics 类注释第一行
  "beats": {
    "intro_end": 427,                  // 前奏终点（绝对刻）：计分链路分界
    "beat_ticks": 8.8573,              // 一拍多少刻（135.5 BPM 实测；只给 HUD 重音用）
    "beat_origin_rel": 5.865,          // 拍网格原点（正片相对刻）
    "score_start_rel": 260,            // 打拍起手拍（正片相对刻）
    "score_to_rel": 1999,              // 最后一个真实鼓点（正片相对刻）
    "final_dark_rel": 2000,            // 终段黑暗起点（正片相对刻）
    "lead_hold_start_rel": 220,        // 示范长音起点（正片相对刻）
    "hud_fade_ticks": 60,              // HUD 淡入时长
    "countdown_lead_beats": 4,         // 倒计时离人声几拍
    "demo_beats": 2,                   // 演示键个数
    "max_window": 6, "min_window": 3,  // 判定窗上下限（刻；随邻键间距自动收紧）
    "late_grace": 3,                   // 晚按宽限（刻）
    "beam_edge_ticks": 10,             // 光束段进出渐变
    "beam_scroll": 1.8,                // 光束段滚动倍率
    "bonus_per_dodge": 10,             // 多少颗伴奏白键换 1 次闪避
    "speech": 见下,                     // 口白键（Nope/too/late 那种「词=键」）
    "beams_rel": [[574, 1140], [1420, 2000]],   // 光束段区间（正片相对刻，任意段数）
    "ticks":       [...],              // 主键表（绝对刻，严格递增）
    "chart_vocal": [...],              // 主键里的人声键（HUD 画红；必须是 ticks 子集）
    "holds":       [[s,e], ...],       // 长音（绝对刻，半开区间）
    "demo":        [...],              // 示范键（只画不判）
    "demo_holds":  [[s,e], ...],       // 示范长音
    "bonus":       [...]               // 伴奏白键（自动按，攒闪避）
  },
  "lyrics": {
    "lrc_offset_ticks": 0,             // 音频相对原曲的剪切偏移
    "cue_bias": 64,                    // 逐字打包偏置（保持 64 别动）
    "max_line_ticks": 90,              // 一句歌词最多挂多久
    "lines": [
      {"tick": 150,                    // 行起点（LRC 时间戳 ×20）
       "text": "用法容量度外視 合法 Doping time",
       "cue": [14858, ...]}            // 逐字打包值 ((偏移+cue_bias)<<8)|时长刻
    ]                                  // cue 数组长度必须 == text 字符数
  }
}
```

`beats.speech`（口白键——**说出来**的词不在鼓点网格上，按音节边界写成实键）：

```jsonc
{
  "first_rel": 260,                    // 第一组第一个词（正片相对刻）
  "second_rel": 1398,                  // 第二组第一个词（没有就填 -1 并置 words 为 []）
  "step": 9,                           // 词间隔（刻）≈ 0.45 秒
  "words": ["Nope", "too", "late"],    // 每个词一个键；1~4 个词
  "window": 10,                        // 前后多少刻内的普通键要挪走
  "tail": 6                            // 最后一个词打完多久收字幕
}
```

## 做一张新谱的工作流

1. 音频 → 起音分析出主键/伴奏键草稿（绝对刻；**别按 BPM 网格取整**，
   135.5 BPM 这种非整刻会累计漂移——这是旧版踩过的坑）；
2. 有唱词的谱：LRC + QRC（逐字时间）→ `lines[].cue`，人声键贴 QRC 起唱；
   纯器乐谱：`lines` 留空数组即可；
3. 填 json → `generate` → `check` → 双树编译 → 游戏里实机验收。

## 迁移旧谱（已完成，留档）

```bat
python scores\gen_score.py import <树>\...\BrainrotBeats.java <树>\...\BrainrotLyrics.java scores\<id>.json --id <id>
```

只认**旧版手写布局**（BEAM_START 四常量那版）；生成后的新版文件不要再 import。
