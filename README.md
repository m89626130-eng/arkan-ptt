# ARKAN PTT — V1.2 source

Standalone Android project. It is separate from ARKAN CAD PRO.

## Included stages
- **A — Interface:** Arabic RTL black/gold interface, channel selector, sample contacts, radio-device artwork as PTT button and launcher icon.
- **B — Local audio diagnostics:** requests microphone permission and samples local microphone input for 3 seconds to verify that the mic is producing audio. This is a local diagnostic only; it does not stream or transmit voice.
- **C — Radio integration foundation:** `RadioTransport.java` defines the hardware-independent contract for connection, channel selection, push-to-talk and audio frames. A concrete implementation cannot be completed safely until the exact radio module/model and its protocol/audio connection are known.

## Build
Use Android Studio or the included GitHub Actions workflow. Workflow artifact name: `ARKAN-PTT-debug-apk`.

## Important
This source is not a finished 2 km radio communicator. No remote audio transport, radio pairing implementation, emergency group transmission, or verified 2 km link is included. Do not treat the sample contacts/channel list as connected devices. A compatible radio unit, its data/audio interface, firmware/protocol details and legal frequency approval are required before C can be completed and field-tested.
