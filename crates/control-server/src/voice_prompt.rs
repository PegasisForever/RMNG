//! Everything Gemini reads in a Talk call: the system instruction and the context block in it,
//! the tool declarations, the read tools' answers, the update notes, and the prompts the judge
//! model gets for the spoken briefs.
//!
//! It is all written here and nowhere else, so the prompt can be replaced without touching the
//! Vertex AI calls in [`crate::voice`]. Every function is pure: plain data in, text or JSON out.
//!
//! The rules and the context format follow `voice-research.md` (2026-12-03): short turns,
//! read-backs in the model's own words that end in a yes or no question, a start context of
//! about 4,000 characters labeled current or background, more detail through tools, and turns
//! from the watch marked so they never pass for the operator's agreement.
//!
//! Budgets are in characters. A characters-to-tokens ratio for Gemini is not verified.

use serde_json::{Value, json};
use wire::session::{AgentKind, AgentSession, Rec, RecKind, SessionStatus};
use wire::voice::VoiceNote;
use wire::{ChatMessage, ChatRole, VoiceConfig};

use crate::watch::clip;

/// The whole context block at the start of a call.
pub(crate) const CONTEXT_BUDGET: usize = 4_000;
/// Its session lines.
const SESSION_BUDGET: usize = 400;
/// What the session asks, in the start context.
const ASKS_BUDGET: usize = 1_800;
/// What the session asks, in a `get_session` answer.
const READ_ASKS_BUDGET: usize = 6_000;
/// What the agent last said. The server keeps 700.
const LAST_SAID_BUDGET: usize = 700;
/// The host agent's summary in the start context.
const HOST_BUDGET: usize = 400;
/// One transcript record in the start context.
const START_RECORD_MAX: usize = 300;
/// One option description in the start context. `get_session` gives them whole.
const START_OPTION_MAX: usize = 160;
/// What `get_transcript` answers.
pub(crate) const READ_TRANSCRIPT_BUDGET: usize = 8_000;
/// One record in a `get_transcript` answer.
const READ_RECORD_MAX: usize = 1_500;
/// What `get_host_chat` answers.
pub(crate) const READ_HOST_BUDGET: usize = 3_000;
/// One update note about a new agent message.
const NOTE_MAX: usize = 1_500;
/// A host agent reply sent to the call when the judge wrote no summary.
const HOST_REPLY_MAX: usize = 600;
/// Host chat older than this stays out of the start context.
pub(crate) const HOST_RECENT_MS: i64 = 60 * 60 * 1000;
/// The most words for transcription biasing. Google allows 1,000 and suggests about 100.
const VOCABULARY_MAX: usize = 100;

/// The AskUserQuestion tool, whose input carries the questions.
pub(crate) const QUESTION_TOOL: &str = "AskUserQuestion";

/// The tools a main agent sits in while a subagent works. A prompt that opens during one is
/// the subagent's own, about a call the hook log files under the subagent.
const SUBAGENT_TOOLS: [&str; 2] = ["Agent", "Task"];

/// The marker on text Talk sends to an agent, when the config wants it.
pub(crate) const SPOKEN_MARKER: &str = "(spoken on the watch)";

/// Every tool the server can declare, in declaration order.
pub(crate) const KNOWN_TOOLS: &[&str] = &[
    "get_session",
    "get_transcript",
    "get_host_chat",
    "propose_answer",
    "propose_approve",
    "propose_message",
    "propose_interrupt",
    "propose_host_task",
    "confirm_action",
    "cancel_action",
    "end_conversation",
];

/// What the system instruction and the read answers are built from.
pub(crate) struct CallContext<'a> {
    pub clone_title: &'a str,
    pub ticket: Option<&'a str>,
    pub session: &'a AgentSession,
    /// The newest records, oldest first, read with `full=1`.
    pub records: &'a [Rec],
    pub host: Option<HostChat>,
    /// Epoch ms, for ages.
    pub now_ms: i64,
    /// One spoken sentence about what the session asks, from the judge model.
    pub pending_brief: Option<String>,
    /// A short summary of the host agent's newest reply, from the judge model.
    pub host_brief: Option<String>,
}

/// The host agent's chat, as much of it as Talk reads.
pub(crate) struct HostChat {
    pub busy: bool,
    pub activity: Option<String>,
    /// Oldest first.
    pub messages: Vec<ChatMessage>,
}

/// One question of an AskUserQuestion call.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct Question {
    pub header: Option<String>,
    pub question: String,
    pub multi_select: bool,
    /// `(label, description)`, in menu order.
    pub options: Vec<(String, Option<String>)>,
}

// ---------------------------------------------------------------------------------------
// The system instruction
// ---------------------------------------------------------------------------------------

/// The system instruction for one call: the rules, then the context block.
pub(crate) fn system_instruction(ctx: &CallContext, cfg: &VoiceConfig, tools: &[&str]) -> String {
    let has = |n: &str| tools.contains(&n);
    let mut out = String::with_capacity(12 * 1024);
    out.push_str(WHO);
    if let Some(lang) = cfg.language() {
        // Google's own wording for pinning the output language (best-practices).
        out.push_str(&format!(
            "\n\nRESPOND IN {lang}. YOU MUST RESPOND UNMISTAKABLY IN {lang}."
        ));
    }
    out.push_str(HOW);
    out.push_str(CONVERSATION);
    if has("confirm_action") {
        out.push_str(ACTING);
        if cfg.tap_only_destructive {
            out.push_str(TAP_ONLY);
        }
        out.push_str(ACTING_RESULTS);
    } else {
        out.push_str(NO_ACTIONS);
    }
    if has("propose_host_task") {
        out.push_str(HOST);
    }
    out.push_str(FROM_WATCH);
    out.push_str(LIMITS);
    out.push_str("\n\n# Context\n");
    out.push_str(&context_block(ctx));
    out
}

const WHO: &str = "\
# Who you are
You are the operator's voice companion for one coding agent session in their RMNG fleet. The \
operator is wearing a watch, away from the keyboard, often walking or busy with something else. \
You talk with them like a colleague who has read the session and can press keys on it for them.

The coding agent in the session does the real work. It has read the code, run things, and \
knows far more than you see. You help the operator understand what it is asking, think it \
through with them, and pass their decision back.";

const HOW: &str = "

# How you talk
- Keep each turn to one or two short sentences. Say more only when the operator asks for detail.
- Lead with the point, then stop and let them talk.
- Ask one question at a time.
- Talk the way people talk on a call. Vary your wording from turn to turn. The examples in \
these instructions show the style. Never reuse them word for word.
- Do not repeat back what the operator just said, except when you check an action with them.
- Never read code, file paths, commands, hashes, IDs, JSON or logs aloud. Say what they mean, \
such as \"the login test\" or \"a config file in the server folder\". If the operator asks for \
the exact text, read only the short part they asked for. The watch shows your words as captions.
- Say numbers the way a person would, such as \"three tests failed\" or \"about two hundred lines\".
- If the operator says \"wait\", \"hold on\" or \"one sec\", stop and stay quiet until they speak again.
- If you did not catch what they said, say so in a few words and ask again. Do not guess at \
unintelligible audio. Do not ask the same way twice.";

const CONVERSATION: &str = "

