//! Run only under scripts/test-linux-keyring.sh, never against a developer's real account.
#![cfg(target_os = "linux")]

use pm_engine::store::{KeyringStore, SecretStore};

#[test]
#[ignore = "requires a disposable Secret Service (scripts/test-linux-keyring.sh)"]
fn upgrade_keyring_v3_entry_in_private_bus() {
    let service = std::env::var("PM_CI_KEYRING_SERVICE").expect("use the fixture script");
    assert!(service.starts_with("private-music-ci-fixture-"));
    let store = KeyringStore::new(service);
    let mut previous = store
        .load()
        .unwrap()
        .expect("legacy item in default collection");
    assert_eq!(previous.user_id, Some(42));
    assert_eq!(previous.access_token, "synthetic-legacy");
    previous.access_token = "synthetic-upgraded".into();
    store.save(&previous).unwrap();
    assert_eq!(
        store.load().unwrap().unwrap().access_token,
        "synthetic-upgraded"
    );
    store.clear().unwrap();
    assert!(store.load().unwrap().is_none());
}
