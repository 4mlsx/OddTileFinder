# Odd Tile Finder

An Android overlay that watches the screen, finds the one differently coloured tile in grid games (such as "Your Eyes Test"), and highlights it with a box showing its row and column. With the optional tapper service enabled, it can also tap the highlighted tile for you.

## Install

Download the latest `OddTileFinder-*.apk` from the [Releases](../../releases) page and install it from your Downloads folder.

### If Play Protect blocks the install

That block is about the permissions the app declares, not a virus detection. Android is strict with apps installed from outside the Play Store, and the accessibility tapper is the sensitive permission that most likely trips it. The app declares no internet permission, so it cannot send anything off your phone.

To install anyway:

1. Dismiss the warning with **OK**.
2. Open the Play Store, tap your profile picture, then **Play Protect → Settings** (gear icon), and turn off **Scan apps with Play Protect**.
3. Install the APK again.
4. Turn scanning back on once the app is installed — Google recommends leaving it on.

Two things that can get in the way:

- If the scanning switch is greyed out, Advanced Protection is enabled on your Google account and locks it. You would need to switch Advanced Protection off first.
- If Play Protect disables the app after you turn scanning back on, repeat the steps above and leave scanning off while you use the app.

### If Android won't let you enable the tapper

Apps installed outside the Play Store start with their sensitive settings restricted, so the tapper service may refuse to switch on. Clearing that takes about a minute:

1. Dismiss the prompt with **OK**.
2. Long-press the Odd Tile Finder icon, open **App info**, then the **⋮** menu at the top right and choose **Allow restricted settings**.
3. Confirm with your fingerprint or PIN.
4. Return to **Settings → Accessibility**, switch on **Odd Tile Finder tapper**, and accept the confirmation prompt.
5. Open the app and tap **Start finder**.

The **⋮** option appears once you have tried to enable the service and hit the block. If it is missing, tap the service in Accessibility once more, then check App info again. This is a one-time setup.

## Notes

- The tapper is optional. Without it, the app still boxes the odd tile and you tap it yourself.
- v1.0 has no accessibility service at all, for phones that refuse to install builds containing one.
- Builds are signed with a fixed key, so newer versions install over older ones.
