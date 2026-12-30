# NetMerge VPN (Android Multi-Path VpnService Project)

System-wide **Wi-Fi + Mobile Data VPN Bonding** starter app written in Kotlin using Android's `VpnService` + `ConnectivityManager.requestNetwork()`, paired with a matching Linux UDP relay server (`server/relay_server.py`).

## What's Inside
- `app/src/main/java/com/example/netmergevpn/NetMergeVpnService.kt`: Captures device traffic on `tun0` (`10.8.0.2/24`), opens separate protected UDP sockets bound to Wi-Fi and Cellular, sends keepalives, and stripes IP packets across both links.
- `app/src/main/java/com/example/netmergevpn/DualNetworkManager.kt`: Keeps Wi-Fi & Cellular active simultaneously.
- `app/src/main/java/com/example/netmergevpn/MainActivity.kt`: VPN-style UI with a big Connect/Stop button, bonding mode selector (`Bond Both`, `Wi-Fi Only`, `Cellular Only`), relay IP/port inputs, live per-interface stats, and logs.
- `server/relay_server.py`: Linux VPS bonding relay script (`tun0 = 10.8.0.1/24`, UDP `:51820`).

## 1. Build the APK
1. Extract `NetMergeVpnAndroid.zip`.
2. Open the `NetMergeVpnAndroid` folder in **Android Studio**.
3. Let Gradle Sync complete, then click **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. Find the APK at `app/build/outputs/apk/debug/app-debug.apk`.

## 2. Run the Relay Server (Linux VPS)
```bash
sudo sysctl -w net.ipv4.ip_forward=1
sudo iptables -t nat -A POSTROUTING -s 10.8.0.0/24 -o eth0 -j MASQUERADE
sudo python3 server/relay_server.py --port 51820
```
Open UDP port `51820` on your VPS firewall, enter your VPS IP in the app, enable both Wi-Fi and Mobile Data on your phone, and tap **CONNECT**.

## Security Note
This project uses minimal unencrypted `NMV1` UDP framing so it is easy to read and extend. Before using it for daily traffic on public networks, wrap or replace the packet transport with authenticated encryption (such as WireGuard or ChaCha20-Poly1305).
