// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Drag to scroll on a touch screen (Java `DragScroll`, gui-shell §2.10.3).
//!
//! On a Steam Deck the touch screen reaches the launcher as a mouse, so sliding a finger over a
//! page was a mouse drag that scrolled nothing. On a Steam Deck or under gamescope
//! ([`enabled`]), a pane set up with [`DragScrollExt::drag_scroll`] follows a vertical drag and
//! carries on briefly after a flick. A press only becomes a scroll after [`START_DISTANCE`] px of
//! mostly vertical movement, so taps still click; once it scrolls, the release is swallowed, so
//! lifting the finger off a Play button does not start a game.
//!
//! ```ignore
//! // In the view: `drag: DragScrollHandle` (or `DragScrollHandle::keyed(..)` in render).
//! div()
//!     .id("home-grid")
//!     .overflow_y_scroll()
//!     .track_scroll(self.drag.scroll())
//!     .children(cards)
//!     .drag_scroll(&self.drag) // last: it appends the listener layer
//! ```
//!
//! How it fits GPUI's event phases: the pane arms in its own bubble-phase mouse-down, which runs
//! after its children, so a scroll bar or slider thumb that stops the press keeps its drag. The
//! moves and the release are read by a zero-size canvas appended as the pane's last child: its
//! window listeners are registered after the children, so in the bubble phase they run first and
//! can stop the release before any child's click listener sees it. The children's capture-phase
//! clean-up still runs, so no stale pending press is left behind.

use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::time::Instant;

use gpui::{
    App, DispatchPhase, ElementId, InteractiveElement, IntoElement, MouseButton, MouseDownEvent,
    MouseMoveEvent, MouseUpEvent, ParentElement, ScrollEvent, ScrollHandle, Styled, Window, canvas,
    point, px,
};

use crate::scale::SmoothScroll;

/// How far, in pixels, a press must move before it scrolls rather than clicks.
pub const START_DISTANCE: f32 = 10.0;
/// How long a flick carries on, in milliseconds: the finger's speed when it lifted, times this,
/// is how much further the page glides.
pub const FLING_MS: f32 = 300.0;
/// Fastest flick counted, in pixels per millisecond, so one wild flick can't jump the page.
pub const MAX_FLING_SPEED: f32 = 5.0;
/// A finger that rested this long, in milliseconds, before lifting doesn't fling.
pub const FLING_IDLE_MS: f64 = 80.0;

/// [`force_enabled`]'s override: 0 none, 1 on, 2 off.
static FORCED: std::sync::atomic::AtomicU8 = std::sync::atomic::AtomicU8::new(0);

/// Whether drag-to-scroll is on: on a Steam Deck, or under gamescope. Read once.
pub fn enabled() -> bool {
    static DETECTED: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    match FORCED.load(std::sync::atomic::Ordering::Relaxed) {
        1 => true,
        2 => false,
        _ => *DETECTED.get_or_init(|| {
            mmcl_core::handheld::is_steam_deck() || crate::windowing::gamescope_active()
        }),
    }
}

/// Turns drag-to-scroll on or off regardless of the machine (`None`: detect again), for tests.
/// Panes rendered afterwards follow it.
#[doc(hidden)]
pub fn force_enabled(on: Option<bool>) {
    let v = match on {
        None => 0,
        Some(true) => 1,
        Some(false) => 2,
    };
    FORCED.store(v, std::sync::atomic::Ordering::Relaxed);
}

// ---------------------------------------------------------------------------------------------
// Pure gesture
// ---------------------------------------------------------------------------------------------

/// Whether a press that has moved by (`dx`, `dy`) is a scroll: far enough, and more up or down
/// than sideways. Pure.
pub fn starts_scroll(dx: f32, dy: f32) -> bool {
    dy.abs() >= START_DISTANCE && dy.abs() > dx.abs()
}

/// How far the content is scrolled once the finger has moved `dy` pixels since the scroll
/// started at `start`: the page moves with the finger, so moving it up (negative) scrolls down.
/// Clamped to `0..=max`. Pure.
pub fn scrolled_after_drag(start: f32, dy: f32, max: f32) -> f32 {
    (start - dy).clamp(0.0, max.max(0.0))
}

