// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Right-to-left layout for right-to-left languages (Arabic).
//!
//! GPUI's layout engine (taffy) can mirror flex rows itself, but GPUI never passes a layout
//! direction to it: every node lays out left to right. Mirroring is therefore done here, by
//! the launcher, one container at a time:
//!
//! - [`Direction::dir_row`] turns a row into a reversed row while the language is right to left,
//!   so the first child sits on the right and `justify_start` packs to the right edge. A column
//!   is left alone.
//! - [`Direction::text_start`] aligns text to the reading start (right in Arabic).
//! - [`Direction::items_start_dir`], [`Direction::pad_start`], [`Direction::pad_end`],
//!   [`Direction::margin_start`] and [`Direction::margin_end`] are the start/end forms of the
//!   physical left/right styles.
//! - [`Direction::ltr`] keeps content left to right in every language: logs, file paths,
//!   version strings, images and arrows that point a fixed way.
//!
//! The text itself is shaped by the platform, which already orders right-to-left runs inside a
//! line. The flag follows the effective locale and is read again after a language change (the
//! app rebuilds every screen then).

use std::sync::atomic::{AtomicU64, Ordering};

use gpui::{AlignItems, DefiniteLength, FlexDirection, Length, Styled, TextAlign};

/// `revision << 1 | rtl`, refreshed when the localizer's revision changes. `u64::MAX` means
/// not yet read.
static CACHED: AtomicU64 = AtomicU64::new(u64::MAX);

/// Whether the effective language is written right to left.
pub fn is_rtl() -> bool {
    let revision = mmcl_i18n::revision();
    let cached = CACHED.load(Ordering::Relaxed);
    if cached != u64::MAX && cached >> 1 == revision & (u64::MAX >> 1) {
        return cached & 1 == 1;
    }
    let rtl = mmcl_i18n::current_locale().is_right_to_left();
    CACHED.store(
        ((revision & (u64::MAX >> 1)) << 1) | u64::from(rtl),
        Ordering::Relaxed,
    );
    rtl
}

/// Start/end forms of the physical layout styles, mirrored for right-to-left languages.
pub trait Direction: Styled + Sized {
    /// [`Self::dir_row_for`] with the effective language.
    fn dir_row(self) -> Self {
        self.dir_row_for(is_rtl())
    }

    /// A row reads from the right when `rtl`. A column (set before this call) is left alone,
    /// and a `flex_col` set after it still wins.
    fn dir_row_for(mut self, rtl: bool) -> Self {
        let style = self.style();
        if matches!(
            style.flex_direction,
            Some(FlexDirection::Column | FlexDirection::ColumnReverse)
        ) {
            return self;
        }
        style.flex_direction = Some(if rtl {
            FlexDirection::RowReverse
        } else {
            FlexDirection::Row
        });
        self
    }

    /// Text aligned to the reading start: left, or right in a right-to-left language.
    fn text_start(self) -> Self {
        self.text_start_for(is_rtl())
    }

    /// [`Self::text_start`] for a given direction.
    fn text_start_for(mut self, rtl: bool) -> Self {
        self.style().text.text_align = Some(if rtl {
            TextAlign::Right
        } else {
            TextAlign::Left
        });
        self
    }

    /// In a column, children hug the reading start (`items_start`, or `items_end` in RTL).
    fn items_start_dir(self) -> Self {
        self.items_start_dir_for(is_rtl())
    }

    /// [`Self::items_start_dir`] for a given direction.
    fn items_start_dir_for(mut self, rtl: bool) -> Self {
        self.style().align_items = Some(if rtl {
            AlignItems::FlexEnd
        } else {
            AlignItems::FlexStart
        });
        self
    }

    /// Padding on the reading-start side.
    fn pad_start(self, len: impl Into<DefiniteLength>) -> Self {
        self.pad_side_for(len, !is_rtl())
    }

    /// Padding on the reading-end side.
    fn pad_end(self, len: impl Into<DefiniteLength>) -> Self {
        self.pad_side_for(len, is_rtl())
    }

    /// Padding on the left (`left`) or right side: the physical form behind
    /// [`Self::pad_start`] and [`Self::pad_end`].
    fn pad_side_for(mut self, len: impl Into<DefiniteLength>, left: bool) -> Self {
        let len = len.into();
        if left {
            self.style().padding.left = Some(len);
        } else {
            self.style().padding.right = Some(len);
        }
        self
    }

    /// Margin on the reading-start side.
    fn margin_start(self, len: impl Into<Length>) -> Self {
        self.margin_side_for(len, !is_rtl())
    }

