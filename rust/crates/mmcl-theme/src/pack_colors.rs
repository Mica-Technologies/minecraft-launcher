// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Pack colours (Java `PackColorScheme`): the accent scheme a pack's detail window takes from
//! its logo when Settings > Appearance > "Colour from modpack art" (`packColors`) is on.
//!
//! The logo's dominant vivid hue (Oklab, chroma-weighted, 24 hue buckets) seeds a set of
//! accent roles built against the surface they sit on: dark or light comes from that surface's
//! own lightness, and every text role is searched until it reads at 4.5:1. Grey, black or white
//! logos have no seed and keep the theme's colours.

use crate::{Rgba, Tokens};

/// Hue buckets for finding the dominant vivid colour.
const BUCKETS: usize = 24;
/// Chroma below this counts as grey and is ignored.
const MIN_CHROMA: f64 = 0.045;

/// The seed colour of a set of pixels (`0xAARRGGBB`): the average of their most prominent vivid
/// hue, as RGB, or `None` when there is none (a grey, black or white logo). Transparent pixels
/// are skipped.
pub fn seed_from_argb(argb: &[u32]) -> Option<u32> {
    let mut weight = [0.0f64; BUCKETS];
    let mut sum = [[0.0f64; 3]; BUCKETS];
    for &px in argb {
        if (px >> 24) < 128 {
            continue;
        }
        let lab = oklab(px & 0xFF_FFFF);
        let chroma = lab[1].hypot(lab[2]);
        if chroma < MIN_CHROMA || lab[0] < 0.2 || lab[0] > 0.97 {
            continue;
        }
        let hue = lab[2].atan2(lab[1]);
        let bucket = (((hue + std::f64::consts::PI) / (2.0 * std::f64::consts::PI) * BUCKETS as f64)
            .floor() as usize)
            % BUCKETS;
        // Vivid pixels count for more than dull ones.
        weight[bucket] += chroma;
        sum[bucket][0] += lab[0] * chroma;
        sum[bucket][1] += lab[1] * chroma;
        sum[bucket][2] += lab[2] * chroma;
    }
    let mut best: Option<usize> = None;
    for i in 0..BUCKETS {
        if weight[i] > 0.0 && best.is_none_or(|b| weight[i] > weight[b]) {
            best = Some(i);
        }
    }
    let b = best?;
    let w = weight[b];
    Some(srgb(sum[b][0] / w, sum[b][1] / w, sum[b][2] / w))
}

/// The seed of an RGBA8 image (`width` x `height`, rows top to bottom), sampled on a grid of
/// at most about 48 x 48 points as Java samples the logo.
pub fn seed_from_rgba8(rgba: &[u8], width: usize, height: usize) -> Option<u32> {
    if width == 0 || height == 0 || rgba.len() < width * height * 4 {
        return None;
    }
    let step_x = (width / 48).max(1);
    let step_y = (height / 48).max(1);
    let mut pixels = Vec::new();
    for y in (0..height).step_by(step_y) {
        for x in (0..width).step_by(step_x) {
            let i = (y * width + x) * 4;
            let [r, g, b, a] = [rgba[i], rgba[i + 1], rgba[i + 2], rgba[i + 3]];
            pixels.push(u32::from_be_bytes([a, r, g, b]));
        }
    }
    seed_from_argb(&pixels)
}

/// The accent roles of a pack scheme, as RGB (the `-md-*` roles the components use, plus the
/// older `-color-primary*` names; the translucent ones carry their alpha).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PackRoles {
    pub primary: Rgba,
    pub on_primary: Rgba,
    pub primary_container: Rgba,
    pub on_primary_container: Rgba,
    pub active_indicator: Rgba,
    pub on_active_indicator: Rgba,
    pub text_primary: Rgba,
    pub state_hover_primary: Rgba,
    pub state_pressed_primary: Rgba,
    pub state_hover_on_primary: Rgba,
    pub state_pressed_on_primary: Rgba,
    pub primary_hover: Rgba,
    pub primary_pressed: Rgba,
    pub primary_soft: Rgba,
    pub primary_soft_hov: Rgba,
}

/// `alpha` (0..1) as Java's `rgba(r, g, b, 0.08)` rounds it: two decimals, then to a byte.
fn with_alpha(rgb: u32, alpha: f64) -> Rgba {
    let two_decimals = (alpha * 100.0).round() / 100.0;
    Rgba::opaque(rgb).with_alpha((two_decimals * 255.0).round() as u8)
}

