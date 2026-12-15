# FocusLens logbook

Every problem you reported, what caused it, what changed, and whether it has been checked on a phone.
"Built" means the code is merged or pushed and CI passed. It does not mean it works on your phone yet.
Update this file in every push that changes one of these items.

## Status legend
- **Fixed, phone-checked**: you confirmed it on your phone.
- **Built, not phone-checked**: code is in and CI passed. Needs a test on your phone.
- **Open**: not fixed yet.

## Log

| # | What you reported | Cause | Change | Where | Status |
|---|---|---|---|---|---|
| 1 | Instagram showed 27 hours and 463 minutes; Digital Wellbeing showed far less | Time kept counting after leaving an app, when the screen turned off or the lock screen came up | Totals are built from exact foreground spans (start and stop per app) | UsageRepository.kt, commit 42874b1 (PR #6) | Built; you saw 58 min total vs 53 min in Digital Wellbeing |
| 2 | Instagram stayed locked for about 11 hours after the bad count | The day lock stayed in storage after the count was corrected | Stale usage locks are released when fresh usage is under the limit | FocusAccessibilityService.kt, PR #7 | Built |
| 3 | Skip reel button missing | The overlay was never shown after the reel covers replaced it | Skip reel wired into the Reels branch and feed reels | PR #8 | Built |
| 4 | Cannot see the reel count | Counter was drawn only after some early returns in the event handler; scroll events and the open check returned before it, so it often never appeared | Counter is drawn right after the app is identified and refreshed on every scroll, on every Instagram screen | FocusAccessibilityService.kt (refreshReelCounter) | Built, not phone-checked. If still missing, check Display over other apps |
| 5 | Skip button too big; reels-blocked card ignores the app theme | Fixed sizes and colours | Small Skip button; card follows Light, Dark or System | PR #9 | Built |
| 6 | Wording has en and em dashes; too wordy | Written text used dashes | Dashes removed from visible text; wording shortened | PR #9 | Built |
| 7 | Typing in Instagram chats locks the phone for no reason | A shared reel inside a chat was read as the Reels tab, and the reel cover and block then ran | While a text box has focus, a shared reel in a chat is not treated as Reels or covered | SectionDetector.kt, commit 3fd7619 | Built, not phone-checked. Cause is my best reading of the code |
| 8 | Skip reel button hard to see | Small, low contrast, low on screen | Purple, bold, higher on screen; hidden while typing | SkipReelOverlay.kt, commit 3fd7619 | Built, not phone-checked |
| 9 | Breathing circle is confusing | Circle does not show a breath | Yoga figure: arms up on breath in (4 s), down on breath out (6 s) | BreathFigure.kt, OpenCheckActivity.kt, BlockActivity.kt, commit 3fd7619 | Built, not phone-checked |
| 10 | Quiz questions repeat; live questions not showing | Only the last 24 questions were remembered, and the live pool was 20 | A question is not shown again until the whole pool has been shown; live pool up to 50 | InterceptBank.kt | Built, not phone-checked. Live questions cannot be checked from the sandbox |
| 11 | Wrong quiz answer seemed to let you in | Not reproduced in code: a wrong answer keeps the same question. The video showed the question changing between two taps | Not changed yet | OpenCheckActivity.kt | Open. Needs a phone test |
| 12 | Alarms and reminders switch greyed out | The app never declared the exact-alarm permission | SCHEDULE_EXACT_ALARM declared in the manifest | AndroidManifest.xml | Built, not phone-checked |
| 13 | Watch and vitals: "Permission wasn't granted for all three" and nothing shown | The screen needed all three data types | Each type can be allowed on its own; the rest still shows | HealthVitals.kt, VitalsScreen.kt, commit c56d862 | Built, not phone-checked |
| 14 | Blocks too fast, or not when needed; you want a model, not fixed timers | Fixed timers only | On-device logistic regression model decides nudges and breaks; learns from whether you leave after a nudge | DoomScrollModel.kt, FocusAccessibilityService.kt | Built, not phone-checked. Starts from prior weights; refits after 15 answered nudges |
| 15 | Want to turn the model on or off | No switch | Smart scroll model switch in Focus, with a count of answered nudges | FocusScreen.kt | Built, not phone-checked |
| 16 | Midnight use shows wrong; busiest-hours card says 2pm and 3pm | Busiest hours came from saved daily snapshots, which can be out of date | Busiest hours now computed live from Android's usage log, with exact durations and a midnight to 5am total | UsageRepository.kt (hourlyTotalsLive), UsageReport.kt, FocusScreen.kt | Built, not phone-checked. Root cause of the midnight gap not confirmed |
| 17 | Google sign-in does not work | Google provider not enabled in Firebase, and the web client ID is not in GitHub secrets | Needs your action | SETUP_TODO.md | Open |
| 18 | Samsung problems | Samsung blocks overlays, accessibility and battery by default | Check Auto Blocker, accessibility, usage access, display over other apps, battery unrestricted | SETUP_TODO.md | Open until you confirm |

## Plan

1. Phone test of the current build (see TEST.md, once added). Report each result against the # above.
2. Fix item 11 (wrong quiz answer) after the phone test shows the exact steps.
3. Confirm the reel counter (item 4) and the typing fix (item 7) on your phone.
4. Tune the scroll model from your answers once about 15 nudges are logged.
5. Google sign-in and Samsung settings (items 17 and 18) need your action in the consoles and on the phone.
