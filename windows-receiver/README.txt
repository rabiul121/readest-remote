Readest Remote Windows receiver

1. Keep ReadestRemoteReceiver.exe and setup_receiver.bat in this folder.
2. Double-click setup_receiver.bat. Approve Windows Firewall access on Private networks only.
3. If you exit from the tray, reopen the receiver with the Desktop icon or Start > Readest Remote. Right-click its tray icon and choose Set or change 4-8 digit connection passcode. Enter it in the browser page that opens. If needed, open http://127.0.0.1:18766/passcode on the laptop.
4. On Android, open Connection settings, find the laptop, enter the same passcode, and tap Connect.

The receiver stores its certificate/private key and paired-device hashes in:
%LOCALAPPDATA%\ReadestRemote

Choose Revoke all paired phones from the tray menu to invalidate saved device credentials. Removing receiver-cert.pem and receiver-key.pem also revokes prior pairings because Android pins the certificate; phones must be paired again.

For discovery, allow ReadestRemoteReceiver.exe on Private networks for UDP port 18767 and TCP port 18765. Do not expose either port to the internet.
