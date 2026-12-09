use oximedia_audio_dsp::dsp::biquad::BiquadCoefficients;
use oximedia_audio_dsp::dsp::eq::{EqBand, Equalizer, EqualizerConfig};
use oximedia_audio_dsp::loudness::momentary::MomentaryMeter;
use std::f64::consts::{LN_2, PI};

pub const EQ_FREQUENCIES: [f64; 10] = [
    31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0,
];
const SILENT_BAND_DB: f64 = 1e-4;
/// Sample-peak ceilings of the channel-linked, zero-lookahead protection.
/// Loudness gain (up to 4x) keeps headroom; EQ alone only prevents clipping.
const LOUDNESS_CEILING: f64 = 0.98;
const FULL_SCALE: f64 = 1.0;
/// 响度增益（线性）的调节范围，-12 dB ~ +12 dB。
const LOUDNESS_MIN_GAIN: f64 = 0.25;
const LOUDNESS_MAX_GAIN: f64 = 4.0;
/// 新片段首个读数的时间常数：切歌后立刻贴上正确电平，而不是按常规 0.8s/0.2s 爬。
const SETTLE_SECONDS: f64 = 0.08;
pub fn octave_q(frequency: f64, sample_rate: u32) -> f64 {
    let w = 2.0 * PI * frequency / sample_rate as f64;
    1.0 / (2.0 * (LN_2 * 0.5 * w / w.sin()).sinh())
}
pub fn channel_weights(channels: usize) -> Option<Vec<f64>> {
    // Canonical Android decoded PCM order. Unknown layouts bypass loudness.
    Some(match channels {
        1 => vec![1.0],
        2 => vec![1.0, 1.0],
        3 => vec![1.0, 1.0, 1.0],
        4 => vec![1.0, 1.0, 1.41, 1.41],
        5 => vec![1.0, 1.0, 1.0, 1.41, 1.41],
        6 => vec![1.0, 1.0, 1.0, 0.0, 1.41, 1.41],
        7 => vec![1.0, 1.0, 1.0, 0.0, 1.41, 1.41, 1.41],
        8 => vec![1.0, 1.0, 1.0, 0.0, 1.41, 1.41, 1.41, 1.41],
        _ => return None,
    })
}
pub fn weights_for_mask(channels: usize, mask: i32) -> Option<Vec<f64>> {
    if mask < 0 {
        // Without layout metadata (e.g. the FFmpeg extension) DefaultAudioSink
        // plays the canonical layout from Util.getAudioTrackChannelConfig.
        return channel_weights(channels);
    }
    let mask = mask as u32;
    if mask.count_ones() as usize != channels || mask & !0x1ffc != 0 {
        // Mono/stereo weights do not depend on the layout, so legacy or vendor
        // masks (e.g. CHANNEL_CONFIGURATION_STEREO) must not disable loudness.
        return if channels <= 2 {
            channel_weights(channels)
        } else {
            None
        };
    }
    Some(
        (2..13)
            .filter(|bit| mask & (1 << bit) != 0)
            .map(|bit| match bit {
                5 => 0.0,                     // Android CHANNEL_OUT_LOW_FREQUENCY.
                6 | 7 | 10 | 11 | 12 => 1.41, // back / side / back-center.
                _ => 1.0,
            })
            .collect(),
    )
}
/// Freeverb 风格 Schroeder 混响：每声道 8 个并联阻尼梳状滤波器 + 4 个串联全通滤波器。
/// 房间尺寸固定，暴露湿声强度（湿度）、高频阻尼与立体声声场三个可调参数。
const COMB_TUNINGS: [usize; 8] = [1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617];
const ALLPASS_TUNINGS: [usize; 4] = [556, 441, 341, 225];
const STEREO_SPREAD: usize = 23;
const COMB_FEEDBACK: f64 = 0.80;
const COMB_INPUT_SCALE: f64 = 0.015;
const REVERB_WET_MAX: f64 = 0.85;

struct ReverbComb {
    buffer: Vec<f64>,
    index: usize,
    store: f64,
}

impl ReverbComb {
    fn new(tuning: usize, sample_rate: u32) -> Self {
        let length =
            ((tuning as f64 * sample_rate as f64 / 44100.0).round() as usize).max(2);
        Self {
            buffer: vec![0.0; length],
            index: 0,
            store: 0.0,
        }
    }
    /// damping 是反馈回路一阶低通的系数：越大高频衰减越快，尾音越「闷」。
    fn process(&mut self, input: f64, damping: f64) -> f64 {
        let output = self.buffer[self.index];
        self.store = output * (1.0 - damping) + self.store * damping;
        self.buffer[self.index] = input + self.store * COMB_FEEDBACK;
        self.index += 1;
        if self.index >= self.buffer.len() {
            self.index = 0;
        }
        output
    }
    fn reset(&mut self) {
        self.buffer.fill(0.0);
        self.index = 0;
        self.store = 0.0;
    }
}

