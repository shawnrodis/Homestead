//! "Send log": open a prefilled GitHub issue draft in the
//! browser. Nothing is uploaded by the app and no token is
//! involved — the user reads the draft, edits it, and submits
//! it (or closes the tab) themselves.
//!
//! The log rides in the issue URL, so it is kept to the newest
//! lines that fit a conservative URL budget, sanitized line by
//! line on the way in (the log is already sanitized at write
//! time; this is a second pass for anything pasted together
//! from several log files).

/// Whole-URL budget. GitHub and browsers accept more, but some
/// handler in the chain (rundll32, a browser, a proxy) gets
/// unhappy well before the theoretical limit; 6k is safe
/// everywhere and still holds dozens of log lines.
const MAX_URL_LEN: usize = 6000;

fn percent_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9'
            | b'-' | b'_' | b'.' | b'~' => out.push(b as char),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

fn issue_body(log_tail: &str, truncated: bool) -> String {
    let note = if truncated {
        " (newest lines only — the full log was too long for a link; \
         Copy diagnostics in the app grabs the newest ~24,000 chars)"
    } else {
        ""
    };
    format!(
        "{}\n\nWhat happened:\n\n\n---\nHomestead {} (build {})\nOS: {} {}\n\n\
         Diagnostics log{note}:\n```\n{log_tail}\n```\n",
        crate::crash::health_line(
            crate::crash::recent_error_count(log_tail.lines())),
        env!("CARGO_PKG_VERSION"),
        crate::crash::BUILD_STAMP,
        std::env::consts::OS,
        std::env::consts::ARCH,
    )
}

/// Copy-diagnostics budget: newest whole lines that fit in
/// ~24,000 characters, header included. Whole-log copies blew
/// past paste limits in chat/issue forms and buried the newest
/// lines; the tail is what diagnoses anything.
pub const COPY_MAX_CHARS: usize = 24_000;

/// Build the Copy diagnostics payload from `log` (callers put
/// the newest section last): every line re-sanitized (service
/// and brands sections come from files older builds wrote),
/// then the newest whole lines that fit COPY_MAX_CHARS under
/// the header. Returns (text, kept_lines, total_lines). A
/// single line longer than the whole budget keeps its tail.
pub fn copy_diagnostics_text(
    log: &str, timestamp: &str,
) -> (String, usize, usize) {
    let clean: Vec<String> = log.lines()
        .map(crate::hap::sanitize_log_line).collect();
    let total = clean.len();
    // Error counts per suffix, precomputed once: the header
    // is rebuilt at every kept-count step below.
    let mut suffix_errors = vec![0usize; total + 1];
    for i in (0..total).rev() {
        suffix_errors[i] = suffix_errors[i + 1]
            + crate::crash::recent_error_count(
                std::iter::once(clean[i].as_str()));
    }
    let header = |kept: usize| format!(
        "{}\nHomestead diagnostics (copied {timestamp}, newest {kept} of {total} lines)",
        crate::crash::health_line(
            suffix_errors[total.saturating_sub(kept.max(1))]));
    // Grow from the newest line backwards; header width moves
    // with the kept count's digits, so recompute each step.
    let mut kept = 0usize;
    let mut body_chars = 0usize;
    for line in clean.iter().rev() {
        let trial = kept + 1;
        let added = line.chars().count() + 1; // newline
        if header(trial).chars().count() + 1 + body_chars + added
            > COPY_MAX_CHARS {
            break;
        }
        kept = trial;
        body_chars += added;
    }
    if kept == 0 {
        if let Some(last) = clean.last() {
            // One over-long line: keep its tail, marked.
            let budget = COPY_MAX_CHARS
                .saturating_sub(header(1).chars().count() + 1);
            let tail: String = last.chars().rev()
                .take(budget.saturating_sub(1)).collect::<Vec<_>>()
                .into_iter().rev().collect();
            return (format!("{}\n\u{2026}{tail}", header(1)), 1, total);
        }
        return (header(0), 0, 0);
    }
    let body = clean[total - kept..].join("\n");
    (format!("{}\n{body}", header(kept)), kept, total)
}

