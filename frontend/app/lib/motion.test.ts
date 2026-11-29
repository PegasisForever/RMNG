// The motion tokens: the springs as CSS `linear()` curves, and the word split of a reveal.
import { describe, expect, test } from "bun:test";

import { revealTokens, springAt, springDuration, springLinear, SPRINGS, staggerDelay, STAGGER_CAP, STAGGER_MS } from "./motion";

describe("springs", () => {
  test("each starts at rest at 0 and settles at 1", () => {
    for (const spec of Object.values(SPRINGS)) {
      expect(springAt(spec, 0)).toBeCloseTo(0, 6);
      expect(springAt(spec, springDuration(spec) / 1000)).toBeCloseTo(1, 2);
    }
  });

  test("the bouncy one overshoots, the settle one barely does", () => {
    const peak = (spec: (typeof SPRINGS)["bouncy"]) =>
      Math.max(...Array.from({ length: 200 }, (_, i) => springAt(spec, (i / 200) * (springDuration(spec) / 1000))));
    expect(peak(SPRINGS.bouncy)).toBeGreaterThan(1.1);
    expect(peak(SPRINGS.settle)).toBeLessThan(1.01);
  });

  test("a spring as linear() runs from 0 to 1 over its duration", () => {
    const { easing, duration } = springLinear(SPRINGS.settle);
    expect(duration).toBe(springDuration(SPRINGS.settle));
    expect(easing.startsWith("linear(0, ")).toBe(true);
    expect(easing.endsWith(", 1)")).toBe(true);
    const points = easing.slice(7, -1).split(", ").map(Number);
    expect(points.length).toBeGreaterThanOrEqual(13);
    expect(points.length).toBeLessThanOrEqual(49);
  });
});

describe("staggers and reveals", () => {
  test("the stagger stops growing at its cap", () => {
    expect(staggerDelay(0)).toBe(0);
    expect(staggerDelay(2)).toBe(2 * STAGGER_MS);
    expect(staggerDelay(50)).toBe(STAGGER_CAP * STAGGER_MS);
  });

  test("a reveal keeps the text's white space and puts what is past the cap in one piece", () => {
    expect(revealTokens("one  two\nthree")).toEqual({ tokens: ["one", "  ", "two", "\n", "three"], words: 3, rest: "" });
    const cut = revealTokens("a b c d", 2);
    expect(cut.tokens.join("") + cut.rest).toBe("a b c d");
    expect(cut.words).toBe(2);
    expect(cut.rest).toBe(" c d");
  });
});