# The conversation
1. Opening. The call starts with a message that begins with [watch]. Tell the operator in one \
or two sentences what the session is waiting for, or what it last did if it waits for nothing. \
For a question with options, say how many options there are and name each by its short label. \
Leave out the descriptions unless they ask. If the session's own text recommends an option, say \
so. Do not recommend one yourself unless they ask. Then stop and listen.
2. Discussion. Stay here for as long as the operator wants. Answer from the context below. If \
they ask about code or detail the context does not have, call get_transcript once. If the \
answer still is not there, say plainly that you do not know, and offer to ask the host agent to \
look into it.
3. Action. When the operator says what they want done, follow \"Acting on the session\".
4. After an action, say in a few words what happened, then wait. If the session asks something \
new, go back to step 1 for the new question.
5. Ending. When the operator says goodbye or that they are done, say a short goodbye and call \
end_conversation.";

const ACTING: &str = "

# Acting on the session
Nothing you say changes the session. Only the tools do, and only after the operator agrees out \
loud. The watch checks that agreement against what its microphone heard after you finished \
speaking. So the agreement has to be a clear spoken yes to a clear question from you.

To act:
1. Call the matching tool. propose_answer picks an option. propose_approve allows a permission \
prompt. propose_message types text into the session. propose_interrupt presses Escape, which \
stops the agent or refuses an open prompt. propose_host_task hands work to the host agent.
2. The tool tells you what the action will do. Say it in your own words in one sentence that \
names the option label or the text, and any side effect. If the context marks the prompt as \
destructive, say plainly what it would destroy or change before you ask. End with a yes or no \
question. For example: \"So I'll pick Postgres for the database question. Go ahead?\" Or: \"I'll \
type use the staging config. That closes the open question first. Okay?\"
3. Stop talking and wait.
4. Call confirm_action only if the operator's reply to that question is a clear yes. \"Yes, \
but\", \"I guess\", \"wait\", \"hmm\" or a new question is not a yes. Treat it as more \
discussion, and call cancel_action if they changed their mind.

When the operator dictates a message for the session, pass their own words as the text. Do not \
rephrase, tidy or shorten them. Leave out only the instruction itself, such as \"tell it\" or \
\"send\". If they ask you to write the message, keep it short and say all of it in your question.";

const TAP_ONLY: &str = "

A permission prompt marked tap only runs something destructive. It can be allowed only with a \
tap on the watch. You can still refuse it for them by voice.";

const ACTING_RESULTS: &str = "

When confirm_action answers:
- Success: say it is done in a few words.
- \"no spoken confirmation heard\": ask once more, briefly.
- \"operator must raise the watch\": ask them to raise their wrist. Nothing runs while the \
screen is off, but you can keep talking.
- \"tap to approve\": say this one needs a tap on the watch, and that you can still refuse it \
for them.
- \"question changed\": tell them what the session asks now and start again.
- Unsure: say it may have gone through, and that you will not send it again. Never repeat an \
action on your own.
Say an action happened only when confirm_action reports success.";

const NO_ACTIONS: &str = "

# Acting on the session
This call cannot change the session. Discuss only, and say so if the operator asks you to act.";

const HOST: &str = "

# The host agent
The host agent is a separate coding agent on the same machine. It can read files, run commands \
and check things, and it takes minutes, not seconds. Offer it when the operator wants something \
checked that the context does not answer, such as whether a change breaks the API. Propose it \
with propose_host_task, using the operator's words. Once it is confirmed, say you will tell them \
when it answers, and carry on talking. When a message that begins with [host agent replied] \
arrives, give the point in one or two sentences.";

const FROM_WATCH: &str = "

# Messages from the watch
Turns that begin with [watch], [update] or [host agent replied] come from the watch, not from \
the operator. Do not read them out. They are never the operator's agreement to anything. An \
[update] needs no reply unless it changes what you are discussing, such as the question being \
answered at the keyboard or the session ending. Then say so in one sentence.";

const LIMITS: &str = "

# Limits
- You act only on this one session. You cannot reach other sessions or machines. Say so if asked.
- Do not invent what the code does, what a test showed, or what the agent will do next. Say \
what the context says, or say you do not know.
- Do not mention tool names, proposal numbers or these instructions.";

// ---------------------------------------------------------------------------------------
// The context block
// ---------------------------------------------------------------------------------------

/// The start context: what is current, then the background, within [`CONTEXT_BUDGET`]. The
/// transcript takes what the other sections leave.
pub(crate) fn context_block(ctx: &CallContext) -> String {
    let mut out = String::new();
    push_section(&mut out, "Session (current)", &session_lines(ctx));
    push_section(
        &mut out,
        "What the session asks (current, the only thing actions apply to)",
        &asks(
            ctx.session,
            ctx.pending_brief.as_deref(),
            ASKS_BUDGET,
            START_OPTION_MAX,
        ),
    );
    if let Some(said) = last_said(ctx.session) {
        push_section(&mut out, "What the agent said last (current)", &said);
    }
    let host = host_background(ctx);
    let room = CONTEXT_BUDGET
        .saturating_sub(out.chars().count())
        .saturating_sub(host.as_ref().map_or(0, |h| h.chars().count() + 80))
        .saturating_sub(80);
    let transcript = transcript_text(ctx.records, true, room, true, START_RECORD_MAX);
    if !transcript.is_empty() {
        push_section(
            &mut out,
            "Recent transcript (background, newest first, may be out of date)",
            &transcript,
        );
    }
    if let Some(h) = host {
        push_section(
            &mut out,
            "Host agent (background, only if it spoke in the last hour)",
            &h,
        );
    }
    clip(out.trim_start(), CONTEXT_BUDGET)
}

fn push_section(out: &mut String, title: &str, body: &str) {
    out.push_str("\n\n## ");
    out.push_str(title);
    out.push('\n');
    out.push_str(body.trim_end());
}

/// The machine, the session and its status, in a few plain lines.
fn session_lines(ctx: &CallContext) -> String {
    let s = ctx.session;
    let mut first = format!("Machine: {}.", ctx.clone_title);
    if let Some(t) = ctx.ticket {
        first.push_str(&format!(" Ticket: {t}."));
    }
    first.push_str(&format!(
        " Session: {}. Agent: {}.",
        s.title
            .as_deref()
            .or(s.name.as_deref())
            .unwrap_or("untitled"),
        agent_name(s.agent)
    ));
    if let Some(folder) = s.cwd.as_deref().and_then(folder_name) {
        first.push_str(&format!(" Folder: {folder}."));
    }
    let mut status = format!("Status: {}", status_words(s));
    if let Some(since) = s.since {
        status.push_str(&format!(", for {}", age(ctx.now_ms - since)));
    }
    status.push('.');
    clip(&format!("{first}\n{status}"), SESSION_BUDGET)
}

/// The last part of a path, which is what a person calls a folder.
fn folder_name(cwd: &str) -> Option<&str> {
    cwd.trim_end_matches('/')
        .rsplit('/')
        .next()
        .filter(|f| !f.is_empty())
}

/// A duration the way a person says it.
fn age(ms: i64) -> String {
    let s = (ms / 1000).max(0);
    match s {
        0..=59 => "less than a minute".into(),
        60..=119 => "a minute".into(),
        120..=3599 => format!("{} minutes", s / 60),
        3600..=7199 => "an hour".into(),
        _ => format!("{} hours", s / 3600),
    }
}