/// Prefilled new-issue URL for this repo carrying the tail of
/// `log`. Guaranteed at most MAX_URL_LEN characters.
pub fn issue_url(log: &str) -> String {
    let title = format!("Log report (Homestead {})", env!("CARGO_PKG_VERSION"));
    let base = format!(
        "https://github.com/shawnrodis/Homestead/issues/new?title={}&body=",
        percent_encode(&title)
    );
    // Sanitize again, and defang code fences so a log line
    // cannot break out of the fenced block in the issue.
    let clean: Vec<String> = log
        .lines()
        .map(|l| crate::hap::sanitize_log_line(l).replace("```", "'''"))
        .collect();
    let clean = if clean.is_empty() {
        vec!["(log is empty)".to_string()]
    } else {
        clean
    };
    // Grow from the newest line backwards while the encoded
    // URL still fits; a single over-long line keeps its tail.
    let mut kept: Vec<&str> = Vec::new();
    let mut truncated = false;
    for line in clean.iter().rev() {
        let mut trial: Vec<&str> = vec![line.as_str()];
        trial.extend(kept.iter().copied());
        let url_len = base.len()
            + percent_encode(&issue_body(&trial.join("\n"), true)).len();
        if url_len <= MAX_URL_LEN {
            kept = trial;
        } else {
            truncated = true;
            if kept.is_empty() {
                // Even one line overflows: binary-search the
                // longest tail of it that fits.
                let mut lo = 0usize;
                let mut hi = line.len();
                while lo < hi {
                    let mid = (lo + hi + 1) / 2;
                    let start = line.len() - mid;
                    let start = (start..=line.len())
                        .find(|i| line.is_char_boundary(*i))
                        .unwrap_or(line.len());
                    let len = base.len()
                        + percent_encode(&issue_body(&line[start..], true)).len();
                    if len <= MAX_URL_LEN {
                        lo = mid;
                    } else {
                        hi = mid - 1;
                    }
                }
                let start = (line.len() - lo..=line.len())
                    .find(|i| line.is_char_boundary(*i))
                    .unwrap_or(line.len());
                return format!(
                    "{base}{}",
                    percent_encode(&issue_body(&line[start..], true))
                );
            }
            break;
        }
    }
    if kept.len() < clean.len() {
        truncated = true;
    }
    format!(
        "{base}{}",
        percent_encode(&issue_body(&kept.join("\n"), truncated))
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn url_stays_within_budget_and_keeps_newest_lines() {
        let log: String = (0..500)
            .map(|i| format!("12:00:{:02} event number {i} with some detail text", i % 60))
            .collect::<Vec<_>>()
            .join("\n");
        let url = issue_url(&log);
        assert!(url.len() <= MAX_URL_LEN, "url is {} chars", url.len());
        assert!(url.starts_with(
            "https://github.com/shawnrodis/Homestead/issues/new?title="));
        // Newest line in, oldest out, truncation admitted.
        assert!(url.contains("event%20number%20499"));
        assert!(!url.contains("event%20number%200%20"));
        assert!(url.contains("newest%20lines%20only"));
    }

    #[test]
    fn short_log_is_kept_whole_without_truncation_note() {
        let url = issue_url("12:00:01 started\n12:00:02 ready");
        assert!(url.contains("started"));
        assert!(url.contains("ready"));
        assert!(!url.contains("newest%20lines%20only"));
    }

    #[test]
    fn secrets_and_addresses_are_redacted_again() {
        let url = issue_url(
            "login token=abc123 from 192.168.1.50 rtsp://user:pass@cam/stream1");
        assert!(!url.contains("abc123"));
        assert!(!url.contains("192.168"));
        assert!(!url.contains("pass%40cam"));
    }

    #[test]
    fn one_huge_line_keeps_its_tail() {
        let log = format!("{}TAIL-MARKER", "x".repeat(50_000));
        let url = issue_url(&log);
        assert!(url.len() <= MAX_URL_LEN);
        assert!(url.contains("TAIL-MARKER"));
    }

    #[test]
    fn empty_log_still_opens_a_draft() {
        let url = issue_url("");
        assert!(url.contains("log%20is%20empty"));
    }

    #[test]
    fn copy_keeps_newest_whole_lines_within_budget() {
        let log: String = (0..2000)
            .map(|i| format!("12:00:00 event number {i} with detail"))
            .collect::<Vec<_>>().join("\n");
        let (text, kept, total) =
            copy_diagnostics_text(&log, "2026-12-28 11:00:00");
        assert_eq!(total, 2000);
        assert!(kept < total && kept > 0);
        assert!(text.chars().count() <= COPY_MAX_CHARS,
            "copy is {} chars", text.chars().count());
        assert!(text.starts_with("health: app=Homestead "), "{text}");
        assert!(text.contains(
            "Homestead diagnostics (copied 2026-12-28 11:00:00, newest "));
        assert!(text.contains(&format!("newest {kept} of 2000 lines")));
        // Newest line in, oldest out, no partial lines.
        assert!(text.ends_with("event number 1999 with detail"));
        assert!(!text.contains("event number 0 with"));
        for line in text.lines().skip(2) {
            assert!(line.starts_with("12:00:00 event number "),
                "partial line: {line}");
        }
    }

    #[test]
    fn copy_short_log_keeps_everything_and_sanitizes() {
        let (text, kept, total) = copy_diagnostics_text(
            "peer 192.168.1.50 up\nhostname=DESKTOP-ABC ready",
            "2026-12-28 11:00:00");
        assert_eq!((kept, total), (2, 2));
        assert!(text.contains("newest 2 of 2 lines"));
        assert!(!text.contains("192.168"));
        assert!(!text.contains("DESKTOP-ABC"));
    }

    #[test]
    fn copy_one_huge_line_keeps_tail_within_budget() {
        let log = format!("{}TAIL-MARKER", "x".repeat(50_000));
        let (text, kept, total) =
            copy_diagnostics_text(&log, "2026-12-28 11:00:00");
        assert_eq!((kept, total), (1, 1));
        assert!(text.chars().count() <= COPY_MAX_CHARS);
        assert!(text.ends_with("TAIL-MARKER"));
    }
}
