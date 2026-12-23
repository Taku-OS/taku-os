# Figurine apps from a 3D model

Each Hyper3D figurine can become its own offline viewer app: 360° view, height, ceramic base,
finish, facing, print estimates and binary STL export. The viewer and the commands below share one
copy of the settings and one export pipeline, so what the user sets in the app is what you read,
and an STL you export matches the one the app's export button makes with the same settings.

## Build and install

Run the builder from the owner user's system shell after the GLB is downloaded
(see [Hyper3D](../../taku-hyper3d/SKILL.md)):

```sh
kit=/system_ext/etc/taku/app-kit
sh "$kit/figurine-app/build.sh" --check-env
sh "$kit/figurine-app/build.sh" --title 'Nailong' \
  --model '/data/local/agentos/work/3d/<task>/base_basic_pbr.glb' \
  --reference '/data/local/agentos/work/3d/input/<crop>.jpg'
```

Preflight passes only on exit 0 with both `FIGURINE_VIEW_STATUS=ready` (this system and the chat
app can show and install figurines through View) and `APP_KIT_STATUS=ready`. Otherwise build
nothing and promise no View: 76 View unsupported, 69 missing build files, 78 installer
unavailable, 77 execution denied, 70 native tool failure, 75 lock conflict, 2 usage error; an
older builder that omits either line counts as unsupported. The title takes 1 to 40 visible
characters; the reference is optional.
The model must be Hyper3D's self-contained GLB of at most 56 MiB whose textures are each at most
4096×4096 and together at most 16 megapixels; anything else exits 1 with the reason on stderr.

Success prints one line `taku-figurine-app:<package>` and leaves the unsigned APK at
`/data/local/agentos/light-app-lab/figurine/<package>.apk`. Nothing is installed or opened.
Do not install it yourself: put the receipt line, exactly as printed, on its own last line of
your reply. The chat's figurine card and the island's ready reminder offer **View**, which shows
the local app installer's approval card and opens the app once installed. The staged APK is
removed once the app is installed; after a declined or failed install it stays for another View
until a later build removes staged APKs over a day old whose package is not installed.

## Check delivery and open the app

Root, system, ADB shell and trusted platform components can call these methods for the unlocked owner.
Use the package from the build receipt. Check delivery before any paid step.

```sh
G=content://org.agentos.assistant.open-access
content call --user 0 --uri "$G" --method nativeFigurineDelivery --arg '{}'
# P is the package from taku-figurine-app:<package>.
args=$(printf '{"package":"%s"}' "$P")
content call --user 0 --uri "$G" --method figurine/read --arg "$args"
content call --user 0 --uri "$G" --method figurine/island --arg "$args"
# Only on an explicit request to view. The user must approve the exact APK before installation.
content call --user 0 --uri "$G" --method figurine/view --arg "$args"
```

If delivery reports `ready:false`, stop and report the reason. The builder calls `nativeFigurineReady`
with the same package argument to request the island reminder. An island query with `"claim":true`
reserves the completion card for Home. An ordinary read leaves the reminder alone.
After View, read again for `opening` and any `outcome:failed` with an error such as `INSTALLER_BUSY`
or `APPROVAL_TIMEOUT`. Report the error and let the user retry. A declined approval is not a failure.
For `FIGURINE_APP_MISSING`, check the package and stage the app again. Ordinary apps receive `PERMISSION_DENIED`.

## Read and change the settings

Every figurine answers at its own authority, `content://<package>.agent`. List the installed
figurines with `pm list packages org.agentos.localapp.figurine.f`.

```sh
P=org.agentos.localapp.figurine.f<32 hex digits>
A=content://$P.agent
content call --uri $A --method get
# {"ok":true,"result":{"package":"…","title":"Nailong","viewer":"closed|loading|ready|model_unavailable",
#  "settings":{"height":90,"dish":true,"finish":"satin","facing":0,"revision":0,
#              "estimate":{"grams":42,"minutes":105,"layers":450}}}}
content call --uri $A --method set --arg '{"height":120,"dish":false}'
# {"ok":true,"result":{…the saved settings, revision raised by 1…}}
```