struct ReverbAllpass {
    buffer: Vec<f64>,
    index: usize,
}

impl ReverbAllpass {
    fn new(tuning: usize, sample_rate: u32) -> Self {
        let length =
            ((tuning as f64 * sample_rate as f64 / 44100.0).round() as usize).max(2);
        Self {
            buffer: vec![0.0; length],
            index: 0,
        }
    }
    fn process(&mut self, input: f64) -> f64 {
        let buffer_output = self.buffer[self.index];
        let output = -input + buffer_output;
        self.buffer[self.index] = input + buffer_output * 0.5;
        self.index += 1;
        if self.index >= self.buffer.len() {
            self.index = 0;
        }
        output
    }
    fn reset(&mut self) {
        self.buffer.fill(0.0);
        self.index = 0;
    }
}

pub struct Reverb {
    combs: Vec<Vec<ReverbComb>>,
    allpasses: Vec<Vec<ReverbAllpass>>,
    enabled: bool,
    current_wet: f64,
    target_wet: f64,
    current_damping: f64,
    target_damping: f64,
    current_width: f64,
    target_width: f64,
}

impl Reverb {
    pub fn new(channels: usize, sample_rate: u32) -> Self {
        let combs = (0..channels)
            .map(|channel| {
                let offset = if channel % 2 == 1 { STEREO_SPREAD } else { 0 };
                COMB_TUNINGS
                    .iter()
                    .map(|tuning| ReverbComb::new(tuning + offset, sample_rate))
                    .collect()
            })
            .collect();
        let allpasses = (0..channels)
            .map(|channel| {
                let offset = if channel % 2 == 1 { STEREO_SPREAD } else { 0 };
                ALLPASS_TUNINGS
                    .iter()
                    .map(|tuning| ReverbAllpass::new(tuning + offset, sample_rate))
                    .collect()
            })
            .collect();
        Self {
            combs,
            allpasses,
            enabled: false,
            current_wet: 0.0,
            target_wet: 0.0,
            current_damping: 0.2,
            target_damping: 0.2,
            current_width: 0.7,
            target_width: 0.7,
        }
    }

    pub fn set_parameters(&mut self, enabled: bool, wet: f64, damping: f64, width: f64) {
        self.target_wet = if wet.is_finite() {
            wet.clamp(0.0, 1.0)
        } else {
            0.0
        };
        self.target_damping = if damping.is_finite() {
            damping.clamp(0.0, 0.95)
        } else {
            0.2
        };
        self.target_width = if width.is_finite() {
            width.clamp(0.0, 1.0)
        } else {
            0.7
        };
        self.enabled = enabled;
    }

    pub fn active(&self) -> bool {
        self.enabled && self.target_wet > 0.0
    }

    /// 湿声强度、阻尼、声场均逐块平滑逼近目标，避免拖动滑杆时的 zipper 噪声。
    /// 声场用湿声交叉混合实现（width=0 完全交叉即单声道化，width=1 不交叉最宽）。
    pub fn process(&mut self, samples: &mut [f64], channels: usize, sample_rate: u32) {
        let frames = samples.len() / channels;
        if frames == 0 || channels == 0 {
            return;
        }
        let amount = 1.0 - (-(frames as f64) / (0.08 * sample_rate as f64)).exp();
        self.current_wet += (self.target_wet - self.current_wet) * amount;
        self.current_damping += (self.target_damping - self.current_damping) * amount;
        self.current_width += (self.target_width - self.current_width) * amount;
        let wet = REVERB_WET_MAX * self.current_wet.powf(1.0);
        let damping = self.current_damping;
        let wet_direct = wet * (0.5 + self.current_width * 0.5);
        let wet_cross = wet * (0.5 - self.current_width * 0.5);
        let wet_direct = wet_direct.max(0.0);
        let wet_cross = wet_cross.max(0.0);
        for frame in samples.chunks_exact_mut(channels) {
            // 前两个声道算出湿声后按声场宽度交叉混合；其余声道按奇偶沿用展宽。
            let mut echoed = [0.0_f64; 2];
            for (channel, sample) in frame.iter_mut().enumerate() {
                let input = *sample * COMB_INPUT_SCALE;
                let mut value = 0.0;
                for comb in &mut self.combs[channel] {
                    value += comb.process(input, damping);
                }
                for allpass in &mut self.allpasses[channel] {
                    value = allpass.process(value);
                }
                if channel < 2 {
                    echoed[channel] = value;
                }
                // 干声保持原样，湿声叠加后钳位；随后的响度/限幅级再兜底。
                *sample = (*sample + value * wet_direct).clamp(-1.0, 1.0);
            }
            if channels >= 2 && wet_cross > 0.0 {
                frame[0] = (frame[0] + echoed[1] * wet_cross).clamp(-1.0, 1.0);
                frame[1] = (frame[1] + echoed[0] * wet_cross).clamp(-1.0, 1.0);
            }
        }
    }

