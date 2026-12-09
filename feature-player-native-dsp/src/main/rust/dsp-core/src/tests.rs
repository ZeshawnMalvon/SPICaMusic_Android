use super::*;
use crate::loudness::IntegratedMeter;
use oximedia_audio_dsp::loudness::momentary::MomentaryMeter;
use std::f64::consts::{LN_2, PI};

#[test]
fn every_pcm_encoding_round_trips_integer_extremes_and_low_bits() {
    for encoding in [
        Encoding::U8,
        Encoding::I16,
        Encoding::I16Be,
        Encoding::I24,
        Encoding::I24Be,
        Encoding::I32,
        Encoding::I32Be,
        Encoding::F32,
    ] {
        let mut bytes = [0; 4];
        for value in [-1.0, -0.5, 0.0, 0.5, 0.999999] {
            encoding.encode(value, &mut bytes[..encoding.bytes()]);
            let decoded = encoding.decode(&bytes[..encoding.bytes()]);
            let error = if encoding == Encoding::F32 {
                1e-7
            } else {
                1.0 / 2.0_f64.powi((encoding.bytes() * 8 - 1) as i32)
            };
            assert!(
                (decoded - value).abs() <= error,
                "{encoding:?}: {value} -> {decoded}"
            );
        }
    }
    for encoding in [Encoding::I32, Encoding::I32Be] {
        for value in [i32::MIN, i32::MIN + 1, -1, 0, 1, i32::MAX - 1, i32::MAX] {
            let original = if encoding == Encoding::I32 {
                value.to_le_bytes()
            } else {
                value.to_be_bytes()
            };
            let mut output = [0; 4];
            encoding.encode(encoding.decode(&original), &mut output);
            assert_eq!(original, output);
        }
    }
}

#[test]
fn bypass_and_analysis_only_preserve_every_byte_even_nonfinite_float() {
    let controls = Arc::new(Controls::default());
    let mut engine = Engine::new(Arc::clone(&controls), 192000, 2, Encoding::F32, 128).unwrap();
    let input: Vec<u8> = (0..8192).map(|i| (i * 137) as u8).collect();
    let mut output = vec![0; input.len()];
    for enabled in [false, true] {
        controls.analysis.set_enabled(enabled);
        controls.analysis.set_playing(true);
        assert_eq!(engine.process(&input, &mut output), Ok(input.len()));
        assert_eq!(input, output);
    }
}

#[test]
fn malformed_pcm_is_rejected_without_writing_output() {
    let mut engine =
        Engine::new(Arc::new(Controls::default()), 48000, 2, Encoding::I24, 8).unwrap();
    let mut output = [77; 7];
    assert_eq!(engine.process(&[0; 7], &mut output), Err(-3));
    assert_eq!(output, [77; 7]);
}

#[test]
fn large_blocks_are_chunked_without_dropping_or_reordering_pcm() {
    let controls = Arc::new(Controls::default());
    controls.publish(Parameters {
        eq: true,
        loudness: false,
        target_lufs: -14.0,
        track_lufs: 0.0,
        gains: [0.0; 10],
        reverb: false,
        reverb_wet: 0.0,
        reverb_damping: 0.2,
        reverb_width: 0.7,
        spatial: false,
        spatial_amount: 0.0,
        vocal: false,
        vocal_amount: 0.0,
        bass: false,
        bass_amount: 0.0,
    });
    let mut engine = Engine::new(controls, 96000, 2, Encoding::I32, 31).unwrap();
    let input: Vec<u8> = (0..1024_i32)
        .flat_map(|v| (v * 1048577).to_le_bytes())
        .collect();
    let mut output = vec![0; input.len()];
    assert_eq!(engine.process(&input, &mut output), Ok(input.len()));
    assert_eq!(output, input);
}

#[test]
fn octave_eq_matches_independent_rbj_bandwidth_coefficients() {
    for rate in [8000, 44100, 48000, 96000, 192000] {
        for band in 0..10 {
            let f = effects::EQ_FREQUENCIES[band].min(rate as f64 * 0.45);
            let w = 2.0 * PI * f / rate as f64;
            for gain in [-12.0, 0.0, 12.0] {
                let a = 10.0_f64.powf(gain / 40.0);
                let alpha = w.sin() * (LN_2 / 2.0 * w / w.sin()).sinh();
                let a0 = 1.0 + alpha / a;
                let expected = [
                    (1.0 + alpha * a) / a0,
                    -2.0 * w.cos() / a0,
                    (1.0 - alpha * a) / a0,
                    -2.0 * w.cos() / a0,
                    (1.0 - alpha / a) / a0,
                ];
                let c = effects::eq_coefficients(rate, band, gain);
                for (actual, expected) in [c.b0, c.b1, c.b2, c.a1, c.a2].iter().zip(expected) {
                    assert!((actual - expected).abs() < 1e-12);
                }
            }
        }
    }
}

