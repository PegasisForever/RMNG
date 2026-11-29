// The Sessions pane's container against a fake server: the list it asks for, the stream it
// opens for a session, what a snapshot and a record draw, the calls a send and a key make, and
// the end of a session. The page is happy-dom (`@happy-dom/global-registrator`), the stream a
// fake `EventSource`, the server a fake `fetch`.
import { afterEach, beforeEach, describe, expect, jest, test } from "bun:test";
import { GlobalRegistrator } from "@happy-dom/global-registrator";

import type { AgentSession, Rec } from "~/lib/sessions";

if (!GlobalRegistrator.isRegistered) GlobalRegistrator.register();
(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;
const { act } = await import("react");
const { createRoot } = await import("react-dom/client");
const { default: SessionsContainer } = await import("./SessionsContainer");
const { clearDrafts } = await import("~/lib/chatDrafts");

class FakeEventSource {
  static CONNECTING = 0;
  static OPEN = 1;
  static CLOSED = 2;
  static all: FakeEventSource[] = [];
  readyState = FakeEventSource.CONNECTING;
  onopen: (() => void) | null = null;
  onerror: (() => void) | null = null;
  listeners = new Map<string, (e: { data: string }) => void>();
  constructor(public url: string) {
    FakeEventSource.all.push(this);
  }
  addEventListener(name: string, fn: (e: { data: string }) => void) {
    this.listeners.set(name, fn);
  }
  close() {
    this.readyState = FakeEventSource.CLOSED;
  }
  emit(name: string, data: unknown) {
    this.listeners.get(name)?.({ data: JSON.stringify(data) });
  }
}

type Call = { url: string; method: string; body: unknown };
let calls: Call[] = [];
/** What `GET .../sessions` answers. */
let listed: AgentSession[] = [];
/** What `POST .../message` answers. */
let messageAnswer: { status: number; body: string } = { status: 200, body: '{"ok":true,"via":"socket"}' };

const session = (o: Partial<AgentSession> = {}): AgentSession => ({
  id: "49a5c2e1-aaaa",
  agent: "claude",
  title: "Fix login redirect",
  status: "busy",
  since: Date.now() - 60_000,
  send: "socket",
  keys: true,
  ...o,
});

let root: ReturnType<typeof createRoot> | null = null;
let host: HTMLDivElement;
const saved = {
  fetch: globalThis.fetch,
  EventSource: globalThis.EventSource,
  IntersectionObserver: (globalThis as { IntersectionObserver?: unknown }).IntersectionObserver,
};

beforeEach(() => {
  calls = [];
  waitingCounts = [];
  listed = [session(), session({ id: "c81f0a92-bbbb", title: "Clean up caches", status: "idle", since: 1 })];
  messageAnswer = { status: 200, body: '{"ok":true,"via":"socket"}' };
  FakeEventSource.all = [];
  clearDrafts();
  (globalThis as { EventSource: unknown }).EventSource = FakeEventSource;
  // No IntersectionObserver: the pane counts as on the screen
  (globalThis as { IntersectionObserver?: unknown }).IntersectionObserver = undefined;
  globalThis.fetch = (async (input: string | URL | Request, init?: RequestInit) => {
    const url = String(input);
    const method = init?.method ?? "GET";
    calls.push({ url, method, body: init?.body ? JSON.parse(String(init.body)) : undefined });
    if (method === "GET") return new Response(JSON.stringify({ sessions: listed }), { status: 200 });
    if (url.endsWith("/message")) return new Response(messageAnswer.body, { status: messageAnswer.status });
    return new Response(null, { status: 204 });
  }) as typeof fetch;
  host = document.createElement("div");
  document.body.appendChild(host);
});

afterEach(() => {
  act(() => root?.unmount());
  root = null;
  host.remove();
  globalThis.fetch = saved.fetch;
  (globalThis as { EventSource: unknown }).EventSource = saved.EventSource;
  (globalThis as { IntersectionObserver?: unknown }).IntersectionObserver = saved.IntersectionObserver;
});

/** Let the fetches answer and React draw. */
const settle = () => act(() => new Promise((r) => setTimeout(r, 0)));
const text = () => host.textContent ?? "";
const button = (label: string) =>
  [...host.querySelectorAll("button")].find((b) => b.getAttribute("aria-label") === label || b.textContent?.trim() === label) as
    | HTMLButtonElement
    | undefined;

/** What `onWaiting` was told, in order. */
let waitingCounts: number[] = [];

async function show(props: { archived?: boolean; active?: boolean } = {}) {
  root ??= createRoot(host);
  act(() =>
    root!.render(
      <SessionsContainer
        cloneId="pega-we-142"
        active={props.active ?? true}
        archived={props.archived}
        onWaiting={(n) => waitingCounts.push(n)}
      />,
    ),
  );
  await settle();
}

/** Hold a button down for `ms`, as a finger does. */
async function hold(el: HTMLElement, ms: number) {
  act(() => {
    el.dispatchEvent(new PointerEvent("pointerdown", { bubbles: true, button: 0, pointerId: 1 }));
  });
  await act(() => new Promise((r) => setTimeout(r, ms)));
  act(() => {
    el.dispatchEvent(new PointerEvent("pointerup", { bubbles: true, button: 0, pointerId: 1 }));
  });
  await settle();
}

async function openFirst() {
  await show();
  const row = [...host.querySelectorAll("li button")][0] as HTMLButtonElement;
  act(() => row.click());
  await settle();
  return FakeEventSource.all.at(-1)!;
}

function type(value: string) {
  const area = host.querySelector("textarea")!;
  const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(area), "value")!.set!;
  act(() => {
    setter.call(area, value);
    area.dispatchEvent(new Event("input", { bubbles: true }));
  });
}