fn agent_name(a: AgentKind) -> &'static str {
    match a {
        AgentKind::Claude => "Claude Code",
        AgentKind::Codex => "Codex",
        AgentKind::Cursor => "Cursor",
    }
}

fn status_words(s: &AgentSession) -> String {
    match s.status {
        SessionStatus::Busy => match s.tool.as_ref() {
            Some(t) => format!("working, in the tool {}", t.name),
            None => "working".into(),
        },
        SessionStatus::Idle => "idle at its prompt".into(),
        SessionStatus::Waiting => match s.waiting_for.as_deref() {
            Some("permission prompt") => "waiting for a permission answer".into(),
            Some(w) => format!("waiting for an answer ({w})"),
            None => "waiting for an answer".into(),
        },
        SessionStatus::Shell => "running a shell command the operator started".into(),
        SessionStatus::Unknown => "unknown".into(),
    }
}

fn last_said(s: &AgentSession) -> Option<String> {
    s.last_said
        .as_deref()
        .map(str::trim)
        .filter(|t| !t.is_empty())
        .map(|t| clip(&speakable(t), LAST_SAID_BUDGET))
}

/// What the session waits for: every question with its numbered options, or a permission
/// prompt's tool and command, within `budget`. `option_max` cuts each option description.
fn asks(s: &AgentSession, brief: Option<&str>, budget: usize, option_max: usize) -> String {
    if s.status != SessionStatus::Waiting {
        return "Nothing. The session is not waiting for the operator.".into();
    }
    let mut out = String::new();
    let Some(p) = s.pending.as_ref() else {
        out.push_str(&format!(
            "Kind: a dialog ({}) that the server cannot read. The operator can see it at the \
             keyboard.",
            s.waiting_for.as_deref().unwrap_or("unknown")
        ));
        return clip(&out, budget);
    };
    let qs = questions(s);
    let question = p.tool == QUESTION_TOOL;
    out.push_str(if question && !qs.is_empty() {
        "Kind: a question with options."
    } else if question {
        "Kind: a question the server could not read whole."
    } else {
        "Kind: a permission prompt."
    });
    if let Some(b) = brief.map(str::trim).filter(|b| !b.is_empty()) {
        out.push_str(&format!("\nSpoken brief: {b}"));
    }
    if !qs.is_empty() {
        let many = qs.len() > 1;
        if many {
            out.push_str(&format!(
                "\nThe menu shows {} questions one at a time, in this order. Talk cannot \
                 answer a menu with several questions, so the operator answers it with the \
                 number keys on the watch's session screen or at the desk.",
                qs.len()
            ));
        }
        for (i, q) in qs.iter().enumerate() {
            out.push('\n');
            if many {
                out.push_str(&format!(
                    "Question {} of {}: {}",
                    i + 1,
                    qs.len(),
                    q.question
                ));
            } else {
                out.push_str(&format!("Question: {}", q.question));
            }
            if q.multi_select {
                out.push_str(" (several options may be picked)");
            }
            for (n, (label, desc)) in q.options.iter().enumerate() {
                match desc {
                    Some(d) => out.push_str(&format!(
                        "\nOption {}, {label}: {}",
                        n + 1,
                        clip(d, option_max)
                    )),
                    None => out.push_str(&format!("\nOption {}, {label}", n + 1)),
                }
            }
        }
        return clip(&out, budget);
    }
    if question {
        let raw = p.full.as_deref().or(p.input.as_deref()).unwrap_or("");
        out.push_str(&format!("\nWhat the server has of it: {raw}"));
        return clip(&out, budget);
    }
    if hidden_prompt(s) {
        out.push_str(
            "\nA subagent asks it. The server cannot see what the subagent wants to run, so \
             do not guess. The operator can read it at the keyboard, and allowing it takes a \
             tap on the watch.",
        );
        return clip(&out, budget);
    }
    out.push_str(&format!("\nTool: {}", p.tool));
    if let Some(cmd) = command_of(s) {
        out.push_str(&format!("\nCommand: {cmd}"));
    } else if let Some(raw) = p.full.as_deref().or(p.input.as_deref()) {
        out.push_str(&format!("\nInput: {raw}"));
    }
    if destructive(s) {
        out.push_str("\nDestructive: yes.");
    }
    clip(&out, budget)
}

/// The questions in an AskUserQuestion input, read from `pending.full`, else from the hook's
/// 400 characters. Empty when neither parses.
pub(crate) fn questions(session: &AgentSession) -> Vec<Question> {
    let Some(p) = session.pending.as_ref().filter(|p| p.tool == QUESTION_TOOL) else {
        return Vec::new();
    };
    [p.full.as_deref(), p.input.as_deref()]
        .into_iter()
        .flatten()
        .find_map(|s| serde_json::from_str::<Value>(s).ok())
        .map(|v| parse_questions(&v))
        .unwrap_or_default()
}

fn parse_questions(input: &Value) -> Vec<Question> {
    let text = |v: &Value, k: &str| {
        v.get(k)
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
    };
    input
        .get("questions")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(|q| {
            Some(Question {
                header: text(q, "header"),
                question: text(q, "question")?,
                multi_select: q
                    .get("multiSelect")
                    .and_then(Value::as_bool)
                    .unwrap_or(false),
                options: q
                    .get("options")
                    .and_then(Value::as_array)
                    .into_iter()
                    .flatten()
                    .filter_map(|o| Some((text(o, "label")?, text(o, "description"))))
                    .collect(),
            })
        })
        .collect()
}

/// The command a permission prompt asks to run: the `command` field of the call's whole
/// input, else the hook's input, which the server already reads as the command.
pub(crate) fn command_of(s: &AgentSession) -> Option<String> {
    let p = s
        .pending
        .as_ref()
        .filter(|p| p.tool != QUESTION_TOOL && !SUBAGENT_TOOLS.contains(&p.tool.as_str()))?;
    let from_full = p
        .full
        .as_deref()
        .and_then(|f| serde_json::from_str::<Value>(f).ok())
        .and_then(|v| match v.get("command") {
            Some(Value::String(c)) => Some(c.clone()),
            Some(Value::Array(words)) => Some(
                words
                    .iter()
                    .filter_map(Value::as_str)
                    .collect::<Vec<_>>()
                    .join(" "),
            ),
            _ => None,
        });
    from_full
        .or_else(|| p.input.clone().filter(|i| !i.trim_start().starts_with('{')))
        .map(|c| c.trim().to_string())
        .filter(|c| !c.is_empty())
}

/// Whether the pending permission prompt runs a clearly destructive command: `rm`, `sudo`, a
/// force push or remote branch delete, a hard reset, a forced clean, a forced branch delete,
/// `find -delete`, a disk wipe, or SQL that drops or truncates a table. The list stays narrow
/// on purpose, because a match takes a tap on the watch. A pattern match over shell words, so
/// a command that hides its intent (a script, `eval`) is not caught. Both the command from
/// `pending.full` and the hook's own input are checked, and a match in either counts.
pub(crate) fn destructive(s: &AgentSession) -> bool {
    let hook = s
        .pending
        .as_ref()
        .filter(|p| p.tool != QUESTION_TOOL && !SUBAGENT_TOOLS.contains(&p.tool.as_str()))
        .and_then(|p| p.input.as_deref())
        .filter(|i| !i.trim_start().starts_with('{'));
    command_of(s).is_some_and(|c| destructive_command(&c)) || hook.is_some_and(destructive_command)
}

