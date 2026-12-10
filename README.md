# UNA Health Sync

An Android companion app that copies daily health data and recorded activities from a
**UNA Watch** into **Health Connect**. Google Fit, Fitbit and other apps then read it from there, the same way
Garmin, Oura and Samsung watches integrate on Android.

```
UNA Watch ──BLE──► UNA Health Sync ──► Health Connect ──► Google Fit / Fitbit / any HC app
```

## What gets synced

| Watch data | Health Connect record | Granularity |
|---|---|---|
| Steps | `StepsRecord` | One record per sync window (about 15 min). Backfilled days: one per day. |
| Floors | `FloorsClimbedRecord` | Same as steps. **See the note below.** |
| Resting heart rate | `RestingHeartRateRecord` | One per day |
| Heart rate | `HeartRateRecord` | One record per hour, one sample per minute |
| Activities (runs, rides, hikes, walks, workouts) | `ExerciseSessionRecord` with laps and GPS route, plus `DistanceRecord`, `TotalCaloriesBurnedRecord`, `ElevationGainedRecord`, `HeartRateRecord` and `SpeedRecord` (per second) | One session per activity |

### Choosing what to send

Under **What to send** in the app, each of these has its own switch: Steps, Floors climbed,
Heart rate, Resting heart rate, Activities, and Activity GPS routes. All are on until you change
them. Only what's switched on is written, and each needs only its own Health Connect permission.
If you turn one on without allowing it in Health Connect, it's skipped and the app says so;
the rest still sync.

- **Heart rate** also covers heart rate recorded during activities. When it's off, the app
  doesn't read the watch's hourly heart rate either.
- **Activity GPS routes** need **Activities**. When routes are off, activities are sent
  without their map.
- Turning a metric off only stops new data; what was already sent stays in Health Connect
  until you delete it there. Activities imported while heart rate or routes were off are
  not re-sent when you turn those back on. Activities not imported while **Activities** was off
  are picked up when you turn it on, if they are from the last 30 days.

### History

**History: what was sent** (under Sync) shows what the app wrote to Health Connect over the
last 30 days:

- **By date:** each day of data with its totals (steps, floors, activities), or for heart rate
  and resting heart rate, the latest values sent. Tap a day to see every sync that sent data for it.
- **By category:** everything sent for one metric, newest first.
- **Sync runs:** every sync, including failed ones, with its message and what it sent.

It's kept on the phone only (`files/sync_history.log`, one line per sync) and older entries
are dropped after 30 days. **Clear** empties it; that doesn't touch Health Connect.

Every 15 minutes (WorkManager), and when you tap **Sync now**, the app:

1. Connects to the paired watch over BLE. You don't need to scan, and it can run alongside the official UNA app.
2. Reads today plus any of the last 30 days not yet synced in full.
3. Writes the records to Health Connect. Each record has a stable `clientRecordId`,
   so re-syncing replaces it instead of making duplicates.

A past day is marked final once it has been synced after midnight and isn't read again.

### How steps are split into windows

The watch only reports a running total for the day; it doesn't store steps per hour.
Each sync reads that total, and the app saves it with the sync time (the "ledger",
`sync/IntervalTracker.kt`). The next sync writes the difference as a record covering
the time between the two syncs:

```
09:00  total 1200  → 00:00–09:00   1200 steps   (first sync of the day starts at midnight)
09:15  total 1650  → 09:00–09:15    450 steps
09:30  total 1650  → (nothing written, window moves on to 09:30)
next day, first sync → yesterday's last sync until midnight: the remaining steps from yesterday's final total
```

The windows always add up to the watch's daily total. Days the phone never synced during
(backfill, phone off all day) only have a final total, so they get one whole-day record.
If the watch's counter goes backwards (reset), that window counts nothing and counting
restarts from the new value.

How fine the windows are depends on how often the sync actually runs. Android may put off
WorkManager jobs while the phone is idle (Doze), often overnight. Steps taken during a
long gap are spread evenly across it.

## Activities

Each UNA activity app (Running, Cycling, Hiking, Treadmill, Workout, …) saves a FIT file
when you finish:

```
/Apps/<App>/Activity/YYYYMM/activity_YYYYMMDDTHHMMSS.fit
```

During each sync, after the daily data, the app uses the watch's **File Transfer Service**
(`0xFEBB`, documented in `una-sdk/Docs/BLE-File-Transfer-Service.md`) over the same connection:

1. **Lists** `/Apps`, then each app's `Activity` folder, skipping month folders older than 30 days.
2. **Downloads** each `.fit` file it hasn't imported yet. Version-5 watches use windowed
   reads (4 KB bursts); if data goes missing, the app asks again from the last byte it has.
3. **Decodes** the file with Garmin's FIT SDK (`com.garmin:fit`): session totals, laps,
   and per-second records (HR, speed, GPS, altitude).
4. **Writes** to Health Connect. Record IDs are `una-act-<App>-<file name>`, so a file
   imported twice replaces its earlier records.

| FIT sport / sub-sport | Health Connect exercise type |
|---|---|
| Running | Running (Treadmill → Running on treadmill) |
| Cycling | Biking (indoor / spin → Stationary biking) |
| Walking, Hiking | Walking, Hiking |
| Training (Workout app), Generic (HR Monitor) | Other workout (strength / yoga / Pilates when the sub-sport says so) |