/// How much further the page glides after the finger lifts, from its speed (px/ms, up is
/// negative) and how long it rested first; positive scrolls down. Pure.
pub fn fling_distance(speed: f32, idle_ms: f64) -> f32 {
    if idle_ms >= FLING_IDLE_MS {
        return 0.0;
    }
    -speed.clamp(-MAX_FLING_SPEED, MAX_FLING_SPEED) * FLING_MS
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
enum Phase {
    #[default]
    Idle,
    Armed,
    Scrolling,
}

/// What a move did.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Move {
    /// Not a scroll (yet): let the move through.
    Ignore,
    /// It would have scrolled, but there is nothing to scroll: the press is given up.
    Disarmed,
    /// Scroll to this offset (px from the top). `started` on the move that began the scroll.
    Scroll { scrolled: f32, started: bool },
}

/// What a release did.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Release {
    /// It was not a scroll: the click goes through.
    Pass,
    /// It ended a scroll: swallow it, and glide on by `fling` px (positive scrolls down).
    Swallow { fling: f32 },
}

/// One pane's press, as a state machine over positions and times. Pure.
#[derive(Debug, Clone, Copy, Default)]
pub struct Gesture {
    phase: Phase,
    start_x: f32,
    start_y: f32,
    start_scrolled: f32,
    last_y: f32,
    last_ms: f64,
    /// Finger speed, in px/ms, smoothed over the last few moves.
    speed: f32,
}

impl Gesture {
    /// A primary press at (`x`, `y`): arms the gesture.
    pub fn press(&mut self, x: f32, y: f32) {
        *self = Gesture {
            phase: Phase::Armed,
            start_x: x,
            start_y: y,
            ..Gesture::default()
        };
    }

    /// Gives the press up (another control took the drag).
    pub fn cancel(&mut self) {
        self.phase = Phase::Idle;
    }

    /// Whether a press is being followed (armed or scrolling).
    pub fn is_active(&self) -> bool {
        self.phase != Phase::Idle
    }

    /// Whether the press has become a scroll.
    pub fn is_scrolling(&self) -> bool {
        self.phase == Phase::Scrolling
    }

    /// The finger moved to (`x`, `y`) at `now_ms`; the content is scrolled `scrolled` px of at
    /// most `max`.
    pub fn moved(&mut self, x: f32, y: f32, now_ms: f64, scrolled: f32, max: f32) -> Move {
        match self.phase {
            Phase::Idle => Move::Ignore,
            Phase::Armed => {
                if !starts_scroll(x - self.start_x, y - self.start_y) {
                    return Move::Ignore;
                }
                if max <= 0.0 {
                    self.phase = Phase::Idle;
                    return Move::Disarmed;
                }
                // Measure from here, so the page doesn't jump by the start distance.
                self.phase = Phase::Scrolling;
                self.start_y = y;
                self.start_scrolled = scrolled.clamp(0.0, max);
                self.last_y = y;
                self.last_ms = now_ms;
                self.speed = 0.0;
                Move::Scroll {
                    scrolled: self.start_scrolled,
                    started: true,
                }
            }
            Phase::Scrolling => {
                let to = scrolled_after_drag(self.start_scrolled, y - self.start_y, max);
                let elapsed = now_ms - self.last_ms;
                if elapsed > 0.0 {
                    self.speed = 0.6 * ((y - self.last_y) / elapsed as f32) + 0.4 * self.speed;
                }
                self.last_y = y;
                self.last_ms = now_ms;
                Move::Scroll {
                    scrolled: to,
                    started: false,
                }
            }
        }
    }

    /// The finger lifted at `now_ms`.
    pub fn release(&mut self, now_ms: f64) -> Release {
        let was_scrolling = self.is_scrolling();
        self.phase = Phase::Idle;
        if !was_scrolling {
            return Release::Pass;
        }
        Release::Swallow {
            fling: fling_distance(self.speed, now_ms - self.last_ms),
        }
    }
}

// ---------------------------------------------------------------------------------------------
// GPUI glue
// ---------------------------------------------------------------------------------------------

thread_local! {
    /// Whether the current press was already taken by an inner pane or a control that keeps its
    /// own drag. Cleared in the capture phase of every press, set in the bubble phase.
    static CLAIMED: Cell<bool> = const { Cell::new(false) };
}

