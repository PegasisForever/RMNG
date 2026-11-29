// The Sessions pane of the Assistant tab, network half: the clone's agent sessions and, once
// one is opened, its live transcript and the calls that type into it. Client-only,
// lazy-imported and keyed by clone id, as ChatContainer is.
//
// - The list is `GET /api/hosts/:id/sessions`, asked every 3 s while the pane is on the screen
//   (the Sessions side of the switch, in a tab that shows, in a page in front), and every 15 s
//   while the switch is on the assistant, for the count of waiting sessions on the switch
//   (`onWaiting`). It also tells when the open session has ended: two lists in a row without
//   it, as the server's stream counts (one read can miss a live session).
// - An open session is `GET .../sessions/:sid/events` through `openLiveEvents`, which rebuilds
//   a stream that went quiet (the server pings every 5 s): a snapshot `{session, records}`
//   first, then `record`, `session` and `gone` events. The stream is closed while the pane is
//   off the screen, and the next one starts with a fresh snapshot. A snapshot holds the
//   newest records only, so the older ones the transcript has stay in front of it
//   (`mergeSnapshot`); a change of Full takes the snapshot as it is.
// - A send is `POST .../message` (`next` or `now`), a key `POST .../keys`. The pane shows a sent
//   message itself until its record arrives (`transcriptItems`), and drops one whose record
//   does not come (`keepSent`). One send at a time per session, and one key at a time.
//
// The markup is SessionsView (the list) and SessionView (one session); a session slides in
// from the right over the list, and the list back in from the left (`Slide`). The focus goes
// with them: to the session's way back, then back to its row, the list scrolled where it was.
import { type RefObject, useCallback, useEffect, useRef, useState } from "react";

import { Slide } from "~/components/Motion";
import { type SessionsListPlace, SessionsView } from "~/components/SessionsView";
import { type KeyPress, SessionView } from "~/components/SessionView";
import { getDraft, setDraft } from "~/lib/chatDrafts";
import { browserLocale } from "~/lib/format";
import { openLiveEvents } from "~/lib/liveEvents";
import {
  type AgentSession,
  appendRecords,
  fetchSessions,
  keepSent,
  mergeSnapshot,
  priorKeys,
  type Rec,
  RECORDS_MAX,
  type SendPriority,
  sendingOf,
  sendSessionKeys,
  sendToSession,
  sessionEventsUrl,
  type SentMessage,
  type SessionSnapshot,
  sortSessions,
  unmatchedSent,
} from "~/lib/sessions";

/** How often the list is asked for while it is on the screen. */
const POLL_MS = 3_000;
/** How often while the switch is on the assistant: for the waiting count only. */
const BADGE_POLL_MS = 15_000;
/** How often the sent messages with no record are looked over (`keepSent`). */
const PRUNE_MS = 5_000;
/** How many lists in a row must miss the open session for it to count as ended. */
const GONE_MISSES = 2;
/** How long a key that went in shows its check. */
const KEY_DONE_MS = 1_200;

/** The pane is on the screen: in the viewport (not in a hidden tab, not slid away) and in a
 *  page in front. */
function useOnScreen(ref: RefObject<HTMLElement | null>): boolean {
  const [inView, setInView] = useState(false);
  const [front, setFront] = useState(true);
  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    if (typeof IntersectionObserver === "undefined") {
      setInView(true);
      return;
    }
    const io = new IntersectionObserver((entries) => setInView(entries.some((e) => e.isIntersecting)));
    io.observe(el);
    return () => io.disconnect();
  }, [ref]);
  useEffect(() => {
    const on = () => setFront(document.visibilityState !== "hidden");
    on();
    document.addEventListener("visibilitychange", on);
    return () => document.removeEventListener("visibilitychange", on);
  }, []);
  return inView && front;
}

/** The draft store's key for one session's composer. */
const draftKey = (cloneId: string, sid: string) => `session:${cloneId}:${sid}`;

