# Taku Agent React Native design adapter

Colors come from the shared design system, `@taku/design-system`
([system/design-system](../../../design-system/README.md)), generated from the Taku
Mobile Design System 2026 Figma variables. The adapter maps the app's roles to the
design system's light roles with unchanged values; the Lift accents, error tints and
strong success have no design-system role and stay app style variables. New screens
use the library's components and `useTakuTheme()` directly, which follow light and dark.

Typography, spacing and icon mappings follow the imported handoff. The chat and
workspace presentation follow `system/assistant/design-system/interaction-contract.md`.
The later user refinements keep copy controls compact, retain History/New in the
header, use one icon to switch the current conversation's presentation, and omit
the floating character and pencil shortcut.

Fonts are the shared design-system files in `system/design-system/res/font/`, the
same files every platform bundles; their OFL texts and the Material Symbols license
are in `system/design-system/licenses/`. Icon paths in `icons.json` are copied from
the existing licensed Android resources.
The supplied design handoff does not grant an overall license for Taku branding.
No reference screenshot is shipped or rendered as application UI.

Android fonts are embedded with the Expo SDK 58 `expo-font` config plugin. The
Android-specific `useTakuFonts` module intentionally has no Metro font imports,
so each font is packaged once in native resources. Web/iOS retain runtime loading.
UI aliases and the supplied Noto subset remain unchanged. Markdown always uses
`TakuChinese` from its first frame; code uses `TakuCode` (JetBrains Mono Regular).
The existing Noto subset does not cover all CJK characters, so missing glyphs
continue to use the device fallback.

JetBrains Mono Regular is the upstream static TTF from
https://github.com/JetBrains/JetBrainsMono/blob/master/fonts/ttf/JetBrainsMono-Regular.ttf
(SHA256 `e6fd0d7e91550b3ed2b735d4312474362c4716edc4fc0577a0f61ed782d5aed1`,
270224 bytes); its OFL is preserved in `system/design-system/licenses/JetBrainsMono-OFL.txt`.

Hanken Grotesk SemiBold (`hanken_grotesk_semibold.ttf`, family
`TakuBodySemiBold`) is the weight-600 instance of Google Fonts'
`HankenGrotesk[wght].ttf` v3.013, cut with the fontTools instancer exactly as the
bundled Regular and Medium were (the same recipe reproduces those two byte for
byte). Source commit, hashes and steps are in
`system/design-system/licenses/hanken_grotesk_semibold.source.json`; it shares `HankenGrotesk-OFL.txt`.
Home uses it only for the onboarding device code (Figma Sub Heading/lg).
