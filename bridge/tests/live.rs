//! Windows on a real X server: what the headless runner cannot show. Linux with Xvfb and xdotool;
//! elsewhere it does nothing. Not a usual test, because the UI wants the main thread.
mod common;

fn main() {
    #[cfg(target_os = "linux")]
    linux::main()
}

#[cfg(target_os = "linux")]
mod linux {
    use super::common::*;
    use std::ffi::{CStr, c_char, c_int, c_long, c_void};
    use std::process::{Command, Stdio};
    use std::time::{Duration, Instant};

    /// Set for the program under test, to the name of what it does.
    const ROLE: &str = "LIVE_ROLE";
    const ROLES: [(&str, fn()); 7] = [
        ("closed by the user", closed_by_the_user),
        ("closed and opened in one go", closed_and_opened_in_one_go),
        ("height of the content", height_of_the_content),
        ("shortcut", shortcut),
        ("keys", keys),
        ("what shows through", what_shows_through),
        (NO_DRIVER, without_a_driver),
    ];

    /// Its program gets a list of Vulkan drivers that is empty.
    const NO_DRIVER: &str = "without a graphics driver";

    pub fn main() {
        if let Ok(role) = std::env::var(ROLE) {
            if role == "mute" {
                std::process::exit(mute())
            }
            let (_, script) = ROLES.iter().find(|r| r.0 == role).expect("a role");
            let script = std::thread::spawn(move || {
                let went = std::panic::catch_unwind(script).is_ok();
                submit(&[57]);
                went
            });
            let code = run();
            std::process::exit(if script.join().unwrap() { code } else { 9 })
        }
        for (role, _) in ROLES {
            let (_server, display) = server();
            let mut program = again(ROLE, role, &display);
            if role == NO_DRIVER {
                program.env("VK_DRIVER_FILES", "/nowhere").env("VK_ICD_FILENAMES", "/nowhere");
            }
            let done = program.output().unwrap();
            assert!(done.status.success(), "{role}: {}: {}", done.status, String::from_utf8_lossy(&done.stderr));
            println!("live: {role}: ok");
        }
        // Standard error is a pipe that nobody reads any more.
        let mut program = Running(again(ROLE, "mute", "").stderr(Stdio::piped()).spawn().unwrap());
        drop(program.0.stderr.take());
        let status = program.0.wait().unwrap();
        assert_eq!(status.code(), Some(2), "a program without standard error: {status}");
        println!("live: without standard error: ok");
    }

    /// Bad options: `rb_run` has something to say.
    fn mute() -> i32 {
        std::thread::sleep(Duration::from_millis(200));
        unsafe { runebridge::rb_run([9u8; 4].as_ptr(), 4) }
    }

    fn xdotool(args: &[&str]) {
        let done = Command::new("xdotool").args(args).status().expect("this test needs xdotool");
        assert!(done.success(), "xdotool {args:?}");
    }

    /// What a window manager sends when the user presses the cross in the title bar.
    fn press_close(title: &str) {
        let search = ["search", "--sync", "--onlyvisible", "--name", title];
        let found = Command::new("xdotool").args(search).output().expect("this test needs xdotool");
        let window: c_long = String::from_utf8(found.stdout).unwrap().trim().parse().unwrap();
        // SAFETY: Xlib's own signatures; `event` is as large as an `XEvent` and laid out as an
        // `XClientMessageEvent`.
        unsafe {
            let lib = libc::dlopen(c"libX11.so.6".as_ptr(), libc::RTLD_NOW);
            let call = |name: &CStr| libc::dlsym(lib, name.as_ptr());
            let open: unsafe extern "C" fn(*const c_char) -> *mut c_void = std::mem::transmute(call(c"XOpenDisplay"));
            let atom: unsafe extern "C" fn(*mut c_void, *const c_char, c_int) -> c_long =
                std::mem::transmute(call(c"XInternAtom"));
            let send: unsafe extern "C" fn(*mut c_void, c_long, c_int, c_long, *mut c_long) -> c_int =
                std::mem::transmute(call(c"XSendEvent"));
            let close: unsafe extern "C" fn(*mut c_void) -> c_int = std::mem::transmute(call(c"XCloseDisplay"));
            let display = open(std::ptr::null());
            let mut event: [c_long; 24] = [0; 24];
            event[0] = 33; // ClientMessage
            event[4] = window;
            event[5] = atom(display, c"WM_PROTOCOLS".as_ptr(), 0);
            event[6] = 32; // bits in each of the words that follow
            event[7] = atom(display, c"WM_DELETE_WINDOW".as_ptr(), 0);
            assert!(send(display, window, 0, 0, event.as_mut_ptr()) != 0);
            close(display);
        }
    }

    /// Events up to the first that is `want`, which is the last of them.
    fn until(what: &str, want: impl Fn(&[u8]) -> bool) -> Vec<Vec<u8>> {
        let (mut all, begun) = (Vec::new(), Instant::now());
        while begun.elapsed() < Duration::from_secs(10) {
            if let Some(e) = next(500) {
                all.push(e);
                if want(all.last().unwrap()) {
                    return all;
                }
            }
        }
        panic!("no event says: {what}; there were {all:?}")
    }