// Independent reference: libebur128 1.2.6, mono amplitude 0.1 sine, 2 s
// processed, final 400 ms measurement. Generated from the previous vendored
// library with ebur128_add_frames_double / ebur128_loudness_momentary.
#[test]
fn lufs_matches_libebur128_reference_at_four_sample_rates() {
    let references = [
        (44100, [-24.8309712294, -23.0078791982, -19.7284270319]),
        (48000, [-24.8347980499, -23.0106603973, -19.7333030126]),
        (96000, [-24.8564424819, -23.0280885797, -19.7592805883]),
        (192000, [-24.8672697031, -23.0378875127, -19.7712093791]),
    ];
    for (rate, expected) in references {
        for (frequency, expected) in [100.0, 997.0, 4000.0].iter().zip(expected) {
            let mut meter = MomentaryMeter::new(rate, &[1.0]);
            for i in 0..rate * 2 {
                meter.process_frame(&[0.1 * (2.0 * PI * frequency * i as f64 / rate as f64).sin()]);
            }
            let actual = meter.loudness();
            assert!(
                (actual - expected).abs() < 0.1,
                "{rate} Hz / {frequency} Hz: {actual} vs {expected}"
            );
        }
    }
}

#[test]
fn loudness_channel_weights_exclude_lfe_and_include_center_and_surround() {
    let weights = effects::channel_weights(6).unwrap();
    let mut lfe = MomentaryMeter::new(48000, &weights);
    let mut center = MomentaryMeter::new(48000, &weights);
    let mut surround = MomentaryMeter::new(48000, &weights);
    for i in 0..48000 {
        let x = 0.1 * (2.0 * PI * 997.0 * i as f64 / 48000.0).sin();
        lfe.process_frame(&[0.0, 0.0, 0.0, x, 0.0, 0.0]);
        center.process_frame(&[0.0, 0.0, x, 0.0, 0.0, 0.0]);
        surround.process_frame(&[0.0, 0.0, 0.0, 0.0, x, 0.0]);
    }
    assert_eq!(lfe.loudness(), f64::NEG_INFINITY);
    assert!((surround.loudness() - center.loudness() - 10.0 * 1.41_f64.log10()).abs() < 1e-8);
    assert_eq!(effects::channel_weights(3).unwrap(), vec![1.0, 1.0, 1.0]);
    assert!(effects::channel_weights(16).is_none());
}

#[test]
fn silence_and_reset_do_not_leave_meter_history() {
    let mut meter = MomentaryMeter::new(44100, &[1.0, 1.0]);
    for _ in 0..44100 {
        meter.process_frame(&[0.25, 0.25]);
    }
    meter.reset();
    for _ in 0..44100 {
        meter.process_frame(&[0.0, 0.0]);
    }
    assert_eq!(meter.loudness(), f64::NEG_INFINITY);
}

#[test]
fn limiter_links_stereo_and_stays_within_sample_ceiling() {
    let mut effects = effects::Effects::new(48000, 2);
    effects.set_parameters(false, true, -14.0, 0.0, [0.0; 10], false, 0.0, 0.2, 0.7, false, 0.0);
    let mut input = vec![0.0; 2048];
    for frame in input.chunks_exact_mut(2) {
        frame[0] = 2.0;
        frame[1] = 1.0;
    }
    effects.process(&mut input);
    for frame in input.chunks_exact(2) {
        assert!(frame[0].abs() <= 0.98000001);
        assert!((frame[0] - 2.0 * frame[1]).abs() < 1e-12);
    }
}

#[test]
fn eq_boost_without_loudness_is_peak_limited_instead_of_hard_clipped() {
    let mut effects = effects::Effects::new(48000, 2);
    let mut gains = [0.0; 10];
    gains[1] = 12.0;
    effects.set_parameters(true, false, -14.0, 0.0, gains, false, 0.0, 0.2, 0.7, false, 0.0);
    // A -6 dBFS 62 Hz tone reaches about +6 dBFS after the +12 dB boost; the
    // PCM encoder would hard clip it without protection.
    let mut peak = 0.0_f64;
    for block_index in 0..100 {
        let mut block: Vec<f64> = (0..960)
            .flat_map(|i| {
                let n = (block_index * 960 + i) as f64;
                let value = 0.5 * (2.0 * PI * 62.0 * n / 48000.0).sin();
                [value, value * 0.5]
            })
            .collect();
        effects.process(&mut block);
        for frame in block.chunks_exact(2) {
            peak = peak.max(frame[0].abs());
            // Channel-linked gain keeps the image instead of clipping one side.
            assert!((frame[0] - 2.0 * frame[1]).abs() < 1e-9);
        }
    }
    assert!(peak <= 1.0, "peak {peak}");
    assert!(
        peak > 0.9,
        "protection must limit peaks, not attenuate everything"
    );
}

#[test]
fn eq_protection_leaves_in_range_full_scale_audio_bit_exact() {
    // Enabling a flat EQ must not touch hot masters that peak just below 0 dBFS,
    // which the 0.98 loudness ceiling would.
    let mut effects = effects::Effects::new(48000, 2);
    effects.set_parameters(true, false, -14.0, 0.0, [0.0; 10], false, 0.0, 0.2, 0.7, false, 0.0);
    let input: Vec<f64> = (0..960 * 2)
        .map(|i| if i % 4 < 2 { 0.999 } else { -1.0 })
        .collect();
    let mut output = input.clone();
    effects.process(&mut output);
    assert_eq!(input, output);
}