describe("the list", () => {
  test("asks for the clone's sessions and draws them busy first", async () => {
    await show();
    expect(calls[0]).toEqual({ url: "/api/hosts/pega-we-142/sessions", method: "GET", body: undefined });
    expect(text()).toContain("Fix login redirect");
    expect(text().indexOf("Fix login redirect")).toBeLessThan(text().indexOf("Clean up caches"));
  });

  test("while the switch is on the assistant it asks only for the waiting count, and nothing for an archived clone", async () => {
    listed = [session(), session({ id: "c81f0a92-bbbb", status: "waiting", waitingFor: "permission prompt" })];
    await show({ active: false });
    expect(calls).toHaveLength(1);
    expect(waitingCounts.at(-1)).toBe(1);
    // No stream for a session while the switch is away
    expect(FakeEventSource.all).toHaveLength(0);
    act(() => root!.unmount());
    root = null;
    expect(waitingCounts.at(-1)).toBe(0);
    calls = [];
    await show({ archived: true });
    expect(calls).toHaveLength(0);
    expect(text()).toContain("archived");
  });

  test("a failed list shows the server's sentence", async () => {
    globalThis.fetch = (async () => new Response("unknown clone 'pega-we-142'", { status: 404 })) as unknown as typeof fetch;
    await show();
    expect(text()).toContain("unknown clone 'pega-we-142'");
  });
});

