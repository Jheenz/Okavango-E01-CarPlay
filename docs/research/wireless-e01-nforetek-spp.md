# VF12LQJ wireless Bluetooth and Nforetek SPP findings

- Live Neusoft package: `com.neusoft.geely.btphone.nf`
- Live Neusoft service: `.BtManagerService`
- Live Nforetek package: `com.nforetek.bt`
- Live Nforetek services include `NfServiceBluetooth` and `NfServiceSpp`.
- `NfServiceBluetooth` is already bound by Neusoft and the settings UI.
- The Nforetek SPP Binder descriptor is `com.nforetek.bt.aidl.INfCommandSpp`.
- Transactions: 1 service-ready, 2 register callback, 3 unregister callback, 4 connect,
  5 disconnect, 6 address list, 7 connected check, 8 send data.
- On this firmware the implementation is backed by `CommandSppImp`.
- Read-only decompilation shows `isSppServiceReady=false`, callback registration=false,
  connect/disconnect=false, send-data no-op, and connected-address no-op.
- Therefore the live Nforetek SPP path is not a usable iAP2 RFCOMM transport in VF12LQJ.
- Android standard Bluetooth and USB host features exist, but standard RFCOMM availability
  is not established by this backend.
- No P0/P1 command, native takeover, gocsdk replacement or firmware change was performed.
- Next fallback remains the separately authorized userspace USB Bluetooth implementation;
  no activation is enabled in this build.