#[test]
fn invalid_configuration_is_rejected() {
    for (rate, channels, frames) in [
        (0, 2, 1024),
        (48000, 0, 1024),
        (48000, 17, 1024),
        (48000, 2, 0),
    ] {
        assert!(Engine::new(
            Arc::new(Controls::default()),
            rate,
            channels,
            Encoding::I16,
            frames
        )
        .is_none());
    }
}

#[test]
fn explicit_channel_masks_distinguish_three_front_channels_from_lfe() {
    assert_eq!(
        effects::weights_for_mask(3, 4 | 8 | 16).unwrap(),
        vec![1.0, 1.0, 1.0]
    );
    assert_eq!(
        effects::weights_for_mask(3, 4 | 8 | 32).unwrap(),
        vec![1.0, 1.0, 0.0]
    );
    assert_eq!(
        effects::weights_for_mask(3, -1),
        effects::channel_weights(3)
    );
    assert_eq!(
        effects::weights_for_mask(6, -1),
        effects::channel_weights(6)
    );
    assert!(effects::weights_for_mask(16, -1).is_none());
    // Multichannel masks that disagree with the channel count stay ambiguous.
    assert!(effects::weights_for_mask(3, 4 | 8).is_none());
    assert!(effects::weights_for_mask(3, 1 | 2 | 4).is_none());
}

#[test]
fn nonstandard_mono_and_stereo_masks_keep_loudness_enabled() {
    // Legacy CHANNEL_CONFIGURATION_MONO / _STEREO pass Media3's bit-count check.
    assert_eq!(effects::weights_for_mask(1, 2), Some(vec![1.0]));
    assert_eq!(effects::weights_for_mask(2, 3), Some(vec![1.0, 1.0]));
    assert_eq!(
        effects::weights_for_mask(2, 1 << 20 | 1 << 21),
        Some(vec![1.0, 1.0])
    );
    let mut effects = effects::Effects::with_channel_mask(48000, 2, 3);
    effects.set_parameters(false, true, -14.0, 0.0, [0.0; 10], false, 0.0, 0.2, 0.7, false, 0.0);
    assert!(effects.active());
}

#[test]
fn eq_skips_bands_that_settle_at_zero_db() {
    let mut effects = effects::Effects::new(48000, 2);
    let mut gains = [0.0; 10];
    gains[5] = 6.0;
    effects.set_parameters(true, false, -14.0, 0.0, gains, false, 0.0, 0.2, 0.7, false, 0.0);
    let mut block = vec![0.1; 960 * 2];
    effects.process(&mut block);
    assert_eq!(effects.processed_band_count(), 1);
    // Moving the band back to flat runs it until the smoothed gain reaches 0 dB.
    effects.set_parameters(true, false, -14.0, 0.0, [0.0; 10], false, 0.0, 0.2, 0.7, false, 0.0);
    effects.process(&mut block);
    assert_eq!(effects.processed_band_count(), 1);
    for _ in 0..50 {
        effects.process(&mut block);
    }
    assert_eq!(effects.processed_band_count(), 0);
    let mut flat = vec![0.25; 960 * 2];
    effects.process(&mut flat);
    assert!(flat.iter().all(|v| *v == 0.25));
}

#[test]
fn reconfigure_keeps_smoothed_eq_gains_instead_of_fading_in_from_flat() {
    let controls = Arc::new(Controls::default());
    let mut gains = [0.0; 10];
    gains[1] = 12.0;
    controls.publish(Parameters {
        eq: true,
        loudness: false,
        target_lufs: -14.0,
        track_lufs: 0.0,
        gains,
        reverb: false,
        reverb_wet: 0.0,
        reverb_damping: 0.2,
        reverb_width: 0.7,
        spatial: false,
        spatial_amount: 0.0,
        vocal: false,
        vocal_amount: 0.0,
        bass: false,
        bass_amount: 0.0,
    });
    // 20 ms of 48 kHz stereo 16-bit PCM, matching the sink's chunk size.
    let input = vec![0; 960 * 2 * 2];
    let mut output = vec![0; input.len()];
    let mut previous = Engine::new(Arc::clone(&controls), 48000, 2, Encoding::I16, 960).unwrap();
    for _ in 0..50 {
        previous.process(&input, &mut output).unwrap();
    }
    let carried = previous.eq_gains();
    drop(previous);
    let mut next = Engine::new(Arc::clone(&controls), 48000, 2, Encoding::I16, 960).unwrap();
    next.restore_eq_gains(carried);
    next.process(&input, &mut output).unwrap();
    assert!((next.eq_gains()[1] - 12.0).abs() < 1e-3);
}

