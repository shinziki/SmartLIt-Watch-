# Getting watch recordings from a tester without a PC

Debug builds of the watch app record raw motion data of jump, plyo and strength drills
(`DiagnosticRecorder`, one CSV per sensor start). Testers away from a PC send them in from
the phone app. Developers then download the exact CSV files from the web portal.

```
watch (debug build)  --Bluetooth, after the session-->  phone app  --upload, as the athlete-->  Supabase
  DiagnosticExport       gzip, SHA-256 of the CSV       lib/watchDiagnostics.ts               bucket watch-diagnostics
                                                                                              + tbl_watch_diagnostics
web portal "Watch recordings" (developers only): download, un-gzip, check the SHA-256 --> the original .csv
```

- **Release builds are unaffected.** A release watch build has no recorder and no extra
  Bluetooth characteristic (`0000FFB7`). The phone shows "Send test recordings" only for a
  watch that has that characteristic.
- **Nothing is sent during a session.** The watch refuses while a session runs. The file
  being written is never offered, and nothing leaves the watch until the tester taps the button.
- **Live tracking isn't touched.** The export runs on its own thread. It never runs on the
  sensor thread, and it never changes `JumpDetector`.
- **The files are unchanged.** They are stored gzip-compressed, exactly as the watch
  compressed them. The web portal un-gzips each file and checks it against the SHA-256 the
  watch computed from the original CSV.
- **Uploads are authenticated.** The phone uploads with the athlete's own Supabase login,
  into a folder only that login can write to (RLS). Only developers listed in
  `tbl_debug_admins` can read the files. Coaches can't.

## One-time setup (developer)

1. In the Supabase SQL editor, run `Mobile/supabase_watch_diagnostics.sql`.
2. Give yourself access with the email of your web-portal login:
   ```sql
   INSERT INTO public.tbl_debug_admins (email_hash)
   VALUES (encode(extensions.digest(lower(trim('you@example.com')), 'sha256'), 'hex'))
   ON CONFLICT DO NOTHING;
   ```
3. Build and install:
   - **Watch:** a **debug** build (`.\gradlew.bat :app:installDebug`, or Android Studio).
     Install it **over** the existing app. **Don't uninstall first:** uninstalling deletes the
     recordings that are already on the watch. An update keeps them, as long as it is signed
     with the same debug key as the build already on the watch. The watch must be reachable
     by adb once for this (USB or Wi-Fi debugging). After that, nothing else needs a PC.
   - **Phone:** a phone app build that includes this change (for example
     `eas build --profile preview`).
4. Deploy the web portal (Render), so it gets the new "Developer › Watch recordings" page.

## Tester: sending the recordings

1. Finish the session as usual. If the watch screen went dark, wake it once.
2. Keep the watch near the phone. On the phone: **Profile › Smartwatch › Send test recordings**.
3. Wait until it says "Sent N recordings". Each recording takes from a few seconds to about a
   minute, depending on its size. Recordings that were already sent are skipped, so if
   something fails, just tap the button again.

The button appears once the phone has seen the test watch connected, for example during a
session. If it says a session is still running, finish the session on the watch first (and wake
the watch screen). Then try again.

The watch keeps only the **last 30 recordings**. A new one starts at every drill-type change,
so send them soon after the session in which the problem happened.

## Developer: getting the files

- **Web portal:** sign in, then go to **Developer › Watch recordings**. The menu entry shows
  only for logins in `tbl_debug_admins`. Recordings are grouped by athlete and session.
  - **CSV** downloads the original file, checked against its SHA-256.
  - **All CSVs** downloads every file of a session.
  - **.gz** downloads the file as stored.
  
  Save the CSVs to `Watch/diagnostics/` and replay them as usual (`ReplayHarness`,
  `ReplayAccuracyTest`).
- **Without the portal:** in the Supabase dashboard, open Storage › `watch-diagnostics`. The
  files are at `<athlete uid>/<watch id>/<name>.csv.gz`. Download one, then run `gzip -d`
  on it. The `tbl_watch_diagnostics` table holds the athlete name, the session, and the
  SHA-256 of each file.

Recordings made before this build was installed have no session tag. The portal groups them
under "Recorded before session tagging". Find them by the time in the file name,
`yyyyMMdd-HHmmss`, which is in the watch's local time.

## Checks

```
cd Watch; .\gradlew.bat :app:testDebugUnitTest --tests "*DiagnosticExportTest*"
node Mobile/scripts/test-watch-diagnostics.mjs
```

The Kotlin test runs a real recording from `Watch/diagnostics` through the export. It covers a
small MTU, lost reads, refusal during a session, path names and the file being written. It
also saves the watch's real Bluetooth frames. The Node script then runs the phone's protocol
code over those frames, including waits, lost reads and skipped reads, and decodes the result
with the web portal's code. The CSV must come out byte-identical, and a corrupted file must be
refused. These tests don't cover the real Bluetooth link or the live Supabase upload. Check
those once on a real watch and phone after running the SQL.

## Protocol (characteristic `0000FFB7`, debug watch builds only)

The phone writes `LIST`, `OPEN:<name>` or `SEEK:<chunk>`. Each read returns
`[status 'D'|'W'|'E'][chunk index u32][chunk count u32][≤500 bytes]`, and the next read
returns the next chunk. See `tracking/DiagnosticExport.kt` and
`Mobile/lib/watchDiagnosticsProtocol.ts`.
