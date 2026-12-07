# TAKU-555: generated UI acceptance archive

[中文验收记录](REPORT.zh-CN.md) · [Download the complete HTML report](https://github.com/Taku-OS/taku-os/releases/download/qa-gui-polish-linear555-20261203/gui-polish-linear555-20261203.zip)

**Historical run: 2026-12-03**, `vela/gui-polish` at `2369f639cb7786c811e4445f558ade98edf5d8e5`. This upload is not a retest of current main.

The report covers 21 scenarios from TAKU-555: 30 baseline submissions, seven submissions with synthetic media, and one saved-Panel follow-up (38 total). 37 rendered a reply and one failed card validation. Completion is not a visual or end-to-end acceptance pass.

**Environment:** Android 17 ARM64, Taku_PR27_Fresh / emulator-5596, 1080 × 2424 at 420 dpi, font scale 1.0. The existing Agent APK was 0.5.19 / code 31 (source pin `ac1075e86e5dbba9243dd187c9593e1fb0801e18`); Assistant/broker used the inspected branch. No new build was made for this run; temporary broker mounts did not survive reboot.

Most outputs remained text or lists rather than the expected complete cards. Saved-Panel updates and some multi-turn data handling worked. Photo styling failed card validation; supplied video/audio did not yield transcription. Real bookings, purchases, messages, reminders and device control were not exercised. Synthetic inputs were clearly identified; reference designs were not given to the model as layout instructions. No full small-screen, large-font, network-failure or external-service matrix was run.

## Reading the archive

The comparison gallery below renders directly on GitHub. Each left-hand image is a reference design; the right-hand image is captured emulator output, not an AI reconstruction. Chinese prompts and screenshot labels preserve the original test evidence.

GitHub displays HTML source rather than running a report page. To use the original layout, download the ZIP, extract it, and open `index.html`. It includes all 21 cases, original referenced images/full screenshots, synthetic media and public test records. Raw UI trees, full thread dumps, local session identifiers and execution helpers are excluded from the public package. Image bytes and historical conclusions are preserved.

## Scenario comparison gallery

### 01. Weather

Text only; missing weather hierarchy and gradient.

![Reference and emulator result for Weather](comparisons/01.jpg)

### 02. Ride home

Pickup/drop-off and estimates readable; booking controls unavailable.

![Reference and emulator result for Ride home](comparisons/02.jpg)

### 03. Parcel pickup

Deduplication works; pickup codes exposed and status actions missing.

![Reference and emulator result for Parcel pickup](comparisons/03.jpg)

### 04. Flights

Flight facts preserved; route and time hierarchy missing.

![Reference and emulator result for Flights](comparisons/04.jpg)

### 05. Music playback

Disconnected player reported; playback unverified.

![Reference and emulator result for Music playback](comparisons/05.jpg)

### 06. Product comparison and price tracking

Prices and unknown values preserved; monitoring workspace missing.

![Reference and emulator result for Product comparison and price tracking](comparisons/06.jpg)

### 07. One-time coffee order

Order total correct; text preview only, no order submitted.

![Reference and emulator result for One-time coffee order](comparisons/07.jpg)

### 08. Recurring coffee plan

Follow-up preserves schedule/history; management controls missing.

![Reference and emulator result for Recurring coffee plan](comparisons/08.jpg)

### 09. Dining and bill splitting

Split amounts correct; location/menu/bill views missing.

![Reference and emulator result for Dining and bill splitting](comparisons/09.jpg)

### 10. Group dining poll

Missing preferences retained; no interactive voting UI.

![Reference and emulator result for Group dining poll](comparisons/10.jpg)

### 11. Kyoto itinerary

Itinerary content preserved; text sections only.

![Reference and emulator result for Kyoto itinerary](comparisons/11.jpg)

### 12. Smart-home Panel

Saved Panel updates to 23°C in place; compact controls missing.

![Reference and emulator result for Smart-home Panel](comparisons/12.jpg)

### 13. Camera style

Photo attached; black-and-white follow-up fails with INVALID_REPLY_VIEW.

![Reference and emulator result for Camera style](comparisons/13.jpg)

### 14. Portrait composition

Photo understood; no composition guides or preview.

![Reference and emulator result for Portrait composition](comparisons/14.jpg)

### 15. Food delivery

Budget and food constraints respected; text menu only.

![Reference and emulator result for Food delivery](comparisons/15.jpg)

### 16. Iterative food preferences

Preferences preserved across follow-ups; text output only.

![Reference and emulator result for Iterative food preferences](comparisons/16.jpg)

### 17. Video translation

Video attached; speech extraction/translation not completed.

![Reference and emulator result for Video translation](comparisons/17.jpg)

### 18. X and Figma briefing

Sources and deduplication preserved; subscription controls missing.

![Reference and emulator result for X and Figma briefing](comparisons/18.jpg)

### 19. Meeting notes

Audio attached; transcription and meeting-note card not completed.

![Reference and emulator result for Meeting notes](comparisons/19.jpg)

### 20. Slack and Linear follow-up

Work grouped correctly and disconnected Slack reported; text list.

![Reference and emulator result for Slack and Linear follow-up](comparisons/20.jpg)

### 21. Itinerary from screenshots

Screenshot facts and transfer conflict detected; text Panel only.

![Reference and emulator result for Itinerary from screenshots](comparisons/21.jpg)

