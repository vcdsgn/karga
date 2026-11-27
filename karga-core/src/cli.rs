//! Pairing CLI (AUDIT F11): `karga-core pair|unpair|list`.
//!
//! `pair` verifies proof of possession before a key is admitted: it mints a
//! fresh nonce, the device signs `karga-hs1 || nonce` with its private
//! key, and the signature is checked with the same cryptographic core as
//! the connection handshake. Only then is the config rewritten (atomic
//! temp+rename, mode 0600). The running daemon picks the new allowlist up
//! via its config-file watcher — no connection bounces.

use crate::auth::{verify_possession, HS_CONTEXT};
use crate::config::{self, DeviceEntry};
use crate::metrics::fingerprint;
use anyhow::{bail, Context, Result};
use std::io::{BufRead, Write};
use std::path::Path;

pub fn run(args: &[String]) -> Result<()> {
    let path = config::config_path();
    match args {
        [_, name] if args[0] == "pair" => pair_interactive(&path, name, None),
        [_, name, key] if args[0] == "pair" => pair_interactive(&path, name, Some(key.clone())),
        [_, flag, name] if args[0] == "pair-qr" && flag == "--karga" => {
            run_pair_qr(&path, name)
        }
        [_, name] if args[0] == "unpair" => unpair(&path, name),
        [_] if args[0] == "list" => list(&path),
        _ => {
            eprintln!("usage:");
            eprintln!("  karga-core [serve]            run the bridge (default)");
            eprintln!("  karga-core pair <name> [key]  admit a device (key = base64 pubkey; reads stdin if omitted)");
            eprintln!(
                "  karga-core pair-qr <name>     print a QR the device scans to join (B11)"
            );
            eprintln!(
                "  karga-core pair-qr --karga <name>  Karga v1 offer (karga-pair://, POST /v1/pair)"
            );
            eprintln!("  karga-core unpair <name>      revoke a device");
            eprintln!("  karga-core list               show paired devices");
            bail!("bad arguments");
        }
    }
}

/// Valid pairing names: printable, single-token, log/TOML-safe.
pub(crate) fn valid_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 64
        && name
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.'))
}

fn pair_interactive(path: &Path, name: &str, pubkey_arg: Option<String>) -> Result<()> {
    if !valid_name(name) {
        bail!("invalid name {name:?}: use 1-64 chars of [A-Za-z0-9._-]");
    }

    let mut stdin = std::io::stdin().lock();
    let pubkey = match pubkey_arg {
        Some(k) => k,
        None => {
            print!("device pubkey (base64): ");
            std::io::stdout().flush().ok();
            let mut line = String::new();
            stdin.read_line(&mut line)?;
            line.trim().to_string()
        }
    };
    let pubkey = pubkey.trim().to_string();

    let nonce = crate::auth::rand_nonce();
    println!("challenge nonce : {nonce}");
    println!("on the device, sign the UTF-8 bytes of \"{HS_CONTEXT}{nonce}\"");
    println!("with the device ed25519 private key, then paste the base64 signature:");
    let mut sig = String::new();
    stdin.read_line(&mut sig)?;

    let fp = cmd_pair(path, name, &pubkey, &nonce, &sig)?;
    println!("✓ device '{name}' paired — fingerprint {fp}");
    println!(
        "config updated: {} (the running sidecar reloads it within ~5 s)",
        path.display()
    );
    Ok(())
}

/// Core pairing step (pure-ish, testable): parse key, verify possession,
/// append a named entry, rewrite the config atomically. Returns the device
/// fingerprint.
/// Gives a just-admitted phone its real name. Changes nothing when the new name is invalid or taken.
pub(crate) fn rename_device(path: &Path, from: &str, to: &str) -> Result<()> {
    if !valid_name(to) {
        bail!("use 1-64 characters: letters, numbers, dots, dashes or underscores");
    }
    let mut entries = config::load_raw_entries(path)?;
    if entries.iter().any(|e| e.name() == Some(to)) {
        bail!("a phone named '{to}' is already paired");
    }
    let entry = entries
        .iter_mut()
        .find(|e| e.name() == Some(from))
        .context("the new phone is not in the device list")?;
    if let DeviceEntry::Named { name, .. } = entry {
        *name = to.to_string();
    }
    config::write_devices(path, &entries)
}

