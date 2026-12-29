# Wi-Fi protocol (RedTiger F7N, Novatek)

Worked out on an F7N (firmware `F7N_B_V6.0.14_20250715`) with read-only
requests, and cross-checked against the official Android app ("Redtiger Cam"
1.19.0, package `com.tanglink.regtiger`). It is the stock Novatek CarDV Wi-Fi
interface; other Novatek white-label cams speak the same thing.

## Connection

- The cam is an access point: SSID `REDTIGER-<model>-<4 hex>`, default
  passphrase `12345678`. DHCP hands out `192.168.1.x`, cam is `192.168.1.254`.
- No internet on that network. On Android the app must bind its traffic to the
  Wi-Fi network (`ConnectivityManager.bindProcessToNetwork`), otherwise
  requests go out over mobile data.

| Port | What |
|------|------|
| 80   | HTTP: command API (`/?custom=1&cmd=NNNN`) and file server (`hfs/1.00.000`) |
| 3333 | TCP, cam pushes XML events (live GPS, status changes) |
| 8192 | Live view, MJPEG over HTTP (`multipart/x-mixed-replace;boundary=arflebarfle`) |
| 21, 23 | FTP and telnet, not used |

## Commands

`GET http://192.168.1.254/?custom=1&cmd=NNNN[&par=N][&str=S]`, answer is XML:

```xml
<Function><Cmd>3016</Cmd><Status>0</Status>[<Value>..</Value>|<String>..</String>]</Function>
```

`Status` 0 = OK, negative = error (-256 = not supported, -21 = bad parameter).

### Read-only (safe)

| cmd | Meaning | Answer |
|-----|---------|--------|
| 3016 | heartbeat | Status 0. The app sends it every few seconds. |
| 3012 | firmware version | `<String>` |
| 3002 | supported command list | list of `<Cmd>` |
| 3014 | all current settings | `<Cmd>`/`<Status>` pairs, Status = current value |
| 3031&str=all | settings menu, self-describing | `<Item>` with `Cmd`, `Name`, `MenuList/Option(Index, Id)` |
| 3015 | file list (all clips) | `<ALLFile><File>` with `NAME`, `FPATH` (`A:\CARDV\Movie_F\...`), `SIZE`, `TIME`, `ATTR` |
| 3017 | free space in bytes | `<Value>` |
| 3024 | card status | `<Value>` 1 = card present |
| 3029 | SSID + passphrase | `<SSID>`, `<PASSPHRASE>` |
| 2016 | seconds into the current recording | `<Value>` |
| 2019 | live view URLs | `<MovieLiveViewLink>http://192.168.1.254:8192</...>`, `<PhotoLiveViewLink>rtsp://192.168.1.254/xxx.mov</...>` |

Menu on the F7N (from 3031):

| cmd | Name | Options |
|-----|------|---------|
| 2002 | MOVIE_SIZE | 0=4K30fps, 6=2.5K60fps, 9=1080P120fps |
| 2003 | MOVIE_CYCLIC_REC | 1=1MIN, 3=3MIN, 4=5MIN |
| 2007 | MOVIE_AUDIO | 0=OFF, 1=ON |
| 2008 | MOVIE_DATEIMPRINT | 0=OFF, 1=ON |
| 2011 | GSENSOR | 0=OFF, 1=LOW, 2=MED, 3=HIGH |
| 9129 | Speed Unit | 1=km/h, 0=mph |

A setting is changed with `cmd=<its cmd>&par=<Index>`, then `3021` (save all).

Other command IDs (official app names; the F7N's `3002` list says which it
has): 8050 parking mode, 8102-8106 OSD stamps / mirror / hour format,
8107-8111 ADAS, 8114/8115 key and boot tone, 8116 fatigue reminder,
9024 speaker volume, 9090 product info, 9091 device id, 9096 OTA version,
3023 login. F7N `3002` has 8050, 9090, 9091, 9096, 9129, 8073, 4001-4005,
5001, 10000-10019, but none of the 81xx ones.

### Changing state (from the official app, not exercised here)

