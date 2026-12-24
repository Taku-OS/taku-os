// The component library as cards use it: draw one component from data the host holds. No library state, samples or demos.
import { createRoot } from 'react-dom/client'
import { flushSync } from 'react-dom'
import { installMotionClock } from '@lib/motion/clock'
import '@lib/tokens/typography.css'
import { catalog, getComponentType } from '@lib/catalog'
installMotionClock()
export { catalog }
export { default as entries } from 'virtual:catalog'
export function mount(el: HTMLElement, id: string, data: unknown, theme: 'light' | 'dark') {
  const type = getComponentType(id)
  let failure: unknown
  const root = createRoot(el, { onUncaughtError: error => { failure = error } })
  const update = (next: unknown) => {
    flushSync(() => root.render(type.definition.render({ data: next }, theme)))
    if (failure) throw failure
  }
  update(data)
  return { update, unmount: () => root.unmount() }
}
/** The library's own artwork for each field, with all of its sample content blank. */
export const blank = (id: string) => structuredClone(getComponentType(id).definition.defaults.data)