    pub fn reset(&mut self) {
        for channel_combs in &mut self.combs {
            for comb in channel_combs {
                comb.reset();
            }
        }
        for channel_allpasses in &mut self.allpasses {
            for allpass in channel_allpasses {
                allpass.reset();
            }
        }
        self.current_wet = 0.0;
    }
}

/// 空间音效（虚拟环绕）：交叉馈送 + 中侧展宽，仅对 ≥2 声道生效。
/// 交叉馈送把对侧声道延迟 0.32ms 并经 700Hz 一阶低通后按比例混入本声道，
/// 近似人头遮挡与远侧扬声器的到达时间差；中侧展宽放大 side 分量，
/// 产生声音「跳出音箱框」的包围感。单声道内容（左右相同）不受影响。
const SPATIAL_DELAY_MS: f64 = 0.45;
const SPATIAL_CROSSFEED_MAX: f64 = 0.30;
const SPATIAL_CROSSFEED_HZ: f64 = 700.0;
/// 中侧展宽的基础增益（不含交叉馈送补偿），满强度时 side 放大上限 4 倍。
const SPATIAL_SIDE_MAX: f64 = 2.2;
const SPATIAL_SIDE_GAIN_LIMIT: f64 = 4.0;

pub struct Spatial {
    /// 前两个声道各自的输入环形缓冲（等长，共享索引）。
    delay: Vec<Vec<f64>>,
    index: usize,
    /// 交叉馈送通路的一阶低通状态（L 侧存对侧 R 的低通，R 侧存 L 的）。
    lpf: [f64; 2],
    enabled: bool,
    current_amount: f64,
    target_amount: f64,
}

impl Spatial {
    pub fn new(channels: usize, sample_rate: u32) -> Self {
        let length = ((SPATIAL_DELAY_MS / 1000.0 * sample_rate as f64).round() as usize).max(2);
        Self {
            delay: vec![vec![0.0; length]; channels.min(2).max(1)],
            index: 0,
            lpf: [0.0; 2],
            enabled: false,
            current_amount: 0.0,
            target_amount: 0.0,
        }
    }

    pub fn set_parameters(&mut self, enabled: bool, amount: f64) {
        self.target_amount = if amount.is_finite() {
            amount.clamp(0.0, 1.0)
        } else {
            0.0
        };
        self.enabled = enabled;
    }

    pub fn active(&self) -> bool {
        self.enabled && self.target_amount > 0.0
    }

    /// 强度逐块平滑逼近目标，拖动滑杆无 zipper 噪声。
    pub fn process(&mut self, samples: &mut [f64], channels: usize, sample_rate: u32) {
        if channels < 2 {
            return;
        }
        let frames = samples.len() / channels;
        if frames == 0 {
            return;
        }
        let amount = 1.0 - (-(frames as f64) / (0.08 * sample_rate as f64)).exp();
        self.current_amount += (self.target_amount - self.current_amount) * amount;
        let alpha = 1.0 - (-(2.0 * PI * SPATIAL_CROSSFEED_HZ / sample_rate as f64)).exp();
        let crossfeed = SPATIAL_CROSSFEED_MAX * self.current_amount;
        // 交叉馈送会把 side 分量衰减到 1-2*crossfeed（低频稳态），
        // 展宽增益按此补偿并额外放大，避免「馈送越强声像越窄」的倒挂。
        let side_gain = (((1.0 + SPATIAL_SIDE_MAX * self.current_amount)
            / (1.0 - 2.0 * crossfeed))
            .max(1.0))
        .min(SPATIAL_SIDE_GAIN_LIMIT);
        for frame in samples.chunks_exact_mut(channels) {
            let (left, right) = (frame[0], frame[1]);
            // 先读环形缓冲最旧样本（即对侧声道延迟后的输入），再写入新值。
            let delayed_right = self.delay[1][self.index];
            let delayed_left = self.delay[0][self.index];
            self.lpf[0] += alpha * (delayed_right - self.lpf[0]);
            self.lpf[1] += alpha * (delayed_left - self.lpf[1]);
            self.delay[0][self.index] = left;
            self.delay[1][self.index] = right;
            self.index += 1;
            if self.index >= self.delay[0].len() {
                self.index = 0;
            }
            // 交叉馈送：直接混入按 crossfeed 比例靠拢低通后的对侧信号。
            let out_left = left + (self.lpf[0] - left) * crossfeed;
            let out_right = right + (self.lpf[1] - right) * crossfeed;
            // 中侧展宽：side 分量按强度放大，mid 不动保证单声道兼容。
            let mid = (out_left + out_right) * 0.5;
            let side = (out_left - out_right) * 0.5 * side_gain;
            frame[0] = (mid + side).clamp(-1.0, 1.0);
            frame[1] = (mid - side).clamp(-1.0, 1.0);
        }
    }