export default function SessionsContainer({
  cloneId,
  archived = false,
  active,
  onWaiting,
}: {
  cloneId: string;
  archived?: boolean;
  /** The switch is on Sessions. */
  active: boolean;
  /** How many of the clone's sessions wait on the operator, each time that changes. */
  onWaiting?: (count: number) => void;
}) {
  const root = useRef<HTMLDivElement>(null);
  // The switch hides the other side's pane without taking it out of the layout, so the pane is
  // "visible" here while the switch is on the assistant too: then only the count is wanted
  const visible = useOnScreen(root);
  const onScreen = visible && active;
  const [now, setNow] = useState(() => Date.now());

  // ---- the list ----
  const [sessions, setSessions] = useState<AgentSession[] | null>(null);
  const [listError, setListError] = useState<string | null>(null);
  /** The open session's id (set below), for the list to count its misses against. */
  const openNow = useRef<string | null>(null);
  /** How many lists in a row did not have the open session. */
  const [misses, setMisses] = useState<{ id: string; n: number } | null>(null);
  useEffect(() => {
    if (!visible || archived) return;
    let disposed = false;
    let inFlight: AbortController | null = null;
    const load = () => {
      if (inFlight) return;
      const ctl = new AbortController();
      inFlight = ctl;
      fetchSessions(cloneId, ctl.signal)
        .then(
          (list) => {
            if (disposed) return;
            setSessions(sortSessions(list));
            setListError(null);
            const id = openNow.current;
            const listed = !id || list.some((s) => s.id === id);
            setMisses((m) => {
              if (!id) return null;
              if (listed) return m?.id === id && m.n === 0 ? m : { id, n: 0 };
              return { id, n: m?.id === id ? m.n + 1 : 1 };
            });
          },
          (e: Error) => {
            if (!disposed) setListError(e.message);
          },
        )
        .finally(() => {
          if (inFlight === ctl) inFlight = null;
          if (!disposed) setNow(Date.now());
        });
    };
    load();
    const timer = window.setInterval(load, active ? POLL_MS : BADGE_POLL_MS);
    return () => {
      disposed = true;
      window.clearInterval(timer);
      inFlight?.abort();
    };
  }, [cloneId, visible, active, archived]);

  // The waiting count, said when it changes, and 0 when the pane goes
  const onWaitingRef = useRef(onWaiting);
  onWaitingRef.current = onWaiting;
  const waiting = sessions?.filter((s) => s.status === "waiting").length ?? 0;
  useEffect(() => {
    onWaitingRef.current?.(waiting);
  }, [waiting]);
  useEffect(() => () => onWaitingRef.current?.(0), []);

  // ---- the open session ----
  const [openId, setOpenId] = useState<string | null>(null);
  // Also for a send that answers after the operator moved on
  openNow.current = openId;
  /** The row the session was opened from, until the stream's snapshot arrives. */
  const [opened, setOpened] = useState<AgentSession | null>(null);
  /** The open session's stream: its view, its records, and how many snapshots it has sent
   *  (the view draws a snapshot's records with no motion). */
  const [snapshot, setSnapshot] = useState<{
    session: AgentSession | null;
    records: Rec[];
    loading: boolean;
    n: number;
    /** The records are the stream's `full=1`. */
    full: boolean;
  }>({ session: null, records: [], loading: true, n: 0, full: false });
  /** The stream said the session ended. */
  const [ended, setEnded] = useState(false);
  const [full, setFull] = useState(false);
  const [error, setError] = useState<string | null>(null);
  /** Sent from this page, per session, until a record stands for each. */
  const [sent, setSent] = useState<Record<string, SentMessage[]>>({});
  const [input, setInput] = useState("");
  /** Whether a session or the list has moved since the pane first drew: from then on a change
   *  between them slides. */
  const moved = useRef(false);
  /** Where the list was when the open session was opened from it. */
  const [listPlace, setListPlace] = useState<SessionsListPlace | null>(null);
  /** The key in flight, or the one that just went in. */
  const [keyPress, setKeyPress] = useState<(KeyPress & { sid: string }) | null>(null);
  const keyBusy = useRef(false);
  const writeInput = useCallback(
    (text: string) => {
      setInput(text);
      if (openId) setDraft(draftKey(cloneId, openId), text);
    },
    [cloneId, openId],
  );

  const open = (sid: string, place: SessionsListPlace) => {
    moved.current = true;
    setOpenId(sid);
    setListPlace(place);
    setOpened(sessions?.find((s) => s.id === sid) ?? null);
    setSnapshot({ session: null, records: [], loading: true, n: 0, full: false });
    setEnded(false);
    setMisses(null);
    setError(null);
    setInput(getDraft(draftKey(cloneId, sid)));
  };
  const back = () => {
    moved.current = true;
    setOpenId(null);
    setError(null);
  };

  // The session ended: the stream said so, or two lists in a row no longer have it (a stream
  // that never opened, a 404, says nothing)
  const gone = ended || (openId !== null && misses?.id === openId && misses.n >= GONE_MISSES);

  useEffect(() => {
    if (!openId || !onScreen || gone) return;
    let close = () => {};
    const parse = <T,>(data: string): T | null => {
      try {
        return JSON.parse(data) as T;
      } catch {
        return null; // a malformed frame
      }
    };
    close = openLiveEvents(sessionEventsUrl(cloneId, openId, { full }), {
      message: (data) => {
        const snap = parse<SessionSnapshot>(data);
        if (!snap) return;
        const fresh = Array.isArray(snap.records) ? snap.records : [];
        setSnapshot((s) => ({
          session: snap.session ?? null,
          // The stream again (a reconnect, the pane back): the older records stay
          records: s.n > 0 && s.full === full ? mergeSnapshot(s.records, fresh, RECORDS_MAX) : appendRecords([], fresh, RECORDS_MAX),
          loading: false,
          n: s.n + 1,
          full,
        }));
      },
      record: (data) => {
        const rec = parse<Rec>(data);
        if (rec) setSnapshot((s) => ({ ...s, records: appendRecords(s.records, [rec]) }));
      },
      session: (data) => {
        const session = parse<AgentSession>(data);
        if (session) setSnapshot((s) => ({ ...s, session }));
      },
      gone: () => {
        setEnded(true);
        close();
      },
    });
    return () => close();
  }, [cloneId, openId, onScreen, gone, full]);

  // A record that stands for a sent message replaces it
  useEffect(() => {
    if (!openId) return;
    setSent((all) => {
      const mine = all[openId];
      if (!mine?.length) return all;
      const left = unmatchedSent(snapshot.records, mine);
      return left.length === mine.length ? all : { ...all, [openId]: left };
    });
  }, [openId, snapshot.records]);

  const listed = openId ? (sessions?.find((s) => s.id === openId) ?? null) : null;
  const session = snapshot.session ?? listed ?? opened;

  // A sent message whose record does not come is dropped (`keepSent`), in every session: the
  // open one by its stream's view, the others by the list
  const sessionOf = useRef<(sid: string) => AgentSession | null>(() => null);
  sessionOf.current = (sid) => (sid === openId && snapshot.session ? snapshot.session : (sessions?.find((s) => s.id === sid) ?? null));
  const anySent = Object.values(sent).some((list) => list.length > 0);
  useEffect(() => {
    if (!anySent) return;
    const timer = window.setInterval(() => {
      const at = Date.now();
      setSent((all) => {
        let changed = false;
        const next: Record<string, SentMessage[]> = {};
        for (const [sid, list] of Object.entries(all)) {
          const kept = keepSent(list, sessionOf.current(sid), at);
          if (kept.length !== list.length) changed = true;
          if (kept.length) next[sid] = kept;
        }
        return changed ? next : all;
      });
    }, PRUNE_MS);
    return () => window.clearInterval(timer);
  }, [anySent]);

  const sending = openId ? sendingOf(sent[openId]) : null;

  async function send(priority: SendPriority) {
    const sid = openId;
    const text = input.trim();
    if (!sid || !session?.send || !text || sendingOf(sent[sid])) return;
    const at = Date.now();
    const id = `sent-${at}`;
    const put = (f: (list: SentMessage[]) => SentMessage[]) => setSent((all) => ({ ...all, [sid]: f(all[sid] ?? []) }));
    // The records that already hold these words are an earlier message's
    const prior = priorKeys(snapshot.records, text);
    put((list) => [...list, { id, text, at, priority, sending: true, prior }]);
    writeInput("");
    setError(null);
    try {
      const via = await sendToSession(cloneId, sid, text, priority);
      put((list) => list.map((m) => (m.id === id ? { ...m, sending: false, via: via ?? undefined } : m)));
    } catch (e) {
      put((list) => list.filter((m) => m.id !== id));
      // The text goes back in its own session's box, wherever the operator is now, before
      // anything typed there since: the draft has it, kept in step with each keystroke
      const key = draftKey(cloneId, sid);
      const typed = getDraft(key);
      const back = typed.trim() ? `${text}\n\n${typed}` : text;
      setDraft(key, back);
      if (openNow.current === sid) setInput(back);
      setError((e as Error).message);
    }
  }

  // The check on a key that went in goes after a moment
  useEffect(() => {
    if (keyPress?.state !== "done") return;
    const t = window.setTimeout(() => setKeyPress((k) => (k === keyPress ? null : k)), KEY_DONE_MS);
    return () => window.clearTimeout(t);
  }, [keyPress]);

  async function pressKey(key: string) {
    const sid = openId;
    // One key at a time: a second "1" must not answer the next prompt too
    if (!sid || keyBusy.current) return;
    keyBusy.current = true;
    setKeyPress({ sid, key, state: "sending" });
    setError(null);
    try {
      await sendSessionKeys(cloneId, sid, [key]);
      setKeyPress({ sid, key, state: "done" });
    } catch (e) {
      setKeyPress(null);
      setError((e as Error).message);
    } finally {
      keyBusy.current = false;
    }
  }

  return (
    <div ref={root} className="flex min-h-0 flex-1 flex-col">
      {openId && session ? (
        <Slide key={`session:${openId}`} from="right" appear={moved.current}>
          <SessionView
            session={session}
            records={snapshot.records}
            sent={sent[openId] ?? []}
            snapshot={snapshot.n}
            loading={snapshot.loading}
            gone={gone}
            full={full}
            onFullChange={setFull}
            error={error}
            onDismissError={() => setError(null)}
            input={input}
            onInputChange={writeInput}
            sending={sending}
            onSend={send}
            onKey={pressKey}
            keyPress={keyPress?.sid === openId ? keyPress : null}
            onBack={back}
            autoFocus
            // The clock and the locale are read here, on the container's side of the seam
            now={now}
            locale={browserLocale()}
          />
        </Slide>
      ) : (
        <Slide key="list" from="left" appear={moved.current}>
          <SessionsView sessions={sessions} error={listError} archived={archived} now={now} onOpen={open} back={listPlace} />
        </Slide>
      )}
    </div>
  );
}
