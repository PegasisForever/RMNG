// The settings form's seed and save rules. These are the conditions a many-way component
// split is most likely to drop, because none of them belongs to any one section: what a blank
// config becomes, what a save trims, what it drops, and what it refuses to send at all.
import type { GroupMember } from "./wire/GroupMember";
import { expect, test } from "bun:test";

import { settingsDraftFrom, settingsPatch } from "./settingsDraft";
import type { AppConfigRedacted } from "~/lib/wire/AppConfigRedacted";

function config(overrides: Partial<AppConfigRedacted> = {}): AppConfigRedacted {
  return {
    setupComplete: true,
    docker: {
      hostnamePrefix: "pega-",
      cloneCpus: 16,
      cloneMemoryMb: 32768,
      homesParent: "tank/rmng/homes",
    },
    claude: { autoReset: false },
    codex: { autoReset: false },
    groups: [{ name: "pooled", accounts: [{ email: "alex@example.com" }] }],
    presets: [
      {
        name: "webapp",
        labels: ["WE", "frontend"],
        linearKey: "lin_api_fixture",
        group: "pooled",
        defaultForkClone: "",
        vars: [{ key: "TURBO_TEAM", value: "talktomedi" }],
        agentPlaybook: "",
        globalPrompt: "",
        startupScript: "",
        dockerfile: "FROM pegasis0/rmng-template:latest",
      },
    ],
    ssh: {
      authorizedKeys: ["ssh-ed25519 AAAA me@laptop"],
    },
    agentPlaybook: "playbook",
    globalPrompt: "prompt",
    judge: { provider: "codex", geminiKey: "" },
    assistant: { url: "", serverUrl: "" },
    voice: {
      enabled: true,
      liveModel: "",
      voice: "",
      languageCode: "",
      tapOnlyDestructive: true,
      spokenMarker: true,
    },
    vertex: {
      serviceAccount: "",
      serviceAccountEmail: "",
      serviceAccountProject: "",
      serviceAccountSet: false,
      project: "",
      location: "",
    },
    ...overrides,
  };
}

/** The patch, narrowed to the shape the tests read. */
type Patch = {
  docker: { hostnamePrefix: string };
  claude: { autoReset: boolean };
  codex: { autoReset: boolean };
  groups: { name: string; accounts: GroupMember[] }[];
  presets: {
    name: string;
    labels: string[];
    linearKey: string;
    group: string;
    defaultForkClone: string;
    vars: { key: string; value: string }[];
    agentPlaybook: string;
    globalPrompt: string;
    dockerfile: string;
  }[];
  judge: { provider: string; geminiKey: string };
  assistant: { url: string; serverUrl: string };
  voice: {
    enabled: boolean;
    liveModel: string;
    voice: string;
    languageCode: string;
    tapOnlyDestructive: boolean;
    spokenMarker: boolean;
  };
  vertex: { serviceAccount: string; project: string; location: string };
};

const patch = (draft: ReturnType<typeof settingsDraftFrom>) =>
  settingsPatch(draft) as Patch;

// --- seeding the form ---------------------------------------------------------------------

test("a preset with no pool default is seeded with the first pool", () => {
  // A preset always names a default: a blank from an older server reads as the first
  // pool, while `"none"` (any group) seeds as-is.
  const blank = config({
    presets: [{ ...config().presets[0], group: "" }],
  });
  expect(settingsDraftFrom(blank).presets[0].group).toBe("pooled");

  const any = config({
    presets: [{ ...config().presets[0], group: "none" }],
  });
  expect(settingsDraftFrom(any).presets[0].group).toBe("none");
});

test("the form never shares an array with the config it was seeded from", () => {
  // Both sides would otherwise be the same object, and a save that re-seeds from the server's
  // answer would be comparing a value against itself.
  const c = config();
  const draft = settingsDraftFrom(c);

  expect(draft.groups[0].accounts).not.toBe(c.groups[0].accounts);
});

// --- what a save sends --------------------------------------------------------------------