/// A unique, valid placeholder name for a phone that has not been named yet.
pub(crate) fn temporary_device_name() -> String {
    format!("phone-{}", &crate::auth::rand_karga_nonce()[..6])
}

/// Post-verification admission shared by the CLI `pair` and the HTTP
/// `/pair` endpoint (B11): duplicate-name check + atomic config write.
/// Returns the device fingerprint.
pub(crate) fn admit_device(path: &Path, name: &str, pubkey_b64: &str) -> Result<String> {
    let vk = config::parse_key(pubkey_b64)
        .with_context(|| format!("parsing pubkey for device '{name}'"))?;

    let mut entries = config::load_raw_entries(path)?;
    if entries.iter().any(|e| e.name() == Some(name)) {
        bail!("device '{name}' is already paired — unpair it first");
    }
    entries.push(DeviceEntry::Named {
        name: name.to_string(),
        key: pubkey_b64.trim().to_string(),
    });
    config::write_devices(path, &entries)?;

    Ok(fingerprint(vk.as_bytes()))
}

fn cmd_pair(
    path: &Path,
    name: &str,
    pubkey_b64: &str,
    nonce: &str,
    sig_b64: &str,
) -> Result<String> {
    let vk = config::parse_key(pubkey_b64)
        .with_context(|| format!("parsing pubkey for device '{name}'"))?;

    verify_possession(&vk, nonce, sig_b64).map_err(|reason| {
        anyhow::anyhow!("proof of possession failed ({reason}) — device NOT paired")
    })?;

    admit_device(path, name, pubkey_b64)
}

/// `karga-core pair-qr <name>` (B11): mint a one-shot session, print
/// a QR encoding the frozen `karga-pair://` URI, wait for the daemon's
/// result write-back. Belt and braces: also writes an SVG next to the
/// config for terminals where block QRs don't scan.
pub(crate) fn run_pair_qr(path: &Path, name: &str) -> Result<()> {
    if !valid_name(name) {
        bail!("invalid name {name:?}: use 1-64 chars of [A-Za-z0-9._-]");
    }
    let cfg = config::load_raw(path)?;
    let session_file = crate::pairing::session_file_for(path);

    // The phone POSTs to the daemon — warn early if it isn't listening.
    if let Ok(addr) = cfg.bind.parse::<std::net::SocketAddr>() {
        let probe = std::net::TcpStream::connect_timeout(&addr, std::time::Duration::from_secs(1));
        if probe.is_err() {
            eprintln!(
                "warning: nothing reachable on {} — is the sidecar running?",
                cfg.bind
            );
        }
    }

    let nonce = crate::auth::rand_karga_nonce();
    crate::pairing::mint_session(&session_file, name, nonce.clone())?;
    let uri = format!("karga-pair://{}/{}/{}?v=1", cfg.bind, name, nonce);

    let svg = qrcode::QrCode::new(uri.as_bytes())
        .with_context(|| "QR encode failed")?
        .render::<qrcode::render::svg::Color>()
        .min_dimensions(240, 240)
        .build();
    let mut svg_path = path.as_os_str().to_os_string();
    svg_path.push(".pair-qr.svg");
    let svg_path = std::path::PathBuf::from(svg_path);
    std::fs::write(&svg_path, svg).with_context(|| format!("writing {}", svg_path.display()))?;
    let svg_text = svg_path.display().to_string();

    let deadline = std::time::Instant::now() + crate::pairing::SESSION_TTL;
    let mut shown = terminal_size();
    draw_pairing_screen(&uri, &svg_text, shown)?;
    loop {
        if let Some((status, fp, err)) = crate::pairing::read_result(&session_file, &nonce) {
            let _ = std::fs::remove_file(&session_file);
            let _ = std::fs::remove_file(&svg_path);
            return match (status.as_str(), fp, err) {
                ("ok", Some(fp), _) => {
                    println!("✓ phone paired — fingerprint {fp}");
                    println!("the running sidecar reloads the allowlist within ~5 s");
                    Ok(())
                }
                (_, _, err) => {
                    bail!(
                        "pairing rejected{}",
                        err.map(|e| format!(": {e}")).unwrap_or_default()
                    )
                }
            };
        }
        if std::time::Instant::now() >= deadline {
            let _ = std::fs::remove_file(&session_file);
            bail!("pairing session expired after 5 min (no device joined)");
        }
        // A resized window gets the code drawn again, so the picture never tears or wraps.
        let now = terminal_size();
        if now != shown {
            shown = now;
            draw_pairing_screen(&uri, &svg_text, now)?;
        }
        std::thread::sleep(std::time::Duration::from_millis(300));
    }
}

