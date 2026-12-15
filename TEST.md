# How to test this branch on your phone

## 1. Get the APK
1. Open GitHub, go to the repo's **Actions** tab, and open the latest run of **Build debug APK** for branch `madhumithachalla/focus-fixes`.
2. At the bottom, download the artifact **focuslens-debug-madhumithachalla/focus-fixes**. It is a zip. Unzip it and send yourself `focuslens-debug.apk`.
3. On the phone, open the APK and install it. If Android says the app conflicts with the installed one, uninstall FocusLens first. That clears its settings and history, and you must turn Accessibility and Usage access back on.

## 2. Turn on the permissions (Samsung)
- Settings, Apps, FocusLens: Accessibility on; Usage access on; Display over other apps on; Battery set to Unrestricted.
- Settings, Apps, FocusLens, Alarms and reminders: now on (item 12).
- Auto Blocker: off.

## 3. Check each item (match the # in LOGBOOK.md)
| # | Do this | You should see |
|---|---|---|
| 4 | Open Instagram, go to the feed, scroll | A chip at the top right: "Reels today: N · time". If it is missing, Display over other apps must be on |
| 7 | Open a chat that has a shared reel, tap into the message box, type | No lock while typing |
| 8 | Turn on Skip reel button in Focus. Open Reels or a feed reel | A purple "Skip reel" button near the bottom right |
| 9 | Open Instagram (the breathing check) | A figure with arms rising on "Breathe in", falling on "Breathe out" |
| 10 | Open Instagram several times | Questions change between tries; no repeats until all have been shown |
| 12 | Settings, Apps, FocusLens, Alarms and reminders | The switch is active, not greyed out |
| 13 | Focus or Vitals, Watch & vitals | Allow one type only; the rest of the page still shows |
| 14, 15 | Focus tab, Smart scroll model | Switch on or off; "Learned from N answered nudges" counts up |
| 16 | Focus tab, "When you actually pick up your phone" | Midnight to 5am total line appears; use the phone at midnight and check |

## 4. Report back
For each item, say: works / not working / what you saw. Use the # from the logbook.