test("the docker patch names only the fields the panel still edits", () => {
  // Hostname prefix + sizing. The subnet, socket, and images are hardcoded on the server.
  const draft = settingsDraftFrom(config());

  expect(Object.keys(patch(draft).docker).sort()).toEqual([
    "cloneCpus",
    "cloneMemoryMb",
    "hostnamePrefix",
  ]);
});

test("a half-typed pool is dropped rather than saved unnamed", () => {
  const draft = settingsDraftFrom(config());
  draft.groups = [
    { name: "  pooled  ", accounts: [{ email: "alex@example.com" }] },
    { name: "   ", accounts: [{ email: "sam@example.com" }] },
  ];

  expect(patch(draft).groups).toEqual([
    { name: "pooled", accounts: [{ email: "alex@example.com" }] },
  ]);
});

test("two scopes for one email save as a single untagged row", () => {
  // One email naming two accounts: the grid keeps one row per address, so both
  // scopes present save as untagged (both sides) rather than skewing selection.
  const draft = settingsDraftFrom(config());
  draft.groups = [
    {
      name: "team",
      accounts: [
        { email: "a@x.com", provider: "claude" },
        { email: "a@x.com", provider: "codex" },
        { email: "b@x.com" },
      ],
    },
  ];

  expect(patch(draft).groups).toEqual([
    { name: "team", accounts: [{ email: "a@x.com" }, { email: "b@x.com" }] },
  ]);
});

test("repeated pool members are deduped", () => {
  // The checkbox editor cannot produce a duplicate, but a hand-edited config can, and a
  // repeated email would skew group selection.
  const draft = settingsDraftFrom(config());
  draft.groups = [
    {
      name: "team",
      accounts: [
        { email: "a@x.com" },
        { email: "a@x.com", provider: "claude" },
        { email: "b@x.com" },
      ],
    },
  ];

  expect(patch(draft).groups).toEqual([
    {
      name: "team",
      accounts: [{ email: "a@x.com" }, { email: "b@x.com" }],
    },
  ]);
});

test("a half-typed preset is dropped, and the rest are trimmed", () => {
  const draft = settingsDraftFrom(config());
  draft.presets = [
    { ...draft.presets[0], name: "  webapp  " },
    { ...draft.presets[0], name: "" },
  ];

  const saved = patch(draft).presets;
  expect(saved).toHaveLength(1);
  expect(saved[0].name).toBe("webapp");
});

test("the labels string is split back into team keys, blanks dropped", () => {
  const draft = settingsDraftFrom(config());
  draft.presets = [{ ...draft.presets[0], labels: " WE , , frontend ,, " }];

  expect(patch(draft).presets[0].labels).toEqual(["WE", "frontend"]);
});

test("a blank Dockerfile resets to the default base on save", () => {
  const draft = settingsDraftFrom(config());
  draft.presets = [{ ...draft.presets[0], dockerfile: "   " }];

  expect(patch(draft).presets[0].dockerfile).toBe(
    "FROM pegasis0/rmng-template:latest",
  );
});

test("preset env vars survive the round trip, half-typed rows included", () => {
  // The rows go to the server as the operator left them: it is the server that trims keys
  // and drops the blank-key ones, so the form does not have to police a row still being
  // typed. A row whose VALUE is blank is a real setting (`KEY=` clears an inherited value)
  // and must reach the patch intact.
  const draft = settingsDraftFrom(config());
  expect(draft.presets[0].vars).toEqual([
    { key: "TURBO_TEAM", value: "talktomedi" },
  ]);

  draft.presets = [
    {
      ...draft.presets[0],
      vars: [
        { key: "TURBO_TEAM", value: "talktomedi" },
        { key: "", value: "" },
        { key: "BLANK", value: "" },
      ],
    },
  ];
  expect(patch(draft).presets[0].vars).toEqual([
    { key: "TURBO_TEAM", value: "talktomedi" },
    { key: "", value: "" },
    { key: "BLANK", value: "" },
  ]);
});

