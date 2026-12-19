# Job application tracker on the home screen

A home-screen panel that tracks job applications, built by the Taku agent from one prompt and updated through conversation. No code written by hand.

**Created by:** [Hemant Pandey](https://www.linkedin.com/in/hemant-pandey) ([@hemant_careerbytes](https://www.instagram.com/hemant_careerbytes))
**Video walkthrough:** [Watch on LinkedIn](https://lnkd.in/p/d4iTMPyS)

## What it does

- Shows a **Job applications** panel with a total counter, each company, and its status (Applied, Interview, Offer, Rejected)
- Adds an **Add company** button that hands the request to the agent
- Updates live when you tell the agent what changed (for example, "Add Razorpay and move Stripe to Interview")

## Environment

| | |
|---|---|
| Taku OS | v1.4.0 (`v1.4.0-20261118070714`), prebuilt ARM64 emulator image |
| Run as | Emulator only (no physical device, no full ROM) |
| Android | 17, SELinux Enforcing (verified with `adb shell getprop ro.build.version.release` and `adb shell getenforce`) |
| Host | Mac mini, Apple M4, 16 GB RAM, macOS 26.6 |
| Model | ChatGPT sign-in (Codex) through Magpie, ChatGPT Free plan |
| Date tested | 8 December 2026 |

Setup followed the [mobile quickstart](https://docs.taku.ai/quickstart/mobile/) and [emulator guide](https://docs.taku.ai/os/install/emulator/).

## Steps

1. Boot the emulator and connect a model (Taku folder → Taku System → Magpie → Providers → ChatGPT).
2. Open **Taku Agent** and send:

   ```
   Build me a custom home screen that tracks my job applications. Show a list of companies with a status for each (Applied, Interview, Offer, Rejected), a counter of total applications at the top, and a button to add a new company. Add 3 sample entries: Stripe (Applied), Google (Interview), Atlassian (Rejected).
   ```

3. The agent builds a **Job applications** panel in about a minute.
4. Pin it to the home screen:

   ```
   Pin the Job applications panel to my home screen.
   ```

5. Tap **Add company** on the panel. The agent asks which company to add.
6. Reply:

   ```
   Razorpay. Also mark Stripe as Interview.
   ```

7. Go to the home screen. The counter shows 4, Stripe is Interview, and Razorpay is listed as Applied.

## Screenshots

| Device check | Tracker built | Agent asks | Home screen updated |
|---|---|---|---|
| ![Device check](screenshots/01-device-check.png) | ![Tracker built](screenshots/02-tracker-built.png) | ![Agent asks which company](screenshots/03-agent-asks-which-company.png) | ![Home screen updated](screenshots/04-home-screen-updated.png) |

## Observations

**What worked**

- The device-info task reported Android 17 and SELinux Enforcing, which matched `adb` exactly.
- One prompt produced a working panel with a counter, status list and button.
- Conversational updates changed the pinned home-screen panel within seconds.

**Where I had to step in**

- The panel was saved but not pinned to the home screen until I asked. The agent said it was "available to pin".
- **Add company** does not open a form. It sends "Add a company to my job application tracker" to the agent, which then asks which company. Shows "Request sent. Waiting for the actual result." on the panel meanwhile.
- In the device-info task, the expanded Activity log showed two steps marked "Failed", even though the final answer was correct.

**Setup notes for other Mac users**

- 16 GB RAM was enough for the prebuilt image.
- The release tag is `v1.4.0-20261118070714`. `git checkout v1.4.0` does not match.
- On macOS, paste into the emulator with Control+V, not Command+V.

## Not covered

- Physical devices and full-ROM installs
- Paid ChatGPT plans or other model providers
- Persistence across emulator restarts
