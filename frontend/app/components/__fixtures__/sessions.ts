// The agent sessions of one clone and one session's transcript, so the Sessions pane renders
// without the server's list and stream.
//
// `sessionsNow` is the clock the views are given, so "for 4 min" reads the same on every load.
// Every `since`, `startedAt` and record time is set relative to it.
import { useEffect, useRef } from "react";

import type { AgentSession, Rec, SentMessage } from "~/lib/sessions";

export const sessionsNow = new Date(2026, 10, 28, 15, 42).getTime();
/** The fixtures' clock in the transcript's unit, epoch seconds. */
const nowS = Math.floor(sessionsNow / 1000);

export function makeSession(overrides: Partial<AgentSession> = {}): AgentSession {
  return {
    id: "49a5c2e1-7d0b-4f3e-9a61-0c2f8b1e5d77",
    agent: "claude",
    name: "rmng-d5",
    title: "Fix login redirect after magic link",
    cwd: "/home/rmng/RMNG",
    entrypoint: "cli",
    status: "busy",
    since: sessionsNow - 4 * 60_000,
    startedAt: sessionsNow - 38 * 60_000,
    lastSaid:
      "The redirect loses the `next` parameter because the callback route builds its URL from `location.pathname` only. I am changing it to keep the query string and adding a test.",
    tool: { name: "Bash", input: "cd frontend && bun test app/lib/auth.test.ts", runningForSeconds: 12 },
    permissionMode: "bypassPermissions",
    send: "socket",
    keys: false,
    ...overrides,
  };
}

/** Working, reached through its messaging socket. */
export const sessionBusy = makeSession();

/** Waiting on a permission prompt, in a tmux pane: the key row answers it. */
export const sessionWaiting = makeSession({
  id: "c81f0a92-3b4e-4d1a-8f27-6e5d4c3b2a19",
  name: "probe-30",
  title: "Clean up the stale build caches",
  status: "waiting",
  waitingFor: "permission prompt",
  since: sessionsNow - 50_000,
  tool: undefined,
  pending: { tool: "Bash", input: "rm -rf target/debug/incremental" },
  lastSaid: "The incremental cache is 14 GB. I will remove it so the next build starts clean.",
  permissionMode: "default",
  send: "tmux",
  keys: true,
  tmux: "main:@0.%0",
});

/** Idle Codex in tmux. */
export const sessionCodexIdle = makeSession({
  id: "019a7c3e-55f1-7b20-9c4d-2e8f6a1b3c5d",
  agent: "codex",
  name: undefined,
  title: "Port the usage poll to the new endpoint",
  entrypoint: undefined,
  status: "idle",
  since: sessionsNow - 26 * 60_000,
  tool: undefined,
  lastSaid: "Done. `cargo test -p control-server usage` passes (14 tests). The old route is gone from web.rs.",
  permissionMode: undefined,
  send: "tmux",
  keys: true,
  tmux: "work-2:@1.%3",
});

/** Cursor's own agent: read only. */
export const sessionCursor = makeSession({
  id: "a3d9e7f1-2c4b-4e6a-8b0d-1f3e5a7c9b2d",
  agent: "cursor",
  name: undefined,
  title: undefined,
  cwd: "/home/rmng/RMNG",
  entrypoint: undefined,
  status: "idle",
  since: sessionsNow - 3 * 3600_000,
  tool: undefined,
  lastSaid: undefined,
  permissionMode: undefined,
  send: null,
  keys: false,
});

/** The VS Code extension's Claude Code: no status reading, and no title yet. */
export const sessionUnknown = makeSession({
  id: "5e2b8d14-9f0a-4c37-b6e1-d8a2c4f60b93",
  name: undefined,
  title: undefined,
  entrypoint: "claude-vscode",
  status: "unknown",
  since: undefined,
  tool: undefined,
  lastSaid: "I read the three reports. The sessions API is the part the watch needs first.",
});

/** One clone's sessions, as the list sorts them. */
export const sessionsList: AgentSession[] = [sessionWaiting, sessionBusy, sessionCodexIdle, sessionCursor, sessionUnknown];