    /// Margin on the reading-end side.
    fn margin_end(self, len: impl Into<Length>) -> Self {
        self.margin_side_for(len, is_rtl())
    }

    /// Margin on the left (`left`) or right side: the physical form behind
    /// [`Self::margin_start`] and [`Self::margin_end`].
    fn margin_side_for(mut self, len: impl Into<Length>, left: bool) -> Self {
        let len = len.into();
        if left {
            self.style().margin.left = Some(len);
        } else {
            self.style().margin.right = Some(len);
        }
        self
    }

    /// A 1 px border on the reading-end side (right, or left in a right-to-left language),
    /// such as a sidebar's edge towards the content.
    fn border_end_1(self) -> Self {
        self.border_side_1_for(is_rtl())
    }

    /// A 1 px border on the left (`left`) or right side: the physical form behind
    /// [`Self::border_end_1`].
    fn border_side_1_for(mut self, left: bool) -> Self {
        let width = gpui::px(1.).into();
        if left {
            self.style().border_widths.left = Some(width);
        } else {
            self.style().border_widths.right = Some(width);
        }
        self
    }

    /// Left to right in every language: a plain row with left-aligned text, for logs, file
    /// paths, version strings, images and arrows that point a fixed way.
    fn ltr(mut self) -> Self {
        let style = self.style();
        if !matches!(
            style.flex_direction,
            Some(FlexDirection::Column | FlexDirection::ColumnReverse)
        ) {
            style.flex_direction = Some(FlexDirection::Row);
        }
        style.text.text_align = Some(TextAlign::Left);
        self
    }
}

impl<T: Styled> Direction for T {}

#[cfg(test)]
mod tests {
    use super::*;
    use gpui::{div, px};

    #[test]
    fn a_row_reads_from_the_right_only_in_a_right_to_left_language() {
        let mut rtl = div().flex().dir_row_for(true);
        assert_eq!(rtl.style().flex_direction, Some(FlexDirection::RowReverse));
        let mut ltr = div().flex().dir_row_for(false);
        assert_eq!(ltr.style().flex_direction, Some(FlexDirection::Row));
        // A column stays a column, set before or after.
        let mut before = div().flex().flex_col().dir_row_for(true);
        assert_eq!(before.style().flex_direction, Some(FlexDirection::Column));
        let mut after = div().flex().dir_row_for(true).flex_col();
        assert_eq!(after.style().flex_direction, Some(FlexDirection::Column));
    }

    #[test]
    fn text_and_cross_axis_follow_the_reading_start() {
        let mut t = div().text_start_for(true);
        assert_eq!(t.style().text.text_align, Some(TextAlign::Right));
        let mut t = div().text_start_for(false);
        assert_eq!(t.style().text.text_align, Some(TextAlign::Left));
        let mut c = div().flex().flex_col().items_start_dir_for(true);
        assert_eq!(c.style().align_items, Some(AlignItems::FlexEnd));
        let mut c = div().flex().flex_col().items_start_dir_for(false);
        assert_eq!(c.style().align_items, Some(AlignItems::FlexStart));
    }

    #[test]
    fn left_to_right_content_stays_so() {
        let mut l = div().flex().dir_row_for(true).text_start_for(true).ltr();
        assert_eq!(l.style().flex_direction, Some(FlexDirection::Row));
        assert_eq!(l.style().text.text_align, Some(TextAlign::Left));
        let mut col = div().flex().flex_col().ltr();
        assert_eq!(col.style().flex_direction, Some(FlexDirection::Column));
    }

    #[test]
    fn the_default_language_reads_left_to_right() {
        // The test process runs in English; Arabic is the right-to-left one.
        assert!(!is_rtl());
        assert!(!is_rtl(), "cached read");
        assert!(mmcl_i18n::Locale::parse("ar").is_right_to_left());
        let mut p = div().pad_start(px(4.)).margin_end(px(2.));
        assert_eq!(p.style().padding.left, Some(px(4.).into()));
        assert_eq!(p.style().margin.right, Some(px(2.).into()));
        let mut p = div()
            .pad_side_for(px(4.), false)
            .margin_side_for(px(2.), true);
        assert_eq!(p.style().padding.right, Some(px(4.).into()));
        assert_eq!(p.style().margin.left, Some(px(2.).into()));
        let mut b = div().border_end_1();
        assert_eq!(b.style().border_widths.right, Some(px(1.).into()));
        assert_eq!(b.style().border_widths.left, None);
        let mut b = div().border_side_1_for(true);
        assert_eq!(b.style().border_widths.left, Some(px(1.).into()));
    }
}