test("a blank Linear key is sent as-is, clearing the stored one", () => {
  const draft = settingsDraftFrom(config());
  draft.presets = [{ ...draft.presets[0], linearKey: "" }];
  expect(patch(draft).presets[0].linearKey).toBe("");
});

test("a blank pool default falls back to the first pool", () => {
  // A preset always names a default: a blank (only reachable from an older save) reads
  // as the first pool, while `"none"` (any group) is a real choice that survives as-is.
  const draft = settingsDraftFrom(config());
  draft.presets = [{ ...draft.presets[0], group: "" }];

  expect(patch(draft).presets[0].group).toBe("pooled");
});

test("any group survives the round trip", () => {
  const draft = settingsDraftFrom(config());
  draft.presets = [{ ...draft.presets[0], group: "none" }];

  expect(patch(draft).presets[0].group).toBe("none");
});

test("the fork default is trimmed, blank means newest", () => {
  const draft = settingsDraftFrom(config());
  draft.presets = [{ ...draft.presets[0], defaultForkClone: "  pega-x  " }];
  expect(patch(draft).presets[0].defaultForkClone).toBe("pega-x");

  const blank = settingsDraftFrom(config());
  blank.presets = [{ ...blank.presets[0], defaultForkClone: "   " }];
  expect(patch(blank).presets[0].defaultForkClone).toBe("");
});

test("the cosmetic account order is never part of the patch", () => {
  // The pool is unordered as far as the server is concerned, so the order stays in the
  // browser. Nothing in the patch names it.
  expect(Object.keys(patch(settingsDraftFrom(config())))).not.toContain(
    "acctOrder",
  );
});

test("the judge key round-trips verbatim like a Linear key", () => {
  const seeded = settingsDraftFrom(config());
  expect(seeded.judge.provider).toBe("codex");
  expect(seeded.judge.geminiKey).toBe("");
  expect(patch(seeded).judge.geminiKey).toBe("");

  const withKey = settingsDraftFrom(
    config({ judge: { provider: "gemini", geminiKey: "K" } }),
  );
  expect(withKey.judge.provider).toBe("gemini");
  expect(patch(withKey).judge.geminiKey).toBe("K");
});

test("Talk's settings round-trip, and a cleared voice or language goes out as its clearing word", () => {
  const seeded = settingsDraftFrom(
    config({
      voice: {
        enabled: false,
        liveModel: "gemini-3.8-live",
        voice: "Kore",
        languageCode: "en-US",
        tapOnlyDestructive: false,
        spokenMarker: false,
      },
    }),
  );
  expect(patch(seeded).voice).toEqual({
    enabled: false,
    liveModel: "gemini-3.8-live",
    voice: "Kore",
    languageCode: "en-US",
    tapOnlyDestructive: false,
    spokenMarker: false,
  });

  // The server stores the clearing words. The form shows them as blank.
  const stored = settingsDraftFrom(
    config({ voice: { ...config().voice, voice: "default", languageCode: "AUTO" } }),
  );
  expect(stored.voice.voice).toBe("");
  expect(stored.voice.languageCode).toBe("");

  const cleared = { ...seeded, voice: { ...seeded.voice, voice: " ", languageCode: "" } };
  expect(patch(cleared).voice.voice).toBe("default");
  expect(patch(cleared).voice.languageCode).toBe("auto");

  // A cleared model goes out as its clearing word too, and a stored one reads as blank.
  const noModel = { ...seeded, voice: { ...seeded.voice, liveModel: "  " } };
  expect(patch(noModel).voice.liveModel).toBe("default");
  expect(
    settingsDraftFrom(config({ voice: { ...config().voice, liveModel: "Default" } })).voice.liveModel,
  ).toBe("");

  // An older server sends no voice block: Talk's defaults.
  const old = settingsDraftFrom(config({ voice: undefined as unknown as AppConfigRedacted["voice"] }));
  expect(old.voice).toEqual({
    enabled: true,
    liveModel: "",
    voice: "",
    languageCode: "",
    tapOnlyDestructive: true,
    spokenMarker: true,
  });
});

