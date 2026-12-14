// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The library artwork for a Steam entry (Java `SteamArtwork`), composed from a modpack's logo
//! and background and written to `userdata/<account>/config/grid` under the entry's grid ID:
//! `<id>p.png` (portrait capsule, 600x900), `<id>.png` (wide capsule, 920x430), `<id>_hero.png`
//! (banner, 1920x620), `<id>_logo.png` with its `<id>.json` placement, and `<id>_icon.png`
//! (256x256, which the entry's `icon` field points at).
//!
//! Without a background the art uses a plain dark panel; without a logo no logo file is written,
//! so Steam shows the entry's title as text.

use std::path::{Path, PathBuf};

use image::imageops::{self, FilterType};
use image::{ImageFormat, Rgba, RgbaImage};

/// Steam's default logo placement; current clients may not show a logo without it.
pub const LOGO_POSITION_JSON: &str = "{\"nVersion\":1,\"logoPosition\":{\"pinnedPosition\":\"BottomLeft\",\"nWidthPct\":50,\"nHeightPct\":50,\"nVersion\":1}}";

const PANEL_TOP: [u8; 3] = [0x24, 0x3B, 0x2A];
const PANEL_BOTTOM: [u8; 3] = [0x10, 0x14, 0x12];

/// Writes every artwork file for an entry and returns the icon file, for the entry's `icon`
/// field. `grid_folder` is created when missing.
pub fn write(
    grid_folder: &Path,
    grid_id: u32,
    logo: Option<&RgbaImage>,
    background: Option<&RgbaImage>,
) -> Result<PathBuf, crate::SteamError> {
    std::fs::create_dir_all(grid_folder)?;
    let id = grid_id.to_string();
    let file = |suffix: &str| grid_folder.join(format!("{id}{suffix}"));
    write_png(&capsule(logo, background, 600, 900, 0.8), &file("p.png"))?;
    write_png(&capsule(logo, background, 920, 430, 0.55), &file(".png"))?;
    write_png(
        &capsule(None, background, 1920, 620, 0.0),
        &file("_hero.png"),
    )?;
    if let Some(logo) = logo {
        write_png(&fit(logo, 960, 540), &file("_logo.png"))?;
        std::fs::write(file(".json"), LOGO_POSITION_JSON)?;
    }
    let icon = file("_icon.png");
    write_png(&square(logo.or(background), 256), &icon)?;
    Ok(icon)
}

/// The artwork files an entry may have, for removing them with the entry.
pub fn files(grid_folder: &Path, grid_id: u32) -> Vec<PathBuf> {
    [
        "p.png",
        ".png",
        "_hero.png",
        "_logo.png",
        ".json",
        "_icon.png",
    ]
    .iter()
    .map(|suffix| grid_folder.join(format!("{grid_id}{suffix}")))
    .collect()
}

/// Reads an image file; `None` when it is missing, not an image the decoder knows, or declares
/// a picture larger than the launcher reads.
pub fn read(file: Option<&Path>) -> Option<RgbaImage> {
    mmcl_archive::image::open_bounded(file?).map(|i| i.to_rgba8())
}

/// Decodes an image from memory (the launcher's bundled icon and background).
pub fn decode(bytes: &[u8]) -> Option<RgbaImage> {
    image::load_from_memory(bytes).ok().map(|i| i.to_rgba8())
}