#[derive(Debug)]
struct PaneState {
    gesture: Gesture,
    glide: Option<SmoothScroll>,
    epoch: Instant,
}

impl PaneState {
    fn now_ms(&self) -> f64 {
        self.epoch.elapsed().as_secs_f64() * 1000.0
    }
}

/// A pane's scroll handle plus its drag state. Cheap to clone; keep one per pane (in the view,
/// or from [`DragScrollHandle::keyed`] in render) and have the pane track [`Self::scroll`].
#[derive(Debug, Clone)]
pub struct DragScrollHandle {
    scroll: ScrollHandle,
    state: Rc<RefCell<PaneState>>,
}

impl Default for DragScrollHandle {
    fn default() -> Self {
        DragScrollHandle::for_scroll(&ScrollHandle::new())
    }
}

impl DragScrollHandle {
    /// A new pane handle with its own scroll handle.
    pub fn new() -> Self {
        DragScrollHandle::default()
    }

    /// A pane handle over a scroll handle the view already keeps.
    pub fn for_scroll(scroll: &ScrollHandle) -> Self {
        DragScrollHandle {
            scroll: scroll.clone(),
            state: Rc::new(RefCell::new(PaneState {
                gesture: Gesture::default(),
                glide: None,
                epoch: Instant::now(),
            })),
        }
    }

    /// The handle kept for `key` while the calling view renders it in consecutive frames (for
    /// panes built in render without a field of their own).
    pub fn keyed(key: impl Into<ElementId>, window: &mut Window, cx: &mut App) -> Self {
        window
            .use_keyed_state(key, cx, |_, _| DragScrollHandle::new())
            .read(cx)
            .clone()
    }

    /// The scroll handle the pane must track (`.track_scroll(handle.scroll())`).
    pub fn scroll(&self) -> &ScrollHandle {
        &self.scroll
    }

    /// How far the content is scrolled (px from the top) and how far it can.
    fn position(&self) -> (f32, f32) {
        let scrolled = -f32::from(self.scroll.offset().y);
        let max = f32::from(self.scroll.max_offset().y).max(0.0);
        (scrolled, max)
    }

    fn scroll_to(&self, scrolled: f32) {
        let x = self.scroll.offset().x;
        self.scroll.set_offset(point(x, px(-scrolled)));
    }

    /// The pane's own bubble-phase primary press.
    fn arm(&self, event: &MouseDownEvent, cx: &App) {
        if CLAIMED.with(|c| c.replace(true)) || cx.has_active_drag() {
            return;
        }
        self.state
            .borrow_mut()
            .gesture
            .press(f32::from(event.position.x), f32::from(event.position.y));
    }

    /// Drives a fling glide one frame (from the listener layer's prepaint).
    fn drive_glide(&self, window: &Window) {
        let mut state = self.state.borrow_mut();
        let Some(glide) = state.glide.as_mut() else {
            return;
        };
        let (scrolled, max) = self.position();
        if (scrolled - glide.current).abs() > 1.0 {
            // Someone else scrolled (the wheel, a scroll-to-top): stop gliding.
            state.glide = None;
            return;
        }
        glide.target = glide.target.clamp(0.0, max);
        let moving = glide.step();
        let to = glide.current;
        if !moving {
            state.glide = None;
        }
        drop(state);
        self.scroll_to(to);
        if moving {
            crate::motion::request_frame(window);
        }
    }

