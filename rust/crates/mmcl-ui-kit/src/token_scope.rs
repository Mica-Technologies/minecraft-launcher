// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Colour tokens scoped to part of a window (Java sets lookup colours inline on a node, and
//! everything inside it uses them).
//!
//! [`token_scope`] wraps an element: while it and everything inside it lay out and paint,
//! [`ThemeExt::tokens`](crate::ThemeExt::tokens) returns the scoped tokens instead of the
//! theme's, so the shared widgets (pills, switches, icon buttons, chips) take the scope's
//! colours with no change of their own. Outside the scope nothing changes. Popups and tooltips
//! drawn later, outside the tree walk, keep the theme's colours.

use std::cell::Cell;
use std::collections::HashMap;
use std::panic;
use std::sync::{LazyLock, Mutex};

use gpui::{
    AnyElement, App, Bounds, Element, ElementId, GlobalElementId, InspectorElementId, IntoElement,
    LayoutId, Pixels, Window,
};
use mmcl_theme::Tokens;

thread_local! {
    static SCOPED: Cell<Option<&'static Tokens>> = const { Cell::new(None) };
}

/// The tokens of the innermost scope being laid out or painted, if any.
pub fn scoped_tokens() -> Option<&'static Tokens> {
    SCOPED.with(Cell::get)
}

/// A stable `'static` copy of `tokens`: equal token sets share one copy, so building the same
/// scheme every frame allocates once.
pub fn intern(tokens: Tokens) -> &'static Tokens {
    static TABLE: LazyLock<Mutex<HashMap<Tokens, &'static Tokens>>> =
        LazyLock::new(|| Mutex::new(HashMap::new()));
    let mut table = TABLE.lock().unwrap_or_else(|e| e.into_inner());
    let interned: &'static Tokens = table
        .entry(tokens)
        .or_insert_with(|| Box::leak(Box::new(tokens)));
    interned
}