/// A capsule: the background cropped to fill, darkened at the bottom for contrast, with the
/// logo centred at the given share of the width; a plain panel without a background.
pub fn capsule(
    logo: Option<&RgbaImage>,
    background: Option<&RgbaImage>,
    width: u32,
    height: u32,
    logo_width_share: f64,
) -> RgbaImage {
    let mut out = RgbaImage::new(width, height);
    match background {
        Some(bg) if bg.width() > 0 && bg.height() > 0 => {
            let scale = f64::max(
                width as f64 / bg.width() as f64,
                height as f64 / bg.height() as f64,
            );
            let w = ((bg.width() as f64 * scale).ceil() as u32).max(1);
            let h = ((bg.height() as f64 * scale).ceil() as u32).max(1);
            let scaled = imageops::resize(bg, w, h, FilterType::CatmullRom);
            let x = (width as i64 - w as i64) / 2;
            let y = (height as i64 - h as i64) / 2;
            imageops::overlay(&mut out, &scaled, x, y);
            // Transparent at 40 % of the height to black at alpha 140 at the bottom.
            let start = height as f64 * 0.4;
            for (_, py, px) in out.enumerate_pixels_mut() {
                let t = ((py as f64 - start) / (height as f64 - start)).clamp(0.0, 1.0);
                let a = 140.0 / 255.0 * t;
                for ch in &mut px.0[..3] {
                    *ch = (*ch as f64 * (1.0 - a)).round() as u8;
                }
                px.0[3] = (px.0[3] as f64 + (255.0 - px.0[3] as f64) * a).round() as u8;
            }
        }
        _ => {
            for (_, py, px) in out.enumerate_pixels_mut() {
                let t = if height > 1 {
                    py as f64 / (height - 1) as f64
                } else {
                    0.0
                };
                let mix = |i: usize| {
                    (PANEL_TOP[i] as f64 + (PANEL_BOTTOM[i] as f64 - PANEL_TOP[i] as f64) * t)
                        .round() as u8
                };
                *px = Rgba([mix(0), mix(1), mix(2), 255]);
            }
        }
    }
    if let Some(logo) = logo
        && logo_width_share > 0.0
    {
        let fitted = fit(
            logo,
            (width as f64 * logo_width_share) as u32,
            (height as f64 * 0.6) as u32,
        );
        let x = (width as i64 - fitted.width() as i64) / 2;
        let y = (height as i64 - fitted.height() as i64) / 2;
        imageops::overlay(&mut out, &fitted, x, y);
    }
    out
}

/// The image scaled to fit inside the box, keeping its shape and transparency.
pub fn fit(image: &RgbaImage, max_width: u32, max_height: u32) -> RgbaImage {
    if image.width() == 0 || image.height() == 0 {
        return RgbaImage::new(1, 1);
    }
    let scale = f64::min(
        max_width as f64 / image.width() as f64,
        max_height as f64 / image.height() as f64,
    );
    let w = ((image.width() as f64 * scale).round() as u32).max(1);
    let h = ((image.height() as f64 * scale).round() as u32).max(1);
    imageops::resize(image, w, h, FilterType::CatmullRom)
}

/// The image fitted and centred in a transparent square; a plain panel when there is none.
pub fn square(image: Option<&RgbaImage>, size: u32) -> RgbaImage {
    let Some(image) = image else {
        return capsule(None, None, size, size, 0.0);
    };
    let mut out = RgbaImage::new(size, size);
    let fitted = fit(image, size, size);
    let x = (size as i64 - fitted.width() as i64) / 2;
    let y = (size as i64 - fitted.height() as i64) / 2;
    imageops::overlay(&mut out, &fitted, x, y);
    out
}

/// Writes a PNG through a temporary file, so Steam never sees half a file.
fn write_png(image: &RgbaImage, file: &Path) -> Result<(), crate::SteamError> {
    let mut name = file.file_name().unwrap_or_default().to_os_string();
    name.push(".tmp");
    let temp = file.with_file_name(name);
    image.save_with_format(&temp, ImageFormat::Png)?;
    std::fs::rename(&temp, file)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn blank(w: u32, h: u32) -> RgbaImage {
        RgbaImage::new(w, h)
    }

    #[test]
    fn without_a_logo_no_logo_file_is_written() {
        let dir = tempfile::tempdir().unwrap();
        let grid = dir.path();
        let icon = write(grid, 42, None, None).unwrap();
        assert!(!grid.join("42_logo.png").exists());
        assert!(!grid.join("42.json").exists());
        assert_eq!(image::open(&icon).unwrap().width(), 256);
        assert_eq!(image::open(grid.join("42.png")).unwrap().width(), 920);
    }

    #[test]
    fn fitting_keeps_the_shape() {
        let fitted = fit(&blank(400, 100), 960, 540);
        assert_eq!((fitted.width(), fitted.height()), (960, 240));
    }

    #[test]
    fn capsules_have_steams_sizes() {
        let c = capsule(
            Some(&blank(400, 200)),
            Some(&blank(1280, 720)),
            600,
            900,
            0.8,
        );
        assert_eq!((c.width(), c.height()), (600, 900));
        let s = square(Some(&blank(400, 200)), 256);
        assert_eq!((s.width(), s.height()), (256, 256));
    }
}
