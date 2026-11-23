//! The device commands, run as a second process beside a running server, on
//! its state folder and the Hetzner mock: what they add, the running server
//! pairs and lists.

mod common;

use std::path::Path;

use common::*;
use replique_proto::{DeviceKind, PairRequest, PairResponse, paths};

/// Runs `replique-server <args>` on the configuration at `config`; returns
/// whether it succeeded, its stdout and its stderr.
async fn run(config: &Path, args: &[&str]) -> (bool, String, String) {
    let out = tokio::process::Command::new(env!("CARGO_BIN_EXE_replique-server"))
        .arg("--config")
        .arg(config)
        .args(args)
        .env_remove("REPLIQUE_LOG")
        .output()
        .await
        .unwrap();
    (
        out.status.success(),
        String::from_utf8_lossy(&out.stdout).into_owned(),
        String::from_utf8_lossy(&out.stderr).into_owned(),
    )
}

/// The value after `label` on its line of a command's output.
fn field<'a>(out: &'a str, label: &str) -> &'a str {
    out.lines()
        .find_map(|l| l.strip_prefix(label))
        .unwrap_or_else(|| panic!("no {label:?} in {out}"))
        .trim()
}

async fn pair(url: &str, code: &str, key: &str) -> PairResponse {
    let r = reqwest::Client::new()
        .post(format!("{url}{}", paths::PAIR))
        .json(&PairRequest {
            code: code.to_string(),
            device_name: "test".into(),
            kind: DeviceKind::Other,
            ssh_public_key: key.to_string(),
            client_version: None,
        })
        .send()
        .await
        .unwrap();
    assert!(r.status().is_success(), "{}", r.text().await.unwrap());
    r.json().await.unwrap()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn device_commands_beside_a_running_server() {
    let (mock, hetzner_url) = mock_hetzner().await;
    let token_file = tempfile::NamedTempFile::new().unwrap();
    std::fs::write(token_file.path(), MOCK_TOKEN).unwrap();
    let storage_box = format!(
        "id = {MOCK_BOX}\napi_url = \"{hetzner_url}\"\nhetzner_token_file = \"{}\"",
        token_file.path().display()
    );
    let server = start(&storage_box).await;
    // The same configuration as the running server's, in a file.
    let config = server.dir.path().join("replique.toml");
    std::fs::write(
        &config,
        format!(
            "public_url = \"{url}\"\nstate_dir = \"{state}\"\nadmin_password_hash_file = \"{hash}\"\n\
             owner_name = \"Sigma\"\n[measurement]\nenabled = false\n[storage_box]\nlocal_root = {root:?}\n{storage_box}\n",
            url = server.url,
            state = server.dir.path().join("state").display(),
            hash = server.dir.path().join("admin.hash").display(),
            root = server.local_root().display().to_string(),
        ),
    )
    .unwrap();
    let master_key = std::fs::read(server.dir.path().join("state/master.key")).unwrap();

    let (ok, out, _) = run(&config, &["devices"]).await;
    assert!(ok);
    assert_eq!(out, "No devices yet.\n");

    // ---- add-device provisions through Hetzner and prints a working code
    let (ok, out, err) = run(
        &config,
        &["add-device", "--name", "Phone", "--kind", "android"],
    )
    .await;
    assert!(ok, "{err}");
    assert!(out.starts_with("Added Phone (android): dev_"), "{out}");
    let phone_id = out
        .lines()
        .next()
        .unwrap()
        .rsplit(' ')
        .next()
        .unwrap()
        .to_string();
    assert_eq!(mock.subaccounts().len(), 2);
    let phone_code = field(&out, "Pairing code:").to_string();
    assert_eq!(phone_code.len(), 9, "{out}");
    assert_eq!(field(&out, "Server:"), server.url);
    assert!(field(&out, "Valid until:").contains("UTC"), "{out}");
    assert!(
        field(&out, "Sub-account:").contains("read-only twin"),
        "{out}"
    );
    assert_eq!(
        field(&out, "On the device:"),
        format!("replique-client pair {} {phone_code}", server.url)
    );
    // The running server sees the device and takes the code.
    assert_eq!(server.app.store.devices().unwrap().len(), 1);
    let phone_key = device_public_key();
    pair(&server.url, &phone_code, &phone_key).await;

    // ---- pairing-code by name, in any case; the old code no longer works
    let (ok, out, err) = run(&config, &["add-device", "--name", "PC", "--kind", "nixos"]).await;
    assert!(ok, "{err}");
    let first = field(&out, "Pairing code:").to_string();
    let (ok, out, err) = run(&config, &["pairing-code", "pc"]).await;
    assert!(ok, "{err}");
    assert!(out.starts_with("PC (nixos): dev_"), "{out}");
    let pc_code = field(&out, "Pairing code:").to_string();
    assert_ne!(pc_code, first);
    let stale = reqwest::Client::new()
        .post(format!("{}{}", server.url, paths::PAIR))
        .json(&PairRequest {
            code: first,
            device_name: "test".into(),
            kind: DeviceKind::Nixos,
            ssh_public_key: device_public_key(),
            client_version: None,
        })
        .send()
        .await
        .unwrap();
    assert!(!stale.status().is_success());
    let pc_key = device_public_key();
    let pc = pair(&server.url, &pc_code, &pc_key).await;

    // ---- devices lists both, paired, with their sub-accounts
    let (ok, out, _) = run(&config, &["devices"]).await;
    assert!(ok);
    let lines: Vec<&str> = out.lines().collect();
    assert_eq!(lines.len(), 3, "{out}");
    assert!(lines[0].starts_with("ID "), "{out}");
    let col = lines[0].find("NAME").unwrap();
    assert!(lines[1].starts_with(&phone_id), "{out}");
    assert_eq!(&lines[1][col..col + 5], "Phone");
    assert!(
        lines[1].contains(" android ") && lines[1].contains(" paired "),
        "{out}"
    );
    assert!(
        lines[2].contains(" nixos ") && lines[2].contains(" paired "),
        "{out}"
    );
    let (ok, out, _) = run(&config, &["devices", "--json"]).await;
    assert!(ok);
    let list: serde_json::Value = serde_json::from_str(&out).unwrap();
    assert_eq!(list[1]["id"], pc.device_id);
    assert_eq!(list[1]["paired"], true);
    assert_eq!(list[1]["revoked"], false);
    assert_eq!(list[1]["sub_account"], pc.storage.username);

    // ---- assign-mirror by id and by name puts PC's key on Phone's twin
    let (ok, out, err) = run(&config, &["assign-mirror", "PC", &phone_id]).await;
    assert!(ok, "{err}");
    assert_eq!(
        out,
        "PC may now mirror Phone; it lists it in GET /api/v1/mirror-sources.\n"
    );
    assert_eq!(
        server.app.store.mirror_sources_of(&pc.device_id).unwrap(),
        vec![phone_id.clone()]
    );
    let phone_repo = server.app.store.repository_of(&phone_id).unwrap().unwrap();
    let twin_keys = std::fs::read_to_string(
        server
            .local_root()
            .join(&phone_repo.home_directory)
            .join("restic/.ssh/authorized_keys"),
    )
    .unwrap();
    assert!(
        twin_keys.contains(pc_key.split(' ').nth(1).unwrap()),
        "{twin_keys}"
    );

    // ---- names that match several devices, unknown names, unknown kinds
    let (ok, _, err) = run(&config, &["add-device", "--name", "pc", "--kind", "other"]).await;
    assert!(ok, "{err}");
    let (ok, out, err) = run(&config, &["pairing-code", "Pc"]).await;
    assert!(!ok);
    assert!(out.is_empty());
    assert!(
        err.contains("2 devices are named \"Pc\"; give the id instead"),
        "{err}"
    );
    assert!(err.contains(&pc.device_id), "{err}");
    let (ok, _, err) = run(&config, &["assign-mirror", &pc.device_id, "Tablet"]).await;
    assert!(!ok);
    assert!(err.contains("No device named \"Tablet\""), "{err}");
    let (ok, _, err) = run(&config, &["add-device", "--name", "X", "--kind", "ios"]).await;
    assert!(!ok);
    assert!(err.contains("invalid value 'ios'"), "{err}");

    // ---- nothing of the server's was replaced
    assert_eq!(
        std::fs::read(server.dir.path().join("state/master.key")).unwrap(),
        master_key
    );

    // ---- a configuration pointing elsewhere does not start a new state
    let elsewhere = server.dir.path().join("elsewhere.toml");
    let empty = server.dir.path().join("empty");
    std::fs::write(&elsewhere, format!("state_dir = \"{}\"\n", empty.display())).unwrap();
    let (ok, _, err) = run(&elsewhere, &["devices"]).await;
    assert!(!ok);
    assert!(err.contains("No database at"), "{err}");
    assert!(!empty.exists());
}
