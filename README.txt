SOOP V7 safe passive logging patch based on restored, working V6.4.
The existing onCharacteristicChanged heart-rate handler is preserved.
No proprietary BLE commands are sent; no additional notifications are enabled.
Logcat tag: SOOP_BLE_DIAG.
This build cannot capture HealthWear proprietary responses because HealthWear and SOOP Health are separate apps.
If heart rate stops working, restore the original V6.4 MainActivity.kt.
Do not share full Bluetooth logs publicly.