    /// Registers the window listeners that follow the press (from the listener layer's paint,
    /// after the pane's children).
    fn listen(&self, window: &mut Window) {
        let view = window.current_view();

        window.on_mouse_event(|_: &MouseDownEvent, phase, _, _| {
            if phase == DispatchPhase::Capture {
                CLAIMED.with(|c| c.set(false));
            }
        });

        let pane = self.clone();
        window.on_mouse_event(move |event: &MouseMoveEvent, phase, _, cx| {
            if phase != DispatchPhase::Bubble {
                return;
            }
            let mut state = pane.state.borrow_mut();
            if !state.gesture.is_active() {
                return;
            }
            if event.pressed_button != Some(MouseButton::Left)
                || (!state.gesture.is_scrolling() && cx.has_active_drag())
            {
                // Released outside the window unseen, or a slider / drag-and-drop took it.
                state.gesture.cancel();
                return;
            }
            let now = state.now_ms();
            let (scrolled, max) = pane.position();
            let (x, y) = (f32::from(event.position.x), f32::from(event.position.y));
            let outcome = state.gesture.moved(x, y, now, scrolled, max);
            if let Move::Scroll {
                scrolled: to,
                started,
            } = outcome
            {
                if started {
                    state.glide = None;
                }
                drop(state);
                pane.scroll_to(to);
                cx.notify(view);
                // The drag is the page's now: a text selection or hover drag doesn't follow.
                cx.stop_propagation();
            }
        });

        let pane = self.clone();
        window.on_mouse_event(move |event: &MouseUpEvent, phase, _, cx| {
            if phase != DispatchPhase::Bubble || event.button != MouseButton::Left {
                return;
            }
            let mut state = pane.state.borrow_mut();
            if !state.gesture.is_active() {
                return;
            }
            let now = state.now_ms();
            if let Release::Swallow { fling } = state.gesture.release(now) {
                // Before any child's click listener: lifting the finger off a button after a
                // scroll doesn't press it.
                cx.stop_propagation();
                if fling != 0.0 {
                    let (scrolled, max) = pane.position();
                    state.glide = Some(SmoothScroll {
                        current: scrolled,
                        target: (scrolled + fling).clamp(0.0, max),
                    });
                    cx.notify(view);
                }
            }
        });

        let pane = self.clone();
        window.on_mouse_event(move |event: &ScrollEvent, phase, _, _| {
            if phase == DispatchPhase::Capture && pane.scroll.bounds().contains(&event.position) {
                pane.state.borrow_mut().glide = None;
            }
        });
    }

    /// The zero-size layer appended to the pane: listeners after the children, glide per frame.
    fn layer(&self) -> impl IntoElement {
        let glide = self.clone();
        let listen = self.clone();
        canvas(
            move |_, window, _| glide.drive_glide(window),
            move |_, _, window, _| listen.listen(window),
        )
        .absolute()
        .top_0()
        .left_0()
        .size_0()
    }
}

/// Drag-to-scroll for scroll panes, and an opt-out for controls inside them.
pub trait DragScrollExt: InteractiveElement + ParentElement + Sized {
    /// Makes this scroll pane follow a vertical finger drag where [`enabled`]. The pane must
    /// track `handle.scroll()`; call this last, after its children (it appends a listener
    /// layer). Does nothing elsewhere.
    fn drag_scroll(self, handle: &DragScrollHandle) -> Self {
        if !enabled() {
            return self;
        }
        let arm = handle.clone();
        self.on_mouse_down(MouseButton::Left, move |event, _, cx| arm.arm(event, cx))
            .child(handle.layer())
    }

    /// Keeps a press on this element out of the panes around it, so a vertical drag here stays
    /// the element's own (a text field selects instead of scrolling the page). Does nothing
    /// where drag-to-scroll is off.
    fn keep_own_drag(self) -> Self {
        if !enabled() {
            return self;
        }
        self.on_mouse_down(MouseButton::Left, |_, _, _| CLAIMED.with(|c| c.set(true)))
    }
}

impl<E: InteractiveElement + ParentElement + Sized> DragScrollExt for E {}

#[cfg(test)]
mod tests {
    use super::*;

    // ---- Java `DragScrollTest` ----

    #[test]
    fn a_tap_that_wobbles_still_clicks() {
        assert!(!starts_scroll(2.0, START_DISTANCE - 1.0));
    }

    #[test]
    fn an_up_or_down_slide_scrolls() {
        assert!(starts_scroll(3.0, START_DISTANCE));
        assert!(starts_scroll(-3.0, -START_DISTANCE - 5.0));
    }

    #[test]
    fn a_sideways_slide_does_not() {
        assert!(!starts_scroll(40.0, 20.0));
    }

    #[test]
    fn the_page_follows_the_finger() {
        // 1000 px to scroll; the finger moves up 100 px, so the page scrolls down 100 px.
        assert_eq!(scrolled_after_drag(500.0, -100.0, 1000.0), 600.0);
        assert_eq!(scrolled_after_drag(500.0, 100.0, 1000.0), 400.0);
    }