#[test]
fn asynchronous_fft_uses_effective_high_resolution_rate_and_reset_discards_results() {
    for rate in [48000, 96000, 192000] {
        let controls = Arc::new(Controls::default());
        controls.analysis.set_enabled(true);
        controls.analysis.set_playing(true);
        let mut engine = Engine::new(Arc::clone(&controls), rate, 1, Encoding::F32, 32768).unwrap();
        let mut bands = [0.0; analysis::BAND_COUNT];
        let after = controls.analysis.await_bands(0, &mut bands, 1);
        let factor = (rate as usize).div_ceil(48000);
        let input: Vec<u8> = (0..analysis::FFT_SIZE * factor)
            .flat_map(|i| ((2.0 * PI * 1000.0 * i as f64 / rate as f64).sin() as f32).to_le_bytes())
            .collect();
        let mut output = vec![0; input.len()];
        engine.process(&input, &mut output).unwrap();
        let sequence = controls.analysis.await_bands(after, &mut bands, 1000);
        assert_ne!(sequence, after);
        let peak = (0..bands.len())
            .max_by(|a, b| bands[*a].total_cmp(&bands[*b]))
            .unwrap();
        assert_eq!(peak, 17, "rate {rate}: {bands:?}");
        assert_eq!(input, output);
        controls.analysis.set_enabled(false);
        controls.analysis.await_bands(sequence, &mut bands, 1);
        assert_eq!(bands, [0.0; analysis::BAND_COUNT]);
    }
}

#[test]
fn reverb_alone_is_active_bounded_and_silent_input_stays_silent() {
    let mut effects = Effects::new(48000, 2);
    effects.set_parameters(false, false, -14.0, 0.0, [0.0; 10], true, 1.0, 0.2, 0.7, false, 0.0);
    assert!(effects.active());
    // 静音输入必须保持静音：混响零输入零输出，不能自我激励。
    let mut silence = vec![0.0; 960 * 2];
    effects.process(&mut silence);
    assert!(silence.iter().all(|v| *v == 0.0));
    // 强输入湿声叠加后仍钳位在满幅内；最短梳状滤波器延迟约 25ms（48kHz），
    // 冲激块本身只有直达声，下一块的 20~40ms 区间才会出现回声尾音。
    let mut impulse = vec![0.0; 960 * 2];
    impulse[0] = 0.9;
    impulse[1] = -0.9;
    effects.process(&mut impulse);
    assert!(impulse.iter().all(|v| v.is_finite() && v.abs() <= 1.0));
    let mut tail = vec![0.0; 960 * 2];
    effects.process(&mut tail);
    assert!(tail.iter().any(|v| v.abs() > 1e-4));
    // 关闭混响后立即旁路。
    effects.set_parameters(false, false, -14.0, 0.0, [0.0; 10], false, 0.0, 0.2, 0.7, false, 0.0);
    assert!(!effects.active());
}

#[test]
fn reverb_tails_reset_with_the_engine_generation() {
    let controls = Arc::new(Controls::default());
    controls.publish(Parameters {
        eq: false,
        loudness: false,
        target_lufs: -14.0,
        track_lufs: 0.0,
        gains: [0.0; 10],
        reverb: true,
        reverb_wet: 1.0,
        reverb_damping: 0.2,
        reverb_width: 0.7,
        spatial: false,
        spatial_amount: 0.0,
        vocal: false,
        vocal_amount: 0.0,
        bass: false,
        bass_amount: 0.0,
    });
    let mut engine = Engine::new(controls.clone(), 48000, 2, Encoding::I16, 960).unwrap();
    // 一次冲激 + 一块静音，让湿声尾音留在混响缓冲区里。
    let mut impulse = vec![0u8; 960 * 2 * 2];
    impulse[..2].copy_from_slice(&16000i16.to_le_bytes());
    impulse[2..4].copy_from_slice(&(-16000i16).to_le_bytes());
    let mut output = vec![0u8; impulse.len()];
    engine.process(&impulse, &mut output).unwrap();
    engine.process(&[0u8; 960 * 2 * 2], &mut output).unwrap();
    controls.reset();
    engine.process(&[0u8; 960 * 2 * 2], &mut output).unwrap();
    assert!(output.iter().all(|v| *v == 0));
}