    pub fn reset(&mut self) {
        for buffer in &mut self.delay {
            buffer.fill(0.0);
        }
        self.index = 0;
        self.lpf = [0.0; 2];
        self.current_amount = 0.0;
    }
}

// ── 人声增强 / 虚拟低音共用的单段双二阶滤波器 ──────────────────────
//
// 这两个效果只需要一两个固定频点的滤波器，与 10 段 EQ 的固定频点表无关，
// 因此不复用 vendor 的 Equalizer（它按 10 段固定频点分配，改频点要重建整个实例）。
// RBJ 系数、转置直接 II 型，f64，无分配、无 unsafe。
#[derive(Clone, Copy, Default)]
struct BiquadState {
    z1: f64,
    z2: f64,
}

#[derive(Clone, Copy)]
struct Biquad {
    b0: f64,
    b1: f64,
    b2: f64,
    a1: f64,
    a2: f64,
}

impl Biquad {
    /// 峰值（peaking）段：在 frequency 处提升 gain_db，Q 决定带宽。
    fn peaking(sample_rate: u32, frequency: f64, q: f64, gain_db: f64) -> Self {
        let frequency = frequency.clamp(20.0, sample_rate as f64 * 0.45);
        let a = 10.0_f64.powf(gain_db / 40.0);
        let w = 2.0 * PI * frequency / sample_rate as f64;
        let alpha = w.sin() / (2.0 * q.max(0.1));
        let cos = w.cos();
        let a0 = 1.0 + alpha / a;
        Self {
            b0: (1.0 + alpha * a) / a0,
            b1: (-2.0 * cos) / a0,
            b2: (1.0 - alpha * a) / a0,
            a1: (-2.0 * cos) / a0,
            a2: (1.0 - alpha / a) / a0,
        }
    }

    fn lowpass(sample_rate: u32, frequency: f64, q: f64) -> Self {
        let frequency = frequency.clamp(20.0, sample_rate as f64 * 0.45);
        let w = 2.0 * PI * frequency / sample_rate as f64;
        let alpha = w.sin() / (2.0 * q.max(0.1));
        let cos = w.cos();
        let a0 = 1.0 + alpha;
        Self {
            b0: (1.0 - cos) * 0.5 / a0,
            b1: (1.0 - cos) / a0,
            b2: (1.0 - cos) * 0.5 / a0,
            a1: (-2.0 * cos) / a0,
            a2: (1.0 - alpha) / a0,
        }
    }

    fn highpass(sample_rate: u32, frequency: f64, q: f64) -> Self {
        let frequency = frequency.clamp(10.0, sample_rate as f64 * 0.45);
        let w = 2.0 * PI * frequency / sample_rate as f64;
        let alpha = w.sin() / (2.0 * q.max(0.1));
        let cos = w.cos();
        let a0 = 1.0 + alpha;
        Self {
            b0: (1.0 + cos) * 0.5 / a0,
            b1: -(1.0 + cos) / a0,
            b2: (1.0 + cos) * 0.5 / a0,
            a1: (-2.0 * cos) / a0,
            a2: (1.0 - alpha) / a0,
        }
    }

    fn process(&self, state: &mut BiquadState, x: f64) -> f64 {
        let y = self.b0 * x + state.z1;
        state.z1 = self.b1 * x - self.a1 * y + state.z2;
        state.z2 = self.b2 * x - self.a2 * y;
        // 极端参数下 biquad 可能进入自激：钳位一下状态，避免整条链被 NaN 污染。
        if !y.is_finite() {
            *state = BiquadState::default();
            return 0.0;
        }
        y
    }
}

/// 人声增强：只处理左右声道的中置分量（L+R）/2，再把「被提升的那部分」等量加回左右。
///
/// 这样做的两个好处：
/// - 伴奏里各自独立的左右声道分量不会被一起抬高，人声与伴奏的比例才真的变了；
/// - 左右声像完全不变（两侧加的是同一个增量），不会把主唱拉偏。
///
/// 结构是两个固定频点的 peaking：2.6kHz 提升咬字与齿音以上的「存在感」，
/// 300Hz 小幅收一点浑浊。增益按 amount 线性缩放增量，拖动滑杆不产生 zipper 噪声。
const VOCAL_PRESENCE_HZ: f64 = 2600.0;
const VOCAL_PRESENCE_Q: f64 = 0.9;
const VOCAL_PRESENCE_MAX_DB: f64 = 7.0;
const VOCAL_MUD_HZ: f64 = 300.0;
const VOCAL_MUD_Q: f64 = 1.1;
const VOCAL_MUD_MAX_DB: f64 = 3.0;

pub struct Vocal {
    presence: Biquad,
    mud: Biquad,
    presence_state: BiquadState,
    mud_state: BiquadState,
    enabled: bool,
    current: f64,
    target: f64,
}

