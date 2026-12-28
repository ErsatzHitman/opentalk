//! `PROTOCOL.md` against the code: every line of its tables is built and read, and every number
//! that is not in them is refused.
use super::*;

const DOC: &str = include_str!("../../PROTOCOL.md");

/// Number, and the type and name of each part of the payload.
pub type Line = (u8, Vec<(&'static str, &'static str)>);

/// The table under a heading.
pub fn table(heading: &str) -> Vec<Line> {
    let from = DOC.find(&format!("\n{heading}\n")).unwrap_or_else(|| panic!("{heading}"));
    let part = &DOC[from + heading.len() + 2..];
    let part = &part[..part.find("\n#").unwrap_or(part.len())];
    part.lines().filter_map(line).collect()
}

fn line(l: &'static str) -> Option<Line> {
    let mut cells = l.strip_prefix('|')?.split('|').map(str::trim);
    let number = cells.next()?.parse().ok()?;
    let payload = cells.nth(1)?.trim_matches('`');
    let part = |p: &'static str| p.trim().split_once(' ').unwrap_or((p.trim(), ""));
    Some((number, if payload.is_empty() { vec![] } else { payload.split(',').map(part).collect() }))
}

/// Bytes of a value of this type. Names tell where only some values make sense. `n` is what a
/// plain number is.
pub fn value(o: &mut Vec<u8>, (kind, name): (&str, &str), n: f32) {
    let f = |o: &mut Vec<u8>, v: &[f32]| v.iter().for_each(|v| o.extend(v.to_le_bytes()));
    let s = |o: &mut Vec<u8>, t: &[u8]| {
        o.extend((t.len() as u32).to_le_bytes());
        o.extend(t)
    };
    const EASE: [f32; 4] = [0.2, 0.0, 0.0, 1.0];
    match (kind, name) {
        ("u8", _) => o.push(2),
        ("u32" | "i32", _) => o.extend(3u32.to_le_bytes()),
        ("u64", _) => o.extend(7u64.to_le_bytes()),
        ("color", _) => o.extend(0x336699CCu32.to_le_bytes()),
        ("f32", "period" | "delay") => f(o, &[1.5]),
        ("f32", "low" | "high") => f(o, &[0.5]),
        ("f32", _) => f(o, &[n]),
        ("f32*4", "x1 y1 x2 y2") => f(o, &EASE),
        ("f32*4", "from" | "to") => f(o, &[1.0, 1.05, 0.0, 0.0]),
        ("f32*4", _) => f(o, &[n; 4]),
        ("i32*4", _) => (0..4).for_each(|_| o.extend(5i32.to_le_bytes())),
        ("str", "role") => s(o, b"button"),
        ("str", "svg") => s(o, br#"<svg viewBox="0 0 8 8"><path d="M1 1h6v6z"/></svg>"#),
        ("str", _) => s(o, b"x"),
        ("bytes", "event") => s(o, &[1; HEAD]),
        ("bytes", _) => s(o, &[4]),
        ("spring", _) => f(o, &[0.3, 0.1]),
        ("curve", _) => {
            f(o, &[0.3, 0.1]);
            f(o, &EASE);
            o.push(1)
        }
        ("smooth", _) => {
            o.push(2);
            value(o, ("curve", ""), n)
        }
        ("stops", _) => {
            o.push(2);
            for at in [0.0, 1.0] {
                f(o, &[at]);
                value(o, ("color", ""), n)
            }
        }
        ("place", _) => {
            o.push(1);
            f(o, &[1.0; 4])
        }
        ("picture", _) => {
            o.extend([1, 0, 0, 0, 1, 0, 0, 0]);
            s(o, &[255; 4])
        }
        ("items", _) => {
            o.extend(1u32.to_le_bytes());
            o.extend(9u32.to_le_bytes());
            s(o, b"x");
            o.push(4)
        }
        ("node", _) => o.extend([3, 0]),
        other => panic!("PROTOCOL.md has a type this test does not know: {other:?}"),
    }
}

fn build((number, payload): &Line) -> Vec<u8> {
    let mut o = vec![*number];
    payload.iter().for_each(|p| value(&mut o, *p, 1.0));
    o
}

fn tree(body: &[u8]) -> Vec<u8> {
    let mut v = vec![2, 1, 0, 0, 0, 1, 0, 0, 0, 0];
    v.extend(body);
    v
}

/// A node with one property.
fn with_property(p: &[u8]) -> Vec<u8> {
    [&[3], p, &[0]].concat()
}

/// Every number from 0 to 255 once: read to its end when the table has it, else refused.
fn check(heading: &str, lines: &[Line], frame: impl Fn(&[u8]) -> Vec<u8>, ignore: &[u8]) {
    for number in 0..=255 {
        if ignore.contains(&number) {
            continue;
        }
        match lines.iter().find(|l| l.0 == number) {
            Some(l) => {
                let body = build(l);
                let read = batch(&frame(&body));
                assert!(read.is_ok(), "{heading} {number}: refused at {:?} of {body:?}", read.err());
                let cut = batch(&frame(&body[..body.len() - 1]));
                assert!(body.len() == 1 || cut.is_err(), "{heading} {number}: a byte too many in PROTOCOL.md");
            }
            None => assert!(
                batch(&frame(&[number])).is_err() && batch(&frame(&[&[number][..], &[0; 64]].concat())).is_err(),
                "{heading} {number} is not in PROTOCOL.md"
            ),
        }
    }
}

#[test]
fn the_tables_of_nodes_properties_and_commands_are_those_of_the_code() {
    let nodes = table("## Nodes");
    let node = |body: &[u8]| match body {
        [7, ..] => tree(&[body, &[80, 1, 0, 0, 0, b'k', 0]].concat()),
        _ => tree(&[body, &[0]].concat()),
    };
    check("node", &nodes, node, &[]);
    // Numbers below 16 are child nodes, and 0 ends the node.
    let below: Vec<u8> = (0..16).collect();
    check("property", &table("## Properties"), |p| tree(&with_property(p)), &below);
    let commands = [table("## Commands"), table("### Headless only")].concat();
    check("command", &commands, <[u8]>::to_vec, &[]);
    assert_eq!((nodes.len(), table("## Properties").len(), commands.len()), (9, 99, 44));
}

/// One event of each kind.
fn events() -> Vec<Ev> {
    let (win, token, x, y, w, h, on) = (3, 7, 1.0, 1.0, 1.0, 1.0, true);
    let t = || "x".to_string();
    vec![
        Ev::Press { win, token, clicks: 1 },
        Ev::Secondary { win, token, x, y },
        Ev::Hover { win, token, on },
        Ev::Drag { win, token, phase: 1, x, y, dx: x, dy: y, w, h },
        Ev::Submit { win, token, text: t() },
        Ev::Edit { win, token, text: t() },
        Ev::Focus { win, token, on },
        Ev::Escape { win, token },
        Ev::Key { win, token, name: t(), mods: 1 },
        Ev::Step { win, token, by: -1 },
        Ev::Visible { win, token, from: 1, to: 2 },
        Ev::Dismiss { win, token },
        Ev::Window { win, state: 1, note: t() },
        Ev::Geometry { win, w, h, scale: 2.0, x: -5, y: 5 },
        Ev::Able { win, able: Able::default() },
        Ev::OverlayFailed { win, why: t() },
        Ev::Place { win, display: 1, x, y, dragged: on },
        Ev::TrayActivate { rect: [1, 2, 3, 4] },
        Ev::MenuItem { win, id: 5 },
        Ev::TrayHost { shown: on },
        Ev::TrayFailed { why: t() },
        Ev::Shortcut { id: 1, down: on },
        Ev::ShortcutFailed { id: 1, why: t() },
        Ev::Clipboard { req: 1, text: Some(t()) },
        Ev::Displays { req: 1, json: t() },
        Ev::Theme { dark: on, reduced: on },
        Ev::OpenUrl { url: t() },
        Ev::Notification { id: t() },
        Ev::QuitRequested { session: on },
        Ev::Reopened { visible: on },
        Ev::Test { req: 1, ok: on, text: t() },
        Ev::Refused { at: 1, why: t() },
    ]
}

#[test]
fn the_table_of_events_is_that_of_the_code() {
    let lines = table("## Events");
    let mut written = Vec::new();
    for e in events() {
        let mut b = Vec::new();
        e.write(&mut b);
        let (_, payload) = lines.iter().find(|l| l.0 == b[0]).unwrap_or_else(|| panic!("{e:?} is not in PROTOCOL.md"));
        let mut expected = Vec::new();
        payload.iter().for_each(|p| value(&mut expected, *p, 1.0));
        assert_eq!(b.len(), HEAD + expected.len(), "{e:?}");
        written.push(b[0]);
    }
    assert_eq!(written, lines.iter().map(|l| l.0).collect::<Vec<_>>());
}

#[test]
fn the_version_in_the_text_is_that_of_the_code() {
    assert!(DOC.contains(&format!("\nVersion {ABI}. ")));
}

#[test]
fn refuses_what_it_does_not_know_and_says_where() {
    assert_eq!(batch(&tree(&[1, 200, 0])).err(), Some(11)); // unknown property
    assert_eq!(batch(&tree(&[1])).err(), Some(11)); // never closed
    assert_eq!(batch(&tree(&[7, 0, 0, 0, 0, 0])).err(), Some(15)); // a field without a key
    assert!(batch(&tree(&vec![1; 100_000])).is_err()); // too deep, no stack overflow
    let nan = [&[1, 16][..], &f32::NAN.to_le_bytes(), &[0]].concat();
    assert_eq!(batch(&tree(&nan)).err(), Some(12));
    assert!(batch(&tree(&[1, 2, 0, 0])).is_ok());
}

/// Rune asserts these ranges, and a failed assertion ends the UI.
#[test]
fn refuses_numbers_rune_would_stop_at() {
    let property = |op: u8, v: &[f32]| {
        let mut b = vec![op];
        v.iter().for_each(|v| b.extend(v.to_le_bytes()));
        batch(&tree(&with_property(&b))).is_ok()
    };
    assert!(property(52, &[1.0]) && !property(52, &[0.0])); // a period of nothing
    assert!(property(130, &[0.3, 0.5]) && !property(130, &[0.3, 1.0]) && !property(130, &[0.0, 0.5]));
    let look = [1.0, 1.0, 0.0, 0.0];
    let swing =
        |ease: [f32; 4], scale: f32| property(135, &[&[1.9, 0.0][..], &ease, &[1.0, scale, 0.0, 0.0], &look].concat());
    assert!(swing([0.42, 0.0, 0.58, 1.0], 0.96));
    assert!(!swing([-0.1, 0.0, 0.58, 1.0], 0.96)); // time would run backwards
    assert!(!swing([0.42, 0.0, 0.58, 1.0], -1.0));
}

#[test]
fn any_bytes_are_refused_or_read_and_never_panic() {
    let mut x = 0x9E3779B97F4A7C15u64;
    for n in 0..200_000usize {
        let mut b = Vec::with_capacity(n % 64);
        for _ in 0..n % 64 {
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            b.push(if x & 256 == 0 { (x >> 32) as u8 % 34 } else { x as u8 })
        }
        let _ = batch(&b);
        let _ = batch(&tree(&b));
        let _ = options(&b);
    }
}

#[test]
fn options_say_what_is_wrong() {
    let mut b = ABI.to_le_bytes().to_vec();
    b.extend([1, 0, 1]);
    for name in ["id", "Name", "", ""] {
        b.extend((name.len() as u32).to_le_bytes());
        b.extend(name.as_bytes());
    }
    b.extend(0u32.to_le_bytes());
    let o = options(&b).unwrap();
    assert!(o.headless && !o.accessory && o.x11_overlays && o.app_id == "id" && o.name == "Name");
    assert_eq!(options(&b[..9]).unwrap_err(), "the options for rb_run are wrong at byte 7");
    b[0] = 1;
    assert_eq!(options(&b).unwrap_err(), format!("this library speaks protocol {ABI}, the program 1"));
    assert_eq!(options(&[]).unwrap_err(), "rb_run needs options");
}