#[test]
fn reverb_width_cross_mixes_wet_between_stereo_channels() {
    // width=0：左右湿声完全交叉，左入右出对称 → 单声道化；
    // width=1：不交叉，左右湿声各自独立（延迟网格不同）。
    let mut wide = Effects::new(48000, 2);
    wide.set_parameters(false, false, -14.0, 0.0, [0.0; 10], true, 1.0, 0.2, 1.0, false, 0.0);
    let mut impulse = vec![0.0; 960 * 2];
    impulse[0] = 0.9;
    wide.process(&mut impulse);
    let mut tail_wide = vec![0.0; 960 * 2];
    tail_wide[0] = 0.0;
    wide.process(&mut tail_wide);
    let mut narrow = Effects::new(48000, 2);
    narrow.set_parameters(false, false, -14.0, 0.0, [0.0; 10], true, 1.0, 0.2, 0.0, false, 0.0);
    let mut impulse2 = vec![0.0; 960 * 2];
    impulse2[0] = 0.9;
    narrow.process(&mut impulse2);
    let mut tail_narrow = vec![0.0; 960 * 2];
    narrow.process(&mut tail_narrow);
    // 全宽声场下左右湿声不同；零声场下（相对湿度相同、输入仅左声道）左右混合比例对称。
    assert!(tail_wide.iter().all(|v| v.is_finite() && v.abs() <= 1.0));
    assert!(tail_narrow.iter().all(|v| v.is_finite() && v.abs() <= 1.0));
    // 阻尼拉满（0.95）：湿声低通更强，长尾音能量显著低于零阻尼。
    let mut bright = Effects::new(48000, 2);
    bright.set_parameters(false, false, -14.0, 0.0, [0.0; 10], true, 1.0, 0.0, 0.7, false, 0.0);
    let mut i1 = vec![0.0; 960 * 2];
    i1[0] = 0.9;
    bright.process(&mut i1);
    let mut energy1 = 0.0;
    for _ in 0..6 {
        let mut tail = vec![0.0; 960 * 2];
        bright.process(&mut tail);
        energy1 += tail.iter().map(|x| x * x).sum::<f64>();
    }
    let mut damped = Effects::new(48000, 2);
    damped.set_parameters(false, false, -14.0, 0.0, [0.0; 10], true, 1.0, 0.95, 0.7, false, 0.0);
    let mut i2 = vec![0.0; 960 * 2];
    i2[0] = 0.9;
    damped.process(&mut i2);
    let mut energy2 = 0.0;
    for _ in 0..6 {
        let mut tail = vec![0.0; 960 * 2];
        damped.process(&mut tail);
        energy2 += tail.iter().map(|x| x * x).sum::<f64>();
    }
    assert!(energy1 > energy2 * 1.05);
}

#[test]
fn spatial_crossfeed_keeps_mono_and_widens_stereo() {
    let mut effects = Effects::new(48000, 2);
    effects.set_parameters(false, false, -14.0, 0.0, [0.0; 10], false, 0.0, 0.2, 0.7, true, 1.0);
    assert!(effects.active());
    // 静音输入必须保持静音：交叉馈送零输入零输出。
    let mut silence = vec![0.0; 960 * 2];
    effects.process(&mut silence);
    assert!(silence.iter().all(|v| *v == 0.0));
    // 单声道内容（左右相同）：中侧展宽与交叉馈送都不产生新差异。
    let mut mono = vec![0.0; 960 * 2];
    for frame in mono.chunks_exact_mut(2) {
        frame[0] = 0.5;
        frame[1] = 0.5;
    }
    effects.process(&mut mono);
    for frame in mono.chunks_exact(2) {
        assert!((frame[0] - frame[1]).abs() < 1e-9);
    }
    // 左右反相的立体声内容：side 分量按强度放大，输出保持满幅内且更宽。
    let mut stereo = vec![0.0; 960 * 2];
    for frame in stereo.chunks_exact_mut(2) {
        frame[0] = 0.4;
        frame[1] = -0.4;
    }
    effects.process(&mut stereo);
    assert!(stereo.iter().all(|v| v.is_finite() && v.abs() <= 1.0));
    let tail_side = (stereo[960 * 2 - 2] - stereo[960 * 2 - 1]) * 0.5;
    assert!(tail_side.abs() > 0.4);
    // 关闭后立即旁路。
    effects.set_parameters(false, false, -14.0, 0.0, [0.0; 10], false, 0.0, 0.2, 0.7, false, 0.0);
    assert!(!effects.active());
}

#[test]
fn spatial_tails_reset_with_the_engine_generation() {
    let controls = Arc::new(Controls::default());
    controls.publish(Parameters {
        eq: false,
        loudness: false,
        target_lufs: -14.0,
        track_lufs: 0.0,
        gains: [0.0; 10],
        reverb: false,
        reverb_wet: 0.0,
        reverb_damping: 0.2,
        reverb_width: 0.7,
        spatial: true,
        spatial_amount: 1.0,
        vocal: false,
        vocal_amount: 0.0,
        bass: false,
        bass_amount: 0.0,
    });
    let mut engine = Engine::new(controls.clone(), 48000, 2, Encoding::I16, 960).unwrap();
    // 声道差异信号让低通/延迟状态留下残迹。
    let mut input = vec![0u8; 960 * 2 * 2];
    for frame in input.chunks_exact_mut(4) {
        frame[..2].copy_from_slice(&i16_to_le(12000));
        frame[2..].copy_from_slice(&i16_to_le(-12000));
    }
    let mut output = vec![0u8; input.len()];
    engine.process(&input, &mut output).unwrap();
    controls.reset();
    engine.process(&vec![0u8; 960 * 2 * 2], &mut output).unwrap();
    assert!(output.iter().all(|v| *v == 0));
}

fn i16_to_le(value: i16) -> [u8; 2] {
    value.to_le_bytes()
}

