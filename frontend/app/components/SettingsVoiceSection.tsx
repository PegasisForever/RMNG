import {
  Field,
  Section,
  settingsButton,
  settingsCode,
  settingsInput,
  settingsRemoveButton,
} from "~/components/SettingsFields";
import { TEXT_2, TEXT_3 } from "~/desk/control/ui";
import type { VertexDraft } from "~/lib/settingsDraft";
import type { VoiceConfig } from "~/lib/wire/VoiceConfig";

/** Talk on the watch: a voice call with Gemini Live on Vertex AI about one session. The
 *  credential is a Google Cloud service account key. It is write-only: the field starts
 *  blank, and a line above it tells what the stored key names. The server keeps the key and
 *  gives the watch only short-lived access tokens. */
export function SettingsVoiceSection({
  voice,
  vertex,
  onVoiceChange,
  onVertexChange,
  onTest,
  testMessage,
}: {
  voice: VoiceConfig;
  vertex: VertexDraft;
  onVoiceChange: (v: VoiceConfig) => void;
  onVertexChange: (v: VertexDraft) => void;
  onTest: () => void;
  testMessage: string | null;
}) {
  const set = (patch: Partial<VoiceConfig>) => onVoiceChange({ ...voice, ...patch });
  const setVertex = (patch: Partial<VertexDraft>) => onVertexChange({ ...vertex, ...patch });
  return (
    <Section title="Talk on the watch">
      <label className={`flex items-center gap-2 text-sm ${TEXT_2}`}>
        <input
          type="checkbox"
          checked={voice.enabled}
          onChange={(e) => set({ enabled: e.target.checked })}
        />
        Let the watch start voice calls with Gemini about a session
      </label>
      <h4 className={`mt-4 text-xs font-semibold ${TEXT_2}`}>Vertex AI</h4>
      <p className={`mt-0.5 text-xs ${TEXT_3}`}>
        Talk uses Gemini Live on Vertex AI in your Google Cloud project. Enable the Vertex AI API
        in the project. Make a service account with the role Vertex AI User
        (roles/aiplatform.user) and paste its key file here. The watch gets only short-lived
        access tokens, never the key.
      </p>
      <div className="mt-2">
        <KeyStatus vertex={vertex} onRemove={(removeKey) => setVertex({ removeKey })} />
        <Field label="Service account key (JSON)">
          <textarea
            value={vertex.serviceAccount}
            onChange={(e) => setVertex({ serviceAccount: e.target.value })}
            placeholder={
              vertex.keySet
                ? "(set; leave blank to keep it, or paste a new key file)"
                : "(none; paste the key file here)"
            }
            rows={4}
            spellCheck={false}
            autoComplete="off"
            className={settingsCode}
          />
        </Field>
      </div>
      <div className="mt-3">
        <Field label="Project">
          <input
            value={vertex.project}
            onChange={(e) => setVertex({ project: e.target.value })}
            placeholder={vertex.keyProject || "(from the key)"}
            spellCheck={false}
            autoComplete="off"
            className={settingsInput}
          />
        </Field>
      </div>
      <div className="mt-3">
        <Field label="Location">
          <input
            value={vertex.location}
            onChange={(e) => setVertex({ location: e.target.value })}
            placeholder="us-central1"
            spellCheck={false}
            autoComplete="off"
            className={settingsInput}
          />
        </Field>
      </div>
      <div className="mt-3">
        <Field label="Live model">
          <input
            value={voice.liveModel}
            onChange={(e) => set({ liveModel: e.target.value })}
            placeholder="gemini-3.8-live"
            spellCheck={false}
            autoComplete="off"
            className={settingsInput}
          />
        </Field>
      </div>
      <div className="mt-3">
        <Field label="Voice">
          <input
            value={voice.voice}
            onChange={(e) => set({ voice: e.target.value })}
            placeholder="(the model's own, or a preset name such as Kore)"
            spellCheck={false}
            autoComplete="off"
            className={settingsInput}
          />
        </Field>
      </div>
      <div className="mt-3">
        <Field label="Language">
          <input
            value={voice.languageCode}
            onChange={(e) => set({ languageCode: e.target.value })}
            placeholder="(automatic, or a code such as en-US)"
            spellCheck={false}
            autoComplete="off"
            className={settingsInput}
          />
        </Field>
      </div>
      <label className={`mt-3 flex items-center gap-2 text-sm ${TEXT_2}`}>
        <input
          type="checkbox"
          checked={voice.tapOnlyDestructive}
          onChange={(e) => set({ tapOnlyDestructive: e.target.checked })}
        />
        Destructive commands (rm, sudo, force push) need a tap on the watch, not a spoken yes
      </label>
      <label className={`mt-2 flex items-center gap-2 text-sm ${TEXT_2}`}>
        <input
          type="checkbox"
          checked={voice.spokenMarker}
          onChange={(e) => set({ spokenMarker: e.target.checked })}
        />
        Mark text sent from a call as "(spoken on the watch)", so the agent allows for misheard words
      </label>
      <div className="mt-3 flex items-center gap-2">
        <button type="button" onClick={onTest} className={settingsButton}>
          Test Talk
        </button>
        {testMessage ? <p className={`text-xs ${TEXT_2}`}>{testMessage}</p> : null}
      </div>
      <p className={`mt-1 text-xs ${TEXT_3}`}>
        The test opens one Live call and closes it. Nothing is spoken. It uses the key in the
        field (or the stored key) with the saved project, location and model, so save those
        first.
      </p>
    </Section>
  );
}

/** What the stored key names, and the Remove action. A pasted key replaces the stored one on
 *  save, so then there is nothing to remove. */
function KeyStatus({
  vertex,
  onRemove,
}: {
  vertex: VertexDraft;
  onRemove: (remove: boolean) => void;
}) {
  if (!vertex.keySet || vertex.serviceAccount.trim()) return null;
  if (vertex.removeKey) {
    return (
      <div className="mb-2 flex items-center gap-2">
        <p className={`text-xs ${TEXT_2}`}>Save to remove the stored key.</p>
        <button type="button" onClick={() => onRemove(false)} className={settingsButton}>
          Keep it
        </button>
      </div>
    );
  }
  return (
    <div className="mb-2 flex items-center gap-2">
      <p className={`min-w-0 flex-1 break-all text-xs ${TEXT_2}`}>
        {vertex.keyEmail
          ? `Key set: ${vertex.keyEmail}${vertex.keyProject ? ` (project ${vertex.keyProject})` : ""}`
          : "The stored key does not parse. Paste a new one."}
      </p>
      <button type="button" onClick={() => onRemove(true)} className={settingsRemoveButton}>
        Remove
      </button>
    </div>
  );
}