/// The window size when stdout is a terminal; `None` when output is piped or redirected.
fn terminal_size() -> Option<(u16, u16)> {
    if !std::io::IsTerminal::is_terminal(&std::io::stdout()) {
        return None;
    }
    crossterm::terminal::size().ok()
}

/// Draws the pairing screen from the top. A terminal is cleared first.
fn draw_pairing_screen(uri: &str, svg: &str, size: Option<(u16, u16)>) -> Result<()> {
    let colour = size.is_some() && std::env::var_os("NO_COLOR").is_none();
    let text = crate::pairqr::screen(uri, svg, size, colour)?;
    let mut out = std::io::stdout().lock();
    if size.is_some() {
        out.write_all(b"\x1b[2J\x1b[H")?;
    }
    out.write_all(text.as_bytes())?;
    out.flush()?;
    Ok(())
}

fn unpair(path: &Path, name: &str) -> Result<()> {
    let entries = config::load_raw_entries(path)?;
    let before = entries.len();
    let entries: Vec<DeviceEntry> = entries
        .iter()
        .filter(|e| e.name() != Some(name))
        .cloned()
        .collect();
    if entries.len() == before {
        bail!("no device named '{name}' (unnamed legacy entries must be removed by hand)");
    }
    config::write_devices(path, &entries)?;
    println!("✓ device '{name}' unpaired — the running sidecar reloads within ~5 s");
    Ok(())
}

/// Lists the paired phones by name and fingerprint. Public keys are not printed here.
pub(crate) fn print_devices(path: &Path) -> Result<()> {
    let rows = list_entries(path)?;
    if rows.is_empty() {
        println!("No phones are paired.");
        return Ok(());
    }
    println!("Paired phones:");
    for (name, fp, _) in rows {
        let label = if name == "-" { "(unnamed)" } else { name.as_str() };
        println!("  {label:<16} {fp}");
    }
    Ok(())
}

/// Whether the typed answer confirms unpairing `name`. Only the exact name confirms.
pub(crate) fn unpair_confirmed(name: &str, typed: &str) -> bool {
    typed.trim() == name
}

/// Unpairs one phone after the user types its name. An unknown name is refused before anything is asked.
pub(crate) fn unpair_with_confirmation(
    path: &Path,
    name: &str,
    ask: impl FnOnce(&str) -> Result<String>,
) -> Result<()> {
    if !list_entries(path)?.iter().any(|(n, _, _)| n == name) {
        bail!("no phone named '{name}' is paired");
    }
    let typed = ask(&format!(
        "Type '{name}' to unpair it. The phone stops connecting within about 5 seconds: "
    ))?;
    if !unpair_confirmed(name, &typed) {
        println!("Not unpaired: the name did not match.");
        return Ok(());
    }
    unpair(path, name)
}