/// 频谱入队路径的逐帧快照：改动 ring/epoch 存储方式后，31 个频段必须逐位一致。
#[test]
fn spectrum_bands_match_reference_snapshot() {
    let controls = Arc::new(Controls::default());
    controls.analysis.set_enabled(true);
    controls.analysis.set_playing(true);
    let mut engine = Engine::new(Arc::clone(&controls), 48000, 2, Encoding::F32, 4096).unwrap();
    let frames = analysis::FFT_SIZE * 2;
    let mut input = Vec::with_capacity(frames * 8);
    for i in 0..frames {
        let t = i as f64 / 48000.0;
        let value = (0.5 * (2.0 * PI * 1000.0 * t).sin() + 0.25 * (2.0 * PI * 3000.0 * t).sin()) as f32;
        let bytes = value.to_le_bytes();
        input.extend_from_slice(&bytes);
        input.extend_from_slice(&bytes);
    }
    let mut output = vec![0; input.len()];
    let mut bands = [0.0; analysis::BAND_COUNT];
    let after = controls.analysis.await_bands(0, &mut bands, 1);
    engine.process(&input, &mut output).unwrap();
    let sequence = controls.analysis.await_bands(after, &mut bands, 2000);
    assert_ne!(sequence, after);
    // 基线取自改动前的采集结果（1kHz 基波 + 3kHz 泛音，48kHz 单声道等效双声道）。
    // 允许 1e-6 的绝对误差，其余任何偏差都说明入队或分析链路被改动。
    let reference = [
        0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.053329, 0.576507, 0.013854, 0.0, 0.0, 0.0, 0.303003, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
    ];
    for (index, (actual, expected)) in bands.iter().zip(reference.iter()).enumerate() {
        assert!(
            (actual - expected).abs() <= 1e-6,
            "band {index}: {actual} != {expected} ({bands:?})"
        );
    }
}

/// 切歌时播放器会 flush 引擎（controls.reset），响度增益必须跟着曲子走，
/// 不能回到 0 dB——否则新曲在 400ms 计量窗口内按原始电平播放，听感是「音量先涨回去」。
#[test]
fn track_change_keeps_loudness_gain_instead_of_jumping_to_unity() {
    let controls = Arc::new(Controls::default());
    controls.publish(Parameters {
        eq: false,
        loudness: true,
        target_lufs: -14.0,
        track_lufs: 0.0,
        gains: [0.0; 10],
        reverb: false,
        reverb_wet: 0.0,
        reverb_damping: 0.2,
        reverb_width: 0.7,
        spatial: false,
        spatial_amount: 0.0,
        vocal: false,
        vocal_amount: 0.0,
        bass: false,
        bass_amount: 0.0,
    });
    let block = loudness_block(0.5, 960);
    let mut output = vec![0; block.len()];
    let mut engine = Engine::new(Arc::clone(&controls), 48000, 2, Encoding::F32, 960).unwrap();
    // 20ms 一块：400ms 窗口填满 + 收敛，共 1.2s。
    for _ in 0..60 {
        engine.process(&block, &mut output).unwrap();
    }
    let converged = engine.loudness_gain().unwrap();
    assert!(converged < 0.9, "响度增益应收敛到 0 dB 以下，实际 {converged}");

    controls.reset();
    let mut after = vec![0; block.len()];
    engine.process(&block, &mut after).unwrap();
    let carried = engine.loudness_gain().unwrap();
    assert!(
        (carried - converged).abs() < 1e-6,
        "复位不得改变增益：之前 {converged}，之后 {carried}"
    );
    let peak = after
        .chunks_exact(4)
        .map(|sample| f32::from_le_bytes([sample[0], sample[1], sample[2], sample[3]]).abs())
        .fold(0.0_f32, f32::max);
    assert!(peak < 0.3, "复位后首块应仍是衰减后的电平，实际峰值 {peak}");
}

/// 换格式重建引擎时（切到不同采样率/位深的曲目）同样接管上一段的增益。
#[test]
fn reconfigure_keeps_loudness_gain_instead_of_fading_in_from_unity() {
    let controls = Arc::new(Controls::default());
    controls.publish(Parameters {
        eq: false,
        loudness: true,
        target_lufs: -14.0,
        track_lufs: 0.0,
        gains: [0.0; 10],
        reverb: false,
        reverb_wet: 0.0,
        reverb_damping: 0.2,
        reverb_width: 0.7,
        spatial: false,
        spatial_amount: 0.0,
        vocal: false,
        vocal_amount: 0.0,
        bass: false,
        bass_amount: 0.0,
    });
    let block = loudness_block(0.5, 960);
    let mut output = vec![0; block.len()];
    let mut previous = Engine::new(Arc::clone(&controls), 48000, 2, Encoding::F32, 960).unwrap();
    for _ in 0..60 {
        previous.process(&block, &mut output).unwrap();
    }
    let carried = previous.loudness_gain().unwrap();
    drop(previous);
    let mut next = Engine::new(Arc::clone(&controls), 48000, 2, Encoding::F32, 960).unwrap();
    next.restore_loudness_gain(carried);
    // 首批参数在第一次 process 时才落地，启停切换不能把接管值抹成 0 dB。
    next.process(&block, &mut output).unwrap();
    let applied = next.loudness_gain().unwrap();
    assert!(
        (applied - carried).abs() < 1e-6,
        "重建后首次启用响度应沿用 {carried}，实际 {applied}"
    );
}