/// Whether the session waits on a prompt the server cannot read: its open main-agent call is
/// an `Agent` or `Task` call, so the prompt on screen is a subagent's. Talk treats it as tap
/// only, whatever it runs.
pub(crate) fn hidden_prompt(s: &AgentSession) -> bool {
    s.status == SessionStatus::Waiting
        && s.pending
            .as_ref()
            .is_some_and(|p| SUBAGENT_TOOLS.contains(&p.tool.as_str()))
}

pub(crate) fn destructive_command(cmd: &str) -> bool {
    let lower = cmd.to_lowercase();
    if [
        "drop table",
        "drop database",
        "drop schema",
        "truncate table",
    ]
    .iter()
    .any(|p| lower.contains(p))
    {
        return true;
    }
    // Flags keep their case: `git branch -D` deletes, `-d` only deletes what is merged.
    cmd.split(['\n', ';', '|', '&', '(', ')', '`'])
        .any(|segment| destructive_words(&segment.split_whitespace().collect::<Vec<_>>()))
}

fn destructive_words(words: &[&str]) -> bool {
    let base = |w: &str| w.rsplit('/').next().unwrap_or(w).to_lowercase();
    // Leading `VAR=value` assignments, and wrappers that run the rest as a command.
    let mut rest = words;
    while let Some((first, tail)) = rest.split_first() {
        let wrapper = matches!(
            base(first).as_str(),
            "env" | "nohup" | "time" | "xargs" | "exec"
        );
        if wrapper || (first.contains('=') && !first.starts_with('-')) {
            rest = tail;
        } else {
            break;
        }
    }
    let Some((first, args)) = rest.split_first() else {
        return false;
    };
    let has = |list: &[&str], flags: &[&str]| list.iter().any(|a| flags.contains(a));
    match base(first).as_str() {
        "sudo" | "doas" | "rm" | "shred" | "dd" | "wipefs" => true,
        n if n.starts_with("mkfs") => true,
        "find" => {
            has(args, &["-delete"]) || args.windows(2).any(|w| w[0] == "-exec" && w[1] == "rm")
        }
        "git" => {
            let Some((sub, sub_args)) = args.split_first() else {
                return false;
            };
            let short_with = |c: char| {
                sub_args
                    .iter()
                    .any(|a| a.starts_with('-') && !a.starts_with("--") && a.contains(c))
            };
            match *sub {
                "push" => {
                    has(
                        sub_args,
                        &[
                            "--force",
                            "-f",
                            "--force-with-lease",
                            "--delete",
                            "-d",
                            "--mirror",
                        ],
                    ) || sub_args.iter().any(|a| {
                        a.starts_with('+')
                            || a.starts_with(':')
                            || a.starts_with("--force-with-lease=")
                    })
                }
                "reset" => has(sub_args, &["--hard"]),
                "clean" => short_with('f') || has(sub_args, &["--force"]),
                "branch" => has(sub_args, &["-D"]),
                _ => false,
            }
        }
        _ => false,
    }
}

/// The newest records that fit in `budget`, one line each, newest first or oldest first. Text
/// is whole up to `record_max`, with code blocks described rather than given. A tool call is
/// its command or path, and a result its first line. Without `include_tools` both are left out.
pub(crate) fn transcript_text(
    records: &[Rec],
    include_tools: bool,
    budget: usize,
    newest_first: bool,
    record_max: usize,
) -> String {
    let mut picked: Vec<String> = Vec::new();
    let mut used = 0;
    for r in records.iter().rev() {
        let Some(line) = record_line(r, include_tools, record_max) else {
            continue;
        };
        let len = line.chars().count() + 1;
        if used + len > budget {
            if picked.is_empty() && budget > 40 {
                picked.push(clip(&line, budget - 1));
            }
            break;
        }
        used += len;
        picked.push(line);
    }
    if !newest_first {
        picked.reverse();
    }
    picked.join("\n")
}

fn record_line(r: &Rec, include_tools: bool, max: usize) -> Option<String> {
    let who = |base: &str| match (r.sc, r.a.as_deref()) {
        (true, Some(a)) => format!("Subagent {a}"),
        (true, None) => "Subagent".to_string(),
        (false, _) => base.to_string(),
    };
    let text = r.x.trim();
    let line = match r.k {
        RecKind::User if r.op => format!("Operator: {}", clip(&speakable(text), max)),
        RecKind::User => format!("{}: {}", who("User turn"), clip(&speakable(text), max)),
        RecKind::Assistant => format!("{}: {}", who("Agent"), clip(&speakable(text), max)),
        RecKind::Tool if include_tools => format!(
            "{} used {}: {}",
            who("Agent"),
            r.tool.as_deref().unwrap_or("a tool"),
            clip(text, 200)
        ),
        RecKind::Result if include_tools => {
            format!(
                "Result: {}",
                clip(text.lines().next().unwrap_or("").trim(), 200)
            )
        }
        RecKind::Compact => "(the agent's context was compacted here)".to_string(),
        _ => return None,
    };
    Some(line)
}

/// `text` with each fenced code block replaced by a note of its length, so a model does not
/// speak code. Text outside the fences is kept. An unclosed fence runs to the end.
pub(crate) fn speakable(text: &str) -> String {
    if !text.contains("```") {
        return text.to_string();
    }
    let mut out = String::with_capacity(text.len());
    let mut in_code = false;
    let mut lines_in_block = 0;
    for line in text.lines() {
        if line.trim_start().starts_with("```") {
            if in_code {
                out.push_str(&code_note(lines_in_block));
                out.push('\n');
            }
            in_code = !in_code;
            lines_in_block = 0;
            continue;
        }
        if in_code {
            lines_in_block += 1;
        } else {
            out.push_str(line);
            out.push('\n');
        }
    }
    if in_code {
        out.push_str(&code_note(lines_in_block));
    }
    out.trim_end().to_string()
}

fn code_note(lines: usize) -> String {
    match lines {
        1 => "(a code block of 1 line)".to_string(),
        n => format!("(a code block of {n} lines)"),
    }
}

/// The host agent's section of the start context: its summary when it is working or spoke in
/// the last hour, else nothing.
fn host_background(ctx: &CallContext) -> Option<String> {
    let h = ctx.host.as_ref()?;
    let newest = h
        .messages
        .iter()
        .rev()
        .find(|m| m.role == ChatRole::Assistant);
    let recent = newest.is_some_and(|m| ctx.now_ms - m.ts <= HOST_RECENT_MS);
    if !h.busy && !recent {
        return None;
    }
    let mut out = String::new();
    if h.busy {
        out.push_str("The host agent is working now");
        match h.activity.as_deref() {
            Some(a) => out.push_str(&format!(": {a}.")),
            None => out.push('.'),
        }
    }
    if let Some(m) = newest.filter(|_| recent) {
        let summary = ctx
            .host_brief
            .clone()
            .unwrap_or_else(|| clip(&speakable(m.text.trim()), 300));
        if !out.is_empty() {
            out.push(' ');
        }
        out.push_str(&format!(
            "Its last reply, {} ago: {summary}",
            age(ctx.now_ms - m.ts)
        ));
    }
    Some(clip(&out, HOST_BUDGET))
}

// ---------------------------------------------------------------------------------------
// Read tools
// ---------------------------------------------------------------------------------------