describe("a session", () => {
  test("opens its stream and draws the snapshot, then each record", async () => {
    const es = await openFirst();
    expect(es.url).toBe("/api/hosts/pega-we-142/sessions/49a5c2e1-aaaa/events?tail=80&full=0");
    const records: Rec[] = [{ k: "user", t: 1, x: "fix the redirect", op: true }];
    act(() => es.emit("message", { session: session(), records }));
    expect(text()).toContain("fix the redirect");
    act(() => es.emit("record", { k: "assistant", t: 2, x: "Looking at the callback." }));
    expect(text()).toContain("Looking at the callback.");
    act(() => es.emit("session", session({ status: "waiting", waitingFor: "permission prompt" })));
    expect(text()).toContain("waiting: permission prompt");
  });

  test("Full opens the stream again with full=1", async () => {
    await openFirst();
    act(() => button("Full")!.click());
    await settle();
    expect(FakeEventSource.all.at(-1)!.url).toContain("full=1");
    expect(FakeEventSource.all.at(-2)!.readyState).toBe(FakeEventSource.CLOSED);
  });

  test("Send posts the text with priority next and shows it as sent", async () => {
    const es = await openFirst();
    act(() => es.emit("message", { session: session(), records: [] }));
    type("keep the hash too");
    act(() => host.querySelector("form")!.requestSubmit());
    await settle();
    const post = calls.find((c) => c.method === "POST")!;
    expect(post).toEqual({
      url: "/api/hosts/pega-we-142/sessions/49a5c2e1-aaaa/message",
      method: "POST",
      body: { text: "keep the hash too", priority: "next" },
    });
    expect(text()).toContain("keep the hash too");
    expect(text()).toContain("Sent through the messaging socket");
    expect(host.querySelector("textarea")!.value).toBe("");
    // The record of it takes its place, once: the server sends a socket message back as an
    // operator record with RMNG's wrapper taken off
    act(() => es.emit("record", { k: "user", t: Math.floor(Date.now() / 1000), x: "keep the hash too", op: true }));
    await settle();
    expect(text()).not.toContain("Sent through the messaging socket");
    expect(text()).toContain("Delivered · through the messaging socket");
    expect(text().split("keep the hash too")).toHaveLength(2);
  });

  test("Interrupt and send posts priority now after a 600 ms press, and nothing for a click", async () => {
    const es = await openFirst();
    act(() => es.emit("message", { session: session(), records: [] }));
    type("stop and summarize");
    act(() => button("Interrupt and send")!.click());
    await hold(button("Interrupt and send")!, 200);
    expect(calls.find((c) => c.method === "POST")).toBeUndefined();
    await hold(button("Interrupt and send")!, 700);
    expect(calls.find((c) => c.method === "POST")!.body).toEqual({ text: "stop and summarize", priority: "now" });
  });

  test("a send in flight holds up its own session only", async () => {
    listed = [session(), session({ id: "c81f0a92-bbbb", title: "Clean up caches", status: "idle", since: 1 })];
    // The message POST never answers
    const answer = globalThis.fetch;
    globalThis.fetch = (async (input: string | URL | Request, init?: RequestInit) =>
      init?.method === "POST" ? new Promise<Response>(() => {}) : answer(input, init)) as typeof fetch;
    const es = await openFirst();
    act(() => es.emit("message", { session: session(), records: [] }));
    type("first");
    act(() => host.querySelector("form")!.requestSubmit());
    await settle();
    expect(text()).toContain("Sending…");
    type("second");
    expect(button("Send: the session reads it when its current step is done")!.disabled).toBe(true);
    // The other session's Send is free
    act(() => button("Back to the sessions")!.click());
    await settle();
    const other = [...host.querySelectorAll("li button")].find((b) => b.textContent?.includes("Clean up caches")) as HTMLButtonElement;
    act(() => other.click());
    await settle();
    act(() => FakeEventSource.all.at(-1)!.emit("message", { session: listed[1], records: [] }));
    type("to the other one");
    expect(button("Send: the session reads it when its current step is done")!.disabled).toBe(false);
  });

  test("a refused send puts the text back and says why", async () => {
    messageAnswer = { status: 409, body: "session takes no messages" };
    const es = await openFirst();
    act(() => es.emit("message", { session: session(), records: [] }));
    type("continue");
    act(() => host.querySelector("form")!.requestSubmit());
    await settle();
    expect(text()).toContain("session takes no messages");
    expect(host.querySelector("textarea")!.value).toBe("continue");
    expect(text()).not.toContain("Sending…");
  });

  test("a refused send puts its text back before what was typed while it was on its way", async () => {
    // The message POST answers when the test says
    let answer: (r: Response) => void = () => {};
    const list = globalThis.fetch;
    globalThis.fetch = (async (input: string | URL | Request, init?: RequestInit) =>
      init?.method === "POST" ? new Promise<Response>((r) => (answer = r)) : list(input, init)) as typeof fetch;
    const es = await openFirst();
    act(() => es.emit("message", { session: session(), records: [] }));
    type("continue");
    act(() => host.querySelector("form")!.requestSubmit());
    await settle();
    expect(host.querySelector("textarea")!.value).toBe("");
    type("and run the tests");
    await act(async () => answer(new Response("session takes no messages", { status: 409 })));
    await settle();
    expect(text()).toContain("session takes no messages");
    expect(host.querySelector("textarea")!.value).toBe("continue\n\nand run the tests");
    // The draft has both too: the session opened again shows them
    act(() => button("Back to the sessions")!.click());
    await settle();
    act(() => ([...host.querySelectorAll("li button")][0] as HTMLButtonElement).click());
    await settle();
    expect(host.querySelector("textarea")!.value).toBe("continue\n\nand run the tests");
  });

  test("a session that ends before its first snapshot does not say it is loading", async () => {
    jest.useFakeTimers();
    try {
      const poll = (ms = 3_000) =>
        act(async () => {
          jest.advanceTimersByTime(ms);
          for (let i = 0; i < 20; i++) await Promise.resolve();
        });
      root ??= createRoot(host);
      act(() => root!.render(<SessionsContainer cloneId="pega-we-142" active />));
      await poll(0);
      act(() => ([...host.querySelectorAll("li button")][0] as HTMLButtonElement).click());
      await poll(0);
      expect(text()).toContain("Loading the transcript…");
      // The stream sends nothing (a 404), and two lists in a row miss the session
      listed = [listed[1]];
      await poll();
      await poll();
      expect(text()).toContain("This session ended.");
      expect(text()).not.toContain("Loading the transcript…");
      expect(text()).toContain("No transcript.");
    } finally {
      jest.useRealTimers();
    }
  });

  test("a key posts to the pane, one at a time, and shows a check when it went in", async () => {
    // The key's POST answers when the test says
    let answer: (r: Response) => void = () => {};
    const list = globalThis.fetch;
    globalThis.fetch = (async (input: string | URL | Request, init?: RequestInit) => {
      if (!String(input).endsWith("/keys")) return list(input, init);
      calls.push({ url: String(input), method: "POST", body: JSON.parse(String(init!.body)) });
      return new Promise<Response>((r) => (answer = r));
    }) as typeof fetch;
    const es = await openFirst();
    act(() => es.emit("message", { session: session({ status: "waiting", waitingFor: "permission prompt" }), records: [] }));
    act(() => button("Press 1 in the session's pane")!.click());
    await settle();
    // A second press while the first is on its way does nothing
    act(() => button("Press 1 in the session's pane")!.click());
    await settle();
    const keys = () => calls.filter((c) => c.url.endsWith("/keys"));
    expect(keys()).toEqual([{ url: "/api/hosts/pega-we-142/sessions/49a5c2e1-aaaa/keys", method: "POST", body: { keys: ["1"] } }]);
    expect(button("Press 1 in the session's pane")!.getAttribute("aria-disabled")).toBe("true");
    await act(async () => answer(new Response(null, { status: 204 })));
    await settle();
    expect(button("Press 1 in the session's pane")!.querySelector(".rmng-draw")).not.toBeNull();
    expect(button("Press 1 in the session's pane")!.getAttribute("aria-disabled")).toBeNull();
    act(() => button("Press Esc in the session's pane")!.click());
    await settle();
    expect(keys().at(-1)!.body).toEqual({ keys: ["Escape"] });
  });

  test("while the session works, Esc interrupts it only after a 600 ms press", async () => {
    const es = await openFirst();
    act(() => es.emit("message", { session: session(), records: [] }));
    const esc = button("Press Esc in the session's pane (press and hold)")!;
    act(() => esc.click());
    await hold(esc, 200);
    expect(calls.find((c) => c.url.endsWith("/keys"))).toBeUndefined();
    await hold(esc, 700);
    expect(calls.find((c) => c.url.endsWith("/keys"))!.body).toEqual({ keys: ["Escape"] });
  });

  test("the field keeps the focus after a send from the button", async () => {
    const es = await openFirst();
    act(() => es.emit("message", { session: session(), records: [] }));
    type("keep the hash too");
    const send = button("Send: the session reads it when its current step is done")!;
    act(() => send.focus());
    act(() => send.click());
    await settle();
    expect(calls.find((c) => c.method === "POST")?.body).toEqual({ text: "keep the hash too", priority: "next" });
    expect(document.activeElement?.tagName).toBe("TEXTAREA");
  });

  test("a read-only session says why, with no composer", async () => {
    listed = [session({ agent: "cursor", send: null, keys: false })];
    const es = await openFirst();
    act(() => es.emit("message", { session: listed[0], records: [] }));
    expect(host.querySelector("textarea")).toBeNull();
    expect(text()).toContain("Read only.");
  });

  test("gone closes the stream for good and the composer goes", async () => {
    const es = await openFirst();
    act(() => es.emit("message", { session: session(), records: [] }));
    act(() => es.emit("gone", {}));
    await settle();
    expect(es.readyState).toBe(FakeEventSource.CLOSED);
    expect(text()).toContain("This session ended.");
    expect(host.querySelector("textarea")).toBeNull();
    expect(FakeEventSource.all).toHaveLength(1);
  });

  test("Back returns to the list and closes the stream", async () => {
    const es = await openFirst();
    act(() => button("Back to the sessions")!.click());
    await settle();
    expect(es.readyState).toBe(FakeEventSource.CLOSED);
    expect(text()).toContain("Clean up caches");
  });

  test("the focus goes to the way back when a session opens, and back to its row after", async () => {
    await openFirst();
    expect(document.activeElement?.getAttribute("aria-label")).toBe("Back to the sessions");
    act(() => button("Back to the sessions")!.click());
    await settle();
    expect(document.activeElement?.closest("[data-flip]")?.getAttribute("data-flip")).toBe("49a5c2e1-aaaa");
  });

  test("one list without the open session does not end it; two in a row do", async () => {
    // The list's timer is a fake one, so the test does not wait 3 s for each poll
    jest.useFakeTimers();
    try {
      /** Let the fetches answer and React draw, `ms` later. */
      const poll = (ms = 3_000) =>
        act(async () => {
          jest.advanceTimersByTime(ms);
          for (let i = 0; i < 20; i++) await Promise.resolve();
        });
      root ??= createRoot(host);
      act(() => root!.render(<SessionsContainer cloneId="pega-we-142" active />));
      await poll(0);
      act(() => ([...host.querySelectorAll("li button")][0] as HTMLButtonElement).click());
      await poll(0);
      const es = FakeEventSource.all.at(-1)!;
      act(() => es.emit("message", { session: session(), records: [] }));
      const all = listed;
      listed = [all[1]];
      await poll();
      expect(calls.filter((c) => c.method === "GET")).toHaveLength(2);
      expect(text()).not.toContain("This session ended.");
      expect(host.querySelector("textarea")).not.toBeNull();
      expect(es.readyState).not.toBe(FakeEventSource.CLOSED);
      // Back in the next list: the count starts again
      listed = all;
      await poll();
      listed = [all[1]];
      await poll();
      expect(text()).not.toContain("This session ended.");
      await poll();
      expect(calls.filter((c) => c.method === "GET")).toHaveLength(5);
      expect(text()).toContain("This session ended.");
      expect(es.readyState).toBe(FakeEventSource.CLOSED);
    } finally {
      jest.useRealTimers();
    }
  });

  test("a new snapshot of the same stream keeps the records the transcript already has", async () => {
    const es = await openFirst();
    const first: Rec[] = [{ k: "user", t: 1, x: "fix the redirect", op: true }];
    act(() => es.emit("message", { session: session(), records: first }));
    act(() => es.emit("record", { k: "assistant", t: 2, x: "Looking at the callback." }));
    // The stream comes back with only its newest record and one that came meanwhile
    act(() =>
      es.emit("message", {
        session: session(),
        records: [
          { k: "assistant", t: 2, x: "Looking at the callback." },
          { k: "assistant", t: 3, x: "Found it." },
        ],
      }),
    );
    expect(text()).toContain("fix the redirect");
    expect(text().split("Looking at the callback.")).toHaveLength(2);
    expect(text()).toContain("Found it.");
  });
});