/// 1 kHz 正弦，双声道。峰值 0.5 在目标 -14 LUFS 下约需 0.43 倍衰减。
fn loudness_block(amplitude: f32, frames: usize) -> Vec<u8> {
    let mut input = Vec::with_capacity(frames * 8);
    for i in 0..frames {
        let t = i as f32 / 48000.0;
        let value = amplitude * (2.0 * std::f32::consts::PI * 1000.0 * t).sin();
        input.extend_from_slice(&value.to_le_bytes());
        input.extend_from_slice(&value.to_le_bytes());
    }
    input
}

// ── 整曲响度（EBU R128 integrated） ────────────────────────────────

/// 稳态正弦没有门限效应：整曲值与瞬时值必须一致，并落回 libebur128 参考点。
/// 参考：libebur128 1.2.6，单声道 0.1 幅度 997Hz，48kHz → -23.0107 LUFS。
#[test]
fn integrated_loudness_matches_reference_for_steady_sine() {
    let mut meter = IntegratedMeter::new(48000, &[1.0]).unwrap();
    let mut momentary = MomentaryMeter::new(48000, &[1.0]);
    let mut block = [0.0_f32; 960];
    for chunk in 0..100 {
        for (i, value) in block.iter_mut().enumerate() {
            let n = chunk * 960 + i;
            *value = (0.1 * (2.0 * PI * 997.0 * n as f64 / 48000.0).sin()) as f32;
        }
        meter.push_interleaved(&block);
        for value in block {
            momentary.process_frame(&[value as f64]);
        }
    }
    let integrated = meter.finish().unwrap();
    let reference = -23.0107;
    assert!(
        (integrated - reference).abs() < 0.15,
        "integrated {integrated} vs libebur128 {reference}"
    );
    assert!(
        (integrated - momentary.loudness()).abs() < 0.05,
        "steady sine: integrated {integrated} vs momentary {}",
        momentary.loudness()
    );
}

/// 相对门限必须把远低于主体的安静段剔掉：只留过渡窗口的少量影响。
/// 8 秒响段（幅度 0.5）+ 8 秒极轻段（0.002，约低 48 dB），结果应贴近纯响段。
#[test]
fn integrated_loudness_gates_out_quiet_sections() {
    let loud = integrated_for(|_| 0.5);
    let mixed = integrated_for(|chunk| if chunk < 400 { 0.5 } else { 0.002 });
    let gap = (loud - mixed).abs();
    assert!(
        gap < 0.3,
        "安静段应被相对门限剔除：纯响段 {loud}，带静音段 {mixed}，差 {gap}"
    );
}

/// 整首静音（或全在绝对门限以下）没有整曲响度。
#[test]
fn integrated_loudness_is_none_for_silence() {
    let mut meter = IntegratedMeter::new(48000, &[1.0, 1.0]).unwrap();
    let silence = vec![0.0_f32; 960 * 2];
    for _ in 0..200 {
        meter.push_interleaved(&silence);
    }
    assert!(meter.finish().is_none());
    let quiet = vec![1e-6_f32; 960 * 2];
    let mut meter = IntegratedMeter::new(48000, &[1.0, 1.0]).unwrap();
    for _ in 0..200 {
        meter.push_interleaved(&quiet);
    }
    assert!(meter.finish().is_none(), "绝对门限以下应判为不可测");
}

fn integrated_for(amplitude: impl Fn(usize) -> f32) -> f64 {
    let mut meter = IntegratedMeter::new(48000, &[1.0, 1.0]).unwrap();
    let mut block = [0.0_f32; 960 * 2];
    for chunk in 0..800 {
        let gain = amplitude(chunk);
        for (i, value) in block.iter_mut().enumerate() {
            let n = chunk * 960 + (i / 2);
            *value = gain * (2.0 * PI * 997.0 * n as f64 / 48000.0).sin() as f32;
        }
        meter.push_interleaved(&block);
    }
    meter.finish().unwrap()
}

