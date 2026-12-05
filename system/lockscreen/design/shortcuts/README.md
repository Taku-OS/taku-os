# Lock-screen shortcut artwork

Original Figma exports from [Taku Mobile OS, lock screen](https://www.figma.com/design/MdImIDNqePpNZ62C0GLArW/Taku-Mobile-OS?node-id=979-429):

| Asset | Node | Export size | Placement |
| --- | --- | --- | --- |
| `flashlight.svg` | `979:456` | 24 × 26 | Centered in the 24 dp slot, 1 dp overflow above and below |
| `camera.svg` | `979:464` | 24 × 24 | Centered in the 24 dp slot |

Both slots sit in the existing 56 dp circular shortcuts. The SVGs are unmodified Figma
assets. `generate.py` renders them at 4× with `resvg-py==0.5.0` and embeds the PNG bytes
in `TakuShortcutIconAssets.kt`, because the SystemUI deployment patch carries text sources.
No SVG parser, download, or new dependency is needed on the phone. Regenerate with:

```sh
python3 system/lockscreen/design/shortcuts/generate.py
python3 system/lockscreen/update-patch.py --fetch
```

`TakuShortcutIcons` preserves the exported aspect ratios and the stock ImageView's geometry.
The binder calls it after binding the original icon and accessibility description, before
applying the existing idle/activated tints. Selection keys, not slot positions, choose the
artwork, so moving a shortcut to the other side still works and other shortcuts are unchanged.
The native controller still owns flashlight activation, camera launching, long press and haptics.
