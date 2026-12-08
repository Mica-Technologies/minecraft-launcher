// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Drag-to-scroll in a real GPUI window: a tap still clicks, a drag scrolls the pane and its
//! release does not click what is under the finger. (Its own test binary, because it forces the
//! process-wide drag-scroll switch on.)

use std::cell::Cell;
use std::rc::Rc;

use gpui::{
    Context, InteractiveElement as _, IntoElement, Modifiers, MouseButton, ParentElement as _,
    Render, StatefulInteractiveElement as _, Styled as _, TestAppContext, VisualTestContext,
    Window, div, point, px,
};
use mmcl_ui_kit::drag_scroll::{self, DragScrollExt as _, DragScrollHandle};

struct Pane {
    scroll: DragScrollHandle,
    clicks: Rc<Cell<u32>>,
}

impl Render for Pane {
    fn render(&mut self, _: &mut Window, _: &mut Context<Self>) -> impl IntoElement {
        let clicks = self.clicks.clone();
        div()
            .id("pane")
            .w(px(200.))
            .h(px(200.))
            .overflow_y_scroll()
            .track_scroll(self.scroll.scroll())
            .child(
                div()
                    .id("tall-button")
                    .w_full()
                    .h(px(1000.))
                    .on_click(move |_, _, _| clicks.set(clicks.get() + 1)),
            )
            .drag_scroll(&self.scroll)
    }
}

fn draw(cx: &mut VisualTestContext) {
    cx.run_until_parked();
    cx.update(|window, cx| window.draw(cx).clear(cx));
}

#[gpui::test]
fn a_tap_clicks_and_a_drag_scrolls_without_clicking(cx: &mut TestAppContext) {
    drag_scroll::force_enabled(Some(true));
    let clicks = Rc::new(Cell::new(0));
    let scroll = DragScrollHandle::new();
    let (_view, cx) = cx.add_window_view({
        let clicks = clicks.clone();
        let scroll = scroll.clone();
        move |_, _| Pane { scroll, clicks }
    });
    let none = Modifiers::default();
    draw(cx);

    // A tap: no movement, so the button gets its click.
    cx.simulate_mouse_down(point(px(50.), px(100.)), MouseButton::Left, none);
    draw(cx);
    cx.simulate_mouse_up(point(px(50.), px(100.)), MouseButton::Left, none);
    draw(cx);
    assert_eq!(clicks.get(), 1, "a tap must still click");
    assert_eq!(f32::from(scroll.scroll().offset().y), 0.0);

    // A drag up past the 10 px threshold: the pane scrolls down, and lifting the finger off the
    // button does not press it.
    cx.simulate_mouse_down(point(px(50.), px(150.)), MouseButton::Left, none);
    draw(cx);
    cx.simulate_mouse_move(point(px(50.), px(130.)), MouseButton::Left, none);
    draw(cx);
    cx.simulate_mouse_move(point(px(50.), px(60.)), MouseButton::Left, none);
    draw(cx);
    cx.simulate_mouse_up(point(px(50.), px(60.)), MouseButton::Left, none);
    draw(cx);
    assert_eq!(clicks.get(), 1, "the release after a drag clicked");
    assert!(
        f32::from(scroll.scroll().offset().y) < 0.0,
        "the drag did not scroll the pane"
    );

    drag_scroll::force_enabled(None);
}
