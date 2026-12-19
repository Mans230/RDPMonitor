# Direct monitoring on the approved phone

Install the direct APK **over** the existing development app. Do not clear storage or uninstall first. The update uses the RSA key Android generated when the phone was approved through Google. The phone must use the original Android user profile and application signing identity. No desktop helper, ADB port forwarding, VPN, new Google grant or manual code is required for subsequent launches.

Open the app from the launcher. An approved phone opens the live view. A device without the approved key opens the standard workspace and cannot decrypt the direct credential. The Connections button returns to the existing workspace. The direct feed is separate from the private panel and its login. It provides CPU, RAM, disk space and uptime in the foreground. Panel controls, file access, historical charts and push alerts are outside this feed.

## Device access and recovery

The direct build contains the public TLS certificate, verification fingerprint and an encrypted credential for exactly one Android Keystore key. Anyone who can use the unlocked approved phone can open the monitor. Signing out of the panel or Google does not revoke the device. Lost phone or suspected compromise requires immediate revocation on Windows. Run in elevated PowerShell

    Disable-NetFirewallRule -Name RDPMonitorDirect-HTTPS
    Disable-ScheduledTask -TaskName RDPMonitorDirect-HTTPS
    Stop-ScheduledTask -TaskName RDPMonitorDirect-HTTPS

Keep the rule disabled until the credentials are rotated. Do not re-enable the old deployment for a different phone. A replacement phone, lost key, changed VM IP or expiring pinned certificate requires reprovisioning and an updated APK. The initial certificate lasts three years. Keep the signing keystore and installation files private.

## Windows operations

The two RDPMonitorDirect tasks run as Local Service at boot. The publisher writes only an encrypted signed reading. Caddy serves only authenticated GET requests to /v1/reading. The firewall rule is restricted to that executable, the Ethernet adapter, the configured public IPv4 address and TCP 18443. Nothing here changes the RDP or admin panel ports.

    Get-ScheduledTask -TaskName 'RDPMonitorDirect-*'
    Get-NetFirewallRule -Name RDPMonitorDirect-HTTPS
    .\relay\.venv\Scripts\python.exe .\relay\check_direct.py

The check verifies the certificate, authorization, signature and freshness on the VM. Verify actual internet reachability from the approved phone over cellular data. If needed, check the provider firewall for this same port. The app drops stale readings and retries after connection failure. The VM must be running to serve readings. No external offline notification service is included.

To disable publishing as well, disable and stop RDPMonitorDirect-Publisher. Retain the protected ProgramData folder for rollback. To rebuild with the same pairing, preserve the original ignored direct-assets directory and Android signing key, and use Gradle properties directPhone=true, versionCode=23 or higher, and versionName=0.14.2-direct or newer. Do not distribute this personal build as a general release.
