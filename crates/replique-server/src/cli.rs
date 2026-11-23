//! The server's command line for devices: what the website's Add device,
//! pairing and mirroring forms do, for an operator with a shell where the
//! server runs (`docker exec`). It needs no admin password: whoever can run it
//! there can already read the master key and the database.
//!
//! It runs as a second process beside the running server, on the same
//! database (SQLite waits for the other's writes) and the same keys, which
//! `App::new` only loads when they exist. No background work starts, and
//! events published here stay here; the website reads the database anyway.

use std::sync::Arc;

use anyhow::{anyhow, bail};
use replique_proto::DeviceKind;

use crate::App;
use crate::config::Config;
use crate::db::Device;
use crate::provision::{self, NewDevice};
use crate::web::fmt;

/// The kinds `add-device --kind` accepts.
pub const KINDS: [&str; 5] = ["nixos", "android", "facade", "partage", "other"];

pub fn parse_kind(kind: &str) -> anyhow::Result<DeviceKind> {
    if !KINDS.contains(&kind) {
        bail!("unknown device kind {kind:?}: one of {}", KINDS.join(", "));
    }
    Ok(serde_json::from_value(serde_json::Value::String(
        kind.to_string(),
    ))?)
}

/// The running server's state, refusing to start a new one: a configuration
/// that points elsewhere must not quietly create an empty database and keys.
pub fn open(config: Config) -> anyhow::Result<Arc<App>> {
    let db = config.database_path();
    if !db.exists() {
        bail!(
            "No database at {}: run this where the server runs, with its configuration (--config, REPLIQUE_CONFIG, REPLIQUE_STATE_DIR).",
            db.display()
        );
    }
    Ok(Arc::new(App::new(config)?))
}

/// A device by its id, or by its name in any case.
pub fn find_device(app: &App, query: &str) -> anyhow::Result<Device> {
    let query = query.trim();
    let devices = app.store.devices()?;
    if let Some(d) = devices.iter().find(|d| d.id == query) {
        return Ok(d.clone());
    }
    let wanted = query.to_lowercase();
    let mut named: Vec<Device> = devices
        .into_iter()
        .filter(|d| d.name.to_lowercase() == wanted)
        .collect();
    match named.len() {
        0 => bail!(
            "No device named {query:?} or with that id; `replique-server devices` lists them."
        ),
        1 => Ok(named.remove(0)),
        _ => bail!(
            "{} devices are named {query:?}; give the id instead: {}",
            named.len(),
            named
                .iter()
                .map(|d| d.id.as_str())
                .collect::<Vec<_>>()
                .join(", ")
        ),
    }
}

fn state(d: &Device) -> &'static str {
    if d.revoked_at.is_some() {
        "revoked"
    } else if d.paired_at.is_some() {
        "paired"
    } else {
        "not paired"
    }
}

/// `devices`: one line per device, columns aligned, or JSON.
pub fn devices(app: &App, json: bool) -> anyhow::Result<String> {
    let devices = app.store.devices()?;
    let repos = app.store.repositories()?;
    let repo_of = |d: &Device| repos.iter().find(|r| r.device_id == d.id);
    if json {
        let list: Vec<_> = devices
            .iter()
            .map(|d| {
                let repo = repo_of(d);
                serde_json::json!({
                    "id": d.id,
                    "name": d.name,
                    "kind": d.kind.as_str(),
                    "paired": d.paired_at.is_some(),
                    "revoked": d.revoked_at.is_some(),
                    "sub_account": repo.map(|r| &r.username),
                    "read_only_twin": repo.and_then(|r| r.twin_username.as_ref()),
                })
            })
            .collect();
        return Ok(serde_json::to_string_pretty(&list)? + "\n");
    }
    if devices.is_empty() {
        return Ok("No devices yet.\n".into());
    }
    let mut rows = vec![[
        "ID".to_string(),
        "NAME".into(),
        "KIND".into(),
        "STATE".into(),
        "SUB-ACCOUNT".into(),
    ]];
    for d in &devices {
        rows.push([
            d.id.clone(),
            d.name.clone(),
            d.kind.as_str().into(),
            state(d).into(),
            repo_of(d).map(|r| r.username.clone()).unwrap_or_default(),
        ]);
    }
    let mut widths = [0; 5];
    for row in &rows {
        for (w, cell) in widths.iter_mut().zip(row) {
            *w = (*w).max(cell.chars().count());
        }
    }
    let mut out = String::new();
    for row in &rows {
        let mut line = String::new();
        for (i, cell) in row.iter().enumerate() {
            line.push_str(cell);
            if i + 1 < row.len() {
                let pad = widths[i] - cell.chars().count() + 2;
                line.extend(std::iter::repeat_n(' ', pad));
            }
        }
        out.push_str(line.trim_end());
        out.push('\n');
    }
    Ok(out)
}

