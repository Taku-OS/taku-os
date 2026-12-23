# Confirmed schedules and invitation decisions

This Android 16 emulator run used synthetic data. The user confirmed a December 25 product review from 19:00 to 20:00 in Los Angeles. In a separate conversation with search tools disabled, the first reply used the same saved entry and revision. The loading hint belongs to the test driver's limited conversation history.

| Confirm the plan and choose sharing | Recall in a new conversation |
| --- | --- |
| ![Confirmation with the quoted plan, time zone and sharing options](confirmation.png) | ![New conversation showing the time and one cited memory](recall-final.png) |

## Decision checks

A test app posted an Android notification inviting the user to play from 19:30 to 20:30. The existing event bus provided the notification version. The model identified an invitation to the user and the phone computed a 30-minute overlap.

| Input | Observed behavior |
| --- | --- |
| Repost with the same content | The comparison made no second model call. |
| Updated invitation | The decision ID stayed stable. The old revision failed revalidation. |
| Cancellation, then a later invitation | The decision changed to cancelled and then became active with a newer revision. |
| Linked observations from both session adapters | The signed test client saw one decision. A separate same-time event produced a second decision. |
| Late cancellation, session end and process death | A late cancellation superseded the earlier version. Expiry and owner death removed the affected evidence. |
| Memory restart | The old decision was withdrawn and the saved plan remained available. |

## Environment and limits

The isolated Android 16 ARM64 AVD (API 36) ran Taku Agent 0.5.65 (78), development builds of Memory and Assistant, and the Broker. The host app-server connected the device test driver to the account's default model, gpt-6.3-astra. The stock emulator required temporary permissive mode during confirmation socket initialization in airplane mode. SELinux was enforcing for confirmation and the test itself.

Live Mode and Skydive inputs came from a signed test component using the [session API](../../schedule-decisions.md). This exercise did not capture a real call or screen, deliver a Home card, or run on physical hardware or a full Taku ROM.
