# CarShelf – offline music for the Polestar 2, without USB

CarShelf replaces AudioWagon with a different approach. It does **not** read a USB stick or SD card at all.
On Polestar/Volvo cars, any third-party app that reads a USB drive gets the "allow access" popup every
time, because the car ignores the "always open" tick box. That popup can't be fixed from inside an app.

Instead:

1. A tiny script on your computer shares your music folder over your home network.
2. When the car is on your home Wi-Fi (or your phone's hotspot), CarShelf copies new and changed songs into
   the car's own storage. Downloads resume where they stopped if you drive off mid-sync.
3. Playback is fully offline from the car's storage, in the normal Polestar media screen. It has Artists, Albums,
   Folders, Recently added, Shuffle all, search, voice ("Hey Google, play *Rumours* on CarShelf"),
   album art, and it resumes where you left off when you get back in.

Gentle on the car: syncing runs on a low-priority background thread, waits 3 minutes after the car starts,
always leaves 4 GB of storage free (adjustable), and can be capped to a set download speed in settings.

---

## 1. Run the home server

Needs Python 3.8+ only (macOS/Linux have it; on Windows install from python.org).

```bash
python3 server/carshelf_server.py "/path/to/Music" --token pick-a-secret
```

It prints the address to type into the car, e.g. `http://192.168.1.20:8642`.

- The computer needs to be on and the script running while the car syncs. A NAS, Raspberry Pi or an
  always-on PC is ideal. Allow port 8642 if your firewall asks.
- Give the computer a fixed IP (DHCP reservation in your router) so the address doesn't change.
- Keep it on your home network. Don't port-forward it to the internet.
- Supported audio: mp3, m4a/aac, flac, ogg, opus, wav. `cover.jpg` / `folder.jpg` in an album folder is used
  if the files have no embedded art.

## 2. Build the app

1. Open this folder in **Android Studio** (Ladybug or newer). Let it sync Gradle.
2. In `app/build.gradle.kts`, change `applicationId` to something unique to you, e.g. `uk.yourname.carshelf`.
3. Try it first in the **Automotive emulator**: Device Manager → Create device → *Automotive* →
   e.g. "Automotive (1408p landscape)" with a Google APIs/Play image. Run the app, open the media
   centre and choose CarShelf. On the emulator, your computer is `http://10.0.2.2:8642`.
4. Build → Generate Signed App Bundle → **Android App Bundle** (.aab). Create a keystore when asked and keep
   it safe, because you need the same one for every update.

## 3. Get it onto the car (Google Play internal testing)

Polestar cars only install apps from Google Play. Google's internal testing track skips the store review,
so the app reaches only you.

1. Sign up for a Google Play developer account (one-off fee) at play.google.com/console.
2. Create app → name "CarShelf" → App, Free.
3. **Setup → Advanced settings → Form factors → Add form factor → Android Automotive OS.**
4. **Testing → Internal testing → Create new release.** Under the release, choose the Android Automotive OS track
   if Play asks, and upload the `.aab`.
5. **Testers:** create an email list with the Google account that's signed in on your Polestar.
6. Open the **opt-in link** from the Testers tab on your phone/computer while signed in with that account and accept.
7. In the car: Google Play → search "CarShelf" (or check *Manage apps*). It can take from a few minutes up to a
   few hours to appear the first time.

Play may still ask you to fill in the basic app content forms (privacy policy, data safety, content rating)
before it lets you publish to internal testing. For a personal app those are short.

## 4. First run in the car

1. Park. Open Media → choose **CarShelf** → tap the **gear icon**.
2. Enter the server address and token → **Save & test connection**. It starts syncing straight away.
3. You can drive off. Songs become playable in batches as they arrive. Each time the car wakes up it
   checks for new music, and every 6 hours while it's on.

Options:
- *Always keep this much car storage free* – default 4 GB. Android slows down when storage is nearly full.
- *Download speed limit* – 0 means no limit. Try 10–20 Mbit/s if a big sync makes streaming or maps stutter.
- *Only sync on unmetered Wi-Fi* – tick this to avoid using your phone's data via hotspot.
- *Remove songs from the car when removed at home* – keeps the car an exact mirror (on by default).
- *Delete all music from car* – frees the space. Songs download again on the next sync.

## Troubleshooting

| Symptom | Fix |
|---|---|
| "Can't reach…" | Car and computer must be on the same network. Check the IP, that the script is running, and the firewall. |
| "token is wrong" | The token in the car must match `--token` exactly. |
| Sync stops when I drive away | Normal. It resumes next time the car is in range. |
| A song shows the wrong artist/album | CarShelf uses the file's tags (falling back to `Artist/Album/file` folder names). Fix the tags at home and it re-syncs. |
| Gear icon greyed out | The settings screen only works while parked. |

## Project layout

```
server/carshelf_server.py      home server (Python standard library only)
app/src/main/java/app/carshelf/player/
  PlaybackService.kt           Media3 MediaLibraryService: browse tree, queueing, search, resume
  SyncWorker.kt                WorkManager job: manifest diff, resumable downloads, tags, album art
  Library.kt                   track index (library.json) + artist/album/folder views
  ArtProvider.kt               serves album art to the car's media UI
  SettingsActivity.kt          server address/token, status, sync now
```