/// One row of `list` output: (name, fingerprint, pubkey).
pub fn list_entries(path: &Path) -> Result<Vec<(String, String, String)>> {
    let mut rows = Vec::new();
    for e in &config::load_raw_entries(path)? {
        let vk = config::parse_key(e.key())?;
        rows.push((
            e.name().unwrap_or("-").to_string(),
            fingerprint(vk.as_bytes()),
            e.key().trim().to_string(),
        ));
    }
    Ok(rows)
}

fn list(path: &Path) -> Result<()> {
    let rows = list_entries(path)?;
    if rows.is_empty() {
        println!("no devices paired ({})", path.display());
        return Ok(());
    }
    println!("{} device(s) paired ({}):", rows.len(), path.display());
    for (name, fp, key) in rows {
        let legacy = if name == "-" {
            "  (unnamed legacy entry)"
        } else {
            ""
        };
        println!("  {name:<12} {fp}  {key}{legacy}");
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::Engine;
    use ed25519_dalek::{Signer, SigningKey};
    use std::fs;
    use std::path::PathBuf;

    const MINIMAL: &str =
        "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndevices = []\n";

    fn tmp_config(tag: &str) -> PathBuf {
        let p = std::env::temp_dir().join(format!("karga-b4-{}-{tag}.toml", std::process::id()));
        fs::write(&p, MINIMAL).unwrap();
        p
    }

    fn sign(sk: &SigningKey, nonce: &str) -> String {
        let mut msg = Vec::new();
        msg.extend_from_slice(HS_CONTEXT.as_bytes());
        msg.extend_from_slice(nonce.as_bytes());
        base64::engine::general_purpose::STANDARD.encode(sk.sign(&msg).to_bytes())
    }

    #[test]
    fn unpair_needs_the_exact_name_and_refuses_unknown_names() {
        assert!(unpair_confirmed("tablet", "tablet\n"));
        assert!(!unpair_confirmed("tablet", "TABLET"));
        assert!(!unpair_confirmed("tablet", ""));
        let path = tmp_config("unpair-confirm");
        let sk = SigningKey::from_bytes(&[11u8; 32]);
        admit_device(&path, "tablet", &pubkey_b64(&sk)).unwrap();
        assert!(unpair_with_confirmation(&path, "missing", |_| panic!("asked about an unknown phone")).is_err());
        unpair_with_confirmation(&path, "tablet", |_| Ok("nope".into())).unwrap();
        assert_eq!(config::load_raw_entries(&path).unwrap().len(), 1, "a mismatch changes nothing");
        unpair_with_confirmation(&path, "tablet", |_| Ok("tablet\n".into())).unwrap();
        assert!(config::load_raw_entries(&path).unwrap().is_empty());
        let _ = fs::remove_file(&path);
    }

    fn pubkey_b64(sk: &SigningKey) -> String {
        base64::engine::general_purpose::STANDARD.encode(sk.verifying_key().as_bytes())
    }

    #[test]
    fn a_joined_phone_is_renamed_and_names_stay_unique() {
        let path = tmp_config("rename");
        let sk = SigningKey::from_bytes(&[7u8; 32]);
        let other = SigningKey::from_bytes(&[9u8; 32]);
        let placeholder = temporary_device_name();
        assert!(valid_name(&placeholder) && placeholder.starts_with("phone-"));
        admit_device(&path, &placeholder, &pubkey_b64(&sk)).unwrap();
        rename_device(&path, &placeholder, "tablet").unwrap();
        admit_device(&path, "phone-other", &pubkey_b64(&other)).unwrap();
        // A refused rename changes nothing.
        assert!(rename_device(&path, "phone-other", "tablet").is_err());
        assert!(rename_device(&path, "phone-other", "bad name").is_err());
        assert!(rename_device(&path, "missing", "fresh").is_err());
        let entries = config::load_raw_entries(&path).unwrap();
        let names: Vec<_> = entries.iter().filter_map(|e| e.name()).collect();
        assert_eq!(names, vec!["tablet", "phone-other"]);
        let _ = fs::remove_file(&path);
    }

    #[test]
    fn pair_requires_proof_of_possession() {
        let path = tmp_config("proof");
        let sk = SigningKey::from_bytes(&[7u8; 32]);
        let imposter = SigningKey::from_bytes(&[8u8; 32]);
        let nonce = crate::auth::rand_nonce();

        let err = cmd_pair(
            &path,
            "phone",
            &pubkey_b64(&sk),
            &nonce,
            &sign(&imposter, &nonce),
        )
        .unwrap_err();
        assert!(err.to_string().contains("proof of possession"));
        // Config untouched on failure.
        assert!(fs::read_to_string(&path).unwrap().contains("devices = []"));
        fs::remove_file(&path).ok();
    }

    #[test]
    fn pair_list_unpair_roundtrip() {
        let path = tmp_config("roundtrip");
        let sk = SigningKey::from_bytes(&[9u8; 32]);
        let nonce = crate::auth::rand_nonce();

        let fp =
            cmd_pair(&path, "phone", &pubkey_b64(&sk), &nonce, &sign(&sk, &nonce)).expect("pair");
        assert_eq!(fp.len(), 16);

        let rows = list_entries(&path).unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].0, "phone");
        assert_eq!(rows[0].1, fp);
        assert_eq!(rows[0].2, pubkey_b64(&sk));

        unpair(&path, "phone").unwrap();
        assert!(list_entries(&path).unwrap().is_empty());
        // Second unpair errors.
        assert!(unpair(&path, "phone").is_err());
        fs::remove_file(&path).ok();
    }

    #[test]
    fn pair_rejects_duplicate_name() {
        let path = tmp_config("dup");
        let sk = SigningKey::from_bytes(&[10u8; 32]);
        let nonce = crate::auth::rand_nonce();
        cmd_pair(&path, "phone", &pubkey_b64(&sk), &nonce, &sign(&sk, &nonce)).unwrap();
        let sk2 = SigningKey::from_bytes(&[11u8; 32]);
        let nonce2 = crate::auth::rand_nonce();
        assert!(cmd_pair(
            &path,
            "phone",
            &pubkey_b64(&sk2),
            &nonce2,
            &sign(&sk2, &nonce2)
        )
        .is_err());
        fs::remove_file(&path).ok();
    }

    #[test]
    fn write_preserves_other_keys_and_mode() {
        use std::os::unix::fs::PermissionsExt;
        let path = tmp_config("preserve");
        fs::write(
            &path,
            "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\nextra_setting = \"keep me\"\ndevices = [\"44Mv87bLsG/GpOzOti53arGoP77JKmhXBxNozakrkfY=\"]\n",
        )
        .unwrap();
        let sk = SigningKey::from_bytes(&[12u8; 32]);
        let nonce = crate::auth::rand_nonce();
        cmd_pair(&path, "phone", &pubkey_b64(&sk), &nonce, &sign(&sk, &nonce)).unwrap();

        let raw = fs::read_to_string(&path).unwrap();
        assert!(raw.contains("extra_setting = \"keep me\""));
        // Back-compat entry preserved alongside the new named one.
        assert!(raw.contains("44Mv87bL"));
        // Tolerant read (unknown keys are fine for the CLI path).
        let entries = config::load_raw_entries(&path).unwrap();
        assert_eq!(entries.len(), 2);
        // Atomic write must leave the file 0600.
        let mode = fs::metadata(&path).unwrap().permissions().mode();
        assert_eq!(mode & 0o777, 0o600);
        fs::remove_file(&path).ok();
    }

    #[test]
    fn names_are_validated() {
        assert!(valid_name("phone"));
        assert!(valid_name("v-tablet.2"));
        assert!(!valid_name(""));
        assert!(!valid_name("has space"));
        assert!(!valid_name("line\nbreak"));
        assert!(!valid_name(&"x".repeat(65)));
    }
}