impl Vocal {
    pub fn new(sample_rate: u32) -> Self {
        Self {
            presence: Biquad::peaking(
                sample_rate,
                VOCAL_PRESENCE_HZ,
                VOCAL_PRESENCE_Q,
                VOCAL_PRESENCE_MAX_DB,
            ),
            mud: Biquad::peaking(sample_rate, VOCAL_MUD_HZ, VOCAL_MUD_Q, -VOCAL_MUD_MAX_DB),
            presence_state: BiquadState::default(),
            mud_state: BiquadState::default(),
            enabled: false,
            current: 0.0,
            target: 0.0,
        }
    }

    pub fn set_parameters(&mut self, enabled: bool, amount: f64) {
        self.target = if amount.is_finite() {
            amount.clamp(0.0, 1.0)
        } else {
            0.0
        };
        self.enabled = enabled;
    }

    pub fn active(&self) -> bool {
        self.enabled && self.target > 0.0
    }

    /// 强度按块平滑逼近目标（0.08s），与混响 / 空间音效同一节奏。
    pub fn process(&mut self, samples: &mut [f64], channels: usize, sample_rate: u32) {
        if channels == 0 {
            return;
        }
        let frames = samples.len() / channels;
        if frames == 0 {
            return;
        }
        let amount = 1.0 - (-(frames as f64) / (0.08 * sample_rate as f64)).exp();
        self.current += (self.target - self.current) * amount;
        let mix = self.current;
        if mix <= 0.0 {
            return;
        }
        for frame in samples.chunks_exact_mut(channels) {
            let mid = if channels == 1 {
                frame[0]
            } else {
                (frame[0] + frame[1]) * 0.5
            };
            let shaped = self.presence.process(&mut self.presence_state, mid);
            let shaped = self.mud.process(&mut self.mud_state, shaped);
            let delta = (shaped - mid) * mix;
            if channels == 1 {
                frame[0] = (frame[0] + delta).clamp(-1.0, 1.0);
            } else {
                frame[0] = (frame[0] + delta).clamp(-1.0, 1.0);
                frame[1] = (frame[1] + delta).clamp(-1.0, 1.0);
            }
        }
    }

    pub fn reset(&mut self) {
        self.presence_state = BiquadState::default();
        self.mud_state = BiquadState::default();
        self.current = 0.0;
    }
}

/// 虚拟低音：小扬声器放不出 60Hz，但它的二次 / 三次谐波落在 120 / 180Hz 就能被听到，
/// 听觉上会「补回」缺失的低频（missing fundamental）。
///
/// 做法是把 140Hz 以下低通出来，平方得到纯二次谐波、立方补一点三次谐波，
/// 再高通掉整流产生的直流与残余基频，最后按强度叠回干声。
/// 只在原信号本身有低频时才产生谐波，纯中高频内容（人声、弦乐）不会被染色。
const BASS_SPLIT_HZ: f64 = 140.0;
const BASS_DC_HZ: f64 = 45.0;
/// 谐波能量标定：低通信号幅度 0.3 时，平方后 0.09，×4 后与基频同量级。
const BASS_SECOND_GAIN: f64 = 4.0;
const BASS_THIRD_GAIN: f64 = 1.5;
const BASS_MAX_MIX: f64 = 1.0;

pub struct VirtualBass {
    lowpass: Biquad,
    dc_block: Biquad,
    low_state: [BiquadState; 2],
    dc_state: [BiquadState; 2],
    enabled: bool,
    current: f64,
    target: f64,
}

impl VirtualBass {
    pub fn new(sample_rate: u32) -> Self {
        Self {
            lowpass: Biquad::lowpass(sample_rate, BASS_SPLIT_HZ, std::f64::consts::FRAC_1_SQRT_2),
            dc_block: Biquad::highpass(sample_rate, BASS_DC_HZ, std::f64::consts::FRAC_1_SQRT_2),
            low_state: [BiquadState::default(); 2],
            dc_state: [BiquadState::default(); 2],
            enabled: false,
            current: 0.0,
            target: 0.0,
        }
    }

    pub fn set_parameters(&mut self, enabled: bool, amount: f64) {
        self.target = if amount.is_finite() {
            amount.clamp(0.0, 1.0)
        } else {
            0.0
        };
        self.enabled = enabled;
    }

    pub fn active(&self) -> bool {
        self.enabled && self.target > 0.0
    }

    pub fn process(&mut self, samples: &mut [f64], channels: usize, sample_rate: u32) {
        if channels == 0 {
            return;
        }
        let frames = samples.len() / channels;
        if frames == 0 {
            return;
        }
        let amount = 1.0 - (-(frames as f64) / (0.08 * sample_rate as f64)).exp();
        self.current += (self.target - self.current) * amount;
        let mix = self.current * BASS_MAX_MIX;
        if mix <= 0.0 {
            return;
        }
        for frame in samples.chunks_exact_mut(channels) {
            // 前两个声道各走一条独立滤波链；其余声道（如中置 / 环绕）不参与，
            // 避免把低频谐波塞进对白声道。
            let limit = channels.min(2);
            for channel in 0..limit {
                let dry = frame[channel];
                let low = self.lowpass.process(&mut self.low_state[channel], dry);
                let harmonics = low * low * BASS_SECOND_GAIN + low * low * low * BASS_THIRD_GAIN;
                let shaped = self.dc_block.process(&mut self.dc_state[channel], harmonics);
                frame[channel] = (dry + shaped * mix).clamp(-1.0, 1.0);
            }
        }
    }

