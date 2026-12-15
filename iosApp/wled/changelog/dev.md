### Bluetooth Control
Reach boards running the WLED BLE usermod even when Wi-Fi can't. Turn on Bluetooth in Settings and nearby boards appear in the device list under Found Nearby (Bluetooth). Double-click a board's button to open its pairing window, then tap it to pair, or pick it from the Bluetooth list when adding a device. Paired devices switch to Bluetooth after two failed Wi-Fi attempts and back to Wi-Fi as soon as it answers, showing a Bluetooth signal icon while they are on BLE.

### Other Improvements
- Devices paired over Bluetooth learn their IP address from the board, so Wi-Fi is tried at the right address.
- A device whose board no longer recognizes this phone is marked as needing re-pairing.

### Native File Downloads
Downloading backups and files from a device now opens the native iOS Save to Files sheet so you can pick where to save (including iCloud Drive or On My iPhone) instead of saving silently into the app folder. A toast confirms the saved filename, and failed downloads now show an error alert.
