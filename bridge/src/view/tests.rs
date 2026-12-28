use super::*;
use crate::wire::tests::{Line, table, value};

/// A keyed list or box round one node of this kind with these properties and, where it may have
/// one, a child.
fn tree(kind: &Line, props: &[Line], n: f32) -> Arc<Node> {
    let mut b = vec![2, 80, 1, 0, 0, 0, b'o', 112, kind.0];
    kind.1.iter().for_each(|p| value(&mut b, *p, 20.0));
    if kind.0 == 7 && !props.iter().any(|p| p.0 == 80) {
        b.extend([80, 1, 0, 0, 0, b'x'])
    }
    for (number, payload) in props {
        b.push(*number);
        payload.iter().for_each(|p| value(&mut b, *p, n))
    }
    if kind.0 != 8 {
        b.extend([4, 1, 0, 0, 0, b'x', 0])
    }
    b.extend([0, 0]);
    read(&b)
}

fn read(b: &[u8]) -> Arc<Node> {
    let mut r = crate::wire::Rd::new(b);
    let root = crate::wire::node(&mut r, 0).unwrap_or_else(|at| panic!("byte {at} of {b:?}"));
    assert!(r.done());
    Arc::new(root)
}

fn runtime(win: Win, size: (f32, f32)) -> Runtime<Win> {
    let mut rt = Runtime::new(win, view, size, Env::new(false, 1.0));
    rt.frame(0.0);
    rt
}

fn show(rt: &mut Runtime<Win>, root: Arc<Node>) {
    rt.update(move |w, tx| w.set_tree(1, false, root, tx));
    rt.frame(0.0);
}

fn draw(kind: &Line, props: &[Line], n: f32) {
    let mut rt = runtime(Win::new(9), (200.0, 100.0));
    show(&mut rt, tree(kind, props, n));
    for _ in 0..3 {
        rt.frame(0.016);
    }
}

#[test]
fn every_property_on_every_node_draws_without_a_panic() {
    let (kinds, props) = (table("## Nodes"), table("## Properties"));
    crate::live::stores(crate::wire::Cmd::RowsReset { list: 3, count: 50 });
    for kind in &kinds {
        for p in &props {
            for n in [2.0, 0.0, -1.0, 1e9] {
                draw(kind, std::slice::from_ref(p), n)
            }
        }
        draw(kind, &props, 2.0); // all of them at once
    }
}

/// `80 k`, a size, and what else is given.
fn keyed(more: &[u8]) -> Vec<u8> {
    let mut b = vec![3, 80, 1, 0, 0, 0, b'k', 16];
    b.extend(20f32.to_le_bytes());
    b.push(17);
    b.extend(20f32.to_le_bytes());
    b.extend(more);
    b.push(0);
    b
}

fn number(op: u8, v: &[f32]) -> Vec<u8> {
    let mut b = vec![op];
    v.iter().for_each(|v| b.extend(v.to_le_bytes()));
    b
}

fn x_of(rt: &Runtime<Win>) -> f32 {
    rt.find("k").expect("k").0
}

/// Middle of the node after 0.1 s of a move by 100 points to the right.
fn moved_by(more: &[u8]) -> f32 {
    let root = |pad: f32| {
        let inner = keyed(more);
        read(&[&[1][..], &number(26, &[pad, 0.0, 0.0, 0.0]), &inner, &[0]].concat())
    };
    let mut rt = runtime(Win::new(9), (400.0, 100.0));
    show(&mut rt, root(0.0));
    for _ in 0..30 {
        rt.frame(1.0 / 60.0);
    }
    show(&mut rt, root(100.0));
    for _ in 0..6 {
        rt.frame(1.0 / 60.0);
    }
    x_of(&rt)
}

#[test]
fn a_node_moves_at_once_unless_it_has_a_motion() {
    assert_eq!(moved_by(&[]), 110.0);
    let linear = |delay: f32| [number(133, &[0.2, delay, 0.0, 0.0, 1.0, 1.0]), vec![0]].concat();
    let half = moved_by(&linear(0.0));
    assert!((55.0..=65.0).contains(&half), "{half}");
    assert_eq!(moved_by(&linear(0.5)), 10.0);
    let spring = moved_by(&number(130, &[0.4, 0.0]));
    assert!((20.0..105.0).contains(&spring), "{spring}");
}

/// What is in a node goes with it, although it has no motion of its own.
#[test]
fn a_child_stays_in_its_moving_parent() {
    let root = |pad: f32| {
        let child = [&[3, 80, 1, 0, 0, 0, b'c'][..], &number(16, &[10.0]), &number(17, &[10.0]), &[0]].concat();
        let parent = keyed(&[number(133, &[0.2, 0.0, 0.0, 0.0, 1.0, 1.0]), vec![0], child].concat());
        read(&[&[1][..], &number(26, &[pad, 0.0, 0.0, 0.0]), &parent, &[0]].concat())
    };
    let mut rt = runtime(Win::new(9), (400.0, 100.0));
    show(&mut rt, root(0.0));
    show(&mut rt, root(100.0));
    for _ in 0..6 {
        rt.frame(1.0 / 60.0);
        let child = rt.find("c").expect("c").0;
        assert!((x_of(&rt) - child - 5.0).abs() < 1.0, "{} {child}", x_of(&rt));
    }
}