    pub fn reset(&mut self) {
        self.low_state = [BiquadState::default(); 2];
        self.dc_state = [BiquadState::default(); 2];
        self.current = 0.0;
    }
}

pub struct Effects {
    eq: Equalizer,
    spatial: Spatial,
    reverb: Reverb,
    vocal: Vocal,
    bass: VirtualBass,
    sample_rate: u32,
    channels: usize,
    current_gains: [f64; 10],
    target_gains: [f64; 10],
    eq_enabled: bool,
    loudness_enabled: bool,
    meter: Option<MomentaryMeter>,
    target_lufs: f64,
    /// 预分析整曲响度；Some 时进入静态增益模式，不再跟随瞬时响度。
    track_lufs: Option<f64>,
    /// 由 track_lufs 直接算出的目标增益。
    track_gain: f64,
    gain: f64,
    limiter_gain: f64,
    /// 新片段（切歌、跳转、开启响度）的首个有效读数用更短的时间常数收敛。
    settling: bool,
    /// 引擎重建时从上一段接管的增益，留到下一次启停切换时生效。
    carried_gain: bool,
}
impl Effects {
    /// Canonical layout for the channel count, as with Media3's NO_VALUE mask.
    pub fn new(sample_rate: u32, channels: usize) -> Self {
        Self::with_channel_mask(sample_rate, channels, -1)
    }
    pub fn with_channel_mask(sample_rate: u32, channels: usize, channel_mask: i32) -> Self {
        let weights = weights_for_mask(channels, channel_mask);
        let mut config = EqualizerConfig::new();
        for frequency in EQ_FREQUENCIES {
            let frequency = frequency.min(sample_rate as f64 * 0.45);
            config = config.add_band(EqBand::peaking(
                frequency,
                0.0,
                octave_q(frequency, sample_rate),
            ));
        }
        Self {
            eq: Equalizer::new(config, sample_rate as f64, channels),
            spatial: Spatial::new(channels, sample_rate),
            reverb: Reverb::new(channels, sample_rate),
            vocal: Vocal::new(sample_rate),
            bass: VirtualBass::new(sample_rate),
            sample_rate,
            channels,
            current_gains: [0.0; 10],
            target_gains: [0.0; 10],
            eq_enabled: false,
            loudness_enabled: false,
            meter: weights.map(|weights| MomentaryMeter::new(sample_rate, &weights)),
            target_lufs: -14.0,
            track_lufs: None,
            track_gain: 1.0,
            gain: 1.0,
            limiter_gain: 1.0,
            settling: true,
            carried_gain: false,
        }
    }
    pub fn set_parameters(
        &mut self,
        eq: bool,
        loudness: bool,
        target: f64,
        track_lufs: f64,
        gains: [f64; 10],
        reverb: bool,
        reverb_wet: f64,
        reverb_damping: f64,
        reverb_width: f64,
        spatial: bool,
        spatial_amount: f64,
    ) {
        self.spatial.set_parameters(spatial, spatial_amount);
        self.reverb.set_parameters(reverb, reverb_wet, reverb_damping, reverb_width);
        if loudness != self.loudness_enabled {
            if let Some(meter) = &mut self.meter {
                meter.reset();
            }
            // 重建引擎后首次启用响度时先接管上一段的增益：否则下一首会以 0 dB
            // 原始电平播完整个 400ms 计量窗口，听感就是「切歌时音量先涨回去」。
            // 用户手动开关时没有可接管的增益，仍从 0 dB 起。
            if !std::mem::take(&mut self.carried_gain) {
                self.gain = 1.0;
            }
            self.settling = true;
        }
        if loudness != self.loudness_enabled || eq != self.eq_enabled {
            // The protection ceiling depends on the mode; instant attack keeps
            // the output under the new ceiling right after this reset.
            self.limiter_gain = 1.0;
        }
        self.eq_enabled = eq;
        self.loudness_enabled = loudness;
        self.target_lufs = if target.is_finite() {
            target.clamp(-40.0, 0.0)
        } else {
            -14.0
        };
        // 0 / 越界表示这首歌没有标签参考值（真实整曲响度恒为负，到不了 -5 LUFS）。
        self.track_lufs = (track_lufs.is_finite() && (-70.0..=-5.0).contains(&track_lufs))
            .then_some(track_lufs);
        self.track_gain = match self.track_lufs {
            Some(lufs) => 10.0_f64
                .powf((self.target_lufs - lufs) / 20.0)
                .clamp(LOUDNESS_MIN_GAIN, LOUDNESS_MAX_GAIN),
            None => 1.0,
        };
        self.target_gains = gains.map(|v| {
            if v.is_finite() {
                v.clamp(-12.0, 12.0)
            } else {
                0.0
            }
        });
    }
    /// 人声增强与虚拟低音。独立成一个下发入口：这两个效果的参数与 EQ / 混响 / 空间音效
    /// 无关，分开下发可避免为了加两个开关而改动已有的 set_parameters 调用点。
    pub fn set_tone_parameters(
        &mut self,
        vocal: bool,
        vocal_amount: f64,
        bass: bool,
        bass_amount: f64,
    ) {
        self.vocal.set_parameters(vocal, vocal_amount);
        self.bass.set_parameters(bass, bass_amount);
    }

