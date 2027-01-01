<img src="docs/icon.png" width="128" alt="Stacked Recents icon">

# Stacked Recents

An LSPosed module that gives the Motorola launcher a stacked Overview (the
recent apps screen), like the one on OnePlus phones.

- **Stacked cards.** The front card is centred. Older apps tuck in behind it
  on the left, each a little smaller, so you can see about three of them at
  once. The newer app sits on top to the right, overlapping the front card.
- **Previous app in front.** Opening Overview from an app puts the app you
  used before it in front, with the current app on top to the right, so one
  tap switches back. Opened from the home screen, the newest app is in front.
- **OnePlus-style card header.** The app icon sits at the card's top left with
  the front card's app name next to it, without the menu arrow. Tap the icon
  to open the app's menu.
- **App pairs.** A pair's two icons sit at the card's top left too, the second
  partly behind the first, with both app names next to them. They follow the
  split: with one app above the other, the lower app's icon sits lower. Tap an
  app's icon or its name for that app's menu.
- **RAM readout.** "3.4 GB available | 16 GB" above Clear all.
- **Lock and App info swapped.** The actions bar button under the cards opens
  App info for the front app. Lock/Unlock moves into the app's menu.
- **Smooth swipe-to-dismiss.** Swiping a card away slides the cards behind it
  along the stack into its place. The card you grab stays in its place in the
  stack, and cards about to move into view are loaded ahead of time so they
  don't pop in.
- **Clean quick switch.** Sliding along the gesture pill spaces the cards out
  like stock, so the app you leave slides fully off the screen. Swiping up,
  they gather into the stack as the app shrinks into its card.

Only the phone layout (the cover screen on the Razr Fold) changes. The inner
screen's tablet grid is left stock.

## Install

1. Install `StackedRecents-<version>.apk`.
2. In LSPosed, enable **Stacked Recents**. Its scope is the Moto launcher
   (`com.motorola.launcher3`) and is set automatically.
3. Restart the launcher (force stop it in Settings → Apps) or reboot.

Needs LSPosed with the modern Xposed API (libxposed API 102 or later).
Tested on a Motorola Razr Fold 2026 running Android 16. It hooks Moto's
Launcher3 QuickStep, so other recent Motorola phones may work, but haven't been
tested. Launchers from other manufacturers are not supported.

## Settings

There is no settings screen. Change the layout from a root or adb shell with a
broadcast to the launcher. Settings are saved and apply immediately:

```sh
am broadcast -a com.trydent.stackedrecents.SET -p com.motorola.launcher3 \
    --ef step 0.82 --ef peek 0.22 --ef shrink 0.042 --ef scale 1
```

| Extra | Default | Meaning |
| --- | --- | --- |
| `scale` (float) | 1 | Card size as a fraction of the stock size (0.4–1) |
| `step` (float) | 0.82 | Distance to the newer card on the right, as a fraction of the card width (0.3–1.2). Also how far you swipe to move one card. |
| `peek` (float) | 0.22 | How much of the first older card shows on the left, fraction of card width (0–0.8) |
| `shrink` (float) | 0.042 | How much smaller the first older card is (0–0.3). The ones behind shrink a little more. |
| `focus_previous` (bool) | true | Put the previous app in front when opening Overview from an app |
| `header` (bool) | true | OnePlus-style card header |
| `ram` (bool) | true | RAM readout |
| `swap_lock` (bool) | true | Swap Lock and App info |
| `enabled` (bool) | true | `false` makes Overview stock again |
| `reset` (bool) | | `true` restores all defaults |

Booleans use `--ez`, floats `--ef`. The broadcast needs a root or adb shell.

Locked apps are skipped by Clear all. Swiping a locked app away still closes it,
as in the stock launcher.

## How it works

Everything happens inside the launcher, which draws Overview.

- **Layout.** The page spacing is made negative (card width × `step` minus the
  card width), so newer cards overlap. Cards left of the front card get an
  extra translation and scale on top of the launcher's own, recomputed in
  `RecentsView.updateCurveProperties` (every scroll frame) and on layout. The
  offsets follow a geometric curve, so each older card shows less than the one
  in front of it. Newer cards draw on top, and touches on covered parts of a
  card go to the card on top.
- **Previous app in front.** When an app shrinks into Overview (gesture or
  recents key), the scroll to the previous card starts in
  `onPrepareGestureEndAnimation`, so it runs alongside the shrink animation.
- **Header.** `TaskView.setIconOrientation`, `IconView.setArrowDrawable` and
  `IconView.onDraw` move the icon to the left, drop the arrow and draw the app
  name, fading it out as the card leaves the front. For app pairs,
  `GroupedTaskView.updateIconPlacement` stacks the icons at the left edge, and
  the front icon takes every tap on the header (`computeAndSetIconTouchDelegate`
  turns off the back icon's touch area). `showTaskMenuWithContainer` then opens
  the menu of the app whose icon or name was tapped.
- **Actions bar.** The clear-all fade is computed from the page spacing, which
  is negative here, so that call sees the stock spacing. The RAM readout uses
  the bar's unused lock hint text. The lock button runs the launcher's own App
  info shortcut, and the menu's App info entry becomes Lock/Unlock (Moto's
  `RecentsView.lockApp`).
- **Dismiss.** Card positions include the dismiss slide
  (`TaskView.mDismissTranslationX`), so cards glide along the stack instead of
  jumping. The grabbed card's raised Z is reset so the drawing order holds.
  `loadVisibleTaskData` normally loads screenshots and icons for the front card
  ±2; the hook also loads three more older cards.
- **Quick switch.** While the cards are full screen (RecentsView fullscreen
  progress 1: quick switch, the start of a swipe up, launching an app) each
  card's extra translation blends to the stock spacing, and the live app window
  gets the same offset through `TaskViewSimulator.setScroll`.

Settings are kept in the launcher's device-protected preferences
(`com.trydent.stackedrecents.xml`).

## Uninstall

Disable the module in LSPosed (or uninstall the app) and restart the launcher.

## Build

No Gradle. You need JDK 17+, `aapt2`, `d8`, `zipalign` and `apksigner`, plus a
platform `android.jar` (API 34+):

```sh
./build.sh
```

`ANDROID_JAR`, `AAPT_JAR`, `D8_JAR` and `KEYSTORE` override the defaults (see
the top of `build.sh`). The output is `build/StackedRecents.apk`.

The libxposed API sources under `app/libxposed-api` are compile-only. LSPosed
provides them at runtime.

## License

Copyright (C) 2026 Henry Tryban

Stacked Recents is free software: you can redistribute it and/or modify it under the terms of the
[GNU General Public License, version 3](LICENSE). Anyone who shares this module or a version of it
must share its full source under the same license. Versions before this license change
(commit `c7c01e7` and earlier) were released under the MIT License.

`app/libxposed-api` is from [libxposed](https://github.com/libxposed/api), under Apache 2.0.

### Name and icon

The license covers the code, not the Stacked Recents name or its icon. Use them only to refer to
this module or in unmodified builds of it. If you publish a modified version, give it a different
name, icon and application ID so it isn't mistaken for this module.