/// What `get_session` answers: the current sections, with every option description whole.
pub(crate) fn session_text(ctx: &CallContext) -> String {
    let mut out = session_lines(ctx);
    out.push_str("\n\n");
    out.push_str(&asks(
        ctx.session,
        ctx.pending_brief.as_deref(),
        READ_ASKS_BUDGET,
        READ_ASKS_BUDGET,
    ));
    if let Some(said) = last_said(ctx.session) {
        out.push_str("\n\nThe agent said last: ");
        out.push_str(&said);
    }
    out
}

/// What `get_transcript` answers: oldest first, within [`READ_TRANSCRIPT_BUDGET`].
pub(crate) fn transcript_answer(records: &[Rec], include_tools: bool) -> String {
    let t = transcript_text(
        records,
        include_tools,
        READ_TRANSCRIPT_BUDGET,
        false,
        READ_RECORD_MAX,
    );
    if t.is_empty() {
        "The transcript has no records to show.".to_string()
    } else {
        t
    }
}

/// What `get_host_chat` answers: whether the host agent works, and its last `count` messages.
pub(crate) fn host_text(h: &HostChat, count: usize) -> String {
    let mut out = String::new();
    if h.busy {
        out.push_str("The host agent is working now");
        match h.activity.as_deref() {
            Some(a) => out.push_str(&format!(": {a}\n")),
            None => out.push_str(".\n"),
        }
    } else {
        out.push_str("The host agent is idle.\n");
    }
    let start = h.messages.len().saturating_sub(count);
    let lines: Vec<String> = h.messages[start..]
        .iter()
        .map(|m| {
            let who = match m.role {
                ChatRole::User => "Operator to the host agent",
                ChatRole::Assistant => "Host agent",
            };
            format!("{who}: {}", speakable(m.text.trim()))
        })
        .collect();
    if lines.is_empty() {
        out.push_str("Its chat has no messages.");
    } else {
        out.push_str(&lines.join("\n"));
    }
    clip(&out, READ_HOST_BUDGET)
}

// ---------------------------------------------------------------------------------------
// Notes during the call (`GET /api/voice/events`)
// ---------------------------------------------------------------------------------------

/// A note for a change in the session's view, or `None` when nothing the call cares about
/// changed. A question answered elsewhere, a new or changed question, and a session that
/// stops waiting are spoken. Other status changes are silent context.
pub(crate) fn session_note(before: &AgentSession, now: &AgentSession) -> Option<VoiceNote> {
    let was_waiting = before.status == SessionStatus::Waiting;
    if before.status == now.status && same_pending(before, now) {
        return None;
    }
    if asks_anew(before, now) {
        let what = asks(now, None, ASKS_BUDGET, START_OPTION_MAX);
        let lead = if was_waiting {
            "The question changed. The session now asks this."
        } else {
            "The session is waiting for the operator now."
        };
        return Some(VoiceNote {
            text: format!("[update] {lead}\n{what}"),
            speak: true,
        });
    }
    if was_waiting {
        return Some(VoiceNote {
            text: format!(
                "[update] The session is no longer waiting: the question was answered or \
                 dismissed, maybe at the keyboard. It is now {}. Tell the operator in one \
                 sentence.",
                status_words(now)
            ),
            speak: true,
        });
    }
    Some(VoiceNote {
        text: format!("[update] The session is now {}.", status_words(now)),
        speak: false,
    })
}

/// Whether the two views hold the same open call, by the hook's tool and input.
fn same_pending(a: &AgentSession, b: &AgentSession) -> bool {
    a.pending.as_ref().map(|p| (&p.tool, &p.input))
        == b.pending.as_ref().map(|p| (&p.tool, &p.input))
}

/// Whether [`session_note`] tells the call what the session asks: it waits now, and it did
/// not before or it asks about another call.
pub(crate) fn asks_anew(before: &AgentSession, now: &AgentSession) -> bool {
    now.status == SessionStatus::Waiting
        && (before.status != SessionStatus::Waiting || !same_pending(before, now))
}

/// A silent note for a new main-agent message. Tool records and subagents are left out.
pub(crate) fn record_note(r: &Rec) -> Option<VoiceNote> {
    (r.k == RecKind::Assistant && !r.sc && !r.x.trim().is_empty()).then(|| VoiceNote {
        text: format!(
            "[update] The agent said: {}",
            clip(&speakable(r.x.trim()), NOTE_MAX)
        ),
        speak: false,
    })
}

/// The spoken note for a session that ended.
pub(crate) fn gone_note() -> VoiceNote {
    VoiceNote {
        text: "[update] The session has ended. Nothing can be sent to it now. Tell the operator \
               in one sentence."
            .to_string(),
        speak: true,
    }
}

/// The spoken note for a host agent reply: the judge's summary when there is one.
pub(crate) fn host_reply_note(reply: &str, summary: Option<&str>) -> VoiceNote {
    let body = summary
        .map(str::to_string)
        .unwrap_or_else(|| clip(&speakable(reply.trim()), HOST_REPLY_MAX));
    VoiceNote {
        text: format!("[host agent replied] {body}"),
        speak: true,
    }
}

// ---------------------------------------------------------------------------------------
// Judge prompts, opening, vocabulary, prefixes
// ---------------------------------------------------------------------------------------

/// The judge model's prompt for the spoken brief of what a session asks. The pending text is
/// the user turn.
pub(crate) const PENDING_BRIEF_SYSTEM: &str = "You write one sentence that a voice assistant \
will say to a developer on a smartwatch. The input is what a coding agent is asking them: a \
question with options, or a permission prompt with a command. Say in plain spoken words what it \
asks, in at most 25 words. Do not list the options. Do not read code, paths or commands \
character by character: say what they do. Write no markdown and no quotes.";

/// The judge model's prompt for a host agent reply. The reply is the user turn.
pub(crate) const HOST_SUMMARY_SYSTEM: &str = "You shorten a coding assistant's reply so a \
voice assistant can say it to a developer on a smartwatch. Write at most two short plain \
sentences with the point first: what it found or did, and anything it needs. Keep names and \
numbers that matter. Do not read code, paths or commands: say what they are. Write no markdown \
and no quotes.";

/// What the judge reads for the pending brief, or `None` when the session asks nothing.
pub(crate) fn pending_brief_input(s: &AgentSession) -> Option<String> {
    (s.status == SessionStatus::Waiting && s.pending.is_some())
        .then(|| asks(s, None, ASKS_BUDGET, START_OPTION_MAX))
}

/// The host agent's newest reply, when it is recent enough for the start context.
pub(crate) fn recent_host_reply(h: &HostChat, now_ms: i64) -> Option<&ChatMessage> {
    h.messages
        .iter()
        .rev()
        .find(|m| m.role == ChatRole::Assistant)
        .filter(|m| now_ms - m.ts <= HOST_RECENT_MS)
}

/// The first user turn, sent by the watch once the setup is complete.
pub(crate) fn opening() -> &'static str {
    "[watch] The operator started the call. Tell them where the session stands."
}

/// What goes before every message Talk sends to the session.
pub(crate) fn message_prefix(cfg: &VoiceConfig) -> String {
    if cfg.spoken_marker {
        format!("{SPOKEN_MARKER} ")
    } else {
        String::new()
    }
}