| cmd | Meaning |
|-----|---------|
| 3001&par=1 / 2 | mode: 1 = movie (recording/live), 2 = playback |
| 2001&par=0 / 1 | stop / start recording |
| 2015&par=0 / 1 | live view off / on |
| 3028&par=N | multi-camera live layout (app cycles `(cur % 3) + 1`) |
| 2017 | take photo |
| 3005&str=YYYY-MM-DD, 3006&str=HH:MM:SS | set date / time |
| 3021 | save settings |
| 3018 | reconnect Wi-Fi |
| 3003&str= / 3004&str= | set SSID / passphrase |
| 4003&str=<FPATH> | **delete file** |
| 3010&par=1 | **format SD card** |
| 3011 | **factory reset** |
| 3013 | **firmware update** |

The app switches to playback mode (`3001&par=2`) before listing and back to
`3001&par=1` afterwards. On the F7N the list and downloads also work while
it records, with no mode switch.

## Files

The file server takes plain paths: `FPATH` `A:\CARDV\Movie_F\X.MP4` is
`http://192.168.1.254/CARDV/Movie_F/X.MP4`. `Accept-Ranges: bytes` is
supported, so a client can fetch only the `moov` box and the GPS chunks of a
clip (see FORMAT.md) and draw the route without downloading the video.
Folders: `Movie_F` (front), `Movie_R` (rear). `ATTR` 32 = normal file.

Thumbnail: `GET /CARDV/Movie_F/X.MP4?custom=1&cmd=4001` (JPEG). While the
F7N records it answers `Status -21`; it probably needs playback mode
(`3001&par=2`) first, which stops recording. Not verified yet.

The HTML directory listing has `?del=1` links that delete files. A client
must never follow those.

## Live events (port 3333)

Connect with TCP; the cam keeps sending concatenated XML documents (no
delimiter other than the next `<?xml`). Cmd `8002` is live GPS, about once
per second:

```
<String>2000/00/00 00:00:00 NA NA NA km/h 0.00 NA 0 x:-0.078 y:0.070 z:0.980 </String>
```

12 space-separated fields (the official app requires at least 12):

| # | Field |
|---|-------|
| 0, 1 | date, time (`2000/00/00 00:00:00` without fix) |
| 2 | latitude `N:<decimal degrees>` / `S:...` (S = negative), `NA` without fix |
| 3 | longitude `E:<decimal degrees>` / `W:...` |
| 4, 5 | speed and unit: `km/h`, `mph` or `nm/h` |
| 6 | course in degrees |
| 7 | altitude |
| 8 | satellite count |
| 9-11 | accelerometer `x:`, `y:`, `z:` in g |

Cmd `3020` is a state change, `<Status>`: 1 / 2 = recording started /
stopped, 4 / 5 = audio on / off (others seen in the app: 7). `8003` / `8004`
are also sent (meaning not clear from the app).

The same socket also sends status events (recording started/stopped, audio
on/off, card events); a client can ignore unknown `Cmd`s.

## Firmware update

Same flow as the official app:

1. Camera identity: `9090` (`<model>@<brand>@<sp>`, e.g. `F7N Touch@TANLINK@YOUQING`),
   `9091` device id, `9096` OTA version, `3012` firmware version.
2. `3026` names where the firmware must go, e.g.
   `http://192.168.1.254/CARDV/FW96580A.bin`. The file name is per model.
3. Vendor server (only for the online check):
   - `POST https://apigw.redtigercam.com/user/oauth2/getToken` with
     `{"phoneId": "<random>"}` gives an anonymous guest token
     (`data.accessToken`). Headers the app sends: `X-Basic-Auth` (fixed
     value built into the app), `X-App-Brand: redtiger`, `X-App-Version`,
     `System-Type`, `Country`, `Language`.
   - `POST /api/checkOtaV2` with header `Authorization: <token>` and
     `{"data":[{"deviceId","model","otaVersion","firmwareVersion","sp"}]}`
     returns `data.list[]` with `status` (0 = up to date, 1 = update
     available, the F7N got 2 = no entry), `url`, `md5`, `size`, `desc`.
4. Upload: `POST http://192.168.1.254/CARDV` as `multipart/form-data`,
   field `file`, filename = the name from 3026.
5. `3013` starts the update; the camera restarts by itself.