const withKey = (over: Partial<AppConfigRedacted["vertex"]> = {}) =>
  config({
    vertex: {
      serviceAccount: "",
      serviceAccountEmail: "talk@demo.iam.gserviceaccount.com",
      serviceAccountProject: "demo",
      serviceAccountSet: true,
      project: "other",
      location: "europe-west4",
      ...over,
    },
  });

test("the Vertex AI key is write-only: the form starts blank and a save keeps the stored key", () => {
  // Even if a server sent the key, the form would not show it or send it back.
  const draft = settingsDraftFrom(withKey({ serviceAccount: "{\"private_key\":\"x\"}" }));
  expect(draft.vertex).toEqual({
    serviceAccount: "",
    removeKey: false,
    keySet: true,
    keyEmail: "talk@demo.iam.gserviceaccount.com",
    keyProject: "demo",
    project: "other",
    location: "europe-west4",
  });
  expect(patch(draft).vertex).toEqual({
    serviceAccount: "",
    project: "other",
    location: "europe-west4",
  });
});

test("a pasted Vertex AI key is sent, and Remove sends the removal word", () => {
  const draft = settingsDraftFrom(withKey());
  const pasted = { ...draft, vertex: { ...draft.vertex, serviceAccount: '  {"type":"service_account"}\n' } };
  expect(patch(pasted).vertex.serviceAccount).toBe('{"type":"service_account"}');

  const removed = { ...draft, vertex: { ...draft.vertex, removeKey: true } };
  expect(patch(removed).vertex.serviceAccount).toBe("none");

  // A key pasted after Remove replaces the stored one instead.
  const both = { ...pasted, vertex: { ...pasted.vertex, removeKey: true } };
  expect(patch(both).vertex.serviceAccount).toBe('{"type":"service_account"}');
});

test("a cleared Vertex AI project or location goes out as the clearing word", () => {
  const draft = settingsDraftFrom(withKey());
  const cleared = { ...draft, vertex: { ...draft.vertex, project: " ", location: "" } };
  expect(patch(cleared).vertex).toEqual({
    serviceAccount: "",
    project: "default",
    location: "default",
  });
  // The server stores the clearing word. The form shows it as blank.
  const stored = settingsDraftFrom(withKey({ project: "default", location: "DEFAULT" }));
  expect(stored.vertex.project).toBe("");
  expect(stored.vertex.location).toBe("");
});

test("an older server with no vertex block reads as no key", () => {
  const old = settingsDraftFrom(config({ vertex: undefined as unknown as AppConfigRedacted["vertex"] }));
  expect(old.vertex).toEqual({
    serviceAccount: "",
    removeKey: false,
    keySet: false,
    keyEmail: "",
    keyProject: "",
    project: "",
    location: "",
  });
});

test("the assistant addresses round-trip, trimmed", () => {
  const draft = settingsDraftFrom(
    config({ assistant: { url: "http://10.0.0.12:9999", serverUrl: "http://10.0.0.129:9000" } }),
  );
  expect(draft.assistant).toEqual({ url: "http://10.0.0.12:9999", serverUrl: "http://10.0.0.129:9000" });
  const edited = { ...draft, assistant: { url: " http://a:1 ", serverUrl: "http://b:2\n" } };
  expect(patch(edited).assistant).toEqual({ url: "http://a:1", serverUrl: "http://b:2" });
});

test("the Claude auto-reset switch round-trips, and an old server's empty claude object reads as off", () => {
  const on = settingsDraftFrom(config({ claude: { autoReset: true } }));
  expect(on.claude.autoReset).toBe(true);
  expect(patch(on).claude.autoReset).toBe(true);

  const old = settingsDraftFrom(config({ claude: {} as AppConfigRedacted["claude"] }));
  expect(old.claude.autoReset).toBe(false);
});
