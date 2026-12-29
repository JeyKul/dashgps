# DashGPS

Play your dashcam videos with the GPS track on a map, with speed, time and
front/rear camera, on **Linux, Windows and macOS**. Open source, no account.
Works from the SD card or directly with the camera over **Wi-Fi**.

Made for **RedTiger** dashcams, whose official player is Windows/macOS only and
needs an online token to show coordinates. It should also work with other
Novatek-based cameras that write `freeGPS` data (many WolfBox, Viofo, Azdome and
generic "GPS Player" cams). Reports for more cameras are welcome.

## Features

- Open the SD card (or any folder) and get all clips, sorted by time
- Video with a live map: route, car position and heading, follow mode, click
  the route to jump to that moment
- Speed (km/h or mph), date/time and coordinates
- Front, rear or both cameras side by side, kept in sync
- Plays clip after clip automatically, at 0.5×–8× speed
- Export the route to **GPX**, **KML** (Google Earth), **GeoJSON** or **CSV**
- `dashgps-cli` for scripts: `dashgps-cli -f gpx -o trip.gpx CARDV/Movie_F/*.MP4`

Keys: `Space` play/pause, `←/→` ±5 s, `PgUp/PgDn` previous/next clip.

## Camera over Wi-Fi

Everything the camera can do over Wi-Fi is in the **Features** menu
(`Ctrl+K` connects). Turn on the camera's Wi-Fi, connect your computer to its
network (usually `REDTIGER-…`, password `12345678`) and click *Connect*.
The camera window has four tabs:

**Live view** – what the camera sees right now, with live speed, satellites,
G-force and position on the map (the map appears once the camera has GPS
reception). Start/stop recording, take a photo, switch between front, rear
and both.

**Recordings** – everything on the card, grouped by day, front and rear paired.
For a recording you can:

| Button | What happens |
|--------|--------------|
| **▶ Play** | Streams the video into the player right away, nothing is copied. The route appears on the map a moment later: only the GPS part of the clip is read from the camera, not the whole video. |
| **Download & show map** | Copies the recording to `Videos/DashGPS` first ("Please wait, preparing video and map…"), then plays it from your computer like a clip from the SD card. |
| **Download…** | Only saves the files to a folder you choose. |
| **Delete…** | Removes the recording from the card (asks first). |

Reading the list of a full card takes about half a minute; downloads run at
about 8 MB/s (a one-minute 4K clip is 230 MB, so about 30 seconds).

**Settings** – the camera's own settings (resolution, clip length, sound, date
stamp, impact sensor, speed unit), and setting the camera clock to your
computer's time. Recording pauses for a moment while a setting is changed.

**Device** – firmware, SD card and free space, Wi-Fi name, and:

- *Check for firmware update* asks RedTiger's update server (the same check
  the official app does, no account needed). If there is an update it is
  downloaded, checked against the server's checksum, copied to the camera
  and installed. Keep the camera powered until it has restarted.
- *Install firmware from file* for a `.bin` you downloaded yourself.
- Change Wi-Fi name and password, format SD card, factory reset (these ask
  you to type a confirmation word).

The protocol is documented in [docs/WIFI.md](docs/WIFI.md). Tested with a
RedTiger F7N; other Novatek Wi-Fi cams (address `192.168.1.254`) should work too.

## Android app

The same on your phone (`android/`, Kotlin + Compose, same GPS parser via JNI).
The start page has two ways in:

- **Start with Wi-Fi** (main way): connects to the camera. *Connect* lets
  Android join the camera's network (pick `REDTIGER-…`), or join it yourself in
  the Wi-Fi settings and tap *Search again*. Then: live view, recordings
  (▶ Play / Download & show map / Download / Delete), settings, device and
  firmware update, all like on the desktop. Map tiles keep using mobile data
  while the phone is on the camera's Wi-Fi.
- **Start with USB / SD card**: opens Android's folder picker, where you can
  choose the memory card in a USB card reader (or any folder). All videos
  below it open in the player with the map.

Downloads go to `Movies/DashGPS`, so they also show up in the gallery.

## Other cameras

DashGPS is tested with a RedTiger F7N. Many other dashcams use the same
Novatek chip and may just work, but we cannot test them. If you have another
camera, please [open an issue](https://github.com/JeyKul/dashgps/issues/new)
and tell us the brand and model and what works and what does not. The Android
app has a *Help support your camera* button that fills in what it detected.

## Download

Get the build for your system from
[Releases](https://github.com/JeyKul/dashgps/releases):

- **Windows**: unzip and run `dashgps.exe`
- **macOS**: open the `.dmg` and drag DashGPS to Applications
- **Linux**: `chmod +x DashGPS-*.AppImage` and run it

## Build from source

Needs CMake ≥ 3.21, a C++17 compiler and Qt ≥ 6.5 (Widgets, Multimedia,
Network). On Linux, HEVC playback uses Qt's FFmpeg backend
(`qt6-multimedia-ffmpeg` on Arch).

```sh
cmake -B build -DCMAKE_BUILD_TYPE=Release
cmake --build build
./build/dashgps
```

Only the command-line tool, without Qt: `cmake -B build -DDASHGPS_GUI=OFF`.

## How it works

See [docs/FORMAT.md](docs/FORMAT.md) for the reverse-engineered file format and
what the official player does with its "encrypted" coordinates.

`tools/make_sample.py` creates a synthetic test clip (test pattern plus a fake
route), so you can test without real footage.

## Privacy

Everything runs locally. Network traffic:

- map tiles from OpenStreetMap, cached on disk
- your camera, when you connect over Wi-Fi (local network only)
- RedTiger's update server, only when you click *Check for firmware update*:
  it gets the camera model, firmware version and device ID, like with the
  official app

Your videos and positions never leave your computer.

## License

MIT. Map data © OpenStreetMap contributors. Not affiliated with RedTiger,
WolfBox or dvplayer.net.
