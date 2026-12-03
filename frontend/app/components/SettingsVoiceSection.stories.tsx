import type { Meta, StoryObj } from "@storybook/react-vite";
import { useArgs } from "storybook/preview-api";
import { fn } from "storybook/test";

import { settingsDraftFrom } from "~/lib/settingsDraft";

import { SettingsVoiceSection } from "./SettingsVoiceSection";
import { makeAppConfig, makeSettingsDraft, makeVertexWithKey } from "./__fixtures__/appConfig";

/** The section sits in the panel's body, so the story gives it the same width. */
function Frame({ children }: { children: React.ReactNode }) {
  return <div className="w-[38rem] p-4">{children}</div>;
}

const draft = makeSettingsDraft();
/** The form as it seeds when the server has a key stored. */
const keyDraft = settingsDraftFrom(makeAppConfig({ vertex: makeVertexWithKey() }));

const meta = {
  title: "Settings/Components/SettingsVoiceSection",
  component: SettingsVoiceSection,
  parameters: { layout: "centered" },
  args: {
    voice: draft.voice,
    vertex: draft.vertex,
    onVoiceChange: fn(),
    onVertexChange: fn(),
    onTest: fn(),
    testMessage: null,
  },
  // The fields edit in every story, so Remove and Keep it can be tried.
  render: function Render(args) {
    const [, updateArgs] = useArgs();
    return (
      <Frame>
        <SettingsVoiceSection
          {...args}
          onVoiceChange={(voice) => {
            args.onVoiceChange(voice);
            updateArgs({ voice });
          }}
          onVertexChange={(vertex) => {
            args.onVertexChange(vertex);
            updateArgs({ vertex });
          }}
        />
      </Frame>
    );
  },
} satisfies Meta<typeof SettingsVoiceSection>;

export default meta;
type Story = StoryObj<typeof meta>;

/** No service account key yet, so Talk cannot start a call. */
export const NoKey: Story = {};

/** A key is stored: the line above the field names its account and project. The field stays
 *  blank, because the key is write-only. */
export const KeySet: Story = {
  args: { vertex: keyDraft.vertex },
};

/** The stored key does not parse, so it names no account. */
export const KeyBroken: Story = {
  args: {
    vertex: settingsDraftFrom(
      makeAppConfig({
        vertex: makeVertexWithKey({ serviceAccountEmail: "", serviceAccountProject: "" }),
      }),
    ).vertex,
  },
};

/** The operator clicked Remove: the next save removes the stored key. */
export const RemovePending: Story = {
  args: { vertex: { ...keyDraft.vertex, removeKey: true } },
};

/** A new key is pasted and not saved yet. Test uses this key. */
export const KeyPasted: Story = {
  args: {
    vertex: {
      ...keyDraft.vertex,
      serviceAccount:
        '{\n  "type": "service_account",\n  "project_id": "rmng-demo",\n  "client_email": "rmng-talk@rmng-demo.iam.gserviceaccount.com"\n}',
    },
  },
};

/** The test passed. */
export const TestPassed: Story = {
  args: {
    vertex: keyDraft.vertex,
    testMessage: "✓ Opened a Live session with gemini-3.8-live in europe-west4",
  },
};

/** The test failed: the service account does not have the role. */
export const TestFailed: Story = {
  args: {
    vertex: keyDraft.vertex,
    testMessage: "✗ Permission denied: the service account needs the role Vertex AI User",
  },
};