    pub fn current_gains(&self) -> [f64; 10] {
        self.current_gains
    }
    #[cfg(test)]
    pub(crate) fn processed_band_count(&self) -> usize {
        self.eq.config().bands.iter().filter(|b| b.enabled).count()
    }
    /// Continues smoothing from a previous instance instead of from flat.
    pub fn restore_gains(&mut self, gains: [f64; 10]) {
        self.current_gains = gains;
    }
    /// 上一段已收敛的响度增益；响度未开启时没有可接管的量。
    pub fn loudness_gain(&self) -> Option<f64> {
        (self.loudness_enabled && self.gain.is_finite()).then_some(self.gain)
    }
    /// 峰值保护当前施加的衰减（线性，1.0 = 完全没削）。
    ///
    /// [loudness_gain] 是「想加多少」，这个值是「实际被削回多少」：两者相乘才是
    /// 真正落在音频上的净增益。正增益推不动时，就是这里小于 1。
    pub fn limiter_attenuation(&self) -> Option<f64> {
        if self.loudness_enabled && self.limiter_gain.is_finite() {
            Some(self.limiter_gain.clamp(0.0, 1.0))
        } else {
            None
        }
    }

    /// 重建引擎（切歌换格式）时接管上一段的响度增益，避免新片段从 0 dB 起。
    pub fn restore_loudness_gain(&mut self, gain: f64) {
        if gain.is_finite() && gain > 0.0 {
            self.gain = gain.clamp(LOUDNESS_MIN_GAIN, LOUDNESS_MAX_GAIN);
            self.carried_gain = true;
        }
    }
    pub fn active(&self) -> bool {
        self.eq_enabled
            || self.spatial.active()
            || self.reverb.active()
            || self.vocal.active()
            || self.bass.active()
            || (self.loudness_enabled && self.meter.is_some())
    }
    pub fn process(&mut self, samples: &mut [f64]) {
        let frames = samples.len() / self.channels;
        if self.eq_enabled {
            let amount = 1.0 - (-(frames as f64) / (0.03 * self.sample_rate as f64)).exp();
            let mut any_band = false;
            for (band, original_frequency) in EQ_FREQUENCIES.iter().enumerate() {
                self.current_gains[band] +=
                    (self.target_gains[band] - self.current_gains[band]) * amount;
                // A peaking band near 0 dB is an identity filter: skip its biquad
                // (as the C++ engine did). Its DF1 history already tracks the
                // input, so re-enabling it later does not click.
                let usable = *original_frequency < self.sample_rate as f64 * 0.48
                    && self.current_gains[band].abs() >= SILENT_BAND_DB;
                any_band |= usable;
                let frequency = original_frequency.min(self.sample_rate as f64 * 0.45);
                self.eq.update_band(
                    band,
                    EqBand::peaking(
                        frequency,
                        self.current_gains[band],
                        octave_q(frequency, self.sample_rate),
                    )
                    .with_enabled(usable),
                );
            }
            if any_band {
                self.eq.process_interleaved(samples, frames);
            }
        }
        // 空间音效位于 EQ 之后、混响之前：先给干声做虚拟环绕定位，
        // 再叠加房间反射；湿声与展宽的能量都进入响度归一化，峰值保护兜底。
        if self.spatial.active() {
            self.spatial.process(samples, self.channels, self.sample_rate);
        }
        // 人声增强放在混响之前：存在感提升要进入房间反射，听起来才像「同一个人声」，
        // 而不是在原声上另贴一层明亮的中置。
        if self.vocal.active() {
            self.vocal.process(samples, self.channels, self.sample_rate);
        }
        // 混响位于 EQ 之后、响度计量与限幅之前：湿声能量会进入响度归一化，
        // 峰值仍受零前瞻保护约束，不会因为湿声叠加而削波。
        if self.reverb.active() {
            self.reverb.process(samples, self.channels, self.sample_rate);
        }
        // 虚拟低音放在混响之后、响度之前：谐波由整条链（含湿声）的低频生成，
        // 尾音的低音与谐波才对得上；峰值由后面的增益 / 限幅级兜底。
        if self.bass.active() {
            self.bass.process(samples, self.channels, self.sample_rate);
        }
        // 静态曲目增益：曲库里有标签参考值就直接锁到目标电平，不再跑瞬时计量
        // （省掉每块两次 K 加权，也彻底消除切歌时的跟随过程）。
        if self.loudness_enabled && self.track_lufs.is_some() {
            let next_gain = if self.settling {
                // 片段起点：参数在首块之前就已下发，直接落在目标值上。
                self.settling = false;
                self.track_gain
            } else {
                // 播放中分析结果才到（或用户改了目标）：200ms 内滑过去。
                let amount =
                    1.0 - (-(frames as f64) / (0.2 * self.sample_rate as f64)).exp();
                self.gain + (self.track_gain - self.gain) * amount
            };
            self.apply_gain(samples, frames, next_gain, LOUDNESS_CEILING);
            return;
        }
        let (next_gain, ceiling) = match &mut self.meter {
            Some(meter) if self.loudness_enabled => {
                for frame in samples.chunks_exact(self.channels) {
                    meter.process_frame(frame);
                }
                let lufs = meter.loudness();
                let measured = lufs.is_finite() && lufs > -70.0;
                let target_gain = if measured {
                    10.0_f64
                        .powf((self.target_lufs - lufs) / 20.0)
                        .clamp(LOUDNESS_MIN_GAIN, LOUDNESS_MAX_GAIN)
                } else {
                    // 计量窗口未填满（切歌后的前 400ms）或近似静音：维持当前增益，
                    // 不要回到 0 dB。
                    self.gain
                };
                let seconds = if self.settling && measured {
                    // 片段起点：接管来的增益只是估计值，首个读数到达后快速贴到正确电平。
                    // 时间常数 80ms，20ms 一块，约 4 块（<100ms）即可收敛到 95%。
                    self.settling = false;
                    SETTLE_SECONDS
                } else if target_gain > self.gain {
                    0.8
                } else {
                    0.2
                };
                let amount = 1.0 - (-(frames as f64) / (seconds * self.sample_rate as f64)).exp();
                (
                    self.gain + (target_gain - self.gain) * amount,
                    LOUDNESS_CEILING,
                )
            }
            // EQ boosts can exceed full scale, which the PCM encoder would hard
            // clip. Engage only above full scale so flat EQ and masters that
            // stay in range pass bit-exactly (gain stays 1.0 without loudness).
            // 人声增强 / 虚拟低音同样是「叠加能量」型效果，走同一条零前瞻保护：
            // 不超过满刻度时增益恒为 1.0（逐字节透明），超过才削顶。
            _ if self.eq_enabled || self.vocal.active() || self.bass.active() => {
                (self.gain, FULL_SCALE)
            }
            _ => return,
        };
        self.apply_gain(samples, frames, next_gain, ceiling);
    }