/// Runs `f` with `tokens` as the scoped tokens, restoring the outer scope afterwards (also when
/// `f` panics).
pub fn with_tokens<R>(tokens: &'static Tokens, f: impl FnOnce() -> R) -> R {
    struct Restore(Option<&'static Tokens>);
    impl Drop for Restore {
        fn drop(&mut self) {
            SCOPED.with(|s| s.set(self.0));
        }
    }
    let _restore = Restore(SCOPED.with(|s| s.replace(Some(tokens))));
    f()
}

/// An element whose subtree draws with `tokens`.
pub struct TokenScope {
    tokens: &'static Tokens,
    child: AnyElement,
}

/// Wraps `child` so it and everything inside it draw with `tokens` (from [`intern`]).
pub fn token_scope(tokens: &'static Tokens, child: impl IntoElement) -> TokenScope {
    TokenScope {
        tokens,
        child: child.into_any_element(),
    }
}

impl IntoElement for TokenScope {
    type Element = Self;

    fn into_element(self) -> Self::Element {
        self
    }
}

impl Element for TokenScope {
    type RequestLayoutState = ();
    type PrepaintState = ();

    fn id(&self) -> Option<ElementId> {
        None
    }

    fn source_location(&self) -> Option<&'static panic::Location<'static>> {
        None
    }

    fn request_layout(
        &mut self,
        _id: Option<&GlobalElementId>,
        _inspector_id: Option<&InspectorElementId>,
        window: &mut Window,
        cx: &mut App,
    ) -> (LayoutId, Self::RequestLayoutState) {
        let child = &mut self.child;
        (
            with_tokens(self.tokens, || child.request_layout(window, cx)),
            (),
        )
    }

    fn prepaint(
        &mut self,
        _id: Option<&GlobalElementId>,
        _inspector_id: Option<&InspectorElementId>,
        _bounds: Bounds<Pixels>,
        _request_layout: &mut Self::RequestLayoutState,
        window: &mut Window,
        cx: &mut App,
    ) -> Self::PrepaintState {
        let child = &mut self.child;
        with_tokens(self.tokens, || child.prepaint(window, cx));
    }

    fn paint(
        &mut self,
        _id: Option<&GlobalElementId>,
        _inspector_id: Option<&InspectorElementId>,
        _bounds: Bounds<Pixels>,
        _request_layout: &mut Self::RequestLayoutState,
        _prepaint: &mut Self::PrepaintState,
        window: &mut Window,
        cx: &mut App,
    ) {
        let child = &mut self.child;
        with_tokens(self.tokens, || child.paint(window, cx));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ThemeExt as _;
    use gpui::{Context, ParentElement as _, Render, Styled as _, TestAppContext, div};
    use mmcl_theme::{Rgba, TokenSheet};
    use std::rc::Rc;

    fn pack_tokens() -> &'static Tokens {
        let base = TokenSheet::Dark.tokens();
        intern(Tokens {
            md_primary: Rgba::opaque(0xE8_7A1E),
            ..*base
        })
    }

    /// Records the primary colour a widget reads while it renders.
    #[derive(IntoElement)]
    struct Probe(
        &'static str,
        Rc<std::cell::RefCell<Vec<(&'static str, Rgba)>>>,
    );

    impl gpui::RenderOnce for Probe {
        fn render(self, _: &mut Window, cx: &mut App) -> impl IntoElement {
            self.1.borrow_mut().push((self.0, cx.tokens().md_primary));
            div().size_4()
        }
    }

    struct Root(Rc<std::cell::RefCell<Vec<(&'static str, Rgba)>>>);

    impl Render for Root {
        fn render(&mut self, _: &mut Window, _: &mut Context<Self>) -> impl IntoElement {
            div()
                .child(Probe("outside-before", self.0.clone()))
                .child(token_scope(
                    pack_tokens(),
                    div().child(div().child(Probe("inside", self.0.clone()))),
                ))
                .child(Probe("outside-after", self.0.clone()))
        }
    }

    #[gpui::test]
    fn only_widgets_inside_the_scope_take_its_colours(cx: &mut TestAppContext) {
        let seen = Rc::new(std::cell::RefCell::new(Vec::new()));
        let s = seen.clone();
        let window = cx.add_window(move |_, _| Root(s));
        cx.run_until_parked();
        let _ = window.update(cx, |_, window, _| window.refresh());
        cx.run_until_parked();
        let theme = cx.update(|cx| cx.tokens().md_primary);
        let seen = seen.borrow();
        let find = |name| {
            seen.iter()
                .rev()
                .find(|(n, _)| *n == name)
                .map(|(_, c)| *c)
                .unwrap_or_else(|| panic!("{name} rendered"))
        };
        assert_eq!(find("inside"), Rgba::opaque(0xE8_7A1E));
        assert_eq!(find("outside-before"), theme, "before the scope: the theme");
        assert_eq!(
            find("outside-after"),
            theme,
            "after the scope: the theme again"
        );
        assert_ne!(theme, Rgba::opaque(0xE8_7A1E));
        assert!(
            scoped_tokens().is_none(),
            "nothing stays scoped after the frame"
        );
        // Parts a view builds in its own render, before any element lays out, read the held
        // scope.
        cx.update(|cx| {
            let eager = with_tokens(pack_tokens(), || cx.tokens().md_primary);
            assert_eq!(eager, Rgba::opaque(0xE8_7A1E));
            assert_eq!(cx.tokens().md_primary, theme);
        });
    }

    #[test]
    fn equal_schemes_share_one_copy_and_scopes_nest() {
        let a = pack_tokens();
        assert!(std::ptr::eq(a, pack_tokens()));
        let dark = TokenSheet::Dark.tokens();
        assert!(scoped_tokens().is_none());
        with_tokens(a, || {
            assert!(std::ptr::eq(scoped_tokens().unwrap(), a));
            with_tokens(dark, || {
                assert!(std::ptr::eq(scoped_tokens().unwrap(), dark))
            });
            assert!(std::ptr::eq(scoped_tokens().unwrap(), a));
        });
        assert!(scoped_tokens().is_none());
    }
}