`set` takes any of these fields, all validated before anything is saved:

| Field | Values | Meaning |
| --- | --- | --- |
| `height` | integer 60 to 150 in steps of 5 | Printed height in mm, base included |
| `dish` | `true` / `false` | Whether the ceramic base is part of the figure |
| `finish` | `matte`, `satin`, `gloss` | Surface finish shown in the viewer |
| `facing` | integer 0 to 3 | Quarter turns that set which side is the front |
| `revision` | integer, optional | Apply only if the settings are still at this revision |

A refused change saves nothing and returns `{"ok":false,"code":…,"error":…,"field":…,"settings":{…current…}}`.
A viewer that is open shows a change at once. The estimate is the app's own: grams of filament,
print minutes and 0.2 mm layers for a Bambu Lab P1S.

## Export an STL

Only this interface starts an export for you; the app's launcher activity takes no export
arguments. The export runs in the open viewer once its model is on stage, from a snapshot of
height and base taken when it starts. Changing the settings afterwards does not change that file.

```sh
content call --uri $A --method export
# Ready viewer: {"ok":true,"result":{"requestId":"…","state":"running","settings":{"height":120,"dish":false},
#                "name":"TakuFigurine-120mm.stl"}}
# No viewer:    {"ok":false,"code":"VIEWER_REQUIRED","agentCommand":"am start -n <package>/.MainActivity"}
content call --uri $A --method export/status --arg '{"requestId":"<requestId>"}'
# {"ok":true,"result":{"requestId":"…","state":"running|saved|failed","settings":{…},"name":"…",
#  "uri":"content://media/external/downloads/<n>"}}   (uri once saved; code once failed)
```

From a closed app: run the `agentCommand`, which opens the viewer on the user's screen, poll
`get` every second until `viewer` is `ready`, then call `export` again. Poll `export/status` until
`state` is `saved` or `failed`; keep the viewer open until then. The file is in `Download/Taku3D`;
copy it with `content read --uri <uri> > /data/local/agentos/work/3d/<name>`. Only one export runs
at a time, whether the user or you started it. The app keeps the 32 most recent results until its
process ends.

## Errors

| `code` | Meaning and what to do |
| --- | --- |
| `PERMISSION_DENIED` | The caller is not root, system, shell, the app itself or platform-signed. Other apps cannot be granted access. |
| `UNKNOWN_METHOD` | Use `get`, `set`, `export` or `export/status`. |
| `INVALID_ARGUMENT` | Malformed JSON, an unknown or missing field, or a value outside the table; `field` names it. `get` and `export` take no arguments. |
| `SETTINGS_CHANGED` | The `revision` you passed is old; `settings` holds the current ones. |
| `VIEWER_REQUIRED` | No viewer is open; run `agentCommand`, wait for `ready`, export again. |
| `VIEWER_LOADING` | The viewer is still loading the model; retry shortly. |
| `MODEL_UNAVAILABLE` | The viewer could not show the model, or its page stopped and shows a retry button. Reopen it with `am force-stop <package>` and the `agentCommand`, then wait for `ready`. |
| `EXPORT_BUSY` | Another export is running; wait for it. |
| `EXPORT_NOT_FOUND` | No recent request has that `requestId`. |

A `failed` export carries one of these codes:

| `code` | Meaning |
| --- | --- |
| `VIEWER_CLOSED` | The viewer page closed before the file was saved; nothing was kept. Export again. |
| `TOO_LARGE` | The model plus base exceeds `limit` (1,500,000) triangles. |
| `BUILD_FAILED` | The viewer could not cut the model; `message` says why. |
| `INCOMPLETE` | The STL bytes did not add up; nothing was kept. |
| `SAVE_FAILED` | Downloads refused the file. |

Not available: exporting without the viewer open, and a finish in the STL (STL carries geometry
only, so `finish` and `facing` do not change the file).
