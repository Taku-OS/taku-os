/**
 * Which `Text` of a text-only reply card (the chat's reply bubble, `ChatReplySurface`) is the
 * reply's prose, rendered as Markdown like every other reply: plain body text at the reply size,
 * neither truncated (`lines`) nor centred. Other variants (headings, captions, emphasis lines) keep
 * their typography. Pure, for tests.
 */
export function isReplyProse(props: {variant?: string; lines?: number; align?: string}): boolean {
  return (props.variant === undefined || props.variant === 'body-lg') && props.lines === undefined
    && (props.align === undefined || props.align === 'left');
}
