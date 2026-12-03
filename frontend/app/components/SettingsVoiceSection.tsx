import { Field, Section, settingsButton, settingsInput } from "~/components/SettingsFields";
import { TEXT_2 } from "~/desk/control/ui";
import type { VoiceConfig } from "~/lib/wire/VoiceConfig";

/** Talk on the watch: a voice call with Gemini Live about one session. It uses the Gemini key
 *  of stuck detection, so the key field shows here only while stuck detection uses ChatGPT
 *  and hides it. The field here is masked, so an operator on ChatGPT who never uses Talk
 *  does not see a stored key in clear text. */
export function SettingsVoiceSection({
  voice,
  geminiKey,
  showKey,
  onVoiceChange,
  onGeminiKeyChange,
  onTest,
  testMessage,
}: {
  voice: VoiceConfig;
  geminiKey: string;
  /** False while the stuck detection section already shows the key. */
  showKey: boolean;
  onVoiceChange: (v: VoiceConfig) => void;
  onGeminiKeyChange: (v: string) => void;
  onTest: () => void;
  testMessage: string | null;
}) {
  const set = (patch: Partial<VoiceConfig>) => onVoiceChange({ ...voice, ...patch });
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
      {showKey ? (
        <div className="mt-3">
          <Field label="Gemini API key (shared with stuck detection)">
            <input
              type="password"
              value={geminiKey}
              onChange={(e) => onGeminiKeyChange(e.target.value)}
              placeholder="(none)"
              spellCheck={false}
              autoComplete="off"
              className={settingsInput}
            />
          </Field>
        </div>
      ) : null}
      <div className="mt-3">
        <Field label="Live model">
          <input
            value={voice.liveModel}
            onChange={(e) => set({ liveModel: e.target.value })}
            placeholder="gemini-4-live"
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
      <div className="mt-1.5 flex items-center gap-2">
        <button type="button" onClick={onTest} className={settingsButton}>
          Test Talk
        </button>
        {testMessage ? <p className={`text-xs ${TEXT_2}`}>{testMessage}</p> : null}
      </div>
    </Section>
  );
}