/// The accent roles for `seed` (RGB) on `surface` (RGB); `dark` is whether the theme is dark
/// (use [`is_dark`] of the surface).
pub fn roles(seed: u32, dark: bool, surface: u32) -> PackRoles {
    let lab = oklab(seed);
    let hue = lab[2].atan2(lab[1]);
    let chroma = lab[1].hypot(lab[2]).clamp(0.08, 0.17);
    let pick = |d: f64, l: f64| if dark { d } else { l };

    let primary = tone(pick(0.78, 0.50), chroma, hue);
    let on_primary = readable(pick(0.22, 1.0), chroma * 0.3, hue, primary, !dark);
    let container = tone(pick(0.34, 0.91), chroma * pick(0.7, 0.35), hue);
    let on_container = readable(pick(0.93, 0.25), chroma * 0.5, hue, container, dark);
    let indicator = tone(pick(0.35, 0.90), chroma.min(0.06), hue);
    let on_indicator = readable(pick(0.93, 0.22), 0.03, hue, indicator, dark);
    let text_primary = readable(pick(0.78, 0.48), chroma, hue, surface, dark);
    PackRoles {
        primary: Rgba::opaque(primary),
        on_primary: Rgba::opaque(on_primary),
        primary_container: Rgba::opaque(container),
        on_primary_container: Rgba::opaque(on_container),
        active_indicator: Rgba::opaque(indicator),
        on_active_indicator: Rgba::opaque(on_indicator),
        text_primary: Rgba::opaque(text_primary),
        state_hover_primary: with_alpha(primary, 0.08),
        state_pressed_primary: with_alpha(primary, 0.10),
        state_hover_on_primary: with_alpha(on_primary, 0.08),
        state_pressed_on_primary: with_alpha(on_primary, 0.10),
        primary_hover: Rgba::opaque(tone(pick(0.83, 0.45), chroma, hue)),
        primary_pressed: Rgba::opaque(tone(pick(0.87, 0.40), chroma, hue)),
        primary_soft: with_alpha(primary, 0.18),
        primary_soft_hov: with_alpha(primary, 0.28),
    }
}

/// `base` with the pack's roles in place of the theme's accents (Java sets the same lookups as
/// inline overrides on the detail window's card).
pub fn apply(base: &Tokens, r: &PackRoles) -> Tokens {
    Tokens {
        md_primary: r.primary,
        md_on_primary: r.on_primary,
        md_primary_container: r.primary_container,
        md_on_primary_container: r.on_primary_container,
        md_active_indicator: r.active_indicator,
        md_on_active_indicator: r.on_active_indicator,
        md_text_primary: r.text_primary,
        md_state_hover_primary: r.state_hover_primary,
        md_state_pressed_primary: r.state_pressed_primary,
        md_state_hover_on_primary: r.state_hover_on_primary,
        md_state_pressed_on_primary: r.state_pressed_on_primary,
        color_primary: r.primary,
        color_primary_hover: r.primary_hover,
        color_primary_pressed: r.primary_pressed,
        color_primary_soft: r.primary_soft,
        color_primary_soft_hov: r.primary_soft_hov,
        color_text_on_primary: r.on_primary,
        ..*base
    }
}

/// Whether a surface (RGB) is dark, so the accents built for it should be light: its Oklab
/// lightness is below the middle.
pub fn is_dark(surface: u32) -> bool {
    oklab(surface)[0] < 0.6
}

/// The colour at Oklab lightness `l`, chroma `c` and hue `h`, with the chroma lowered until it
/// fits in sRGB so it keeps its hue.
fn tone(l: f64, c: f64, h: f64) -> u32 {
    let mut cc = c;
    while cc >= 0.0 {
        let (a, b) = (cc * h.cos(), cc * h.sin());
        if in_gamut(l, a, b) {
            return srgb(l, a, b);
        }
        cc -= 0.005;
    }
    srgb(l, 0.0, 0.0)
}

/// A colour of hue `h` that reads (4.5:1) against `against`, searched from lightness `l`
/// towards lighter or darker; the other way when that finds none; white or black last.
fn readable(l: f64, c: f64, h: f64, against: u32, lighter: bool) -> u32 {
    if let Some(found) = search(l, c, h, against, lighter) {
        return found;
    }
    if let Some(found) = search(l, c, h, against, !lighter) {
        return found;
    }
    if contrast(0xFF_FFFF, against) >= contrast(0x00_0000, against) {
        0xFF_FFFF
    } else {
        0x00_0000
    }
}