export function makeRec(overrides: Partial<Rec> = {}): Rec {
  return { k: "assistant", t: nowS - 60, x: "Looking at the callback route now.", ...overrides };
}

/** A transcript in mid-turn: a prompt, the agent's text, its tools and their results, a
 *  subagent's run, and a new title. */
export const sessionRecords: Rec[] = [
  makeRec({ k: "user", t: nowS - 9 * 60, op: true, x: "After a magic link sign-in the app lands on / instead of the page I was on. Fix it." }),
  makeRec({ k: "title", t: nowS - 9 * 60 + 2, x: "Fix login redirect after magic link" }),
  makeRec({
    k: "assistant",
    t: nowS - 9 * 60 + 5,
    x: "I will find where the callback builds the redirect. Starting a subagent to read the auth routes while I check the tests.",
  }),
  makeRec({ k: "tool", t: nowS - 9 * 60 + 6, tool: "Task", x: "read:auth  Read the auth routes and report where the redirect URL is built" }),
  makeRec({ k: "user", t: nowS - 9 * 60 + 7, sc: true, a: "read:auth", x: "Read the auth routes and report where the redirect URL is built." }),
  makeRec({ k: "tool", t: nowS - 9 * 60 + 9, sc: true, a: "read:auth", tool: "Grep", x: "redirect frontend/app/routes" }),
  makeRec({ k: "result", t: nowS - 9 * 60 + 10, sc: true, a: "read:auth", x: "frontend/app/routes/auth.callback.tsx:41: const to = location.pathname (+212 bytes)" }),
  makeRec({
    k: "assistant",
    t: nowS - 8 * 60,
    sc: true,
    a: "read:auth",
    x: "The callback builds the redirect from `location.pathname` at auth.callback.tsx:41, so the query string is dropped.",
  }),
  makeRec({
    k: "result",
    t: nowS - 8 * 60 + 1,
    x: "The callback builds the redirect from `location.pathname` at auth.callback.tsx:41. (+410 bytes)",
  }),
  makeRec({ k: "tool", t: nowS - 7 * 60, tool: "Edit", x: "frontend/app/routes/auth.callback.tsx" }),
  makeRec({ k: "result", t: nowS - 7 * 60 + 1, x: "The file frontend/app/routes/auth.callback.tsx has been updated. (+64 bytes)" }),
  makeRec({
    k: "assistant",
    t: nowS - 5 * 60,
    x: "The redirect loses the `next` parameter because the callback route builds its URL from `location.pathname` only. I am changing it to keep the query string and adding a test.",
  }),
  makeRec({ k: "tool", t: nowS - 12, tool: "Bash", x: "cd frontend && bun test app/lib/auth.test.ts" }),
];

/** A message sent from the page that no record stands for yet: through the socket, the
 *  transcript never shows it. */
export function makeSent(overrides: Partial<SentMessage> = {}): SentMessage {
  return {
    id: "sent-1",
    text: "Also check that the redirect keeps the hash.",
    at: sessionsNow - 20_000,
    priority: "next",
    sending: false,
    via: "socket",
    ...overrides,
  };
}

/** A send refused by the server, as the banner shows it. */
export const sessionSendError = "session '49a5c2e1' takes no messages";

/** Unsent composer text. */
export const sessionDraft = "Stop after the test passes and show me the diff.";

/** Every kind of tool row: in flight, done, failed, stopped by an interrupt, and (in a waiting
 *  session) asking the operator. */
