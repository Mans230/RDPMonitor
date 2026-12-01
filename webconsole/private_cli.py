"""Local administrator operations for private access; no chat credentials."""
from pathlib import Path
from private_panel import validated_url


def execute(wc, argv):
    command = argv[0]
    if command == 'private-enable':
        if len(argv) not in (2, 3) or (len(argv) == 3 and argv[2] not in ('--mobile-pairing', '--no-mobile-pairing')):
            raise ValueError('Usage: private-enable https://HOST[:PORT] [--mobile-pairing | --no-mobile-pairing]')
        origin = argv[1]
        candidate = dict(wc.STATE, bind='127.0.0.1', auth_mode='passkey',
                         passkey_origin=origin, trusted_proxy_origin=origin)
        if not validated_url(candidate):
            raise ValueError('An exact private HTTPS hostname and optional non-default port are required.')
        from passkey_auth import Passkeys
        candidate['passkey_db'] = str(Path(wc.BASE_DIR) / 'panel-passkeys.sqlite3')
        candidate['passkey_local_test'] = False
        if not wc.harden_private_storage():
            raise PermissionError('Could not protect private credential storage.')
        Passkeys(candidate['passkey_db'], origin)  # Validate dependencies/origin before saving.
        candidate['mobile_pairing_enabled'] = (
            argv[2] == '--mobile-pairing' if len(argv) == 3 else wc.STATE.get('mobile_pairing_enabled') is not False
        )
        wc.atomic_write(wc.STATE_FILE, candidate)
        if not wc.harden_file(wc.STATE_FILE):
            raise PermissionError('Could not protect panel state.')
        print('Private access configured. Restart the panel, configure private HTTPS for its loopback port, and enroll a passkey.')
        print('Mobile pairing is configured on.' if candidate['mobile_pairing_enabled'] else 'Mobile pairing is configured off.')
        print('The public firewall rule must be disabled after the private route is verified.')
        return 0
    if not wc.passkey_mode():
        raise ValueError('Private Passkey mode is not configured.')
    if command == 'pairing':
        if len(argv) != 2 or argv[1] not in ('on', 'off'):
            raise ValueError('Usage: pairing on|off')
        # Merge into the file as it is on disk so a concurrent settings save is not reverted.
        disk = wc.load_json(wc.STATE_FILE, {})
        updated = dict(disk if isinstance(disk, dict) and disk else wc.STATE, mobile_pairing_enabled=argv[1] == 'on')
        wc.atomic_write(wc.STATE_FILE, updated)
        if not wc.harden_file(wc.STATE_FILE):
            raise PermissionError('Could not protect panel state.')
        wc.STATE['mobile_pairing_enabled'] = updated['mobile_pairing_enabled']
        print('Native app pairing enabled.' if updated['mobile_pairing_enabled']
              else 'Native app pairing disabled.')
        return 0
    store = wc.passkey_store()
    if command == 'passkey-pending' and len(argv) == 1:
        import json
        print(json.dumps(store.pending(), indent=2))
    elif command == 'passkey-approve' and len(argv) == 2:
        print('Approved owner key:', store.approve(argv[1]))
    elif command == 'passkey-revoke' and len(argv) == 2:
        store.revoke(argv[1])
        print('Key revoked; its sessions will be rejected on their next request.')
    else:
        raise ValueError('Use passkey-pending | passkey-approve REQUEST_ID | passkey-revoke FINGERPRINT')
    return 0