fn search(l: f64, c: f64, h: f64, against: u32, lighter: bool) -> Option<u32> {
    let step = if lighter { 0.01 } else { -0.01 };
    let mut ll = l;
    while (0.0..=1.0).contains(&ll) {
        let candidate = tone(ll, c, h);
        if contrast(candidate, against) >= 4.5 {
            return Some(candidate);
        }
        ll += step;
    }
    None
}

/// Oklab `[L, a, b]` of an RGB colour.
pub fn oklab(rgb: u32) -> [f64; 3] {
    let r = lin((rgb >> 16) & 0xFF);
    let g = lin((rgb >> 8) & 0xFF);
    let b = lin(rgb & 0xFF);
    let l = (0.412_221_470_8 * r + 0.536_332_536_3 * g + 0.051_445_992_9 * b).cbrt();
    let m = (0.211_903_498_2 * r + 0.680_699_545_1 * g + 0.107_396_956_6 * b).cbrt();
    let s = (0.088_302_461_9 * r + 0.281_718_837_6 * g + 0.629_978_700_5 * b).cbrt();
    [
        0.210_454_255_3 * l + 0.793_617_785_0 * m - 0.004_072_046_8 * s,
        1.977_998_495_1 * l - 2.428_592_205_0 * m + 0.450_593_709_9 * s,
        0.025_904_037_1 * l + 0.782_771_766_2 * m - 0.808_675_766_0 * s,
    ]
}

fn linear_rgb(big_l: f64, a: f64, b: f64) -> [f64; 3] {
    let l = (big_l + 0.396_337_777_4 * a + 0.215_803_757_3 * b).powi(3);
    let m = (big_l - 0.105_561_345_8 * a - 0.063_854_172_8 * b).powi(3);
    let s = (big_l - 0.089_484_177_5 * a - 1.291_485_548_0 * b).powi(3);
    [
        4.076_741_662_1 * l - 3.307_711_591_3 * m + 0.230_969_929_2 * s,
        -1.268_438_004_6 * l + 2.609_757_401_1 * m - 0.341_319_396_5 * s,
        -0.004_196_086_3 * l - 0.703_418_614_7 * m + 1.707_614_701_0 * s,
    ]
}

fn in_gamut(l: f64, a: f64, b: f64) -> bool {
    linear_rgb(l, a, b)
        .iter()
        .all(|v| (-0.0005..=1.0005).contains(v))
}

/// The RGB colour of an Oklab value, clamped into sRGB.
pub fn srgb(l: f64, a: f64, b: f64) -> u32 {
    linear_rgb(l, a, b).iter().fold(0u32, |out, v| {
        (out << 8) | (gamma(*v).clamp(0.0, 1.0) * 255.0).round() as u32
    })
}

fn lin(c: u32) -> f64 {
    let s = c as f64 / 255.0;
    if s <= 0.04045 {
        s / 12.92
    } else {
        ((s + 0.055) / 1.055).powf(2.4)
    }
}

fn gamma(v: f64) -> f64 {
    if v <= 0.003_130_8 {
        12.92 * v
    } else {
        1.055 * v.powf(1.0 / 2.4) - 0.055
    }
}

fn contrast(x: u32, y: u32) -> f64 {
    let (a, b) = (luminance(x), luminance(y));
    (a.max(b) + 0.05) / (a.min(b) + 0.05)
}

