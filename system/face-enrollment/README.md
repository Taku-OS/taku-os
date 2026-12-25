# Taku setup face enrollment

Setup-only screens D.8 to D.11 over Settings' own face enrollment. Core applies
[the source patch](../../image/face-enrollment/settings.patch) to `packages/apps/Settings` at the
revision in [platform.xml](../../image/manifests/platform.xml), after the
[fingerprint layer](../fingerprint-enrollment/README.md), and copies [the renderer and
localized strings](settings/) into the same project. It reuses that layer's fonts, setup sky,
generated `TakuLayerColors` and caller gate. The manifest pins input and output bytes.

The camera, `FaceManager`, challenge, token, preview surface and every result stay in the
native activities. The renderer only shows what they report and calls their own handlers.
Pixel 9 (tokay) on LineageOS has no face hardware: `BiometricEnrollActivity` never starts face
enrollment there, so the layer stays dormant.

## Flow

| Design | Native activity and behavior |
| --- | --- |
| D.8 | Without a fingerprint sensor the wizard shows D.8 and starts `ACTION_BIOMETRIC_ENROLL` with its gatekeeper password handle and a face consent request. `FaceEnrollIntroduction` covers its page, generates the challenge and token from the handle and takes its own Next path. On a two-sensor device Settings continues with face after fingerprint in the same session; the introduction then shows D.8 itself, with Set up face unlock enabled once the token exists. |
| D.9 | `FaceEnrollEducation` covers its page and continues to `FaceEnrollEnrolling`, which keeps the native preview underneath the portrait. Progress fills the ring from the reported remaining count. The rows pulse 44 ms + 64 ms per row, 240 ms ink to accent to ink, and stop with animations off. A hint replaces the body for 1.8 s. Cancel is the native back path. |
| D.10 | `FaceEnrollFinish` shows the closed ring. Continue is its own Next. |
| D.11 | An enrollment error ends the native session and shows D.11 instead of the stock dialog. Try again finishes enrolling with a retry flag; Education starts a new session with the same token. Do it later is the native skip. |

The stock screens stay whenever the gate fails or a rule needs them: no verified marker, no
handle (the confirm-lock screen, styled by the credential layer, runs first), parental consent,
a keyguard policy that disables face, the enrollment cap, posture guidance, split screen or
landscape (the camera framing is portrait). Large fonts, small windows, right-to-left languages
and TalkBack keep these screens; the column scrolls once the portrait would shrink below half
size. With TalkBack, Education stays on screen in the setup style with Settings' own
accessibility-setup switch (same text, same native toggle) and its Start and skip handlers. A token
request that fails clears the handle and recreates the introduction, which then confirms the lock.
If the device also has an unusable fingerprint sensor, the wizard opens `FACE_ENROLL` with the
handle; that route keeps the stock screens and the wizard revokes the handle when leaving 11.

Agents can check `pm list features` for `android.hardware.biometrics.face`, `dumpsys face` for
enrollment, and `settings get secure taku_setup_step` for the wizard step. Capture and consent are
user actions; there is no shell path through these screens.

## Source checks

```sh
python3 -B tests/face-enrollment.test.py
python3 -B image/apply-face-enrollment.py --check-inputs
bash system/fingerprint-enrollment/test.sh
python3 -B system/face-enrollment/update-patch.py "$CLEAN_SETTINGS" "$EDITED_SETTINGS" --check
```

`test.sh` compiles the renderer against the public SDK. The hooks need a Settings build. A device
with face hardware must still verify the covered introduction, the preview surface under the
overlay, progress, errors and retry, the finish result and the return to setup.
