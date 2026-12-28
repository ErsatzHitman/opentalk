//! What is left of a program whose X server goes away: `rb_next_event` says that the UI has ended,
//! and the other threads have time to save before Xlib ends the process. Linux with Xvfb; elsewhere
//! it does nothing. Not a usual test, because the UI wants the main thread and the process ends.
mod common;

fn main() {
    #[cfg(target_os = "linux")]
    linux::main()
}

#[cfg(target_os = "linux")]
mod linux {
    use super::common::*;
    use std::io::{BufRead, BufReader, Read};
    use std::process::Stdio;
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

    /// Seconds from the loss to the end of the program.
    fn lose_server(role: &str) -> f32 {
        let (server, display) = server();
        let program = again(ROLE, role, &display).stdout(Stdio::piped()).stderr(Stdio::piped()).spawn();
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

    /// Shows a window and hears of its end; then saves for 3 s and says `quit`, or saves for ever.
    fn program(quits: bool) {
        let saver = std::thread::spawn(move || {
            submit(&open(1, 0, "Window", (200.0, 100.0), 0));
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
        let code = run();
        eprintln!("rb_run {code}");
        saver.join().unwrap();
        std::process::exit(code);
    }
}
