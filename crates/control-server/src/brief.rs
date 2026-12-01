//! One-line summaries of what an agent said, for alerts on a watch.
//!
//! An `attention` event carries the agent's last message, up to 700 characters, and a watch
//! screen shows about [`BRIEF_MIN`] of them at a glance. When the message is longer, [`run`]
//! asks the judge's model for one short sentence ([`crate::stuck::complete_text`]: the Gemini
//! key or the Codex account set up for the stuck judge). The watch stream then sends it as a
//! `brief` event after the attention event. The judge already sends each session's last message
//! to that model, so the summary sends it nothing new. With no judge set up, nothing is sent,
//! and the phone shows a clip of the message instead.

use std::collections::HashMap;
use std::hash::{DefaultHasher, Hash, Hasher};
use std::sync::Mutex;

use wire::watch::{WatchAttention, WatchBrief};

use crate::app::App;

/// Messages up to this many characters go to the watch as they are, with no summary.
pub const BRIEF_MIN: usize = 140;
/// The longest summary, in characters. A longer answer is clipped.
const BRIEF_MAX: usize = 120;
/// How many summaries the cache keeps before it starts over.
const CACHE_MAX: usize = 256;

/// The summary prompt. The message itself is the user turn.
const SYSTEM: &str = "You shorten what a coding agent said when it stopped, so it fits a \
notification on a smartwatch. Write one plain sentence of at most 90 characters, in the \
language of the message, that tells the operator what the agent did or what it needs from \
them. Keep the names, numbers and questions that matter. Write no markdown, no quotes and no \
lead-in such as \"The agent says\".";

/// Summaries by message, so an attention event raised again for the same message costs no call.
#[derive(Default)]
pub struct Briefs {
    cache: Mutex<HashMap<u64, String>>,
}

impl Briefs {
    fn get(&self, key: u64) -> Option<String> {
        self.cache.lock().unwrap().get(&key).cloned()
    }

    fn put(&self, key: u64, brief: String) {
        let mut cache = self.cache.lock().unwrap();
        if cache.len() >= CACHE_MAX {
            cache.clear();
        }
        cache.insert(key, brief);
    }
}

/// Whether `text` is too long to show on a watch as it is.
pub fn wanted(text: &str) -> bool {
    text.trim().chars().count() > BRIEF_MIN
}

/// The model's answer as one plain line of at most [`BRIEF_MAX`] characters: its first
/// non-empty line, without a list marker, markdown emphasis, code ticks or wrapping quotes.
/// `None` when nothing is left.
pub fn tidy(answer: &str) -> Option<String> {
    let mut line = answer.lines().map(str::trim).find(|l| !l.is_empty())?;
    while let Some(rest) = strip_marker(line) {
        line = rest;
    }
    let plain = line.replace("**", "").replace('`', "");
    let plain = plain
        .trim()
        .trim_matches(|c| matches!(c, '"' | '\'' | '\u{201C}' | '\u{201D}'))
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    if plain.is_empty() {
        return None;
    }
    Some(crate::watch::clip(&plain, BRIEF_MAX))
}

/// `line` after one leading list, quote or heading marker, when one is there. A marker counts
/// only before whitespace or the line's end, so "-5 tests" keeps its minus.
fn strip_marker(line: &str) -> Option<&str> {
    ["###", "##", "#", "-", "*", "\u{2022}", ">"]
        .iter()
        .find_map(|m| {
            let rest = line.strip_prefix(m)?;
            (rest.is_empty() || rest.starts_with(char::is_whitespace)).then(|| rest.trim_start())
        })
}

fn key(text: &str) -> u64 {
    let mut h = DefaultHasher::new();
    text.trim().hash(&mut h);
    h.finish()
}

/// Summarizes `event`'s last message and sends the `brief` event, when the message is too long
/// for a watch and the judge's model answers. [`crate::watch::run`] spawns one per attention
/// event that wants it.
pub async fn run(app: App, event: WatchAttention) {
    let Some(text) = event.last_said.filter(|t| wanted(t)) else {
        return;
    };
    let Some(brief) = summarize(&app, &text).await else {
        return;
    };
    app.watch.send_brief(&WatchBrief {
        id: event.id,
        at: event.at,
        brief,
    });
}

async fn summarize(app: &App, text: &str) -> Option<String> {
    let key = key(text);
    if let Some(hit) = app.watch.briefs.get(key) {
        return Some(hit);
    }
    let (backend, _, why) = crate::stuck::backend(app).await;
    let Some(backend) = backend else {
        tracing::debug!(%why, "no judge model for a watch brief");
        return None;
    };
    match crate::stuck::complete_text(&app.http, &backend, SYSTEM, text.trim()).await {
        Ok(answer) => {
            let brief = tidy(&answer)?;
            app.watch.briefs.put(key, brief.clone());
            Some(brief)
        }
        Err(e) => {
            tracing::debug!(error = %format!("{e:#}"), "watch brief failed");
            None
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_message_a_watch_can_show_needs_no_brief() {
        assert!(!wanted(&"a".repeat(BRIEF_MIN)));
        assert!(!wanted(&format!("  {}  \n", "a".repeat(BRIEF_MIN))));
        assert!(wanted(&"a".repeat(BRIEF_MIN + 1)));
        // Characters, not bytes: 140 accented letters are 280 bytes.
        assert!(!wanted(&"\u{e9}".repeat(BRIEF_MIN)));
    }

    #[test]
    fn the_answer_becomes_one_plain_line() {
        assert_eq!(
            tidy("Tests pass, PR ready.").as_deref(),
            Some("Tests pass, PR ready.")
        );
        assert_eq!(
            tidy("\n\n- Tests pass.\n- Second bullet").as_deref(),
            Some("Tests pass.")
        );
        assert_eq!(
            tidy("* **Fixed** the `auth` bug").as_deref(),
            Some("Fixed the auth bug")
        );
        assert_eq!(
            tidy("\"Needs your OK to push.\"").as_deref(),
            Some("Needs your OK to push.")
        );
        assert_eq!(
            tidy("\u{201C}Asks which port\u{201D}").as_deref(),
            Some("Asks which port")
        );
        assert_eq!(tidy("> # Done").as_deref(), Some("Done"));
        assert_eq!(
            tidy("Spaced   out\twords").as_deref(),
            Some("Spaced out words")
        );
        // A minus that starts a number is not a list marker.
        assert_eq!(
            tidy("-5 tests failing").as_deref(),
            Some("-5 tests failing")
        );
        assert_eq!(tidy("  \n \n"), None);
        assert_eq!(tidy("- "), None);
        assert_eq!(tidy("\"\""), None);
    }

    #[test]
    fn a_long_answer_is_clipped() {
        let brief = tidy(&"word ".repeat(60)).unwrap();
        assert_eq!(brief.chars().count(), BRIEF_MAX);
        assert!(brief.ends_with('\u{2026}'));
    }

    #[test]
    fn the_cache_starts_over_when_full() {
        let briefs = Briefs::default();
        for i in 0..CACHE_MAX as u64 {
            briefs.put(i, format!("b{i}"));
        }
        assert_eq!(briefs.get(0).as_deref(), Some("b0"));
        briefs.put(u64::MAX, "new".into());
        assert_eq!(briefs.get(0), None);
        assert_eq!(briefs.get(u64::MAX).as_deref(), Some("new"));
        // The key ignores the whitespace around a message.
        assert_eq!(key(" same\n"), key("same"));
    }
}
