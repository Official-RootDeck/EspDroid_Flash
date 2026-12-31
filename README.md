# Esp_Droid_Flash

Esp_Droid_Flash is an Android USB OTG firmware flasher for Espressif ESP32-family and ESP8266 development boards. It is designed to let users work with supported boards directly from an Android device.

<p>
  <a href="https://github.com/Official-RootDeck/EspDroid_Flash"><img alt="Source code" src="https://img.shields.io/badge/Source-GitHub-181717?logo=github"></a>
  <a href="https://github.com/Official-RootDeck/Esp_Droid_Flash/issues"><img alt="Report an issue" src="https://img.shields.io/badge/Issues-Report%20a%20problem-blue"></a>
  <a href="https://github.com/Official-RootDeck/Esp_Droid_Flash?tab=GPL-3.0-1-ov-file"><img alt="GPL 3.0 license" src="https://img.shields.io/badge/License-GPL--3.0-blue"></a>
  <a href="https://www.instagram.com/virus.exe.isback.again_/"><img alt="Instagram" src="https://img.shields.io/badge/Instagram-Developer-E4405F?logo=instagram&logoColor=white"></a>
  <a href="mailto:rootdeckdev01@gmail.com"><img alt="Email developer" src="https://img.shields.io/badge/Email-Developer-red?logo=gmail&logoColor=white"></a>
</p>

## Features

- USB OTG connection to supported USB serial adapters and native USB serial interfaces.
- Firmware flashing workflows for supported Espressif targets.
- Board and partition information support.
- Firmware image and partition-layout handling.
- In-app issue reporting through GitHub Issues or an email draft to the developer.
- Privacy-policy and consent flow for optional diagnostics.

## Platform requirements

- Android 7.0 (API 24) or later.
- An Android device with USB Host / OTG support for wired board connections.
- A compatible USB cable or OTG adapter.
- A supported Espressif board and compatible USB serial interface.

USB OTG is device-dependent. Some Android devices may not provide the required USB Host support or sufficient power for a connected board.

## Getting the app

Use the repository's Releases section when a release build is published:

[View releases](https://github.com/Official-RootDeck/Esp_Droid_Flash/releases)

This app is also available on [ApkPure](https://apkpure.com/)

## Building from source

Open the project in a compatible Android Studio installation with Android SDK and Gradle support. Allow Gradle to sync, then build the application module.

Release builds require the developer's own signing keystore and signing configuration. Do not commit signing keys or passwords to the repository.

## Privacy

The application uses online resources for its board catalog and hosted policy. Optional diagnostics are consent-gated and use the project's Supabase service. Read the current policy for details:

[Privacy policy](https://official-rootdeck.github.io/Esp_DroidFlash_Boards/)

## Reporting issues

Use the in-app **Report Error** option to choose between:

- **GitHub Issues** — open an issue in the project repository.
- **Direct to Developer** — complete the in-app report form, optionally attach screenshots, and open an email draft addressed to `rootdeckdev01@gmail.com`. The user must review and send the email.

You can also [open GitHub Issues](https://github.com/Official-RootDeck/Esp_Droid_Flash/issues) directly.

## Developer and contact

**Developer:** MD.Nirob  
**Project:** Official-RootDeck

- Email: [rootdeckdev01@gmail.com](mailto:rootdeckdev01@gmail.com)
- GitHub: [Official-RootDeck](https://github.com/Official-RootDeck/)
## License

Esp_Droid_Flash is distributed under the **GNU General Public License v3.0 (GPL-3.0)**. See the license included in the repository:

[View GPL-3.0 license](https://github.com/Official-RootDeck/Esp_Droid_Flash?tab=GPL-3.0-1-ov-file)

Third-party libraries, firmware stubs, and other bundled materials may have separate license terms. Preserve their notices and comply with their respective licenses.

## Tags and keywords

`ESP32` · `ESP32-S2` · `ESP32-S3` · `ESP32-C3` · `ESP32-C6` · `ESP32-P4` · `ESP8266` · `Espressif` · `Android` · `USB-OTG` · `Firmware-Flasher` · `Embedded-Systems` · `IoT` · `UART` · `USB-Serial` · `CP210x` · `CH340` · `CH341` · `FTDI` · `PL2303` · `Partition-Table` · `Firmware-Update`

## Hardware compatibility notice

Compatibility depends on the Android device, USB Host implementation, adapter chipset, board revision, and firmware image. A software build or automated test does not establish physical hardware compatibility. Check the target and firmware source before flashing.