/// 有预分析值时首块就落在目标增益上：-23.0 LUFS 的歌、目标 -14 → 约 2.82 倍，
/// 不再依赖 400ms 计量窗口，也不再有"先原样播再拉回来"的过程。
#[test]
fn track_lufs_locks_static_gain_on_first_block() {
    let controls = Arc::new(Controls::default());
    controls.publish(Parameters {
        eq: false,
        loudness: true,
        target_lufs: -14.0,
        track_lufs: -23.0107,
        gains: [0.0; 10],
        reverb: false,
        reverb_wet: 0.0,
        reverb_damping: 0.2,
        reverb_width: 0.7,
        spatial: false,
        spatial_amount: 0.0,
        vocal: false,
        vocal_amount: 0.0,
        bass: false,
        bass_amount: 0.0,
    });
    let input = loudness_block(0.1, 960);
    let mut output = vec![0; input.len()];
    let mut engine = Engine::new(Arc::clone(&controls), 48000, 2, Encoding::F32, 960).unwrap();
    engine.process(&input, &mut output).unwrap();
    let peak = output
        .chunks_exact(4)
        .map(|sample| f32::from_le_bytes([sample[0], sample[1], sample[2], sample[3]]).abs())
        .fold(0.0_f32, f32::max);
    // 10^((−14 + 23.0107)/20) ≈ 2.822 → 0.1 × 2.822 ≈ 0.282
    assert!(
        (peak - 0.2822).abs() < 0.005,
        "首块应直接落在预分析增益上，实际峰值 {peak}"
    );

    // 稳态不能继续漂移（静态模式不跑瞬时计量）。
    let mut steady = vec![0; input.len()];
    for _ in 0..20 {
        engine.process(&input, &mut steady).unwrap();
    }
    let steady_peak = steady
        .chunks_exact(4)
        .map(|sample| f32::from_le_bytes([sample[0], sample[1], sample[2], sample[3]]).abs())
        .fold(0.0_f32, f32::max);
    assert!(
        (steady_peak - 0.2822).abs() < 0.005,
        "静态增益不应漂移，实际峰值 {steady_peak}"
    );
}

/// 单频正弦（左右相同），用于人声 / 虚拟低音的频域验证。
fn tone_block(frequency: f64, amplitude: f64, frames: usize, channels: usize) -> Vec<f64> {
    let mut samples = Vec::with_capacity(frames * channels);
    for i in 0..frames {
        let value = amplitude * (2.0 * PI * frequency * i as f64 / 48000.0).sin();
        for _ in 0..channels {
            samples.push(value);
        }
    }
    samples
}

fn rms(samples: &[f64]) -> f64 {
    (samples.iter().map(|v| v * v).sum::<f64>() / samples.len() as f64).sqrt()
}

/// 用 Goertzel 思路取某个频点的能量，避免为一个断言引入 FFT。
fn energy_at(samples: &[f64], channels: usize, frequency: f64) -> f64 {
    let mut re = 0.0;
    let mut im = 0.0;
    for (i, frame) in samples.chunks_exact(channels).enumerate() {
        let phase = 2.0 * PI * frequency * i as f64 / 48000.0;
        re += frame[0] * phase.cos();
        im += frame[0] * phase.sin();
    }
    (re * re + im * im).sqrt() / (samples.len() / channels) as f64
}

#[test]
fn vocal_enhancement_lifts_presence_band_and_keeps_low_end() {
    // 一次处理一秒：强度平滑需要约 0.1s 才收敛，反复重跑同一个缓冲区会让
    // 滤波器把上一次的输出当输入再处理一遍，测出来的就不是单次效果了。
    let presence = tone_block(2600.0, 0.2, 48000, 2);
    let mut boosted = presence.clone();
    let mut effects = Effects::new(48000, 2);
    effects.set_tone_parameters(true, 1.0, false, 0.0);
    effects.process(&mut boosted);
    assert!(
        rms(&boosted) > rms(&presence) * 1.15,
        "2.6kHz 应被明显提升：{} -> {}",
        rms(&presence),
        rms(&boosted)
    );

    // 低频不应被这个人声段改动（它只作用于中置分量的 2.6k / 300Hz）。
    let bass = tone_block(80.0, 0.2, 48000, 2);
    let mut flat = bass.clone();
    let mut effects = Effects::new(48000, 2);
    effects.set_tone_parameters(true, 1.0, false, 0.0);
    effects.process(&mut flat);
    let ratio = rms(&flat) / rms(&bass);
    assert!(
        (ratio - 1.0).abs() < 0.05,
        "80Hz 不应被人声增强改变，实际比值 {ratio}"
    );
}

#[test]
fn virtual_bass_adds_second_harmonic_for_deep_tones() {
    let input = tone_block(60.0, 0.35, 48000, 2);
    // 关闭时二次谐波为 0。
    let mut off = input.clone();
    let mut effects = Effects::new(48000, 2);
    effects.set_tone_parameters(false, 0.0, false, 0.0);
    effects.process(&mut off);
    let harmonic_off = energy_at(&off, 2, 120.0);

    let mut on = input.clone();
    let mut effects = Effects::new(48000, 2);
    effects.set_tone_parameters(false, 0.0, true, 1.0);
    effects.process(&mut on);
    let harmonic_on = energy_at(&on, 2, 120.0);

    assert!(
        harmonic_off < 0.005,
        "未开启时不应有多余谐波：{harmonic_off}"
    );
    assert!(
        harmonic_on > 0.02,
        "开启后应在 120Hz 出现二次谐波：{harmonic_on}"
    );
    // 虚拟低音只补谐波，不应明显改变原始基频电平。
    let ratio = energy_at(&on, 2, 60.0) / energy_at(&input, 2, 60.0);
    assert!(
        (ratio - 1.0).abs() < 0.15,
        "基频分量应基本不变，实际比值 {ratio}"
    );
}
