// The transcript's motion rules, on a page (happy-dom): what arrives while the transcript is
// open moves, what a snapshot brings does not, and a sent message's record takes the message's
// place on the screen instead of coming in again.
import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import { GlobalRegistrator } from "@happy-dom/global-registrator";

import type { AgentSession, Rec, SentMessage } from "~/lib/sessions";

if (!GlobalRegistrator.isRegistered) GlobalRegistrator.register();
(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;
const { act } = await import("react");
const { createRoot } = await import("react-dom/client");
const { SessionView } = await import("./SessionView");
const { makeRec, makeSent, sessionBusy, sessionCodexIdle, sessionCursor, sessionsNow } = await import("./__fixtures__/sessions");

const nowS = Math.floor(sessionsNow / 1000);
const base: Rec[] = [
  makeRec({ k: "user", op: true, t: nowS - 60, x: "Fix the redirect." }),
  makeRec({ k: "assistant", t: nowS - 50, x: "Reading the callback route." }),
];

let root: ReturnType<typeof createRoot>;
let host: HTMLDivElement;

beforeEach(() => {
  host = document.createElement("div");
  document.body.appendChild(host);
  root = createRoot(host);
});

afterEach(() => {
  act(() => root.unmount());
  host.remove();
});

function draw(
  records: Rec[],
  { snapshot = 1, sent = [] as SentMessage[], session = sessionBusy as AgentSession, loading = false, gone = false } = {},
) {
  act(() =>
    root.render(
      <SessionView
        session={session}
        records={records}
        sent={sent}
        snapshot={snapshot}
        loading={loading}
        gone={gone}
        full={false}
        onFullChange={() => {}}
        input=""
        onInputChange={() => {}}
        onSend={() => {}}
        onKey={() => {}}
        onBack={() => {}}
        now={sessionsNow}
        locale="en-GB"
      />,
    ),
  );
}

const words = () => host.querySelectorAll(".rmng-word").length;

describe("the transcript's motion", () => {
  test("a snapshot's records draw still; a record that arrives after it reveals its words", () => {
    draw(base);
    expect(words()).toBe(0);
    draw([...base, makeRec({ k: "assistant", t: nowS - 10, x: "The callback drops the hash." })]);
    expect(words()).toBe(5);
  });

  test("a new snapshot is backfill again, even with records the transcript has not shown", () => {
    draw(base);
    draw([...base, makeRec({ k: "assistant", t: nowS - 10, x: "Found it." })], { snapshot: 2 });
    expect(words()).toBe(0);
  });

  test("a sent message's record takes its place: the same bubble, once, now delivered", () => {
    const m = makeSent({ text: "Keep the hash too.", at: sessionsNow - 5_000, via: "socket" });
    draw(base, { sent: [m] });
    const bubble = host.querySelector(`[data-bubble="${m.id}"]`);
    expect(bubble?.textContent).toBe("Keep the hash too.");
    const withRecord = [...base, makeRec({ k: "user", op: true, t: nowS - 3, x: "Keep the hash too." })];
    draw(withRecord, { sent: [m] });
    expect(host.querySelector(`[data-bubble="${m.id}"]`)).toBe(bubble);
    expect(host.textContent?.split("Keep the hash too.")).toHaveLength(2);
    expect(host.textContent).toContain("Delivered · through the messaging socket");
    // The container drops the message; the record keeps its place and its line
    draw(withRecord, { sent: [] });
    expect(host.querySelector(`[data-bubble="${m.id}"]`)).toBe(bubble);
    expect(host.textContent).toContain("Delivered");
  });
});

describe("the transcript's looks", () => {
  test("a Codex prompt is the operator's green bubble, and a message sent to it stays one when its record comes", () => {
    const prompt = makeRec({ k: "user", t: nowS - 60, x: "Port the usage poll." });
    draw([prompt], { session: sessionCodexIdle });
    expect(host.querySelectorAll(".glass-green")).toHaveLength(1);
    const m = makeSent({ text: "Keep the old route for a week.", at: sessionsNow - 5_000, via: "tmux" });
    draw([prompt], { session: sessionCodexIdle, sent: [m] });
    const bubble = host.querySelector(`[data-bubble="${m.id}"]`);
    draw([prompt, makeRec({ k: "user", t: nowS - 3, x: "Keep the old route for a week." })], { session: sessionCodexIdle, sent: [m] });
    expect(host.querySelector(`[data-bubble="${m.id}"]`)).toBe(bubble);
    expect(host.textContent).toContain("Delivered · typed into the tmux pane");
    expect(host.querySelectorAll(".glass-green")).toHaveLength(2);
  });

  test("a subagent's run has one line along it: each record after the first reaches up to the one before", () => {
    draw([
      ...base,
      makeRec({ k: "user", sc: true, a: "read:api", t: nowS - 40, x: "Read the routes." }),
      makeRec({ k: "tool", sc: true, a: "read:api", t: nowS - 39, tool: "Read", x: "routes.ts" }),
      makeRec({ k: "assistant", sc: true, a: "read:api", t: nowS - 38, x: "Two routes." }),
    ]);
    const runs = [...host.querySelectorAll(".border-l-2")];
    expect(runs).toHaveLength(3);
    expect(runs.map((r) => r.classList.contains("-mt-2"))).toEqual([false, true, true]);
  });

  test("the thread is a log, and the status line is read out when it changes", () => {
    draw(base);
    expect(host.querySelector('[role="log"]')?.getAttribute("aria-live")).toBe("polite");
    expect(host.querySelector('p[aria-live="polite"]')?.textContent).toContain("working");
  });
});

describe("the transcript's end", () => {
  /** The thread's box as a page lays it out: 200 px high, its end at a scroll of 800. */
  function layOut() {
    const box = host.querySelector<HTMLElement>("[data-transcript]")!;
    const list = host.querySelector<HTMLElement>('[role="log"]')!;
    Object.defineProperty(box, "clientHeight", { configurable: true, value: 200 });
    box.getBoundingClientRect = () => new DOMRect(0, 0, 300, 200);
    list.getBoundingClientRect = () => new DOMRect(0, 0, 300, 1000 - box.scrollTop);
    return box;
  }
  const scrollTo = (box: HTMLElement, top: number) =>
    act(() => {
      box.scrollTop = top;
      box.dispatchEvent(new Event("scroll"));
    });
  const pill = () => host.querySelector<HTMLButtonElement>('button[aria-label$="new, go to the end"]')!;
  const more = (n: number) => Array.from({ length: n }, (_, i) => makeRec({ k: "assistant", t: nowS - 9 + i, x: `Step ${i + 1}.` }));

  test("what comes while the pill's press glides to the end is followed, and the pill stays away", () => {
    draw(base);
    const box = layOut();
    scrollTo(box, 100);
    draw([...base, ...more(1)]);
    expect(pill().getAttribute("aria-label")).toBe("1 new, go to the end");
    // The glide is on its way: one of its scroll events, far from the end
    box.scrollTo = () => scrollTo(box, 400);
    act(() => pill().click());
    expect(pill().dataset.shown).toBe("false");
    draw([...base, ...more(2)]);
    expect(pill().dataset.shown).toBe("false");
    expect(box.scrollTop).toBe(800);
  });

  test("the reader's own wheel during the glide takes the scroll back", () => {
    draw(base);
    const box = layOut();
    scrollTo(box, 100);
    draw([...base, ...more(1)]);
    box.scrollTo = () => scrollTo(box, 400);
    act(() => pill().click());
    act(() => {
      box.dispatchEvent(new WheelEvent("wheel", { bubbles: true, deltaY: -100 }));
    });
    scrollTo(box, 300);
    draw([...base, ...more(2)]);
    expect(pill().getAttribute("aria-label")).toBe("1 new, go to the end");
    expect(box.scrollTop).toBe(300);
  });
});

describe("the keyboard", () => {
  test("a button after Full takes the focus past the transcript to the message field", () => {
    draw(base);
    const skip = [...host.querySelectorAll("button")].find((b) => b.textContent === "Go to the message field")!;
    expect(skip.className).toBe("sr-only");
    act(() => skip.focus());
    expect(skip.className).not.toContain("sr-only");
    act(() => skip.click());
    expect(document.activeElement).toBe(host.querySelector("textarea"));
    // With no message field, there is no way to it
    draw(base, { session: sessionCursor });
    expect(host.textContent).not.toContain("Go to the message field");
    draw(base, { gone: true });
    expect(host.textContent).not.toContain("Go to the message field");
  });
});

describe("the empty transcript", () => {
  test("loads while the session lives, and an ended one says there is none", () => {
    draw([], { loading: true });
    expect(host.textContent).toContain("Loading the transcript…");
    draw([], { loading: true, gone: true });
    expect(host.textContent).not.toContain("Loading the transcript…");
    expect(host.textContent).toContain("No transcript.");
    draw([], {});
    expect(host.textContent).toContain("Nothing in the transcript yet.");
  });
});