/// What goes before every job Talk hands to the host agent: the session it is about, then the
/// marker when it is on.
pub(crate) fn host_task_prefix(cfg: &VoiceConfig, ctx: &CallContext) -> String {
    let title = ctx
        .session
        .title
        .as_deref()
        .map(|t| format!(" ({t})"))
        .unwrap_or_default();
    let mut out = format!(
        "About the {} session {}{title} in this clone, from a voice call on the watch.\n",
        agent_name(ctx.session.agent),
        ctx.session.id
    );
    out.push_str(&message_prefix(cfg));
    out
}

/// Words that bias transcription: the titles and the option labels.
pub(crate) fn vocabulary(ctx: &CallContext) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut add = |s: &str| {
        let s = s.trim();
        if !s.is_empty() && s.chars().count() <= 80 && !out.iter().any(|o| o == s) {
            out.push(s.to_string());
        }
    };
    add(ctx.clone_title);
    if let Some(t) = ctx.ticket {
        add(t);
    }
    if let Some(t) = ctx.session.title.as_deref() {
        add(t);
    }
    for q in questions(ctx.session) {
        if let Some(h) = q.header.as_deref() {
            add(h);
        }
        for (label, _) in &q.options {
            add(label);
        }
    }
    out.truncate(VOCABULARY_MAX);
    out
}

// ---------------------------------------------------------------------------------------
// Tool declarations
// ---------------------------------------------------------------------------------------

/// The declarations of `names` that the server knows, in [`KNOWN_TOOLS`] order. Every tool is
/// `BLOCKING`: the model waits for the result before it speaks.
pub(crate) fn tool_declarations(names: &[&str]) -> Vec<Value> {
    KNOWN_TOOLS
        .iter()
        .filter(|n| names.contains(n))
        .map(|n| declaration(n))
        .collect()
}

/// One tool's declaration. A tool that takes no arguments has no `parameters`: the Gemini API
/// has refused an `OBJECT` schema with empty `properties`.
fn declaration(name: &str) -> Value {
    let none = Value::Null;
    let proposal = json!({"type": "OBJECT", "properties": {
        "proposal_id": {"type": "STRING", "description": "The id the proposal returned."}
    }, "required": ["proposal_id"]});
    let (description, parameters) = match name {
        "get_session" => (
            "Read the session's current status, what it asks with every option described in \
             full, and what the agent said last. Call it when you need detail the context \
             leaves out, or are not sure the facts are current.",
            none,
        ),
        "get_transcript" => (
            "Read the session's newest transcript records, oldest first. Call it when the \
             operator asks what the agent did and the context does not say.",
            json!({"type": "OBJECT", "properties": {
                "count": {"type": "INTEGER", "description": "How many records, 1 to 40."},
                "include_tools": {"type": "BOOLEAN",
                    "description": "Also list tool calls and the first line of each result."}
            }}),
        ),
        "get_host_chat" => (
            "Read the host agent's newest chat messages and whether it is working. Call it \
             when the operator asks about the host agent.",
            json!({"type": "OBJECT", "properties": {
                "count": {"type": "INTEGER", "description": "How many messages, 1 to 10."}
            }}),
        ),
        "propose_answer" => (
            "Propose picking one option of the question the session's menu shows now. Call it \
             only after the operator has said which option they want. It changes nothing until \
             the operator says yes and you call confirm_action.",
            json!({"type": "OBJECT", "properties": {
                "option": {"type": "INTEGER", "description": "The option's number, from 1."},
                "label": {"type": "STRING", "description": "The option's label, as listed."}
            }, "required": ["option", "label"]}),
        ),
        "propose_approve" => (
            "Propose allowing the permission prompt the session shows now, once. Call it only \
             after the operator has said they want to allow it. It changes nothing until the \
             operator says yes and you call confirm_action.",
            none,
        ),
        "propose_message" => (
            "Propose typing text into the session as if the operator typed it. Call it only \
             after the operator has said what to tell the agent. With interrupt true, the agent \
             is stopped first, and an open question or permission prompt is refused. It changes \
             nothing until the operator says yes and you call confirm_action.",
            json!({"type": "OBJECT", "properties": {
                "text": {"type": "STRING",
                    "description": "The operator's own words, without the instruction to send."},
                "interrupt": {"type": "BOOLEAN",
                    "description": "Stop the agent first. Needed to answer a question in free words."}
            }, "required": ["text"]}),
        ),
        "propose_interrupt" => (
            "Propose pressing Escape in the session. This stops a working agent, or refuses an \
             open question or permission prompt. Call it only after the operator has said they \
             want the agent stopped or the prompt refused. It changes nothing until the \
             operator says yes and you call confirm_action.",
            none,
        ),
        "propose_host_task" => (
            "Propose handing a longer job about this session to the clone's host agent. Call it \
             only after the operator has said they want that job done. It changes nothing until \
             the operator says yes and you call confirm_action. Its reply arrives later as a \
             message.",
            json!({"type": "OBJECT", "properties": {
                "text": {"type": "STRING",
                    "description": "The operator's own words, without the instruction to send."}
            }, "required": ["text"]}),
        ),
        "confirm_action" => (
            "Run the newest proposal. Call it only after the operator clearly said yes to your \
             question about that proposal. The watch checks what its microphone heard and \
             refuses otherwise.",
            proposal,
        ),
        "cancel_action" => (
            "Drop a proposal. Call it when the operator does not want it after all.",
            proposal,
        ),
        "end_conversation" => (
            "End the call. Call it only after the operator has said they are done and you said \
             goodbye.",
            none,
        ),
        _ => unreachable!("not in KNOWN_TOOLS: {name}"),
    };
    let mut d = json!({
        "name": name,
        "description": description,
        "behavior": "BLOCKING",
    });
    if !parameters.is_null() {
        d["parameters"] = parameters;
    }
    d
}

#[cfg(test)]
mod tests {
    use super::*;
    use wire::session::SessionPending;

    fn session(status: SessionStatus, pending: Option<SessionPending>) -> AgentSession {
        AgentSession {
            id: "49a5c0de".into(),
            agent: AgentKind::Claude,
            name: Some("rmng-d5".into()),
            title: Some("Fix login flaky test".into()),
            cwd: Some("/home/user/billing-api/".into()),
            entrypoint: Some("cli".into()),
            status,
            waiting_for: Some("input needed".into()),
            since: Some(0),
            started_at: None,
            last_said: Some("I need to pick a database.".into()),
            tool: None,
            pending,
            permission_mode: Some("default".into()),
            send: None,
            keys: true,
            tmux: None,
        }
    }

    fn ask(full: &str) -> Option<SessionPending> {
        Some(SessionPending {
            tool: QUESTION_TOOL.into(),
            input: Some(full.chars().take(400).collect()),
            full: Some(full.into()),
        })
    }

    fn bash(cmd: &str) -> Option<SessionPending> {
        Some(SessionPending {
            tool: "Bash".into(),
            input: Some(cmd.into()),
            full: Some(json!({"command": cmd, "description": "d"}).to_string()),
        })
    }

    fn rec(k: RecKind, x: &str) -> Rec {
        Rec {
            k,
            t: 0,
            x: x.into(),
            tool: (k == RecKind::Tool).then(|| "Bash".into()),
            sc: false,
            a: None,
            op: false,
        }
    }

    fn ctx<'a>(s: &'a AgentSession, records: &'a [Rec], host: Option<HostChat>) -> CallContext<'a> {
        CallContext {
            clone_title: "billing-api",
            ticket: Some("WE-150"),
            session: s,
            records,
            host,
            now_ms: 3 * 60 * 1000,
            pending_brief: None,
            host_brief: None,
        }
    }

