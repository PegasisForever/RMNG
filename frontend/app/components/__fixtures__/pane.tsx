// The place a pane fills under the assistant's switch (`~/desk/control/NotesView.tsx`): a
// column the height of the tab. Put it inside `inTabFrame`.
import type { Decorator } from "@storybook/react-vite";

export const inPane: Decorator = (Story) => (
  <div className="flex h-full flex-col">
    <Story />
  </div>
);
