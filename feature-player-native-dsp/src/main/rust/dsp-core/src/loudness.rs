//! 整曲（integrated）响度：ITU-R BS.1770-4 / EBU R128。
//!
//! 与 `MomentaryMeter` 的差别只在门限：瞬时表只保留最近 400ms 供播放时反馈，
//! 整曲测量要在「100ms 跳、400ms 窗」的块序列上做两级门限——
//!
//! 1. 绝对门限 -70 LUFS：丢掉静音块，否则一首歌开头 3 秒静音会把结果拉低十几 dB；
//! 2. 相对门限（绝对门限通过部分的均值 -10 LU）：丢掉安静段（间奏、尾奏淡出），
//!    否则整曲值会被"最响的部分"之外的内容稀释。
//!
//! 逐样本不做分配，`finish()` 里的门限计算跑在分析线程，可以用 Vec。

use oximedia_audio_dsp::loudness::filter::KWeightFilter;

/// 400ms 测量窗，由 4 个 100ms 段拼成（BS.1770 规定 75% 重叠）。
const WINDOW_SEGMENTS: usize = 4;
/// 段长 = 采样率 / 10，即 100ms。
const SEGMENT_DIVISOR: u32 = 10;
/// 绝对门限 -70 LUFS 对应的加权功率：10^((-70 + 0.691) / 10) ≈ 1.1726e-7。
const ABSOLUTE_GATE_POWER: f64 = 1.1726e-7;
/// 相对门限 -10 LU = 功率比 0.1。
const RELATIVE_GATE_RATIO: f64 = 0.1;

pub struct IntegratedMeter {
    filters: Vec<KWeightFilter>,
    weights: Vec<f64>,
    channels: usize,
    segment_len: usize,
    frames_in_segment: usize,
    segment_sum: f64,
    /// 环形缓冲：最近 [WINDOW_SEGMENTS] 个段能量
    recent: [f64; WINDOW_SEGMENTS],
    recent_len: usize,
    recent_next: usize,
    /// 每个 400ms 块的加权平均功率
    blocks: Vec<f32>,
    frames_seen: usize,
    total_sum: f64,
}

impl IntegratedMeter {
    /// 采样率过低或声道权重缺失时返回 None（调用方跳过分析）。
    pub fn new(sample_rate: u32, weights: &[f64]) -> Option<Self> {
        let segment_len = (sample_rate / SEGMENT_DIVISOR) as usize;
        if sample_rate < 8_000 || weights.is_empty() || segment_len == 0 {
            return None;
        }
        Some(Self {
            filters: weights
                .iter()
                .map(|_| KWeightFilter::new(sample_rate as f64))
                .collect(),
            weights: weights.to_vec(),
            channels: weights.len(),
            segment_len,
            frames_in_segment: 0,
            segment_sum: 0.0,
            recent: [0.0; WINDOW_SEGMENTS],
            recent_len: 0,
            recent_next: 0,
            blocks: Vec::new(),
            frames_seen: 0,
            total_sum: 0.0,
        })
    }

    pub fn channels(&self) -> usize {
        self.channels
    }

    /// 喂交错 PCM。长度不是声道数整数倍时，末尾多余的样本被忽略。
    pub fn push_interleaved(&mut self, samples: &[f32]) {
        let channels = self.channels;
        for frame in samples.chunks_exact(channels) {
            let mut power = 0.0;
            for (ch, sample) in frame.iter().enumerate() {
                let filtered = self.filters[ch].process(*sample as f64);
                power += self.weights[ch] * filtered * filtered;
            }
            self.total_sum += power;
            self.frames_seen += 1;
            self.segment_sum += power;
            self.frames_in_segment += 1;
            if self.frames_in_segment >= self.segment_len {
                self.close_segment();
            }
        }
    }

    fn close_segment(&mut self) {
        let mean = self.segment_sum / self.frames_in_segment as f64;
        self.recent[self.recent_next] = mean;
        self.recent_next = (self.recent_next + 1) % WINDOW_SEGMENTS;
        if self.recent_len < WINDOW_SEGMENTS {
            self.recent_len += 1;
        }
        if self.recent_len == WINDOW_SEGMENTS {
            let window = self.recent.iter().sum::<f64>() / WINDOW_SEGMENTS as f64;
            self.blocks.push(window as f32);
        }
        self.segment_sum = 0.0;
        self.frames_in_segment = 0;
    }

    /// 收尾并给出整曲响度（LUFS）。无法判定时返回 None。
    pub fn finish(&self) -> Option<f64> {
        if self.blocks.is_empty() {
            // 不足 400ms 的片段（片头/极短音效）：退化成整段能量，仍可给出参考值。
            if self.frames_seen == 0 || self.total_sum <= 0.0 {
                return None;
            }
            let power = self.total_sum / self.frames_seen as f64;
            return (power > ABSOLUTE_GATE_POWER)
                .then(|| -0.691 + 10.0 * power.log10());
        }
        let gated: Vec<f64> = self
            .blocks
            .iter()
            .map(|p| *p as f64)
            .filter(|p| *p > ABSOLUTE_GATE_POWER)
            .collect();
        if gated.is_empty() {
            return None;
        }
        let mean = gated.iter().sum::<f64>() / gated.len() as f64;
        let relative = mean * RELATIVE_GATE_RATIO;
        let kept: Vec<f64> = gated.iter().copied().filter(|p| *p > relative).collect();
        if kept.is_empty() {
            return None;
        }
        let final_power = kept.iter().sum::<f64>() / kept.len() as f64;
        (final_power > 0.0).then(|| -0.691 + 10.0 * final_power.log10())
    }

    /// 已产出的 400ms 块数量（进度上报用）。
    pub fn block_count(&self) -> usize {
        self.blocks.len()
    }
}
