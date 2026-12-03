// The settings form's model, and every rule that reads or writes it. No React, no network:
// the container holds a `SettingsDraft` in state and the View renders one, so both sides
// agree on what "the form" is, and a story can build one with `makeSettingsDraft`.
//
// Two rules live here because they are the ones a many-way component split endangers, and
// neither belongs to any single section:
//
//   - `settingsDraftFrom` seeds the form from the server's redacted config.
//   - `settingsPatch` decides what a save actually sends: what is trimmed, what is dropped
//     for being half-typed, what is deduped, and the one field that is only sent before
//     first-run setup finishes.
//
// (Cosmetic account ordering used to be a third rule here; it moved to `accountOrder`,
// alongside the store and the sort it belongs with.)

import type { AppConfigRedacted } from "~/lib/wire/AppConfigRedacted";
import type { GroupMember } from "~/lib/wire/GroupMember";
import type { JudgeProvider } from "~/lib/wire/JudgeProvider";
import type { SshConfig } from "~/lib/wire/SshConfig";
import type { VertexConfigRedacted } from "~/lib/wire/VertexConfigRedacted";
import type { VoiceConfig } from "~/lib/wire/VoiceConfig";

/** A named account pool: a name plus the member rows in its grid. One row per
 *  email: the row's scope tag (both/Claude/Codex) says which side it serves. */
export interface GroupDraft {
  name: string;
  accounts: GroupMember[];
}

/** A clone preset, as the form edits it.
 *
 *  Two fields differ from the wire shape. `labels` is one comma-separated string because that
 *  is what the operator types, and it is split back apart on save. `linearKey` is write-only:
 *  it starts blank meaning "keep whatever the server holds", and `keySet` carries whether the
 *  server holds anything, which is what the set/unset badge reads. */
export interface PresetDraft {
  name: string;
  labels: string;
  linearKey: string;
  /** Default account pool (a pool name, `"none"` = any group). One pool feeds both sides. */
  group: string;
  /** Default fork source (a clone id, or "" for the newest live clone). */
  defaultForkClone: string;
  /** Environment variables for every clone of this preset. The server writes them into the
   *  clone's /etc/environment, which is what an SSH login, the desktop session and the agent
   *  all read — a Dockerfile ENV reaches only `docker exec`. Edited as rows, so a half-typed
   *  pair is a normal intermediate state and the blank-key rows are dropped on save. */
  vars: { key: string; value: string }[];
  agentPlaybook: string;
  globalPrompt: string;
  startupScript: string;
  dockerfile: string;
}

/** Everything the settings form can edit, as one model. */
export interface SettingsDraft {
  presets: PresetDraft[];
  hostnamePrefix: string;
  cloneCpus: number;
  cloneMemoryMb: number;
  /** The single pool list: each pool may mix Claude and Codex accounts. */
  groups: GroupDraft[];
  claude: { autoReset: boolean };
  codex: { autoReset: boolean };
  agentPlaybook: string;
  globalPrompt: string;
  ssh: SshConfig;
  /** Which backend settles stuck detection, plus the Gemini key when picked. */
  judge: { provider: JudgeProvider; geminiKey: string };
  /** The chat panel's assistant (a pi-web origin) and this server's address as it sees it. */
  assistant: { url: string; serverUrl: string };
  /** Talk on the watch. `liveModel` is blank for the server's default model, `voice` and
   *  `languageCode` for the model's own choice. */
  voice: VoiceConfig;
  /** Talk's Google Cloud credential and where its calls run. */
  vertex: VertexDraft;
}

/** Vertex AI, as the form edits it. The service account key is write-only, like a preset's
 *  Linear key: `serviceAccount` starts blank, meaning "keep the stored key", and only holds a
 *  key the operator pastes. The server never sends the key back, so the `key*` fields carry
 *  what the stored key names. */
export interface VertexDraft {
  /** A pasted key file (JSON). Blank keeps the stored key. */
  serviceAccount: string;
  /** The operator clicked Remove: the save removes the stored key. A pasted key wins. */
  removeKey: boolean;
  /** A key is stored, whether it parses or not. */
  keySet: boolean;
  /** The stored key's `client_email`. Blank when none is stored or it does not parse. */
  keyEmail: string;
  /** The stored key's `project_id`. */
  keyProject: string;
  /** Blank: the key's own project. */
  project: string;
  /** Blank: the server's default region (`us-central1`). */
  location: string;
}

/** The server reads these words as "unset" in `voice.liveModel`, `voice.voice`,
 *  `voice.languageCode`, `vertex.project` and `vertex.location`, because a blank in a config
 *  patch keeps the stored value. */
