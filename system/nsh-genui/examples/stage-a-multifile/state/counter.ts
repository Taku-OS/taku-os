import { signal } from "nsh";

export function createCounterStore(initial: number) {
  const count = signal(initial);
  return {
    count,
    add(delta: number) {
      count.update((n) => n + delta);
    },
  };
}