fn luminance(rgb: u32) -> f64 {
    0.2126 * lin((rgb >> 16) & 0xFF) + 0.7152 * lin((rgb >> 8) & 0xFF) + 0.0722 * lin(rgb & 0xFF)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hue_deg(rgb: u32) -> f64 {
        let lab = oklab(rgb);
        lab[2].atan2(lab[1]).to_degrees()
    }

    fn assert_reads(fg: Rgba, bg: u32, what: &str) {
        let ratio = contrast(fg.rgb(), bg);
        assert!(ratio >= 4.5, "{what}: {fg:?} on {bg:06X} = {ratio:.2}");
    }

    #[test]
    fn seed_follows_the_dominant_vivid_hue() {
        let pixels: Vec<u32> = (0..400)
            .map(|i| {
                if i % 5 == 0 {
                    0xFF80_8080
                } else if i % 7 == 0 {
                    0x0000_0000
                } else {
                    0xFFE8_7A1E
                }
            })
            .collect();
        let seed = seed_from_argb(&pixels).expect("a seed");
        assert!((hue_deg(seed) - hue_deg(0xE8_7A1E)).abs() <= 3.0);
    }

    #[test]
    fn a_grey_logo_has_no_seed() {
        assert_eq!(
            seed_from_argb(&[0xFF80_8080, 0xFF20_2020, 0xFFF0_F0F0, 0xFF99_9999]),
            None
        );
        assert_eq!(seed_from_rgba8(&[], 0, 0), None);
    }

    #[test]
    fn an_rgba_image_is_sampled_like_java() {
        // 100 x 100: orange with a grey band; transparent corners are skipped.
        let (w, h) = (100usize, 100usize);
        let mut px = vec![0u8; w * h * 4];
        for y in 0..h {
            for x in 0..w {
                let i = (y * w + x) * 4;
                let c: [u8; 4] = if y < 20 {
                    [0x80, 0x80, 0x80, 0xFF]
                } else {
                    [0xE8, 0x7A, 0x1E, 0xFF]
                };
                px[i..i + 4].copy_from_slice(&c);
            }
        }
        let seed = seed_from_rgba8(&px, w, h).expect("a seed");
        assert!((hue_deg(seed) - hue_deg(0xE8_7A1E)).abs() <= 3.0);
    }

    #[test]
    fn every_scheme_reads_in_both_themes() {
        for seed in [
            0xE8_7A1E, 0x1E_88E5, 0x43_A047, 0x8E_24AA, 0xE5_3935, 0xFD_D835, 0x00_ACC1, 0x6D_4C41,
            0xF0_6292,
        ] {
            for dark in [true, false] {
                let surface = if dark { 0x22_2732 } else { 0xED_EEF2 };
                let r = roles(seed, dark, surface);
                let w = format!("seed {seed:06X} {}", if dark { "dark" } else { "light" });
                assert_reads(r.on_primary, r.primary.rgb(), &format!("{w} on-primary"));
                assert_reads(
                    r.on_primary_container,
                    r.primary_container.rgb(),
                    &format!("{w} container"),
                );
                assert_reads(
                    r.on_active_indicator,
                    r.active_indicator.rgb(),
                    &format!("{w} indicator"),
                );
                assert_reads(r.text_primary, surface, &format!("{w} text-primary"));
            }
        }
    }

    #[test]
    fn darkness_comes_from_the_surface() {
        assert!(is_dark(0x1A_2231), "Blue+gray card");
        assert!(is_dark(0x22_2732), "Dark card");
        assert!(!is_dark(0xED_EEF2), "Light card");
        assert!(!is_dark(0xFF_FFFF));
    }

    #[test]
    fn a_mismatched_surface_still_gets_readable_hued_text() {
        let surface = 0x1A_2231;
        let r = roles(0x1D_87E6, false, surface);
        assert_reads(r.text_primary, surface, "mismatched text-primary");
        assert_ne!(r.text_primary.rgb(), 0, "not black");
    }

    #[test]
    fn oklab_round_trips() {
        for rgb in [0x00_0000, 0xFF_FFFF, 0x6F_CF3D, 0x06_68E1, 0xD2_57DB] {
            let lab = oklab(rgb);
            let back = srgb(lab[0], lab[1], lab[2]);
            for shift in [0, 8, 16] {
                let (x, y) = ((rgb >> shift) & 0xFF, (back >> shift) & 0xFF);
                assert!(x.abs_diff(y) <= 1, "{rgb:06X} -> {back:06X}");
            }
        }
    }

    #[test]
    fn applying_replaces_only_the_accents() {
        let base = crate::tokens(crate::TokenSheet::Dark);
        let r = roles(0x1E_88E5, true, base.md_surface.rgb());
        let t = apply(base, &r);
        assert_eq!(t.md_primary, r.primary);
        assert_eq!(t.color_primary, r.primary);
        assert_eq!(t.color_text_on_primary, r.on_primary);
        assert_eq!(t.md_state_hover_primary.a(), 20, "8 % alpha");
        assert_eq!(t.md_surface, base.md_surface);
        assert_eq!(t.color_bg, base.color_bg);
    }
}