    fn command(number: u8, win: u32, rest: &[u8]) -> Vec<u8> {
        [&[number][..], &win.to_le_bytes(), rest].concat()
    }

    /// The event `number` of this window with this first byte of its own.
    fn is(e: &[u8], number: u8, win: u32, first: u8) -> bool {
        e[0] == number && e[1..5] == win.to_le_bytes() && e[13] == first
    }

    fn closed_by_the_user() {
        let window = open(1, 0, "Window", (200.0, 100.0), 0);
        submit(&window);
        until("size", |e| e[0] == 21);
        for _ in 0..2 {
            press_close("^Window$");
            until("closed", |e| is(e, 20, 1, 0));
            submit(&window);
            let seen = until("shown again", |e| is(e, 20, 1, 1) || e[0] == 91);
            assert_eq!(seen.last().unwrap()[0], 20, "it cannot be opened again");
            until("size", |e| e[0] == 21);
        }
        // Closed and opened in one go: the end of the first is not the end of the second.
        submit(&[command(5, 1, &[]), window].concat());
        until("size", |e| e[0] == 21);
        std::thread::sleep(Duration::from_millis(500));
        submit(&command(4, 1, &[]));
        let seen = until("hidden", |e| is(e, 20, 1, 2) || e[0] == 91);
        assert_eq!(seen.last().unwrap()[0], 20, "the new window was forgotten");
        // What is not there is said, as in the headless runner.
        for number in [4, 5] {
            submit(&command(number, 77, &[]));
            until("no window 77", |e| e[0] == 91 && e.ends_with(b"no window 77"));
        }
    }

    /// The same number may be used again at once, also for an overlay.
    fn closed_and_opened_in_one_go() {
        let overlay = open(3, 1, "", (200.0, 100.0), 0);
        submit(&overlay);
        until("placed", |e| e[0] == 24);
        for _ in 0..3 {
            submit(&[command(5, 3, &[]), overlay.clone()].concat());
            until("closed", |e| is(e, 20, 3, 0));
            until("placed", |e| e[0] == 24);
        }
        // Losing the keys at its end is not told: by then the number may be another's.
        const KEYS: u32 = 128;
        submit(&[open(4, 1, "", (200.0, 100.0), KEYS), command(3, 4, &[1])].concat());
        until("has keys", |e| is(e, 20, 4, 3));
        submit(&command(5, 4, &[]));
        until("closed", |e| is(e, 20, 4, 0));
        while let Some(e) = next(500) {
            assert_ne!(e[1], 4, "{e:?} after the end");
        }
    }

    /// An overlay as high as its content keeps that height when it is moved.
    fn height_of_the_content() {
        const FIT_HEIGHT: u32 = 512;
        let mut b = open(2, 1, "", (200.0, 300.0), FIT_HEIGHT);
        b.extend(command(2, 2, &[1, 0, 0, 0, 0, 3, 17]));
        floats(&mut b, &[80.0]);
        b.push(0);
        submit(&b);
        let height = |e: &[u8]| (e[0] == 21).then(|| f32::from_le_bytes(e[17..21].try_into().unwrap()));
        until("80 high", |e| height(e) == Some(80.0));
        until("placed", |e| e[0] == 24);
        let mut b = command(6, 2, &[1]);
        floats(&mut b, &[50.0, 60.0, 0.0, 0.0]);
        b.push(0);
        submit(&b);
        let at = |e: &[u8]| (e[0] == 24).then(|| f32::from_le_bytes(e[17..21].try_into().unwrap()));
        let seen = until("moved", |e| at(e) == Some(50.0));
        let heights: Vec<f32> = seen.iter().filter_map(|e| height(e)).collect();
        assert!(heights.iter().all(|h| *h == 80.0), "{heights:?}");
    }

    fn without_a_driver() {
        submit(&open(1, 1, "", (200.0, 100.0), 0));
        let seen = until("cannot show it", |e| e[0] == 23);
        let why = String::from_utf8_lossy(&seen.last().unwrap()[17..]).into_owned();
        assert!(why.starts_with("there is no graphics driver that works here"), "{}", why.replace('"', ""));
    }