Details:
- **Each file is imported once.** Imported files are remembered on the phone.
- **Files still being recorded are retried.** A run still in progress has no valid FIT CRC yet,
  so it's skipped and retried next sync. A file that still won't decode 12 hours after its
  start time is marked unreadable and skipped from then on.
- **Steps aren't written per activity.** The daily step windows already include them.
- **Heart rate overlaps.** The activity's per-second heart rate overlaps the daily per-minute
  heart rate. Health Connect allows this, though averages over that period give the activity
  extra weight.
- **Time limit per sync.** At most 20 files are downloaded per sync, so a large first
  backfill can't run past WorkManager's time limit. The rest follow in later syncs.

## Watch protocol

The app uses the watch's **Custom Command Service**, defined in the kernel source
(`una-kernel-public/Software/Libs/Header/Components/External/BLE/Services/CustomCommandService.hpp`).
It isn't in the SDK docs.

| | UUID |
|---|---|
| Service | `554E4100-A2CF-4DF8-0000-7E1E48595106` |
| Command (write without response + notify) | `554E4100-A2CF-4DF8-0001-7E1E48595106` |

| Cmd | Request | Response |
|---|---|---|
| `0x10` GET_DAILY_HEALTH | `10 00 YY YY MM DD` | `10 st steps:u32 floors:u32 activeMin:u32 rhr:u32 ahr:u32` |
| `0x14` GET_DAILY_HEALTH_HR | `14 00 YY YY MM DD HH` | `14 st hr[60]:u8` (0 = no sample) |

All values are little-endian. Notes:
- The link must be bonded and encrypted.
- Notifications on the command characteristic must be on, or the watch ignores commands.
- The MTU must be at least 65, because the HR response is 62 bytes.

## Known limitations

- **Floors are up and down combined.** The firmware adds `floorsUp + floorsDown` before
  sending over BLE (`Backend::onReadDailyHealth`). Health Connect's "floors climbed" will be
  too high if you walk down stairs. Fixing this needs a small firmware change: add a
  `floorsUp` field to `DailyHealthRsp`. The kernel repo accepts PRs.
- **Step detail is limited by how often the app syncs.** Windows are about 15 minutes when
  syncs run on time and longer when Android puts them off. Per-minute steps would need a
  firmware change that stores a per-minute step grid, like the existing per-minute heart-rate grid.
- **No average HR or active-minutes record.** Health Connect has no matching daily type.
  Average HR can be worked out from the per-minute heart-rate samples.
- The phone's and watch's time zones are assumed to match (the watch gets its time from the phone).
- **The official UNA app may interfere.** File transfer responses don't say which request
  they answer. If the official UNA app transfers files at the same moment, a download can get
  mixed up. The FIT integrity check rejects the bad file and it's retried next sync.
## Setup on the phone

1. Pair the watch, through the UNA app or Android Bluetooth settings.
2. Install the app and open it:
   - Under **What to send**, switch off anything you don't want in Health Connect
   - **Grant permissions** (Health Connect; only for what you chose)
   - **Allow Bluetooth**
   - Choose your watch
   - **Sync now**
3. **Avoid double-counting:** in Health Connect go to *Data and access → Steps → Data sources*
   and move UNA Health Sync above your phone. Do the same for Heart rate and Floors climbed.

## Build

You need Android Studio (its bundled JDK) and SDK platform 37.

```bash
export JAVA_HOME="C:/Program Files/Android/Android Studio/jbr"
./gradlew assembleDebug testDebugUnitTest
adb install app/build/outputs/apk/debug/app-debug.apk
```

Or open the folder in Android Studio and press Run.

## Layout

```
app/src/main/java/io/github/unahealthsync/
  ble/UnaProtocol.kt            packet encode/decode (unit tested)
  ble/FtsProtocol.kt            file transfer packets + read reassembly (unit tested)
  ble/UnaBleClient.kt           coroutine GATT client, one operation at a time
  activity/FitActivityParser.kt .fit → session, laps, samples (unit tested)
  activity/ActivityMapper.kt    activity → Health Connect records (unit tested)
  activity/ActivitySync.kt      find, download and import activity files
  health/RecordMapper.kt        watch data → Health Connect records (unit tested)
  health/Metric.kt              user-selectable metrics: permissions, record filter (unit tested)
  health/HealthConnectGateway.kt permissions + upsert
  history/SentSummary.kt        written records → per-day, per-metric summary (unit tested)
  history/SyncLog.kt            30-day sync history file (unit tested)
  history/HistoryActivity.kt    history screen
  sync/IntervalTracker.kt       running totals → per-window counts (unit tested)
  sync/SyncEngine.kt            one sync pass
  sync/SyncWorker.kt            15-minute periodic WorkManager job
  sync/SyncPrefs.kt             chosen watch, last result, finalized days
  MainActivity.kt               Compose setup and status screen
```

## License

MIT, see [LICENSE](LICENSE). The Garmin FIT SDK (`com.garmin:fit`), used to decode activity files, is under the FIT Protocol License.