const VOICE_DEFAULT = "default";
const LANGUAGE_AUTO = "auto";
/** The server reads this word in `vertex.serviceAccount` as "remove the stored key". */
const KEY_REMOVE = "none";

const blankIf = (s: string | undefined, word: string) =>
  !s || s.trim().toLowerCase() === word ? "" : s;

/** Talk's settings as the form edits them: the clearing words read as blank. */
export function voiceDraftFrom(v: Partial<VoiceConfig> | undefined): VoiceConfig {
  return {
    enabled: v?.enabled ?? true,
    liveModel: blankIf(v?.liveModel, VOICE_DEFAULT),
    voice: blankIf(v?.voice, VOICE_DEFAULT),
    languageCode: blankIf(v?.languageCode, LANGUAGE_AUTO),
    tapOnlyDestructive: v?.tapOnlyDestructive ?? true,
    spokenMarker: v?.spokenMarker ?? true,
  };
}

/** Vertex AI as the form edits it. The key field always starts blank: the server never sends
 *  the key, and a save re-seeds from here, so a pasted key leaves the form once it is saved. */
export function vertexDraftFrom(v: Partial<VertexConfigRedacted> | undefined): VertexDraft {
  return {
    serviceAccount: "",
    removeKey: false,
    keySet: v?.serviceAccountSet ?? false,
    keyEmail: v?.serviceAccountEmail ?? "",
    keyProject: v?.serviceAccountProject ?? "",
    project: blankIf(v?.project, VOICE_DEFAULT),
    location: blankIf(v?.location, VOICE_DEFAULT),
  };
}

/** A blank preset row. The caller passes the pool it should point at (the first pool —
 *  a preset always names a default). No fork default: the newest live clone. */
export function newPreset(group = ""): PresetDraft {
  return {
    name: "",
    labels: "",
    linearKey: "",
    group,
    defaultForkClone: "",
    vars: [],
    agentPlaybook: "",
    globalPrompt: "",
    startupScript: "",
    dockerfile: "FROM pegasis0/rmng-template:latest",
  };
}

/** A blank pool row. */
export function newGroup(): GroupDraft {
  return { name: "", accounts: [] };
}

/** Seed the form from the server's redacted config.
 *
 *  Every array is copied down to its members. The editors below replace rather than mutate,
 *  but sharing the server payload's arrays would leave the loaded config and the form
 *  aliased, and a re-seed after save would then compare a value against itself. */
export function settingsDraftFrom(c: AppConfigRedacted): SettingsDraft {
  // A preset always names a pool default: a blank from an older server falls back to the
  // first pool (there is always at least one). `"none"` (any group) survives as-is.
  const fallback = c.groups[0]?.name.trim() ?? "none";
  return {
    presets: c.presets.map((p) => ({
      name: p.name,
      labels: p.labels.join(", "),
      linearKey: p.linearKey,
      group: presetGroupOf(p, fallback),
      defaultForkClone: p.defaultForkClone ?? "",
      vars: (p.vars ?? []).map((v) => ({ key: v.key, value: v.value })),
      agentPlaybook: p.agentPlaybook,
      globalPrompt: p.globalPrompt,
      startupScript: p.startupScript ?? "",
      dockerfile: p.dockerfile ?? "FROM pegasis0/rmng-template:latest",
    })),
    hostnamePrefix: c.docker.hostnamePrefix,
    cloneCpus: c.docker.cloneCpus,
    cloneMemoryMb: c.docker.cloneMemoryMb,
    groups: c.groups.map((g) => ({
      name: g.name,
      accounts: [...g.accounts],
    })),
    claude: {
      // An old server sends `claude: {}`.
      autoReset: c.claude?.autoReset ?? false,
    },
    codex: {
      autoReset: c.codex.autoReset,
    },
    agentPlaybook: c.agentPlaybook,
    globalPrompt: c.globalPrompt,
    judge: {
      provider: (c.judge?.provider as JudgeProvider) ?? "codex",
      geminiKey: c.judge?.geminiKey ?? "",
    },
    ssh: {
      authorizedKeys: c.ssh?.authorizedKeys ?? [],
    },
    assistant: {
      url: c.assistant?.url ?? "",
      serverUrl: c.assistant?.serverUrl ?? "",
    },
    // An older server sends no voice or vertex block.
    voice: voiceDraftFrom(c.voice),
    vertex: vertexDraftFrom(c.vertex),
  };
}

/** The pool a preset points its clones at, as the form edits it: the wire `group`, with a
 *  fallback that reads the retired per-provider `group:<pool>` selections (Claude side wins
 *  when the two name different pools; anything else means no pool). Only for payloads from
 *  an older server — the current one always sends `group`. */