    /// 块内线性过渡增益 + 逐样本峰值保护。静态与动态两条路径共用。
    fn apply_gain(&mut self, samples: &mut [f64], frames: usize, next_gain: f64, ceiling: f64) {
        let release = 1.0 - (-1.0 / (0.15 * self.sample_rate as f64)).exp();
        for (i, frame) in samples.chunks_exact_mut(self.channels).enumerate() {
            let t = if frames > 1 {
                i as f64 / (frames - 1) as f64
            } else {
                1.0
            };
            let gain = self.gain + (next_gain - self.gain) * t;
            let peak = frame.iter().map(|v| (v * gain).abs()).fold(0.0, f64::max);
            let desired = if peak > ceiling { ceiling / peak } else { 1.0 };
            if desired < self.limiter_gain {
                self.limiter_gain = desired;
            } else {
                self.limiter_gain =
                    (self.limiter_gain + (1.0 - self.limiter_gain) * release).min(desired);
            }
            for sample in frame {
                *sample = (*sample * gain * self.limiter_gain).clamp(-1.0, 1.0);
            }
        }
        self.gain = next_gain;
    }
    pub fn reset(&mut self) {
        self.eq.reset();
        self.spatial.reset();
        self.reverb.reset();
        self.vocal.reset();
        self.bass.reset();
        if let Some(meter) = &mut self.meter {
            meter.reset();
        }
        // 增益跨片段保留：切歌、跳转、AudioTrack 不连续点都会走到这里，把它归 1.0
        // 会让新片段在计量窗口填满前按原始电平播放，听感即为「音量先涨回去」。
        // 峰值保护仍然复位，重新按新片段的峰值收紧。
        self.limiter_gain = 1.0;
        self.settling = true;
    }
}
pub fn eq_coefficients(sample_rate: u32, band: usize, gain: f64) -> BiquadCoefficients {
    let frequency = EQ_FREQUENCIES[band].min(sample_rate as f64 * 0.45);
    BiquadCoefficients::peaking(
        sample_rate as f64,
        frequency,
        octave_q(frequency, sample_rate),
        gain,
    )
}