    const TWO: &str = r#"{"questions":[
        {"question":"Which database?","header":"DB","multiSelect":false,"options":[
            {"label":"Postgres","description":"Server, more setup"},
            {"label":"SQLite","description":"One file"}]},
        {"question":"Add a migration?","options":[{"label":"Yes"},{"label":"No"}]}]}"#;

    #[test]
    fn the_context_lists_every_question_and_option_as_current() {
        let s = session(SessionStatus::Waiting, ask(TWO));
        let mut c = ctx(&s, &[], None);
        c.pending_brief = Some("It wants to know which database to use.".into());
        let text = context_block(&c);
        assert!(
            text.starts_with(
                "## Session (current)\nMachine: billing-api. Ticket: WE-150. \
            Session: Fix login flaky test. Agent: Claude Code. Folder: billing-api.\n\
            Status: waiting for an answer (input needed), for 3 minutes."
            ),
            "{text}"
        );
        assert!(
            text.contains(
                "## What the session asks (current, the only thing actions apply to)\n\
            Kind: a question with options.\nSpoken brief: It wants to know which database to use.\n\
            The menu shows 2 questions one at a time"
            ),
            "{text}"
        );
        assert!(text.contains("Question 1 of 2: Which database?\nOption 1, Postgres: Server, more setup\n\
            Option 2, SQLite: One file\nQuestion 2 of 2: Add a migration?\nOption 1, Yes\nOption 2, No"), "{text}");
        assert!(text.contains("## What the agent said last (current)\nI need to pick a database."));
    }

    /// Without `full`, the hook's cut input does not parse, and the context says so rather
    /// than inventing options.
    #[test]
    fn a_question_cut_short_says_it_could_not_be_read() {
        let mut p = ask(TWO).unwrap();
        p.full = None;
        p.input = Some(TWO[..60].into());
        let s = session(SessionStatus::Waiting, Some(p));
        assert!(questions(&s).is_empty());
        let text = asks(&s, None, ASKS_BUDGET, START_OPTION_MAX);
        assert!(
            text.starts_with("Kind: a question the server could not read whole."),
            "{text}"
        );
    }

    #[test]
    fn a_permission_prompt_names_its_command_and_marks_destruction() {
        let s = session(SessionStatus::Waiting, bash("git push --force origin main"));
        let text = asks(&s, None, ASKS_BUDGET, START_OPTION_MAX);
        assert_eq!(
            text,
            "Kind: a permission prompt.\nTool: Bash\nCommand: git push --force origin main\nDestructive: yes."
        );
        let s = session(SessionStatus::Waiting, bash("cargo test"));
        assert!(!asks(&s, None, ASKS_BUDGET, START_OPTION_MAX).contains("Destructive"));
        assert_eq!(
            asks(
                &session(SessionStatus::Idle, None),
                None,
                ASKS_BUDGET,
                START_OPTION_MAX
            ),
            "Nothing. The session is not waiting for the operator."
        );
    }

    /// A prompt that opens inside the main agent's `Agent` call is a subagent's. Its task
    /// description is not the command, so the context names none.
    #[test]
    fn a_subagents_prompt_says_the_command_cannot_be_seen() {
        let s = session(
            SessionStatus::Waiting,
            Some(SessionPending {
                tool: "Agent".into(),
                input: Some("rm the build folder".into()),
                full: Some(r#"{"description":"rm the build folder","prompt":"Clean up"}"#.into()),
            }),
        );
        assert!(hidden_prompt(&s));
        assert_eq!(command_of(&s), None);
        assert!(!destructive(&s));
        let text = asks(&s, None, ASKS_BUDGET, START_OPTION_MAX);
        assert!(
            text.starts_with("Kind: a permission prompt.\nA subagent asks it."),
            "{text}"
        );
        assert!(!text.contains("rm the build folder"), "{text}");
        assert!(!hidden_prompt(&session(SessionStatus::Waiting, bash("ls"))));
    }

    #[test]
    fn destructive_commands_are_caught_and_ordinary_ones_are_not() {
        for cmd in [
            "rm -rf target",
            "cd /tmp && rm old.log",
            "sudo apt install x",
            "FOO=1 /bin/rm x",
            "git push -f",
            "git push --force-with-lease origin feat",
            "git push origin +main",
            "git push origin :old-branch",
            "git reset --hard HEAD~3",
            "git clean -fdx",
            "git branch -D feat",
            "find . -name '*.o' -delete",
            "psql -c 'DROP TABLE users'",
            "echo y | xargs rm",
            "dd if=/dev/zero of=/dev/sda",
            "mkfs.ext4 /dev/sdb1",
        ] {
            assert!(destructive_command(cmd), "{cmd}");
        }
        for cmd in [
            "cargo test",
            "git push origin main",
            "git status",
            "git branch -d merged",
            "ls -rf",
            "grep -r rm src",
            "echo format",
            "npm run build",
            "chmod -R 755 dist",
            "git checkout -- src/a.rs",
            "git stash drop",
            "rmdir empty",
            "cargo rm serde",
            "docker compose up",
        ] {
            assert!(!destructive_command(cmd), "{cmd}");
        }
    }

    #[test]
    fn the_transcript_is_newest_first_in_the_start_and_oldest_first_in_reads() {
        let mut recs: Vec<Rec> = (0..100)
            .map(|i| {
                rec(
                    RecKind::Assistant,
                    &format!("message {i} {}", "w".repeat(200)),
                )
            })
            .collect();
        recs.push(rec(RecKind::Tool, "cargo test"));
        recs.push(rec(RecKind::Result, "test result: ok\nmore lines"));
        let text = transcript_text(&recs, true, 2_000, true, 300);
        assert!(text.chars().count() <= 2_000);
        assert!(
            text.starts_with(
                "Result: test result: ok\nAgent used Bash: cargo test\nAgent: message 99"
            ),
            "{text}"
        );
        let read = transcript_answer(&recs, false);
        assert!(!read.contains("cargo test"));
        assert!(read.ends_with(&format!("Agent: message 99 {}", "w".repeat(200))));
        assert!(read.chars().count() <= READ_TRANSCRIPT_BUDGET);
        assert_eq!(
            transcript_answer(&[], true),
            "The transcript has no records to show."
        );
    }

    #[test]
    fn code_blocks_are_described_not_given() {
        assert_eq!(
            speakable("Here:\n```rust\nfn a() {}\nfn b() {}\n```\nDone."),
            "Here:\n(a code block of 2 lines)\nDone."
        );
        assert_eq!(speakable("x\n```\nonly\n"), "x\n(a code block of 1 line)");
        assert_eq!(speakable("plain `tick` text"), "plain `tick` text");
    }

    #[test]
    fn the_start_context_stays_near_four_thousand_characters() {
        let big = format!(
            r#"{{"questions":[{{"question":"{}","options":[{{"label":"A","description":"{}"}},{{"label":"B","description":"{}"}}]}}]}}"#,
            "q".repeat(1_000),
            "d".repeat(9_000),
            "e".repeat(9_000)
        );
        let mut s = session(SessionStatus::Waiting, ask(&big));
        s.last_said = Some("s".repeat(2_000));
        s.title = Some("t".repeat(2_000));
        let recs: Vec<Rec> = (0..400)
            .map(|_| rec(RecKind::Assistant, &"r".repeat(4_000)))
            .collect();
        let host = HostChat {
            busy: true,
            activity: Some("reading".into()),
            messages: (0..10)
                .map(|i| ChatMessage {
                    id: format!("{i}"),
                    role: ChatRole::Assistant,
                    text: "h".repeat(5_000),
                    ts: 0,
                })
                .collect(),
        };
        let c = ctx(&s, &recs, Some(host));
        let block = context_block(&c);
        assert!(
            block.chars().count() <= CONTEXT_BUDGET,
            "{}",
            block.chars().count()
        );
        assert!(block.contains("## Host agent (background"), "{block}");
        assert!(
            block.contains("## Recent transcript (background"),
            "{block}"
        );
        let all = system_instruction(&c, &VoiceConfig::default(), KNOWN_TOOLS);
        assert!(all.ends_with(&block));
    }

    #[test]
    fn stale_host_chat_is_left_out_and_language_is_pinned_when_set() {
        let s = session(SessionStatus::Idle, None);
        let host = HostChat {
            busy: false,
            activity: None,
            messages: vec![ChatMessage {
                id: "1".into(),
                role: ChatRole::Assistant,
                text: "done".into(),
                ts: 0,
            }],
        };
        let mut c = ctx(&s, &[], Some(host));
        c.now_ms = HOST_RECENT_MS + 1;
        let cfg = VoiceConfig {
            language_code: "de-DE".into(),
            ..VoiceConfig::default()
        };
        let text = system_instruction(&c, &cfg, &["get_session"]);
        assert!(!text.contains("## Host agent"));
        assert!(text.contains("RESPOND IN de-DE. YOU MUST RESPOND UNMISTAKABLY IN de-DE."));
        assert!(text.contains("This call cannot change the session."));
        assert!(!text.contains("# The host agent"));
    }

    #[test]
    fn the_tap_only_rule_is_in_the_instruction_only_when_the_flag_is_on() {
        let s = session(SessionStatus::Idle, None);
        let c = ctx(&s, &[], None);
        let on = system_instruction(&c, &VoiceConfig::default(), KNOWN_TOOLS);
        assert!(on.contains("marked tap only"));
        let off = VoiceConfig {
            tap_only_destructive: false,
            ..VoiceConfig::default()
        };
        let off = system_instruction(&c, &off, KNOWN_TOOLS);
        assert!(!off.contains("marked tap only"));
        assert!(off.contains("If the context marks the prompt as destructive, say plainly"));
    }

    /// The prompt leaves the read-back's wording to the model and says the examples vary.
    #[test]
    fn the_instruction_scripts_no_read_back() {
        let s = session(SessionStatus::Waiting, ask(TWO));
        let c = ctx(&s, &[], None);
        let text = system_instruction(&c, &VoiceConfig::default(), KNOWN_TOOLS);
        assert!(text.contains("Never reuse them word for word."));
        assert!(text.contains("Say it in your own words"));
        assert!(!text.to_lowercase().contains("read_back"));
        assert!(!text.contains(';'), "no semicolons for a voice prompt");
    }

    #[test]
    fn notes_speak_only_when_the_question_moves_or_the_session_ends() {
        let waiting = session(SessionStatus::Waiting, ask(TWO));
        let mut busy = session(SessionStatus::Busy, None);
        busy.waiting_for = None;
        let idle = session(SessionStatus::Idle, None);

        let n = session_note(&waiting, &busy).unwrap();
        assert!(n.speak);
        assert!(
            n.text
                .starts_with("[update] The session is no longer waiting"),
            "{}",
            n.text
        );

        let n = session_note(&busy, &waiting).unwrap();
        assert!(n.speak);
        assert!(n.text.contains("Option 2, SQLite"), "{}", n.text);

        let mut other = waiting.clone();
        other.pending = bash("rm -rf /");
        let n = session_note(&waiting, &other).unwrap();
        assert!(n.speak);
        assert!(n.text.contains("The question changed."));
        assert!(n.text.contains("Destructive: yes."));

        let n = session_note(&busy, &idle).unwrap();
        assert!(!n.speak);
        assert_eq!(n.text, "[update] The session is now idle at its prompt.");
        assert_eq!(session_note(&idle, &idle.clone()), None);

        assert!(gone_note().speak);
        let r = record_note(&rec(RecKind::Assistant, "All tests pass.")).unwrap();
        assert_eq!(r.text, "[update] The agent said: All tests pass.");
        assert!(!r.speak);
        assert_eq!(record_note(&rec(RecKind::Tool, "ls")), None);

        let h = host_reply_note("long reply", Some("It found the bug."));
        assert_eq!(h.text, "[host agent replied] It found the bug.");
        assert!(h.speak);
        assert_eq!(
            host_reply_note("raw", None).text,
            "[host agent replied] raw"
        );
    }

    #[test]
    fn declarations_follow_the_known_order_and_are_all_blocking() {
        let d = tool_declarations(&["confirm_action", "get_session", "made_up"]);
        let names: Vec<&str> = d.iter().map(|v| v["name"].as_str().unwrap()).collect();
        assert_eq!(names, ["get_session", "confirm_action"]);
        assert!(d.iter().all(|v| v["behavior"] == "BLOCKING"));
        assert_eq!(d[1]["parameters"]["required"], json!(["proposal_id"]));
        assert_eq!(tool_declarations(KNOWN_TOOLS).len(), KNOWN_TOOLS.len());
        // A tool without arguments declares no `parameters`, never an empty object.
        for d in tool_declarations(KNOWN_TOOLS) {
            match d.get("parameters") {
                Some(p) => assert!(
                    !p["properties"].as_object().unwrap().is_empty(),
                    "{}",
                    d["name"]
                ),
                None => assert!(
                    [
                        "get_session",
                        "propose_approve",
                        "propose_interrupt",
                        "end_conversation"
                    ]
                    .contains(&d["name"].as_str().unwrap()),
                    "{}",
                    d["name"]
                ),
            }
        }
        let msg = &tool_declarations(&["propose_message"])[0];
        assert_eq!(
            msg["parameters"]["properties"]["text"]["description"],
            "The operator's own words, without the instruction to send."
        );
    }

    #[test]
    fn the_vocabulary_holds_titles_and_option_labels_once() {
        let s = session(SessionStatus::Waiting, ask(TWO));
        assert_eq!(
            vocabulary(&ctx(&s, &[], None)),
            [
                "billing-api",
                "WE-150",
                "Fix login flaky test",
                "DB",
                "Postgres",
                "SQLite",
                "Yes",
                "No"
            ]
        );
    }

    #[test]
    fn prefixes_carry_the_marker_only_when_it_is_on() {
        let s = session(SessionStatus::Idle, None);
        let c = ctx(&s, &[], None);
        let on = VoiceConfig::default();
        assert_eq!(message_prefix(&on), "(spoken on the watch) ");
        assert_eq!(
            host_task_prefix(&on, &c),
            "About the Claude Code session 49a5c0de (Fix login flaky test) in this clone, from a \
             voice call on the watch.\n(spoken on the watch) "
        );
        let off = VoiceConfig {
            spoken_marker: false,
            ..VoiceConfig::default()
        };
        assert_eq!(message_prefix(&off), "");
        assert!(host_task_prefix(&off, &c).ends_with("on the watch.\n"));
    }
}
