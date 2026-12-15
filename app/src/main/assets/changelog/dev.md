### Bluetooth Control
Reach boards running the WLED BLE usermod even when Wi-Fi can't. Turn on Bluetooth in Settings and nearby boards appear in the device list under Found Nearby (Bluetooth). Double-click a board's button to open its pairing window, then tap it to pair, or pick it from the Bluetooth list when adding a device. Paired devices switch to Bluetooth after two failed Wi-Fi attempts and back to Wi-Fi as soon as it answers, showing a Bluetooth signal icon while they are on BLE.

### Other Improvements
- Devices paired over Bluetooth learn their IP address from the board, so Wi-Fi is tried at the right address.
- A device whose board no longer recognizes this phone is marked as needing re-pairing.
- A device's page also opens over Bluetooth when Wi-Fi can't reach it (needs a board whose BLE usermod serves the page).
- A device on Bluetooth reconnects over Bluetooth right away when the app comes back from the background, and its open page stays open.
- A paired board seen nearby connects over Bluetooth right away, without waiting for Wi-Fi to fail first.
- The device's page can change the state over Bluetooth too (power, brightness, effects, ...).

### Improved File Downloads
Downloading backups and files from a device now opens a confirmation dialog showing the file size when available, letting you edit the filename (while keeping its extension intact) and choose a custom destination folder that is remembered for future downloads. Once saved, a snackbar confirms the exact filename and folder with a quick Share action.
