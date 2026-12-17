# Chess Tactical HUD (Samsung Galaxy S25 Ultra Edition)

Native Android live overlay and training history tracker built specifically for the Samsung Galaxy S25 Ultra (SM-S938U, Snapdragon 8 Elite, arm64-v8a).

Use strictly for offline bot training and personal study. Never use live engine overlays against human players.

## How to Build Your Installable APK (Zero Coding)

1. Unzip `ChessTacticalOverlay-S25Ultra.zip`.
2. Create a free account at `github.com` and click **New repository** (set visibility to **Private**).
3. Upload all files and folders from inside `ChessTacticalOverlay-S25Ultra` (make sure the `.github` folder is included).
   - Tip on Windows/Mac: turn on "Show hidden files" so `.github/workflows/build-apk.yml` is included, or use GitHub Desktop.
4. Click the **Actions** tab in your repository. GitHub's servers will download official ARM64 Stockfish and build your `.apk` automatically in 3 to 5 minutes.
5. Click the finished workflow run and download the **ChessTacticalOverlay-S25Ultra-APK** file.
6. Unzip it on your Galaxy S25 Ultra and tap `app-debug.apk` to install.

## First-Time Setup on Galaxy S25 Ultra

1. Open **Chess Tactical HUD**.
2. Tap **Grant** for Display Over Other Apps and Notifications.
3. Choose **Play White** or **Play Black**, then tap **Start Live Tactical Overlay**.
4. Approve the Android screen capture prompt ("Entire screen").
5. Open **Chess.com** and start an offline Bot game.
6. Tap **Grid** on the floating HUD pill, drag the two green corner handles onto the outer edges of the board, and tap **Lock Board Grid**.
7. Play normally. Arrows (#1 Green, #2 Blue, #3 Amber) and Effectiveness % update automatically on every move, and your game saves to **History** when you tap **Save/X** or **New**.
