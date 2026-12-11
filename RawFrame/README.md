# RawFrame

A minimal RAW camera for Android 10 and newer. Kotlin + Camera2, no third-party libraries.

## Build

**Android Studio:** open this folder, let it sync, set Build Variant to `release`, press Run
with your phone connected (USB debugging on).

**Without installing anything:** push this folder to a GitHub repository, including the hidden
`.github` folder. Open Actions, wait for "Build APK", download `RawFrame-apk`.

Use the release build. Debug builds develop JPEGs many times slower.

## What happens to a photo

One frame is read from the sensor and saved to `DCIM/RawFrame`.

* **DNG:** the sensor values as the camera driver delivers them, with calibration metadata.
* **JPEG:** developed in the app, never by the phone's image processor:
  black level, white balance, Malvar-He-Cutler demosaic, factory colour matrix,
  Rec.709 curve. Quality 100 with every quantiser at 1, 4:4:4 chroma, Rec.709 ICC profile.

There is no denoise, sharpening, HDR, tone mapping or frame stacking in the JPEG.
Expect it to look flatter, darker in shadows and grainier than your stock camera.

## Controls

| Control | Action |
|---|---|
| RAW+JPG | Cycle RAW+JPG, RAW, JPG |
| LENS | Correct lens vignetting and colour shading in the JPEG (off by default) |
| TIMER | Self-timer off, 2 s, 10 s; press the shutter again to cancel |
| GRID | Thirds grid and horizon level (amber when level) |
| EV, ISO, S, MF, WB | Turn the dial; AUTO resets everything |
| Tap viewfinder | Focus there |
| Volume keys | Shutter |

## Exposure

| Readout | Meaning |
|---|---|
| P | Fully automatic |
| S | Shutter locked, ISO keeps metering; EV works |
| ISO | ISO locked, shutter keeps metering (down to 0.5 s); EV works |
| M | Both locked; the last number shows stops over (+) or under (-) |

The histogram is read from the viewfinder, so treat it as a guide to the RAW. Its right edge
turns amber when highlights are clipping. Optical stabilisation is switched on where the
phone allows it. White balance presets affect the JPEG and the DNG's "as shot" setting only.

## Limits

* The viewfinder is the phone's processed preview with a Rec.709 curve requested, so it will
  not match the saved file exactly.
* Only cameras the phone exposes to third-party apps with RAW support are listed. Many phones
  hide the ultrawide or telephoto.
* In very dim light some phones brighten the viewfinder digitally. The saved files are not
  boosted, so they can come out darker than the preview.
* High-megapixel sensors usually hand apps a binned (for example 12 MP) RAW.
* Some sensors apply their own corrections before any app sees the data. No app can turn
  those off.
* No flash or video.