/// The device's live pairing code, as the device page shows it.
fn pairing(app: &App, device: &Device) -> anyhow::Result<String> {
    let code = app
        .store
        .live_pairing_code(&device.id)?
        .ok_or_else(|| anyhow!("{} has no valid pairing code.", device.name))?;
    let shown = provision::display_code(&code.code);
    let url = &app.config.public_url;
    let mut out = format!(
        "Pairing code: {shown}\nValid until:  {} ({} from now)\nServer:       {url}\n",
        fmt::datetime(code.expires_at),
        fmt::duration(code.expires_at - crate::db::now()),
    );
    if device.kind.uses_restic() {
        out.push_str(&format!(
            "On the device: replique-client pair {url} {shown}\n"
        ));
    }
    Ok(out)
}

/// `add-device`: the website's Add device; prints the device and its code.
pub async fn add_device(
    app: &Arc<App>,
    name: &str,
    kind: DeviceKind,
    adopt: Option<String>,
) -> anyhow::Result<String> {
    let id = provision::add_device(
        app,
        NewDevice {
            name: name.to_string(),
            kind,
            adopt: adopt
                .map(|a| a.trim().to_string())
                .filter(|a| !a.is_empty()),
        },
    )
    .await?;
    let device = app
        .store
        .device(&id)?
        .ok_or_else(|| anyhow!("the device just added is gone"))?;
    let mut out = format!(
        "Added {} ({}): {}\n",
        device.name,
        device.kind.as_str(),
        device.id
    );
    if let Some(repo) = app.store.repository_of(&id)? {
        out.push_str(&format!("Sub-account:  {}", repo.username));
        if let Some(twin) = &repo.twin_username {
            out.push_str(&format!(" (read-only twin {twin})"));
        }
        out.push('\n');
    }
    out.push_str(&pairing(app, &device)?);
    Ok(out)
}

/// `pairing-code`: a fresh code, which replaces the previous one; for the
/// first pairing or a reinstalled device, as on the device page.
pub async fn pairing_code(app: &Arc<App>, query: &str) -> anyhow::Result<String> {
    let device = find_device(app, query)?;
    provision::new_pairing_code(app, &device.id).await?;
    let mut out = format!(
        "{} ({}): {}\n",
        device.name,
        device.kind.as_str(),
        device.id
    );
    if device.paired_at.is_some() {
        out.push_str("Already paired; this code pairs it again (after a reinstall).\n");
    }
    out.push_str(&pairing(app, &device)?);
    Ok(out)
}

/// `assign-mirror`: the device page's "allow mirroring".
pub async fn assign_mirror(app: &Arc<App>, mirror: &str, source: &str) -> anyhow::Result<String> {
    let mirror = find_device(app, mirror)?;
    let source = find_device(app, source)?;
    provision::assign_mirror(app, &mirror.id, &source.id).await?;
    Ok(format!(
        "{} may now mirror {}; it lists it in GET /api/v1/mirror-sources.\n",
        mirror.name, source.name
    ))
}
