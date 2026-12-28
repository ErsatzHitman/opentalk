//! Records how Rust's `str::to_lowercase` treats a capital sigma, as vectors for `app/kit`:
//!
//!     rustc -O tools/gen/sigma.rs -o /tmp/sigma && /tmp/sigma tests/vectors/unicode
//!
//! The rule needs two properties that `char` does not offer (Cased, Case_Ignorable), so they are read off the
//! results. Run it again when the Unicode version of the other `unicode.*` vectors changes.
use std::fmt::Write;

/// "A", the character, "Σ": final if the character is cased, or ignored so that "A" counts.
fn cased(c: char) -> bool {
    format!("{c}Σ").to_lowercase().ends_with('ς')
}

/// After "AΣ" an ignored character lets the "A" behind it decide.
fn ignorable(c: char) -> bool {
    !cased(c) && format!("AΣ{c}A").to_lowercase().contains('σ')
}

fn ranges(is: fn(char) -> bool) -> String {
    let mut found: Vec<(u32, u32)> = Vec::new();
    for c in (0..=0x10FFFF).filter_map(char::from_u32).filter(|c| is(*c)) {
        match found.last_mut() {
            Some(last) if last.1 + 1 == c as u32 => last.1 += 1,
            _ => found.push((c as u32, c as u32)),
        }
    }
    let list: Vec<String> = found.iter().map(|(a, b)| format!("[{a},{b}]")).collect();
    format!("[{}]", list.join(","))
}

fn quoted(s: &str) -> String {
    let mut out = String::from("\"");
    for c in s.chars() {
        match c {
            '"' | '\\' => { out.push('\\'); out.push(c) }
            c if c < ' ' => write!(out, "\\u{:04x}", c as u32).unwrap(),
            c => out.push(c),
        }
    }
    out + "\""
}

fn main() {
    let dir = std::env::args().nth(1).expect("the folder tests/vectors/unicode");
    let classes = format!(
        "{{\"fn\":\"unicode.sigma_classes\",\"cases\":[\n{{\"in\":{{\"class\":\"cased\"}},\"out\":{}}},\n{{\"in\":{{\"class\":\"case_ignorable\"}},\"out\":{}}}\n]}}\n",
        ranges(cased), ranges(ignorable)
    );
    std::fs::write(format!("{dir}/unicode.sigma_classes.json"), classes).unwrap();

    // Letters, titlecase and modifier letters, marks, invisible and ignored signs, breaks, and much sigma
    let parts: Vec<char> = "ΣΣΣΣΑαςAzßIİDžʰªⓐꟸ𝐀中א1\u{301}\u{345}\u{200d}\u{ad}\u{fe0f}'’.:·_^¨, -\t\u{a0}😀".chars().collect();
    let mut state = 1u64;
    let mut draw = |n: usize| {
        state = state.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
        ((state >> 33) % n as u64) as usize
    };
    let mut cases: Vec<String> = Vec::new();
    while cases.len() < 800 {
        let s: String = (0..1 + draw(8)).map(|_| parts[draw(parts.len())]).collect();
        let case = format!("{{\"in\":{{\"s\":{}}},\"out\":{}}}", quoted(&s), quoted(&s.to_lowercase()));
        if s.contains('Σ') && !cases.contains(&case) { cases.push(case) }
    }
    std::fs::write(format!("{dir}/unicode.final_sigma.json"), format!("{{\"fn\":\"unicode.final_sigma\",\"cases\":[\n{}\n]}}\n", cases.join(",\n"))).unwrap();
}
