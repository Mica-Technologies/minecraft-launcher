// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The right-to-left flag follows a language change. Its own test binary, because it switches
//! the process-wide language.

use gpui::{FlexDirection, Styled, TextAlign, div, px};
use mmcl_ui_kit::rtl::{Direction, is_rtl};

#[test]
fn arabic_mirrors_and_switching_back_restores_left_to_right() {
    mmcl_i18n::set_locale(mmcl_i18n::Locale::parse("en-US"));
    assert!(!is_rtl());

    mmcl_i18n::set_locale(mmcl_i18n::Locale::parse("ar"));
    assert!(is_rtl(), "the flag follows a language change");
    let mut row = div().flex().dir_row().text_start().pad_start(px(4.));
    assert_eq!(row.style().flex_direction, Some(FlexDirection::RowReverse));
    assert_eq!(row.style().text.text_align, Some(TextAlign::Right));
    assert_eq!(row.style().padding.right, Some(px(4.).into()));
    let mut sidebar = div().border_end_1();
    assert_eq!(sidebar.style().border_widths.left, Some(px(1.).into()));
    // Content kept left to right stays so in Arabic.
    let mut log = div().flex().dir_row().text_start().ltr();
    assert_eq!(log.style().flex_direction, Some(FlexDirection::Row));
    assert_eq!(log.style().text.text_align, Some(TextAlign::Left));

    mmcl_i18n::set_locale(mmcl_i18n::Locale::parse("en-US"));
    assert!(!is_rtl(), "and back");
    let mut row = div().flex().dir_row();
    assert_eq!(row.style().flex_direction, Some(FlexDirection::Row));
}