function presetGroupOf(
  p: {
    group: string;
    claudeAccount?: string;
    codexAccount?: string;
  },
  fallback: string,
): string {
  if (p.group.trim()) return p.group.trim();
  const poolOf = (sel?: string) =>
    sel?.trimStart().startsWith("group:")
      ? sel.trim().slice("group:".length).trim()
      : "";
  return poolOf(p.claudeAccount) || poolOf(p.codexAccount) || fallback;
}

/** Half-typed rows are dropped rather than saved as unnamed pools, and rows for the
 *  same email merge: the grid keeps one row per address, so two scopes for one address
 *  (hand-edited, or a both-sides row plus a tag) save as a single untagged row serving
 *  both sides. A repeated email would otherwise skew group selection. */
function savedGroups(groups: GroupDraft[]): GroupDraft[] {
  return groups
    .filter((g) => g.name.trim())
    .map((g) => {
      const merged = new Map<string, GroupMember>();
      for (const m of g.accounts) {
        const prev = merged.get(m.email);
        if (!prev) {
          merged.set(m.email, { ...m });
        } else if (prev.provider !== m.provider) {
          // Both scopes present (or one side plus untagged): one untagged row.
          merged.set(m.email, { email: m.email });
        }
      }
      return { name: g.name.trim(), accounts: [...merged.values()] };
    });
}

/** What a save sends. */
export function settingsPatch(draft: SettingsDraft): Record<string, unknown> {
  const groups = savedGroups(draft.groups);
  // A preset always names a pool default: a blank (only reachable from a hand-edited
  // form) falls back to the first pool. `"none"` (any group) is a real choice, not blank.
  const fallback = groups[0]?.name ?? "none";
  return {
    docker: {
      hostnamePrefix: draft.hostnamePrefix,
      cloneCpus: draft.cloneCpus,
      cloneMemoryMb: draft.cloneMemoryMb,
    },
    groups,
    claude: { autoReset: draft.claude.autoReset },
    codex: { autoReset: draft.codex.autoReset },
    ssh: draft.ssh,
    agentPlaybook: draft.agentPlaybook,
    globalPrompt: draft.globalPrompt,
    // Judge key is verbatim like preset Linear keys: blank clears it.
    judge: { ...draft.judge },
    assistant: { url: draft.assistant.url.trim(), serverUrl: draft.assistant.serverUrl.trim() },
    // A blank keeps the stored value on the server, so a cleared model, voice or language
    // goes out as the word the server reads as unset.
    voice: {
      enabled: draft.voice.enabled,
      liveModel: draft.voice.liveModel.trim() || VOICE_DEFAULT,
      voice: draft.voice.voice.trim() || VOICE_DEFAULT,
      languageCode: draft.voice.languageCode.trim() || LANGUAGE_AUTO,
      tapOnlyDestructive: draft.voice.tapOnlyDestructive,
      spokenMarker: draft.voice.spokenMarker,
    },
    vertex: vertexPatch(draft.vertex),
    presets: draft.presets
      .filter((p) => p.name.trim())
      .map((p) => ({
        name: p.name.trim(),
        labels: p.labels
          .split(",")
          .map((s) => s.trim())
          .filter(Boolean),
        linearKey: p.linearKey,
        // A blank here cannot survive: it falls back to the first pool, so a preset
        // always names a default. `"none"` (any group) is sent as-is.
        group: p.group.trim() || fallback,
        // Blank = newest live clone; a stale id survives the round trip and falls
        // back at use time, so renaming a clone never silently repoints a preset.
        defaultForkClone: p.defaultForkClone.trim(),
        // Sent whole, blank-key rows included: the server drops those and trims the keys, so
        // the form does not have to police a row the operator is still typing.
        vars: p.vars,
        agentPlaybook: p.agentPlaybook,
        globalPrompt: p.globalPrompt,
        startupScript: p.startupScript,
        dockerfile:
          p.dockerfile.trim() === ""
            ? "FROM pegasis0/rmng-template:latest"
            : p.dockerfile,
      })),
  };
}

/** The vertex part of a save. The key goes out only when the operator pasted one (or removes
 *  the stored one): a blank keeps the stored key. A cleared project or location goes out as
 *  the word the server reads as unset. */
function vertexPatch(v: VertexDraft): VertexConfigPatch {
  const pasted = v.serviceAccount.trim();
  return {
    serviceAccount: pasted || (v.removeKey ? KEY_REMOVE : ""),
    project: v.project.trim() || VOICE_DEFAULT,
    location: v.location.trim() || VOICE_DEFAULT,
  };
}

/** What a save sends for `vertex`: only the fields the operator edits. */
interface VertexConfigPatch {
  serviceAccount: string;
  project: string;
  location: string;
}