export const toolStateRecords: Rec[] = [
  makeRec({ k: "user", t: nowS - 200, op: true, x: "Run the auth tests, then fix the redirect." }),
  makeRec({ k: "tool", t: nowS - 190, tool: "Bash", x: "cd frontend && bun test app/lib/auth.test.ts" }),
  makeRec({ k: "result", t: nowS - 185, x: "Exit code 1 (+1834 bytes)" }),
  makeRec({ k: "tool", t: nowS - 180, tool: "Read", x: "frontend/app/routes/auth.callback.tsx" }),
  makeRec({ k: "result", t: nowS - 179, x: 'import { redirect } from "react-router"; (+2210 bytes)' }),
  makeRec({ k: "tool", t: nowS - 170, tool: "Grep", x: "location.pathname frontend/app" }),
  makeRec({ k: "user", t: nowS - 160, op: true, x: "Stop searching, just edit the callback." }),
  makeRec({ k: "assistant", t: nowS - 150, x: "Stopped the search. Editing the callback now." }),
  makeRec({ k: "tool", t: nowS - 20, tool: "Edit", x: "frontend/app/routes/auth.callback.tsx" }),
];

/** One step of a session's life, for the stories that play it: a record that arrives, a change
 *  of the session's view, or both. */
export interface FeedStep {
  rec?: Rec;
  session?: Partial<AgentSession>;
}

/** A turn, as a live transcript sees it come: the operator asks, the agent runs a test that
 *  fails, reads, asks for leave to edit (the session waits, the key row answers), edits, runs
 *  the test again and reports. Empty steps are pauses. */
export function liveFeed(): FeedStep[] {
  const t = nowS + 1;
  const path = "frontend/app/routes/auth.callback.tsx";
  return [
    { rec: makeRec({ k: "user", t, op: true, x: "Run the auth tests and fix what fails." }), session: { status: "busy", tool: undefined } },
    { rec: makeRec({ k: "assistant", t: t + 1, x: "I will run the auth suite first, then read whatever fails." }) },
    {
      rec: makeRec({ k: "tool", t: t + 2, tool: "Bash", x: "cd frontend && bun test app/lib/auth.test.ts" }),
      session: { tool: { name: "Bash", input: "cd frontend && bun test app/lib/auth.test.ts", runningForSeconds: 1 } },
    },
    {},
    { rec: makeRec({ k: "result", t: t + 4, x: "Exit code 1 (+1834 bytes)" }), session: { tool: undefined } },
    {
      rec: makeRec({
        k: "assistant",
        t: t + 5,
        x: "One test fails: after a magic link sign-in the redirect drops the hash. The callback builds its URL from `location.pathname` only, so I am reading it.",
      }),
    },
    { rec: makeRec({ k: "tool", t: t + 6, tool: "Read", x: path }) },
    { rec: makeRec({ k: "result", t: t + 7, x: 'import { redirect } from "react-router"; (+2210 bytes)' }) },
    {
      rec: makeRec({ k: "tool", t: t + 8, tool: "Edit", x: path }),
      session: { status: "waiting", waitingFor: "permission prompt", pending: { tool: "Edit", input: path } },
    },
    {},
    {},
    {
      rec: makeRec({ k: "result", t: t + 11, x: `The file ${path} has been updated. (+64 bytes)` }),
      session: { status: "busy", waitingFor: undefined, pending: undefined },
    },
    {
      rec: makeRec({ k: "tool", t: t + 12, tool: "Bash", x: "cd frontend && bun test app/lib/auth.test.ts" }),
      session: { tool: { name: "Bash", input: "cd frontend && bun test app/lib/auth.test.ts", runningForSeconds: 1 } },
    },
    {},
    { rec: makeRec({ k: "result", t: t + 14, x: "13 pass (+310 bytes)" }), session: { tool: undefined } },
    {
      rec: makeRec({
        k: "assistant",
        t: t + 15,
        x: "Fixed. The callback keeps the query string and the hash now, and a new test signs in from /board?view=wide#ticket-142 and lands back there.",
      }),
      session: { status: "idle" },
    },
    {},
    {},
  ];
}

/** Calls `step(0)`, `step(1)`, ... every `ms`, the first after `first` ms, until the story
 *  goes. For the stories that play motion. */
export function useTicker(ms: number, step: (i: number) => void, first = ms) {
  const latest = useRef(step);
  latest.current = step;
  useEffect(() => {
    let i = 0;
    let timer = window.setTimeout(function tick() {
      latest.current(i++);
      timer = window.setTimeout(tick, ms);
    }, first);
    return () => window.clearTimeout(timer);
  }, [ms, first]);
}
