# RDPMonitor Connect
1. Keep private-panel login independent. Add a dedicated relay view on Servers. Build from the local simplified Android snapshot in a separate directory.
2. Run a small HTTPS service independently of the VM. Verify Google-issued ID tokens against separate desktop and phone audiences, scope records by Google subject, and keep only the latest encrypted sample per approved phone. Use SQLite for one instance and short HTTPS polls for read-only telemetry.
3. Enroll Windows in a browser with PKCE. Store a random publisher credential with Windows DPAPI. Generate a phone key in Android Keystore. Compare its fingerprint on Windows before granting access. Never expose RDP, panel sessions, commands or files.
4. Verify account isolation, expiry, revocation, tampering, offline state and APK compatibility on fixtures. Require operator-provided HTTPS hosting and Google desktop configuration for a live deployment.
5. Subsequent stages require separate validation for background push, encrypted file transfer, backup and session details, service packaging and multi-instance hosting. Keep direct access during rollout.