    #[test]
    fn the_page_stops_at_its_ends() {
        assert_eq!(scrolled_after_drag(900.0, -500.0, 1000.0), 1000.0);
        assert_eq!(scrolled_after_drag(100.0, 500.0, 1000.0), 0.0);
    }

    #[test]
    fn a_flick_up_carries_the_page_down() {
        assert_eq!(fling_distance(-2.0, 0.0), 2.0 * FLING_MS);
        assert_eq!(fling_distance(2.0, 0.0), -2.0 * FLING_MS);
    }

    #[test]
    fn a_wild_flick_is_capped() {
        assert_eq!(fling_distance(-100.0, 0.0), MAX_FLING_SPEED * FLING_MS);
    }

    #[test]
    fn a_finger_that_rested_before_lifting_does_not_fling() {
        assert_eq!(fling_distance(-3.0, FLING_IDLE_MS), 0.0);
    }

    // ---- The state machine ----

    #[test]
    fn a_tap_passes_its_click_through() {
        let mut g = Gesture::default();
        g.press(100.0, 100.0);
        assert_eq!(g.moved(102.0, 104.0, 10.0, 0.0, 1000.0), Move::Ignore);
        assert_eq!(g.release(20.0), Release::Pass);
        assert!(!g.is_active());
    }

    #[test]
    fn a_slide_scrolls_from_where_it_started_and_swallows_the_release() {
        let mut g = Gesture::default();
        g.press(100.0, 300.0);
        // 12 px up starts the scroll without jumping by those 12 px.
        assert_eq!(
            g.moved(101.0, 288.0, 10.0, 200.0, 1000.0),
            Move::Scroll {
                scrolled: 200.0,
                started: true
            }
        );
        assert!(g.is_scrolling());
        // 50 px further up in 10 ms: the page scrolls 50 px down.
        assert_eq!(
            g.moved(101.0, 238.0, 20.0, 200.0, 1000.0),
            Move::Scroll {
                scrolled: 250.0,
                started: false
            }
        );
        // Lifted at once: a flick up carries the page further down.
        match g.release(25.0) {
            Release::Swallow { fling } => assert!(fling > 0.0, "{fling}"),
            other => panic!("{other:?}"),
        }
        assert!(!g.is_active());
    }

    #[test]
    fn resting_before_lifting_swallows_without_a_fling() {
        let mut g = Gesture::default();
        g.press(0.0, 300.0);
        g.moved(0.0, 280.0, 0.0, 0.0, 1000.0);
        g.moved(0.0, 200.0, 16.0, 0.0, 1000.0);
        assert_eq!(
            g.release(16.0 + FLING_IDLE_MS),
            Release::Swallow { fling: 0.0 }
        );
    }

    #[test]
    fn nothing_to_scroll_gives_the_press_up() {
        let mut g = Gesture::default();
        g.press(0.0, 300.0);
        assert_eq!(g.moved(0.0, 250.0, 5.0, 0.0, 0.0), Move::Disarmed);
        assert!(!g.is_active());
        assert_eq!(g.release(10.0), Release::Pass);
    }

    #[test]
    fn a_sideways_drag_never_scrolls() {
        let mut g = Gesture::default();
        g.press(0.0, 0.0);
        assert_eq!(g.moved(60.0, 20.0, 5.0, 0.0, 1000.0), Move::Ignore);
        assert_eq!(g.release(10.0), Release::Pass);
    }

    #[test]
    fn an_idle_gesture_ignores_moves_and_cancel_drops_a_press() {
        let mut g = Gesture::default();
        assert_eq!(g.moved(0.0, 100.0, 5.0, 0.0, 1000.0), Move::Ignore);
        g.press(0.0, 0.0);
        g.cancel();
        assert_eq!(g.moved(0.0, 100.0, 5.0, 0.0, 1000.0), Move::Ignore);
    }

    #[test]
    fn the_scroll_stops_at_the_ends() {
        let mut g = Gesture::default();
        g.press(0.0, 500.0);
        g.moved(0.0, 480.0, 0.0, 980.0, 1000.0);
        assert_eq!(
            g.moved(0.0, 100.0, 10.0, 980.0, 1000.0),
            Move::Scroll {
                scrolled: 1000.0,
                started: false
            }
        );
    }
}