    /// As a compositor does it: the selection belongs to a window, until the process ends.
    fn compose() {
        // SAFETY: Xlib's own signatures; the connection stays open.
        unsafe {
            let lib = libc::dlopen(c"libX11.so.6".as_ptr(), libc::RTLD_NOW);
            let call = |name: &CStr| libc::dlsym(lib, name.as_ptr());
            let open: unsafe extern "C" fn(*const c_char) -> *mut c_void = std::mem::transmute(call(c"XOpenDisplay"));
            let atom: unsafe extern "C" fn(*mut c_void, *const c_char, c_int) -> c_long =
                std::mem::transmute(call(c"XInternAtom"));
            let root: unsafe extern "C" fn(*mut c_void) -> c_long = std::mem::transmute(call(c"XDefaultRootWindow"));
            type Create =
                unsafe extern "C" fn(*mut c_void, c_long, c_int, c_int, u32, u32, u32, c_long, c_long) -> c_long;
            let create: Create = std::mem::transmute(call(c"XCreateSimpleWindow"));
            let own: unsafe extern "C" fn(*mut c_void, c_long, c_long, c_long) -> c_int =
                std::mem::transmute(call(c"XSetSelectionOwner"));
            let sync: unsafe extern "C" fn(*mut c_void, c_int) -> c_int = std::mem::transmute(call(c"XSync"));
            let display = open(std::ptr::null());
            let window = create(display, root(display), 0, 0, 1, 1, 0, 0, 0);
            own(display, atom(display, c"_NET_WM_CM_S0".as_ptr(), 0), window, 0);
            sync(display, 0);
        }
    }

    /// Without a compositor what an overlay does not paint is black, and the app must know.
    fn what_shows_through() {
        let overlay = |e: &[u8], able: u8| e[0] == 22 && e[1..5] == 1u32.to_le_bytes() && e[14] == able;
        submit(&open(1, 1, "", (200.0, 100.0), 0));
        until("nothing shows through", |e| overlay(e, 3));
        until("size", |e| e[0] == 21);
        compose();
        // It is asked for again with the commands, but not with each of them.
        std::thread::sleep(Duration::from_millis(2500));
        submit(&[52, 1, 0, 0, 0]);
        until("now it does", |e| overlay(e, 1));
    }

    fn hold(chord: &str) -> Vec<u8> {
        let mut b = command(42, 6, &[]);
        for t in [chord, "test", "Test"] {
            text(&mut b, t)
        }
        b
    }

    /// Given back while the system is still being asked for it, a shortcut must not come after all.
    fn shortcut() {
        submit(&open(1, 0, "Window", (200.0, 100.0), 0));
        until("size", |e| e[0] == 21);
        submit(&[hold("Ctrl+F9"), hold("")].concat());
        std::thread::sleep(Duration::from_secs(1));
        xdotool(&["key", "ctrl+F9"]);
        while let Some(e) = next(500) {
            assert!(e[0] != 34, "it was given back");
        }
        submit(&hold("Ctrl+F9"));
        std::thread::sleep(Duration::from_secs(1));
        xdotool(&["key", "ctrl+F9"]);
        until("down", |e| is(e, 34, 6, 1));
        until("up", |e| is(e, 34, 6, 0));
    }

    /// A field gets the keys as the desktop sends them, and each key that is held is told once.
    fn keys() {
        const EDIT: u8 = 6;
        const HAS_KEYS: u8 = 7;
        const KEY: u8 = 9;
        let mut b = open(1, 0, "Field", (200.0, 100.0), 0);
        b.extend(command(2, 1, &[1, 0, 0, 0, 0, 1, 98]));
        b.extend([98, 0, 0, 0, 0, 0, 0, 0, 0, 7]); // the page around it is told, as in the app
        text(&mut b, "one two");
        b.push(80);
        text(&mut b, "field");
        for (number, size) in [(16, 150.0), (17, 30.0)] {
            b.push(number);
            floats(&mut b, &[size])
        }
        b.push(152);
        for number in [95u8, 96] {
            b.push(number);
            b.extend([number, 0, 0, 0, 0, 0, 0, 0])
        }
        b.extend([0, 0]);
        b.extend(command(3, 1, &[1]));
        b.extend(command(9, 1, &[]));
        text(&mut b, "field");
        submit(&b);
        until("size", |e| e[0] == 21);
        // Nobody else gives the window the keys: there is no window manager.
        xdotool(&["search", "--sync", "--onlyvisible", "--name", "^Field$", "windowfocus", "--sync"]);
        until("the field has keys", |e| is(e, HAS_KEYS, 1, 1));
        let press = |chord: &str, held: u8, name: &str| {
            xdotool(&["key", chord]);
            let seen = until(name, |e| e[0] == KEY && e.ends_with(name.as_bytes()));
            assert_eq!(seen.last().unwrap()[13], held, "{chord}");
        };
        // A key that the field has no use for itself.
        press("shift+F8", 1, "F8");
        press("ctrl+F8", 2, "F8");
        press("alt+F8", 4, "F8");
        press("super+F8", 16, "F8");
        press("ctrl+j", 2, "cmd:j");
        xdotool(&["key", "ctrl+a"]);
        xdotool(&["key", "x"]);
        until("replaced", |e| e[0] == EDIT && e.ends_with(b"\x01\0\0\0x"));
        xdotool(&["key", "ctrl+z"]);
        until("undone", |e| e[0] == EDIT && e.ends_with(b"one two"));
        xdotool(&["key", "End"]); // the undone text is selected
        xdotool(&["key", "ctrl+BackSpace"]);
        until("a word less", |e| e[0] == EDIT && e.ends_with(b"one "));
    }
}
