//! What is left of a program whose X server goes away: `rb_next_event` says that the UI has ended,
//! and the other threads have time to save before Xlib ends the process. Linux with Xvfb; elsewhere
//! it does nothing. Not a usual test, because the UI wants the main thread and the process ends.
fn main() {
    #[cfg(target_os = "linux")]
    linux::main()
}

#[cfg(target_os = "linux")]
mod linux {
    use std::io::{BufRead, BufReader, Read};
    use std::process::{Child, Command, Stdio};
    use std::time::{Duration, Instant};

    /// Set for the program under test, to `quit` or `silent`.
    const ROLE: &str = "LOST_SERVER_ROLE";

    pub fn main() {
        match std::env::var(ROLE) {
            Ok(role) => program(role == "quit"),
            Err(_) => {
                let quit = lose_server("quit");
                assert!((3.0..4.5).contains(&quit), "`quit` after 3 s ends it, not {quit} s");
                let silent = lose_server("silent");
                assert!((4.5..8.0).contains(&silent), "without `quit` 5 s are the limit, not {silent} s");
                println!("lost_server: ok, {quit:.1} s with quit and {silent:.1} s without");
            }
        }
    }

    struct Running(Child);
    impl Drop for Running {
        fn drop(&mut self) {
            let _ = self.0.kill();
            let _ = self.0.wait();
        }
    }

    /// Seconds from the loss to the end of the program.
    fn lose_server(role: &str) -> f32 {
        let server =
            Command::new("Xvfb").args(["-displayfd", "1"]).stdout(Stdio::piped()).stderr(Stdio::null()).spawn();
        let mut server = Running(server.expect("this test needs Xvfb"));
        let mut number = String::new();
        BufReader::new(server.0.stdout.take().unwrap()).read_line(&mut number).unwrap();
        let program = Command::new(std::env::current_exe().unwrap())
            .env(ROLE, role)
            .env("DISPLAY", format!(":{}", number.trim()))
            .env_remove("WAYLAND_DISPLAY")
            // So GLib starts a bus that ends with this server, at which it sends SIGTERM.
            .env_remove("DBUS_SESSION_BUS_ADDRESS")
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn();
        let mut program = Running(program.unwrap());
        let mut said = BufReader::new(program.0.stdout.take().unwrap()).lines().map(Result::unwrap);
        assert_eq!(said.next().as_deref(), Some("shown"));
        drop(server);
        let lost = Instant::now();
        assert_eq!(said.next().as_deref(), Some("ended"));
        assert!(lost.elapsed() < Duration::from_secs(2), "the end was told after {:?}", lost.elapsed());
        let mut ticks = 0;
        for line in said {
            assert_eq!(line, "saving");
            ticks += 1;
        }
        assert!(ticks >= 30, "the other threads had {ticks} tenths of a second");
        let code = program.0.wait().unwrap();
        let took = lost.elapsed().as_secs_f32();
        let mut why = String::new();
        program.0.stderr.take().unwrap().read_to_string(&mut why).unwrap();
        assert!(why.contains("runebridge: the connection to the X server is lost"), "{code}: {why}");
        took
    }

    fn submit(batch: &[u8]) {
        assert_eq!(unsafe { runebridge::rb_submit(batch.as_ptr(), batch.len()) }, 0);
    }

    fn text(b: &mut Vec<u8>, t: &str) {
        b.extend((t.len() as u32).to_le_bytes());
        b.extend(t.as_bytes())
    }

    /// Shows a window and hears of its end; then saves for 3 s and says `quit`, or saves for ever.
    fn program(quits: bool) {
        let saver = std::thread::spawn(move || {
            let mut b = vec![1, 1, 0, 0, 0, 0];
            text(&mut b, "Window");
            [200f32, 100.0, 0.0, 0.0].iter().for_each(|v| b.extend(v.to_le_bytes()));
            b.extend([0, 0, 0, 0, 3]); // flags; in the middle
            b.extend([0; 17]);
            submit(&b);
            let mut event = [0; 4096];
            let mut next = || unsafe { runebridge::rb_next_event(event.as_mut_ptr(), event.len(), 20_000) };
            next();
            // It is on the screen for a while: input methods, for which Rune uses Xlib, start late.
            std::thread::sleep(Duration::from_secs(1));
            println!("shown");
            while next() > 0 {}
            println!("ended");
            let mut tick = 0;
            loop {
                println!("saving");
                if tick == 30 && quits {
                    submit(&[57]);
                }
                tick += 1;
                std::thread::sleep(Duration::from_millis(100));
            }
        });
        let mut o = runebridge::rb_abi_version().to_le_bytes().to_vec();
        o.extend([0; 3]);
        for name in ["com.example.lost", "Lost", "", ""] {
            text(&mut o, name)
        }
        o.extend([0; 4]);
        let code = unsafe { runebridge::rb_run(o.as_ptr(), o.len()) };
        eprintln!("rb_run {code}");
        saver.join().unwrap();
        std::process::exit(code);
    }
}