#[test]
fn a_press_that_moves_an_overlay_is_no_press() {
    let moves: Arc<Mutex<Vec<(f32, f32, bool)>>> = Arc::default();
    let mut win = Win::new(7);
    let kept = moves.clone();
    win.mover = Some(Arc::new(move |_, to, done| lock(&kept).push((to.at.0, to.at.1, done))));
    let mut rt = runtime(win, (200.0, 100.0));
    rt.set_window_origin((300.0, 200.0));
    show(&mut rt, read(&keyed(&[&[113, 90][..], &7u64.to_le_bytes()].concat())));
    let presses = || lock(&crate::bridge().events).queue.iter().filter(|e| e[..5] == [1, 7, 0, 0, 0]).count();

    let (x, y) = rt.find("k").unwrap();
    let mut press = |dx: f32| {
        rt.pointer_move(x, y);
        rt.pointer_down(x, y);
        rt.frame(0.016);
        std::thread::sleep(DRAG_PACE);
        rt.pointer_move(x + dx, y);
        rt.frame(0.016);
        rt.pointer_up(x + dx, y);
        rt.frame(0.016);
    };
    press(3.0);
    assert_eq!((presses(), lock(&moves).len()), (1, 0));
    press(40.0);
    assert_eq!(presses(), 1);
    assert_eq!(lock(&moves).last(), Some(&(340.0, 200.0, true)));
    std::thread::sleep(Duration::from_millis(120));
    press(0.0);
    assert_eq!(presses(), 2);
}

/// Under some compositors the pointer is told relative to the overlay, which has moved meanwhile.
#[test]
fn a_drag_told_relative_to_the_overlay_adds_up() {
    let last: Arc<Mutex<(f32, f32)>> = Arc::default();
    let mut win = Win::new(8);
    let kept = last.clone();
    win.mover = Some(Arc::new(move |_, to, _| *lock(&kept) = to.at));
    win.drags = Drags::Here;
    let mut rt = runtime(win, (200.0, 100.0));
    rt.set_window_origin((300.0, 200.0));
    show(&mut rt, read(&keyed(&[113])));
    let (x, y) = rt.find("k").unwrap();
    rt.pointer_move(x, y);
    rt.pointer_down(x, y);
    rt.frame(0.016);
    for _ in 0..4 {
        std::thread::sleep(DRAG_PACE);
        rt.pointer_move(x + 10.0, y);
        rt.frame(0.016);
        rt.pointer_move(x, y); // the overlay has followed
        rt.frame(0.016);
    }
    rt.pointer_up(x, y);
    rt.frame(0.016);
    assert_eq!(*lock(&last), (340.0, 200.0));
}

/// The same loop in every tree must not take new memory each time.
#[test]
fn equal_loops_share_their_frames() {
    let make = |to: f32| swing(1.9, [0.42, 0.0, 0.58, 1.0], [0.55, 0.96, 0.0, 0.0], [to, 1.05, 0.0, 0.0]);
    assert!(std::ptr::eq(make(1.0), make(1.0)));
    assert!(!std::ptr::eq(make(1.0), make(0.9)));
    assert_eq!(make(1.0)[1].scale, 1.05);
}

/// A key can come after the tree that drops the field and before the next picture.
#[test]
fn typing_into_a_field_that_has_just_gone_is_lost_and_harms_nothing() {
    for secure in [&[][..], &[151]] {
        let size = [number(16, &[80.0]), number(17, &[30.0])].concat();
        let field = [&[7, 0, 0, 0, 0, 80, 1, 0, 0, 0, b'k'][..], &size, secure, &[0]].concat();
        let mut rt = runtime(Win::new(9), (200.0, 100.0));
        show(&mut rt, read(&[&[1][..], &field, &[0]].concat()));
        let (x, y) = rt.find("k").unwrap();
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.016);
        let letter = || KeyEvent { key: Key::Text("a".into()), mods: Mods::NONE };
        rt.key(letter());
        rt.frame(0.016);
        rt.update(|w, _| assert_eq!(w.text_of("k"), "a"));
        rt.frame(0.016);
        let without = read(&[1, 0]);
        rt.update(move |w, tx| w.set_tree(2, false, without, tx));
        rt.key(letter());
        rt.frame(0.016);
        // It starts afresh when it comes back.
        let again = read(&[&[1][..], &field, &[0]].concat());
        rt.update(move |w, tx| {
            w.set_tree(3, false, again, tx);
            assert_eq!(w.text_of("k"), "")
        });
        rt.frame(0.016);
    }
}
